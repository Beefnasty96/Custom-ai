package app.contained

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import app.contained.core.CodeChunker
import app.contained.core.DocumentText
import app.contained.core.Passage
import app.contained.core.SearchIndex
import app.contained.core.TextChunker
import app.contained.core.UnreadableDocument
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** Writes to a side file first, so a crash part-way never leaves a damaged file behind. */
internal fun File.writeSafely(text: String) {
    parentFile?.mkdirs()
    val tmp = File(path + ".tmp")
    tmp.writeText(text)
    if (!tmp.renameTo(this)) error("Couldn't save $name.")
}

internal fun pdfText(input: InputStream): String = PDDocument.load(input).use { PDFTextStripper().getText(it) }

/** Null when there is more than [limit] bytes. */
internal fun InputStream.readAtMost(limit: Int): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(1 shl 16)
    while (true) {
        val n = read(buffer)
        if (n < 0) return out.toByteArray()
        out.write(buffer, 0, n)
        if (out.size() > limit) return null
    }
}

data class FileInfo(val name: String, val size: Long)

fun Context.fileInfo(uri: Uri): FileInfo {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) return FileInfo(c.getString(0) ?: "file", if (c.isNull(1)) -1 else c.getLong(1))
    }
    return FileInfo(uri.lastPathSegment ?: "file", -1)
}

data class LibraryDoc(val id: String, val name: String, val chars: Int, val addedAt: Long)

/** The knowledge library: one text file per document plus a small index file. Call off the main thread. */
class LibraryStore(private val context: Context, private val dir: File) {
    init { dir.mkdirs() }

    private val listing = File(dir, "index.json")
    private val chunker = TextChunker()

    @Volatile var docs: List<LibraryDoc> = emptyList(); private set
    @Volatile var index = SearchIndex(emptyList()); private set

    @Synchronized fun load() {
        docs = if (!listing.exists()) emptyList() else JSONArray(listing.readText()).objects().map {
            LibraryDoc(it.getString("id"), it.getString("name"), it.getInt("chars"), it.getLong("addedAt"))
        }.filter { textFile(it.id).exists() }
        rebuild()
    }

    /** Adds a document, replacing any with the same name so that re-adding a file updates it. */
    fun add(name: String, text: String) {
        if (text.isBlank()) {
            throw UnreadableDocument("No text found in $name. If it's a scan or a photo, the app can't read it yet.")
        }
        addAll(mapOf(name to text))
    }

    /** Adds pages from the web and returns the ids they were given. */
    fun addFound(pages: List<Found>): Set<String> {
        if (pages.isEmpty()) return emptySet()
        val texts = pages.associate { it.name to it.text }
        addAll(texts)
        return docs.filter { it.name in texts }.map { it.id }.toSet()
    }

    /** Returns how many documents came out of the file: one, or many for a zip. */
    fun addFile(uri: Uri): Int {
        val info = context.fileInfo(uri)
        val open = { context.contentResolver.openInputStream(uri) ?: throw UnreadableDocument("Couldn't open ${info.name}.") }
        if (info.name.endsWith(".zip", ignoreCase = true)) return open().use(::addZip)
        if (info.size > MAX_FILE_BYTES) throw UnreadableDocument("${info.name} is over 50 MB.")
        add(info.name, open().use { extract(info.name, it) })
        return 1
    }

    @Synchronized fun remove(id: String) {
        docs = docs.filter { it.id != id }
        save()
        textFile(id).delete()
    }

    fun text(id: String): String = textFile(id).readText()

    @Synchronized fun export(out: OutputStream) = ZipOutputStream(out).use { zip ->
        docs.forEach { doc ->
            zip.putNextEntry(ZipEntry(doc.name + BACKUP_SUFFIX))
            zip.write(text(doc.id).toByteArray())
            zip.closeEntry()
        }
    }

    /** Takes a backup made by [export], or any zip of code and text such as a GitHub download. */
    fun addZip(input: InputStream): Int {
        val found = LinkedHashMap<String, String>()
        var total = 0L
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name.removeSuffix(BACKUP_SUFFIX)
                val readable = name != entry.name || CodeChunker.handles(name) ||
                    name.substringAfterLast('.', "").lowercase() in ZIP_TEXT
                if (entry.isDirectory || !readable) continue
                val bytes = zip.readAtMost(MAX_ENTRY_BYTES) ?: continue
                total += bytes.size
                if (total > MAX_FILE_BYTES) throw UnreadableDocument("That zip holds over 50 MB of text.")
                val text = try { DocumentText.plain(bytes) } catch (_: UnreadableDocument) { continue }
                if (text.isNotBlank()) found[name] = text
            }
        }
        if (found.isEmpty()) throw UnreadableDocument("No code or text files found in that zip.")
        addAll(found)
        return found.size
    }

    @Synchronized private fun addAll(texts: Map<String, String>) {
        val old = docs.filter { it.name in texts }
        val added = texts.map { (name, text) ->
            LibraryDoc(UUID.randomUUID().toString(), name, text.length, System.currentTimeMillis())
                .also { textFile(it.id).writeSafely(text) }
        }
        docs = added + (docs - old.toSet())
        save()
        old.forEach { textFile(it.id).delete() }
    }

    private fun save() {
        listingOnly()
        rebuild()
    }

    private fun listingOnly() = listing.writeSafely(
        JSONArray(docs.map {
            JSONObject().put("id", it.id).put("name", it.name).put("chars", it.chars).put("addedAt", it.addedAt)
        }).toString(),
    )

    private fun rebuild() {
        index = SearchIndex(docs.flatMap { d ->
            val text = text(d.id)
            (if (CodeChunker.handles(d.name)) CodeChunker.split(text) else chunker.split(text)).mapIndexed { i, t -> Passage(d.id, d.name, i, t) }
        })
    }

    private fun textFile(id: String) = File(dir, "$id.txt")

    private fun extract(name: String, input: InputStream): String = when (name.substringAfterLast('.', "").lowercase()) {
        "pdf" -> pdfText(input)
        "docx" -> DocumentText.docx(input)
        else -> DocumentText.plain(input.readBytes())
    }

    private companion object {
        const val MAX_FILE_BYTES = 50L * 1024 * 1024
        const val MAX_ENTRY_BYTES = 2 * 1024 * 1024
        const val BACKUP_SUFFIX = ".contained.txt"
        val ZIP_TEXT = setOf("md", "txt", "rst", "csv", "json", "cfg", "godot", "tscn")
    }
}

data class ChatMessage(val fromUser: Boolean, val text: String, val sources: List<String> = emptyList(), val image: String? = null)

data class Chat(val id: String, val messages: List<ChatMessage>, val updatedAt: Long) {
    val title: String get() = messages.firstOrNull { it.fromUser }?.text?.take(60) ?: "New chat"
}

class ChatStore(private val dir: File) {
    init { dir.mkdirs() }

    fun all(): List<Chat> = dir.listFiles { f -> f.extension == "json" }.orEmpty()
        .mapNotNull { f -> runCatching { read(f) }.getOrNull() }.sortedByDescending { it.updatedAt }

    fun save(chat: Chat) = File(dir, "${chat.id}.json").writeSafely(
        JSONObject().put("updatedAt", chat.updatedAt).put("messages", JSONArray(chat.messages.map {
            JSONObject().put("user", it.fromUser).put("text", it.text)
                .put("sources", JSONArray(it.sources)).putOpt("image", it.image)
        })).toString(),
    )

    fun delete(id: String) { File(dir, "$id.json").delete() }

    private fun read(f: File): Chat {
        val o = JSONObject(f.readText())
        return Chat(f.nameWithoutExtension, o.getJSONArray("messages").objects().map { m ->
            val s = m.getJSONArray("sources")
            ChatMessage(m.getBoolean("user"), m.getString("text"), List(s.length(), s::getString),
                m.optString("image").ifEmpty { null })
        }, o.getLong("updatedAt"))
    }
}

data class Picture(val file: File, val prompt: String) {
    val isVideo get() = file.extension == "mp4"
}

/** Pictures and videos the app made, each beside a text file holding its description. */
class PictureStore(private val dir: File) {
    fun all(): List<Picture> = dir.listFiles { f -> f.extension == "png" || f.extension == "mp4" }.orEmpty().sortedByDescending { it.name }
        .map { Picture(it, runCatching { words(it).readText() }.getOrDefault("")) }

    fun add(bitmap: Bitmap, prompt: String) = add("png", prompt) { file ->
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** [write] fills a side file first, so a half-made video never shows up. */
    fun add(extension: String, prompt: String, write: (File) -> Unit): Picture {
        dir.mkdirs()
        val file = File(dir, "${System.currentTimeMillis()}.$extension")
        val part = File(dir, "making.part")
        try {
            write(part)
            words(file).writeSafely(prompt)
            if (!part.renameTo(file)) error("Couldn't save it.")
        } finally {
            part.delete()
        }
        return Picture(file, prompt)
    }

    fun delete(p: Picture) { p.file.delete(); words(p.file).delete() }

    private fun words(file: File) = File(dir, file.nameWithoutExtension + ".txt")
}

private fun JSONArray.objects() = List(length(), ::getJSONObject)
