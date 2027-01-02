package app.contained.maps

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import app.contained.core.GeoPoint
import app.contained.core.MapRegion
import app.contained.core.MapRegions
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import org.json.JSONArray
import org.json.JSONObject
import org.mapsforge.map.reader.MapFile

/** The public servers with ready-made map and road files. Only asked when the user looks for a map to download. */
open class MapServer {
    protected open fun <T> open(url: String, method: String, range: String?, read: (HttpURLConnection) -> T): T {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("User-Agent", "ContainedApp/0.15 (Android; offline maps)")
            if (method == "HEAD") connection.setRequestProperty("Accept-Encoding", "identity")
            range?.let { connection.setRequestProperty("Range", it) }
            return read(connection)
        } finally { connection.disconnect() }
    }

    open fun text(url: String): String = open(url, "GET", null) {
        if (it.responseCode != 200) throw IOException("HTTP ${it.responseCode} for $url")
        it.inputStream.use { page -> page.readNBytes(4_000_000).toString(Charsets.UTF_8) }
    }

    /** Null when there is no such file. 0 when the server doesn't say how big it is. */
    open fun size(url: String): Long? = open(url, "HEAD", null) {
        when (it.responseCode) { 200 -> it.contentLengthLong.coerceAtLeast(0); 404 -> null; else -> throw IOException("HTTP ${it.responseCode} for $url") }
    }

    open fun start(url: String, bytes: Int): ByteArray = open(url, "GET", "bytes=0-${bytes - 1}") {
        if (it.responseCode !in 200..206) throw IOException("HTTP ${it.responseCode} for $url")
        it.inputStream.use { file -> file.readNBytes(bytes) }
    }
}

/** What has to be fetched for a region. [roads] is all it uses, also those already here. */
class MapPlan(val region: MapRegion, val roads: List<String>, val files: List<File>) {
    class File(val name: String, val url: String, val bytes: Long)
    val bytes get() = files.sumOf { it.bytes }
}

/** The maps on this phone. Each is a map to draw plus the road files under it, which neighboring maps share. */
class MapStore(private val context: Context, private val server: MapServer) {
    val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "maps").apply { mkdirs() }
    val roads = File(dir, "roads").apply { mkdirs() }
    private val addresses = File(dir, "addresses").apply { mkdirs() }
    private val names = File(context.filesDir, "map-names").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("maps", 0)
    private val ids = context.getSharedPreferences("maps-downloads", 0)
    private val manager by lazy { context.getSystemService(DownloadManager::class.java) }

    private fun saved() = JSONObject(prefs.getString("regions", "{}")!!)
    private fun roadsOf(region: JSONObject) = strings(region, "roads")
    private fun strings(region: JSONObject, key: String) = region.optJSONArray(key)?.let { all -> List(all.length(), all::getString) }.orEmpty()

    /** Regions with a file that neither arrived nor is on its way. */
    fun broken(): Set<String> = saved().let { all ->
        all.keys().asSequence().filter { path -> strings(all.getJSONObject(path), "need").any { !File(dir, it).exists() && !ids.contains(it) } }.toSet()
    }

    /** Every region the user asked for, whether or not it has arrived. */
    fun regions(): List<MapRegion> = regionsIn(saved())
    private fun regionsIn(all: JSONObject): List<MapRegion> = all.let {
        all.keys().asSequence().map { path -> all.getJSONObject(path).let { MapRegion(path, false, map(path).length(), it.optString("date")) } }.sortedBy { it.name }.toList()
    }

    private fun map(path: String) = File(dir, path.replace('/', '_') + ".map")
    fun map(region: MapRegion) = map(region.path)
    fun names(region: MapRegion) = File(names, region.id + ".names")
    fun addresses(region: MapRegion): File? = region.addresses?.let { File(addresses, it) }?.takeIf { it.exists() && !ids.contains("addresses/${it.name}") }
    /** Whether house numbers can still be added, such as for a map from before the app had them. */
    fun lacksAddresses(region: MapRegion) = ready(region) && region.addresses?.let { !File(addresses, it).exists() && !ids.contains("addresses/$it") } == true
    fun ready(region: MapRegion) = map(region).let { it.exists() && !ids.contains(it.name) }

    fun list(folder: String): List<MapRegion> {
        var trouble: IOException? = null
        for (host in HOSTS) try {
            return MapRegions.parseListing(server.text("$host/v5/${if (folder.isEmpty()) "" else "$folder/"}"), folder).filter { it.path != "world" }
        } catch (e: IOException) { trouble = e }
        throw trouble!!
    }

    fun plan(region: MapRegion): MapPlan {
        val (url, bytes) = HOSTS.firstNotNullOfOrNull { host ->
            val url = "$host/v5/${region.path}.map"
            try { server.size(url)?.let { url to it } } catch (_: IOException) { null }
        } ?: throw IOException("No server has ${region.path}")
        val outline = HOSTS.firstNotNullOfOrNull { host ->
            try { MapRegions.parseOutline(server.text("$host/poly/${region.path}.poly")).takeIf { it.isNotEmpty() } } catch (_: IOException) { null }
        } ?: listOf(box(server.start(url, 64)))
        val roads = MapRegions.roadFiles(outline)
        val missing = roads.filter { !File(this.roads, it).exists() }.mapNotNull { name ->
            // Out at sea there are no roads, and no file.
            server.size("$ROADS/$name")?.let { MapPlan.File("roads/$name", "$ROADS/$name", it) }
        }
        val map = map(region)
        val numbers = region.addresses?.takeIf { !File(addresses, it).exists() }?.let { name ->
            // The map is of use without these, so it doesn't wait for them.
            try { server.size("$ADDRESSES/$name")?.let { MapPlan.File("addresses/$name", "$ADDRESSES/$name", it) } } catch (_: IOException) { null }
        }
        return MapPlan(region, roads, (if (map.exists()) emptyList() else listOf(MapPlan.File(map.name, url, bytes))) + missing + listOfNotNull(numbers))
    }

    /** The corners from the first bytes of a map file. */
    private fun box(head: ByteArray): List<GeoPoint> {
        if (head.size < 60 || String(head, 0, 20, Charsets.US_ASCII) != "mapsforge binary OSM") throw IOException("Not a map")
        val (south, west, north, east) = ByteBuffer.wrap(head, 44, 16).let { b -> List(4) { b.int / 1e6 } }
        return listOf(GeoPoint(south, west), GeoPoint(south, east), GeoPoint(north, east), GeoPoint(north, west))
    }

    fun start(plan: MapPlan) {
        val all = saved()
        val need = all.optJSONObject(plan.region.path)?.let { strings(it, "need") }.orEmpty() + plan.files.map { it.name }
        all.put(plan.region.path, JSONObject().put("roads", JSONArray(plan.roads)).put("need", JSONArray(need.distinct())).put("date", plan.region.date))
        prefs.edit().putString("regions", all.toString()).apply()
        for (file in plan.files) {
            if (ids.contains(file.name)) continue
            val request = DownloadManager.Request(Uri.parse(file.url)).setTitle("Map of ${plan.region.name}")
                .setAllowedOverMetered(false).setDestinationUri(Uri.fromFile(File(dir, file.name)))
            ids.edit().putLong(file.name, manager.enqueue(request)).apply()
        }
    }

    class Progress(val done: Long, val total: Long, val waiting: Boolean)

    /** Settles finished downloads and says how far the others are. [failed] hears the files that didn't make it. */
    fun progress(failed: (String) -> Unit): Progress? {
        var done = 0L
        var total = 0L
        var waiting = false
        var running = false
        for ((name, id) in ids.all.mapValues { it.value as Long }) {
            manager.query(DownloadManager.Query().setFilterById(id)).use { c ->
                fun value(column: String) = c.getLong(c.getColumnIndexOrThrow(column))
                val status = if (c.moveToFirst()) value(DownloadManager.COLUMN_STATUS).toInt() else DownloadManager.STATUS_FAILED
                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> { ids.edit().remove(name).commit(); if (!sound(File(dir, name))) { File(dir, name).delete(); failed(name) } }
                    DownloadManager.STATUS_FAILED -> { manager.remove(id); ids.edit().remove(name).commit(); File(dir, name).delete(); failed(name) }
                    else -> {
                        running = true
                        done += value(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR).coerceAtLeast(0)
                        total += value(DownloadManager.COLUMN_TOTAL_SIZE_BYTES).coerceAtLeast(0)
                        waiting = waiting || status == DownloadManager.STATUS_PAUSED
                    }
                }
            }
        }
        return if (running) Progress(done, total, waiting) else null
    }

    private fun sound(file: File) = when (file.extension) {
        "map" -> try { MapFile(file).close(); true } catch (_: Exception) { false }
        "addr" -> AddressBook.sound(file)
        else -> file.length() > 0
    }

    fun delete(region: MapRegion) {
        val all = saved()
        val mine = all.optJSONObject(region.path)?.let(::roadsOf).orEmpty()
        all.remove(region.path)
        val kept = all.keys().asSequence().flatMap { roadsOf(all.getJSONObject(it)) }.toSet()
        val others = regionsIn(all).mapNotNull { it.addresses }
        prefs.edit().putString("regions", all.toString()).commit()
        for (name in listOf(map(region).name) + (mine - kept).map { "roads/$it" } + listOfNotNull(region.addresses?.takeIf { it !in others }?.let { "addresses/$it" })) {
            if (ids.contains(name)) { manager.remove(ids.getLong(name, 0)); ids.edit().remove(name).commit() }
            File(dir, name).delete()
        }
        names(region).delete()
    }

    companion object {
        /** The first is a fast mirror, which the map makers ask people to use for downloads. */
        val HOSTS = listOf("https://ftp-stud.hs-esslingen.de/pub/Mirrors/download.mapsforge.org/maps", "https://download.mapsforge.org/maps")
        /** Made with tools/make_addresses.py and kept next to the app. */
        const val ADDRESSES = "https://raw.githubusercontent.com/Beefnasty96/Custom-ai/addresses/us"
        const val ROADS = "https://brouter.de/brouter/segments4"
    }
}
