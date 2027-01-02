package app.contained

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import app.contained.core.UnreadableDocument
import app.contained.core.WebQuery
import app.contained.core.WebSource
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
        val store = LibraryStore(context, File(context.filesDir, "library")).apply { load() }
        store.add("lease.pdf", "Rent is 900 a month.")
        store.add("lease.pdf", "Rent is 950 a month.")
        store.add("a/b: notes", "Boiler pressure is 1.5 bar.")
        assertEquals(2, store.docs.size)

        val reopened = LibraryStore(context, File(context.filesDir, "library")).apply { load() }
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
        val store = LibraryStore(context, File(context.filesDir, "library")).apply { load() }
        assertEquals(1, store.addZip(zip(5)))
        assertEquals(1, store.addZip(zip(9)))
        assertEquals(1, store.docs.size)
        assertEquals("func sprint():\n\tspeed = 9", store.index.search("sprint speed").first().passage.text)
    }

    @Test fun emptyDocumentsAreRefused() {
        val store = LibraryStore(context, File(context.filesDir, "library")).apply { load() }
        assertThrows(UnreadableDocument::class.java) { store.add("scan.pdf", "  \n") }
        assertEquals(0, store.docs.size)
    }

    @Test fun chatsSurviveReopening() {
        val chat = Chat("one", listOf(ChatMessage(true, "Hi"), ChatMessage(false, "Hello", listOf("lease.pdf"))), 5)
        ChatStore(File(context.filesDir, "chats")).save(chat)
        assertEquals(listOf(chat), ChatStore(File(context.filesDir, "chats")).all())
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
        val store = LibraryStore(context, File(context.filesDir, "library")).apply { load() }
        store.addFile(android.net.Uri.fromFile(file))
        assertEquals("manual.pdf", store.index.search("alarm reset").first().passage.docName)
    }
}

/** Answers from memory, in the shapes that Wikipedia and Read the Docs use. */
private class FakeWeb(context: Context) : WebClient(context) {
    var connected = true
    var refuseSearch = false
    val asked = mutableListOf<String>()
    val broken = mutableSetOf<String>()
    var lastHeaders = emptyMap<String, String>()
    override fun online() = connected
    override fun <T> request(url: String, send: String?, headers: Map<String, String>, read: (String, ByteArray, java.nio.charset.Charset) -> T): T {
        asked += url
        lastHeaders = headers
        if (refuseSearch && "tavily" in url) throw SearchRefused("Tavily didn't accept your web search key.")
        if (url in broken) throw java.io.IOException("down")
        val (type, body) = when {
            "list=search" in url -> "application/json" to """{"query":{"search":[{"title":"External ballistics"}]}}"""
            "prop=extracts" in url -> "application/json" to """{"query":{"pages":[{"title":"External ballistics","extract":"Bullet drop is caused by gravity."}]}}"""
            "tavily.com/usage" in url -> "application/json" to """{"key":{"usage":150,"limit":null},"account":{"plan_usage":1500,"plan_limit":15000}}"""
            "tavily" in url -> "application/json" to """{"results":[{"title":"Wind drift","url":"https://www.example.com/wind","content":"short","raw_content":"Wind pushes the bullet sideways."},{"title":"Only a summary","url":"https://b.example/x","content":"A summary.","raw_content":null}]}"""
            "/_/api/v3/search" in url -> "application/json" to """{"results":[{"title":"C# signals","path":"/en/stable/tutorials/scripting/c_sharp/c_sharp_signals.html"},{"title":"Signals","path":"/en/stable/signals.html","domain":"https://docs.godotengine.org"}]}"""
            else -> "text/html; charset=utf-8" to "<title>Signals</title><main>Nodes emit signals to tell others that something happened.</main>"
        }
        return read(type, body.toByteArray(), Charsets.UTF_8)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProjectsAndWebTest {
    private val app get() = ApplicationProvider.getApplicationContext<ContainedApp>()

    private fun MainViewModel.settle() {
        val end = System.currentTimeMillis() + 10_000
        do {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        } while (working != null && System.currentTimeMillis() < end)
        assertEquals(null, working)
    }

    @Test fun versionOneDataBecomesTheFirstProject() {
        LibraryStore(app, File(app.filesDir, "library")).apply { load(); add("lease.pdf", "Rent is 950.") }
        ChatStore(File(app.filesDir, "chats")).save(Chat("one", listOf(ChatMessage(true, "Hi")), 5))
        app.getSharedPreferences("settings", 0).edit().putString("instructions", "Be brief.").commit()
        val vm = MainViewModel(app).apply { settle() }
        vm.showEverywhere(false)
        assertEquals(listOf("lease.pdf"), vm.docs.map { it.name })
        assertEquals(listOf("one"), vm.chats.map { it.id })
        assertEquals("Be brief.", vm.project.instructions)
        assertEquals("lease.pdf", MainViewModel(app).apply { settle() }.docs.single().name)
    }

    @Test fun projectsKeepTheirThingsApart() {
        app.web = FakeWeb(app).apply { connected = false }
        val vm = MainViewModel(app).apply { settle() }
        vm.showEverywhere(false)
        vm.addNote("home", "Boiler notes"); vm.settle()
        vm.createProject("Loot Shoot"); vm.settle()
        assertEquals(0, vm.docs.size)
        vm.addNote("game", "Enemy notes"); vm.settle()
        vm.changeInstructions("Write GDScript.")
        vm.openProject(vm.projects.first()); vm.settle()
        assertEquals(listOf("home"), vm.docs.map { it.name })
        vm.deleteProject(vm.projects.last()); vm.settle()
        assertEquals(listOf("General"), MainViewModel(app).projects.map { it.name })
    }

    @Test fun topicsWaitForAConnectionThenFillTheLibrary() {
        val web = FakeWeb(app).apply { connected = false }
        app.web = web
        val vm = MainViewModel(app).apply { settle() }
        vm.addTopic("Godot ballistics", setOf(WebSource.WIKIPEDIA, WebSource.GODOT_DOCS)); vm.settle()
        assertEquals(0, vm.docs.size)
        assertEquals(0L, app.projects.all().single().topics.single().learnedAt)
        web.connected = true
        vm.learnWaitingTopics(); vm.settle()
        assertEquals(setOf("External ballistics (Wikipedia)", "Signals (Godot docs)"), vm.docs.map { it.name }.toSet())
        assertTrue(vm.project.topics.single().learnedAt > 0)
        web.asked.clear()
        vm.learnWaitingTopics(); vm.settle()
        assertEquals(0, web.asked.size)
    }

    @Test fun nothingIsRequestedWithTheWebSwitchedOff() {
        val web = FakeWeb(app)
        app.web = web
        val vm = MainViewModel(app).apply { settle() }
        vm.changeUseWeb(false)
        vm.addTopic("ballistics", setOf(WebSource.WIKIPEDIA)); vm.settle()
        vm.addLink("https://example.org/x"); vm.settle()
        assertEquals(0, web.asked.size)
        assertEquals(0, vm.docs.size)
    }

    @Test fun wholeWebSearchWorksWithAndWithoutAKey() {
        val web = FakeWeb(app)
        val found = web.find(WebQuery(WebSource.WHOLE_WEB, "wind drift"), 3)
        assertEquals(listOf("Wind drift (example.com)", "Only a summary (b.example)"), found.map { it.name })
        assertTrue("sideways" in found[0].text && "A summary." in found[1].text)
        assertEquals(mapOf("X-Tavily-Access-Mode" to "keyless"), web.lastHeaders)
        web.searchKey = " tvly-abc "
        web.find(WebQuery(WebSource.WHOLE_WEB, "wind drift"), 3)
        assertEquals(mapOf("Authorization" to "Bearer tvly-abc"), web.lastHeaders)
    }

    @Test fun aSavedKeyIsCheckedAndABadOneIsReported() {
        val web = FakeWeb(app)
        app.web = web
        val vm = MainViewModel(app).apply { settle() }
        fun status(): String? {
            val end = System.currentTimeMillis() + 10_000
            do { org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(20) }
            while (vm.keyStatus == "Checking the key with Tavily" && System.currentTimeMillis() < end)
            return vm.keyStatus
        }
        vm.changeSearchKey(" tvly-abc ")
        assertEquals("Tavily accepted this key. 1,500 of 15,000 credits are used for this month.", status())
        assertEquals(mapOf("Authorization" to "Bearer tvly-abc"), web.lastHeaders)
        web.refuseSearch = true
        vm.checkSearchKey()
        assertTrue(status()!!.startsWith("Tavily didn't accept this key."))
        vm.addTopic("wind", setOf(WebSource.WIKIPEDIA, WebSource.WHOLE_WEB)); vm.settle()
        assertEquals("Learned 1 page on wind. Tavily didn't accept your web search key.", vm.notice)
        web.connected = false
        vm.checkSearchKey()
        assertTrue("offline" in status()!!)
    }

    @Test fun savesALink() {
        app.web = FakeWeb(app)
        val vm = MainViewModel(app).apply { settle() }
        vm.addShared("", "Signals https://www.example.org/x"); vm.settle()
        assertEquals("Signals (example.org)", vm.docs.single().name)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiTest {
    init {
        org.robolectric.shadows.ShadowBuild.setSystemOnChipModel("SM8550")
        // Android's factory holds on to the first app it sees, which here is the one of the test before.
        androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("_instance").apply { isAccessible = true }.set(null, null)
    }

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

    @Test fun roleplayHasItsOwnProjectAndModel() {
        val app = rule.activity.application as ContainedApp
        val seen = mutableListOf<Pair<String, List<app.contained.core.Turn>>>()
        app.storyteller = { scene, turns, onText -> seen += scene to turns; onText("*Alex looks up.* Hey"); onText(if (turns.last().text == "Bad") "She is 16 years old" else "*Alex looks up.* Hey you.") }
        rule.activityRule.scenario.onActivity { androidx.lifecycle.ViewModelProvider(it)[MainViewModel::class.java].createProject("Evening", roleplay = true) }
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Download over Wi-Fi, 4.9 GB").fetchSemanticsNodes().isNotEmpty() }
        shot("roleplay-setup")
        // A file of the right length that takes no space.
        java.io.RandomAccessFile(File(app.storyModel.dir, StoryTeller.FILE.name), "rw").use { it.setLength(StoryTeller.FILE.bytes) }
        rule.onNodeWithText("Library").performClick()
        rule.onNodeWithText("Settings").performClick()
        rule.onNodeWithText("Chat").performClick()
        repeat(20) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(50) } // Settings looks at the files again.
        rule.waitUntil(10_000) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); rule.onAllNodesWithText("Message").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Photo").assertDoesNotExist()
        rule.onNodeWithText("Web on").assertDoesNotExist()
        fun say(text: String) { rule.onNodeWithText("Message").performTextInput(text); rule.onNodeWithText("Send").performClick(); rule.waitForIdle() }
        // Words that start a picture in other projects are only words here.
        say("Draw a picture of the bar")
        rule.waitUntil(10_000) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); rule.onAllNodesWithText("*Alex looks up.* Hey you.").fetchSemanticsNodes().isNotEmpty() }
        shot("roleplay")
        rule.onNodeWithText("Save to library").assertDoesNotExist()
        assertTrue("18 or older" in seen.single().first && "Alex" in seen.single().first)
        say("She is 17 years old")
        assertEquals(1, seen.size)
        say("Bad")
        rule.waitUntil(10_000) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); seen.size == 2 }
        rule.waitForIdle()
        rule.onNodeWithText("16 years old", substring = true).assertDoesNotExist()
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
        rule.onNodeWithText("Choose a folder").assertExists()
        shot("library")
        rule.onNodeWithText("Learn from the web").performClick()
        rule.onNodeWithText("Learn it").assertExists()
        shot("learn")
        rule.onNodeWithText("Create").performClick()
        rule.onNodeWithText("Download the picture model, 4.3 GB").assertExists()
        rule.onNodeWithText("Video").performClick()
        rule.onNodeWithText("5 seconds").assertExists()
        rule.onNodeWithText("Download the video model, 5.5 GB").assertExists()
        shot("create")
        rule.onNodeWithText("Settings").performClick()
        rule.onNodeWithText("Use my library in answers").assertExists()
        rule.onNodeWithText("Use the web when online").assertExists()
        shot("settings")
    }
}
