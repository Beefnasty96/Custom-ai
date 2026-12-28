package app.contained.maps

import android.Manifest
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.contained.core.Distances
import app.contained.core.MapRegion
import java.util.Date
import kotlinx.coroutines.delay

internal fun size(bytes: Long) = if (bytes >= 1_000_000_000) "%.1f GB".format(bytes / 1e9) else "${maxOf(1, bytes / 1_000_000)} MB"

@Composable
fun MapScreen(maps: MapsModel) {
    var lots by rememberSaveable { mutableStateOf(false) }
    var managing by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { while (true) { maps.refresh(); delay(2_000) } }
    if (maps.navigating) { managing = false; lots = false }
    if (lots) LotList(maps.lots, maps.middle) { lots = false }
    else if (managing || (maps.maps.isEmpty() && !maps.navigating)) MapList(maps, { lots = true }) { managing = false }
    else TheMap(maps, { lots = true }) { managing = true }
}

@Composable
private fun TheMap(maps: MapsModel, getLots: () -> Unit, manage: () -> Unit) {
    var following by remember { mutableStateOf(maps.navigating) }
    var words by rememberSaveable { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { got ->
        if (got[Manifest.permission.ACCESS_FINE_LOCATION] == true) { maps.watch(true); following = true }
        else maps.notice = "Without precise location the app can't show where you are or give directions. You can allow it in the phone's settings."
    }
    fun locate() {
        if (!maps.allowed) ask.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        else if (!maps.gpsOn) maps.notice = "Location is switched off on this phone. Turn it on from the quick settings."
        else { if (maps.fix == null) maps.notice = "Looking for GPS. The first fix can take a few minutes without a connection, and works best outside."; following = true }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { maps.watch(true) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { maps.watch(false) }
    DisposableEffect(Unit) { onDispose { maps.watch(false) } }
    BackHandler(maps.chosen != null && !maps.navigating) { maps.choose(null) }

    BackHandler(maps.lots.picked != null && !maps.navigating) { maps.lots.drop() }

    val lots = maps.lots
    var zoom by remember { mutableIntStateOf(0) }
    val fix = maps.fix
    val nav = maps.progress
    var fitted by remember { mutableStateOf<Any?>(null) }
    var placed by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        AndroidView({ MapCanvas(it, { following = false }, maps::drop, { if (!maps.navigating) lots.tap(it) }, { zoom = it }) }, Modifier.fillMaxSize(), onRelease = { it.close() }) { view ->
            view.show(maps.maps)
            view.keepScreenOn = maps.navigating
            view.draw(maps.route)
            view.draw(lots.view.takeIf { lots.shown }, lots.picked?.lot)
            view.mark(fix, maps.chosen?.at, nav?.at?.takeIf { !nav.offRoute }, nav?.heading)
            maps.middle = view.middle
            if (maps.navigating) {
                if (following && nav != null) view.follow(nav.at, if (nav.offRoute) fix?.heading ?: nav.heading else nav.heading, fix?.speed ?: 0.0)
            } else {
                val route = maps.route
                val chosen = maps.chosen
                view.northUp(chosen != null)
                val wanted: Any? = route ?: chosen?.at
                if (wanted != fitted) {
                    fitted = wanted
                    if (wanted != null) following = false
                    if (route != null) view.fit(route.points) else if (chosen != null) view.go(chosen.at, 15)
                }
                else if (following && fix != null) { view.go(fix.at, if (placed) 0 else 15); placed = true }
            }
        }
        Text("\u00A9 OpenStreetMap contributors", Modifier.align(Alignment.BottomStart).background(Color.White.copy(alpha = 0.7f)).padding(horizontal = 4.dp),
            color = Color.DarkGray, style = MaterialTheme.typography.labelSmall)
        Column(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (maps.navigating) NextTurn(maps) else {
                OutlinedTextField(words, { words = it; maps.search(it) }, Modifier.fillMaxWidth(), placeholder = { Text("Search a place or address") }, singleLine = true,
                    trailingIcon = if (words.isEmpty()) null else ({ TextButton({ words = ""; maps.search("") }) { Text("Clear") } }), shape = RoundedCornerShape(28.dp),
                    colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = MaterialTheme.colorScheme.surface, unfocusedContainerColor = MaterialTheme.colorScheme.surface))
                maps.indexing?.let { (name, share) ->
                    Card { Column(Modifier.padding(12.dp)) { Text("Getting $name ready for searching: ${(share * 100).toInt()}%"); LinearProgressIndicator({ share }, Modifier.fillMaxWidth()) } }
                }
                maps.results?.let { found ->
                    Card { LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        if (found.isEmpty()) item { Text("Nothing by that name on the maps you have.", Modifier.padding(16.dp)) }
                        items(found) { place ->
                            Column(Modifier.fillMaxWidth().clickable { focus.clearFocus(); maps.choose(place) }.padding(horizontal = 16.dp, vertical = 10.dp)) {
                                Text(place.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                About(maps, place)
                            }
                        }
                    } }
                }
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!maps.navigating) {
                    FilledTonalButton(manage) { Text("Maps") }
                    FilterChip(lots.shown && lots.view != null, { if (lots.view == null) getLots() else lots.show(!lots.shown) }, { Text("Property lines") },
                        colors = FilterChipDefaults.filterChipColors(containerColor = MaterialTheme.colorScheme.surface))
                }
                if (!following) FilledTonalButton({ if (maps.navigating) following = true else locate() }) { Text(if (maps.navigating) "Back to route" else "Where am I") }
            }
            if (!maps.navigating && lots.shown && lots.view != null && zoom < LotLayer.FROM_ZOOM && lots.picked == null && maps.chosen == null)
                Text("Zoom in to see property lines", Modifier.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
            val lot = lots.picked
            if (maps.navigating) Trip(maps) else if (lot != null) LotCard(maps, lot) else maps.chosen?.let { PlaceCard(maps, it, ::locate) { following = true } }
        }
    }
}

@Composable
private fun About(maps: MapsModel, place: Place) = Text(
    listOfNotNull(place.kind.takeIf { it != "spot" }?.replaceFirstChar(Char::uppercase), place.near.takeIf { it.isNotEmpty() }?.let { "near $it" },
        place.meters?.let { maps.distances.short(it) }).joinToString(", "),
    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun PlaceCard(maps: MapsModel, place: Place, locate: () -> Unit, started: () -> Unit) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(place.name, style = MaterialTheme.typography.titleMedium)
        About(maps, place)
        val route = maps.route
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Travel.entries.forEach { by -> FilterChip(maps.travel == by && (route != null || maps.planning), { if (maps.fix == null) locate(); maps.directions(by) }, { Text(by.label) }) }
        }
        when {
            maps.planning -> { Text("Planning the way"); LinearProgressIndicator(Modifier.fillMaxWidth()) }
            route != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${Distances.time(route.seconds.last().toDouble())}, ${maps.distances.short(route.meters)}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Button({ maps.begin(); started() }) { Text("Start") }
            }
            else -> Text("Pick how you're going to get directions.", style = MaterialTheme.typography.bodySmall)
        }
        TextButton({ maps.choose(null) }, contentPadding = PaddingValues(0.dp)) { Text("Close") }
    }
}

@Composable
private fun NextTurn(maps: MapsModel) = Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary)) {
    val p = maps.progress
    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        when {
            p == null -> Text("Waiting for GPS")
            p.arrived -> Text("You have arrived", style = MaterialTheme.typography.headlineSmall)
            p.offRoute -> Text(if (maps.planning) "Off the route. Finding a new way" else "Off the route", style = MaterialTheme.typography.titleLarge)
            else -> {
                Text(p.turn.kind.arrow, style = MaterialTheme.typography.displayMedium)
                Column {
                    Text(maps.distances.short(p.toTurn), style = MaterialTheme.typography.headlineSmall)
                    Text(p.turn.words.replaceFirstChar(Char::uppercase), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    p.after?.let { Text("Then ${it.words}", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}

@Composable
private fun Trip(maps: MapsModel) = Card(Modifier.fillMaxWidth()) {
    val p = maps.progress
    val context = LocalContext.current
    Column(Modifier.padding(16.dp)) {
        if (p != null && !p.arrived) {
            val there = DateFormat.getTimeFormat(context).format(Date(System.currentTimeMillis() + (p.secondsLeft * 1000).toLong()))
            Text("${Distances.time(p.secondsLeft)}, ${maps.distances.short(p.metersLeft)}, there at $there", style = MaterialTheme.typography.titleMedium)
            val limit = if (maps.travel == Travel.CAR && !p.offRoute) maps.distances.limit(p.limit) else 0
            Text("${maps.distances.speed(maps.fix?.speed ?: 0.0)} ${maps.distances.speedUnit}" + if (limit > 0) ", limit about $limit" else "", style = MaterialTheme.typography.bodyMedium)
        }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(maps::end) { Text(if (p?.arrived == true) "Done" else "Stop") }
            OutlinedButton(maps::mute) { Text(if (maps.muted) "Voice is off" else "Voice is on") }
        }
    }
}

@Composable
private fun MapList(maps: MapsModel, getLots: () -> Unit, close: () -> Unit) {
    var removing by remember { mutableStateOf<MapRegion?>(null) }
    LaunchedEffect(Unit) { if (maps.listing == null && !maps.asking) maps.browse(maps.folder.ifEmpty { "north-america/us" }) }
    BackHandler(maps.maps.isNotEmpty()) { close() }
    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Maps on this phone", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                if (maps.maps.isNotEmpty()) Button(close) { Text("Open the map") }
            }
            if (maps.regions.isEmpty()) Text("Download a map once over Wi-Fi. After that the map, search and directions work with no connection.")
            maps.download?.let { d ->
                Text("Downloading: ${size(d.done)}${if (d.total > 0) " of ${size(d.total)}" else ""}." + if (d.waiting) " Waiting for Wi-Fi." else " You can leave the app.")
                if (d.total > 0) LinearProgressIndicator({ d.done.toFloat() / d.total }, Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            maps.indexing?.let { (name, share) -> Text("Getting $name ready for searching: ${(share * 100).toInt()}%") }
        }
        items(maps.regions, key = { "have " + it.path }) { r ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(r.name)
                    Text(if (maps.store.ready(r)) listOf(size(r.bytes), r.date).filter { it.isNotEmpty() }.joinToString(", from ") else "Not here yet", style = MaterialTheme.typography.bodySmall)
                }
                if (r.path in maps.broken) TextButton({ maps.consider(r) }) { Text("Get the rest") }
                else if (r.path in maps.lacking) TextButton({ maps.consider(r) }) { Text("Add addresses") }
                TextButton({ removing = r }) { Text("Delete") }
            }
        }
        item {
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Property lines and owners", style = MaterialTheme.typography.titleLarge)
                    Text(if (maps.lots.here.isEmpty()) "Michigan, one county at a time" else "On this phone: " + maps.lots.here.keys.joinToString(", ") { it.removeSuffix(" County") }, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(getLots) { Text("Counties") }
            }
        }
        item {
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("Get a map", style = MaterialTheme.typography.titleLarge)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (maps.folder.isEmpty()) "Whole world" else MapRegion(maps.folder, true).name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (maps.folder.isNotEmpty()) TextButton({ maps.browse(maps.folder.substringBeforeLast('/', "")) }) { Text("Up a level") }
            }
            if (maps.asking) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (maps.listing == null) Button({ maps.browse(maps.folder) }) { Text("Try again") }
        }
        items(maps.listing.orEmpty(), key = { "get " + it.path }) { r ->
            val have = maps.regions.any { it.path == r.path }
            Row(Modifier.fillMaxWidth().clickable(enabled = !have && !maps.asking) { if (r.isFolder) maps.browse(r.path) else maps.consider(r) }.padding(vertical = 12.dp)) {
                Text(r.name, Modifier.weight(1f))
                Text(if (r.isFolder) "\u203A" else if (have) "Added" else size(r.bytes), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item { Text("Maps \u00A9 OpenStreetMap contributors, prepared by the Mapsforge and BRouter projects. US addresses from the National Address Database, the Census Bureau, and state and local governments through OpenAddresses and Overture Maps.", style = MaterialTheme.typography.bodySmall) }
    }
    maps.plan?.let { plan ->
        val roads = plan.files.filter { it.name.startsWith("roads/") }.sumOf { it.bytes }
        val addresses = plan.files.filter { it.name.startsWith("addresses/") }.sumOf { it.bytes }
        val map = plan.bytes - roads - addresses
        AlertDialog(maps::forgetPlan, { Button(maps::startDownload) { Text(if (plan.files.isEmpty()) "Add" else "Download") } },
            dismissButton = { TextButton(maps::forgetPlan) { Text("Cancel") } }, title = { Text(plan.region.name) },
            text = { Text("${size(plan.bytes)} in all over Wi-Fi: " + listOfNotNull(if (map > 0) "the map, ${size(map)}" else null,
                if (addresses > 0) "house numbers, ${size(addresses)}" else null,
                if (roads > 0) "the roads for directions, ${size(roads)}" else null).joinToString(", ").ifEmpty { "everything is here already" } + "." +
                if (roads > 0) " The road files cover whole blocks of the map, so they reach past the border." else "") })
    }
    removing?.let { r ->
        AlertDialog({ removing = null }, { TextButton({ maps.delete(r); removing = null }) { Text("Delete") } },
            dismissButton = { TextButton({ removing = null }) { Text("Keep") } }, title = { Text("Delete the map of ${r.name}?") },
            text = { Text("You can download it again over Wi-Fi.") })
    }
}
