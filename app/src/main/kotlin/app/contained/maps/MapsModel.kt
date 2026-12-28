package app.contained.maps

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.contained.core.Distances
import app.contained.core.Geo
import app.contained.core.GeoPoint
import app.contained.core.MapRegion
import app.contained.core.Navigator
import app.contained.core.PlaceWords
import app.contained.core.Progress
import app.contained.core.Route
import app.contained.core.UnreadableDocument
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where the phone is. [heading] is null while it stands still. */
data class Fix(val at: GeoPoint, val heading: Double?, val speed: Double, val accuracy: Double)

/** Everything behind the Maps tab. It belongs to the app rather than the screen, so directions go on with the screen off. */
class MapsModel(private val context: Context, private val scope: CoroutineScope, server: MapServer = MapServer(), lotServer: LotServer = LotServer()) {
    val lots by lazy { LotsModel(context, scope, lotServer) }
    val store = MapStore(context, server)
    private val planner = RoutePlanner(context, store.roads)
    private val prefs = context.getSharedPreferences("maps", 0)
    val distances = Distances(Locale.getDefault().country in setOf("US", "GB", "LR", "MM", "PR"))

    var regions by mutableStateOf(store.regions()); private set
    /** The map files to draw, in place once they have arrived. */
    var maps by mutableStateOf<List<File>>(emptyList()); private set
    var download by mutableStateOf<MapStore.Progress?>(null); private set
    /** What is being read so its names can be searched, and how far along it is. */
    var indexing by mutableStateOf<Pair<String, Float>?>(null); private set
    var notice by mutableStateOf<String?>(null)
    var folder by mutableStateOf(""); private set
    var listing by mutableStateOf<List<MapRegion>?>(null); private set
    var plan by mutableStateOf<MapPlan?>(null); private set
    var asking by mutableStateOf(false); private set

    var fix by mutableStateOf<Fix?>(null); private set
    var results by mutableStateOf<List<Place>?>(null); private set
    var chosen by mutableStateOf<Place?>(null); private set
    var travel by mutableStateOf(Travel.CAR); private set
    var route by mutableStateOf<Route?>(null); private set
    var planning by mutableStateOf(false); private set
    var progress by mutableStateOf<Progress?>(null); private set
    var navigating by mutableStateOf(false); private set
    var muted by mutableStateOf(prefs.getBoolean("muted", false)); private set
    /** The middle of the map on screen, for searching when the phone's place isn't known. */
    var middle: GeoPoint? = null

    private var indexes = emptyList<PlaceIndex>()
    private var books = emptyList<AddressBook>()
    private var booksOf = emptyList<File>()
    private var reader: MapReader? = null
    private var navigator: Navigator? = null
    private var planJob: Job? = null
    private var searchJob: Job? = null
    private var indexJob: Job? = null
    private var asked = ""
    private var lastReroute = 0L
    @Volatile private var closing = setOf<String>()
    private val files = Dispatchers.IO.limitedParallelism(1)

    // Maps on the phone

    /** Call while the tab is open. Downloads belong to Android and go on without the app. */
    suspend fun refresh() {
        val lost = mutableListOf<String>()
        val running = withContext(files) { store.progress { lost += it } }
        if (lost.isNotEmpty()) notice = "Part of a map didn't download. Tap Maps, then Get the rest."
        val all = withContext(files) { store.regions() }
        val here = all.filter(store::ready)
        val drawn = here.map(store::map)
        broken = withContext(files) { store.broken() }
        download = running
        regions = all
        lacking = here.filter(store::lacksAddresses).map { it.path }.toSet()
        if (drawn != maps || here.mapNotNull(store::addresses) != booksOf) { maps = drawn; reopen(here) }
        if (indexJob?.isActive != true) here.firstOrNull { !store.names(it).exists() }?.let(::index)
    }

    /** Regions that need another try. */
    var broken by mutableStateOf(emptySet<String>()); private set

    /** Regions whose house numbers aren't here. */
    var lacking by mutableStateOf(emptySet<String>()); private set

    private suspend fun reopen(here: List<MapRegion>) {
        withContext(files) { swap(here) }
        // A search typed before the names were ready found nothing.
        if (results != null) search(asked)
    }

    private fun swap(here: List<MapRegion>) {
        val oldIndexes = indexes
        val oldReader = reader
        val oldBooks = books
        booksOf = here.mapNotNull(store::addresses)
        books = booksOf.mapNotNull { try { AddressBook(it) } catch (e: Exception) { Log.w(TAG, "addresses", e); null } }
        indexes = here.map(store::names).filter { it.exists() }.mapNotNull { try { PlaceIndex(it) } catch (e: Exception) { Log.w(TAG, "names", e); it.delete(); null } }
        reader = if (here.isEmpty()) null else MapReader(here.map(store::map))
        oldIndexes.forEach { it.close() }
        oldBooks.forEach { it.close() }
        oldReader?.let { old -> synchronized(planner) { old.close() } }
    }

    private fun index(region: MapRegion) {
        indexJob = scope.launch(Dispatchers.IO) {
            try {
                PlaceIndex.build(store.map(region), store.names(region), { region.path in closing }) { share -> scope.launch(Dispatchers.Main) { if (indexJob?.isActive == true) indexing = region.name to share } }
                withContext(Dispatchers.Main) { reopen(regions.filter(store::ready)) }
            } catch (e: Exception) {
                Log.w(TAG, "index", e)
                withContext(Dispatchers.Main) { notice = "Couldn't get ${region.name} ready for searching. There may be too little free space." }
                delay(60_000)
            }
        }.also { job -> job.invokeOnCompletion { scope.launch(Dispatchers.Main) { indexing = null } } }
    }

    fun browse(to: String) {
        folder = to
        listing = null
        ask { val found = store.list(to); withContext(Dispatchers.Main) { if (folder == to) listing = found } }
    }

    fun consider(region: MapRegion) = ask { val found = store.plan(region); withContext(Dispatchers.Main) { plan = found } }
    fun forgetPlan() { plan = null }

    fun startDownload() {
        val wanted = plan ?: return
        plan = null
        if (wanted.bytes > store.dir.usableSpace - 1_000_000_000L) { notice = "Not enough free space for this map."; return }
        scope.launch(Dispatchers.Main) {
            try { withContext(files) { store.start(wanted) } } catch (e: Exception) { Log.w(TAG, "download", e); notice = "The download couldn't start." }
            refresh()
        }
    }

    fun delete(region: MapRegion) {
        if (navigating) { notice = "Stop the directions first."; return }
        clearRoute()
        closing = closing + region.path
        scope.launch(Dispatchers.Main) {
            // The map has to be let go of everywhere before its file goes.
            indexJob?.join()
            maps = maps - store.map(region)
            reopen(regions.filter { it.path != region.path && store.ready(it) })
            withContext(files) { store.delete(region) }
            closing = closing - region.path
            refresh()
        }
    }

    private fun ask(work: suspend () -> Unit) {
        asking = true
        scope.launch(Dispatchers.IO) {
            try { work() } catch (e: IOException) {
                Log.w(TAG, "map server", e)
                withContext(Dispatchers.Main) { notice = "Couldn't reach the map server. Getting a map needs a connection, using one doesn't." }
            } finally { withContext(Dispatchers.Main) { asking = false } }
        }
    }

    // Finding places

    fun search(text: String) {
        asked = text
        searchJob?.cancel()
        if (text.isBlank()) { results = null; return }
        val around = fix?.at ?: middle ?: GeoPoint(0.0, 0.0)
        searchJob = scope.launch(files) {
            delay(200)
            val found = try { find(text, around) } catch (e: Exception) { Log.w(TAG, "search", e); emptyList() }
            withContext(Dispatchers.Main) { results = found }
        }
    }

    private fun find(text: String, around: GeoPoint): List<Place> {
        Geo.parse(text)?.let { return listOf(Place("%.5f, %.5f".format(Locale.ROOT, it.lat, it.lon), "spot", it, meters = Geo.meters(around, it))) }
        val search = PlaceWords.search(text)
        val streets = indexes.flatMap { it.find(search, around, 30) }.let { all -> if (indexes.size > 1) all.sortedBy { it.meters } else all }
        val number = search.house ?: return streets
        val known = books.flatMap { it.find(search, around, 12) { town -> indexes.flatMap { names -> names.called(town) } } }
            .let { all -> if (books.size > 1) all.sortedBy { it.meters } else all }
            .map { it.copy(near = it.near.ifEmpty { indexes.firstNotNullOfOrNull { names -> names.town(it.at).ifEmpty { null } }.orEmpty() }) }
        var tries = 0
        val doors = streets.map { street ->
            if (street.kind != "road" || tries++ >= 6) return@map street
            val door = reader?.house(number, street) ?: return@map street.copy(kind = "road, number $number not on the map")
            Place("$number ${street.name}", if (door.instead == null) "address" else "about here, by number ${door.instead}", door.at, street.near, Geo.meters(around, door.at))
        }.distinctBy { Triple(it.name, it.near, it.kind) }
        // A number can be part of a name, such as "7 Eleven".
        val whole = indexes.flatMap { it.find(PlaceWords.Search(null, listOf(number) + search.words), around, 5) }
        // What the map itself knows only helps where the address records have nothing.
        val more = if (known.isEmpty()) doors else doors.filter { door -> door.kind == "address" && known.none { it.kind == "address" && Geo.meters(it.at, door.at) < 500 } }
        return known.take(8) + more.take(6) + whole + more.drop(6)
    }

    fun choose(place: Place?) { chosen = place; results = null; lots.drop(); if (!navigating) clearRoute() }

    fun drop(at: GeoPoint) {
        if (navigating) return
        choose(Place("Dropped pin", "spot", at, meters = fix?.let { Geo.meters(it.at, at) }))
        scope.launch(files) {
            val near = indexes.firstNotNullOfOrNull { it.town(at).ifEmpty { null } }.orEmpty()
            withContext(Dispatchers.Main) { if (chosen?.at == at) chosen = chosen?.copy(near = near) }
        }
    }

    // Directions

    fun directions(by: Travel = travel) {
        val from = fix?.at ?: run { notice = "Still waiting for GPS. It works best under an open sky."; return }
        val to = chosen ?: return
        travel = by
        plan(from, to.at, null) { found -> route = found }
    }

    private fun plan(from: GeoPoint, to: GeoPoint, heading: Double?, then: (Route) -> Unit) {
        val names = reader ?: run { notice = "Download a map first."; return }
        planJob?.cancel()
        planner.stop()
        planning = true
        planJob = scope.launch(Dispatchers.Main) {
            try { then(withContext(Dispatchers.Default) { planner.plan(from, to, travel, names, heading) }) }
            catch (e: UnreadableDocument) { if (!navigating) notice = e.message }
            catch (e: OutOfMemoryError) { Log.w(TAG, "route", e); notice = "That's too far to plan on the phone in one go. Pick somewhere along the way first." }
            finally { if (planJob === coroutineContext[Job]) planning = false }
        }
    }

    fun clearRoute() {
        planner.stop()
        planJob?.cancel()
        planning = false
        route = null
    }

    fun begin() {
        val r = route ?: return
        navigator = Navigator(r, distances, travel == Travel.FOOT)
        navigating = true
        openVoice()
        DirectionsService.start(context)
        locate(true)
        fix?.let(::moved)
    }

    fun end() {
        navigating = false
        navigator = null
        progress = null
        voice?.stop()
        DirectionsService.stop(context)
        clearRoute()
        if (!watching) quiet()
    }

    fun mute() { muted = !muted; prefs.edit().putBoolean("muted", muted).apply(); if (muted) voice?.stop() }

    // Position

    private val locations by lazy { context.getSystemService(LocationManager::class.java) }
    private var listening = false
    private var watching = false
    private val listener = LocationListener { l: Location ->
        // The satellites' own fixes come first. Wi-Fi and cell guesses only help until those arrive.
        if (l.provider == LocationManager.GPS_PROVIDER) lastGps = SystemClock.elapsedRealtime()
        else if (SystemClock.elapsedRealtime() - lastGps < 10_000) return@LocationListener
        moved(Fix(GeoPoint(l.latitude, l.longitude), if (l.hasBearing() && l.speed > 0.8) l.bearing.toDouble() else null, l.speed.toDouble(), if (l.hasAccuracy()) l.accuracy.toDouble() else 30.0))
    }
    private var lastGps = -60_000L

    val allowed get() = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    val gpsOn get() = locations.isProviderEnabled(LocationManager.GPS_PROVIDER)

    /** The tab is on screen. */
    fun watch(on: Boolean) { watching = on; if (on) locate(false) else if (!navigating) quiet() }

    @SuppressLint("MissingPermission")
    private fun locate(again: Boolean) {
        if (!allowed || (listening && !again)) return
        locations.removeUpdates(listener)
        listening = true
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.FUSED_PROVIDER)) {
            if (provider in locations.allProviders) locations.requestLocationUpdates(provider, 1_000L, 0f, listener, Looper.getMainLooper())
        }
        if (fix == null) locations.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.takeIf { System.currentTimeMillis() - it.time < 600_000 }?.let {
            fix = Fix(GeoPoint(it.latitude, it.longitude), null, 0.0, it.accuracy.toDouble())
        }
    }

    private fun quiet() { if (listening) locations.removeUpdates(listener); listening = false }

    /** Called for each new position. */
    fun moved(now: Fix) {
        fix = now.copy(heading = now.heading ?: fix?.heading)
        val nav = navigator ?: return
        val p = nav.update(now.at, now.speed, now.accuracy)
        progress = p
        p.say?.let(::speak)
        if (p.arrived) return
        if (p.offRoute && !planning && SystemClock.elapsedRealtime() - lastReroute > 8_000) {
            lastReroute = SystemClock.elapsedRealtime()
            val to = nav.route.points.last()
            plan(now.at, chosen?.at ?: to, now.heading?.takeIf { now.speed > 3 }) { found ->
                if (!navigating) return@plan
                route = found
                navigator = Navigator(found, distances, travel == Travel.FOOT)
                speak("New route.")
                fix?.let(::moved)
            }
        }
    }

    // Voice

    /** Replaced by tests. */
    var speaker: ((String) -> Unit)? = null
    private var voice: TextToSpeech? = null
    private var voiceReady = false
    private val waiting = mutableListOf<String>()

    private fun openVoice() {
        if (voice != null || speaker != null) return
        voice = TextToSpeech(context) { status ->
            scope.launch(Dispatchers.Main) {
                if (status != TextToSpeech.SUCCESS) { voice = null; notice = "This phone has no voice installed, so the directions are silent."; return@launch }
                voiceReady = true
                voice?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                waiting.toList().also { waiting.clear() }.forEach(::speak)
            }
        }
    }

    private fun speak(words: String) {
        if (muted) return
        speaker?.let { return it(words) }
        if (!voiceReady) { waiting += words; return }
        voice?.speak(words, TextToSpeech.QUEUE_ADD, null, words)
    }

    private companion object { const val TAG = "Contained" }
}
