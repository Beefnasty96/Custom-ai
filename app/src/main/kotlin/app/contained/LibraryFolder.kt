package app.contained

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException

/** A folder on the phone that the user picked. It holds one plain text file per document, and outlives the app. */
class LibraryFolder(private val context: Context, val tree: Uri) {
    /** [size] is -1 when the phone doesn't say. */
    class Entry(val name: String, val size: Long, internal val uri: Uri)

    private val resolver get() = context.contentResolver
    private val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    /** Where it is, in words the user will recognize, such as "Documents/Contained AI". */
    val label: String get() = DocumentsContract.getTreeDocumentId(tree).substringAfter(':').ifEmpty { "Phone storage" }

    fun entries(): List<Entry> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE, Document.COLUMN_MIME_TYPE)
        val rows = try { resolver.query(children, columns, null, null, null) } catch (e: RuntimeException) { throw IOException("Folder not available", e) }
            ?: throw IOException("Folder not available")
        return rows.use { c ->
            generateSequence { if (c.moveToNext()) c else null }.filter { it.getString(3) != Document.MIME_TYPE_DIR }
                .map { Entry(it.getString(1), if (it.isNull(2)) -1 else it.getLong(2), DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0))) }.toList()
        }
    }

    fun read(entry: Entry): ByteArray = guard { resolver.openInputStream(entry.uri)?.use { it.readAtMost(MAX_BYTES) } ?: throw IOException("Couldn't read ${entry.name}") }

    /** Writes over [old] when there is one. Returns the name Android gave the file, which can differ when a name is taken. */
    fun write(name: String, bytes: ByteArray, old: Entry?): String = guard {
        val uri = old?.uri ?: DocumentsContract.createDocument(resolver, root, "text/plain", name) ?: throw IOException("Couldn't create $name")
        (resolver.openOutputStream(uri, "wt") ?: throw IOException("Couldn't write $name")).use { it.write(bytes) }
        old?.name ?: resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: name
    }

    fun delete(entry: Entry) { guard { DocumentsContract.deleteDocument(resolver, entry.uri) } }

    /** Android reports a folder that was moved or a permission that was taken away in several ways. */
    private fun <T> guard(work: () -> T): T = try { work() } catch (e: RuntimeException) { throw IOException("Folder not available", e) }

    companion object {
        private const val MAX_BYTES = 50 * 1024 * 1024
        private const val ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

        /** Keeps the right to use a folder the user just picked, also after a restart. */
        fun remember(context: Context, tree: Uri) = context.contentResolver.takePersistableUriPermission(tree, ACCESS)

        /** A document's name as a file name. Marks that Android doesn't allow in one are written as %2F and so on. */
        fun fileName(document: String): String {
            val safe = document.map { if (it in "\\/:*?\"<>|%" || it.code < 32) "%%%02X".format(it.code) else it.toString() }
            val out = StringBuilder()
            // Android allows 255 bytes, and needs a few for the ending and for telling twins apart.
            for (piece in safe) { if ((out.toString() + piece).toByteArray().size > 200) break; out.append(piece) }
            return out.trim().toString() + ENDING
        }

        fun documentName(file: String): String = Regex("%([0-9A-F]{2})").replace(file.removeSuffix(ENDING)) { it.groupValues[1].toInt(16).toChar().toString() }

        fun isText(file: String) = file.endsWith(ENDING, ignoreCase = true) || file.endsWith(".md", ignoreCase = true)

        private const val ENDING = ".txt"
    }
}
