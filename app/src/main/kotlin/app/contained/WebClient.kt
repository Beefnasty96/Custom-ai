package app.contained

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import app.contained.core.Condenser
import app.contained.core.HtmlText
import app.contained.core.UnreadableDocument
import app.contained.core.WebPage
import app.contained.core.WebQuery
import app.contained.core.WebSource
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/** A page ready for the library. Its name says where it came from. A [whole] one has to stay word for word. */
data class Found(val name: String, val url: String, val body: String, val whole: Boolean = false) {
    val text get() = Condenser.page(url, body, whole)

    /** Without menus and notices, and no longer than [limit]. The parts closest to [about] stay. Manuals are kept as they are. */
    fun trimmed(about: String, limit: Int) = if (whole) this else copy(body = Condenser.trim(body, about, limit))
}

/** Tavily turned the search down because of the key or its limit, which only the user can fix. */
class SearchRefused(message: String) : UnreadableDocument(message)

/** The app's only door to the internet. Everything here blocks, so call it off the main thread. */
open class WebClient(private val context: Context) {
    /** Optional. Tavily answers without a key at a lower limit. Kept on the phone and sent only to Tavily. */
    var searchKey: String
        get() = settings.getString("searchKey", "").orEmpty()
        set(value) = settings.edit().putString("searchKey", value.trim()).apply()
    private val settings get() = context.getSharedPreferences("settings", 0)

    open fun online(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = manager.activeNetwork ?: return false
        return manager.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    fun find(query: WebQuery, limit: Int): List<Found> = when (query.source) {
        WebSource.WIKIPEDIA -> wikipedia(query.words, limit)
        WebSource.GODOT_DOCS -> godot(query.words, limit)
        WebSource.WHOLE_WEB -> wholeWeb(query.words, limit)
    }

    fun page(address: String): Found {
        val url = address.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")
        val page = download(url)
        val host = Uri.parse(url).host.orEmpty().removePrefix("www.")
        return found(page.title.ifBlank { url.substringAfterLast('/').ifBlank { host } }, host, url, page.text)
    }

    private fun wikipedia(words: String, limit: Int): List<Found> {
        val hits = JSONObject(get("$WIKI?action=query&format=json&formatversion=2&list=search&srlimit=$limit&srsearch=${Uri.encode(words)}"))
            .optJSONObject("query")?.optJSONArray("search") ?: return emptyList()
        return List(hits.length()) { hits.getJSONObject(it).getString("title") }.mapNotNull { title ->
            val page = JSONObject(get("$WIKI?action=query&format=json&formatversion=2&prop=extracts&explaintext=1&redirects=1&titles=${Uri.encode(title)}"))
                .getJSONObject("query").getJSONArray("pages").getJSONObject(0)
            page.optString("extract").takeIf { it.isNotBlank() }?.let {
                found(title, "Wikipedia", "https://en.wikipedia.org/wiki/" + Uri.encode(title.replace(' ', '_')), it)
            }
        }
    }

    private fun godot(words: String, limit: Int): List<Found> {
        val hits = JSONObject(get("$GODOT/_/api/v3/search/?q=${Uri.encode("project:godot/stable ${words.replace(Regex("\\bgodot\\b", RegexOption.IGNORE_CASE), "").trim().ifEmpty { words }}")}")).getJSONArray("results")
        // The manual also covers C#, C++ and work on the engine itself. Their code misleads GDScript answers.
        val wantsOther = Regex("c#|c\\+\\+|csharp|gdextension", RegexOption.IGNORE_CASE).containsMatchIn(words)
        val results = List(hits.length(), hits::getJSONObject).distinctBy { it.getString("path") }
            .filter { hit -> wantsOther || OTHER_LANGUAGES.none { it in hit.getString("path") } }
        return results.take(limit).map {
            val url = GODOT + it.getString("path")
            found(it.getString("title"), "Godot docs", url, download(url, if (wantsOther) null else ".highlight-csharp").text).copy(whole = true)
        }
    }

    /** Asks Tavily about the saved key, without searching. Throws [SearchRefused] when it isn't accepted. */
    fun checkKey(): String {
        val answer = JSONObject(request(TAVILY_USAGE, headers = mapOf("Authorization" to "Bearer $searchKey")) { _, bytes, charset -> String(bytes, charset) })
        val (used, limit) = listOf("key" to ("usage" to "limit"), "account" to ("plan_usage" to "plan_limit")).firstNotNullOfOrNull { (part, names) ->
            answer.optJSONObject(part)?.takeIf { it.optLong(names.second) > 0 }?.let { it.optLong(names.first) to it.optLong(names.second) }
        } ?: return "Tavily accepted this key."
        return "Tavily accepted this key. %,d of %,d credits are used for this month.".format(used, limit)
    }

    private fun wholeWeb(words: String, limit: Int): List<Found> {
        val body = JSONObject().put("query", words).put("max_results", limit).put("include_raw_content", "text")
        val access = if (searchKey.isEmpty()) "X-Tavily-Access-Mode" to "keyless" else "Authorization" to "Bearer $searchKey"
        val hits = JSONObject(request(TAVILY, body.toString(), mapOf(access)) { _, bytes, charset -> String(bytes, charset) })
            .optJSONArray("results") ?: return emptyList()
        return List(hits.length(), hits::getJSONObject).mapNotNull { hit ->
            val url = hit.getString("url")
            val text = hit.optText("raw_content") ?: hit.optText("content") ?: return@mapNotNull null
            val host = Uri.parse(url).host.orEmpty().removePrefix("www.")
            found(hit.optText("title") ?: host, host, url, text.take(MAX_PAGE_CHARS))
        }
    }

    private fun JSONObject.optText(key: String) = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private fun found(title: String, from: String, url: String, text: String): Found {
        if (text.isBlank()) throw UnreadableDocument("No readable text at $url.")
        return Found("${title.take(100)} ($from)", url, text)
    }

    private fun download(url: String, skip: String? = null): WebPage = request(url) { type, bytes, charset ->
        when {
            "pdf" in type -> WebPage(url.substringAfterLast('/'), pdfText(bytes.inputStream()))
            "html" in type || type.isEmpty() -> HtmlText.read(String(bytes, charset), skip)
            type.startsWith("text/") || "json" in type -> WebPage(url.substringAfterLast('/'), String(bytes, charset))
            else -> throw UnreadableDocument("The app can't read that kind of link.")
        }
    }

    private fun get(url: String): String = request(url) { _, bytes, charset -> String(bytes, charset) }

    /** A GET, or a JSON POST when there is something to [send]. */
    protected open fun <T> request(
        url: String, send: String? = null, headers: Map<String, String> = emptyMap(),
        read: (type: String, body: ByteArray, charset: java.nio.charset.Charset) -> T,
    ): T {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("User-Agent", "ContainedApp/0.15 (Android offline assistant)")
            headers.forEach(connection::setRequestProperty)
            if (send != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(send.toByteArray()) }
            }
            if (url == TAVILY || url == TAVILY_USAGE) when (connection.responseCode) {
                401, 403 -> throw SearchRefused("Tavily didn't accept your web search key. Check it in Settings.")
                429, 432, 433 -> if (url == TAVILY) throw SearchRefused(if (searchKey.isEmpty()) "The free web search limit is used up for now. A free key in Settings raises it." else "Your Tavily key is over its limit for now.")
            }
            if (connection.responseCode !in 200..299) throw IOException("HTTP ${connection.responseCode} from $url")
            val type = connection.contentType.orEmpty().lowercase()
            val charset = Regex("charset=\"?([\\w-]+)").find(type)?.let { runCatching { charset(it.groupValues[1]) }.getOrNull() }
            val body = connection.inputStream.use { it.readAtMost(MAX_BYTES) } ?: throw UnreadableDocument("That page is too big.")
            return read(type, body, charset ?: Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val WIKI = "https://en.wikipedia.org/w/api.php"
        const val TAVILY = "https://api.tavily.com/search"
        const val TAVILY_USAGE = "https://api.tavily.com/usage"
        const val MAX_PAGE_CHARS = 60_000
        const val GODOT = "https://docs.godotengine.org"
        val OTHER_LANGUAGES = listOf("/c_sharp/", "/cpp/", "/gdextension/", "/engine_details/", "/contributing/", "/about/")
        const val MAX_BYTES = 15 * 1024 * 1024
    }
}
