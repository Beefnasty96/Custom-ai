package app.contained.core

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeVisitor

data class WebPage(val title: String, val text: String)

/** Pulls the readable part out of a web page, keeping code blocks as they were written. */
object HtmlText {
    private const val CLUTTER =
        "script, style, noscript, nav, header, footer, aside, form, button, svg, iframe, template, .headerlink, [role=navigation], [aria-hidden=true]"
    private val blocks = setOf("p", "div", "section", "article", "ul", "ol", "table", "tr", "blockquote", "dl", "dt", "dd", "figure", "br", "pre")

    /** [skip] is a CSS selector for anything else to leave out. */
    fun read(html: String, skip: String? = null): WebPage {
        val doc = Jsoup.parse(html)
        val title = doc.title().ifBlank { doc.selectFirst("h1")?.text().orEmpty() }.trim()
        doc.select(CLUTTER).remove()
        if (skip != null) doc.select(skip).remove()
        val root = listOf("[role=main]", "main", "article").firstNotNullOfOrNull { q ->
            doc.selectFirst(q)?.takeIf { it.text().length > 200 }
        } ?: doc.body()
        val out = StringBuilder()
        root.traverse(object : NodeVisitor {
            override fun head(node: Node, depth: Int) {
                when (node) {
                    is TextNode -> out.append(if (inPre(node)) node.wholeText else node.text())
                    is Element -> when (val tag = node.normalName()) {
                        "h1", "h2", "h3", "h4", "h5", "h6" -> out.append("\n\n## ")
                        "li" -> out.append("\n- ")
                        "td", "th" -> out.append(' ')
                        in blocks -> out.append('\n')
                    }
                }
            }

            override fun tail(node: Node, depth: Int) {
                if (node is Element && (node.normalName() in blocks || node.normalName().matches(Regex("h[1-6]")))) out.append('\n')
            }
        })
        return WebPage(title, out.lines().joinToString("\n") { it.trimEnd() }.replace(Regex("\n{3,}"), "\n\n").trim())
    }

    private fun inPre(node: Node) = generateSequence(node.parent()) { it.parent() }.any { it is Element && it.normalName() == "pre" }
}

enum class WebSource { WIKIPEDIA, GODOT_DOCS, WHOLE_WEB }

data class WebQuery(val source: WebSource, val words: String)

/** Asks the model whether a question needs the web, and reads its answer. */
object WebPlan {
    const val INSTRUCTIONS =
        "You decide whether a message needs a web lookup before it is answered. Reply with exactly one line and nothing else."

    fun question(message: String, matchingFiles: List<String>): String = buildString {
        append("Three places can be searched:\n")
        append("WIKI is Wikipedia: facts about people, places, history, science and things that rarely change.\n")
        append("GODOT is the Godot game engine manual: GDScript, nodes, and engine classes and functions.\n")
        append("WEB is the whole web: news, prices, scores, reviews, shops, how-to guides, other software, and anything recent.\n\n")
        append("Reply with one of these:\nWIKI: two to six search words\nGODOT: two to six search words\nWEB: two to eight search words\nNONE\n\n")
        append("Reply NONE for small talk, writing tasks, opinions, sums, and anything about the user's own life, files ")
        append("or game code. Never include private details in the search words.\n\n")
        if (matchingFiles.isNotEmpty()) append("The user's own files that match: ${matchingFiles.joinToString()}\n\n")
        append("Message: ").append(message.take(1500))
    }

    fun parse(reply: String): WebQuery? {
        val m = Regex("^\\W*(WIKI|GODOT|WEB)\\W*:\\s*(.+)$", RegexOption.IGNORE_CASE).find(reply.trim().lineSequence().first()) ?: return null
        val words = m.groupValues[2].trim(' ', '"', '\'', '*', '`', '.', '<', '>').split(Regex("\\s+")).take(8).joinToString(" ")
        if (words.isEmpty()) return null
        val source = when (m.groupValues[1].uppercase()) {
            "WIKI" -> WebSource.WIKIPEDIA
            "GODOT" -> WebSource.GODOT_DOCS
            else -> WebSource.WHOLE_WEB
        }
        return WebQuery(source, words)
    }

    private val learn = listOf(
        Regex("^(?:please\\s+|can you\\s+|could you\\s+|i want you to\\s+)?(?:learn about|learn more about|read up on|study up on|research)\\s+(.+)$", RegexOption.IGNORE_CASE),
        Regex("^(?:please\\s+|can you\\s+|could you\\s+)?add\\s+(.+?)\\s+to\\s+(?:your|the|its|my)\\s+(?:own\\s+)?(?:offline\\s+)?(?:knowledge(?:\\s+base)?|library)$", RegexOption.IGNORE_CASE),
    )

    /** The topic, when a chat message asks the app to go and learn one, as in "learn about ballistics". */
    fun topicToLearn(message: String): String? {
        val line = message.trim().trimEnd('.', '!', '?')
        if ('\n' in line || line.length > 120 || links(line).isNotEmpty()) return null
        return learn.firstNotNullOfOrNull { it.find(line) }?.groupValues?.get(1)?.trim()?.ifEmpty { null }
    }

    /** Topics that mention the engine are looked up in its manual as well. */
    fun sourcesFor(topic: String): Set<WebSource> =
        if (Regex("godot|gdscript", RegexOption.IGNORE_CASE).containsMatchIn(topic)) setOf(WebSource.GODOT_DOCS, WebSource.WHOLE_WEB)
        else setOf(WebSource.WIKIPEDIA, WebSource.WHOLE_WEB)

    private val link = Regex("https?://[^\\s<>\"]+", RegexOption.IGNORE_CASE)

    fun links(text: String): List<String> =
        link.findAll(text).map { it.value.trimEnd('.', ',', ')', ']', '!', '?', ';', ':', '\'') }.distinct().take(3).toList()

    /** A browser's Share sends a link, sometimes with the page title. Longer text around a link is a note. */
    fun isJustALink(text: String): Boolean {
        val links = links(text)
        return links.size == 1 && text.replace(links[0], "").trim().length <= 200
    }
}
