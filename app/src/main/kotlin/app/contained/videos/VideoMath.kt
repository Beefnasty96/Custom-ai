package app.contained.videos

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * The arithmetic around the LTX-Video model, which works on a small grid of 128-number points:
 * one for every 32 by 32 pixels, and one for the first frame and then every 8 frames.
 */
class VideoMath(val width: Int, val height: Int, val frames: Int) {
    val columns = width / 32
    val rows = height / 32
    val times = (frames - 1) / 8 + 1
    val points = times * rows * columns

    /** Where each point sits in time and space, as the cosines and sines of 1024 angles. */
    fun positions(): Pair<FloatArray, FloatArray> {
        val cosines = FloatArray(points * ANGLES)
        val sines = FloatArray(points * ANGLES)
        val speeds = DoubleArray(ANGLES / 3) { 10_000.0.pow(it / (ANGLES / 3 - 1.0)) * PI / 2 }
        var p = 0
        for (t in 0 until times) for (r in 0 until rows) for (c in 0 until columns) {
            val place = doubleArrayOf(maxOf(0, t * 8 - 7) / (RATE * 20.0), r * 32 / 2048.0, c * 32 / 2048.0)
            // The angles don't divide evenly by three, so the first is left at zero.
            cosines[p] = 1f
            for (i in speeds.indices) for (axis in 0..2) {
                val angle = speeds[i] * (place[axis] * 2 - 1)
                cosines[p + 1 + i * 3 + axis] = cos(angle).toFloat()
                sines[p + 1 + i * 3 + axis] = sin(angle).toFloat()
            }
            p += ANGLES
        }
        return cosines to sines
    }

    /** How much noise is left, told to the model for every point. */
    fun progress(noise: Float): FloatArray {
        val one = FloatArray(256) { i ->
            val angle = noise * 1000.0 * 10_000.0.pow(-(i % 128) / 128.0)
            (if (i < 128) cos(angle) else sin(angle)).toFloat()
        }
        return FloatArray(points * 256) { one[it % 256] }
    }

    /** Points in reading order become the decoder's layout, with the scale it was trained on and a little fresh noise. */
    fun forDecoder(latent: FloatArray, mean: FloatArray, spread: FloatArray, random: Random): FloatArray {
        val fresh = noise(latent.size, random)
        val out = FloatArray(latent.size)
        for (p in 0 until points) for (k in 0 until DEPTH) {
            val at = k * points + p
            out[at] = (latent[p * DEPTH + k] * spread[k] + mean[k]) * (1 - TOUCH_UP) + fresh[at] * TOUCH_UP
        }
        return out
    }

    /** Four moments of the clip, starting at [start], from what [forDecoder] gave. */
    fun window(decoderInput: FloatArray, start: Int): FloatArray {
        val plane = rows * columns
        val out = FloatArray(DEPTH * WINDOW * plane)
        for (k in 0 until DEPTH) {
            val from = (k * times + start) * plane
            decoderInput.copyInto(out, k * WINDOW * plane, from, from + WINDOW * plane)
        }
        return out
    }

    /** The decoder sees four moments at a time. Longer clips overlap by two, so joins can be blended. */
    val windows: List<Int> get() = (0..times - WINDOW step 2).toList()

    companion object {
        const val DEPTH = 128
        const val ANGLES = 1024
        const val RATE = 24
        const val WINDOW = 4
        const val WINDOW_FRAMES = 25
        const val DECODE_AT = 0.05f
        private const val TOUCH_UP = 0.025f

        /** The eight steps this fast version of the model was trained for. */
        val STEPS = floatArrayOf(1f, 0.9937f, 0.9875f, 0.9812f, 0.975f, 0.9094f, 0.725f, 0.4219f, 0f)

        fun noise(count: Int, random: Random): FloatArray {
            val out = FloatArray(count)
            for (i in 0 until count step 2) {
                val size = sqrt(-2 * ln(1 - random.nextDouble()))
                val turn = 2 * PI * random.nextDouble()
                out[i] = (size * cos(turn)).toFloat()
                if (i + 1 < count) out[i + 1] = (size * sin(turn)).toFloat()
            }
            return out
        }
    }
}

/** Joins decoded windows into finished frames, fading from one window to the next where they overlap. */
class FrameJoiner(private val width: Int, private val height: Int, private val onFrame: (IntArray) -> Unit) {
    private var held = emptyList<FloatArray>()

    /** [video] is all red frames, then green, then blue, from -1 to 1. */
    fun add(video: FloatArray, last: Boolean) {
        val plane = width * height
        val count = VideoMath.WINDOW_FRAMES
        fun at(f: Int, c: Int, p: Int): Float {
            val new = video[(c * count + f) * plane + p]
            if (f >= held.size) return new
            val share = (f + 1f) / (held.size + 1)
            return new * share + held[f][c * plane + p] * (1 - share)
        }
        val overlap = if (last) 0 else count - 2 * 8
        for (f in 0 until count - overlap) onFrame(IntArray(plane) { p ->
            fun level(c: Int) = Math.round((at(f, c, p) / 2 + 0.5f) * 255).coerceIn(0, 255)
            (0xFF shl 24) or (level(0) shl 16) or (level(1) shl 8) or level(2)
        })
        held = List(overlap) { i -> FloatArray(plane * 3) { video[(it / plane * count + count - overlap + i) * plane + it % plane] } }
    }
}
