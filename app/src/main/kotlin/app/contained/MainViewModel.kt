package app.contained

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.contained.core.PromptBuilder
import app.contained.core.Turn
import app.contained.core.UnreadableDocument
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ContainedApp : Application() {
    val library by lazy { LibraryStore(this) }
    val chats by lazy { ChatStore(this) }
    val engine by lazy { AiEngine(this) }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(this)
    }
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val contained = app as ContainedApp
    private val library = contained.library
    private val chatStore = contained.chats
    private val engine = contained.engine
    private val prefs = app.getSharedPreferences("settings", 0)
    private val modelDir = File(app.filesDir, "model").apply { mkdirs() }

    var docs by mutableStateOf<List<LibraryDoc>>(emptyList()); private set
    var chats by mutableStateOf<List<Chat>>(emptyList()); private set
    var chat by mutableStateOf(newChatValue()); private set
    var draftReply by mutableStateOf<String?>(null); private set
    var busy by mutableStateOf(false); private set
    var working by mutableStateOf<String?>(null); private set
    var notice by mutableStateOf<String?>(null)
    var photo by mutableStateOf<File?>(null); private set
    var modelName by mutableStateOf(findModel()?.name); private set
    var modelProgress by mutableStateOf<Float?>(null); private set
    var useLibrary by mutableStateOf(prefs.getBoolean("useLibrary", true)); private set
    var instructions by mutableStateOf(prefs.getString("instructions", null) ?: PromptBuilder.DEFAULT_INSTRUCTIONS); private set
    val backend: String get() = engine.backendName

    init {
        viewModelScope.launch(Dispatchers.IO) {
            modelDir.listFiles { f -> f.extension == "part" }?.forEach { it.delete() }
            try { library.load() } catch (e: Exception) { report("Couldn't open the library.", e) }
            val saved = chatStore.all()
            withContext(Dispatchers.Main) {
                docs = library.docs
                chats = saved
            }
        }
    }

    // Chat

    fun send(question: String) {
        val model = findModel() ?: return
        val text = question.trim()
        if (text.isEmpty() || busy) return
        busy = true
        draftReply = ""
        val image = photo.also { photo = null }
        val before = chat
        val history = before.messages.map { Turn(it.fromUser, it.text) }
        val asked = before.copy(messages = before.messages + ChatMessage(true, text, image = image?.path), updatedAt = now())
        store(asked)
        viewModelScope.launch {
            var sources = emptyList<String>()
            try {
                withContext(Dispatchers.Default) {
                    val hits = if (!useLibrary) emptyList()
                    else PromptBuilder.withinBudget(library.index.search(PromptBuilder.searchQuery(text, history), 8))
                    sources = hits.map { it.passage.docName }.distinct()
                    engine.reply(model, instructions, PromptBuilder.recentHistory(history),
                        PromptBuilder.userMessage(text, hits), image) { draftReply = it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report("The model stopped: ${e.message ?: e.javaClass.simpleName}", e)
            } finally {
                val answer = draftReply.orEmpty().trim()
                if (answer.isNotEmpty()) {
                    store(asked.copy(messages = asked.messages + ChatMessage(false, answer, sources), updatedAt = now()))
                }
                draftReply = null
                busy = false
            }
        }
    }

    fun stop() = engine.stop()

    fun newChat() { if (!busy) chat = newChatValue() }
    fun open(c: Chat) { if (!busy) chat = c }

    fun delete(c: Chat) {
        if (busy) return
        chats = chats.filter { it.id != c.id }
        if (chat.id == c.id) chat = newChatValue()
        viewModelScope.launch(Dispatchers.IO) {
            chatStore.delete(c.id)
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

    fun addFiles(uris: List<Uri>) = task("Reading ${uris.size} file${if (uris.size == 1) "" else "s"}") {
        val failed = mutableListOf<String>()
        var added = 0
        for (uri in uris) {
            try { added += library.addFile(uri) } catch (e: Exception) {
                Log.w(TAG, "add file", e)
                val name = runCatching { getApplication<Application>().fileInfo(uri).name }.getOrDefault("A file")
                failed += if (e is UnreadableDocument) e.message!! else "$name couldn't be read."
            }
        }
        (listOfNotNull(if (added > 0) "Added $added to the library." else null) + failed).joinToString(" ")
    }

    fun addNote(title: String, text: String) = task("Saving") {
        val name = title.trim().ifEmpty { "Note " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date()) }
        library.add(name, text)
        "Added to the library."
    }

    fun remove(doc: LibraryDoc) = task("Removing") { library.remove(doc.id); null }

    suspend fun text(doc: LibraryDoc): String = withContext(Dispatchers.IO) {
        runCatching { library.text(doc.id) }.getOrDefault("This document is no longer available.")
    }

    fun export(uri: Uri) = task("Backing up") {
        getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!.use(library::export)
        "Library backed up."
    }

    fun import(uri: Uri) = task("Restoring") {
        val n = getApplication<Application>().contentResolver.openInputStream(uri)!!.use(library::addZip)
        "Restored $n documents."
    }

    // Model and settings

    fun importModel(uri: Uri) {
        if (modelProgress != null || busy) return
        modelProgress = 0f
        contained.scope.launch(Dispatchers.IO) {
            val part = File(modelDir, "incoming.part")
            try {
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
                engine.retryGpu()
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
            }
        }
    }

    fun changeUseLibrary(on: Boolean) { useLibrary = on; prefs.edit().putBoolean("useLibrary", on).apply() }

    fun changeInstructions(text: String) {
        instructions = text.ifBlank { PromptBuilder.DEFAULT_INSTRUCTIONS }
        prefs.edit().putString("instructions", instructions).apply()
    }

    override fun onCleared() {
        engine.stop()
        contained.scope.launch { engine.unload() }
    }

    private fun task(label: String, block: suspend () -> String?) {
        if (working != null) { notice = "Still working on the last change. Try again in a moment."; return }
        working = label
        viewModelScope.launch(Dispatchers.IO) {
            try { block()?.let { say(it) } } catch (e: Exception) {
                report((e as? UnreadableDocument)?.message ?: "That didn't work.", e)
            } finally {
                withContext(Dispatchers.Main) { docs = library.docs; working = null }
            }
        }
    }

    private fun store(c: Chat) {
        chat = c
        chats = listOf(c) + chats.filter { it.id != c.id }
        contained.scope.launch(Dispatchers.IO.limitedParallelism(1)) { runCatching { chatStore.save(c) } }
    }

    private suspend fun say(text: String) = withContext(Dispatchers.Main) { notice = text }
    private suspend fun report(text: String, e: Exception) { Log.w(TAG, text, e); say(text) }
    private fun findModel() = modelDir.listFiles { f -> f.extension == "litertlm" }?.firstOrNull()
    private fun newChatValue() = Chat(UUID.randomUUID().toString(), emptyList(), now())
    private fun now() = System.currentTimeMillis()

    private companion object { const val TAG = "Contained" }
}
