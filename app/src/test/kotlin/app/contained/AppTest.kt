package app.contained

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import app.contained.core.UnreadableDocument
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StorageTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun libraryKeepsReplacesRemovesAndRestores() {
        val store = LibraryStore(context).apply { load() }
        store.add("lease.pdf", "Rent is 900 a month.")
        store.add("lease.pdf", "Rent is 950 a month.")
        store.add("a/b: notes", "Boiler pressure is 1.5 bar.")
        assertEquals(2, store.docs.size)

        val reopened = LibraryStore(context).apply { load() }
        assertTrue("950" in reopened.index.search("how much is the rent").first().passage.text)

        val backup = ByteArrayOutputStream().also(reopened::export).toByteArray()
        reopened.docs.toList().forEach { reopened.remove(it.id) }
        assertEquals(0, reopened.index.size)
        assertEquals(2, reopened.addZip(backup.inputStream()))
        assertEquals(1, reopened.index.search("boiler").size)
    }

    @Test fun codeZipBringsInOnlyReadableFilesAndUpdates() {
        fun zip(speed: Int) = ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use {
                it.putNextEntry(java.util.zip.ZipEntry("game/player.gd")); it.write("func sprint():\n\tspeed = $speed\n".toByteArray())
                it.putNextEntry(java.util.zip.ZipEntry("game/icon.png")); it.write(byteArrayOf(1, 2, 3))
            }
        }.toByteArray().inputStream()
        val store = LibraryStore(context).apply { load() }
        assertEquals(1, store.addZip(zip(5)))
        assertEquals(1, store.addZip(zip(9)))
        assertEquals(1, store.docs.size)
        assertEquals("func sprint():\n\tspeed = 9", store.index.search("sprint speed").first().passage.text)
    }

    @Test fun emptyDocumentsAreRefused() {
        val store = LibraryStore(context).apply { load() }
        assertThrows(UnreadableDocument::class.java) { store.add("scan.pdf", "  \n") }
        assertEquals(0, store.docs.size)
    }

    @Test fun chatsSurviveReopening() {
        val chat = Chat("one", listOf(ChatMessage(true, "Hi"), ChatMessage(false, "Hello", listOf("lease.pdf"))), 5)
        ChatStore(context).save(chat)
        assertEquals(listOf(chat), ChatStore(context).all())
    }

    @Test fun readsPdf() {
        val file = File(context.cacheDir, "manual.pdf")
        PDDocument().use { pdf ->
            val page = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, page).use {
                it.beginText(); it.setFont(PDType1Font.HELVETICA, 12f); it.newLineAtOffset(50f, 700f)
                it.showText("Reset the alarm with code seven"); it.endText()
            }
            pdf.save(file)
        }
        val store = LibraryStore(context).apply { load() }
        store.addFile(android.net.Uri.fromFile(file))
        assertEquals("manual.pdf", store.index.search("alarm reset").first().passage.docName)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private fun shot(name: String) {
        rule.waitForIdle()
        rule.activityRule.scenario.onActivity { activity ->
            val view = activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))
            File(System.getProperty("java.io.tmpdir"), "contained-$name.png").outputStream()
                .use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun setupThenAddANoteAndASharedText() {
        rule.onNodeWithText("Add a model to start").assertExists()
        shot("setup")
        rule.onNodeWithText("Library").performClick()
        rule.onNodeWithText("Write a note").performClick()
        rule.onNodeWithText("Title (optional)").performTextInput("Boiler")
        rule.onNodeWithText("Text").performTextInput("Pressure should be 1.5 bar.")
        rule.onNodeWithText("Save").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Boiler").fetchSemanticsNodes().isNotEmpty() }
        rule.activityRule.scenario.onActivity {
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(
                it, Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_SUBJECT, "Shared").putExtra(Intent.EXTRA_TEXT, "From another app"))
        }
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Shared").fetchSemanticsNodes().isNotEmpty() }
        shot("library")
        rule.onNodeWithText("Settings").performClick()
        rule.onNodeWithText("Use my library in answers").assertExists()
        shot("settings")
    }
}
