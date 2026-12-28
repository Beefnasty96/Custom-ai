package app.contained.maps

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import app.contained.core.Geo
import app.contained.core.GeoPoint
import app.contained.core.PlaceWords
import java.io.Closeable
import java.io.File
import kotlin.math.floor
import org.mapsforge.core.model.Tag
import org.mapsforge.core.model.Tile
import org.mapsforge.core.util.MercatorProjection
import org.mapsforge.map.reader.MapFile

data class Place(val name: String, val kind: String, val at: GeoPoint, val near: String = "", val meters: Double? = null)

/** Every named street and place of one map, so they can be found by name offline. */
class PlaceIndex(private val file: File) : Closeable {
    private val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
    private class Town(val name: String, val words: List<String>, val at: GeoPoint, val reach: Double)
    private val towns: List<Town> = db.rawQuery("SELECT shown, kind, lat, lon FROM names WHERE names MATCH 'words:settlement'", null).use { c ->
        buildList { while (c.moveToNext()) add(Town(c.getString(0), PlaceWords.of(c.getString(0)), GeoPoint(c.getDouble(2), c.getDouble(3)), REACH[c.getString(1)] ?: 2_000.0)) }
    }

    fun town(at: GeoPoint): String = towns.filter { Math.abs(it.at.lat - at.lat) < 0.2 && Math.abs(it.at.lon - at.lon) < 0.3 }
        .map { it to Geo.meters(it.at, at) / it.reach }.minByOrNull { it.second }?.takeIf { it.second < 3 }?.first?.name.orEmpty()

    /** The towns called [words], and how far each is felt. */
    fun called(words: List<String>): List<Pair<GeoPoint, Double>> = towns.filter { it.words == words }.map { it.at to it.reach }

    fun find(search: PlaceWords.Search, around: GeoPoint, most: Int): List<Place> {
        if (search.words.isEmpty()) return emptyList()
        // "Main Street Ithaca" can be a street in a town, or a name of its own.
        val inTown = search.withTown.flatMap { (what, where) ->
            towns.filter { it.words == where }.flatMap { town ->
                match(what, town.at, 400).filter { it.meters!! < town.reach * 3 }.take(5)
            }
        }.map { it.copy(meters = Geo.meters(around, it.at)) }
        val named = match(search.words, around, 4_000)
        val wanted = search.words.joinToString(" ")
        val (exact, rest) = named.partition { PlaceWords.of(it.name).joinToString(" ") == wanted }
        return (exact + inTown + rest).distinctBy { Triple(it.name, it.kind, "%.2f %.2f".format(it.at.lat, it.at.lon)) }.take(most)
            .map { it.copy(near = town(it.at).takeIf { t -> t != it.name }.orEmpty()) }
    }

    private fun match(words: List<String>, around: GeoPoint, most: Int): List<Place> {
        // The last word may still be being typed.
        val query = words.mapIndexed { i, w -> if (i == words.lastIndex) "words:$w*" else "words:$w" }.joinToString(" ")
        val wanted = words.joinToString(" ")
        return db.rawQuery("SELECT shown, kind, lat, lon FROM names WHERE names MATCH ? LIMIT $most", arrayOf(query)).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val at = GeoPoint(c.getDouble(2), c.getDouble(3))
                    add(Place(c.getString(0), c.getString(1), at, meters = Geo.meters(around, at)))
                }
            }
        }.map { p ->
            val name = PlaceWords.of(p.name).joinToString(" ")
            // A town counts from much farther away than a street or a shop.
            val far = p.meters!! / (REACH[p.kind] ?: 1_000.0)
            val what = PlaceWords.of(p.kind + " " + ALSO[p.kind.replace(' ', '_')].orEmpty())
            p to far * when { name == wanted || what.containsAll(words) -> 1.0; name.startsWith(wanted) -> 3.0; else -> 6.0 }
        }.sortedBy { it.second }.map { it.first }
    }

    override fun close() = db.close()

    companion object {
        private const val SETTLEMENT = "settlement"
        /** How far a place of each kind is felt, in meters. */
        private val REACH = mapOf("city" to 15_000.0, "town" to 6_000.0, "village" to 3_000.0, "suburb" to 2_500.0, "hamlet" to 1_500.0,
            "aerodrome" to 10_000.0, "university" to 3_000.0, "college" to 2_500.0, "hospital" to 3_000.0, "bus stop" to 200.0)
        private val TOWNS = setOf("city", "town", "village", "suburb", "hamlet")
        private val PLACE_KEYS = listOf("amenity", "shop", "tourism", "leisure", "historic", "railway", "aeroway", "natural", "waterway", "landuse", "building", "highway", "office", "craft", "sport")
        /** What people call things that OpenStreetMap has another word for. */
        private val ALSO = mapOf("fuel" to "gas station", "fast_food" to "restaurant food", "supermarket" to "grocery store", "doctors" to "doctor",
            "aerodrome" to "airport", "place_of_worship" to "church", "charging_station" to "EV charger", "pharmacy" to "drugstore", "atm" to "ATM cash")

        private fun List<Tag>.value(key: String) = firstOrNull { it.key == key }?.value

        /** Reads the whole map once and writes its names to [file]. False when [stopped] said so. */
        fun build(map: File, file: File, stopped: () -> Boolean, onShare: (Float) -> Unit): Boolean {
            val part = File(file.path + ".part")
            SQLiteDatabase.deleteDatabase(part)
            val source = MapFile(map)
            var whole = false
            try {
                SQLiteDatabase.openOrCreateDatabase(part, null).use { db ->
                    db.rawQuery("PRAGMA journal_mode=OFF", null).use { it.moveToFirst() }
                    db.execSQL("CREATE VIRTUAL TABLE names USING fts4(words, shown, kind, lat, lon, notindexed=shown, notindexed=kind, notindexed=lat, notindexed=lon, tokenize=unicode61)")
                    db.beginTransaction()
                    val seen = HashSet<Long>()
                    fun add(name: String, kind: String, extra: String, at: GeoPoint) {
                        // A long road is in many tiles. It is kept once for about every 4 km, so it is found where it is near.
                        val cell = floor(at.lat * 25).toLong() * 20_000 + floor(at.lon * 25).toLong()
                        if (!seen.add(cell * 1_000_003 xor (name.hashCode().toLong() shl 20) xor kind.hashCode().toLong())) return
                        db.insert("names", null, ContentValues().apply {
                            put("words", (PlaceWords.of(name) + PlaceWords.of(kind) + PlaceWords.of(extra)).joinToString(" "))
                            put("shown", name); put("kind", kind); put("lat", at.lat); put("lon", at.lon)
                        })
                    }
                    val box = source.boundingBox()
                    val size = MercatorProjection.getMapSize(ZOOM, 256)
                    fun x(lon: Double) = MercatorProjection.pixelXToTileX(MercatorProjection.longitudeToPixelX(lon, size), ZOOM, 256)
                    fun y(lat: Double) = MercatorProjection.pixelYToTileY(MercatorProjection.latitudeToPixelY(lat, size), ZOOM, 256)
                    val rows = y(box.maxLatitude)..y(box.minLatitude)
                    for (row in rows) {
                        for (column in x(box.minLongitude)..x(box.maxLongitude)) {
                            if (stopped()) return false
                            val found = source.readNamedItems(Tile(column * DEEP, row * DEEP, DETAIL, 256), Tile(column * DEEP + DEEP - 1, row * DEEP + DEEP - 1, DETAIL, 256)) ?: continue
                            for (poi in found.pois) {
                                val name = poi.tags.value("name") ?: continue
                                val settlement = poi.tags.value("place")
                                val kind = settlement ?: kindOf(poi.tags) ?: "place"
                                add(name, kind.replace('_', ' '), if (settlement in TOWNS) SETTLEMENT else ALSO[kind].orEmpty(), GeoPoint(poi.position.latitude, poi.position.longitude))
                            }
                            for (way in found.ways) {
                                val name = way.tags.value("name") ?: way.tags.value("ref") ?: continue
                                val line = way.latLongs.firstOrNull()?.takeIf { it.isNotEmpty() } ?: continue
                                val road = way.tags.value("highway") != null
                                val at = way.labelPosition ?: if (road) line[line.size / 2]
                                    else org.mapsforge.core.model.LatLong(line.sumOf { it.latitude } / line.size, line.sumOf { it.longitude } / line.size)
                                val kind = if (road) "road" else kindOf(way.tags) ?: "place"
                                add(name, kind.replace('_', ' '), if (road) way.tags.value("ref").orEmpty() else ALSO[kind].orEmpty(), GeoPoint(at.latitude, at.longitude))
                            }
                        }
                        onShare((row - rows.first + 1f) / (rows.last - rows.first + 1))
                    }
                    db.setTransactionSuccessful()
                    db.endTransaction()
                    db.execSQL("INSERT INTO names(names) VALUES('optimize')")
                    whole = true
                }
            } finally {
                source.close()
                if (!whole) SQLiteDatabase.deleteDatabase(part)
            }
            return part.renameTo(file)
        }

        private fun kindOf(tags: List<Tag>): String? = PLACE_KEYS.firstNotNullOfOrNull { key ->
            tags.value(key)?.let { if (it == "yes" || key == "building") key else it }
        }

        private const val ZOOM: Byte = 14
        /** Shops and house numbers only show up this far in. Each tile above holds 8 by 8 of these. */
        private const val DETAIL: Byte = 17
        private const val DEEP = 8
    }
}
