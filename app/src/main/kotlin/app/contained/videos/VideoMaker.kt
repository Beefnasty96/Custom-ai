package app.contained.videos

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
import app.contained.ModelDownload
import app.contained.ModelFile
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject

private const val MODEL = "https://huggingface.co/timmyboy26/LTX-Video-2B-0.9.8-distilled-QNN/resolve/main/v73"
private val TEXT_MODEL = ModelFile("t5xxl-q4.gguf", "https://huggingface.co/calcuis/ltxv-gguf/resolve/main/t5xxl_fp16-q4_0.gguf", 2_896_123_072)
private val DECODER = ModelFile("decoder.bin", "$MODEL/ltxv_vae_512x320x25.bin", 635_607_096)

/** [painter] starts the names of this length's own files. [together] is whether all four parts fit on the AI chip at once. */
enum class ClipLength(val label: String, internal val math: VideoMath, internal val painter: String, internal val together: Boolean, web: String, sizes: List<Long>) {
    SHORT("1 second", VideoMath(512, 320, 25), "short", true, MODEL, listOf(532_620_128, 489_185_184, 489_185_184, 490_160_456)),
    LONG("5 seconds", VideoMath(512, 320, 121), "long", false, "$MODEL/512x320x121", listOf(670_376_800, 658_608_032, 658_644_896, 666_136_904));

    val files: List<ModelFile> = listOf(TEXT_MODEL, DECODER) + sizes.mapIndexed { i, bytes -> ModelFile("$painter$i.bin", "$web/ltxv_chunk$i.bin", bytes) }
}

/** Makes a short clip from words. The text model uses the main processor, and the rest uses the phone's AI chip. */
class VideoMaker(private val context: Context, private val model: ModelDownload) {
    @Volatile var stopped = false

    fun make(prompt: String, length: ClipLength, seed: Long, careful: Boolean, onStep: (String) -> Unit, onFrame: (IntArray) -> Unit) {
        for (name in context.assets.list("videos").orEmpty().filter { it.endsWith(".onnx") }) {
            context.assets.open("videos/$name").use { from -> File(model.dir, name).outputStream().use(from::copyTo) }
        }
        val scale = JSONObject(context.assets.open("videos/scale.json").reader().use { it.readText() })
        onStep("Reading your description")
        val words = TextReader.read(File(model.dir, TEXT_MODEL.name), prompt, ClipPainter.WORDS)
        check()
        // The AI chip's own code is found through this. It has to be set before the chip is first used.
        Os.setenv("ADSP_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir, true)
        ClipPainter(length.math, scale.getJSONArray("mean").floats(), scale.getJSONArray("spread").floats(), length.together && !careful, ::check) { part ->
            OrtSession.SessionOptions().use { options ->
                options.addQnn(mapOf("backend_path" to "libQnnHtp.so", "htp_performance_mode" to "burst"))
                OrtEnvironment.getEnvironment().createSession(File(model.dir, (if (part == "decoder") part else length.painter + part) + ".onnx").path, options)
            }
        }.paint(words, seed, onStep, onFrame)
    }

    private fun check() { if (stopped) throw CancellationException() }

    private fun JSONArray.floats() = FloatArray(length()) { getDouble(it).toFloat() }

    companion object {
        /** The model is compiled for one chip. This is the one in the Galaxy S23 Ultra. */
        val supported: Boolean get() = Build.SOC_MODEL.startsWith("SM8550")
    }
}

/**
 * The steps from words to frames. [open] gives a piece of the model: "decoder", or the painter's parts "0" to "3".
 * Keeping all four parts on the chip is quicker, but if they don't fit [together], they take turns.
 */
class ClipPainter(
    private val math: VideoMath, private val mean: FloatArray, private val spread: FloatArray,
    private val together: Boolean, private val check: () -> Unit, private val open: (String) -> OrtSession,
) {
    private val env = OrtEnvironment.getEnvironment()

    fun paint(words: FloatArray, seed: Long, onStep: (String) -> Unit, onFrame: (IntArray) -> Unit) {
        val random = Random(seed)
        val latent = VideoMath.noise(math.points * VideoMath.DEPTH, random)
        onStep("Getting ready to film")
        Painter().use { painter ->
            val (cosines, sines) = math.positions()
            val count = words.size / WORD_SIZE
            val fixed = mapOf(
                "caption_full" to tensor(words.copyOf(WORDS * WORD_SIZE), WORDS, WORD_SIZE),
                // Empty places in the description are pushed far down so the model ignores them.
                "mask_full" to tensor(FloatArray(WORDS) { if (it < count) 0f else -10_000f }, 1, WORDS),
                "cos_full" to tensor(cosines, math.points, VideoMath.ANGLES),
                "sin_full" to tensor(sines, math.points, VideoMath.ANGLES),
            )
            try {
                val steps = VideoMath.STEPS
                for (k in 0 until steps.lastIndex) {
                    check()
                    onStep("Filming, step ${k + 1} of ${steps.lastIndex}")
                    val change = tensor(latent, math.points, VideoMath.DEPTH).use { now ->
                        tensor(math.progress(steps[k]), math.points, 256).use { left ->
                            painter.run(fixed + mapOf("latent_full" to now, "t_freq_full" to left))
                        }
                    }
                    for (i in latent.indices) latent[i] += (steps[k + 1] - steps[k]) * change[i]
                }
            } finally {
                fixed.values.forEach { it.close() }
            }
        }
        check()
        if (latent.any { !it.isFinite() }) error("The AI chip gave numbers that make no picture.")
        onStep("Developing the frames")
        val ready = math.forDecoder(latent, mean, spread, random)
        val joiner = FrameJoiner(math.width, math.height, onFrame)
        open("decoder").use { decoder ->
            for (start in math.windows) {
                check()
                val video = tensor(math.window(ready, start), 1, VideoMath.DEPTH, VideoMath.WINDOW, math.rows, math.columns).use { z ->
                    tensor(floatArrayOf(VideoMath.DECODE_AT), 1).use { at -> decoder.run(mapOf("z_full" to z, "temb_full" to at)).use { floats(it) } }
                }
                joiner.add(video, last = start == math.windows.last())
            }
        }
    }

    private inner class Painter : AutoCloseable {
        private val kept = mutableListOf<OrtSession>()

        init {
            if (together) try { repeat(PARTS) { check(); kept += open("$it") } } catch (e: OrtException) { takeTurns(e) } catch (e: Throwable) { close(); throw e }
        }

        fun run(given: Map<String, OnnxTensor>): FloatArray {
            if (kept.isNotEmpty()) try { return pass(given) { k, use -> use(kept[k]) } } catch (e: OrtException) { takeTurns(e) }
            return pass(given) { k, use -> open("$k").use(use) }
        }

        /** Hands what each part makes to the next one. */
        private fun pass(given: Map<String, OnnxTensor>, with: (Int, (OrtSession) -> Unit) -> Unit): FloatArray {
            val known = given.toMutableMap()
            val results = mutableListOf<OrtSession.Result>()
            try {
                for (k in 0 until PARTS) {
                    check()
                    with(k) { part ->
                        val result = part.run(known.filterKeys { it in part.inputNames }).also(results::add)
                        for ((name, value) in result) known[if (name == "x_out") "x" else name] = value as OnnxTensor
                    }
                }
                return floats(results.last())
            } finally {
                results.forEach { it.close() }
            }
        }

        private fun takeTurns(why: OrtException) { Log.w("Contained", "all parts at once", why); close() }

        override fun close() { kept.forEach { it.close() }; kept.clear() }
    }

    private fun tensor(values: FloatArray, vararg shape: Int): OnnxTensor {
        val direct: FloatBuffer = ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        direct.put(values).rewind()
        return OnnxTensor.createTensor(env, direct, LongArray(shape.size) { shape[it].toLong() })
    }

    private fun floats(result: OrtSession.Result): FloatArray {
        val buffer = (result[0] as OnnxTensor).floatBuffer
        return FloatArray(buffer.remaining()).also(buffer::get)
    }

    companion object {
        const val WORDS = 128
        const val WORD_SIZE = 4096
        private const val PARTS = 4
    }
}
