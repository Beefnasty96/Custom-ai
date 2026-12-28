package app.contained.videos

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Build
import android.system.Os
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

private const val MODEL = "https://huggingface.co/timmyboy26/LTX-Video-2B-0.9.8-distilled-QNN/resolve/main/v75"
private val TEXT_MODEL = ModelFile("t5xxl-q4.gguf", "https://huggingface.co/calcuis/ltxv-gguf/resolve/main/t5xxl_fp16-q4_0.gguf", 2_896_123_072)

enum class ClipLength(val label: String, internal val math: VideoMath, internal val folder: String, decoder: String, web: String, sizes: List<Long>) {
    SHORT("1 second, 768 × 512", VideoMath(768, 512, 25), "short", "ltxv_vae_768x512x25.bin", MODEL,
        listOf(607_126_368, 542_375_840, 542_400_416, 544_665_928, 697_722_936)),
    LONG("5 seconds, 512 × 320", VideoMath(512, 320, 121), "long", "ltxv_vae_512x320x25.bin", "$MODEL/512x320x121",
        listOf(670_057_312, 655_708_064, 655_708_064, 664_002_888, 635_684_920));

    val files: List<ModelFile> = listOf(TEXT_MODEL) +
        (List(4) { "ltxv_chunk$it.bin" } + decoder).zip(sizes) { name, bytes -> ModelFile("$folder/$name", "$web/$name", bytes) }
}

/** Makes a short clip from words. The text model uses the main processor, and the rest uses the phone's AI chip. */
class VideoMaker(private val context: Context, private val model: ModelDownload) {
    @Volatile var stopped = false

    fun make(prompt: String, length: ClipLength, seed: Long, onStep: (String) -> Unit, onFrame: (IntArray) -> Unit) {
        val folder = File(model.dir, length.folder)
        for (name in listOf("painter.onnx", "decoder.onnx")) {
            context.assets.open("videos/${length.folder}/$name").use { from -> File(folder, name).outputStream().use(from::copyTo) }
        }
        val scale = JSONObject(context.assets.open("videos/scale.json").reader().use { it.readText() })
        onStep("Reading your description")
        val words = TextReader.read(File(model.dir, TEXT_MODEL.name), prompt, ClipPainter.WORDS)
        check()
        // The AI chip's own code is found through this. It has to be set before the chip is first used.
        Os.setenv("ADSP_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir, true)
        ClipPainter(length.math, scale.getJSONArray("mean").floats(), scale.getJSONArray("spread").floats(), ::check) { part ->
            OrtSession.SessionOptions().use { options ->
                options.addQnn(mapOf("backend_path" to "libQnnHtp.so", "htp_performance_mode" to "burst", "enable_htp_spill_fill_buffer" to "1"))
                OrtEnvironment.getEnvironment().createSession(File(folder, "$part.onnx").path, options)
            }
        }.paint(words, seed, onStep, onFrame)
    }

    private fun check() { if (stopped) throw CancellationException() }

    private fun JSONArray.floats() = FloatArray(length()) { getDouble(it).toFloat() }

    companion object {
        /** The model is compiled for one chip. This is the one in the Galaxy S24 Ultra. */
        val supported: Boolean get() = Build.SOC_MODEL.startsWith("SM8650")
    }
}

/** The steps from words to frames. [open] gives the "painter" and "decoder" parts of the model, which take turns in memory. */
class ClipPainter(
    private val math: VideoMath, private val mean: FloatArray, private val spread: FloatArray,
    private val check: () -> Unit, private val open: (String) -> OrtSession,
) {
    private val env = OrtEnvironment.getEnvironment()

    fun paint(words: FloatArray, seed: Long, onStep: (String) -> Unit, onFrame: (IntArray) -> Unit) {
        val random = Random(seed)
        val latent = VideoMath.noise(math.points * VideoMath.DEPTH, random)
        onStep("Getting ready to film")
        open("painter").use { painter ->
            val (cosines, sines) = math.positions()
            val count = words.size / WORD_SIZE
            val fixed = mapOf(
                "caption" to tensor(words.copyOf(WORDS * WORD_SIZE), WORDS, WORD_SIZE),
                // Empty places in the description are pushed far down so the model ignores them.
                "mask" to tensor(FloatArray(WORDS) { if (it < count) 0f else -10_000f }, 1, WORDS),
                "cos" to tensor(cosines, math.points, VideoMath.ANGLES),
                "sin" to tensor(sines, math.points, VideoMath.ANGLES),
            )
            try {
                val steps = VideoMath.STEPS
                for (k in 0 until steps.lastIndex) {
                    check()
                    onStep("Filming, step ${k + 1} of ${steps.lastIndex}")
                    val change = tensor(latent, math.points, VideoMath.DEPTH).use { now ->
                        tensor(math.progress(steps[k]), math.points, 256).use { left ->
                            painter.run(fixed + mapOf("latent" to now, "t_freq" to left)).use { floats(it) }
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
                    tensor(floatArrayOf(VideoMath.DECODE_AT), 1).use { at -> decoder.run(mapOf("z" to z, "temb" to at)).use { floats(it) } }
                }
                joiner.add(video, last = start == math.windows.last())
            }
        }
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
    }
}
