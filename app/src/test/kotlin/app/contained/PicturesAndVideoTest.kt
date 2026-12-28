package app.contained

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import app.contained.core.UnreadableDocument
import app.contained.pictures.PictureMaker
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PicturesAndVideoTest {
    private val app get() = ApplicationProvider.getApplicationContext<ContainedApp>()

    @Test fun picturePromptsAreReadLikeTheOriginalTokenizer() {
        val golden = JSONObject(javaClass.classLoader!!.getResource("tok_golden.json")!!.readText())
        val tokenizer = PictureMaker.tokenizer(app)
        val cases = golden.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val want = case.getJSONArray("body_ids").let { a -> List(a.length(), a::getInt) }
            assertEquals(case.getString("prompt"), want, tokenizer.encode("user\n" + case.getString("prompt")).toList())
        }
    }

    @Test fun picturesAreKeptWithTheirWords() {
        val planes = FloatArray(12) { if (it < 4) 1f else -1f }
        val bitmap = PictureMaker.bitmap(planes, 2)
        assertEquals(Color.RED, bitmap.getPixel(1, 1))
        val store = PictureStore(File(app.filesDir, "pictures"))
        val made = store.add(bitmap, "a red square")
        assertEquals(listOf(made), store.all())
        store.delete(made)
        assertEquals(0, store.all().size)
        assertEquals(0, File(app.filesDir, "pictures").list()!!.size)
    }

    private class FakeWatcher : Watcher {
        var looks = 0
        override suspend fun hear(wav: ByteArray, question: String) = error("no sound in this video")
        override suspend fun see(frame: File, question: String): String { looks++; assertTrue(frame.length() > 0); return "Look $looks." }
        override suspend fun read(question: String): String { assertTrue("Look 1." in question); return "A test film." }
    }

    /** One minute without sound. The picture changes once, at 45 seconds. */
    private fun silentFilm(): Uri {
        val uri = Uri.parse("file:///film.mp4")
        val source = DataSource.toDataSource(app, uri)
        ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_DURATION, "60000")
        ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO, "yes")
        for (second in listOf(1, 16, 31, 46)) {
            val frame = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).apply { eraseColor(if (second < 45) Color.BLUE else Color.WHITE) }
            ShadowMediaMetadataRetriever.addScaledFrame(source, second * 1_000_000L, 896, 896, frame)
        }
        return uri
    }

    @Test fun watchesAVideoAndDescribesOnlyWhatChanged() {
        val watcher = FakeWatcher()
        val times = mutableListOf<Int>()
        val notes = runBlocking { VideoWatcher(app, watcher) { false }.watch(silentFilm(), "film.mp4", { at, _ -> times += at }, {}) }
        assertEquals(listOf(0, 30), times)
        assertEquals(2, watcher.looks)
        assertTrue(notes, "[0:01] Shown: Look 1." in notes && "[0:46] Shown: Look 2." in notes && "A test film." in notes)
    }

    @Test fun stoppingEarlyKeepsWhatWasSeen() {
        val watcher = FakeWatcher()
        var polls = 0
        val notes = runBlocking { VideoWatcher(app, watcher) { watcher.looks > 0 && ++polls > 1 }.watch(silentFilm(), "film.mp4", { _, _ -> }, {}) }
        assertTrue(notes, "Look 1." in notes && "Look 2." !in notes && "was watched" in notes)
        assertThrows(UnreadableDocument::class.java) {
            runBlocking { VideoWatcher(app, FakeWatcher()) { true }.watch(silentFilm(), "film.mp4", { _, _ -> }, {}) }
        }
    }

    @Test fun aSharedVideoEndsUpInTheLibrary() {
        app.watcher = FakeWatcher()
        val vm = MainViewModel(app)
        fun settle() {
            val end = System.currentTimeMillis() + 10_000
            do { org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(20) } while (vm.working != null && System.currentTimeMillis() < end)
        }
        settle()
        org.robolectric.Shadows.shadowOf(android.webkit.MimeTypeMap.getSingleton()).addExtensionMimeTypeMapping("mp4", "video/mp4")
        vm.addFiles(listOf(silentFilm()))
        settle()
        assertEquals(listOf("film.mp4"), vm.docs.map { it.name })
        assertEquals(false, vm.canStop)
    }
}
