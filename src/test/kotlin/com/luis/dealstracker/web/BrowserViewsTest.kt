package com.luis.dealstracker.web

import com.luis.dealstracker.browser.BrowserStatus
import com.luis.dealstracker.browser.IncidentKind
import com.luis.dealstracker.browser.JobOutcome
import com.luis.dealstracker.browser.JobRecord
import com.luis.dealstracker.browser.WorkerState
import com.luis.dealstracker.i18n.I18n
import com.luis.dealstracker.i18n.Lang
import kotlinx.html.main
import kotlinx.html.stream.createHTML
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserViewsTest {
    private val now = 1_800_000_000_000L

    private fun status(
        state: WorkerState = WorkerState.READY, reason: String? = null, queued: Int = 0, running: String? = null,
        recent: List<JobRecord> = emptyList(), incidents: Set<IncidentKind> = emptySet(), failed: Long = 0,
        humanSince: Long? = null, nextLaunch: Long? = null,
    ) = BrowserStatus(
        state, reason, queued, running, 5 * 60_000L, 1, 0, null, incidents, 12, failed,
        recent = recent, humanSinceMillis = humanSince, nextLaunchInMillis = nextLaunch,
    )

    private fun render(s: BrowserStatus?) =
        createHTML(prettyPrint = false).main { browserPage(s, ZoneOffset.UTC) }

    @Test
    fun `an empty queue reads as idle, and the panel refreshes itself without reloading the page`() {
        val html = render(status())
        assertTrue("Idle — waiting for the next check" in html)
        assertTrue("hx-get=\"/browser/panel\"" in html && "every 5s" in html)
        assertFalse("http-equiv" in html, "a meta refresh could collide with a check navigating the window")
        assertTrue("No checks yet" in html)
    }

    @Test
    fun `every state has a headline in both languages`() {
        for (lang in Lang.entries) for (s in WorkerState.entries) I18n.with(lang) {
            assertTrue(browserHeadline(status(state = s, running = "check X")).first.isNotBlank(), "$s $lang")
        }
        assertEquals("busy", browserHeadline(status(state = WorkerState.RUNNING, running = "check B0X")).second)
        assertTrue("check B0X" in browserHeadline(status(state = WorkerState.RUNNING, running = "check B0X")).first)
    }

    @Test
    fun `a pause for a person says what and for how long, and problems are named`() {
        val html = render(status(state = WorkerState.NEEDS_HUMAN, reason = "Amazon bot check", humanSince = 3 * 60_000L, incidents = setOf(IncidentKind.HUMAN)))
        assertTrue("Amazon needs you in this window" in html)
        assertTrue("Amazon bot check" in html && "waiting 3 min" in html)
        assertTrue("needs a person" in html)
        val down = render(status(state = WorkerState.DOWN, reason = "profile locked", nextLaunch = 90_000))
        assertTrue("profile locked" in down && "next try in 1 min" in down)
    }

    @Test
    fun `recent checks are listed with their time, result and detail`() {
        val recent = listOf(
            JobRecord("check B0AAA", JobOutcome.DONE, null, now - 60_000, 4_000),
            JobRecord("check B0BBB", JobOutcome.FAILED, "Timeout 20000ms exceeded.", now - 120_000, 21_000),
        )
        val html = render(status(recent = recent, failed = 1))
        assertTrue("check B0AAA" in html && "check B0BBB" in html)
        assertTrue("Timeout 20000ms exceeded." in html && "21 s" in html)
        assertTrue(html.indexOf("B0AAA") < html.indexOf("B0BBB"), "newest first")
    }

    @Test
    fun `no worker in the process says so, and the fragment is the panel alone`() {
        assertTrue("No browser in this process" in render(null))
        val frag = browserPanelFragment(status())
        assertTrue(frag.startsWith("<div class=\"bw\""), frag)
    }

    @Test
    fun `durations read short`() {
        assertEquals("40 s", shortDuration(40_000))
        assertEquals("3 min", shortDuration(200_000))
        assertEquals("2 h 5 min", shortDuration(7_500_000))
    }
}
