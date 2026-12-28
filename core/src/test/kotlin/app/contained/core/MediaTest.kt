package app.contained.core

import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.Test

class MediaTest {
    @Test fun resamplingKeepsLengthAndPitchAcrossPieces() {
        for (rate in listOf(8_000, 16_000, 44_100, 48_000)) {
            val stereo = ShortArray(rate * 2 * 2) { i -> (8000 * sin(2 * PI * 200 * (i / 2) / rate)).toInt().toShort() }
            val out = Samples()
            val r = Resampler(rate, 2)
            r.add(stereo.copyOfRange(0, 1_000), out)
            r.add(stereo.copyOfRange(1_000, stereo.size), out)
            val heard = out.peek()
            assertTrue(heard.size in 31_999..32_001, "$rate: ${heard.size}")
            val rises = (1 until heard.size).count { heard[it - 1] < 0 && heard[it] >= 0 }
            assertTrue(rises in 398..402, "$rate: $rises")
        }
    }

    @Test fun cutsInThePauseAndNotMidWord() {
        val talk = ShortArray(Sound.PART + 5_000) { 5_000 }
        talk.fill(0, 27 * Sound.RATE, 27 * Sound.RATE + 8_000)
        assertTrue(Sound.quietCut(talk) in 27 * Sound.RATE..27 * Sound.RATE + 8_000)
        assertEquals(500, Sound.quietCut(ShortArray(500)))
        assertTrue(Sound.isSilent(ShortArray(500)))
        assertFalse(Sound.isSilent(talk))
        val taken = Samples().apply { talk.forEach(::add) }
        taken.take(Sound.PART)
        assertEquals(5_000, taken.size)
    }

    @Test fun notesLeaveOutSilenceAndSplitForSummaries() {
        val notes = VideoNotes("forge.mp4")
        notes.said(0, "(No speech)")
        assertTrue(notes.isEmpty)
        notes.said(3_725, "Heat the blade.")
        notes.shown(3_730, "A glowing blade.")
        notes.summary("How to forge.")
        val text = notes.document()
        assertTrue("[1:02:05] Said: Heat the blade." in text && "How to forge." in text)
        assertTrue("first 2:05 was" in notes.document(125))
        assertEquals(2, notes.pieces(30).size)
        assertTrue(VideoNotes.alike(IntArray(4) { 100 }, IntArray(4) { 103 }))
        assertFalse(VideoNotes.alike(IntArray(4) { 100 }, IntArray(4) { 120 }))
        assertFalse(VideoNotes.alike(IntArray(4), IntArray(0)))
    }

    @Test fun onlyPlainRequestsMakeAPicture() {
        assertEquals(PictureRequest("a red fox in snow"), PictureRequest.parse("Draw me a red fox in snow."))
        assertEquals(PictureRequest("a loot chest"), PictureRequest.parse("Can you make a pixel-art picture of a loot chest?"))
        assertEquals(PictureRequest("a health bar in Godot"), PictureRequest.parse("make an image of a health bar in Godot"))
        assertEquals(PictureRequest("a dragon landing", video = true), PictureRequest.parse("Can you make me a short video of a dragon landing?"))
        assertEquals(PictureRequest("a clip on a jacket"), PictureRequest.parse("draw a clip on a jacket"))
        for (no in listOf("Draw a health bar in Godot", "draw a conclusion from these notes", "make an inventory script",
            "What does this picture show?", "How do I draw a sprite?")) assertEquals(null, PictureRequest.parse(no), no)
    }
}
