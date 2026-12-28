package app.contained.videos

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/** Writes frames to an MP4 file with the phone's own video encoder. */
class ClipFile(file: File, private val width: Int, private val height: Int) : AutoCloseable {
    private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var count = 0

    init {
        encoder.configure(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, VideoMath.RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
    }

    fun add(frame: IntArray) {
        val i = input()
        fill(encoder.getInputImage(i) ?: error("This phone's video encoder can't take pictures."), frame)
        encoder.queueInputBuffer(i, 0, width * height * 3 / 2, count++ * 1_000_000L / VideoMath.RATE, 0)
        drain(untilEnd = false)
    }

    fun finish() {
        encoder.queueInputBuffer(input(), 0, 0, count * 1_000_000L / VideoMath.RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(untilEnd = true)
        muxer.stop()
    }

    private fun input(): Int {
        repeat(500) {
            val i = encoder.dequeueInputBuffer(10_000)
            if (i >= 0) return i
            drain(untilEnd = false)
        }
        error("This phone's video encoder stopped answering.")
    }

    private fun drain(untilEnd: Boolean) {
        var idle = 0
        while (true) {
            val o = encoder.dequeueOutputBuffer(info, if (untilEnd) 10_000 else 0)
            when {
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { track = muxer.addTrack(encoder.outputFormat); muxer.start() }
                o >= 0 -> {
                    idle = 0
                    val setup = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (info.size > 0 && !setup) muxer.writeSampleData(track, encoder.getOutputBuffer(o)!!, info)
                    encoder.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                !untilEnd -> return
                ++idle > 500 -> error("This phone's video encoder stopped answering.")
            }
        }
    }

    override fun close() { encoder.release(); muxer.release() }

    private fun fill(image: Image, frame: IntArray) {
        val planes = image.planes.map { Plane(it.buffer, it.rowStride, it.pixelStride) }
        toYuv(frame, width, height, planes[0], planes[1], planes[2])
    }

    class Plane(val data: ByteBuffer, val row: Int, val step: Int)

    companion object {
        /** Full-size brightness and half-size colour, in the BT.709 form that HD video uses. */
        fun toYuv(frame: IntArray, width: Int, height: Int, y: Plane, u: Plane, v: Plane) {
            fun red(p: Int) = frame[p] shr 16 and 255
            fun green(p: Int) = frame[p] shr 8 and 255
            fun blue(p: Int) = frame[p] and 255
            for (r in 0 until height) for (c in 0 until width) {
                val p = r * width + c
                y.data.put(r * y.row + c * y.step, Math.round(16 + 0.1826f * red(p) + 0.6142f * green(p) + 0.0620f * blue(p)).toByte())
            }
            for (r in 0 until height / 2) for (c in 0 until width / 2) {
                val p = r * 2 * width + c * 2
                val four = intArrayOf(p, p + 1, p + width, p + width + 1)
                val red = four.sumOf(::red) / 4f
                val green = four.sumOf(::green) / 4f
                val blue = four.sumOf(::blue) / 4f
                u.data.put(r * u.row + c * u.step, Math.round(128 - 0.1006f * red - 0.3386f * green + 0.4392f * blue).toByte())
                v.data.put(r * v.row + c * v.step, Math.round(128 + 0.4392f * red - 0.3989f * green - 0.0403f * blue).toByte())
            }
        }
    }
}
