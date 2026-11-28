package com.luis.dealstracker.browser

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The worker's failure handling, against a fake browser: one bad browser must never stop the queue.
 * Timings are shrunk to milliseconds; the rules are the ones the Amazon profile runs with.
 */
class BrowserWorkerTest {

    class FakeSession(val id: Int) : BrowserSession {
        @Volatile var alive = true
        @Volatile var closed = false
        @Volatile var killed = false
        val killLatch = CountDownLatch(1)
        override fun healthy() = alive
        override fun close() { closed = true; alive = false }
        override fun kill() { killed = true; alive = false; killLatch.countDown() }
    }

    class FakeEngine : BrowserEngine<FakeSession> {
        val failNext = AtomicInteger(0)
        val sessions = CopyOnWriteArrayList<FakeSession>()
        override fun launch(): FakeSession {
            if (failNext.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) throw LaunchFailure("profile locked")
            return FakeSession(sessions.size + 1).also { sessions += it }
        }
    }

    private val fast = BrowserWorkerConfig(
        pauseMillis = 0, jitterMillis = 0,
        humanCooldownMillis = 60_000, humanProbeEveryMillis = 20, probeTimeoutMillis = 2_000, humanAlertGraceMillis = 0,
        launchTimeoutMillis = 2_000, closeTimeoutMillis = 1_000,
        launchBackoffMillis = 20, maxLaunchBackoffMillis = 40,
        alertAfterLaunchFailures = 3, alertAfterJobFailures = 3, unstableRestarts = 3,
        reminderMillis = 60_000, abandonAfterMillis = 300, watchdogEveryMillis = 20,
    )

    private val engine = FakeEngine()
    private val events = CopyOnWriteArrayList<BrowserEvent>()
    private val workers = mutableListOf<BrowserWorker<FakeSession>>()

    private fun worker(config: BrowserWorkerConfig = fast, start: Boolean = true, onIdle: ((FakeSession) -> Unit)? = null) =
        BrowserWorker(
            "test", engine, config,
            onEvent = { events += it },
            log = {},
            isSessionLost = { it.message == "gone" },
            onIdle = onIdle,
        ).also { workers += it; if (start) it.start() }

    @AfterTest
    fun stopAll() = workers.forEach { it.stop() }

    private fun <T> job(
        name: String = "job",
        priority: Priority = Priority.BATCH,
        key: String? = null,
        timeout: Long = 5_000,
        onHuman: OnHuman = OnHuman.REQUEUE,
        failFast: Boolean = false,
        run: (JobContext<FakeSession>) -> T,
    ) = Job(name, priority, key, timeout, onHuman, failFast, run = run)

    private fun <T> JobResultFuture<T>.await(): JobResult<T> = get(10, TimeUnit.SECONDS)

    private fun eventually(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < until) {
            if (cond()) return
            Thread.sleep(10)
        }
        throw AssertionError("timed out waiting for: $what")
    }

    @Test
    fun `one browser serves every job and stays open between them`() {
        val w = worker()
        repeat(5) { i -> assertEquals(JobResult.Done(i), w.submit(job { i }).await()) }
        assertEquals(1, engine.sessions.size)
        assertFalse(engine.sessions.single().closed)
    }

    @Test
    fun `a click goes ahead of batch work that was queued first`() {
        val w = worker(start = false)
        val order = CopyOnWriteArrayList<String>()
        val a = w.submit(job { order += "batch-a" })
        val b = w.submit(job { order += "batch-b" })
        val c = w.submit(job(priority = Priority.INTERACTIVE) { order += "click" })
        w.start()
        listOf(a, b, c).forEach { it.await() }
        assertEquals(listOf("click", "batch-a", "batch-b"), order)
    }

    @Test
    fun `the same key is queued once, and a more urgent ask moves it up`() {
        val w = worker(start = false)
        val order = CopyOnWriteArrayList<String>()
        w.submit(job { order += "other" })
        val first = w.submit(job(key = "row-1") { order += "row-1" })
        val again = w.submit(job(priority = Priority.INTERACTIVE, key = "row-1") { order += "row-1 twice" })
        assertSame(first, again)
        assertEquals(2, w.queuedCount())
        w.start()
        first.await()
        eventually("both ran") { order.size == 2 }
        assertEquals(listOf("row-1", "other"), order)
    }

    @Test
    fun `a running job is not queued again when the same key is asked for`() {
        val w = worker()
        val release = CountDownLatch(1)
        val runs = AtomicInteger()
        val first = w.submit(job<Any>(key = "row-1") { runs.incrementAndGet(); release.await(5, TimeUnit.SECONDS) })
        eventually("first running") { runs.get() == 1 }
        val again = w.submit(job<Any>(priority = Priority.INTERACTIVE, key = "row-1") { runs.incrementAndGet() })
        assertSame(first, again)
        release.countDown()
        first.await()
        Thread.sleep(100)
        assertEquals(1, runs.get())
    }

    @Test
    fun `a browser that dies mid-job is replaced and the job runs again`() {
        val w = worker()
        val tries = AtomicInteger()
        val r = w.submit(job { if (tries.incrementAndGet() == 1) throw RuntimeException("gone"); "read" }).await()
        assertEquals(JobResult.Done("read"), r)
        assertEquals(2, engine.sessions.size)
        assertTrue(engine.sessions.first().closed)
    }

    @Test
    fun `a job that loses its browser twice fails instead of looping`() {
        val w = worker()
        val r = w.submit(job<String> { throw RuntimeException("gone") }).await()
        assertIs<JobResult.Failed>(r)
        // The queue carries on in a fresh browser.
        assertEquals(JobResult.Done(1), w.submit(job { 1 }).await())
    }

    @Test
    fun `a failure the browser survives keeps the browser`() {
        val w = worker()
        val r = w.submit(job<Int> { throw IllegalStateException("bad row") }).await()
        assertIs<JobResult.Failed>(r)
        assertEquals(JobResult.Done(2), w.submit(job { 2 }).await())
        assertEquals(1, engine.sessions.size)
    }

    @Test
    fun `a browser that stopped answering after an error is replaced even without a known message`() {
        val w = worker()
        val r = w.submit(job<Int> { it.session.alive = false; throw IllegalStateException("odd") }).await()
        assertIs<JobResult.Failed>(r) // retried once, same failure both times
        assertEquals(JobResult.Done(3), w.submit(job { 3 }).await())
        assertTrue(engine.sessions.size >= 2)
    }

    @Test
    fun `a hung job is stopped by killing its browser, and the next job gets a fresh one`() {
        val w = worker()
        val r = w.submit(job<Int>(timeout = 100) { ctx ->
            // Blocks the way a driver call does, until its browser dies under it.
            ctx.session.killLatch.await(10, TimeUnit.SECONDS)
            throw RuntimeException("Target closed")
        }).await()
        assertIs<JobResult.Failed>(r)
        assertIs<JobTimeout>((r as JobResult.Failed).error)
        assertTrue(engine.sessions.first().killed)
        assertEquals(JobResult.Done(4), w.submit(job { 4 }).await())
        assertEquals(2, engine.sessions.size)
    }

    @Test
    fun `a job the kill does not free is abandoned and a new worker thread carries on`() {
        val w = worker()
        val r = w.submit(job<Int>(timeout = 50) { Thread.sleep(30_000); 0 }).await()
        assertIs<JobResult.Failed>(r)
        assertEquals(JobResult.Done(5), w.submit(job { 5 }).await())
        eventually("stuck alert") { events.any { it.kind == IncidentKind.STUCK && !it.recovered } }
        eventually("stuck recovery") { events.any { it.kind == IncidentKind.STUCK && it.recovered } }
    }

    @Test
    fun `a launch that freezes is reported by the step it froze on`() {
        // The first launch blocks where macOS would hold it on an access prompt, and abort() does not free it.
        val frozen = object : BrowserEngine<FakeSession> {
            @Volatile var step: String? = null
            val launches = AtomicInteger()
            override fun launchStep() = step
            override fun launch(): FakeSession {
                if (launches.incrementAndGet() == 1) {
                    step = LaunchStep.PROFILE
                    Thread.sleep(30_000)
                }
                step = null
                return FakeSession(launches.get())
            }
        }
        val w = BrowserWorker(
            "test", frozen, fast.copy(launchTimeoutMillis = 50),
            onEvent = { events += it }, log = {}, isSessionLost = { false },
        ).also { workers += it; it.start() }
        assertEquals(JobResult.Done(1), w.submit(job { 1 }).await())
        eventually("stuck alert") { events.any { it.kind == IncidentKind.STUCK && !it.recovered } }
        val alert = events.first { it.kind == IncidentKind.STUCK && !it.recovered }.detail
        assertTrue(alert.contains("starting the browser: ${LaunchStep.PROFILE}"), alert)
    }

    @Test
    fun `a browser that will not start is retried, a click hears so at once, and recovery is announced`() {
        engine.failNext.set(4)
        val w = worker()
        eventually("down") { w.status().state == WorkerState.DOWN }
        val click = w.submit(job(priority = Priority.INTERACTIVE, failFast = true) { "x" }).get(1, TimeUnit.SECONDS)
        assertIs<JobResult.Unavailable>(click)
        val batch = w.submit(job { "queued through the outage" })
        assertEquals(JobResult.Done("queued through the outage"), batch.await())
        eventually("alert and recovery") {
            events.any { it.kind == IncidentKind.LAUNCH && !it.recovered } &&
                events.any { it.kind == IncidentKind.LAUNCH && it.recovered }
        }
        // Announced once, not once per failed attempt.
        assertEquals(1, events.count { it.kind == IncidentKind.LAUNCH && !it.recovered })
    }

    @Test
    fun `a page that needs a person pauses the queue, and the job runs again once it clears`() {
        val w = worker()
        val cleared = AtomicBoolean(false)
        val tries = AtomicInteger()
        val r = w.submit(job { ctx ->
            if (tries.incrementAndGet() == 1) ctx.humanNeeded("bot check", "click the button") { cleared.get() }
            "after"
        })
        eventually("paused") { w.status().state == WorkerState.NEEDS_HUMAN }
        eventually("alerted") { events.any { it.kind == IncidentKind.HUMAN && !it.recovered } }
        assertIs<JobResult.Unavailable>(w.submit(job(failFast = true) { 0 }).get(1, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertFalse(r.isDone)
        cleared.set(true)
        assertEquals(JobResult.Done("after"), r.await())
        eventually("recovered") { events.any { it.kind == IncidentKind.HUMAN && it.recovered } }
        assertEquals(1, engine.sessions.size)
    }

    @Test
    fun `a pause that clears by itself within the grace period is never announced`() {
        val w = worker(fast.copy(humanAlertGraceMillis = 5_000))
        val cleared = AtomicBoolean(false)
        val tries = AtomicInteger()
        val r = w.submit(job { ctx ->
            if (tries.incrementAndGet() == 1) ctx.humanNeeded("cookie missing", "set it") { cleared.get() }
            "ok"
        })
        eventually("paused") { w.status().state == WorkerState.NEEDS_HUMAN }
        cleared.set(true)
        assertEquals(JobResult.Done("ok"), r.await())
        Thread.sleep(100)
        assertTrue(events.none { it.kind == IncidentKind.HUMAN })
    }

    @Test
    fun `a pause that outlasts the grace period is announced`() {
        val w = worker(fast.copy(humanAlertGraceMillis = 100))
        w.submit(job { ctx -> ctx.humanNeeded("bot check", "click") { false } })
        eventually("announced") { events.any { it.kind == IncidentKind.HUMAN && !it.recovered } }
    }

    @Test
    fun `a waiting caller hears that a person is needed instead of waiting`() {
        val w = worker()
        val r = w.submit(job<String>(onHuman = OnHuman.FAIL) { it.humanNeeded("bot check", "click") { false } }).await()
        assertEquals(JobResult.NeedsHuman("bot check"), r)
    }

    @Test
    fun `nobody clearing the page does not stall the queue forever`() {
        val w = worker(fast.copy(humanCooldownMillis = 150))
        val tries = AtomicInteger()
        val r = w.submit(job { ctx ->
            if (tries.incrementAndGet() == 1) ctx.humanNeeded("bot check", "click") { false }
            "tried again"
        }).await()
        assertEquals(JobResult.Done("tried again"), r)
    }

    @Test
    fun `a flagged page lets the job finish and pauses after it`() {
        val w = worker()
        val r = w.submit(job { ctx -> ctx.flagHuman("sibling walled", "click") { false }; "kept" }).await()
        assertEquals(JobResult.Done("kept"), r)
        eventually("paused") { w.status().state == WorkerState.NEEDS_HUMAN }
    }

    @Test
    fun `jobs failing in a row raise one alert and a success clears it`() {
        val w = worker()
        repeat(4) { w.submit(job<Int> { throw IllegalStateException("db down") }).await() }
        eventually("alert") { events.any { it.kind == IncidentKind.JOBS && !it.recovered } }
        assertEquals(1, events.count { it.kind == IncidentKind.JOBS && !it.recovered })
        w.submit(job { 1 }).await()
        eventually("recovered") { events.any { it.kind == IncidentKind.JOBS && it.recovered } }
    }

    @Test
    fun `an Error inside a job fails that job, not the worker`() {
        val w = worker()
        assertIs<JobResult.Failed>(w.submit(job<Int> { throw AssertionError("boom") }).await())
        assertEquals(JobResult.Done(6), w.submit(job { 6 }).await())
    }

    @Test
    fun `repeated crashes raise the unstable alert`() {
        val w = worker(fast.copy(unstableRestarts = 3))
        repeat(2) { w.submit(job<Int> { throw RuntimeException("gone") }).await() }
        eventually("unstable") { events.any { it.kind == IncidentKind.UNSTABLE && !it.recovered } }
    }

    @Test
    fun `a long-lived browser is recycled between jobs`() {
        val w = worker(fast.copy(recycleAfterMillis = 50))
        w.submit(job { 1 }).await()
        Thread.sleep(120)
        w.submit(job { 2 }).await()
        assertTrue(engine.sessions.size >= 2)
        assertTrue(engine.sessions.first().closed)
    }

    @Test
    fun `a full queue turns batch work away`() {
        val w = worker(fast.copy(maxQueue = 2), start = false)
        w.submit(job { 1 })
        w.submit(job { 2 })
        assertIs<JobResult.Unavailable>(w.submit(job { 3 }).get(1, TimeUnit.SECONDS))
        // A click still gets in.
        assertFalse(w.submit(job(priority = Priority.INTERACTIVE) { 4 }).isDone)
    }

    @Test
    fun `a caller that gave up is skipped`() {
        val w = worker(start = false)
        val ran = AtomicBoolean(false)
        w.submit(job { ran.set(true) }).cancel(false)
        w.start()
        w.submit(job { 1 }).await()
        assertFalse(ran.get())
    }

    @Test
    fun `pausing closes the browser and resuming opens a new one`() {
        val w = worker()
        w.submit(job { 1 }).await()
        w.pause(5)
        eventually("closed") { engine.sessions.first().closed }
        assertIs<JobResult.Unavailable>(w.submit(job(failFast = true) { 0 }).get(1, TimeUnit.SECONDS))
        val queued = w.submit(job { "after resume" })
        Thread.sleep(50)
        assertFalse(queued.isDone)
        w.resume()
        assertEquals(JobResult.Done("after resume"), queued.await())
        assertEquals(2, engine.sessions.size)
    }

    @Test
    fun `stopping closes the browser and turns queued work away`() {
        val w = worker()
        w.submit(job { 1 }).await()
        w.pause(5)
        val queued = w.submit(job { 2 })
        w.stop()
        assertIs<JobResult.Unavailable>(queued.await())
        assertIs<JobResult.Unavailable>(w.submit(job { 3 }).await())
        eventually("closed") { engine.sessions.all { it.closed } }
    }

    @Test
    fun `alerts are delivered even when the sender throws`() {
        val w = BrowserWorker("test", engine, fast, onEvent = { throw RuntimeException("discord down") }, log = {})
            .also { workers += it; it.start() }
        repeat(4) { w.submit(job<Int> { throw IllegalStateException("x") }).await() }
        assertEquals(JobResult.Done(7), w.submit(job { 7 }).await())
    }

    // ---------------------------------------------------------------- the idle page

    @Test
    fun `an idle browser is shown the idle page once, and again after the next piece of work`() {
        val shown = CopyOnWriteArrayList<Int>()
        val w = worker(fast.copy(idleAfterMillis = 50), onIdle = { shown += it.id })
        eventually("the idle page after launch") { shown.size == 1 }
        Thread.sleep(200)
        assertEquals(1, shown.size, "shown once, not on every idle tick")
        w.submit(job { 1 }).await()
        eventually("the idle page after the job") { shown.size == 2 }
    }

    @Test
    fun `a batch does not flicker to the idle page between its jobs`() {
        val shown = AtomicInteger()
        val w = worker(fast.copy(idleAfterMillis = 300), start = false, onIdle = { shown.incrementAndGet() })
        val all = (1..5).map { i -> w.submit(job { Thread.sleep(20); i }) }
        w.start()
        all.forEach { it.await() }
        assertEquals(0, shown.get(), "the queue was never empty for the idle delay")
        eventually("the idle page once the batch is done") { shown.get() == 1 }
    }

    @Test
    fun `an idle page that fails to load costs nothing`() {
        val w = worker(fast.copy(idleAfterMillis = 10), onIdle = { throw IllegalStateException("connection refused") })
        Thread.sleep(150)
        assertEquals(JobResult.Done(3), w.submit(job { 3 }).await())
        assertEquals(1, engine.sessions.size, "the same browser carries on")
    }

    @Test
    fun `a window closed while idle is replaced straight away`() {
        val first = AtomicBoolean(true)
        worker(fast.copy(idleAfterMillis = 10), onIdle = { if (first.getAndSet(false)) throw RuntimeException("gone") })
        eventually("a fresh browser") { engine.sessions.size == 2 }
        assertTrue(engine.sessions.first().closed || engine.sessions.first().killed)
    }

    @Test
    fun `the status keeps the latest jobs, newest first, with how each ended`() {
        val w = worker(fast.copy(recentJobs = 3))
        w.submit(job(name = "a") { 1 }).await()
        w.submit(job<Int>(name = "b") { throw IllegalStateException("parse error\nstack") }).await()
        w.submit(job(name = "c") { 1 }).await()
        w.submit(job(name = "d") { 1 }).await()
        val recent = w.status().recent
        assertEquals(listOf("d", "c", "b"), recent.map { it.job })
        val b = recent.last()
        assertEquals(JobOutcome.FAILED, b.outcome)
        assertEquals("parse error", b.detail)
    }
}

private typealias JobResultFuture<T> = java.util.concurrent.CompletableFuture<JobResult<T>>
