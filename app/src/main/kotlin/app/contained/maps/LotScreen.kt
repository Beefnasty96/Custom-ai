package app.contained.maps

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.contained.core.GeoPoint
import java.util.Locale

/** Who a tapped lot belongs to, as far as the county says. */
@Composable
internal fun LotCard(maps: MapsModel, found: LotView.Found) = Card(Modifier.fillMaxWidth()) {
    val lot = found.lot
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(lot.owner.ifEmpty { if (found.area.owners) "No owner in the records" else "This county doesn't publish owners here" }, style = MaterialTheme.typography.titleMedium)
                if (lot.address.isNotEmpty()) Text(lot.address)
                Text("%,.${if (lot.acres < 10) 2 else 0}f acres".format(Locale.US, lot.acres) + if (lot.number.isEmpty()) "" else ", parcel ${lot.number}", style = MaterialTheme.typography.bodyMedium)
                if (lot.note.isNotEmpty()) Text(lot.note, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Text("Data provided by ${found.area.by}, ${found.date}. The lines are approximate, not a survey.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row {
            TextButton({ maps.choose(Place(lot.address.ifEmpty { lot.owner.ifEmpty { "Parcel ${lot.number}" } }, "spot", found.at)) }, contentPadding = PaddingValues(end = 16.dp)) { Text("Directions") }
            TextButton(maps.lots::drop) { Text("Close") }
        }
    }
}

@Composable
internal fun LotList(lots: LotsModel, around: GeoPoint?, close: () -> Unit) {
    var removing by remember { mutableStateOf<LotArea?>(null) }
    BackHandler { close() }
    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Property lines in Michigan", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                Button(close) { Text("Back") }
            }
            Text("Get a county once over Wi-Fi, straight from its own public records. After that it works with no connection. Zoom in on the map to see the lines, and tap a lot to see who owns it.")
            lots.coming?.let { (name, count) ->
                val all = lots.areas.first { it.name == name }.lots
                Text("Getting $name: %,d of about %,d lots. You can leave the app.".format(Locale.US, count, all), Modifier.padding(top = 8.dp))
                LinearProgressIndicator({ (count.toFloat() / all).coerceAtMost(1f) }, Modifier.fillMaxWidth())
            }
            if (lots.waiting) Text("Waiting for Wi-Fi.", Modifier.padding(top = 8.dp))
            else if (!lots.busy && lots.wanted.isNotEmpty()) Button(lots::resume) { Text("Go on") }
            val rest = lots.areas.filter { it.name !in lots.here && it.name !in lots.wanted }
            if (rest.size > 1) OutlinedButton({ lots.get(*rest.toTypedArray()) }) { Text("Get all, about ${size(rest.sumOf { it.lots * LotsModel.BYTES })}") }
        }
        items(lots.areas.sortedBy { if (it.name in lots.here || it.name in lots.wanted) 0 else if (around != null && it.near(around)) 1 else 2 }, key = { it.name }) { area ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(area.name)
                    Text((if (area.owners) "Lines and owners" else "Lines only, no owners") + ", " +
                        (lots.here[area.name]?.let { size(it) } ?: "%,d lots, about %s".format(Locale.US, area.lots, size(area.lots * LotsModel.BYTES))), style = MaterialTheme.typography.bodySmall)
                    Text("From ${area.by}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                when (area.name) {
                    in lots.here -> TextButton({ removing = area }) { Text("Delete") }
                    in lots.wanted -> TextButton({ lots.delete(area) }) { Text("Cancel") }
                    else -> TextButton({ lots.get(area) }) { Text("Get") }
                }
            }
        }
        item {
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("No open records found for: ${LotsModel.CLOSED}. Leelanau County asks for its consent first. The county office can tell you who owns a lot there.", style = MaterialTheme.typography.bodySmall)
        }
    }
    removing?.let { area ->
        AlertDialog({ removing = null }, { TextButton({ lots.delete(area); removing = null }) { Text("Delete") } },
            dismissButton = { TextButton({ removing = null }) { Text("Keep") } }, title = { Text("Delete the property lines of ${area.name}?") }, text = { Text("You can get them again over Wi-Fi.") })
    }
}
