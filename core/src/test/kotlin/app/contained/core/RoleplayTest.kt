package app.contained.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RoleplayTest {
    @Test fun keepsToAdults() {
        for (text in listOf("She is 17 years old", "a 16yo", "I'm 15", "turned seventeen years old", "the schoolgirl", "a teenage boy", "two kids", "UNDERAGE", "aged 14"))
            assertFalse(Roleplay.adultsOnly(text), text)
        for (text in listOf("I'm 34", "She is 18 years old", "a 21-year-old", "it's 11 o'clock", "I'm 6 feet tall", "room 17", "I've known you for 12 years", "I'm 5 minutes away", "he's 6'2", "we kidded around"))
            assertTrue(Roleplay.adultsOnly(text), text)
        assertTrue(Roleplay.adultsOnly(Roleplay.DEFAULT_SCENE))
    }

    @Test fun dropsOldTurnsManyAtATime() {
        val turns = List(60) { Turn(it % 2 == 0, "x".repeat(500)) }
        val starts = (1..59 step 2).map { n -> turns.subList(0, n).let { it.size - Roleplay.window(it).size } }
        assertTrue(starts.toSet().size <= 5, "$starts")
        assertTrue(Roleplay.window(turns.take(59)).sumOf { it.text.length } <= 15_000)
        assertTrue(Roleplay.window(turns.take(59)).first().fromUser)
        assertEquals(3, Roleplay.window(turns.take(3)).size)
    }
}
