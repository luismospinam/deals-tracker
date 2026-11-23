package com.luis.dealstracker.web

import com.luis.dealstracker.i18n.Lang
import com.luis.dealstracker.verify.AmazonChecks.Click
import com.luis.dealstracker.verify.VerifyOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VerifyClickNoteTest {
    @Test
    fun `a clear verdict needs no note`() {
        assertNull(verifyClickNote(Click.Checked(VerifyOutcome(checked = 1, yes = 1)), Lang.EN))
    }

    @Test
    fun `every answer that leaves the row unknown says why, in both languages`() {
        val clicks = listOf(
            Click.NothingToCheck,
            Click.StillQueued,
            Click.NeedsHuman("bot check"),
            Click.Unavailable("the browser could not start: profile locked"),
            Click.Failed("boom"),
            Click.Checked(VerifyOutcome(checked = 1, unclear = 1)),
        )
        for (lang in Lang.entries) for (c in clicks) assertNotNull(verifyClickNote(c, lang), "$c $lang")
    }

    @Test
    fun `the human check note names the button and no longer says the window closes`() {
        val note = verifyClickNote(Click.NeedsHuman("x"), Lang.EN)!!
        assertTrue(note.contains("Continue shopping"))
        assertTrue("closes" !in note)
        assertTrue(verifyClickNote(Click.Unavailable("profile locked"), Lang.ES)!!.contains("profile locked"))
        assertEquals(
            "still queued behind another check — the verdict appears here on its own; reload in a minute",
            verifyClickNote(Click.StillQueued, Lang.EN),
        )
    }
}
