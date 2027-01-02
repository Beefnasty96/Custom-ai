package app.contained.maps

import android.content.Context
import android.net.ConnectivityManager
import app.contained.core.LotShape
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONException
import org.json.JSONObject

/** Reads the public map servers of counties. Only asked for a county the user picked. */
open class LotServer {
    open fun ask(url: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 20_000
            connection.readTimeout = 90_000
            connection.setRequestProperty("User-Agent", "ContainedApp/0.15 (Android; offline maps)")
            if (connection.responseCode != 200) throw IOException("HTTP ${connection.responseCode} from ${connection.url.host}")
            val answer = JSONObject(connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
            // These servers say 200 also when something went wrong.
            answer.optJSONObject("error")?.let { throw IOException("${connection.url.host}: ${it.optString("message")}") }
            return answer
        } catch (e: JSONException) { throw IOException("Not an answer from ${connection.url.host}", e) } finally { connection.disconnect() }
    }
}

/** The areas on this phone, and those still coming. Records go straight from the county's own server to the phone. */
class LotFetcher(private val context: Context, private val server: LotServer) {
    private val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "maps/lots").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("lots", 0)

    var wanted: Set<String>
        get() = prefs.getStringSet("wanted", emptySet())!!.toSet()
        set(value) = prefs.edit().putStringSet("wanted", value).apply()

    fun file(area: LotArea) = File(dir, area.file)
    private fun part(area: LotArea) = File(dir, area.file + ".part")
    val free get() = dir.usableSpace
    val onWifi get() = context.getSystemService(ConnectivityManager::class.java).let { it.activeNetwork != null && !it.isActiveNetworkMetered }

    fun delete(area: LotArea) { for (file in listOf(file(area), part(area))) SQLiteDatabaseFiles.delete(file) }

    /** Fetches an area, or the rest of it. [on] hears how many lots are here and says whether to go on. */
    fun fetch(area: LotArea, on: (Int) -> Boolean): Boolean {
        val whole = LotBook(part(area), true).use { book ->
            var count = book.note("count")?.toInt() ?: 0
            for ((i, source) in area.parts.withIndex()) {
                if (book.note("done $i") != null) continue
                val about = server.ask("${source.url}?f=json")
                val changed = about.optJSONObject("editingInfo")?.optLong("dataLastEditDate") ?: 0
                if (i == 0) book.add(emptyList(), mapOf(DATE to if (changed > 0) SimpleDateFormat("'updated' MMMM yyyy", Locale.US).format(Date(changed)) else SimpleDateFormat("'downloaded' MMMM yyyy", Locale.US).format(Date())))
                var page = about.optInt("maxRecordCount", 1_000).coerceIn(100, 2_000)
                var last = book.note("last $i")?.toLong() ?: -1L
                var tries = 0
                while (true) {
                    if (!on(count)) return@use false
                    val features = try { server.ask(address(source, last, page)).getJSONArray("features") } catch (e: Exception) {
                        // Some servers give up on a large page.
                        if (++tries > 5 || e !is IOException && e !is JSONException) throw IOException(e)
                        page = maxOf(100, page / 2)
                        Thread.sleep(if (server.javaClass == LotServer::class.java) 2_000L * tries else 0)
                        continue
                    }
                    tries = 0
                    if (features.length() == 0) break
                    val lots = (0 until features.length()).mapNotNull { n ->
                        val feature = features.getJSONObject(n)
                        last = maxOf(last, feature.getJSONObject("attributes").getLong(source.id))
                        lot(source, feature)
                    }
                    count += lots.size
                    book.add(lots, mapOf("last $i" to "$last", "count" to "$count"))
                }
                book.add(emptyList(), mapOf("done $i" to "yes"))
            }
            true
        }
        if (whole) { SQLiteDatabaseFiles.delete(file(area)); if (!part(area).renameTo(file(area))) throw IOException("Couldn't keep ${area.name}") }
        return whole
    }

    private fun address(source: LotArea.Part, last: Long, page: Int): String {
        val fields = (listOf(source.id) + source.owner + source.address + source.town + source.number).distinct().joinToString(",")
        val query = mapOf("where" to "(${source.where}) AND ${source.id} > $last", "orderByFields" to source.id, "outFields" to fields, "returnGeometry" to "true",
            "outSR" to "4326", "geometryPrecision" to "6", "maxAllowableOffset" to "0.000004", "resultRecordCount" to "$page", "f" to "json")
        return source.url + "/query?" + query.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
    }

    private fun lot(source: LotArea.Part, feature: JSONObject): Lot? {
        val shape = feature.optJSONObject("geometry")?.optJSONArray("rings") ?: return null
        val rings = List(shape.length()) { r -> shape.getJSONArray(r).let { ring -> DoubleArray(ring.length() * 2) { ring.getJSONArray(it / 2).getDouble(1 - it % 2) } } }.filter { it.size >= 6 }
        if (rings.isEmpty()) return null
        val given = feature.getJSONObject("attributes")
        fun words(fields: List<String>, between: String) = fields.map { f -> if (given.isNull(f)) "" else given.get(f).toString().replace(Regex("\\s+"), " ").trim(' ', ',') }
            .filter { it.isNotEmpty() && it != "0" }.distinct().joinToString(between)
        val street = words(source.address, " ")
        val town = words(source.town, " ").ifEmpty { source.place }
        return Lot(0, source.named.ifEmpty { words(source.owner, ", ") }, if (street.isEmpty() || town.isEmpty() || town in street) street else "$street, $town",
            words(source.number, " "), LotShape.acres(rings), source.note, rings)
    }

    companion object { const val DATE = "date" }
}

private object SQLiteDatabaseFiles {
    fun delete(file: File) { if (file.exists()) android.database.sqlite.SQLiteDatabase.deleteDatabase(file) }
}
