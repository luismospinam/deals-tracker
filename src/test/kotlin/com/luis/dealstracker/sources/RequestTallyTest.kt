package com.luis.dealstracker.sources

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How a run's requests are counted, and how a store that rate-limits is treated: its `Retry-After` is
 * honoured once, and a store still refusing after that is left alone for the rest of the run.
 *
 * Against a local server standing in for the store, so the real request path is used.
 */
class RequestTallyTest {

    private val hits = ConcurrentHashMap<String, AtomicInteger>()
    private var limitedUntilHit = Int.MAX_VALUE
    private var retryAfter = "0"

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        fun route(path: String, answer: (Int) -> Pair<Int, String?>) = createContext(path) { ex ->
            val n = hits.computeIfAbsent(path) { AtomicInteger() }.incrementAndGet()
            val (status, after) = answer(n)
            after?.let { ex.responseHeaders.add("Retry-After", it) }
            val body = "{}".toByteArray()
            ex.sendResponseHeaders(status, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        route("/ok") { 200 to null }
        route("/missing") { 404 to null }
        route("/forbidden") { 403 to null }
        // 429 until hit number [limitedUntilHit], then fine.
        route("/limited") { n -> if (n < limitedUntilHit) 429 to retryAfter else 200 to null }
        route("/other") { 200 to null }
        // Like VTEX Intelligent Search: 406 on every answer, good body included.
        route("/search") { 406 to null }
        // Like Amazon's refusal of a plain request: 503, read through the browser afterwards.
        route("/unavailable") { 503 to null }
        start()
    }

    @AfterTest
    fun stop() = server.stop(0)

    private val base get() = "http://127.0.0.1:${server.address.port}"
    private fun hitsOn(path: String) = hits[path]?.get() ?: 0

    private fun http(maxRetryAfterMillis: Long = 5_000) =
        PoliteHttp("test", perHostDelayMillis = 1, maxRetryAfterMillis = maxRetryAfterMillis)

    private fun <T> tallied(block: suspend () -> T): Pair<T, RequestCounts> = runBlocking {
        val tally = RequestTally()
        val out = withContext(tally) { block() }
        out to tally.counts()
    }

    @Test
    fun `answers count as fine, refusals as failed, with the reasons added up`() {
        val h = http()
        val (_, counts) = tallied {
            h.get("$base/ok")
            h.get("$base/missing")
            h.get("$base/forbidden")
            h.get("$base/forbidden")
        }
        assertEquals(RequestCounts(4, 2, mapOf("HTTP 403" to 2)), counts)
        assertEquals("HTTP 403 ×2", counts.note())
    }

    @Test
    fun `a status the endpoint answers when it has worked is not counted as failed`() {
        val h = http()
        val (results, counts) = tallied {
            listOf(
                h.get("$base/search", fineStatuses = com.luis.dealstracker.sources.vtex.INTELLIGENT_SEARCH_OK),
                h.get("$base/search", fineStatuses = com.luis.dealstracker.sources.vtex.INTELLIGENT_SEARCH_OK),
                h.get("$base/search"),
            )
        }
        assertEquals(RequestCounts(3, 1, mapOf("HTTP 406" to 1)), counts, "undeclared, the same 406 still counts")
        assertEquals("{}", results.first().body, "the body still comes back; only the count changes")
        assertFalse(results.first().ok)
    }

    @Test
    fun `a refused request whose page was then read another way is taken back off the failures`() {
        val h = http()
        val (_, counts) = tallied {
            val refused = h.get("$base/unavailable")
            h.get("$base/unavailable")
            // The adapter read the first page through the browser: it passes back the reason counted.
            kotlinx.coroutines.currentCoroutineContext()[RequestTally]!!.recovered(tallyReason(refused)!!)
        }
        assertEquals(RequestCounts(2, 1, mapOf("HTTP 503" to 1)), counts, "the second, not recovered, still counts")
    }

    @Test
    fun `taking back a failure that was not counted changes nothing`() {
        val tally = RequestTally()
        tally.failed("HTTP 503")
        tally.recovered("timeout")
        assertEquals(RequestCounts(1, 1, mapOf("HTTP 503" to 1)), tally.counts())
        tally.recovered("HTTP 503")
        tally.recovered("HTTP 503")
        assertEquals(RequestCounts(1, 0), tally.counts())
    }

    @Test
    fun `the reason a result is counted failed`() {
        assertNull(tallyReason(PoliteHttp.Result("x", 200, false)))
        assertNull(tallyReason(PoliteHttp.Result(null, 404, false)))
        assertNull(tallyReason(PoliteHttp.Result("x", 406, false), fineStatuses = setOf(406)))
        assertEquals("HTTP 503", tallyReason(PoliteHttp.Result(null, 503, false)))
        assertEquals("skipped while rate-limited", tallyReason(PoliteHttp.Result(null, 429, false, refused = true)))
    }

    @Test
    fun `a 429 with Retry-After is retried after the wait it asks for`() {
        limitedUntilHit = 2
        val h = http()
        val (result, counts) = tallied { h.get("$base/limited") }
        assertTrue(result.ok)
        assertEquals(2, hitsOn("/limited"))
        assertEquals(RequestCounts(1, 0), counts)
    }

    @Test
    fun `still refused after waiting as asked, the host is left alone for the rest of the run`() {
        val h = http()
        val (results, counts) = tallied { listOf(h.get("$base/limited"), h.get("$base/other"), h.get("$base/other")) }
        // Asked once, waited as told, asked once more: then nothing else is sent to that host.
        assertEquals(2, hitsOn("/limited"))
        assertEquals(0, hitsOn("/other"))
        assertEquals(listOf(429, 429, 429), results.map { it.status })
        assertEquals(listOf(false, true, true), results.map { it.refused })
        assertEquals(RequestCounts(3, 3, mapOf("HTTP 429" to 1, "skipped while rate-limited" to 2)), counts)
    }

    @Test
    fun `a Retry-After longer than the app will wait is given up on at once`() {
        retryAfter = "600"
        val h = http(maxRetryAfterMillis = 1_000)
        val started = System.currentTimeMillis()
        val (result, _) = tallied { h.get("$base/limited") }
        assertEquals(429, result.status)
        assertEquals(1, hitsOn("/limited"))
        assertTrue(System.currentTimeMillis() - started < 5_000, "did not wait out the 600s")
    }

    @Test
    fun `a host is asked again once its wait is over`() {
        var now = 1_000_000L
        val h = PoliteHttp("test", perHostDelayMillis = 1, maxRetryAfterMillis = 5_000, clock = { now })
        runBlocking { h.get("$base/limited") }
        assertEquals(2, hitsOn("/limited"))
        runBlocking { h.get("$base/other") }
        assertEquals(0, hitsOn("/other"), "still being left alone")
        now += 61_000
        assertTrue(runBlocking { h.get("$base/other") }.ok)
        assertEquals(1, hitsOn("/other"))
    }

    @Test
    fun `requests outside a run are not counted and do not fail`() {
        assertTrue(runBlocking { http().get("$base/ok") }.ok)
    }

    @Test
    fun `Retry-After reads seconds and HTTP dates`() {
        val now = java.time.Instant.parse("2026-11-23T15:00:00Z").toEpochMilli()
        assertEquals(60_000, parseRetryAfter("60", now))
        assertEquals(0, parseRetryAfter("0", now))
        assertEquals(30_000, parseRetryAfter("Mon, 23 Nov 2026 15:00:30 GMT", now))
        assertEquals(0, parseRetryAfter("Mon, 23 Nov 2026 14:00:00 GMT", now), "a date in the past is no wait")
        assertNull(parseRetryAfter(null, now))
        assertNull(parseRetryAfter("soon", now))
        assertNull(parseRetryAfter("-5", now))
    }

    @Test
    fun `which answers are failures`() {
        assertFalse(isFailedStatus(200))
        assertFalse(isFailedStatus(206))
        assertFalse(isFailedStatus(301))
        assertFalse(isFailedStatus(404))
        assertTrue(isFailedStatus(403))
        assertTrue(isFailedStatus(429))
        assertTrue(isFailedStatus(503))
    }

    @Test
    fun `the note lists the commonest reasons first, at most three`() {
        val c = RequestCounts(20, 9, mapOf("timeout" to 1, "HTTP 429" to 5, "HTTP 503" to 2, "DNS" to 1))
        assertEquals("HTTP 429 ×5, HTTP 503 ×2, DNS ×1", c.note())
        assertNull(RequestCounts(3, 0).note())
    }
}
