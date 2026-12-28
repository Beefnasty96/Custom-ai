package app.contained.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CondenserTest {
    private val prose = (1..60).joinToString("\n\n") { "Fact $it: a whetstone is soaked in water for ten minutes before a knife is drawn across it at an angle." }

    @Test fun trimmingDropsMenusNoticesAndRepeats() {
        val menu = listOf("Home", "Shop", "Knives", "Stones", "Blog", "About us", "Contact", "Help", "Basket").joinToString("\n")
        val page = "$menu\n\n## How to sharpen\n\nSoak the stone for ten minutes before you start.\nWe use cookies to improve your visit.\n" +
            "Soak the stone for ten minutes before you start.\n\nIngredients\n- salt\n- water"
        assertEquals("## How to sharpen\n\nSoak the stone for ten minutes before you start.\n\nIngredients\n- salt\n- water", Condenser.trim(page, "sharpen", 5000))
    }

    @Test fun trimmingKeepsRepeatedCode() {
        val code = "func a():\n\tprint(\"the same long line of code\")\nfunc b():\n\tprint(\"the same long line of code\")"
        assertEquals(code, Condenser.trim(code, "code", 5000))
    }

    @Test fun overTheLimitTheOpeningAndTheBestPartsStayInOrder() {
        val filler = (1..40).joinToString("\n\n") { "Number $it. " + "The shop sells many kinds of garden chairs and tables. ".repeat(4) }
        val short = Condenser.trim("This page is about tools.\n\n$filler\n\nThe burr shows that the edge is sharp.\n\n$filler", "burr edge", 4000)
        assertTrue(short.length <= 4000)
        assertTrue(short.startsWith("This page is about tools.") && "burr" in short)
    }

    @Test fun onlyLongWebPagesOfProseAreCondensed() {
        assertTrue(Condenser.wants(Condenser.page("https://a.b", prose)))
        assertFalse(Condenser.wants(Condenser.page("https://a.b", prose, whole = true)))
        assertFalse(Condenser.wants(Condenser.page("https://a.b", "Short.")))
        assertFalse(Condenser.wants(prose))
        assertFalse(Condenser.wants("Source: https://a.b"))
        assertFalse(Condenser.wants(Condenser.page("https://a.b", "func jump():\n\tvelocity.y = 5\n".repeat(200))))
        assertFalse(Condenser.wants(Condenser.page("https://a.b", "v26 May 05, 2026 Dec 17, 2026 LTS\n".repeat(200))))
    }

    @Test fun notesReplaceThePageButWrongFiguresAreDropped() {
        val page = Condenser.page("https://a.b", prose.replace("Fact 2:", "The stone costs 1,250 yen."))
        assertEquals(1, Condenser.questions("Stones", page).size)
        val answer = "Here are the notes:\n- **Whetstones** are soaked for ten minutes.\n* The stone costs 1250 yen.\n- The stone weighs 900 grams.\n- The stone costs 1250 yen."
        val notes = Condenser.condensed(page, listOf(answer), "2026-12-28")!!
        assertEquals("- Whetstones are soaked for ten minutes.\n- The stone costs 1250 yen.", notes.substringAfter("\n\n"))
        assertTrue(notes.startsWith("Source: https://a.b\nCondensed: 2026-12-28, from "))
        assertFalse(Condenser.wants(notes))
    }

    @Test fun answersThatCantBeTrustedAreRefused() {
        val page = Condenser.page("https://a.b", prose)
        assertNull(Condenser.condensed(page, listOf("I can help with that!"), "today"))
        assertNull(Condenser.condensed(page, listOf("NONE"), "today"))
        assertNull(Condenser.condensed(page, listOf("- It costs 700 dollars.\n- It weighs 800 grams.\n- Soak the stone first."), "today"))
        assertNull(Condenser.condensed(page, emptyList(), "today"))
        assertFalse(Condenser.wants(Condenser.keepWhole(page)))
    }
}
