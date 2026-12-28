package app.contained

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.core.app.ApplicationProvider
import app.contained.core.Condenser
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Stands in for the phone's own storage provider, with a real folder behind it. Android's DocumentsProvider can't be used for this, since
 * Robolectric sends it a kind of query that it refuses.
 */
class FakeStorage : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, where: String?, args: Array<out String>?) = 0

    private fun file(id: String) = File(base, id.removePrefix("primary:Documents/AI").trimStart('/'))

    override fun query(uri: Uri, projection: Array<out String>?, where: String?, args: Array<out String>?, order: String?): Cursor {
        val id = DocumentsContract.getDocumentId(uri)
        val found = if (uri.lastPathSegment == "children") (file(id).listFiles() ?: throw IllegalArgumentException("Missing file for $id")).map { "$id/${it.name}" to it }
            else listOf(id to file(id))
        return MatrixCursor(projection!!).apply {
            for ((name, f) in found) addRow(columnNames.map {
                when (it) {
                    Document.COLUMN_DOCUMENT_ID -> name
                    Document.COLUMN_DISPLAY_NAME -> f.name
                    Document.COLUMN_SIZE -> f.length()
                    else -> if (f.isDirectory) Document.MIME_TYPE_DIR else "text/plain"
                }
            })
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val uri = extras!!.getParcelable<Uri>("uri")!!
        val id = DocumentsContract.getDocumentId(uri)
        if (method == "android:deleteDocument") { file(id).delete(); return Bundle() }
        // Like Android's: a taken name gets a number, and capitals don't make a name different.
        val name = extras.getString(Document.COLUMN_DISPLAY_NAME)!!
        val taken = (file(id).list() ?: throw IllegalArgumentException("Missing folder")).map { it.lowercase() }
        val free = generateSequence(0) { it + 1 }.map { if (it == 0) name else name.removeSuffix(".txt") + " ($it).txt" }.first { it.lowercase() !in taken }
        File(file(id), free).createNewFile()
        return Bundle().apply { putParcelable("uri", DocumentsContract.buildDocumentUriUsingTree(uri, "$id/$free")) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(DocumentsContract.getDocumentId(uri)), ParcelFileDescriptor.parseMode(mode))

    companion object { lateinit var base: File }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedLibraryTest {
    private val app get() = ApplicationProvider.getApplicationContext<ContainedApp>()
    private val phone = File(System.getProperty("java.io.tmpdir"), "contained-folder-${System.nanoTime()}").apply { mkdirs() }
    private val tree = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "primary:Documents/AI")
    private val folder get() = LibraryFolder(app, tree)
    private fun files() = phone.listFiles()!!.associate { it.name to it.readText() }
    private fun store(name: String) = LibraryStore(app, File(app.filesDir, name)).apply { load() }

    private val article = (1..90).joinToString("\n\n") { "Paragraph number $it says that the workshop keeps sharpening stones in a wooden box near the window." }

    @Before fun storage() {
        FakeStorage.base = phone
        Robolectric.buildContentProvider(FakeStorage::class.java).create(ProviderInfo().apply {
            authority = AUTHORITY
        })
    }

    private fun MainViewModel.settle() {
        val end = System.currentTimeMillis() + 10_000
        do {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        } while (working != null && System.currentTimeMillis() < end)
        assertEquals(null, working)
    }

    @Test fun aNewInstallGetsTheWholeLibraryBackFromTheFolder() {
        val first = store("first")
        first.add("Before: the folder?", "Kept from before.")
        assertEquals(0, first.connect(folder))
        first.add("game/player.gd", "func sprint():\n\tpass")
        first.add("game/player.gd", "func sprint():\n\tspeed = 9")
        assertEquals("Documents/AI", folder.label)
        assertEquals(setOf("Before%3A the folder%3F.txt", "game%2Fplayer.gd.txt"), files().keys)

        val second = store("second")
        assertEquals(2, second.connect(folder))
        assertEquals(setOf("Before: the folder?", "game/player.gd"), second.docs.map { it.name }.toSet())
        assertTrue("speed = 9" in second.index.search("sprint").single().passage.text)
        assertEquals("connecting again changes nothing", 0, second.connect(folder))
        assertEquals(2, phone.list()!!.size)
    }

    @Test fun theFolderFollowsChangesAndNothingIsLostWithoutIt() {
        val store = store("one").also { it.connect(folder) }
        store.add("Wind", "Old words."); store.add("wind", "A name that differs only in capitals.")
        assertEquals(2, phone.list()!!.size)
        store.remove(store.docs.first { it.name == "wind" }.id)
        assertEquals(mapOf("Wind.txt" to "Old words."), files())

        // Changed by hand, dropped in by hand, and deleted by hand.
        File(phone, "Wind.txt").writeText("Edited on the phone.")
        File(phone, "tips.md").writeText("Sharpen at fifteen degrees.")
        File(phone, "photo.jpg").writeText("not text")
        assertEquals(2, store.connect(folder))
        assertEquals(setOf("Wind", "tips.md"), store.docs.map { it.name }.toSet())
        assertEquals("Edited on the phone.", store.text(store.docs.first { it.name == "Wind" }.id))
        File(phone, "Wind.txt").delete()
        store.connect(folder)
        assertEquals("Edited on the phone.", files()["Wind.txt"])

        phone.renameTo(File(phone.path + "-moved"))
        store.add("later", "Saved while the folder was gone.")
        assertTrue(store.folderLost)
        assertEquals(3, store.docs.size)
        File(phone.path + "-moved").renameTo(phone)
        store.connect(folder)
        assertFalse(store.folderLost)
        assertEquals("Saved while the folder was gone.", files()["later.txt"])
    }

    @Test fun longNamesStillFit() {
        val store = store("one").also { it.connect(folder) }
        store.add("w".repeat(300), "First."); store.add("w".repeat(299) + "x", "Second.")
        assertTrue(LibraryFolder.fileName("\u8a9e".repeat(100)).toByteArray().size <= 204)
        assertEquals(setOf("First.", "Second."), files().values.toSet())
        assertTrue(phone.list()!!.all { it.toByteArray().size <= 255 })
    }

    @Test fun everyProjectFindsWhatOneLearnedAndPagesGetCondensed() {
        val vm = MainViewModel(app).apply { settle() }
        vm.chooseFolder(tree); vm.settle()
        assertEquals("Documents/AI", vm.folder)
        app.projects.shared.addFound(listOf(Found("Stones (example.com)", "https://example.com/s", article)))
        val asked = mutableListOf<String>()
        app.condenser = { question -> asked += question; "- The workshop keeps its sharpening stones in a wooden box.\n- The box has 999 stones." }
        vm.condenseNow(); vm.settle()
        assertEquals("Condensed 1 page.", vm.notice)
        assertEquals(2, asked.size)
        val saved = files().getValue("Stones (example.com).txt")
        assertTrue(saved.startsWith("Source: https://example.com/s\nCondensed: "))
        assertTrue(saved.endsWith("\n\n- The workshop keeps its sharpening stones in a wooden box."))
        assertFalse(vm.docs.single().waiting)

        vm.createProject("Another"); vm.settle()
        assertEquals(listOf("Stones (example.com)"), vm.sharedDocs.map { it.name })
        vm.deleteProject(vm.project); vm.settle()
        assertEquals(1, MainViewModel(app).apply { settle() }.sharedDocs.size)
    }

    @Test fun aPageTheModelCantCondenseStaysWhole() {
        val vm = MainViewModel(app).apply { settle() }
        app.projects.shared.addFound(listOf(Found("Stones", "https://example.com/s", article)))
        app.condenser = { "I am a helpful assistant." }
        vm.condenseNow(); vm.settle()
        val text = app.projects.shared.text(vm.docs.single().id)
        assertEquals(Condenser.page("https://example.com/s", article, whole = true), text)
        assertFalse(vm.docs.single().waiting)
    }

    @Test fun aProjectCanHandItsFilesToAll() {
        val vm = MainViewModel(app).apply { settle(); showEverywhere(false) }
        vm.addNote("lease", "Rent is 950."); vm.settle()
        assertEquals(0, vm.sharedDocs.size)
        vm.shareAll(); vm.settle()
        assertEquals(0, vm.projectDocs.size)
        assertEquals(listOf("lease"), vm.sharedDocs.map { it.name })
    }

    private companion object { const val AUTHORITY = "com.android.externalstorage.documents" }
}
