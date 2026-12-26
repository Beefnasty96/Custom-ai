package app.contained.core

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CoreTest {
    private fun index(vararg docs: Pair<String, String>) = SearchIndex(
        docs.flatMap { (name, text) -> TextChunker().split(text).mapIndexed { i, t -> Passage(name, name, i, t) } },
    )

    @Test fun chunksCoverTheWholeTextWithinTheLimit() {
        val words = (1..2000).map { "word$it" }
        val chunks = TextChunker().split(words.joinToString(" "))
        assertTrue(chunks.all { it.length <= 900 })
        assertEquals(words, chunks.flatMap { it.split(" ") }.distinct())
    }

    @Test fun textWithoutSpacesStillEnds() {
        val chunks = TextChunker().split("x".repeat(5000))
        assertTrue(chunks.sumOf { it.length } >= 5000 && chunks.all { it.length <= 900 })
    }

    @Test fun emptyTextHasNoChunks() = assertEquals(emptyList(), TextChunker().split(" \n\n "))

    @Test fun findsTheRightDocument() {
        val idx = index(
            "boiler.txt" to "The boiler was serviced in March. The pressure should sit at 1.5 bar.",
            "recipes.txt" to "Chilli: two onions, beans, cumin. Simmer for forty minutes.",
            "wifi.txt" to "The guest network password is written on the fridge.",
        )
        assertEquals("boiler.txt", idx.search("What pressure should my boilers be?").first().passage.docName)
        assertEquals("recipes.txt", idx.search("how long do I simmer chilli").first().passage.docName)
        assertEquals("boiler.txt", idx.search("when was it servicing").first().passage.docName)
    }

    @Test fun fileNameIsSearchable() {
        val idx = index("lease.pdf" to "Rent is due monthly.", "other.txt" to "Nothing relevant.")
        assertEquals("lease.pdf", idx.search("what does my lease say").first().passage.docName)
    }

    @Test fun unrelatedOrEmptyQueriesFindNothing() {
        val idx = index("a.txt" to "Boiler manual")
        assertEquals(emptyList(), idx.search("quantum chromodynamics"))
        assertEquals(emptyList(), idx.search("what is the"))
        assertEquals(emptyList(), SearchIndex(emptyList()).search("boiler"))
    }

    @Test fun wordFormsMeet() {
        assertEquals(1, listOf("charge", "charges", "charged", "charging").map(Terms::stem).distinct().size)
        assertEquals(1, listOf("battery", "batteries").map(Terms::stem).distinct().size)
        assertEquals(1, listOf("stop", "stopped", "stopping", "stops").map(Terms::stem).distinct().size)
    }

    @Test fun shortFollowUpsUseThePreviousQuestion() {
        val history = listOf(Turn(true, "Who services the boiler?"), Turn(false, "Ann."))
        assertTrue("boiler" in PromptBuilder.searchQuery("and how much?", history))
        assertEquals("What is the guest wifi password", PromptBuilder.searchQuery("What is the guest wifi password", history))
    }

    @Test fun historyIsTrimmedToTheNewestTurns() {
        val h = (1..20).map { Turn(it % 2 == 1, "$it".padEnd(500, '.')) }
        val kept = PromptBuilder.recentHistory(h, 2600)
        assertTrue(kept.first().fromUser)
        assertEquals(h.last(), kept.last())
        assertTrue(kept.sumOf { it.text.length } <= 2600)
    }

    @Test fun readsWordDocuments() {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use {
            it.putNextEntry(ZipEntry("word/document.xml"))
            it.write("<w:document xmlns:w='x'><w:p><w:r><w:t>Tom &amp; Ann</w:t></w:r></w:p><w:p><w:r><w:t>Line two</w:t></w:r></w:p></w:document>".toByteArray())
        }
        assertEquals("Tom & Ann\nLine two\n", DocumentText.docx(bytes.toByteArray().inputStream()))
    }

    @Test fun refusesBinaryFiles() {
        assertFailsWith<UnreadableDocument> { DocumentText.plain(byteArrayOf(1, 0, 2)) }
        assertEquals("café", DocumentText.plain("café".toByteArray()))
        assertEquals("café", DocumentText.plain("café".toByteArray(Charsets.ISO_8859_1)))
    }

    @Test fun codeKeepsIndentationAndSplitsAtFunctions() {
        val body = (1..12).joinToString("\n") { "\tammo_count -= $it # spend one round" }
        val code = (1..12).joinToString("\n\n") { "func fire_$it():\n$body" }
        val chunks = CodeChunker.split(code)
        assertEquals(listOf("func a():\n\tpass\n\nfunc b():\n\tpass"), CodeChunker.split("func a():\n\tpass\n\nfunc b():\n\tpass\n"))
        assertTrue(chunks.size > 1 && chunks.all { it.startsWith("func ") && it.length <= 1800 })
        assertTrue("\n\tammo_count" in chunks[0])
    }

    @Test fun longFunctionsRepeatTheirFirstLine() {
        val chunks = CodeChunker.split("func big():\n" + "\tdo_something_long()\n".repeat(300))
        assertTrue(chunks.size > 1 && chunks.all { it.startsWith("func big():") })
    }

    @Test fun codeNamesAreSearchableAsWords() {
        assertEquals(Terms.of("reload time"), Terms.of("reloadTime"))
        assertEquals(Terms.of("reload time"), Terms.of("reload_time"))
    }

    @Test fun namingAFileFavoursIt() {
        val idx = index("notes.md" to "reload reload reload", "firearm.gd" to "func start_reload():\n\tpass", "weapon_db.gd" to "const GUNS = {}")
        assertEquals("firearm.gd", idx.search("how does reload work in firearm.gd?").first().passage.docName)
        assertEquals("weapon_db.gd", idx.search("open the weapon database").first().passage.docName)
    }

    @Test fun webPagesKeepTheArticleAndItsCode() {
        val filler = "Moves the body based on velocity. ".repeat(10)
        val page = HtmlText.read("<html><head><title>CharacterBody3D</title><script>x()</script></head><body><nav>Menu</nav>" +
            "<div role='main'><h1>Moving</h1><p>$filler</p><pre>func _process():\n    if a:\n        b()</pre><ul><li>One</li></ul></div><footer>Foot</footer></body></html>")
        assertEquals("CharacterBody3D", page.title)
        assertTrue("## Moving" in page.text && "\n    if a:\n        b()" in page.text && "- One" in page.text)
        assertTrue("Menu" !in page.text && "Foot" !in page.text && "x()" !in page.text)
        assertTrue(TextChunker().split(page.text).any { "\n    if a:\n        b()" in it })
    }

    @Test fun webPagesCanLeaveOutAPart() {
        val page = HtmlText.read("<body><div class='highlight-csharp'><pre>Emit();</pre></div><pre>emit()</pre></body>", ".highlight-csharp")
        assertEquals("emit()", page.text)
    }

    @Test fun readsTheModelsWebDecision() {
        assertEquals(WebQuery(WebSource.WIKIPEDIA, "height of Mackinac Bridge"), WebPlan.parse("WIKI: height of Mackinac Bridge\n"))
        assertEquals(WebQuery(WebSource.GODOT_DOCS, "CharacterBody3D move_and_slide"), WebPlan.parse("**GODOT**: \"CharacterBody3D move_and_slide\""))
        assertEquals(WebQuery(WebSource.WHOLE_WEB, "S24 Ultra price"), WebPlan.parse("WEB: S24 Ultra price"))
        assertEquals(null, WebPlan.parse("NONE"))
        assertEquals(null, WebPlan.parse("I think no lookup is needed."))
        assertEquals(null, WebPlan.parse(""))
    }

    @Test fun spotsLinks() {
        assertEquals(listOf("https://a.org/x_(y"), WebPlan.links("see https://a.org/x_(y)."))
        assertTrue(WebPlan.isJustALink("Some page title https://a.org/x"))
        assertTrue(!WebPlan.isJustALink("note ".repeat(60) + "https://a.org/x") && !WebPlan.isJustALink("no link"))
    }

    @Test fun searchCanBeLimitedToSomeDocuments() {
        val idx = index("a.txt" to "boiler boiler", "b.txt" to "one boiler here")
        assertEquals(listOf("b.txt"), idx.search("boiler", only = setOf("b.txt")).map { it.passage.docName })
    }

    @Test fun noticesRequestsToLearnATopic() {
        assertEquals("terminal ballistics", WebPlan.topicToLearn("Learn about terminal ballistics."))
        assertEquals("the 1911 pistol", WebPlan.topicToLearn("add the 1911 pistol to your knowledge base"))
        assertEquals(null, WebPlan.topicToLearn("What did I learn about ballistics?"))
        assertEquals(null, WebPlan.topicToLearn("add a new pistol to the weapon database"))
        assertEquals(setOf(WebSource.WIKIPEDIA, WebSource.WHOLE_WEB), WebPlan.sourcesFor("ballistics"))
        assertTrue(WebSource.GODOT_DOCS in WebPlan.sourcesFor("Godot signals"))
    }
}
