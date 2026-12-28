package app.contained.maps

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import app.contained.core.GeoPoint
import app.contained.core.LotShape
import java.io.Closeable
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Who publishes the property records of one county, and what their fields are called. Listed in assets/lots-michigan.json. */
class LotArea(json: JSONObject) {
    class Part(json: JSONObject) {
        private val fields = { key: String -> json.optJSONArray(key).let { all -> List(all?.length() ?: 0) { all!!.getString(it) } } }
        val url: String = json.getString("url")
        val id: String = json.getString("id")
        val where: String = json.optString("where", "1=1")
        val owner = fields("owner")
        val address = fields("address")
        val town = fields("town")
        val number = fields("number")
        /** The owner of everything in this part, when it is always the same one. */
        val named: String = json.optString("named")
        val place: String = json.optString("place")
        val note: String = json.optString("note")
    }

    val name: String = json.getString("area")
    val lots = json.getInt("lots")
    val owners = json.getBoolean("owners")
    val by: String = json.getString("by")
    val parts: List<Part> = json.getJSONArray("parts").let { all -> List(all.length()) { Part(all.getJSONObject(it)) } }
    /** South, west, north, east. */
    private val box = json.optJSONArray("box")?.let { b -> List(4) { b.getDouble(it) } }
    /** Whether this may be the county around [p]. The state-wide records are always near. */
    fun near(p: GeoPoint) = box?.let { (s, w, n, e) -> p.lat in s..n && p.lon in w..e } ?: false
    val file: String get() = name.lowercase().filter { it.isLetterOrDigit() || it == ' ' }.replace(' ', '-') + ".lots"

    companion object {
        fun all(context: Context): List<LotArea> =
            JSONArray(context.assets.open("lots-michigan.json").bufferedReader().use { it.readText() }).let { all -> List(all.length()) { LotArea(all.getJSONObject(it)) } }
    }
}

/** A piece of land. [rings] are its outlines, with latitude and longitude taking turns. */
class Lot(val id: Long, val owner: String, val address: String, val number: String, val acres: Double, val note: String, val rings: List<DoubleArray>)

/** The property records of one area on the phone. */
class LotBook(private val file: File, write: Boolean = false) : Closeable {
    private val db: SQLiteDatabase = SQLiteDatabase.openDatabase(file.path, null,
        SQLiteDatabase.NO_LOCALIZED_COLLATORS or if (write) SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY else SQLiteDatabase.OPEN_READONLY)

    init {
        if (write) {
            db.execSQL("CREATE TABLE IF NOT EXISTS lots(id INTEGER PRIMARY KEY, owner TEXT, address TEXT, number TEXT, acres REAL, note TEXT, shape BLOB)")
            // Which lots reach into which hundredth of a degree.
            db.execSQL("CREATE TABLE IF NOT EXISTS cells(cell INTEGER, lot INTEGER, PRIMARY KEY(cell, lot)) WITHOUT ROWID")
            db.execSQL("CREATE TABLE IF NOT EXISTS notes(name TEXT PRIMARY KEY, value TEXT)")
        }
    }

    fun note(name: String): String? = db.rawQuery("SELECT value FROM notes WHERE name = ?", arrayOf(name)).use { if (it.moveToFirst()) it.getString(0) else null }

    /** Adds [lots] and [notes] together, so a download that is cut off goes on from the right place. */
    fun add(lots: List<Lot>, notes: Map<String, String>) {
        db.beginTransaction()
        try {
            val row = db.compileStatement("INSERT INTO lots(owner, address, number, acres, note, shape) VALUES(?, ?, ?, ?, ?, ?)")
            val cell = db.compileStatement("INSERT OR IGNORE INTO cells VALUES(?, ?)")
            for (lot in lots) {
                listOf(lot.owner, lot.address, lot.number).forEachIndexed { i, text -> row.bindString(i + 1, text) }
                row.bindDouble(4, lot.acres)
                row.bindString(5, lot.note)
                row.bindBlob(6, LotShape.pack(lot.rings))
                val id = row.executeInsert()
                for (c in LotShape.cells(lot.rings)) { cell.bindLong(1, c); cell.bindLong(2, id); cell.executeInsert() }
            }
            for ((name, value) in notes) db.execSQL("INSERT OR REPLACE INTO notes VALUES(?, ?)", arrayOf(name, value))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun inCell(cell: Long): List<Lot> =
        db.rawQuery("SELECT id, owner, address, number, acres, note, shape FROM cells JOIN lots ON id = lot WHERE cell = $cell", null).use { c ->
            buildList {
                while (c.moveToNext()) add(Lot(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getDouble(4), c.getString(5), LotShape.unpack(c.getBlob(6))))
            }
        }

    override fun close() = db.close()
}

/** What the map shows of the property records. The lots of the last places looked at stay in memory. */
class LotView(private val books: List<Pair<LotArea, LotBook>>) : Closeable {
    class Found(val lot: Lot, val area: LotArea, val date: String, val at: GeoPoint)

    private val dates = books.associate { (area, book) -> area to book.note(LotFetcher.DATE).orEmpty() }
    private var open = true
    private val read = object : LinkedHashMap<Long, List<Pair<LotArea, Lot>>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<Pair<LotArea, Lot>>>) = size > 150
    }

    @Synchronized private fun cell(cell: Long) = if (!open) emptyList() else read.getOrPut(cell) { books.flatMap { (area, book) -> book.inCell(cell).map { area to it } } }

    fun within(south: Double, west: Double, north: Double, east: Double): List<Lot> =
        LotShape.cells(south, west, north, east).flatMap(::cell).distinctBy { (area, lot) -> area to lot.id }.map { it.second }

    /** The smallest lot at a place, since a condo can lie inside the lot of its building. */
    fun at(point: GeoPoint): Found? = LotShape.cells(point.lat, point.lon, point.lat, point.lon).flatMap(::cell)
        .filter { (_, lot) -> LotShape.inside(lot.rings, point) }.minWithOrNull(compareBy({ it.second.acres }, { it.second.owner.isEmpty() }))
        ?.let { (area, lot) -> Found(lot, area, dates[area].orEmpty(), point) }

    @Synchronized override fun close() { open = false; read.clear(); books.forEach { it.second.close() } }
}
