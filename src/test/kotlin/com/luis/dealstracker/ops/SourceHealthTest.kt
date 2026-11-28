package com.luis.dealstracker.ops

import com.luis.dealstracker.config.ProviderConfig
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceHealthTest {
    private val now = Instant.parse("2026-11-03T20:00:00Z")
    private val hourly = ProviderConfig("fullhogar", "woocommerce")
    private val grocery = ProviderConfig("exito-grocery", "vtex-grocery", listOptions = mapOf("runWindows" to listOf("07:00-07:40", "10:30-11:10", "17:00-17:40")))
    private val poll = Duration.ofMinutes(60)

    /** Runs an hour apart, newest first: '.' good, '0' empty, 'E' error, 'L' lost most requests, 'l' lost a few, '?' unfinished. */
    private fun runs(pattern: String, every: Duration = Duration.ofHours(1), newest: Instant = now.minusSeconds(600)) =
        pattern.mapIndexed { i, c ->
            val start = newest.minus(every.multipliedBy(i.toLong()))
            when (c) {
                '.' -> RunRow(start, start.plusSeconds(60), 40, null)
                '0' -> RunRow(start, start.plusSeconds(60), 0, null)
                'E' -> RunRow(start, start.plusSeconds(60), 0, "HTTP 403")
                // Items, but 4 of 5 requests refused: Fullhogar on 2026-11-22.
                'L' -> RunRow(start, start.plusSeconds(60), 23, null, requests = 5, failedRequests = 4, failureNote = "HTTP 429 ×4")
                // Items, and 1 of 30 requests failed: one search term timing out, which is routine.
                'l' -> RunRow(start, start.plusSeconds(60), 40, null, requests = 30, failedRequests = 1, failureNote = "timeout ×1")
                else -> RunRow(start, null, 0, null)
            }
        }

    private fun assess(p: ProviderConfig, r: List<RunRow>, alive: Instant? = now.minusSeconds(300), live: ProviderConfig = p, bootedAt: Instant = Instant.EPOCH) =
        assessSource(p, live, r, poll, failAfter = 3, pollerAliveAt = alive, now = now, bootedAt = bootedAt)

    @Test
    fun `one empty run is routine, three in a row is broken`() {
        assertEquals(HealthStatus.OK, assess(hourly, runs("...0..")).status)
        assertEquals(HealthStatus.DEGRADED, assess(hourly, runs("0.....")).status)
        assertEquals(HealthStatus.DEGRADED, assess(hourly, runs("00....")).status)
        val broken = assess(hourly, runs("000..."))
        assertEquals(HealthStatus.FAILING, broken.status)
        assertEquals(3, broken.badStreak)
        assertEquals(now.minusSeconds(600).minus(Duration.ofHours(3)).plusSeconds(60), broken.lastOk)
    }

    @Test
    fun `errors count like empty runs, and the reason is kept`() {
        val h = assess(hourly, runs("EE0."))
        assertEquals(HealthStatus.FAILING, h.status)
        assertEquals("HTTP 403", h.lastError)
    }

    @Test
    fun `a scheduled crawl is broken after two empty runs`() {
        assertEquals(HealthStatus.FAILING, assess(grocery, runs("00..", Duration.ofHours(8))).status)
        assertEquals(Duration.ofHours(8), expectedEvery(grocery, poll))
        assertEquals(poll, expectedEvery(hourly, poll))
    }

    @Test
    fun `a run cut short by a restart is skipped, one stuck since this boot is hung`() {
        // Started 4h ago, before this boot an hour ago: the restart cut it short, so it is not hung.
        val cut = listOf(RunRow(now.minus(Duration.ofHours(4)), null, 0, null)) + runs("...", newest = now.minus(Duration.ofHours(5)))
        val restarted = assess(hourly, cut, bootedAt = now.minus(Duration.ofHours(1)))
        assertNull(restarted.hungSince)
        assertTrue(restarted.status != HealthStatus.FAILING)
        val stuck = listOf(RunRow(now.minus(Duration.ofHours(4)), null, 0, null)) + runs("...", newest = now.minus(Duration.ofHours(5)))
        val h = assess(hourly, stuck, bootedAt = now.minus(Duration.ofHours(6)))
        assertEquals(HealthStatus.FAILING, h.status)
        assertEquals(now.minus(Duration.ofHours(4)), h.hungSince)
    }

    @Test
    fun `overdue only while the poller is alive, so a Mac asleep blames no source`() {
        val old = runs("...", newest = now.minus(Duration.ofHours(5)))
        assertEquals(HealthStatus.OVERDUE, assess(hourly, old).status)
        assertEquals(HealthStatus.OK, assess(hourly, old, alive = now.minus(Duration.ofHours(5))).status)
        assertEquals(HealthStatus.OK, assess(grocery, runs("..", newest = now.minus(Duration.ofHours(10)))).status, "8h schedule: 17h before overdue")
    }

    @Test
    fun `paused, off and never-run sources are not alerted`() {
        assertEquals(HealthStatus.PAUSED, assess(hourly, runs("000"), live = hourly.copy(enabled = false)).status)
        assertEquals(HealthStatus.OFF, assess(hourly.copy(enabled = false), runs("000")).status)
        assertEquals(HealthStatus.NEW, assess(hourly, emptyList()).status)
    }

    @Test
    fun `an alert goes out once per breakage, and once on recovery`() {
        fun h(id: String, s: HealthStatus) = SourceHealth(id, s, 3, 3, null, null, 0, null)
        val first = healthChanges(listOf(h("amazon", HealthStatus.FAILING), h("exito", HealthStatus.OK)), emptySet())
        assertEquals(listOf("amazon"), first.broke.map { it.id })
        assertEquals(setOf("amazon"), first.alerted)

        val again = healthChanges(listOf(h("amazon", HealthStatus.FAILING)), first.alerted)
        assertTrue(again.broke.isEmpty(), "still broken: no second alert")

        val back = healthChanges(listOf(h("amazon", HealthStatus.DEGRADED)), first.alerted)
        assertEquals(listOf("amazon"), back.recovered)
        assertTrue(back.alerted.isEmpty())

        val paused = healthChanges(listOf(h("amazon", HealthStatus.PAUSED)), first.alerted)
        assertTrue(paused.recovered.isEmpty() && paused.alerted.isEmpty(), "pausing it is not a recovery")
    }

    @Test
    fun `the alert line says why`() {
        val tr = { en: String, _: String -> en }
        val ago = { _: Instant -> "2h ago" }
        val empty = SourceHealth("fullhogar", HealthStatus.FAILING, 3, 3, Instant.EPOCH, null, 0, null)
        assertEquals("fullhogar: 3 runs in a row returned nothing (last good run 2h ago)", brokeLine(empty, tr, ago))
        val never = empty.copy(status = HealthStatus.OVERDUE, lastOk = null)
        assertEquals("fullhogar: not run on schedule (no good run on record)", brokeLine(never, tr, ago))
        assertNull(empty.hungSince)
    }

    @Test
    fun `a source that returns items while losing most requests is losing requests, not ok`() {
        assertEquals(HealthStatus.DEGRADED, assess(hourly, runs("L.....")).status)
        assertTrue(assess(hourly, runs("L.....")).lastLossy)
        assertEquals(HealthStatus.DEGRADED, assess(hourly, runs("LL....")).status)
        val h = assess(hourly, runs("LLL..."))
        assertEquals(HealthStatus.LOSSY, h.status)
        assertTrue(h.status.unhealthy, "alerted like a broken source")
        assertEquals(3, h.badStreak)
        assertEquals(4, h.lastFailedRequests)
        assertEquals(5, h.lastRequests)
        assertEquals("HTTP 429 ×4", h.lastFailureNote)
        assertEquals(now.minusSeconds(600).minus(Duration.ofHours(3)).plusSeconds(60), h.lastOk, "a lossy run is not a good one")
    }

    @Test
    fun `empty and lossy runs make one streak, which is lossy unless every run in it was empty`() {
        assertEquals(HealthStatus.LOSSY, assess(hourly, runs("L0L...")).status)
        assertEquals(HealthStatus.LOSSY, assess(hourly, runs("00L...")).status)
        assertEquals(HealthStatus.FAILING, assess(hourly, runs("000L..")).status)
    }

    @Test
    fun `a few failed requests are routine`() {
        assertEquals(HealthStatus.OK, assess(hourly, runs("llllll")).status)
        assertEquals(HealthStatus.OK, assess(hourly, runs(".LLL..")).status, "one clean run ends the streak")
    }

    @Test
    fun `runs from before request counting are judged by their items alone`() {
        val old = RunRow(now.minusSeconds(600), now.minusSeconds(540), 12, null)
        assertFalse(old.lossy(LOSSY_SHARE))
        assertEquals(HealthStatus.OK, assess(hourly, listOf(old)).status)
    }

    @Test
    fun `a scheduled crawl losing requests twice in a row is alerted`() {
        assertEquals(HealthStatus.LOSSY, assess(grocery, runs("LL..", Duration.ofHours(8))).status)
    }

    @Test
    fun `losing requests is alerted once and recovers like any breakage`() {
        val broke = healthChanges(listOf(assess(hourly, runs("LLL..."))), emptySet())
        assertEquals(listOf("fullhogar"), broke.broke.map { it.id })
        val again = healthChanges(listOf(assess(hourly, runs("LLLL.."))), broke.alerted)
        assertTrue(again.broke.isEmpty())
        val fixed = healthChanges(listOf(assess(hourly, runs(".LLL.."))), broke.alerted)
        assertEquals(listOf("fullhogar"), fixed.recovered)
    }

    @Test
    fun `the alert line says how many requests were lost and why`() {
        val tr = { en: String, _: String -> en }
        val ago = { _: Instant -> "3h ago" }
        assertEquals(
            "fullhogar: 3 runs in a row lost requests; the last lost 4 of 5 requests: HTTP 429 ×4 (last good run 3h ago)",
            brokeLine(assess(hourly, runs("LLL...")), tr, ago),
        )
        assertEquals(
            "fullhogar: the last lost 4 of 5 requests: HTTP 429 ×4 (last good run 3h ago)",
            brokeLine(assess(hourly, runs("L.....")), tr, ago),
        )
        val es = { _: String, sp: String -> sp }
        val spanish = brokeLine(assess(hourly, runs("LLL...")), es, ago)
        assertTrue(spanish.contains("3 corridas seguidas perdieron solicitudes; la última perdió 4 de 5 solicitudes: HTTP 429 ×4"), spanish)
    }

    @Test
    fun `a single bad run is not called a streak`() {
        val tr = { en: String, _: String -> en }
        val ago = { _: Instant -> "1h ago" }
        assertEquals("fullhogar: the last run returned nothing (last good run 1h ago)", brokeLine(assess(hourly, runs("0.....")), tr, ago))
        assertEquals("fullhogar: the last run failed: HTTP 403 (last good run 1h ago)", brokeLine(assess(hourly, runs("E.....")), tr, ago))
    }

    @Test
    fun `the reasons in a failure note are put in Spanish for a Spanish reader`() {
        val es = { _: String, sp: String -> sp }
        assertEquals(
            "omitidas por límite de solicitudes ×120, HTTP 429 ×60, tiempo agotado ×7",
            failureNote("skipped while rate-limited ×120, HTTP 429 ×60, timeout ×7", es),
        )
        val en = { e: String, _: String -> e }
        assertEquals("HTTP 429 ×4, DNS ×1", failureNote("HTTP 429 ×4, DNS ×1", en))
    }
}
