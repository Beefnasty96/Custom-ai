package app.contained

import android.app.ActivityManager
import android.content.Context
import app.contained.core.Turn
import com.google.ai.edge.litertlm.ActivationDataType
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
import kotlinx.coroutines.CancellationException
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

    private val settings = context.getSharedPreferences("settings", 0)

    /**
     * Off by default. Gemma 4 on Snapdragon graphics chips is known to garble its output:
     * https://github.com/google-ai-edge/LiteRT-LM/issues/4749 and /3012. The main processor gets it right.
     */
    val useGpu: Boolean get() = settings.getBoolean("useGpu", false)

    /** Present only while the graphics chip is being started. Finding it at start-up means that crashed the app. */
    private val gpuTrial = File(context.filesDir, "gpu-trial")

    init {
        if (gpuTrial.exists()) { settings.edit().putBoolean("useGpu", false).commit(); gpuTrial.delete() }
        // Versions before 0.4 kept the engine's working files loose in the cache folder.
        context.cacheDir.listFiles { f -> f.isFile }?.forEach { it.delete() }
    }

    suspend fun changeUseGpu(on: Boolean) {
        settings.edit().putBoolean("useGpu", on).apply()
        unload()
    }

    suspend fun reply(
        model: File, instructions: String, history: List<Turn>, message: String, media: List<Content>,
        temperature: Double = 0.7, onText: (String) -> Unit,
    ) = mutex.withLock {
        stopped = false
        var answered = false
        val listen: (String) -> Unit = { answered = answered || it.isNotBlank(); onText(it) }
        try {
            generate(model, instructions, history, message, media, temperature, listen)
        } catch (e: Exception) {
            // Some graphics chips load the model and then fail on the first word.
            if (e is CancellationException || stopped || answered || !useGpu) throw e
            settings.edit().putBoolean("useGpu", false).apply()
            release()
            generate(model, instructions, history, message, media, temperature, listen)
        }
    }

    private suspend fun generate(
        model: File, instructions: String, history: List<Turn>, message: String, media: List<Content>,
        temperature: Double, onText: (String) -> Unit,
    ) {
        val ready = load(model, senses = media.isNotEmpty())
        val config = ConversationConfig(
            systemInstruction = Contents.of(instructions),
            initialMessages = history.map { if (it.fromUser) Message.user(it.text) else Message.model(it.text) },
            samplerConfig = SamplerConfig(topK = 64, topP = 0.95, temperature = temperature),
        )
        ready.createConversation(config).use { conversation ->
            active = conversation
            try {
                val parts = media + Content.Text(message)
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

    @Volatile private var teller: StoryTeller? = null

    /** A turn of a roleplay, from its own [model]. Only one model is in memory at a time. */
    suspend fun story(model: File, instructions: String, turns: List<Turn>, onText: (String) -> Unit) = mutex.withLock {
        stopped = false
        val ready = teller ?: run {
            release()
            val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
            StoryTeller(model, rearrange = memory.availMem > model.length() + 2_500_000_000L).also { teller = it }
        }
        if (!stopped) ready.reply(instructions, turns) { if (!stopped) onText(it) }
    }

    fun stop() {
        stopped = true
        // Closing waits for the lock, so a teller found here while it replies is still open.
        if (mutex.isLocked) teller?.stop()
        runCatching { active?.cancelProcess() }
    }

    suspend fun unload() = mutex.withLock { release() }

    private fun release() {
        teller.also { teller = null }?.close()
        engine?.close()
        engine = null
        loadedFor = null
    }

    private fun load(model: File, senses: Boolean): Engine {
        // An engine that can see and hear also handles plain text, so only ever upgrade.
        val key = "${model.path}:${model.length()}"
        engine?.let { if (loadedFor == "$key:senses" || (loadedFor == key && !senses)) return it }
        release()
        val loaded = if (!useGpu) start(model, Backend.CPU(), senses) else try {
            gpuTrial.createNewFile()
            start(model, Backend.GPU(), senses)
        } catch (e: Exception) {
            settings.edit().putBoolean("useGpu", false).apply()
            start(model, Backend.CPU(), senses)
        } finally {
            gpuTrial.delete()
        }
        engine = loaded
        loadedFor = if (senses) "$key:senses" else key
        return loaded
    }

    private fun start(model: File, backend: Backend, senses: Boolean): Engine {
        val gpu = backend is Backend.GPU
        val e = Engine(EngineConfig(
            modelPath = model.path, backend = backend, visionBackend = if (senses) backend else null,
            audioBackend = if (senses) Backend.CPU() else null, maxNumTokens = CONTEXT_TOKENS,
            // The faster half-precision default is what garbles text, and its cache can't be shared.
            activationDataType = if (gpu) ActivationDataType.FLOAT32 else null,
            cacheDir = File(context.cacheDir, if (gpu) "engine-gpu32" else "engine-cpu").apply { mkdirs() }.path,
        ))
        try {
            e.initialize()
        } catch (t: Throwable) {
            runCatching { e.close() }
            throw t
        }
        backendName = if (gpu) "graphics chip" else "main processor"
        return e
    }

    private companion object { const val CONTEXT_TOKENS = 8192 }
}
