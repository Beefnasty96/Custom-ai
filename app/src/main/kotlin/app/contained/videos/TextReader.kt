package app.contained.videos

import java.io.File

/** Turns a description into the numbers the video model paints from. The work is done in C++, on llama.cpp. */
object TextReader {
    init { System.loadLibrary("contained_text") }

    fun read(model: File, text: String, limit: Int): FloatArray =
        read(model.path, text.toByteArray(), limit, Runtime.getRuntime().availableProcessors().coerceIn(2, 6))

    private external fun read(path: String, text: ByteArray, limit: Int, threads: Int): FloatArray
}
