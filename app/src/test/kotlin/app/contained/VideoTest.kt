package app.contained

import app.contained.videos.ClipFile
import app.contained.videos.ClipLength
import app.contained.videos.ClipPainter
import app.contained.videos.FrameJoiner
import app.contained.videos.VideoMath
import java.nio.ByteBuffer
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VideoTest {
    private val short = ClipLength.SHORT.math
    private val long = ClipLength.LONG.math

    @Test fun gridsMatchTheCompiledModels() {
        assertEquals(640, short.points)
        assertEquals(2560, long.points)
        assertEquals(listOf(0), short.windows)
        assertEquals(listOf(0, 2, 4, 6, 8, 10, 12), long.windows)
    }

    @Test fun positionsStartFlatAndStayOnTheCircle() {
        val (cosines, sines) = short.positions()
        assertEquals(1f, cosines[0])
        assertEquals(0f, sines[0])
        // The first point sits at zero in time and space, which is minus a quarter turn at the slowest speed.
        assertEquals(-1f, sines[1], 1e-6f)
        for (i in cosines.indices step 997) assertEquals(1f, cosines[i] * cosines[i] + sines[i] * sines[i], 1e-5f)
    }

    @Test fun decoderInputKeepsEveryPointInItsPlace() {
        val latent = FloatArray(long.points * VideoMath.DEPTH) { (it % VideoMath.DEPTH) * 10_000f + it / VideoMath.DEPTH }
        val ready = long.forDecoder(latent, FloatArray(VideoMath.DEPTH), FloatArray(VideoMath.DEPTH) { 1 / 0.975f }, Random(1))
        val window = long.window(ready, 2)
        val plane = long.rows * long.columns
        assertEquals(VideoMath.DEPTH * 4 * plane, window.size)
        // Depth 5, second moment of the window, point 7: moment 3 of the clip.
        assertEquals(50_000f + 3 * plane + 7, window[(5 * 4 + 1) * plane + 7], 0.5f)
    }

    @Test fun windowsJoinIntoTheWholeClip() {
        val shades = mutableListOf<Int>()
        val joiner = FrameJoiner(2, 2) { frame -> shades += frame[3] and 255 }
        for (w in long.windows) joiner.add(FloatArray(3 * 25 * 4) { w / 6f - 1 }, last = w == long.windows.last())
        assertEquals(121, shades.size)
        assertEquals(shades.sorted(), shades)
        assertEquals(0, shades.first())
        assertEquals(255, shades.last())
    }

    @Test fun coloursAreWrittenTheWayVideoStoresThem() {
        fun plane(row: Int, step: Int) = ClipFile.Plane(ByteBuffer.allocate(64), row, step)
        fun at(p: ClipFile.Plane, i: Int) = p.data.get(i).toInt() and 255
        val (y, u, v) = Triple(plane(8, 1), plane(8, 2), plane(8, 2))
        // Left half red, right half white.
        ClipFile.toYuv(IntArray(8) { if (it % 4 < 2) 0xFFFF0000.toInt() else -1 }, 4, 2, y, u, v)
        assertArrayEquals(intArrayOf(63, 63, 235, 235), IntArray(4) { at(y, 8 + it) })
        assertEquals(240, at(v, 0))
        assertEquals(102, at(u, 0))
        assertEquals(128, at(u, 2))
        assertEquals(128, at(v, 2))
    }

    @Test fun noiseIsEven() {
        val noise = VideoMath.noise(100_000, Random(3))
        assertEquals(0.0, noise.average(), 0.02)
        assertEquals(1.0, noise.sumOf { it * it.toDouble() } / noise.size, 0.02)
        assertTrue(noise.all { it.isFinite() })
    }

    /** The stand-ins carry the names of the real files, so a name the app gets wrong fails here too. */
    @Test fun handsTheModelsPartsWhatTheyAskFor() {
        fun film(refuse: String?): Pair<List<IntArray>, List<String>> {
            val opened = mutableListOf<String>()
            val frames = mutableListOf<IntArray>()
            var refused = false
            val painter = ClipPainter(ClipLength.SHORT.math, FloatArray(128), FloatArray(128) { 1f }, refuse != "all", {}) { part ->
                opened += part
                if (part == refuse && !refused) { refused = true; throw ai.onnxruntime.OrtException("full") }
                val name = "videos/" + (if (part == "decoder") part else "short$part") + ".onnx"
                ai.onnxruntime.OrtEnvironment.getEnvironment().createSession(javaClass.classLoader!!.getResourceAsStream(name)!!.readBytes())
            }
            painter.paint(FloatArray(10 * ClipPainter.WORD_SIZE) { it % 7 * 0.1f }, 5, {}, frames::add)
            return frames to opened
        }
        val (kept, once) = film(null)
        assertEquals(25, kept.size)
        assertEquals(listOf("0", "1", "2", "3", "decoder"), once)
        for (refuse in listOf("2", "all")) {
            val (frames, opened) = film(refuse)
            assertTrue(opened.size > 32)
            kept.zip(frames).forEach { (a, b) -> assertArrayEquals(a, b) }
        }
    }
}
