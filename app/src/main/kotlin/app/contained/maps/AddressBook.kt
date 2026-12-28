package app.contained.maps

import android.database.sqlite.SQLiteDatabase
import app.contained.core.Geo
import app.contained.core.GeoPoint
import app.contained.core.PlaceWords
import app.contained.core.StreetWords
import java.io.Closeable
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The house numbers of one US state, made by tools/make_addresses.py from public address records.
 * Streets without records have the number ranges of the Census Bureau instead, which say about where a number should be.
 */
class AddressBook(private val file: File) : Closeable {
    private val db = open(file)
    private class Town(val name: String, val words: List<List<String>>)
    private val towns = HashMap<Int, Town>().apply {
        db.rawQuery("SELECT id, name, also FROM towns", null).use { c ->
            while (c.moveToNext()) put(c.getInt(0), Town(c.getString(1), listOfNotNull(c.getString(1), c.getString(2)).map(PlaceWords::of)))
        }
    }

    private class Street(val id: Long, val words: String, val fit: Int)

    /**
     * The places with this house number, best first. [settled] says where the map has a town called that and how far it reaches,
     * since the records often leave the town out or name another one.
     */
    fun find(search: PlaceWords.Search, around: GeoPoint, most: Int, settled: (List<String>) -> List<Pair<GeoPoint, Double>>): List<Place> {
        val numbers = StreetWords.numbers(search.house ?: return emptyList())
        val ways = listOf(search.words to null) + search.withTown.map { (street, town) -> street to town }
        val found = ways.flatMap { (words, town) ->
            val spots = town?.let(settled).orEmpty()
            // How far off a place is: from here, or else from the town that was asked for. Null when it isn't by that town.
            fun off(at: GeoPoint, id: Int): Double? {
                val here = Geo.meters(around, at)
                if (town == null) return here
                val share = if (towns[id]?.words?.contains(town) == true) 0.0 else spots.minOfOrNull { (middle, reach) -> Geo.meters(middle, at) / reach } ?: return null
                return if (share < 1.5) share * 20_000 + here * 0.02 else null
            }
            streets(StreetWords.key(words)).flatMap { street ->
                doors(street, numbers, search.house!!, search.zip, around, ::off)
            }
        }.sortedBy { it.second }.map { it.first }
        val kept = mutableListOf<Place>()
        // The same house can be in the records twice, with and without its town.
        for (place in found) if (kept.size < most && kept.none { it.name == place.name && Geo.meters(it.at, place.at) < 500 }) kept += place
        return kept
    }

    /** Streets whose name starts with [key], also when a direction in front was left out. */
    private fun streets(key: String): List<Street> {
        if (key.isEmpty()) return emptyList()
        val starts = listOf(key) + if (key.substringBefore(' ') in StreetWords.DIRECTIONS) emptyList() else StreetWords.DIRECTIONS.map { "$it $key" }
        return starts.flatMapIndexed { i, start ->
            db.rawQuery("SELECT id, words FROM names WHERE words >= ? AND words < ? LIMIT 40", arrayOf(start, start + "\uFFFF")).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val words = c.getString(1)
                        add(Street(c.getLong(0), words, (if (i > 0) 1 else 0) + when { words == start -> 0; words.startsWith("$start ") -> 1; else -> 3 }))
                    }
                }
            }
        }
    }

    /** Each with how far it is by [off], in meters stretched by how poorly it fits. */
    private fun doors(street: Street, numbers: List<Int>, typed: String, zip: Int, around: GeoPoint, off: (GeoPoint, Int) -> Double?): List<Pair<Place, Double>> {
        val out = mutableListOf<Pair<Place, Double>>()
        val name = "${typed.uppercase()} ${StreetWords.show(street.words)}"
        fun add(at: GeoPoint, kind: String, town: Int, inZip: Int, penalty: Double) {
            val far = off(at, town) ?: return
            val wrongZip = if (zip != 0 && inZip != zip) 1_000_000.0 else 0.0
            out += Place(name, kind, at, towns[town]?.name.orEmpty(), Geo.meters(around, at)) to (far + 200) * (1 + street.fit) + penalty + wrongZip
        }
        db.rawQuery("SELECT town, zip, lat, lon, data FROM points WHERE name = ${street.id}", null).use { c ->
            while (c.moveToNext()) {
                val read = Bytes(c.getBlob(4))
                var number = 0
                var lat = c.getInt(2)
                var lon = c.getInt(3)
                var best: GeoPoint? = null
                var gap = 41
                var by = 0
                while (read.more) {
                    number += read.plain()
                    lat += read.signed()
                    lon += read.signed()
                    for (wanted in numbers) if (abs(wanted - number) < gap) { gap = abs(wanted - number); by = number; best = GeoPoint(lat / UNIT, lon / UNIT) }
                    if (gap == 0 || number > numbers.max() + 40) break
                }
                val at = best ?: continue
                if (gap == 0) add(at, "address", c.getInt(0), c.getInt(1), 0.0) else add(at, "about here, by number $by", c.getInt(0), c.getInt(1), 6_000.0 + 100 * gap)
            }
        }
        db.rawQuery("SELECT zip, lat, lon, data FROM ranges WHERE name = ${street.id}", null).use { c ->
            while (c.moveToNext()) {
                val read = Bytes(c.getBlob(3))
                var lat = c.getInt(1)
                var lon = c.getInt(2)
                while (read.more) {
                    val from = read.plain()
                    val to = from + read.signed()
                    val line = List(read.plain()) { lat += read.signed(); lon += read.signed(); GeoPoint(lat / UNIT, lon / UNIT) }
                    // The even numbers are on one side of a street and the odd ones on the other.
                    val wanted = numbers.firstOrNull { it in min(from, to)..max(from, to) && ((from - to) % 2 != 0 || (it - from) % 2 == 0) } ?: continue
                    val at = along(line, if (from == to) 0.5 else (wanted - from).toDouble() / (to - from))
                    add(at, "about here, by the numbers on this block", 0, c.getInt(0), 3_000.0)
                }
            }
        }
        return out
    }

    private fun along(line: List<GeoPoint>, share: Double): GeoPoint {
        var left = share * line.zipWithNext().sumOf { (a, b) -> Geo.meters(a, b) }
        for ((a, b) in line.zipWithNext()) {
            val long = Geo.meters(a, b)
            if (left <= long && long > 0) return Geo.between(a, b, left / long)
            left -= long
        }
        return line.last()
    }

    private class Bytes(private val data: ByteArray) {
        private var i = 0
        val more get() = i < data.size
        fun plain(): Int {
            var value = 0
            var shift = 0
            while (true) {
                val b = data[i++].toInt()
                value = value or ((b and 127) shl shift)
                if (b >= 0) return value
                shift += 7
            }
        }
        fun signed(): Int = plain().let { (it ushr 1) xor -(it and 1) }
    }

    override fun close() = db.close()

    companion object {
        private const val UNIT = 1e5
        private fun open(file: File) = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)

        /** Whether [file] arrived whole. */
        fun sound(file: File) = try {
            // A file that isn't a database would be deleted by Android on opening it, so its first bytes are read first.
            file.inputStream().use { String(it.readNBytes(15), Charsets.US_ASCII) } == "SQLite format 3" &&
                open(file).use { db -> db.version == 1 && db.rawQuery("SELECT count(*) FROM towns", null).use { it.moveToFirst() } }
        } catch (_: Exception) { false }
    }
}
