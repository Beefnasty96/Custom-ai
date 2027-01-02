package app.contained

import app.contained.core.Turn
import java.io.File

/** A roleplay model on llama.cpp. Not safe to close while it replies. */
class StoryTeller(model: File, rearrange: Boolean) : AutoCloseable {
    init { System.loadLibrary("contained_text") }
    private val handle = open(model.path, ROOM, Runtime.getRuntime().availableProcessors().coerceIn(2, 5), rearrange)

    /** Called from C++ with each new piece, as UTF-8. */
    fun interface Listener { fun onText(text: ByteArray) }

    fun reply(instructions: String, turns: List<Turn>, onText: (String) -> Unit) {
        val text = StringBuilder()
        reply(handle, listOf("system").plus(turns.map { if (it.fromUser) "user" else "assistant" }).toTypedArray(),
            listOf(instructions).plus(turns.map { it.text }).map { it.toByteArray() }.toTypedArray(), LONGEST, System.nanoTime().toInt()) {
            text.append(it.decodeToString())
            onText(text.toString())
        }
    }

    fun stop() = stop(handle)
    override fun close() = close(handle)

    private external fun open(path: String, room: Int, threads: Int, rearrange: Boolean): Long
    private external fun reply(handle: Long, roles: Array<String>, texts: Array<ByteArray>, longest: Int, seed: Int, listener: Listener)
    private external fun stop(handle: Long)
    private external fun close(handle: Long)

    companion object {
        private const val ROOM = 6144
        private const val LONGEST = 500
        val FILE = ModelFile("stheno-8b-q4.gguf", "https://huggingface.co/bartowski/L3-8B-Stheno-v3.2-GGUF/resolve/main/L3-8B-Stheno-v3.2-Q4_K_M.gguf", 4_920_734_240)
    }
}
