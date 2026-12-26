package app.contained

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun modelUrl(size: String) =
    "https://huggingface.co/litert-community/gemma-4-$size-it-litert-lm/resolve/main/gemma-4-$size-it.litertlm?download=true"

private enum class Screen { Chat, Library, Settings }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContainedUi(vm: MainViewModel) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    MaterialTheme(if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)) {
        var screen by rememberSaveable { mutableStateOf(Screen.Chat) }
        var showChats by remember { mutableStateOf(false) }
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(vm.notice) { vm.notice?.let { vm.notice = null; snackbar.showSnackbar(it, withDismissAction = true) } }
        BackHandler(screen != Screen.Chat) { screen = Screen.Chat }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (screen == Screen.Chat) "Contained" else screen.name) },
                    actions = {
                        if (screen == Screen.Chat) {
                            TextButton({ showChats = true }, enabled = !vm.busy) { Text("Chats") }
                            TextButton(vm::newChat, enabled = !vm.busy) { Text("New") }
                        }
                    },
                )
            },
            bottomBar = {
                Column(Modifier.navigationBarsPadding()) {
                    vm.working?.let { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    PrimaryTabRow(screen.ordinal) {
                        Screen.entries.forEach { s -> Tab(screen == s, { screen = s }, text = { Text(s.name) }) }
                    }
                }
            },
            snackbarHost = { SnackbarHost(snackbar) },
        ) { pad ->
            Box(Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize()) {
                when (screen) {
                    Screen.Chat -> if (vm.modelName == null) ModelSetup(vm) else ChatScreen(vm)
                    Screen.Library -> LibraryScreen(vm)
                    Screen.Settings -> SettingsScreen(vm)
                }
            }
        }
        if (showChats) ChatList(vm) { showChats = false }
    }
}

@Composable
private fun ModelSetup(vm: MainViewModel) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
) {
    Text("Add a model to start", style = MaterialTheme.typography.headlineSmall)
    Text("This app has no internet permission, so your browser downloads the model and you hand it over once. After that everything runs on this phone.")
    ModelButtons(vm)
    Text("You can add documents in Library before the model is ready.", color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ModelButtons(vm: MainViewModel) {
    val context = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::importModel) }
    val progress = vm.modelProgress
    if (progress != null) {
        Text("Copying the model: ${(progress * 100).toInt()}%. Keep the app open.")
        LinearProgressIndicator({ progress }, Modifier.fillMaxWidth())
        return
    }
    fun download(size: String) {
        val url = modelUrl(size)
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { vm.notice = "No browser found. The address is $url" }
    }
    Text("1. Download one in your browser")
    OutlinedButton({ download("E2B") }, Modifier.fillMaxWidth()) { Text("Gemma 4 E2B: faster, 2.5 GB") }
    OutlinedButton({ download("E4B") }, Modifier.fillMaxWidth()) { Text("Gemma 4 E4B: smarter, 3.5 GB") }
    Text("2. Hand it to the app")
    Button({ pick.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth(), enabled = !vm.busy) { Text("Choose the downloaded file") }
}

@Composable
private fun ChatScreen(vm: MainViewModel) {
    var input by rememberSaveable { mutableStateOf("") }
    val list = rememberLazyListState()
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { it?.let(vm::attachPhoto) }
    val count = vm.chat.messages.size + if (vm.draftReply != null) 1 else 0
    LaunchedEffect(vm.chat.id, count) { if (count > 0) list.animateScrollToItem(count - 1) }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (count == 0) item {
                Text("Ask anything. When your library covers it, the answer uses your documents.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(vm.chat.messages) { Bubble(it, vm) }
            vm.draftReply?.let { draft ->
                item {
                    Bubble(ChatMessage(false, draft.ifEmpty { "Thinking. The first answer also loads the model, so it takes longer." }), null)
                }
            }
        }
        vm.photo?.let { photo ->
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Photo(photo.path, Modifier.size(56.dp))
                TextButton(vm::removePhoto) { Text("Remove photo") }
            }
        }
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(input, { input = it }, Modifier.weight(1f), placeholder = { Text("Message") }, maxLines = 6)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                TextButton({ pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    enabled = !vm.busy) { Text("Photo") }
                if (vm.busy) OutlinedButton(vm::stop) { Text("Stop") }
                else Button({ vm.send(input); input = "" }, enabled = input.isNotBlank()) { Text("Send") }
            }
        }
    }
}

@Composable
private fun Bubble(message: ChatMessage, vm: MainViewModel?) {
    val mine = message.fromUser
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Surface(
            Modifier.widthIn(max = 340.dp), RoundedCornerShape(18.dp),
            if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                message.image?.let { Photo(it, Modifier.fillMaxWidth().heightIn(max = 220.dp)) }
                SelectionContainer { Text(if (mine) buildAnnotatedString { append(message.text) } else formatted(message.text)) }
                if (message.sources.isNotEmpty()) {
                    Text("Searched: ${message.sources.joinToString()}", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!mine && vm != null) TextButton({ vm.addNote("", message.text) }, contentPadding = PaddingValues(0.dp)) {
                    Text("Save to library")
                }
            }
        }
    }
}

/** Enough Markdown for chat replies: headings, bullets, bold and code. */
private fun formatted(text: String) = buildAnnotatedString {
    var code = false
    text.lines().filterNot { line -> line.trimStart().startsWith("```").also { if (it) code = !code } }.let { lines ->
        lines.forEachIndexed { i, raw ->
            val heading = raw.startsWith("#")
            val line = when {
                heading -> raw.trimStart('#').trim()
                raw.trimStart().startsWith("* ") || raw.trimStart().startsWith("- ") ->
                    raw.takeWhile { it == ' ' } + "• " + raw.trimStart().drop(2)
                else -> raw
            }
            val pieces = line.split("**")
            pieces.forEachIndexed { n, piece ->
                val bold = heading || (n % 2 == 1 && n < pieces.lastIndex)
                piece.split("`").forEachIndexed { k, part ->
                    withStyle(SpanStyle(fontWeight = if (bold) FontWeight.Bold else null,
                        fontFamily = if (k % 2 == 1) FontFamily.Monospace else null)) { append(part) }
                }
            }
            if (i < lines.lastIndex) append('\n')
        }
    }
}

@Composable
private fun Photo(path: String, modifier: Modifier) {
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, path) {
        value = withContext(Dispatchers.IO) { File(path).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(path)?.asImageBitmap() } }
    }
    bitmap?.let { Image(it, "Attached photo", modifier.clip(RoundedCornerShape(10.dp))) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatList(vm: MainViewModel, close: () -> Unit) = ModalBottomSheet(close) {
    LazyColumn(contentPadding = PaddingValues(bottom = 32.dp)) {
        if (vm.chats.isEmpty()) item { Text("No saved chats yet.", Modifier.padding(24.dp)) }
        items(vm.chats, key = { it.id }) { c ->
            ListItem({ Text(c.title, maxLines = 1, overflow = TextOverflow.Ellipsis) }, Modifier.clickable { vm.open(c); close() },
                supportingContent = { Text(DateUtils.getRelativeTimeSpanString(c.updatedAt).toString()) },
                trailingContent = { TextButton({ vm.delete(c) }) { Text("Delete") } })
        }
    }
}

@Composable
private fun LibraryScreen(vm: MainViewModel) {
    var writing by rememberSaveable { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<LibraryDoc?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) vm.addFiles(it) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { it?.let(vm::export) }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::import) }
    val free = vm.working == null

    if (writing) {
        NoteEditor({ writing = false }) { title, text -> vm.addNote(title, text); writing = false }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ pick.launch(arrayOf("*/*")) }, Modifier.weight(1f), enabled = free) { Text("Add files") }
                FilledTonalButton({ writing = true }, Modifier.weight(1f), enabled = free) { Text("Write a note") }
            }
            Text("Takes PDF, Word (.docx), text, CSV, code, and a .zip of a whole code project. You can also use Share in another app and pick Contained. Adding a file with the same name replaces the old one.",
                Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (vm.docs.isEmpty()) item { Text("Your library is empty.", Modifier.padding(vertical = 24.dp)) }
        items(vm.docs, key = { it.id }) { d ->
            ListItem({ Text(d.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }, Modifier.clickable { viewing = d },
                supportingContent = { Text("About ${maxOf(1, d.chars / 6)} words, added ${DateUtils.getRelativeTimeSpanString(d.addedAt)}") })
            HorizontalDivider()
        }
        item {
            Row(Modifier.padding(top = 12.dp)) {
                TextButton({ export.launch("contained-library.zip") }, enabled = free && vm.docs.isNotEmpty()) { Text("Back up") }
                TextButton({ restore.launch(arrayOf("application/zip")) }, enabled = free) { Text("Restore") }
            }
        }
    }
    viewing?.let { d ->
        val text by produceState("", d.id) { value = vm.text(d) }
        AlertDialog({ viewing = null }, { TextButton({ viewing = null }) { Text("Close") } },
            dismissButton = { TextButton({ vm.remove(d); viewing = null }, enabled = free) { Text("Remove from library") } },
            title = { Text(d.name) },
            text = { Text(if (text.length > 5000) text.take(5000) + "\n\n(Showing the first part only.)" else text, Modifier.verticalScroll(rememberScrollState())) })
    }
}

@Composable
private fun NoteEditor(close: () -> Unit, save: (String, String) -> Unit) = Column(
    Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
) {
    var title by rememberSaveable { mutableStateOf("") }
    var text by rememberSaveable { mutableStateOf("") }
    BackHandler(onBack = close)
    OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), label = { Text("Title (optional)") }, singleLine = true)
    OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().weight(1f), label = { Text("Text") })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({ save(title, text) }, enabled = text.isNotBlank()) { Text("Save") }
        TextButton(close) { Text("Cancel") }
    }
}

@Composable
private fun SettingsScreen(vm: MainViewModel) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
) {
    var draft by rememberSaveable { mutableStateOf(vm.instructions) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Use my library in answers", Modifier.weight(1f))
        Switch(vm.useLibrary, vm::changeUseLibrary)
    }
    OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), label = { Text("How the AI should behave") }, minLines = 3, maxLines = 8)
    Button({ vm.changeInstructions(draft); draft = vm.instructions; vm.notice = "Saved." }, enabled = draft != vm.instructions) { Text("Save") }
    HorizontalDivider()
    Text("Model", style = MaterialTheme.typography.titleMedium)
    Text(vm.modelName ?: "None yet")
    if (vm.backend.isNotEmpty()) Text("Running on the ${vm.backend}.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    ModelButtons(vm)
    HorizontalDivider()
    Text("This app has no internet permission, so Android blocks it from sending or receiving anything online.",
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}
