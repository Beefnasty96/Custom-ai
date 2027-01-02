package app.contained

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import android.content.ContentValues
import android.os.Environment
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.contained.core.Condenser
import app.contained.core.PictureRequest
import app.contained.core.PromptBuilder
import app.contained.core.Roleplay
import app.contained.core.SearchIndex
import app.contained.core.Turn
import app.contained.core.UnreadableDocument
import app.contained.core.VideoNotes
import app.contained.core.WebPlan
import app.contained.core.WebQuery
import app.contained.core.WebSource
import app.contained.maps.MapServer
import app.contained.maps.MapsModel
import app.contained.pictures.PictureMaker
import app.contained.pictures.PictureSize
import app.contained.videos.ClipFile
import app.contained.videos.ClipLength
import app.contained.videos.VideoMaker
import com.google.ai.edge.litertlm.Content
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlin.random.Random
import org.json.JSONException
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ContainedApp : Application() {
    val projects by lazy { ProjectStore(this) }
    var web = WebClient(this)
    val engine by lazy { AiEngine(this) }
    val pictureModel by lazy { ModelDownload(this, "picture-model", "Contained picture model") }
    val videoModel by lazy { ModelDownload(this, "video-model", "Contained video model") }
    val storyModel by lazy { ModelDownload(this, "story-model", "Contained roleplay model") }
    val videoMaker by lazy { VideoMaker(this, videoModel) }
    val pictureMaker by lazy { PictureMaker(this, pictureModel) }
    /** Set by tests, which have no model to watch with. */
    var watcher: Watcher? = null
    var storyteller: ((scene: String, turns: List<Turn>, onText: (String) -> Unit) -> Unit)? = null
    var condenser: (suspend (question: String) -> String)? = null
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    var mapServer = MapServer()
    val maps by lazy { MapsModel(this, scope, mapServer) }

    val saving = Dispatchers.IO.limitedParallelism(1)

    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(this)
        AndroidGraphicFactory.createInstance(this)
    }
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val contained = app as ContainedApp
    private val store = contained.projects
    private val web get() = contained.web
    private val engine = contained.engine
    private val prefs = app.getSharedPreferences("settings", 0)
    private val modelDir = File(app.filesDir, "model").apply { mkdirs() }

    var projects by mutableStateOf(store.all()); private set
    var project by mutableStateOf(projects.firstOrNull { it.id == prefs.getString("project", null) } ?: projects.first()); private set
    private var library = store.library(project)
    private val shared = store.shared
    private var chatStore = store.chats(project)
    private var pictureStore = store.pictures(project)

    /** Whether the Library tab shows, and adds to, the library that every project uses. */
    var everywhere by mutableStateOf(prefs.getBoolean("everywhere", true)); private set
    var sharedDocs by mutableStateOf<List<LibraryDoc>>(emptyList()); private set
    var projectDocs by mutableStateOf<List<LibraryDoc>>(emptyList()); private set
    val docs get() = if (everywhere) sharedDocs else projectDocs
    var folder by mutableStateOf<String?>(null); private set
    var folderLost by mutableStateOf(false); private set
    /** The page being condensed while nothing else is going on. */
    var condensing by mutableStateOf<String?>(null); private set
    private var condenseJob: Job? = null
    @Volatile private var holdCondensing = false
    private val target get() = if (everywhere) shared else library
    private val targetName get() = if (everywhere) "the library for every project" else project.name
    var chats by mutableStateOf<List<Chat>>(emptyList()); private set
    var chat by mutableStateOf(newChatValue()); private set
    var draftReply by mutableStateOf<String?>(null); private set
    var busy by mutableStateOf(false); private set
    var working by mutableStateOf<String?>(null); private set
    /** True while [working] is something long that the user can stop. */
    var canStop by mutableStateOf(false); private set
    var pictures by mutableStateOf<List<Picture>>(emptyList()); private set
    var pictureSizes by mutableStateOf(emptySet<PictureSize>()); private set
    var pictureDownload by mutableStateOf<ModelDownload.Progress?>(null); private set
    var clipLengths by mutableStateOf(emptySet<ClipLength>()); private set
    var storyDownload by mutableStateOf<ModelDownload.Progress?>(null); private set
    var videoDownload by mutableStateOf<ModelDownload.Progress?>(null); private set
    var notice by mutableStateOf<String?>(null)
    var photo by mutableStateOf<File?>(null); private set
    var modelName by mutableStateOf(findModel()?.name); private set
    var modelProgress by mutableStateOf<Float?>(null); private set
    var phase by mutableStateOf(""); private set
    @Volatile private var stopAsked = false
    var useWeb by mutableStateOf(prefs.getBoolean("useWeb", true)); private set
    var useLibrary by mutableStateOf(prefs.getBoolean("useLibrary", true)); private set
    val backend: String get() = engine.backendName
    var storyReady by mutableStateOf(contained.storyModel.ready(listOf(StoryTeller.FILE))); private set
    val maps = contained.maps

    private val trouble = Trouble(getApplication())
    /** Why the last picture or video didn't work. */
    var problem by mutableStateOf<Trouble.Report?>(null)

    init {
        viewModelScope.launch(Dispatchers.IO) { modelDir.listFiles { f -> f.extension == "part" }?.forEach { it.delete() } }
        load(project)
        viewModelScope.launch(Dispatchers.IO) { trouble.leftover()?.let { withContext(Dispatchers.Main) { problem = it } } }
    }

    /** Everything a question in this project can draw on. */
    private var searched: Pair<Pair<List<*>, List<*>>, SearchIndex>? = null
    private fun search(): SearchIndex {
        val from = library.passages to shared.passages
        searched?.let { (had, index) -> if (had.first === from.first && had.second === from.second) return index }
        return SearchIndex(from.first + from.second).also { searched = from to it }
    }

    private fun showDocs() {
        projectDocs = library.docs
        sharedDocs = shared.docs
        folder = shared.folder?.label
        folderLost = shared.folderLost
    }

    // Projects

    fun openProject(p: Project) {
        if (p.id == project.id || !free()) return
        prefs.edit().putString("project", p.id).apply()
        removePhoto()
        load(p)
    }

    fun createProject(name: String, roleplay: Boolean = false) {
        if (name.isBlank() || !free()) return
        val p = store.create(name.trim(), roleplay)
        keep(projects + p)
        openProject(p)
    }

    fun renameProject(name: String) { if (name.isNotBlank()) change(project.copy(name = name.trim())) }

    fun deleteProject(p: Project) {
        if (projects.size < 2 || !free()) return
        val photos = if (p.id == project.id) chats.flatMap { c -> c.messages.mapNotNull { it.image } } else emptyList()
        keep(projects.filter { it.id != p.id })
        if (p.id == project.id) openProject(projects.first())
        contained.scope.launch(Dispatchers.IO) {
            photos.forEach { File(it).delete() }
            store.deleteFiles(p)
        }
    }

    private fun free(): Boolean {
        if (!busy && working == null) return true
        notice = "Wait for the current work to finish first."
        return false
    }

    private fun load(p: Project) {
        project = p
        val newLibrary = store.library(p)
        val newChats = store.chats(p)
        library = newLibrary
        chatStore = newChats
        val newPictures = store.pictures(p)
        pictureStore = newPictures
        pictures = emptyList()
        projectDocs = emptyList()
        chats = emptyList()
        chat = newChatValue()
        working = "Opening ${p.name}"
        viewModelScope.launch(Dispatchers.IO) {
            try { newLibrary.load() } catch (e: Exception) { report("Couldn't open the library.", e) }
            try { openShared() } catch (e: Exception) { report("Couldn't open the library for every project.", e) }
            val saved = newChats.all()
            val made = newPictures.all()
            withContext(Dispatchers.Main) {
                pictures = made
                showDocs()
                chats = saved
                working = null
                learnWaitingTopics()
                condenseSoon()
            }
        }
    }

    private var sharedOpen = false
    private fun openShared() {
        if (sharedOpen) return
        shared.load()
        sharedOpen = true
        prefs.getString("folder", null)?.let { shared.connect(LibraryFolder(getApplication(), Uri.parse(it))) }
    }

    private fun change(p: Project) {
        if (p.id == project.id) project = p
        keep(projects.map { if (it.id == p.id) p else it })
    }

    private fun keep(all: List<Project>) {
        projects = all
        store.save(all)
    }

    // Web

    fun changeUseWeb(on: Boolean) { useWeb = on; prefs.edit().putBoolean("useWeb", on).apply() }

    val searchKey: String get() = web.searchKey
    /** What Tavily said about the key when it was last checked. */
    var keyStatus by mutableStateOf<String?>(null); private set

    fun changeSearchKey(key: String) {
        web.searchKey = key
        keyStatus = null
        if (searchKey.isEmpty()) notice = "Key removed. Web search works without one, up to a limit." else checkSearchKey()
    }

    fun checkSearchKey() {
        keyStatus = "Checking the key with Tavily"
        val key = searchKey
        viewModelScope.launch(Dispatchers.IO) {
            val found = try {
                if (web.online()) web.checkKey() else "The key is saved, but you're offline, so it isn't checked yet."
            } catch (e: SearchRefused) {
                "Tavily didn't accept this key. Copy it again from tavily.com. It starts with tvly-."
            } catch (e: Exception) {
                Log.w(TAG, "key", e)
                "The key is saved, but Tavily couldn't be reached to check it. Try again in a moment."
            }
            withContext(Dispatchers.Main) { if (key == searchKey) keyStatus = found }
        }
    }

    fun addShared(title: String, text: String) {
        if (!WebPlan.isJustALink(text)) return addNote(title, text)
        addLink(text)
    }

    fun addLink(text: String) {
        val link = WebPlan.links(text).firstOrNull() ?: WebPlan.links("https://" + text.trim()).firstOrNull() ?: return
        task("Reading the page") {
            if (!useWeb) throw UnreadableDocument("Web is switched off in Settings, so the link wasn't saved.")
            if (!web.online()) throw UnreadableDocument("You're offline, so the link wasn't saved. Try again when you're connected.")
            val page = web.page(link)
            // Chosen by the user, so none of it is cut for length.
            target.addFound(listOf(page.trimmed(page.name, Int.MAX_VALUE)))
            "Saved ${page.name} to $targetName."
        }
    }

    /** Remembers the topic straight away, then reads up on it now or the next time the app is open online. */
    fun addTopic(name: String, sources: Set<WebSource>) {
        val topic = Topic(name.trim(), sources)
        if (topic.name.isEmpty() || sources.isEmpty()) return
        change(project.copy(topics = listOf(topic) + project.topics.filter { !it.name.equals(topic.name, ignoreCase = true) }))
        if (!useWeb) notice = "Saved. Turn on the web in Settings and the app will read up on it."
        else if (!web.online()) notice = "Saved. The app will read up on it the next time it's open online."
        learnWaitingTopics()
    }

    fun forgetTopic(t: Topic) = change(project.copy(topics = project.topics - t))

    fun learnWaitingTopics() {
        val waiting = project.topics.filter { it.learnedAt == 0L }
        if (waiting.isEmpty() || working != null || !useWeb || !web.online()) return
        val home = project.id
        task("Reading up on ${waiting.joinToString { it.name }}") {
            waiting.map { topic ->
                val pages = mutableListOf<Found>()
                var failed = false
                var refused: String? = null
                for (source in topic.sources) {
                    try { pages += web.find(WebQuery(source, topic.name), PAGES_PER_TOPIC) }
                    catch (e: Exception) { Log.w(TAG, "topic", e); failed = true; if (e is SearchRefused) refused = e.message }
                }
                shared.addFound(pages.map { it.trimmed(topic.name, TOPIC_CHARS) })
                // An empty search counts as done, or the app would ask again every time it opens.
                if (pages.isNotEmpty() || !failed) withContext(Dispatchers.Main) {
                    projects.firstOrNull { it.id == home }?.let { p ->
                        change(p.copy(topics = p.topics.map { if (it == topic) it.copy(learnedAt = now()) else it }))
                    }
                }
                val result = when {
                    pages.isNotEmpty() -> "Learned ${pages.size} page${if (pages.size == 1) "" else "s"} on ${topic.name}."
                    refused != null -> "${topic.name} is waiting."
                    failed -> "Couldn't reach the web for ${topic.name}. The app will try again."
                    else -> "Nothing found on ${topic.name}."
                }
                listOfNotNull(result, refused).joinToString(" ")
            }.joinToString(" ")
        }
    }

    /** Pages for this question, saved to the library on the way. Returns the ids of the saved documents. */
    private suspend fun lookUp(model: File, question: String): Set<String> {
        if (!useWeb || !web.online()) return emptySet()
        try {
            val links = WebPlan.links(question)
            val pages = if (links.isNotEmpty()) {
                phase = "Reading the link"
                links.map(web::page)
            } else {
                phase = "Deciding whether to look online"
                val files = search().search(question, 5).map { it.passage.docName }.distinct()
                var decision = ""
                engine.reply(model, WebPlan.INSTRUCTIONS, emptyList(), WebPlan.question(question, files), emptyList(), 0.1) { decision = it }
                val query = WebPlan.parse(decision)
                if (query == null || stopAsked) return emptySet()
                phase = "Looking up \u201c${query.words}\u201d"
                try {
                    web.find(query, PAGES_PER_QUESTION).ifEmpty { throw IOException("Nothing found") }
                } catch (e: Exception) {
                    // One place failing or coming up empty isn't the end: the other may still know.
                    Log.w(TAG, "search", e)
                    val other = if (query.source == WebSource.WHOLE_WEB) WebSource.WIKIPEDIA else WebSource.WHOLE_WEB
                    val second = try { web.find(query.copy(source = other), PAGES_PER_QUESTION) } catch (_: IOException) { emptyList() }
                    if (second.isEmpty() && e.message != "Nothing found") throw e
                    if (e is SearchRefused) report("${e.message} This answer used Wikipedia instead.", e)
                    second
                }
            }
            // A page that is only here for this question keeps the parts about it. A link the user gave stays complete.
            return shared.addFound(pages.map { it.trimmed(question, if (links.isEmpty()) QUESTION_CHARS else Int.MAX_VALUE) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            report("Couldn't reach the web, so this answer is from the phone only.", e)
        } catch (e: UnreadableDocument) {
            report(e.message!!, e)
        } catch (e: JSONException) {
            report("The web search didn't work, so this answer is from the phone only.", e)
        }
        return emptySet()
    }

    // Chat

    fun send(question: String) {
        if (project.roleplay) { play(question.trim()); return }
        val model = findModel() ?: return
        val text = question.trim()
        if (text.isEmpty() || busy) return
        if (working != null) { notice = "Wait for the current work to finish first."; return }
        WebPlan.topicToLearn(text)?.let { topic ->
            val asked = chat.copy(messages = chat.messages + ChatMessage(true, text) +
                ChatMessage(false, "I'll read up on $topic and keep it in the library that every project uses. You can see it under Library."), updatedAt = now())
            keepChat(asked)
            addTopic(topic, WebPlan.sourcesFor(topic))
            return
        }
        PictureRequest.parse(text)?.takeIf { photo == null }?.let { return createInChat(text, it) }
        busy = true
        stopAsked = false
        phase = ""
        draftReply = ""
        val image = photo.also { photo = null }
        val before = chat
        val history = before.messages.map { Turn(it.fromUser, it.text) }
        val asked = before.copy(messages = before.messages + ChatMessage(true, text, image = image?.path), updatedAt = now())
        keepChat(asked)
        viewModelScope.launch {
            var sources = emptyList<String>()
            try {
                withContext(Dispatchers.Default) {
                    pauseCondensing()
                    val fresh = if (image == null) lookUp(model, text) else emptySet()
                    if (stopAsked) return@withContext
                    phase = ""
                    val query = PromptBuilder.searchQuery(text, history)
                    val fromWeb = if (fresh.isEmpty()) emptyList() else search().search(query, 4, fresh)
                    val known = if (useLibrary) search().search(query, 8) else emptyList()
                    val hits = PromptBuilder.withinBudget((fromWeb + known).distinctBy { it.passage })
                    sources = hits.map { it.passage.docName }.distinct()
                    engine.reply(model, project.instructions, PromptBuilder.recentHistory(history),
                        PromptBuilder.userMessage(text, hits), listOfNotNull(image?.let { Content.ImageFile(it.path) })) { draftReply = it }
                }
                showDocs()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report("The model stopped: ${e.message ?: e.javaClass.simpleName}", e)
            } finally {
                val answer = draftReply.orEmpty().trim()
                if (answer.isNotEmpty()) {
                    keepChat(asked.copy(messages = asked.messages + ChatMessage(false, answer, sources), updatedAt = now()))
                }
                draftReply = null
                busy = false
                if (useGpu && !engine.useGpu) {
                    useGpu = false
                    notice = "The graphics chip couldn't run this model, so the app went back to the main processor."
                }
                condenseSoon()
            }
        }
    }

    /** One turn of a roleplay. It uses nothing but the scene and this chat: no web, library or pictures. */
    private fun play(text: String) {
        if (text.isEmpty() || busy || !storyReady) return
        if (working != null) { notice = "Wait for the current work to finish first."; return }
        if (!Roleplay.adultsOnly(text) || !Roleplay.adultsOnly(project.instructions)) { notice = ADULTS_ONLY; return }
        busy = true
        stopAsked = false
        phase = ""
        draftReply = ""
        val asked = chat.copy(messages = chat.messages + ChatMessage(true, text), updatedAt = now())
        val scene = Roleplay.instructions(project.instructions)
        keepChat(asked)
        viewModelScope.launch {
            var unfit = false
            try {
                withContext(Dispatchers.Default) {
                    pauseCondensing()
                    val turns = Roleplay.window(asked.messages.map { Turn(it.fromUser, it.text) })
                    val hear: (String) -> Unit = { if (Roleplay.adultsOnly(it)) draftReply = it else { unfit = true; engine.stop() } }
                    val stand = contained.storyteller
                    if (stand != null) stand(scene, turns, hear)
                    else if (!stopAsked) engine.story(File(contained.storyModel.dir, StoryTeller.FILE.name), scene, turns, hear)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report("The model stopped: ${e.message ?: e.javaClass.simpleName}", e)
            } finally {
                val answer = draftReply.orEmpty().trim()
                if (unfit) notice = ADULTS_ONLY
                else if (answer.isNotEmpty()) keepChat(asked.copy(messages = asked.messages + ChatMessage(false, answer), updatedAt = now()))
                draftReply = null
                busy = false
            }
        }
    }

    fun stop() {
        stopAsked = true
        contained.pictureMaker.stopped = true
        contained.videoMaker.stopped = true
        engine.stop()
        if (canStop) working = "Stopping"
    }

    fun newChat() { if (!busy) chat = newChatValue() }
    fun open(c: Chat) { if (!busy) chat = c }

    fun delete(c: Chat) {
        if (busy) return
        chats = chats.filter { it.id != c.id }
        if (chat.id == c.id) chat = newChatValue()
        val home = chatStore
        contained.scope.launch(contained.saving) {
            home.delete(c.id)
            c.messages.mapNotNull { it.image }.forEach { File(it).delete() }
        }
    }

    fun attachPhoto(uri: Uri) = task("Preparing photo") {
        val app = getApplication<Application>()
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(app.contentResolver, uri)) { d, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > 1024) d.setTargetSize(maxOf(1, info.size.width * 1024 / longest), maxOf(1, info.size.height * 1024 / longest))
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val file = File(File(app.filesDir, "photos").apply { mkdirs() }, "${UUID.randomUUID()}.jpg")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        withContext(Dispatchers.Main) { removePhoto(); photo = file }
        null
    }

    fun removePhoto() { photo?.delete(); photo = null }

    // Library

    fun addFiles(uris: List<Uri>) {
        val (media, files) = uris.partition(::isVideoOrSound)
        if (media.isEmpty()) return readFiles(files)
        watch(media, files)
    }

    private fun isVideoOrSound(uri: Uri): Boolean {
        val app = getApplication<Application>()
        val type = app.contentResolver.getType(uri)
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(runCatching { app.fileInfo(uri).name }.getOrDefault("").substringAfterLast('.').lowercase())
        return type != null && (type.startsWith("video/") || type.startsWith("audio/"))
    }

    /** Watches or listens to each file and saves the notes to the library. */
    private fun watch(media: List<Uri>, files: List<Uri>) {
        if (busy) { notice = "Wait for the answer to finish first."; return }
        val watcher = contained.watcher ?: findModel()?.let(::ModelWatcher)
        if (watcher == null) { notice = "Add a model under Chat first. The app needs it to watch and listen."; return }
        val home = target
        val homeName = targetName
        longTask("Starting the video") {
            val results = media.map { uri ->
                val name = getApplication<Application>().fileInfo(uri).name
                if (stopAsked) return@map "Didn't get to $name."
                try {
                    val notes = VideoWatcher(getApplication(), watcher) { stopAsked }.watch(uri, name, { at, of ->
                        val how = if (of > 0) "${VideoNotes.clock(at)} of ${VideoNotes.clock(of)}" else VideoNotes.clock(at)
                        if (!stopAsked) working = "Learning from $name: $how"
                    }) { home.add(name, it) }
                    home.add(name, notes)
                    if (stopAsked) "Stopped. What it had learned from $name is saved." else "Learned from $name. The notes are in $homeName."
                } catch (e: UnreadableDocument) { e.message!! }
            }
            (results + listOfNotNull(if (files.isEmpty() || stopAsked) null else addAll(files))).joinToString(" ")
        }
    }

    private inner class ModelWatcher(private val model: File) : Watcher {
        override suspend fun hear(wav: ByteArray, question: String) = ask(question, 0.1, Content.AudioBytes(wav))
        override suspend fun see(frame: File, question: String) = ask(question, 0.3, Content.ImageFile(frame.path))
        override suspend fun read(question: String) = ask(question, 0.3)

        private suspend fun ask(question: String, temperature: Double, vararg media: Content): String {
            var answer = ""
            engine.reply(model, WATCHING, emptyList(), question, media.toList(), temperature) {
                answer = it
                // A small model can get stuck repeating itself, which would otherwise go on for minutes.
                if (it.length > 2 * VideoNotes.LONGEST) engine.stop()
            }
            return answer
        }
    }

    private fun readFiles(uris: List<Uri>) = task("Reading ${uris.size} file${if (uris.size == 1) "" else "s"}") { addAll(uris) }

    private fun addAll(uris: List<Uri>): String {
        val failed = mutableListOf<String>()
        var added = 0
        for (uri in uris) {
            try { added += target.addFile(uri) } catch (e: Exception) {
                Log.w(TAG, "add file", e)
                val name = runCatching { getApplication<Application>().fileInfo(uri).name }.getOrDefault("A file")
                failed += if (e is UnreadableDocument) e.message!! else "$name couldn't be read."
            }
        }
        return (listOfNotNull(if (added > 0) "Added $added to $targetName." else null) + failed).joinToString(" ")
    }

    /** From a chat, so it goes where every later chat can find it. */
    fun keepForever(text: String) = saveNote("", text, shared, "the library for every project")

    fun addNote(title: String, text: String) = saveNote(title, text, target, targetName)

    private fun saveNote(title: String, text: String, home: LibraryStore, homeName: String) = task("Saving") {
        val name = title.trim().ifEmpty { "Note " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date()) }
        home.add(name, text)
        "Added to $homeName."
    }

    fun remove(doc: LibraryDoc) = task("Removing") { target.remove(doc.id); null }

    fun showEverywhere(on: Boolean) { if (free()) { everywhere = on; prefs.edit().putBoolean("everywhere", on).apply() } }

    /** Hands this project's whole library to every project. */
    fun shareAll() = task("Moving") {
        val n = library.moveTo(shared)
        "Moved $n document${if (n == 1) "" else "s"}. Every project can use ${if (n == 1) "it" else "them"} now."
    }

    fun chooseFolder(tree: Uri) = task("Copying the library to the folder") {
        LibraryFolder.remember(getApplication(), tree)
        val chosen = LibraryFolder(getApplication(), tree)
        val taken = shared.connect(chosen)
        if (shared.folderLost) {
            shared.connect(prefs.getString("folder", null)?.let { LibraryFolder(getApplication(), Uri.parse(it)) })
            throw UnreadableDocument("The app can't use that folder. Try another one, or make a new one in Documents.")
        }
        prefs.edit().putString("folder", tree.toString()).apply()
        "The library is kept in ${chosen.label}." + if (taken > 0) " Took in $taken document${if (taken == 1) "" else "s"} that were there." else ""
    }

    // Condensing

    /** Condenses saved web pages one by one while the app is open and nobody needs the model. */
    private fun condenseSoon() {
        if (condenseJob?.isActive == true) return
        holdCondensing = false
        condenseJob = viewModelScope.launch(Dispatchers.Default) {
            delay(IDLE_MS)
            // Condensing would push the roleplay model out of memory.
            if (project.roleplay || sharedDocs.none { it.waiting }) return@launch
            condenseAll({ holdCondensing || busy || canStop || modelProgress != null }) { condensing = it }
        }.also { job -> job.invokeOnCompletion { condensing = null } }
    }

    /** Frees the model for something the user asked for. */
    private suspend fun pauseCondensing() {
        holdCondensing = true
        val job = condenseJob ?: return
        if (condensing == null) job.cancel() else engine.stop()
        job.join()
    }

    fun condenseNow() {
        if (busy) { notice = "Wait for the answer to finish first."; return }
        if (findModel() == null && contained.condenser == null) { notice = "Add a model under Chat first."; return }
        longTask("Condensing") {
            val n = condenseAll({ stopAsked }) { if (!stopAsked) working = "Condensing $it" }
            if (stopAsked) "Stopped. The rest will be condensed later." else "Condensed $n page${if (n == 1) "" else "s"}."
        }
    }

    /** Returns how many pages got shorter. */
    private suspend fun condenseAll(stop: () -> Boolean, onPage: (String) -> Unit): Int {
        val ask = contained.condenser ?: findModel()?.let { model ->
            { question: String ->
                var answer = ""
                engine.reply(model, Condenser.INSTRUCTIONS, emptyList(), question, emptyList(), 0.1) {
                    answer = it
                    if (stop() || it.length > Condenser.LONGEST_ANSWER) engine.stop()
                }
                answer
            }
        } ?: return 0
        var shorter = 0
        while (!stop()) {
            val doc = shared.docs.firstOrNull { it.waiting } ?: break
            onPage(doc.name)
            val text = shared.text(doc.id)
            val answers = mutableListOf<String>()
            for (question in Condenser.questions(doc.name, text)) {
                if (stop()) return shorter
                answers += try { ask(question) } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "condense", e); return shorter }
            }
            // An answer that was cut short to make way for the user would lose half the page.
            if (stop()) return shorter
            val notes = Condenser.condensed(text, answers, java.time.LocalDate.now().toString())
            if (notes != null) shorter++
            withContext(Dispatchers.IO) { shared.replace(doc, notes ?: Condenser.keepWhole(text)) }
            withContext(Dispatchers.Main) { showDocs() }
        }
        return shorter
    }

    suspend fun text(doc: LibraryDoc): String = withContext(Dispatchers.IO) {
        runCatching { target.text(doc.id) }.getOrDefault("This document is no longer available.")
    }

    fun export(uri: Uri) = task("Backing up") {
        getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!.use(target::export)
        "Library backed up."
    }

    fun import(uri: Uri) = task("Restoring") {
        val n = getApplication<Application>().contentResolver.openInputStream(uri)!!.use(target::addZip)
        "Restored $n documents."
    }

    // Pictures

    /** Call often while downloading. The downloads themselves belong to Android and don't need the app. */
    suspend fun checkMakers() {
        val pictureFiles = PictureSize.entries.flatMap { it.files }
        val clipFiles = ClipLength.entries.flatMap { it.files }
        val story = listOf(StoryTeller.FILE)
        val found = withContext(Dispatchers.IO) {
            val progress = listOf(contained.pictureModel.progress(pictureFiles), contained.videoModel.progress(clipFiles), contained.storyModel.progress(story))
            Triple(progress, PictureSize.entries.filter { contained.pictureModel.ready(it.files) }.toSet(),
                ClipLength.entries.filter { contained.videoModel.ready(it.files) }.toSet())
        }
        if (found.first.any { it?.failed == true }) notice = "A model download failed. Press download to try again."
        pictureDownload = found.first[0]?.takeIf { it.total > 0 }
        videoDownload = found.first[1]?.takeIf { it.total > 0 }
        storyDownload = found.first[2]?.takeIf { it.total > 0 }
        storyReady = contained.storyModel.ready(story)
        pictureSizes = found.second
        clipLengths = found.third
    }

    fun missingBytes(size: PictureSize) = contained.pictureModel.missingBytes(size.files)
    fun missingBytes(length: ClipLength) = contained.videoModel.missingBytes(length.files)
    fun download(size: PictureSize) = download(contained.pictureModel, size.files)
    fun download(length: ClipLength) = download(contained.videoModel, length.files)
    val storyBytes get() = StoryTeller.FILE.bytes
    fun downloadStory() = download(contained.storyModel, listOf(StoryTeller.FILE))
    fun cancelStoryDownload() = change(contained.storyModel) { cancel() }
    fun deleteStoryModel() {
        if (!free()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.unload(); contained.storyModel.delete() }
            checkMakers()
        }
    }
    fun cancelPictureDownload() = change(contained.pictureModel) { cancel() }
    fun cancelVideoDownload() = change(contained.videoModel) { cancel() }
    fun deletePictureModel() { if (free()) change(contained.pictureModel) { delete() } }
    fun deleteVideoModel() { if (free()) change(contained.videoModel) { delete() } }

    private fun download(model: ModelDownload, files: List<ModelFile>) {
        if (model.missingBytes(files) > model.dir.usableSpace - 1_000_000_000L) { notice = "Not enough free space for this model."; return }
        change(model) { start(files) }
    }

    private fun change(model: ModelDownload, action: ModelDownload.() -> Unit) {
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) { model.action() } } catch (e: Exception) { report("That didn't work.", e) }
            checkMakers()
        }
    }

    fun makePicture(prompt: String, size: PictureSize) {
        if (prompt.isBlank() || !free()) return
        longTask("Making the picture") { draw(prompt.trim(), size) { working = it }; null }
    }

    fun makeVideo(prompt: String, length: ClipLength) {
        if (prompt.isBlank() || !free()) return
        longTask("Making the video") { film(prompt.trim(), length) { working = it }; null }
    }

    private suspend fun draw(prompt: String, size: PictureSize, onStep: (String) -> Unit) = create(Trouble.PICTURE, onStep) { home, step ->
        home.add(contained.pictureMaker.make(prompt, size, Random.nextLong(), step), prompt)
    }

    private suspend fun film(prompt: String, length: ClipLength, onStep: (String) -> Unit) = create(Trouble.VIDEO, onStep) { home, step ->
        home.add("mp4", prompt) { file ->
            // Opened at the first frame, so the phone's encoder isn't held while the filming goes on.
            var clip: ClipFile? = null
            try {
                contained.videoMaker.make(prompt, length, Random.nextLong(), trouble.careful, step) { frame ->
                    (clip ?: ClipFile(file, length.math.width, length.math.height).also { clip = it }).add(frame)
                }
                step("Saving the video")
                clip!!.finish()
            } finally { clip?.close() }
        }
    }

    private suspend fun create(kind: String, onStep: (String) -> Unit, make: (PictureStore, (String) -> Unit) -> Picture): Picture {
        val home = pictureStore
        withContext(Dispatchers.Main) { problem = null }
        val made = try {
            trouble.step(kind, "Making room in memory")
            onStep("Making room in memory")
            engine.unload()
            if (stopAsked) throw CancellationException()
            make(home) { trouble.step(kind, it); if (!stopAsked) onStep(it) }.also { trouble.done() }
        } catch (e: CancellationException) {
            trouble.done()
            throw e
        } catch (e: Throwable) {
            // Missing chip software and full memory aren't exceptions, and would close the app.
            if (e !is Exception && e !is LinkageError && e !is OutOfMemoryError) throw e
            Log.w(TAG, kind, e)
            val report = trouble.failed(kind, e)
            withContext(Dispatchers.Main) { problem = report }
            throw UnreadableDocument(report.summary)
        }
        withContext(Dispatchers.Main) { pictures = listOf(made) + pictures }
        return made
    }

    private fun createInChat(text: String, wanted: PictureRequest) {
        val asked = chat.copy(messages = chat.messages + ChatMessage(true, text), updatedAt = now())
        fun answer(words: String, file: String? = null) =
            keepChat(asked.copy(messages = asked.messages + ChatMessage(false, words, image = file), updatedAt = now()))
        val kind = if (wanted.video) "video" else "picture"
        keepChat(asked)
        busy = true
        phase = "Making a $kind"
        draftReply = ""
        begin("Making a $kind")
        viewModelScope.launch {
            try {
                pauseCondensing()
                checkMakers()
                val size = pictureSizes.minByOrNull { it.pixels }
                val length = clipLengths.minOrNull()
                if (wanted.video && !VideoMaker.supported) answer(NO_VIDEO_CHIP)
                else if (if (wanted.video) length == null else size == null) {
                    answer("I need the $kind model for that. Open the Create tab to download it once, then ask me again.")
                } else {
                    val copy = withContext(Dispatchers.Default) {
                        val made = if (wanted.video) film(wanted.of, length!!) { phase = it } else draw(wanted.of, size!!) { phase = it }
                        // The chat keeps its own copy, so deleting one leaves the other.
                        made.file.copyTo(File(File(getApplication<Application>().filesDir, "photos").apply { mkdirs() }, "${UUID.randomUUID()}.${made.file.extension}"))
                    }
                    answer("Here it is. It's also under Create, where you can save it to your gallery.", copy.path)
                }
            } catch (e: CancellationException) {
                if (stopAsked) answer("Stopped.") else throw e
            } catch (e: Exception) {
                answer((e as? UnreadableDocument)?.message?.plus(" The Create tab has the details.") ?: "The $kind didn't work: ${e.message ?: e.javaClass.simpleName}")
                Log.w(TAG, kind, e)
            } finally {
                draftReply = null
                busy = false
                WorkService.stop(getApplication())
            }
        }
    }

    fun deletePicture(p: Picture) {
        pictures = pictures - p
        val home = pictureStore
        contained.scope.launch(contained.saving) { home.delete(p) }
    }

    fun savePictureToGallery(p: Picture) = task("Saving") {
        val resolver = getApplication<Application>().contentResolver
        val gallery = if (p.isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val uri = resolver.insert(gallery, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "contained-${p.file.name}")
            put(MediaStore.MediaColumns.MIME_TYPE, if (p.isVideo) "video/mp4" else "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, (if (p.isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/Contained")
        }) ?: throw IOException("No gallery")
        resolver.openOutputStream(uri)!!.use { out -> p.file.inputStream().use { it.copyTo(out) } }
        "Saved to your gallery, in the Contained album."
    }

    // Model and settings

    fun importModel(uri: Uri) {
        if (modelProgress != null || busy) return
        modelProgress = 0f
        contained.scope.launch(Dispatchers.IO) {
            val part = File(modelDir, "incoming.part")
            try {
                pauseCondensing()
                val app = getApplication<Application>()
                val info = app.fileInfo(uri)
                if (!info.name.endsWith(".litertlm")) throw UnreadableDocument("Choose a model file that ends in .litertlm.")
                if (info.size > modelDir.usableSpace - 500_000_000L) throw UnreadableDocument("Not enough free space for this model.")
                app.contentResolver.openInputStream(uri)!!.use { input ->
                    part.outputStream().use { out ->
                        val buffer = ByteArray(1 shl 20)
                        var done = 0L
                        while (true) {
                            ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            done += n
                            if (info.size > 0) modelProgress = (done.toFloat() / info.size).coerceIn(0f, 1f)
                        }
                        if (info.size > 0 && done != info.size) error("The copy was cut short.")
                    }
                }
                engine.unload()
                modelDir.listFiles()?.filter { it != part }?.forEach { it.deleteRecursively() }
                val target = File(modelDir, File(info.name).name)
                if (!part.renameTo(target)) error("Couldn't save the model.")
                withContext(Dispatchers.Main) { modelName = target.name }
                say("Model ready. You can delete the copy in Downloads.")
            } catch (e: Exception) {
                part.delete()
                report((e as? UnreadableDocument)?.message ?: "Couldn't copy the model.", e)
            } finally {
                modelProgress = null
                withContext(NonCancellable + Dispatchers.Main) { condenseSoon() }
            }
        }
    }

    var useGpu by mutableStateOf(engine.useGpu); private set

    fun changeUseGpu(on: Boolean) {
        if (busy) { notice = "Wait for the answer to finish first."; return }
        useGpu = on
        contained.scope.launch { engine.changeUseGpu(on) }
    }

    fun changeUseLibrary(on: Boolean) { useLibrary = on; prefs.edit().putBoolean("useLibrary", on).apply() }

    fun changeInstructions(text: String) {
        if (project.roleplay && !Roleplay.adultsOnly(text)) { notice = ADULTS_ONLY; return }
        change(project.copy(instructions = text.ifBlank { if (project.roleplay) Roleplay.DEFAULT_SCENE else PromptBuilder.DEFAULT_INSTRUCTIONS }))
        notice = "Saved."
    }

    override fun onCleared() {
        stopAsked = true
        holdCondensing = true
        contained.pictureMaker.stopped = true
        contained.videoMaker.stopped = true
        engine.stop()
        contained.scope.launch { engine.unload() }
    }

    private fun begin(title: String) {
        stopAsked = false
        contained.pictureMaker.stopped = false
        contained.videoMaker.stopped = false
        WorkService.start(getApplication(), title)
    }

    /** A [task] that can be stopped and carries on with the screen off. */
    private fun longTask(label: String, block: suspend () -> String?) {
        if (working != null) { notice = "Still working on the last change. Try again in a moment."; return }
        begin(label)
        canStop = true
        task(label) {
            try { pauseCondensing(); block() } catch (e: CancellationException) { if (stopAsked) "Stopped." else throw e } finally {
                withContext(NonCancellable + Dispatchers.Main) { canStop = false }
                WorkService.stop(getApplication())
            }
        }
    }

    private fun task(label: String, block: suspend () -> String?) {
        if (working != null) { notice = "Still working on the last change. Try again in a moment."; return }
        working = label
        viewModelScope.launch(Dispatchers.IO) {
            try { block()?.let { say(it) } } catch (e: Exception) {
                report((e as? UnreadableDocument)?.message ?: "That didn't work.", e)
            } finally {
                withContext(Dispatchers.Main) { showDocs(); working = null; condenseSoon() }
            }
        }
    }

    private fun keepChat(c: Chat) {
        val home = chatStore
        chat = c
        chats = listOf(c) + chats.filter { it.id != c.id }
        contained.scope.launch(contained.saving) { runCatching { home.save(c) } }
    }

    private suspend fun say(text: String) = withContext(Dispatchers.Main) { notice = text }
    private suspend fun report(text: String, e: Exception) { Log.w(TAG, text, e); say(text) }
    private fun findModel() = modelDir.listFiles { f -> f.extension == "litertlm" }?.firstOrNull()
    private fun newChatValue() = Chat(UUID.randomUUID().toString(), emptyList(), now())
    private fun now() = System.currentTimeMillis()

    companion object {
        const val ADULTS_ONLY = "Roleplay here is for adult characters only, so that wasn't sent or saved. If you meant something else, put it another way."
        const val NO_VIDEO_CHIP = "Videos need the Snapdragon 8 Gen 2 chip, the one in the Galaxy S23 Ultra. This phone has a different one."
        private const val TAG = "Contained"
        private const val WATCHING = "You take accurate notes on videos and recordings. You never guess at what you can't see or hear."
        private const val PAGES_PER_QUESTION = 3
        private const val PAGES_PER_TOPIC = 5
        private const val QUESTION_CHARS = 14_000
        private const val TOPIC_CHARS = 21_000
        private const val IDLE_MS = 15_000L
    }
}
