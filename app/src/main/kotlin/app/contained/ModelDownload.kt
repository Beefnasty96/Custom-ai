package app.contained

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import java.io.File

/** A file of a model on the web. [name] is where it is kept, and may name a folder too. */
class ModelFile(val name: String, val url: String, val bytes: Long)

/** Fetches model files with Android's own downloader, which keeps going with the app closed and resumes. */
class ModelDownload(private val context: Context, folder: String, private val title: String) {
    val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, folder).apply { mkdirs() }
    private val manager = context.getSystemService(DownloadManager::class.java)
    private val ids = context.getSharedPreferences(folder.removeSuffix("-model") + "-downloads", 0)

    // A download still running can already have its full length on disk, so its id has to be gone too.
    private fun has(file: ModelFile) = !ids.contains(file.name) && File(dir, file.name).length() == file.bytes

    fun ready(files: List<ModelFile>) = files.all(::has)

    fun missingBytes(files: List<ModelFile>) = files.filterNot(::has).sumOf { it.bytes }

    fun start(files: List<ModelFile>) {
        for (file in files) {
            if (has(file) || ids.contains(file.name)) continue
            val target = File(dir, file.name)
            target.parentFile?.mkdirs()
            target.delete()
            val request = DownloadManager.Request(Uri.parse(file.url))
                .setTitle(title).setAllowedOverMetered(false).setDestinationUri(Uri.fromFile(target))
            ids.edit().putLong(file.name, manager.enqueue(request)).apply()
        }
    }

    fun cancel() {
        val all = ids.all.values.map { it as Long }.toLongArray()
        if (all.isNotEmpty()) manager.remove(*all)
        ids.edit().clear().apply()
    }

    class Progress(val done: Long, val total: Long, val waiting: Boolean, val failed: Boolean)

    /** Null when nothing is being fetched. Finished and failed downloads are cleared on the way. */
    fun progress(known: List<ModelFile>): Progress? {
        var done = 0L
        var total = 0L
        var waiting = false
        var failed = false
        for ((name, id) in ids.all.mapValues { it.value as Long }) {
            manager.query(DownloadManager.Query().setFilterById(id)).use { c ->
                fun value(column: String) = c.getLong(c.getColumnIndexOrThrow(column))
                val status = if (c.moveToFirst()) value(DownloadManager.COLUMN_STATUS).toInt() else DownloadManager.STATUS_FAILED
                val all = known.firstOrNull { it.name == name }?.bytes ?: 0
                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        ids.edit().remove(name).apply()
                        if (File(dir, name).length() != all) { File(dir, name).delete(); failed = true }
                    }
                    DownloadManager.STATUS_FAILED -> { manager.remove(id); ids.edit().remove(name).apply(); failed = true }
                    else -> {
                        total += all
                        done += value(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR).coerceAtLeast(0)
                        waiting = waiting || status == DownloadManager.STATUS_PAUSED
                    }
                }
            }
        }
        return if (total == 0L && !failed) null else Progress(done, total, waiting, failed)
    }

    fun delete() { cancel(); dir.deleteRecursively(); dir.mkdirs() }
}
