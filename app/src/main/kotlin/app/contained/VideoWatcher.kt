package app.contained

import android.content.Context
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import app.contained.core.Resampler
import app.contained.core.Samples
import app.contained.core.Sound
import app.contained.core.UnreadableDocument
import app.contained.core.VideoNotes
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** What the model is asked while watching. The app answers with [AiEngine]; tests answer from memory. */
interface Watcher {
    suspend fun hear(wav: ByteArray, question: String): String
    suspend fun see(frame: File, question: String): String
    suspend fun read(question: String): String
}

/** Goes through a video or sound file half a minute at a time and writes notes on what is said and shown. */
class VideoWatcher(private val context: Context, private val watcher: Watcher, private val stopped: () -> Boolean) {

    /** [onProgress] gets seconds watched and in total. [onNotes] gets everything so far, now and then, so a crash loses little. */
    suspend fun watch(uri: Uri, name: String, onProgress: (Int, Int) -> Unit, onNotes: (String) -> Unit): String {
        val notes = VideoNotes(name)
        val media = MediaMetadataRetriever()
        try {
            try { media.setDataSource(context, uri) } catch (e: RuntimeException) { throw UnreadableDocument("$name couldn't be opened as a video.") }
            val length = ((media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) / 1000).toInt()
            val hasPicture = media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasSound = media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            if (!hasPicture && !hasSound) throw UnreadableDocument("$name has no sound or picture the app can read.")
            val gap = if (length > 600) 30 else 15
            var start = 0.0
            var nextFrame = 1
            var lastLook = IntArray(0)
            var parts = 0
            val sound = if (hasSound) SoundTrack(context, uri) else null
            try {
                while (!stopped()) {
                    val heard = sound?.next()
                    if (heard == null && (!hasPicture || start >= length)) break
                    onProgress(start.toInt(), length)
                    val end = start + (heard?.let { it.size.toDouble() / Sound.RATE } ?: 30.0)
                    if (heard != null && !Sound.isSilent(heard)) {
                        val text = watcher.hear(Sound.wav(heard), VideoNotes.listen(Locale.getDefault().getDisplayLanguage(Locale.ENGLISH)))
                        // A stopped answer is cut short, so it isn't kept.
                        if (stopped()) break
                        notes.said(start.toInt(), text)
                    }
                    while (hasPicture && nextFrame < end && nextFrame < length.coerceAtLeast(2) && !stopped()) {
                        frame(media, nextFrame)?.let { frame ->
                            val look = grey(frame)
                            if (!VideoNotes.alike(look, lastLook)) {
                                lastLook = look
                                val text = describe(frame)
                                if (!stopped()) notes.shown(nextFrame, text)
                            }
                        }
                        nextFrame += gap
                    }
                    if (stopped()) break
                    start = end
                    if (++parts % 10 == 0 && !notes.isEmpty) onNotes(notes.document(start.toInt()))
                }
            } finally {
                sound?.close()
            }
            if (notes.isEmpty) throw UnreadableDocument(if (stopped()) "Stopped before anything was learned from $name." else "Nothing was said or shown in $name that the app could make out.")
            if (stopped()) return notes.document(start.toInt())
            for (piece in notes.pieces()) {
                val text = watcher.read(VideoNotes.sumUp(piece))
                if (stopped()) break
                notes.summary(text)
            }
            return notes.document()
        } finally {
            media.release()
        }
    }

    private suspend fun describe(frame: Bitmap): String {
        val file = File(context.cacheDir, "frame.jpg")
        file.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        try { return watcher.see(file, VideoNotes.LOOK) } finally { file.delete() }
    }

    private fun frame(media: MediaMetadataRetriever, second: Int): Bitmap? =
        // Damaged stretches of a video throw here, and the rest is still worth watching.
        runCatching { media.getScaledFrameAtTime(second * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST, 896, 896) }.getOrNull()

    private fun grey(frame: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(frame, 16, 16, true).copy(Bitmap.Config.ARGB_8888, false)
        return IntArray(256) { i ->
            val c = small.getPixel(i % 16, i / 16)
            ((c shr 16 and 255) + (c shr 8 and 255) + (c and 255)) / 3
        }
    }
}

/** Reads the sound of a file as mono 16 kHz, in parts of up to 30 seconds. */
internal class SoundTrack(context: Context, uri: Uri) : AutoCloseable {
    private val extractor = MediaExtractor()
    private val decoder: MediaCodec
    private val format: MediaFormat
    private val waiting = Samples()
    private val info = MediaCodec.BufferInfo()
    private var resampler: Resampler? = null
    private var isFloat = false
    private var channels = 1
    private var fed = false
    private var ended = false

    init {
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
            extractor.selectTrack(track)
            format = extractor.getTrackFormat(track)
            use(format)
            decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        } catch (e: Exception) {
            extractor.release()
            throw UnreadableDocument("The sound in that file is in a format this phone can't read.")
        }
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
        } catch (e: Exception) {
            close()
            throw UnreadableDocument("The sound in that file is in a format this phone can't read.")
        }
    }

    private fun use(format: MediaFormat) {
        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        isFloat = format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) == AudioFormat.ENCODING_PCM_FLOAT
        resampler = Resampler(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), channels)
    }

    /** Null at the end. */
    fun next(): ShortArray? {
        while (waiting.size < Sound.PART && !ended) step()
        if (waiting.size == 0) return null
        return waiting.take(if (waiting.size < Sound.PART) waiting.size else Sound.quietCut(waiting.peek()))
    }

    private fun step() {
        if (!fed) {
            val i = decoder.dequeueInputBuffer(WAIT)
            if (i >= 0) {
                val n = extractor.readSampleData(decoder.getInputBuffer(i)!!, 0)
                if (n < 0) {
                    decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    fed = true
                } else {
                    decoder.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
        }
        val o = decoder.dequeueOutputBuffer(info, WAIT)
        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) use(decoder.outputFormat)
        if (o < 0) return
        val data = decoder.getOutputBuffer(o)!!.position(info.offset).limit(info.offset + info.size) as ByteBuffer
        resampler!!.add(samples(data.order(ByteOrder.nativeOrder())), waiting)
        decoder.releaseOutputBuffer(o, false)
        ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
    }

    private fun samples(data: ByteBuffer): ShortArray = if (isFloat) {
        val f = data.asFloatBuffer()
        ShortArray(f.remaining()) { (f.get(it).coerceIn(-1f, 1f) * 32767).toInt().toShort() }
    } else {
        val s = data.asShortBuffer()
        ShortArray(s.remaining()).also(s::get)
    }

    override fun close() {
        decoder.release()
        extractor.release()
    }

    private companion object { const val WAIT = 10_000L }
}
