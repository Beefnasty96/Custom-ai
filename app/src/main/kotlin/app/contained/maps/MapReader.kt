package app.contained.maps

import app.contained.core.Geo
import app.contained.core.GeoPoint
import java.io.Closeable
import java.io.File
import org.mapsforge.core.model.Tag
import org.mapsforge.core.model.Tile
import org.mapsforge.core.util.MercatorProjection
import org.mapsforge.map.datastore.MapReadResult
import org.mapsforge.map.reader.MapFile

/** Answers questions about a spot on the map: which road it is on, and where a house number is. */
class MapReader(maps: List<File>) : Closeable {
    private val sources = maps.map { MapFile(it) }
    private val read = object : LinkedHashMap<Pair<Int, Int>, List<MapReadResult>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Int, Int>, List<MapReadResult>>) = size > 24
    }

    private fun tileX(lon: Double) = MercatorProjection.longitudeToTileX(lon, ZOOM)
    private fun tileY(lat: Double) = MercatorProjection.latitudeToTileY(lat, ZOOM)

    private fun tile(x: Int, y: Int) = read.getOrPut(x to y) {
        val tile = Tile(x, y, ZOOM, 256)
        sources.filter { it.supportsTile(tile) }.mapNotNull { it.readMapData(tile) }
    }

    private fun name(tags: List<Tag>): String? {
        val kind = tags.firstOrNull { it.key == "highway" }?.value ?: return null
        // The signs on a highway show its number, the ones on a street its name.
        return (if (kind == "motorway" || kind == "trunk") listOf("ref", "name") else listOf("name", "ref"))
            .firstNotNullOfOrNull { key -> tags.firstOrNull { it.key == key }?.value }?.replace(";", " and ")
    }

    /** The name of the road that runs through [at] in the direction [heading], or its number when it has no name. */
    @Synchronized fun road(at: GeoPoint, heading: Double): String {
        var best = ""
        var least = 18.0
        for (way in tile(tileX(at.lon), tileY(at.lat)).flatMap { it.ways }) {
            val name = name(way.tags) ?: continue
            for (line in way.latLongs) for (i in 1 until line.size) {
                val a = GeoPoint(line[i - 1].latitude, line[i - 1].longitude)
                val b = GeoPoint(line[i].latitude, line[i].longitude)
                val across = Geo.apart(Geo.bearing(a, b), heading).let { minOf(it, 180 - it) }
                if (across > 35) continue
                val off = Geo.nearest(at, a, b).second
                if (off < least) { least = off; best = name }
            }
        }
        return best
    }

    /** Whether the road called [name] runs to the left (-1) or right (1) of [at], seen in the direction [heading]. 0 when it isn't close by. */
    @Synchronized fun side(at: GeoPoint, heading: Double, name: String): Int {
        val x = tileX(at.lon)
        val y = tileY(at.lat)
        var least = 150.0
        var side = 0
        for (way in (-1..1).flatMap { dx -> (-1..1).flatMap { dy -> tile(x + dx, y + dy) } }.flatMap { it.ways }) {
            if (name(way.tags) != name) continue
            for (line in way.latLongs) for (i in 1 until line.size) {
                val a = GeoPoint(line[i - 1].latitude, line[i - 1].longitude)
                val b = GeoPoint(line[i].latitude, line[i].longitude)
                val (t, off) = Geo.nearest(at, a, b)
                if (off < least && off > 4) { least = off; side = if ((Geo.bearing(at, Geo.between(a, b, t)) - heading + 720) % 360 < 180) 1 else -1 }
            }
        }
        return side
    }

    /** A door near [street], and its own number when that isn't the one asked for. */
    class Door(val at: GeoPoint, val instead: Int?)

    /** The house with this number by the part of [street] nearest to it, or else the closest number within 40 of it. */
    @Synchronized fun house(number: String, street: Place): Door? {
        val x = tileX(street.at.lon)
        val y = tileY(street.at.lat)
        val nearby = (-REACH..REACH).flatMap { dx -> (-REACH..REACH).flatMap { dy -> tile(x + dx, y + dy) } }
        val lines = nearby.flatMap { it.ways }.filter { way -> way.tags.any { it.key == "highway" } && way.tags.any { it.key == "name" && it.value == street.name } }
            .flatMap { it.latLongs.toList() }.map { line -> line.map { GeoPoint(it.latitude, it.longitude) } }
        val doors = nearby.flatMap { it.pois }.map { it.tags to it.position } + nearby.flatMap { it.ways }.map { it.tags to (it.labelPosition ?: it.latLongs.firstOrNull()?.firstOrNull()) }
        val wanted = number.filter(Char::isDigit).toIntOrNull() ?: return null
        return doors.mapNotNull { (tags, at) ->
            val text = tags.firstOrNull { it.key == "addr:housenumber" }?.value ?: return@mapNotNull null
            if (at == null) return@mapNotNull null
            // One building can have several, written like "157;159" or "1402-1404".
            val numbers = Regex("\\d+").findAll(text).mapNotNull { it.value.toIntOrNull() }.toList()
            val exact = text.equals(number, ignoreCase = true) || wanted in numbers || ('-' in text && numbers.size == 2 && wanted in numbers[0]..numbers[1])
            val closest = numbers.minByOrNull { Math.abs(it - wanted) } ?: return@mapNotNull null
            if (!exact && Math.abs(closest - wanted) > 40) return@mapNotNull null
            val spot = GeoPoint(at.latitude, at.longitude)
            val off = lines.minOfOrNull { line -> line.zipWithNext().minOfOrNull { (a, b) -> Geo.nearest(spot, a, b).second } ?: 1e9 } ?: 1e9
            // The map has the number but not the street it belongs to, so only a house right by the street counts.
            if (off > 60) null else Door(spot, if (exact) null else closest) to off + if (exact) 0.0 else 1_000.0 + 100 * Math.abs(closest - wanted)
        }.minByOrNull { it.second }?.first
    }

    override fun close() = sources.forEach { it.close() }

    private companion object {
        const val ZOOM: Byte = 17
        const val REACH = 5
    }
}
