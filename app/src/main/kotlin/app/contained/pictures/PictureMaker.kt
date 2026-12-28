// The model steps follow the Bonsai Image Android sample, copyright 2026 Daisuke Majima. See THIRD_PARTY.md.
package app.contained.pictures

import android.content.Context
import android.graphics.Bitmap
import app.contained.ModelDownload
import app.contained.ModelFile
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import java.util.concurrent.CancellationException
import org.json.JSONArray
import org.json.JSONObject

private const val MODEL = "https://huggingface.co/litert-community/Bonsai-Image-ternary-4B/resolve/main"

private fun part(name: String, bytes: Long) = ModelFile(name, "$MODEL/$name", bytes)

enum class PictureSize(val pixels: Int, val label: String, painter: ModelFile, decoder: String) {
    SMALL(256, "Quick, 256 × 256", part("dit_256_int4b32.tflite", 2_267_356_304), "vae_dec_256_fp32.tflite"),
    LARGE(512, "Detailed, 512 × 512", part("dit_int4b32.tflite", 2_267_355_872), "vae_dec_fp32.tflite");

    val files: List<ModelFile> = listOf(part("textenc_int4.tflite", 1_798_100_240), painter, part(decoder, 198_831_180))
}

/**
 * Makes a picture from words on the main processor. The three parts of the model are loaded one at a time,
 * because together they need more memory than the phone can spare.
 */
class PictureMaker(private val context: Context, private val model: ModelDownload) {
    @Volatile var stopped = false

    private val tokenizer by lazy { tokenizer(context) }

    fun make(prompt: String, size: PictureSize, seed: Long, onStep: (String) -> Unit): Bitmap {
        val (encoder, painter, decoder) = size.files.map { File(model.dir, it.name) }
        val grid = BonsaiMath.gridFor(size.pixels)
        val tokens = grid * grid

        onStep("Reading your description")
        val words = tokenizer.encodePrompt(prompt)
        val meaning = Graph(encoder, 2).use { check(); it.run(listOf(words.ids, words.mask), BonsaiMath.SEQ * 7680) }
        check()

        onStep("Getting ready to draw")
        val sigmas = BonsaiMath.sigmas(STEPS, tokens)
        val picture = BonsaiMath.noise(seed, tokens)
        Graph(painter, 5).use { graph ->
            for (k in 0 until STEPS) {
                check()
                onStep("Drawing, step ${k + 1} of $STEPS")
                val change = graph.run(
                    listOf(picture, meaning, floatArrayOf(sigmas[k]), BonsaiMath.imgIds(grid), BonsaiMath.txtIds()), picture.size)
                val step = sigmas[k + 1] - sigmas[k]
                for (i in picture.indices) picture[i] += step * change[i]
            }
        }
        check()

        onStep("Finishing")
        val scale = JSONObject(context.assets.open("pictures/scale.json").reader().use { it.readText() })
        val latent = BonsaiMath.unpatchify(picture, scale.getJSONArray("latent_bn_scale").floats(), scale.getJSONArray("latent_bn_shift").floats(), grid)
        val plane = size.pixels * size.pixels
        return bitmap(Graph(decoder, 1).use { it.run(listOf(latent), 3 * plane) }, size.pixels)
    }

    private fun check() { if (stopped) throw CancellationException() }

    /** One part of the model. Inputs go by name, since at 256 two of them have the same shape. */
    private class Graph(file: File, private val inputCount: Int) : AutoCloseable {
        private val model = CompiledModel.create(file.path, CompiledModel.Options(Accelerator.CPU).apply {
            cpuOptions = CompiledModel.CpuOptions(Runtime.getRuntime().availableProcessors().coerceIn(2, 6), null, null)
        })
        private val open = mutableListOf<TensorBuffer>()

        fun run(values: List<Any>, outputSize: Int): FloatArray {
            require(values.size == inputCount)
            if (open.isEmpty()) {
                for (k in values.indices) open += model.createInputBuffer("args_$k", SIGNATURE)
                open += model.createOutputBuffer(OUTPUT, SIGNATURE)
            }
            values.forEachIndexed { k, v -> if (v is IntArray) open[k].writeInt(v) else open[k].writeFloat(v as FloatArray) }
            model.run(values.indices.associate { "args_$it" to open[it] }, mapOf(OUTPUT to open.last()), SIGNATURE)
            return open.last().readFloat().also { check(it.size == outputSize) { "The picture model gave ${it.size} values, not $outputSize." } }
        }

        override fun close() { open.forEach { it.close() }; model.close() }
    }

    companion object {
        private const val STEPS = 4
        private const val SIGNATURE = "serving_default"
        private const val OUTPUT = "output_0"

        fun tokenizer(context: Context) = context.assets.open("pictures/vocab.json").use { vocab ->
            context.assets.open("pictures/merges.txt").use { merges -> QwenTokenizer(vocab, merges) }
        }

        /** Red, green and blue planes from -1 to 1 become a picture. */
        fun bitmap(planes: FloatArray, side: Int): Bitmap {
            val n = side * side
            fun level(i: Int) = Math.round((planes[i] / 2 + 0.5f) * 255).coerceIn(0, 255)
            val pixels = IntArray(n) { (0xFF shl 24) or (level(it) shl 16) or (level(n + it) shl 8) or level(2 * n + it) }
            return Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
        }

        private fun JSONArray.floats() = FloatArray(length()) { getDouble(it).toFloat() }
    }
}
