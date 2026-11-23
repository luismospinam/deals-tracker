package com.luis.dealstracker.verify

import com.luis.dealstracker.browser.BrowserEvent
import com.luis.dealstracker.browser.BrowserStatus
import com.luis.dealstracker.browser.IncidentKind
import com.luis.dealstracker.browser.WorkerState
import com.luis.dealstracker.i18n.Lang
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AmazonBrowserTest {
    private val status = BrowserStatus(WorkerState.NEEDS_HUMAN, "x", 37, null, 1_000, 1, 0, null, emptySet(), 10, 0)

    private fun event(kind: IncidentKind, recovered: Boolean = false, detail: String = "detail line", openMillis: Long = 0) =
        BrowserEvent(kind, recovered, detail, status, openMillis)

    @Test
    fun `every incident has words, in both languages, carrying the detail and the queue`() {
        for (kind in IncidentKind.entries) for (lang in Lang.entries) {
            val (title, body) = alertText(event(kind), lang)
            assertTrue(title.isNotBlank(), "$kind $lang title")
            assertTrue(body.startsWith("detail line"), "$kind $lang body keeps the detail first")
        }
        assertTrue(alertText(event(IncidentKind.HUMAN), Lang.EN).second.contains("37 waiting"))
        assertTrue(alertText(event(IncidentKind.HUMAN), Lang.ES).first.contains("Chrome"))
    }

    @Test
    fun `a recovery says how long it lasted`() {
        val (title, body) = alertText(event(IncidentKind.LAUNCH, recovered = true, openMillis = 25 * 60_000), Lang.EN)
        assertEquals("Amazon browser checks are running again", title)
        assertTrue(body.contains("25 min"))
        assertTrue(alertText(event(IncidentKind.HUMAN, recovered = true, openMillis = 10), Lang.ES).second.contains("1 min"))
    }
}

class PlanItemsTest {
    private fun row(id: Long) = Triple(id, "A$id", "title $id")

    @Test
    fun `page reads come first and a row due for both is visited once for both`() {
        val items = planItems(pages = listOf(row(1), row(2)), recover = listOf(row(3)), ship = listOf(row(2), row(4)), take = 10)
        assertEquals(listOf(1L, 2L, 3L, 4L), items.map { it.dealId })
        val both = items.single { it.dealId == 2L }
        assertTrue(both.page && both.ship && !both.recover)
        assertTrue(items.single { it.dealId == 3L }.recover)
        assertTrue(items.single { it.dealId == 4L }.let { it.ship && !it.page })
    }

    @Test
    fun `the plan is capped`() {
        assertEquals(2, planItems(listOf(row(1), row(2), row(3)), emptyList(), listOf(row(4)), take = 2).size)
    }

    @Test
    fun `outcomes add up`() {
        val sum = VerifyOutcome(checked = 1, yes = 1) + VerifyOutcome(checked = 2, no = 1, unclear = 1, blocked = true, priceCorrected = 1)
        assertEquals(VerifyOutcome(checked = 3, yes = 1, no = 1, unclear = 1, blocked = true, priceCorrected = 1), sum)
        assertEquals(2, (VerifyOutcome(gone = 1) + VerifyOutcome(gone = 1)).gone)
    }

    @Test
    fun `the summary names rows retired as gone`() {
        assertTrue("1 retired: no longer on Amazon" in summarize(VerifyOutcome(checked = 1, gone = 1)))
    }
}
