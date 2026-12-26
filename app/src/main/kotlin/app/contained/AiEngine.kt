package app.contained

import android.content.Context
import app.contained.core.Turn
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Runs the model file on the phone. The first reply loads it into memory, which takes a while. */
class AiEngine(private val context: Context) {
    private val mutex = Mutex()
    private var engine: Engine? = null
    private var loadedFor: String? = null
    @Volatile private var active: Conversation? = null
    @Volatile private var stopped = false
    @Volatile var backendName = ""; private set

    /** Present only while the graphics chip is being tried. Finding it at start-up means that try crashed. */
    private val gpuTrial = File(context.filesDir, "gpu-trial")
    private val gpuFailed = File(context.filesDir, "gpu-failed")

    init { if (gpuTrial.exists()) { gpuFailed.createNewFile(); gpuTrial.delete() } }

    fun retryGpu() { gpuFailed.delete() }

    suspend fun reply(
        model: File, instructions: String, history: List<Turn>, message: String, image: File?,
        temperature: Double = 0.7, onText: (String) -> Unit,
    ) = mutex.withLock {
        stopped = false
        val ready = load(model, vision = image != null)
        val config = ConversationConfig(
            systemInstruction = Contents.of(instructions),
            initialMessages = history.map { if (it.fromUser) Message.user(it.text) else Message.model(it.text) },
            samplerConfig = SamplerConfig(topK = 64, topP = 0.95, temperature = temperature),
        )
        ready.createConversation(config).use { conversation ->
            active = conversation
            try {
                val parts = listOfNotNull(image?.let { Content.ImageFile(it.path) }, Content.Text(message))
                val text = StringBuilder()
                if (!stopped) conversation.sendMessageStream(Contents.of(parts)).collect {
                    text.append(it.toString())
                    onText(text.toString())
                }
            } catch (e: Exception) {
                if (!stopped) throw e
            } finally {
                active = null
            }
        }
    }

    fun stop() {
        stopped = true
        runCatching { active?.cancelProcess() }
    }

    suspend fun unload() = mutex.withLock { release() }

    private fun release() {
        engine?.close()
        engine = null
        loadedFor = null
    }

    private fun load(model: File, vision: Boolean): Engine {
        // An engine that can see photos also handles plain text, so only ever upgrade.
        val key = "${model.path}:${model.length()}"
        engine?.let { if (loadedFor == "$key:vision" || (loadedFor == key && !vision)) return it }
        release()
        val loaded = if (gpuFailed.exists()) start(model, Backend.CPU(), vision) else try {
            gpuTrial.createNewFile()
            start(model, Backend.GPU(), vision)
        } catch (e: Exception) {
            start(model, Backend.CPU(), vision)
        } finally {
            gpuTrial.delete()
        }
        engine = loaded
        loadedFor = if (vision) "$key:vision" else key
        return loaded
    }

    private fun start(model: File, backend: Backend, vision: Boolean): Engine {
        val e = Engine(EngineConfig(
            modelPath = model.path, backend = backend, visionBackend = if (vision) backend else null,
            maxNumTokens = CONTEXT_TOKENS, cacheDir = context.cacheDir.path,
        ))
        try {
            e.initialize()
        } catch (t: Throwable) {
            runCatching { e.close() }
            throw t
        }
        backendName = if (backend is Backend.GPU) "graphics chip" else "main processor"
        return e
    }

    private companion object { const val CONTEXT_TOKENS = 8192 }
}
