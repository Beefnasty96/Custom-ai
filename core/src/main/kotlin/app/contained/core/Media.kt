package app.contained.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/** Turns sound of any rate and channel count into the mono 16 kHz that the model listens to. Feed it in order. */
class Resampler(private val rate: Int, private val channels: Int) {
    private var sum = 0L
    private var count = 0
    private var phase = 0L
    private var last: Short = 0

    fun add(input: ShortArray, out: Samples) {
        for (frame in 0 until input.size / channels) {
            var mixed = 0
            for (c in 0 until channels) mixed += input[frame * channels + c]
            sum += mixed / channels
            count++
            phase += Sound.RATE
            while (phase >= rate) {
                if (count > 0) last = (sum / count).toInt().toShort()
                out.add(last)
                phase -= rate
                sum = 0
                count = 0
            }
        }
    }
}

/** A growing run of samples. */
class Samples {
    private var data = ShortArray(Sound.RATE)
    var size = 0; private set

    fun add(s: Short) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = s
    }

    /** Removes and returns the first [n] samples. */
    fun take(n: Int): ShortArray {
        val first = data.copyOf(n)
        data.copyInto(data, 0, n, size)
        size -= n
        return first
    }

    fun peek(): ShortArray = data.copyOf(size)
}

object Sound {
    const val RATE = 16_000
    /** The most the model can hear at once. */
    const val PART = 30 * RATE

    /** Where to cut a full part: the quietest fifth of a second in its last five seconds, so words stay whole. */
    fun quietCut(samples: ShortArray): Int {
        if (samples.size < PART) return samples.size
        val window = RATE / 5
        return (PART - 5 * RATE..PART - window step window / 2).minBy { loudness(samples, it, it + window) } + window / 2
    }

    fun isSilent(samples: ShortArray) = loudness(samples, 0, samples.size) < 60

    private fun loudness(s: ShortArray, from: Int, to: Int): Double {
        var total = 0.0
        for (i in from until to) total += s[i].toDouble() * s[i]
        return if (to > from) sqrt(total / (to - from)) else 0.0
    }

    fun wav(samples: ShortArray): ByteArray {
        val bytes = samples.size * 2
        val b = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray()).putInt(16)
        b.putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(bytes)
        samples.forEach { b.putShort(it) }
        return b.array()
    }
}

/** What the app writes down while it watches a video, and the questions it puts to the model. */
class VideoNotes(private val name: String) {
    private val moments = mutableListOf<String>()
    private val summaries = mutableListOf<String>()
    var heard = false; private set
    val isEmpty get() = moments.isEmpty()

    fun said(second: Int, text: String) {
        val clean = text.trim().take(LONGEST)
        if (clean.isEmpty() || NO_SPEECH in clean.lowercase()) return
        heard = true
        moments += "[${clock(second)}] Said: $clean"
    }

    fun shown(second: Int, text: String) {
        if (text.isNotBlank()) moments += "[${clock(second)}] Shown: ${text.trim().take(LONGEST)}"
    }

    fun summary(text: String) { if (text.isNotBlank()) summaries += text.trim() }

    /** The notes in pieces small enough for the model to sum up one at a time. */
    fun pieces(limit: Int = 10_000): List<String> {
        val out = mutableListOf(StringBuilder())
        for (m in moments) {
            if (out.last().isNotEmpty() && out.last().length + m.length > limit) out += StringBuilder()
            out.last().append(m).append('\n')
        }
        return out.map { it.toString().trim() }.filter { it.isNotEmpty() }
    }

    fun document(watchedTo: Int? = null): String = buildString {
        append("Notes from watching $name.\n")
        if (watchedTo != null) append("Only the first ${clock(watchedTo)} was watched.\n")
        if (summaries.isNotEmpty()) append("\nWhat it covers:\n").append(summaries.joinToString("\n\n")).append('\n')
        append('\n').append(moments.joinToString("\n\n"))
    }

    companion object {
        const val LONGEST = 1_500
        private const val NO_SPEECH = "no speech"

        fun listen(language: String) =
            "Transcribe the following speech segment in its original language, which is probably $language. " +
                "Follow these specific instructions for formatting the answer:\n" +
                "* Only output the transcription, with no newlines.\n" +
                "* When transcribing numbers, write the digits.\n" +
                "* If nobody speaks, output only: (no speech)"

        const val LOOK = "This is one frame of a video. In at most three sentences, say what is shown and what is happening. " +
            "Copy any readable words, numbers or code on screen exactly."

        fun sumUp(notes: String) =
            "These notes were taken while watching a video. In one short paragraph, say what this part of the video is about, " +
                "then list the facts or steps it teaches. Use only the notes.\n\n$notes"

        fun clock(second: Int): String {
            val rest = "%02d".format(second % 60)
            return if (second < 3600) "${second / 60}:$rest" else "${second / 3600}:%02d:$rest".format(second / 60 % 60)
        }

        /** True when two small grey copies of a frame look alike, so describing the second adds nothing. */
        fun alike(a: IntArray, b: IntArray): Boolean =
            a.size == b.size && a.indices.sumOf { abs(a[it] - b[it]) } < a.size * 5
    }
}

/** A message that asks for a picture or a [video] [of] something. */
data class PictureRequest(val of: String, val video: Boolean = false) {
    companion object {
        private const val PICTURE = "picture|image|photo|drawing|painting"
        private const val VIDEO = "video|clip|movie|animation"
        private val ask = Regex(
            "^(?:please |can you |could you |hey |ok )*(?:(?:draw|paint|film|animate)(?: me)?|(?:make|create|generate|give|show)(?: me)? " +
                "(?:an? |another )?(?:[\\w-]+ ){0,2}?(?:$PICTURE|$VIDEO)(?: of| showing| with| where|:)) (.+)$",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )

        /** "Draw a health bar in Godot" wants code, and "draw a conclusion" wants words. */
        private val notAPicture = Regex("\\b(?:godot|gdscript|code|script|function|_draw|canvas|shader|conclusions?|diagram|chart|table)\\b", RegexOption.IGNORE_CASE)
        private val namesIt = Regex("\\b(?:$PICTURE|$VIDEO)\\b", RegexOption.IGNORE_CASE)
        private val namesVideo = Regex("\\b(?:$VIDEO|film|animate)\\b", RegexOption.IGNORE_CASE)

        /** What to make, if the message plainly asks for it. */
        fun parse(message: String): PictureRequest? {
            val found = ask.find(message.trim()) ?: return null
            val of = found.groupValues[1].trim(' ', '.', '?', '!')
            val start = message.trim().removeSuffix(found.groupValues[1])
            val plain = namesIt.containsMatchIn(message) || !notAPicture.containsMatchIn(message)
            return if (of.isNotEmpty() && plain) PictureRequest(of, namesVideo.containsMatchIn(start)) else null
        }
    }
}
