package app.contained.core

import kotlin.math.ln

data class Passage(val docId: String, val docName: String, val position: Int, val text: String) {
    /** Each search term and how often it counts. Kept, so that adding one document doesn't mean reading them all again. */
    internal val terms: Map<String, Int> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        // The file name counts in every passage, so "what does my lease say" finds lease.pdf. It and a
        // code passage's first line, usually the function's name, say most about what a passage is.
        val name = Terms.of(docName.substringAfterLast('/').substringBeforeLast('.'))
        val heading = if (CodeChunker.handles(docName)) Terms.of(text.lineSequence().first().take(120)) else emptyList()
        (name + name + heading + heading + Terms.of(text)).groupingBy { it }.eachCount()
    }
}

data class Hit(val passage: Passage, val score: Double)

/** Turns text into comparable search terms: lower case, no filler words, common English endings removed. */
object Terms {
    private val word = Regex("[\\p{L}\\p{N}]+")
    private val camel = Regex("(\\p{Ll}|\\d)(\\p{Lu})")
    /** Everyday words and the short forms that code uses for them. */
    private val short = mapOf(
        "database" to "db", "gui" to "ui", "configuration" to "config", "initialize" to "init",
        "initialise" to "init", "position" to "pos", "maximum" to "max", "minimum" to "min",
    )
    private val stop = setOf(
        "a", "an", "and", "are", "as", "at", "be", "been", "but", "by", "can", "could", "did", "do", "does",
        "for", "from", "had", "has", "have", "he", "her", "his", "how", "i", "if", "in", "is", "it", "its",
        "me", "my", "of", "on", "or", "our", "she", "should", "so", "tell", "that", "the", "their", "them",
        "then", "there", "these", "they", "this", "to", "was", "we", "were", "what", "when", "where", "which",
        "who", "why", "will", "with", "would", "you", "your", "about", "s", "t",
    )

    fun of(text: String): List<String> =
        // camelCase names are split so that "reload time" finds reloadTime; snake_case splits by itself.
        word.findAll(text.replace(camel, "$1 $2").lowercase()).map { it.value }.filter { it !in stop }
            .map { short[it] ?: stem(it) }.toList()

    fun stem(w: String): String {
        if (w.length < 4 || !w.all { it in 'a'..'z' }) return w
        var s = w
        s = when {
            s.endsWith("ies") && s.length > 4 -> s.dropLast(3) + "y"
            s.endsWith("sses") || s.endsWith("xes") || s.endsWith("ches") || s.endsWith("shes") -> s.dropLast(2)
            s.endsWith("s") && !s.endsWith("ss") && !s.endsWith("us") && !s.endsWith("is") -> s.dropLast(1)
            else -> s
        }
        for (suffix in listOf("ing", "ed")) {
            if (s.endsWith(suffix) && s.length - suffix.length >= 3) {
                s = s.dropLast(suffix.length)
                if (s.length > 3 && s.last() == s[s.length - 2] && s.last() !in "lsz") s = s.dropLast(1)
                break
            }
        }
        // "charge", "charged" and "charging" must all meet at the same form.
        if (s.length > 3 && s.endsWith("e")) s = s.dropLast(1)
        return s
    }
}

/** In-memory BM25 search over passages. Build once per library change; safe to read from any thread. */
class SearchIndex(private val passages: List<Passage>) {
    private val postings = HashMap<String, MutableList<IntArray>>()
    private val lengths = IntArray(passages.size)
    private val averageLength: Double

    val size: Int get() = passages.size

    init {
        passages.forEachIndexed { i, p ->
            lengths[i] = p.terms.values.sum()
            p.terms.forEach { (term, n) ->
                postings.getOrPut(term) { mutableListOf() }.add(intArrayOf(i, n))
            }
        }
        averageLength = if (passages.isEmpty()) 1.0 else maxOf(lengths.average(), 1.0)
    }

    /** With [only], looks in just those documents. */
    fun search(query: String, limit: Int = 5, only: Set<String>? = null): List<Hit> {
        val terms = Terms.of(query).distinct()
        if (terms.isEmpty() || limit <= 0) return emptyList()
        val scores = HashMap<Int, Double>()
        for (term in terms) {
            val found = postings[term] ?: continue
            val idf = ln(1 + (passages.size - found.size + 0.5) / (found.size + 0.5))
            for ((i, n) in found) {
                if (only != null && passages[i].docId !in only) continue
                val norm = n + K1 * (1 - B + B * lengths[i] / averageLength)
                scores[i] = (scores[i] ?: 0.0) + idf * n * (K1 + 1) / norm
            }
        }
        // Naming a file, as in "how does firearm.gd reload", points at that file.
        val asked = query.lowercase()
        for (e in scores) {
            val file = passages[e.key].docName.substringAfterLast('/').lowercase()
            val exact = '.' in file && file != "readme.md" &&
                Regex("(?<![\\w.])" + Regex.escape(file) + "(?!\\w)").containsMatchIn(asked)
            // "the weapon database" names weapon_db.gd too, as long as every word of the name is there.
            val words = Terms.of(file.substringBeforeLast('.')).distinct()
            val named = words.isNotEmpty() && file != "readme.md" && terms.containsAll(words)
            if (exact || (named && words.size > 1)) e.setValue(e.value * NAMED_FILE)
            else if (named) e.setValue(e.value * ONE_WORD_NAME)
        }
        val best = scores.values.maxOrNull() ?: return emptyList()
        return scores.entries.filter { it.value >= best * MIN_SHARE_OF_BEST }
            .sortedWith(compareByDescending<Map.Entry<Int, Double>> { it.value }.thenBy { it.key })
            .let { ranked ->
                // One file may not fill the whole answer: what the question needs often sits in a neighbour.
                val perFile = HashMap<String, Int>()
                val most = maxOf(1, (limit + 1) / 2)
                val (spread, extra) = ranked.partition { perFile.merge(passages[it.key].docId, 1, Int::plus)!! <= most }
                (spread + extra).take(limit)
            }
            .map { Hit(passages[it.key], it.value) }
    }

    private companion object {
        const val K1 = 1.2
        const val B = 0.75
        const val NAMED_FILE = 2.0
        const val ONE_WORD_NAME = 1.5
        const val MIN_SHARE_OF_BEST = 0.25
    }
}
