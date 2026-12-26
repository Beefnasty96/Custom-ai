package app.contained.core

/** Splits documents into overlapping passages, breaking at paragraph or sentence ends where possible. */
class TextChunker(private val maxChars: Int = 900, private val overlapChars: Int = 150) {
    init {
        require(maxChars > 0 && overlapChars in 0 until maxChars / 2)
    }

    fun split(text: String): List<String> {
        val clean = text.replace("\r\n", "\n").replace('\u00A0', ' ')
            .replace(Regex("(?<=\\S)[ \\t]+"), " ") // Indentation stays: documents quote code too.
            .replace(Regex("\\n[ \\t]*\\n\\s*?(?=[ \\t]*\\S)"), "\n\n").trim()
        if (clean.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        var start = 0
        while (start < clean.length) {
            val hardEnd = minOf(start + maxChars, clean.length)
            val end = if (hardEnd == clean.length) hardEnd else breakPoint(clean, start, hardEnd)
            clean.substring(start, end).trim().takeIf { it.isNotEmpty() }?.let(out::add)
            if (end >= clean.length) break
            // Step back for overlap, then forward to a word start so no passage opens mid-word.
            var next = maxOf(end - overlapChars, start + 1)
            while (next < end && !clean[next - 1].isWhitespace()) next++
            start = next
        }
        return out
    }

    private fun breakPoint(s: String, start: Int, hardEnd: Int): Int {
        val floor = start + maxChars / 2
        for (sep in listOf("\n\n", "\n", ". ", "? ", "! ", " ")) {
            val i = s.lastIndexOf(sep, hardEnd - sep.length)
            if (i >= floor) return i + sep.length
        }
        return hardEnd
    }
}

/** Splits source code at top-level declarations and keeps indentation, which languages like GDScript depend on. */
object CodeChunker {
    private const val MAX = 1800
    private const val SMALL = 500
    private const val WHOLE_FILE = 4000
    private val extensions = setOf(
        "gd", "gdshader", "cs", "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "c", "h", "cpp", "hpp",
        "rs", "go", "lua", "swift", "rb", "php", "sh", "sql", "glsl",
    )

    fun handles(name: String) = name.substringAfterLast('.', "").lowercase() in extensions

    fun split(text: String): List<String> {
        // A short script stays in one piece, so the model sees every function it can call.
        if (text.length <= WHOLE_FILE) return listOf(text.replace("\r\n", "\n").trim('\n').trimEnd()).filter { it.isNotBlank() }
        val out = mutableListOf<String>()
        val current = StringBuilder()
        var declaration = ""
        fun flush() {
            current.toString().trimEnd().trimStart('\n').takeIf { it.isNotBlank() }?.let(out::add)
            current.clear()
        }
        for (raw in text.replace("\r\n", "\n").lines()) {
            for (line in raw.trimEnd().chunked(MAX / 2).ifEmpty { listOf("") }) {
                val topLevel = line.isNotEmpty() && !line[0].isWhitespace() && line[0] !in "})]"
                if (topLevel && current.length > SMALL) flush()
                if (current.length + line.length + 1 > MAX) {
                    flush()
                    // A long function continues in the next passage under its own first line.
                    if (!topLevel && declaration.isNotEmpty()) current.append(declaration).append("\n\t...\n")
                }
                if (topLevel && line[0] !in "#/@*") declaration = line.take(200)
                current.append(line).append('\n')
            }
        }
        flush()
        return out
    }
}
