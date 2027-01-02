package app.contained

import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.provider.DocumentsContract
import android.net.Uri
import android.text.format.DateUtils
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.contained.core.WebSource
import app.contained.maps.MapScreen
import app.contained.pictures.PictureSize
import app.contained.videos.ClipLength
import app.contained.videos.VideoMaker
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private fun modelUrl(size: String) =
    "https://huggingface.co/litert-community/gemma-4-$size-it-litert-lm/resolve/main/gemma-4-$size-it.litertlm?download=true"

private enum class Screen { Chat, Library, Create, Maps, Settings }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContainedUi(vm: MainViewModel) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    MaterialTheme(if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)) {
        var screen by rememberSaveable { mutableStateOf(Screen.Chat) }
        var showChats by remember { mutableStateOf(false) }
        var showProjects by remember { mutableStateOf(false) }
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(vm.notice) { vm.notice?.let { vm.notice = null; snackbar.showSnackbar(it, withDismissAction = true) } }
        LaunchedEffect(vm.maps.notice) { vm.maps.notice?.let { vm.maps.notice = null; snackbar.showSnackbar(it, withDismissAction = true) } }
        LaunchedEffect(vm.maps.lots.notice) { vm.maps.lots.notice?.let { vm.maps.lots.notice = null; snackbar.showSnackbar(it, withDismissAction = true) } }
        BackHandler(screen != Screen.Chat) { screen = Screen.Chat }

        Scaffold(
            topBar = {
                if (screen != Screen.Maps) TopAppBar(
                    title = {
                        TextButton({ showProjects = true }) {
                            Text("${vm.project.name}  \u25BE", maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleLarge)
                        }
                    },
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
                    vm.working?.let { doing ->
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (vm.canStop) Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(doing, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            TextButton(vm::stop) { Text("Stop") }
                        }
                    }
                    PrimaryTabRow(screen.ordinal) {
                        Screen.entries.forEach { s -> Tab(screen == s, { screen = s }) {
                            Text(s.name, Modifier.padding(vertical = 14.dp), maxLines = 1, softWrap = false, style = MaterialTheme.typography.titleSmall)
                        } }
                    }
                }
            },
            snackbarHost = { SnackbarHost(snackbar) },
        ) { pad ->
            Box(Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize()) {
                when (screen) {
                    Screen.Chat -> if (vm.project.roleplay && !vm.storyReady) StorySetup(vm) else if (vm.modelName == null && !vm.project.roleplay) ModelSetup(vm) else ChatScreen(vm)
                    Screen.Library -> LibraryScreen(vm)
                    Screen.Create -> CreateScreen(vm)
                    Screen.Maps -> MapScreen(vm.maps)
                    Screen.Settings -> SettingsScreen(vm)
                }
            }
        }
        if (showProjects) ProjectList(vm) { showProjects = false }
        if (showChats) ChatList(vm) { showChats = false }
    }
}

@Composable
private fun ModelSetup(vm: MainViewModel) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
) {
    Text("Add a model to start", style = MaterialTheme.typography.headlineSmall)
    Text("Your browser downloads the model and you hand it over once. After that the AI runs on this phone, with or without a connection.")
    ModelButtons(vm)
    Text("You can add documents in Library before the model is ready.", color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun StorySetup(vm: MainViewModel) = Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    LaunchedEffect(vm.storyDownload != null) { do { vm.checkMakers(); delay(2_000) } while (vm.storyDownload != null) }
    Text("Roleplay model", style = MaterialTheme.typography.headlineSmall)
    Text("Roleplay projects use a model of their own, Stheno 8B. It's made for stories and roleplay and can be explicit. It makes things up, so keep using your other projects for facts.")
    val d = vm.storyDownload
    if (d != null) {
        Text("Downloading: ${gigabytes(d.done)} of ${gigabytes(d.total)}." + if (d.waiting) " Waiting for Wi-Fi." else " You can leave the app.")
        LinearProgressIndicator({ d.done.toFloat() / d.total }, Modifier.fillMaxWidth())
        TextButton(vm::cancelStoryDownload) { Text("Cancel download") }
    } else Button(vm::downloadStory, Modifier.fillMaxWidth()) { Text("Download over Wi-Fi, ${gigabytes(vm.storyBytes)}") }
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
                Text(if (vm.project.roleplay) "Say or do something to start. Who the AI plays is under Settings. Nothing here goes online." else "Ask anything. When your library covers it, the answer uses your documents.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(vm.chat.messages) { Bubble(it, vm) }
            vm.draftReply?.let { draft ->
                item {
                    Bubble(ChatMessage(false, draft.ifEmpty { vm.phase.ifEmpty { "Thinking" } + if (vm.phase.isEmpty()) ". The first answer also loads the model, so it takes longer." else "" }), null)
                }
            }
        }
        vm.photo?.let { photo ->
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Photo(photo.path, Modifier.size(56.dp))
                TextButton(vm::removePhoto) { Text("Remove photo") }
            }
        }
        if (!vm.project.roleplay) Row(Modifier.padding(horizontal = 12.dp)) {
            FilterChip(vm.useWeb, { vm.changeUseWeb(!vm.useWeb) }, { Text(if (vm.useWeb) "Web on" else "Web off") })
        }
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(input, { input = it }, Modifier.weight(1f), placeholder = { Text("Message") }, maxLines = 6)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (!vm.project.roleplay) TextButton({ pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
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
                message.image?.let { if (it.endsWith(".mp4")) Clip(it) else Photo(it, Modifier.fillMaxWidth().heightIn(max = 220.dp)) }
                SelectionContainer { Text(if (mine) buildAnnotatedString { append(message.text) } else formatted(message.text)) }
                if (message.sources.isNotEmpty()) {
                    Text("Searched: ${message.sources.joinToString()}", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!mine && vm != null && !vm.project.roleplay) TextButton({ vm.keepForever(message.text) }, contentPadding = PaddingValues(0.dp)) {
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
        value = withContext(Dispatchers.IO) { File(path).takeIf { it.exists() }?.let { (if (path.endsWith(".mp4")) firstFrame(path) else BitmapFactory.decodeFile(path))?.asImageBitmap() } }
    }
    bitmap?.let { Image(it, "Picture", modifier.clip(RoundedCornerShape(10.dp))) }
}

private fun firstFrame(path: String) = runCatching { MediaMetadataRetriever().use { it.setDataSource(path); it.frameAtTime } }.getOrNull()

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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProjectList(vm: MainViewModel, close: () -> Unit) = ModalBottomSheet(close) {
    var naming by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Project?>(null) }
    LazyColumn(contentPadding = PaddingValues(bottom = 32.dp)) {
        item {
            Text("Projects", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleLarge)
            Text("Each project keeps its own chats, topics and instructions, and can have files of its own. Every project also uses the shared library.",
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(vm.projects, key = { it.id }) { p ->
            val current = p.id == vm.project.id
            ListItem({ Text(p.name, fontWeight = if (current) FontWeight.Bold else null) },
                Modifier.clickable { vm.openProject(p); close() },
                supportingContent = if (current) ({ Text("Open now") }) else null,
                trailingContent = {
                    Row {
                        if (current) TextButton({ renaming = true; naming = p.name }) { Text("Rename") }
                        if (vm.projects.size > 1) TextButton({ deleting = p }) { Text("Delete") }
                    }
                })
        }
        item { Button({ renaming = false; naming = "" }, Modifier.fillMaxWidth().padding(16.dp)) { Text("New project") } }
    }
    naming?.let { was ->
        ProjectNameDialog(was, renaming, { naming = null }) { name, roleplay ->
            if (renaming) vm.renameProject(name) else { vm.createProject(name, roleplay); close() }
            naming = null
        }
    }
    deleting?.let { p ->
        AlertDialog({ deleting = null }, { TextButton({ vm.deleteProject(p); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } },
            title = { Text("Delete ${p.name}?") }, text = { Text("Its chats and its own files are erased from this phone. The library for every project stays. This can't be undone.") })
    }
}

@Composable
internal fun ProjectNameDialog(was: String, renaming: Boolean, cancel: () -> Unit, done: (name: String, roleplay: Boolean) -> Unit) {
    var name by remember { mutableStateOf(was) }
    var roleplay by remember { mutableStateOf(false) }
    AlertDialog(cancel, { TextButton({ done(name, roleplay) }, enabled = name.isNotBlank()) { Text(if (renaming) "Rename" else "Create") } },
        dismissButton = { TextButton(cancel) { Text("Cancel") } },
        title = { Text(if (renaming) "Rename project" else "New project") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                if (!renaming) Row(Modifier.toggleable(roleplay) { roleplay = it }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(roleplay, null)
                    Text("Adult roleplay. I'm 18 or older.", Modifier.padding(start = 12.dp))
                }
            }
        })
}

@Composable
private fun LibraryScreen(vm: MainViewModel) {
    var learning by rememberSaveable(vm.project.id) { mutableStateOf(false) }
    var writing by rememberSaveable { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<LibraryDoc?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) vm.addFiles(it) }
    val pickVideo = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) vm.addFiles(it) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { it?.let(vm::export) }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::import) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::chooseFolder) }
    val free = vm.working == null

    if (writing) {
        NoteEditor({ writing = false }) { title, text -> vm.addNote(title, text); writing = false }
        return
    }
    if (learning) {
        WebEditor(vm) { learning = false }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(vm.everywhere, { vm.showEverywhere(true) }, { Text("Every project (${vm.sharedDocs.size})") })
                FilterChip(!vm.everywhere, { vm.showEverywhere(false) }, { Text("Only ${vm.project.name} (${vm.projectDocs.size})", maxLines = 1, overflow = TextOverflow.Ellipsis) })
            }
            if (vm.everywhere) {
                Text("The AI keeps this for good and uses it in every chat and project. What it finds on the web is saved here.",
                    Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
                Surface(Modifier.fillMaxWidth().padding(bottom = 12.dp), RoundedCornerShape(12.dp), MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 4.dp)) {
                        val place = vm.folder
                        Text(when {
                            place == null -> "Pick a folder on your phone and the library is also kept there as text files. They stay if the app is removed. To get them back, pick the same folder again."
                            vm.folderLost -> "The app can't reach $place. Nothing is lost, but new things are only kept inside the app until you pick the folder again."
                            else -> "Also kept in $place"
                        }, style = MaterialTheme.typography.bodyMedium, color = if (vm.folderLost) MaterialTheme.colorScheme.error else Color.Unspecified)
                        TextButton({ pickFolder.launch(DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Documents")) },
                            enabled = free, contentPadding = PaddingValues(0.dp)) { Text(if (place == null) "Choose a folder" else "Change folder") }
                    }
                }
                val waiting = vm.sharedDocs.count { it.waiting }
                if (waiting > 0) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(vm.condensing?.let { "Condensing $it" } ?: "$waiting web page${if (waiting == 1) "" else "s"} to condense. The AI does this while the app is open and idle.",
                        Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(vm::condenseNow, enabled = free && !vm.busy) { Text("Do it now") }
                }
            } else {
                Text("Only ${vm.project.name} uses these.", Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
                if (vm.projectDocs.isNotEmpty()) TextButton({ sharing = true }, enabled = free, contentPadding = PaddingValues(0.dp)) { Text("Let every project use them") }
            }
            Button({ learning = true }, Modifier.fillMaxWidth(), enabled = free) { Text("Learn from the web") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton({ pick.launch(arrayOf("*/*")) }, Modifier.weight(1f), enabled = free) { Text("Add files") }
                FilledTonalButton({ writing = true }, Modifier.weight(1f), enabled = free) { Text("Write a note") }
            }
            FilledTonalButton({ pickVideo.launch(arrayOf("video/*", "audio/*")) }, Modifier.fillMaxWidth(), enabled = free && !vm.busy) { Text("Learn from a video or recording") }
            Text("The AI listens to a video, looks at a frame every 15 to 30 seconds and saves notes here. That can take longer than the video itself.",
                Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Files can be PDF, Word (.docx), text, CSV, code, and a .zip of a whole code project. You can also share a video, file, text or web page from another app and pick Contained. Adding something with the same name replaces the old one.",
                Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(vm.project.topics, key = { "topic " + it.name }) { t ->
            ListItem({ Text(t.name) }, overlineContent = { Text("Topic") },
                supportingContent = {
                    Text(if (t.learnedAt == 0L) "Waiting for a connection" else "Read up on ${DateUtils.getRelativeTimeSpanString(t.learnedAt)}")
                },
                trailingContent = {
                    Row {
                        if (t.learnedAt != 0L) TextButton({ vm.addTopic(t.name, t.sources) }, enabled = free) { Text("Refresh") }
                        TextButton({ vm.forgetTopic(t) }, enabled = free) { Text("Forget") }
                    }
                })
            HorizontalDivider()
        }
        if (vm.docs.isEmpty()) item { Text(if (vm.everywhere) "Nothing here yet." else "${vm.project.name} has no files of its own.", Modifier.padding(vertical = 24.dp)) }
        items(vm.docs, key = { it.id }) { d ->
            ListItem({ Text(d.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }, Modifier.clickable { viewing = d },
                supportingContent = { Text((if (d.waiting) "To condense. " else "") + "About ${maxOf(1, d.chars / 6)} words, added ${DateUtils.getRelativeTimeSpanString(d.addedAt)}") })
            HorizontalDivider()
        }
        item {
            Row(Modifier.padding(top = 12.dp)) {
                TextButton({ export.launch("contained-library.zip") }, enabled = free && vm.docs.isNotEmpty()) { Text("Back up") }
                TextButton({ restore.launch(arrayOf("application/zip")) }, enabled = free) { Text("Restore") }
            }
        }
    }
    if (sharing) AlertDialog({ sharing = false }, { TextButton({ vm.shareAll(); sharing = false }) { Text("Move them") } },
        dismissButton = { TextButton({ sharing = false }) { Text("Cancel") } },
        title = { Text("Let every project use these?") },
        text = { Text("All ${vm.projectDocs.size} move out of ${vm.project.name} into the library for every project. Anything there with the same name is replaced.") })
    viewing?.let { d ->
        val text by produceState("", d.id) { value = vm.text(d) }
        AlertDialog({ viewing = null }, { TextButton({ viewing = null }) { Text("Close") } },
            dismissButton = { TextButton({ vm.remove(d); viewing = null }, enabled = free) { Text("Remove from library") } },
            title = { Text(d.name) },
            text = { Text(if (text.length > 5000) text.take(5000) + "\n\n(Showing the first part only.)" else text, Modifier.verticalScroll(rememberScrollState())) })
    }
}

private fun gigabytes(bytes: Long) = "%.1f GB".format(bytes / 1e9)

@Composable
private fun CreateScreen(vm: MainViewModel) {
    var prompt by rememberSaveable { mutableStateOf("") }
    var video by rememberSaveable { mutableStateOf(false) }
    var size by rememberSaveable { mutableStateOf(PictureSize.SMALL) }
    var length by rememberSaveable { mutableStateOf(ClipLength.SHORT) }
    var viewing by remember { mutableStateOf<Picture?>(null) }
    val free = vm.working == null && !vm.busy
    LaunchedEffect(vm.pictureDownload != null || vm.videoDownload != null) {
        do { vm.checkMakers(); delay(2_000) } while (vm.pictureDownload != null || vm.videoDownload != null)
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!video, { video = false }, { Text("Picture") })
                FilterChip(video, { video = true }, { Text("Video") })
            }
            OutlinedTextField(prompt, { prompt = it }, Modifier.fillMaxWidth(), label = { Text(if (video) "Describe a video" else "Describe a picture") }, minLines = 2, maxLines = 6)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (video) ClipLength.entries.forEach { l -> FilterChip(length == l, { length = l }, { Text(l.label) }) }
                else PictureSize.entries.forEach { s -> FilterChip(size == s, { size = s }, { Text(s.label) }) }
            }
            if (!video) Maker(prompt.isBlank(), size in vm.pictureSizes, vm.pictureDownload, vm.missingBytes(size), "picture", free && prompt.isNotBlank(),
                "Works offline. Expect a minute or two for a quick one and several for a detailed one. The chat model loads again afterwards.",
                { vm.makePicture(prompt, size) }, { vm.download(size) }, vm::cancelPictureDownload)
            else if (!VideoMaker.supported) Text(MainViewModel.NO_VIDEO_CHIP)
            else Maker(prompt.isBlank(), length in vm.clipLengths, vm.videoDownload, vm.missingBytes(length), "video", free && prompt.isNotBlank(),
                "Works offline and has no sound. Expect about a minute for 1 second and three to five minutes for 5 seconds. Two to four sentences work best: who or what is there, what happens, how the camera moves, and the light.",
                { vm.makeVideo(prompt, length) }, { vm.download(length) }, vm::cancelVideoDownload)
        }
        vm.problem?.let { p ->
            item {
                val clipboard = LocalContext.current.getSystemService(android.content.ClipboardManager::class.java)
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(p.summary)
                        Text("Copy the details and paste them to Claude to get it fixed.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row {
                            TextButton({ clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Contained", p.summary + "\n\n" + p.details)) }) { Text("Copy details") }
                            TextButton({ vm.problem = null }) { Text("Close") }
                        }
                    }
                }
            }
        }
        items(vm.pictures, key = { it.file.name }) { p ->
            Column(Modifier.clickable { viewing = p }) {
                Photo(p.file.path, Modifier.fillMaxWidth())
                Text(if (p.isVideo) "Video: ${p.prompt}" else p.prompt, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    viewing?.let { p ->
        AlertDialog({ viewing = null }, { TextButton({ vm.savePictureToGallery(p); viewing = null }) { Text("Save to gallery") } },
            dismissButton = {
                TextButton({ vm.deletePicture(p); viewing = null }) { Text("Delete") }
                TextButton({ prompt = p.prompt; video = p.isVideo; viewing = null }) { Text("Use words again") }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (p.isVideo) Clip(p.file.path) else Photo(p.file.path, Modifier.fillMaxWidth())
                    Text(p.prompt)
                }
            })
    }
}

/** The button that makes a picture or video, or the one-time download it needs first. */
@Composable
private fun Maker(needsWords: Boolean, ready: Boolean, download: ModelDownload.Progress?, missing: Long, kind: String, free: Boolean, advice: String,
    make: () -> Unit, start: () -> Unit, cancel: () -> Unit) {
    when {
        ready -> {
            Button(make, Modifier.fillMaxWidth(), enabled = free) { Text("Make $kind") }
            if (needsWords) Text("Describe the $kind above first.", style = MaterialTheme.typography.bodySmall)
            Text(advice, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        download != null -> {
            Text("Downloading the $kind model: ${gigabytes(download.done)} of ${gigabytes(download.total)}." +
                if (download.waiting) " Waiting for Wi-Fi." else " You can leave the app.")
            LinearProgressIndicator({ download.done.toFloat() / download.total }, Modifier.fillMaxWidth().padding(vertical = 8.dp))
            TextButton(cancel) { Text("Cancel download") }
        }
        else -> {
            Text("This needs a one-time download over Wi-Fi. After that, ${kind}s are made on this phone, offline.")
            Button(start, Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("Download the $kind model, ${gigabytes(missing)}") }
        }
    }
}

/** Plays a clip over and over. */
@Composable
private fun Clip(path: String) = AndroidView({ context ->
    VideoView(context).apply {
        setVideoPath(path)
        setOnPreparedListener { it.isLooping = true; start() }
    }
}, Modifier.fillMaxWidth().aspectRatio(1.6f))

@Composable
private fun WebEditor(vm: MainViewModel, close: () -> Unit) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
) {
    var topic by rememberSaveable { mutableStateOf("") }
    var anywhere by rememberSaveable { mutableStateOf(true) }
    var wiki by rememberSaveable { mutableStateOf(true) }
    var godot by rememberSaveable { mutableStateOf(false) }
    var link by rememberSaveable { mutableStateOf("") }
    BackHandler(onBack = close)
    Text("Learn a topic", style = MaterialTheme.typography.titleLarge)
    Text("The app saves up to five pages from each place you pick into the library that every project uses. If you're offline, the topic waits until the app is open with a connection.")
    OutlinedTextField(topic, { topic = it }, Modifier.fillMaxWidth(), label = { Text("Topic") }, singleLine = true)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(anywhere, { anywhere = !anywhere }, { Text("Whole web") })
        FilterChip(wiki, { wiki = !wiki }, { Text("Wikipedia") })
        FilterChip(godot, { godot = !godot }, { Text("Godot docs") })
    }
    Button({
        vm.addTopic(topic, setOfNotNull(WebSource.WHOLE_WEB.takeIf { anywhere }, WebSource.WIKIPEDIA.takeIf { wiki }, WebSource.GODOT_DOCS.takeIf { godot }))
        close()
    }, enabled = topic.isNotBlank() && (anywhere || wiki || godot)) { Text("Learn it") }
    HorizontalDivider()
    Text("Save one page", style = MaterialTheme.typography.titleLarge)
    OutlinedTextField(link, { link = it }, Modifier.fillMaxWidth(), label = { Text("Link") }, singleLine = true)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({ vm.addLink(link); close() }, enabled = link.isNotBlank()) { Text("Save page") }
        TextButton(close) { Text("Cancel") }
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
    var draft by rememberSaveable(vm.project.id) { mutableStateOf(vm.project.instructions) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Use my library in answers", Modifier.weight(1f))
        Switch(vm.useLibrary, vm::changeUseLibrary)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Use the web when online")
            Text("Search words go to Tavily (a web search service), Wikipedia or the Godot docs, and links you give it are opened. What it finds is saved to your library.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(vm.useWeb, vm::changeUseWeb)
    }
    var key by rememberSaveable { mutableStateOf(vm.searchKey) }
    OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), label = { Text("Tavily key (optional)") }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        supportingText = { Text(vm.keyStatus ?: "Web search works without one, up to a limit. A free key from tavily.com allows about 1,000 searches a month.") })
    if (key.trim() != vm.searchKey) Button({ vm.changeSearchKey(key); key = key.trim() }) { Text(if (key.isBlank()) "Remove key" else "Save and check key") }
    else if (key.isNotBlank()) OutlinedButton(vm::checkSearchKey) { Text("Check key") }
    OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), label = { Text(if (vm.project.roleplay) "Who the AI plays, and the scene" else "How the AI should behave in ${vm.project.name}") }, minLines = 3, maxLines = 8)
    Button({ vm.changeInstructions(draft); if (!vm.project.roleplay) draft = vm.project.instructions }, enabled = draft != vm.project.instructions) { Text("Save") }
    HorizontalDivider()
    Text("Model", style = MaterialTheme.typography.titleMedium)
    Text(vm.modelName ?: "None yet")
    if (vm.backend.isNotEmpty()) Text("Running on the ${vm.backend}.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Use the graphics chip (experimental)")
            Text("It can be faster, but on some phones, the S23 Ultra included, it can turn answers into nonsense. Switch it off if that happens.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(vm.useGpu, vm::changeUseGpu)
    }
    ModelButtons(vm)
    HorizontalDivider()
    LaunchedEffect(Unit) { vm.checkMakers() }
    if (vm.clipLengths.isNotEmpty()) {
        Text("Videos", style = MaterialTheme.typography.titleMedium)
        Text("Made with LTX-Video by Lightricks. Its license asks you to say that a video is AI-made when you share it, and not to use it to deceive or harm anyone.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(vm::deleteVideoModel, enabled = !vm.busy && vm.working == null) { Text("Remove the video model to free space") }
        HorizontalDivider()
    }
    if (vm.storyReady) {
        Text("Roleplay", style = MaterialTheme.typography.titleMedium)
        Text("Uses L3 8B Stheno v3.2 by Sao10K, for noncommercial use only. Built with Meta Llama 3.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(vm::deleteStoryModel, enabled = !vm.busy && vm.working == null) { Text("Remove the roleplay model to free space") }
        HorizontalDivider()
    }
    if (vm.pictureSizes.isNotEmpty()) {
        Text("Pictures", style = MaterialTheme.typography.titleMedium)
        Text("Created using Bonsai Image by Prism ML.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(vm::deletePictureModel, enabled = !vm.busy && vm.working == null) { Text("Remove the picture model to free space") }
        HorizontalDivider()
    }
    Text("The AI models, your chats, pictures and library stay on this phone. With the web switched off, the app sends nothing.",
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}
