package app.contained.maps

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.contained.core.GeoPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Property lines and owners: which areas are on the phone, which are coming, and the lot that was tapped. */
class LotsModel(private val context: Context, private val scope: CoroutineScope, server: LotServer = LotServer()) {
    private val fetcher = LotFetcher(context, server)
    private val prefs = context.getSharedPreferences("lots", 0)
    val areas by lazy { LotArea.all(context) }

    /** Areas on the phone, with their size. */
    var here by mutableStateOf<Map<String, Long>>(emptyMap()); private set
    var wanted by mutableStateOf(fetcher.wanted); private set
    /** The area being fetched, and how many of its lots have come. */
    var coming by mutableStateOf<Pair<String, Int>?>(null); private set
    var waiting by mutableStateOf(false); private set
    var notice by mutableStateOf<String?>(null)
    var shown by mutableStateOf(prefs.getBoolean("shown", true)); private set
    var view by mutableStateOf<LotView?>(null); private set
    var picked by mutableStateOf<LotView.Found?>(null); private set

    private val files = Dispatchers.IO.limitedParallelism(1)
    private var job: Job? = null

    init { scope.launch(Dispatchers.Main) { reopen(); resume() } }

    private suspend fun reopen(without: LotArea? = null) {
        val old = view
        val ready = areas.filter { it != without && fetcher.file(it).exists() }
        view = withContext(files) {
            ready.mapNotNull { area -> try { area to LotBook(fetcher.file(area)) } catch (e: Exception) { Log.w(TAG, "lots", e); null } }.takeIf { it.isNotEmpty() }?.let(::LotView)
        }
        here = ready.associate { it.name to fetcher.file(it).length() }
        picked = null
        withContext(files) { old?.close() }
    }

    fun show(on: Boolean) { shown = on; if (!on) picked = null; prefs.edit().putBoolean("shown", on).apply() }

    fun get(vararg more: LotArea) {
        if (fetcher.free < more.sumOf { it.lots * BYTES } * 2 + 1_000_000_000L) { notice = "Not enough free space for that."; return }
        want(wanted + more.map { it.name })
        show(true)
        resume()
    }

    fun delete(area: LotArea) {
        want(wanted - area.name)
        scope.launch(Dispatchers.Main) {
            // A page may still be on its way in, and the map may be drawing from the file.
            while (coming?.first == area.name) delay(100)
            reopen(area)
            withContext(files) { fetcher.delete(area) }
        }
    }

    private fun want(areas: Set<String>) { wanted = areas; fetcher.wanted = areas }

    /** Goes on with what was asked for, also after the app was closed halfway. */
    fun resume() {
        if (job?.isActive == true || wanted.isEmpty()) return
        job = scope.launch(Dispatchers.Main) {
            val failed = mutableSetOf<String>()
            try {
                while (true) {
                    val area = areas.firstOrNull { it.name in wanted && it.name !in failed } ?: break
                    waiting = !fetcher.onWifi
                    if (waiting) { LotsService.stop(context); delay(10_000); continue }
                    LotsService.start(context)
                    coming = area.name to 0
                    try {
                        val whole = withContext(Dispatchers.IO) {
                            fetcher.fetch(area) { count -> scope.launch(Dispatchers.Main) { if (coming?.first == area.name) coming = area.name to count }; area.name in fetcher.wanted && fetcher.onWifi }
                        }
                        if (whole) { want(wanted - area.name); reopen() }
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Log.w(TAG, "lots ${area.name}", e)
                        failed += area.name
                        notice = "${area.name}'s server stopped answering. What came so far is kept. Tap Go on to try again."
                    } finally { coming = null }
                }
            } finally { waiting = false; LotsService.stop(context) }
        }
    }

    val busy get() = coming != null || waiting

    fun tap(at: GeoPoint) {
        val from = view.takeIf { shown } ?: return
        scope.launch(files) {
            val found = try { from.at(at) } catch (e: Exception) { Log.w(TAG, "lot", e); null }
            withContext(Dispatchers.Main) { if (view === from) picked = found }
        }
    }

    fun drop() { picked = null }

    companion object {
        private const val TAG = "Contained"
        /** About what one lot takes up on the phone. */
        const val BYTES = 150L
        const val CLOSED = "Alcona, Alger, Alpena, Baraga, Berrien, Calhoun, Chippewa, Clare, Crawford, Dickinson, Gogebic, Gratiot, Houghton, Huron, Iosco, Iron, Isabella, Jackson, Kalkaska, Keweenaw, Lake, Lapeer, Livingston, Luce, Mackinac, Manistee, Mason, Mecosta, Menominee, Missaukee, Montmorency, Oceana, Ogemaw, Ontonagon, Osceola, Oscoda, Otsego, Sanilac, Schoolcraft, Shiawassee, St. Clair, St. Joseph, Tuscola, Wexford"
    }
}
