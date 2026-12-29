package app.contained

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.util.concurrent.TimeUnit

/**
 * What went wrong while making a picture or video, in words for the user and with the details needed to fix it.
 * The details stay on the phone unless the user copies them.
 */
class Trouble(private val context: Context) {
    class Report(val summary: String, val details: String)

    private val prefs = context.getSharedPreferences("trouble", 0)

    /** Written to disk before each step, since the app may not live to tell that the step went wrong. */
    fun step(kind: String, name: String) { prefs.edit().putString("kind", kind).putString("step", name).putLong("since", System.currentTimeMillis()).commit() }
    fun done() { prefs.edit().remove("step").commit() }

    fun failed(kind: String, e: Throwable): Report {
        val step = prefs.getString("step", null).orEmpty()
        done()
        val words = generateSequence(e) { it.cause }.take(4).joinToString("\n") { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }
        return Report("The $kind stopped at \"$step\". ${plain(e)}", details(kind, step, words))
    }

    /** A report when the app itself was closed halfway the last time. Call once, when the app starts. */
    fun leftover(): Report? {
        val step = prefs.getString("step", null) ?: return null
        val kind = prefs.getString("kind", null).orEmpty()
        val since = prefs.getLong("since", 0)
        done()
        val exit = try {
            context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 5).firstOrNull { it.timestamp >= since }
        } catch (e: RuntimeException) { null }
        // Closing the app is the user's own choice, and no trouble.
        if (exit?.reason == ApplicationExitInfo.REASON_USER_REQUESTED) return null
        val why = when (exit?.reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> "The phone ran out of memory and closed the app. Closing other apps first may help."
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "The app crashed there."
            ApplicationExitInfo.REASON_SIGNALED -> "The phone closed the app there, most likely to free memory. Closing other apps first may help."
            else -> "The app was closed there."
        }
        if (kind == VIDEO) prefs.edit().putBoolean("careful", true).commit()
        return Report("The last $kind stopped at \"$step\". $why", details(kind, step, "Exit reason ${exit?.reason}, status ${exit?.status}, ${exit?.description}, used ${(exit?.pss ?: 0) / 1024} MB"))
    }

    /** Whether to load the video model in pieces, because loading it whole went wrong before. */
    val careful get() = prefs.getBoolean("careful", false)

    private fun plain(e: Throwable): String {
        val words = generateSequence(e) { it.cause }.mapNotNull { it.message }.joinToString(" ")
        return when {
            e is OutOfMemoryError -> "The app ran out of memory."
            "EPContext" in words || "EpContext" in words || "QNN" in words -> "The phone's AI chip didn't accept the model."
            else -> e.message?.take(200) ?: e.javaClass.simpleName
        }
    }

    private fun details(kind: String, step: String, words: String): String {
        val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
        return "Contained $version, $kind, step \"$step\"\n${Build.MODEL}, ${Build.SOC_MODEL}, Android ${Build.VERSION.RELEASE} (${Build.DISPLAY})\n" +
            "Memory: ${memory.availMem / 1_000_000} MB free of ${memory.totalMem / 1_000_000} MB, app in pieces: $careful\n$words\n\n${log()}"
    }

    /** The last lines that the AI chip's software wrote. Android only lets an app read its own lines. */
    private fun log(): String = try {
        val reader = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "4000").redirectErrorStream(true).start()
        val lines = ArrayDeque<String>()
        val reading = Thread {
            runCatching {
                reader.inputStream.bufferedReader().forEachLine { line ->
                    if (CHIP.containsMatchIn(line)) synchronized(lines) { lines += line.take(300); if (lines.size > 60) lines.removeFirst() }
                }
            }
        }.apply { isDaemon = true; start() }
        reading.join(TimeUnit.SECONDS.toMillis(5))
        reader.destroy()
        synchronized(lines) { lines.joinToString("\n") }
    } catch (e: Exception) { "No log: ${e.message}" }

    companion object {
        const val VIDEO = "video"
        const val PICTURE = "picture"
        private val CHIP = Regex("onnxruntime|qnn|adsprpc|cdsp|fastrpc|Contained|AndroidRuntime|libc  |MediaCodec|MediaMuxer", RegexOption.IGNORE_CASE)
    }
}
