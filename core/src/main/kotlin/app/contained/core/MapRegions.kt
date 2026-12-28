package app.contained.core

import kotlin.math.floor

/** A map or a folder of maps in the public list of ready-made OpenStreetMap maps. [path] is like "north-america/us/ohio". */
data class MapRegion(val path: String, val isFolder: Boolean, val bytes: Long = 0, val date: String = "") {
    val name: String get() = if (path.endsWith("/us")) "United States" else path.substringAfterLast('/').split('-').joinToString(" ") { word ->
        if (word == "us") "US" else if (word in SMALL) word else word.replaceFirstChar(Char::uppercase)
    }.replaceFirstChar(Char::uppercase)
    /** The name of the file with this state's house numbers, for the places that have one. */
    val addresses: String? get() = path.takeIf { it.startsWith("north-america/us/") && !isFolder }?.substringAfterLast('/')?.replace(Regex("-\\d+$"), "")
        ?.takeIf { it !in setOf("puerto-rico", "us-virgin-islands") }?.let { "$it.addr" }
    /** A name that can be a file name. */
    val id: String get() = path.replace('/', '_')

    private companion object { val SMALL = setOf("of", "and", "the") }
}

object MapRegions {
    private val ENTRY = Regex("""<a href="([A-Za-z0-9._-]+?)(/|\.map)">[^<]*</a>(.*)""")
    private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")
    private val SIZE = Regex("""(?:>|\s)(\d+(?:\.\d+)?)([KMG])\b""")

    /** Reads the web server's plain folder listing. */
    fun parseListing(html: String, folder: String): List<MapRegion> = ENTRY.findAll(html).mapNotNull { m ->
        val (name, end, rest) = m.destructured
        if (name.startsWith(".")) return@mapNotNull null
        val size = SIZE.find(rest)?.destructured?.let { (n, unit) ->
            (n.toDouble() * when (unit) { "K" -> 1L shl 10; "M" -> 1L shl 20; else -> 1L shl 30 }).toLong()
        } ?: 0
        MapRegion(if (folder.isEmpty()) name else "$folder/$name", end == "/", size, DATE.find(rest)?.value.orEmpty())
    }.distinctBy { it.path }.sortedWith(compareBy({ !it.isFolder }, { it.name })).toList()

    /** Reads an outline in the .poly format. Holes are left in, which at worst fetches a little too much. */
    fun parseOutline(text: String): List<List<GeoPoint>> {
        val rings = mutableListOf<List<GeoPoint>>()
        var ring = mutableListOf<GeoPoint>()
        for (line in text.lines()) {
            val parts = line.trim().split(Regex("\\s+"))
            val lon = parts.getOrNull(0)?.toDoubleOrNull()
            val lat = parts.getOrNull(1)?.toDoubleOrNull()
            if (parts.size == 2 && lon != null && lat != null) ring += GeoPoint(lat, lon)
            else if (ring.isNotEmpty()) { rings += ring; ring = mutableListOf() }
        }
        return rings
    }

    /** The road files that cover an outline. Each holds 5 by 5 degrees and is named after its south-west corner. */
    fun roadFiles(outline: List<List<GeoPoint>>): List<String> {
        val cells = sortedSetOf<Pair<Int, Int>>(compareBy({ it.first }, { it.second }))
        for (ring in outline) {
            ring.forEach { cells += cell(it.lat) to cell(it.lon) }
            // A cell the outline never enters can still lie wholly inside it, and an edge can cut across a corner.
            for (lat in cell(ring.minOf { it.lat })..cell(ring.maxOf { it.lat }) step 5) {
                for (lon in cell(ring.minOf { it.lon })..cell(ring.maxOf { it.lon }) step 5) {
                    if ((0 until 400).any { inside(ring, GeoPoint(lat + (it / 20 + 0.5) / 4, lon + (it % 20 + 0.5) / 4)) }) cells += lat to lon
                }
            }
        }
        return cells.map { (lat, lon) -> roadFile(lat, lon) }
    }

    fun roadFile(at: GeoPoint) = roadFile(cell(at.lat), cell(at.lon))

    private fun roadFile(lat: Int, lon: Int) =
        "${if (lon < 0) "W${-lon}" else "E$lon"}_${if (lat < 0) "S${-lat}" else "N$lat"}.rd5"

    private fun cell(degrees: Double) = floor(degrees / 5).toInt() * 5

    private fun inside(ring: List<GeoPoint>, p: GeoPoint): Boolean {
        var within = false
        var before = ring.last()
        for (point in ring) {
            if ((point.lat > p.lat) != (before.lat > p.lat) &&
                p.lon < (before.lon - point.lon) * (p.lat - point.lat) / (before.lat - point.lat) + point.lon) within = !within
            before = point
        }
        return within
    }
}

/** Puts names and searches into one form, so "N Main St" finds "North Main Street". */
object PlaceWords {
    private val LONG = mapOf(
        "st" to "street", "ave" to "avenue", "av" to "avenue", "rd" to "road", "dr" to "drive", "ln" to "lane", "blvd" to "boulevard",
        "ct" to "court", "pl" to "place", "hwy" to "highway", "pkwy" to "parkway", "sq" to "square", "ter" to "terrace", "cir" to "circle",
        "trl" to "trail", "cv" to "cove", "xing" to "crossing", "aly" to "alley", "plz" to "plaza", "hts" to "heights", "trce" to "trace", "bnd" to "bend",
        "lndg" to "landing", "cres" to "crescent", "rdg" to "ridge", "vly" to "valley", "fwy" to "freeway", "byp" to "bypass", "co" to "county", "expy" to "expressway", "tpke" to "turnpike", "rte" to "route", "rt" to "route", "mt" to "mount", "ft" to "fort",
        "n" to "north", "s" to "south", "e" to "east", "w" to "west", "ne" to "northeast", "nw" to "northwest", "se" to "southeast", "sw" to "southwest",
    )
    private val MARKS = Regex("\\p{M}+")
    private val SPLIT = Regex("[^\\p{L}\\p{N}]+")

    fun of(text: String): List<String> =
        java.text.Normalizer.normalize(text.lowercase().replace("'", "").replace("\u2019", ""), java.text.Normalizer.Form.NFD).replace(MARKS, "")
            .split(SPLIT).filter { it.isNotEmpty() }
            // "St" leads a saint's name and ends a street's.
            .let { words -> words.mapIndexed { i, w -> if (w == "st" && i == 0 && words.size > 1) "saint" else LONG[w] ?: w } }

    /** A search split into a house number, what to look for, and the ways its last words could be the town it is in. */
    data class Search(val house: String?, val words: List<String>, val zip: Int = 0) {
        val withTown: List<Pair<List<String>, List<String>>> get() =
            (words.size - 1 downTo 1).filter { words.size - it <= 3 }.map { words.take(it) to words.drop(it) }
    }

    /** Numbers written like "147-20" in Queens or "W243N2387" in Wisconsin, or for a building that has several. */
    private val JOINED = Regex("""(?i)^\s*(\d+-\d+|[nsew]\d+[nsew]\d+)[a-z]?\s+(?=\S)""")

    fun search(text: String): Search {
        val joined = JOINED.find(text)
        if (joined != null) return search("1 " + text.substring(joined.range.last + 1)).copy(house = joined.groupValues[1].lowercase())
        val zip = Regex("""\s(\d{5})(-\d{4})?\s*$""").find(text)?.groupValues?.get(1)?.toInt() ?: 0
        // The town and street are enough: a ZIP code and a state at the end only get in the way.
        val parts = text.split(',').map(String::trim).filter(String::isNotEmpty)
        val kept = parts.filterIndexed { i, p -> i == 0 || !p.matches(Regex("""(?i)[a-z]{2}(\s+\d{5}(-\d{4})?)?|\d{5}(-\d{4})?|usa?""")) }
        var words = kept.flatMap(::of)
        if (parts.size == 1 && words.size > 2 && words.last().matches(Regex("\\d{5}"))) words = words.dropLast(1)
        val house = words.firstOrNull()?.takeIf { words.size > 1 && it.matches(Regex("\\d+[a-z]?")) }
        return Search(house, if (house == null) words else words.drop(1), zip)
    }
}

/** One spelling for the names of streets, so different lists of addresses agree. Has to match tools/address_words.py. */
object StreetWords {
    val DIRECTIONS = listOf("north", "south", "east", "west", "northeast", "northwest", "southeast", "southwest")
    private val ORDER = listOf("first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth")
    private val NTH = Regex("0*([0-9]+)(st|nd|rd|th)?")
    private val NUMBERED = setOf("street", "avenue", "road", "drive", "place", "court", "lane", "terrace", "way", "circle", "boulevard", "parkway")
    private val COUNTED = setOf("route", "highway", "road", "county", "state", "us", "interstate", "loop", "fm")

    fun key(words: List<String>): String = words.joinToString(" ") { w ->
        // "St" can be short for both, and lists of addresses mix them up, so they count as one word.
        NTH.matchEntire(w)?.groupValues?.get(1) ?: if (w == "saint") "street" else ORDER.indexOf(w).let { if (it >= 0) "${it + 1}" else w }
    }

    /** A key as it would be on a sign. */
    fun show(key: String): String {
        val words = key.split(' ')
        return words.mapIndexed { i, w ->
            val next = words.getOrNull(i + 1)
            when {
                w == "street" && next != null && next !in DIRECTIONS && words.take(i).all { it in DIRECTIONS } -> "Saint"
                w.all(Char::isDigit) && next in NUMBERED && words.getOrNull(i - 1) !in COUNTED -> w + when {
                    w.takeLast(2) in setOf("11", "12", "13") -> "th"
                    w.last() == '1' -> "st"; w.last() == '2' -> "nd"; w.last() == '3' -> "rd"; else -> "th"
                }
                w == "us" || w == "fm" -> w.uppercase()
                else -> w.replaceFirstChar(Char::uppercase)
            }
        }.joinToString(" ")
    }

    /** What a house number could be in the lists, which only have plain numbers. */
    fun numbers(house: String): List<Int> {
        val parts = Regex("\\d+").findAll(house).map { it.value }.toList()
        val joined = parts.first() + parts.drop(1).joinToString("") { if ('-' in house) it.padStart(2, '0') else it }
        return listOfNotNull(joined.toIntOrNull(), parts.first().toIntOrNull()?.takeIf { '-' in house }).distinct()
    }
}
