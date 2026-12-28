package app.contained.core

import kotlin.math.floor

/** A map or a folder of maps in the public list of ready-made OpenStreetMap maps. [path] is like "north-america/us/ohio". */
data class MapRegion(val path: String, val isFolder: Boolean, val bytes: Long = 0, val date: String = "") {
    val name: String get() = if (path.endsWith("/us")) "United States" else path.substringAfterLast('/').split('-').joinToString(" ") { word ->
        if (word == "us") "US" else if (word in SMALL) word else word.replaceFirstChar(Char::uppercase)
    }.replaceFirstChar(Char::uppercase)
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
        "trl" to "trail", "expy" to "expressway", "tpke" to "turnpike", "rte" to "route", "rt" to "route", "mt" to "mount", "ft" to "fort",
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
    data class Search(val house: String?, val words: List<String>) {
        val withTown: List<Pair<List<String>, List<String>>> get() =
            (words.size - 1 downTo 1).filter { words.size - it <= 3 }.map { words.take(it) to words.drop(it) }
    }

    fun search(text: String): Search {
        // The town and street are enough: a ZIP code and a state at the end only get in the way.
        val parts = text.split(',').map(String::trim).filter(String::isNotEmpty)
        val kept = parts.filterIndexed { i, p -> i == 0 || !p.matches(Regex("""(?i)[a-z]{2}(\s+\d{5}(-\d{4})?)?|\d{5}(-\d{4})?|usa?""")) }
        var words = kept.flatMap(::of)
        if (parts.size == 1 && words.size > 2 && words.last().matches(Regex("\\d{5}"))) words = words.dropLast(1)
        val house = words.firstOrNull()?.takeIf { words.size > 1 && it.matches(Regex("\\d+[a-z]?")) }
        return Search(house, if (house == null) words else words.drop(1))
    }
}
