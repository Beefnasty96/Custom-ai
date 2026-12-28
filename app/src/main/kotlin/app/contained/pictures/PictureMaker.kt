// The model steps follow the Bonsai Image Android sample, copyright 2026 Daisuke Majima. See THIRD_PARTY.md.
package app.contained.pictures

import android.app.DownloadManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import java.util.concurrent.CancellationException
import org.json.JSONArray
import org.json.JSONObject

private class ModelFile(val name: String, val bytes: Long)

private val TEXT_ENCODER = ModelFile("textenc_int4.tflite", 1_798_100_240)

enum class PictureSize(val pixels: Int, val label: String, painterName: String, painterBytes: Long, decoderName: String) {
    SMALL(256, "Quick, 256 × 256", "dit_256_int4b32.tflite", 2_267_356_304, "vae_dec_256_fp32.tflite"),
    LARGE(512, "Detailed, 512 × 512", "dit_int4b32.tflite", 2_267_355_872, "vae_dec_fp32.tflite");

    private val painter = ModelFile(painterName, painterBytes)
    private val decoder = ModelFile(decoderName, 198_831_180)
    internal val files: List<String> get() = needed.map { it.name }
    private val needed get() = listOf(TEXT_ENCODER, painter, decoder)

    internal fun sizes() = needed.associate { it.name to it.bytes }
}

/** Fetches the picture model with Android's own downloader, which keeps going with the app closed and resumes. */
class PictureModel(private val context: Context) {
    val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "picture-model").apply { mkdirs() }
    private val manager = context.getSystemService(DownloadManager::class.java)
    private val ids = context.getSharedPreferences("picture-downloads", 0)

    // A download still running can already have its full length on disk, so its id has to be gone too.
    private fun has(name: String, bytes: Long) = !ids.contains(name) && File(dir, name).length() == bytes

    fun ready(size: PictureSize) = size.sizes().all { (name, bytes) -> has(name, bytes) }

    fun missingBytes(size: PictureSize) = size.sizes().filter { (name, bytes) -> !has(name, bytes) }.values.sum()

    fun download(size: PictureSize) {
        for ((name, bytes) in size.sizes()) {
            if (has(name, bytes) || ids.contains(name)) continue
            File(dir, name).delete()
            val request = DownloadManager.Request(Uri.parse("$SOURCE/$name"))
                .setTitle("Contained picture model").setAllowedOverMetered(false)
                .setDestinationUri(Uri.fromFile(File(dir, name)))
            ids.edit().putLong(name, manager.enqueue(request)).apply()
        }
    }

    fun cancel() {
        val all = ids.all.values.map { it as Long }.toLongArray()
        if (all.isNotEmpty()) manager.remove(*all)
        ids.edit().clear().apply()
    }

    class Progress(val done: Long, val total: Long, val waiting: Boolean, val failed: Boolean)

    /** Null when nothing is being fetched. Finished and failed downloads are cleared on the way. */
    fun progress(): Progress? {
        var done = 0L
        var total = 0L
        var waiting = false
        var failed = false
        for ((name, id) in ids.all.mapValues { it.value as Long }) {
            manager.query(DownloadManager.Query().setFilterById(id)).use { c ->
                fun value(column: String) = c.getLong(c.getColumnIndexOrThrow(column))
                val status = if (c.moveToFirst()) value(DownloadManager.COLUMN_STATUS).toInt() else DownloadManager.STATUS_FAILED
                val all = PictureSize.entries.firstNotNullOf { it.sizes()[name] }
                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        ids.edit().remove(name).apply()
                        if (File(dir, name).length() != all) { File(dir, name).delete(); failed = true }
                    }
                    DownloadManager.STATUS_FAILED -> { manager.remove(id); ids.edit().remove(name).apply(); failed = true }
                    else -> {
                        total += all
                        done += value(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR).coerceAtLeast(0)
                        waiting = waiting || status == DownloadManager.STATUS_PAUSED
                    }
                }
            }
        }
        return if (total == 0L && !failed) null else Progress(done, total, waiting, failed)
    }

    fun delete() { cancel(); dir.listFiles()?.forEach { it.delete() } }

    private companion object {
        const val SOURCE = "https://huggingface.co/litert-community/Bonsai-Image-ternary-4B/resolve/main"
    }
}

/**
 * Makes a picture from words on the main processor. The three parts of the model are loaded one at a time,
 * because together they need more memory than the phone can spare.
 */
class PictureMaker(private val context: Context, private val model: PictureModel) {
    @Volatile var stopped = false

    private val tokenizer by lazy { tokenizer(context) }

    fun make(prompt: String, size: PictureSize, seed: Long, onStep: (String) -> Unit): Bitmap {
        val (encoder, painter, decoder) = size.files.map { File(model.dir, it) }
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
