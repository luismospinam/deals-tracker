package com.luis.dealstracker.browser

import java.util.TreeSet
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * One long-lived browser, one queue, one pace.
 *
 * ## Why this exists
 *
 * Every job that needed the Amazon profile used to launch its own Chrome, work through a batch and close it
 * again: the hourly shipping check, the 20-minute page recheck, the Verify button and the Amazon fetcher's
 * fallback. Chrome lets one process hold a profile at a time, so whenever two of them started together the
 * second failed or skipped (6 of 52 launches on 2026-11-18), and every batch paid ~8s of startup and put a
 * new window in front of the operator. Here a single worker owns the browser and keeps it open; callers
 * submit [Job]s instead of launching anything.
 *
 * ## Self-contained on purpose
 *
 * Nothing in this package knows about deals, Amazon or the database. A caller hands in a [BrowserEngine]
 * (how to start a browser) and jobs (what to do in it), and gets [JobResult]s and [BrowserEvent]s back. That
 * keeps the door open to running it as its own service later: the queue, the pacing, the failure handling
 * and the alerting would move as they are.
 *
 * ## Failure handling — one bad browser must not stop the checks
 *
 * | what goes wrong | what the worker does |
 * |---|---|
 * | the browser will not start (profile locked, Chrome missing, crash on boot) | retries with backoff (30s doubling to 15 min); queued work waits; interactive jobs get [JobResult.Unavailable] at once; [IncidentKind.LAUNCH] after 3 failures |
 * | the browser dies mid-job (crash, window closed, driver gone) | drops the session, starts a fresh one, retries the job once |
 * | a job hangs past its timeout | the watchdog kills the browser's processes, which unblocks the call; the job fails, the next one gets a fresh browser |
 * | the kill does not unblock it | the frozen thread is abandoned and a new worker thread takes over; [IncidentKind.STUCK] |
 * | the site wants a person (a bot check, a setting only a human may change) | the queue pauses, the window stays on that page, a probe checks every 5s and resumes by itself once it clears, or tries again after an hour; [IncidentKind.HUMAN] once it has lasted a minute |
 * | crashes keep happening | [IncidentKind.UNSTABLE] after 4 restarts in an hour |
 * | jobs fail while the browser is fine (a bug, the database) | the session is kept; [IncidentKind.JOBS] after 5 in a row |
 * | the browser has been up a long time | recycled between jobs every 12h, so a growing cache or memory leak never builds up |
 *
 * Each incident is announced once, reminded every 2h while it lasts, and followed by a "running again"
 * event when it clears. Events are delivered on their own thread, so a slow webhook never holds up a check.
 *
 * ## Threads
 *
 * Browser drivers are generally not thread-safe, so only the worker thread ever touches a session. The
 * watchdog thread never calls into the driver: [BrowserSession.kill] works on operating-system processes.
 */
class BrowserWorker<S : BrowserSession>(
    val name: String,
    private val engine: BrowserEngine<S>,
    private val config: BrowserWorkerConfig = BrowserWorkerConfig(),
    private val onEvent: (BrowserEvent) -> Unit = {},
    private val log: (String) -> Unit = ::println,
    /** Whether an exception means the browser itself is gone, so the job should get a fresh one. */
    private val isSessionLost: (Throwable) -> Boolean = { false },
    /**
     * What to put in the window once the queue has been empty for [BrowserWorkerConfig.idleAfterMillis], so a
     * person glancing at it sees the browser is waiting for work rather than a blank or stale page. Runs on the
     * worker thread under the same timeout as a probe; a failure is logged and otherwise ignored.
     */
    private val onIdle: ((S) -> Unit)? = null,
    /** Monotonic milliseconds. `nanoTime` does not advance while the Mac sleeps, so a nap is not a hang. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    random: Random = Random.Default,
) {
    private val lock = Object()
    private val queue = TreeSet<Entry<S, *>>(compareBy<Entry<S, *>>({ it.priority.ordinal }, { it.seq }))
    private val byKey = HashMap<String, Entry<S, *>>()
    private var seq = 0L

    private var session: S? = null
    private var sessionStartedAt = 0L
    private var state = WorkerState.STARTING
    private var stateReason: String? = null
    private var human: HumanState<S>? = null
    private var launchFailures = 0
    private var nextLaunchAt = 0L
    private var lastError: String? = null
    private val losses = ArrayDeque<Long>()
    private var consecutiveFailures = 0
    private var pausedUntil = 0L
    private var launches = 0
    private var completed = 0L
    private var failed = 0L
    private var idleSince = 0L
    private var idleShown = false
    private val recent = ArrayDeque<JobRecord>()

    @Volatile private var running: Op? = null
    @Volatile private var stopped = false
    private var generation = 0
    private var thread: Thread? = null
    private var watchdog: Thread? = null

    private val incidents = IncidentLog(config.reminderMillis, clock)
    private val pacer = Pacer(config.pauseMillis, config.jitterMillis, clock, random)
    private val events = Executors.newSingleThreadExecutor { r -> Thread(r, "$name-events").apply { isDaemon = true } }

    /** Starts the worker and its watchdog. The browser is opened straight away and kept open. */
    fun start() {
        synchronized(lock) {
            if (thread != null || stopped) return
            startThread()
        }
        watchdog = Thread({ watch() }, "$name-watchdog").apply { isDaemon = true; start() }
    }

    /**
     * Queues [job] and returns its eventual result. Never throws, never blocks.
     *
     * A job with a [Job.key] already queued is not queued twice: the caller gets the queued one's result,
     * and it moves up if the new request is more urgent.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T> submit(job: Job<S, T>): CompletableFuture<JobResult<T>> = synchronized(lock) {
        if (stopped) return CompletableFuture.completedFuture(JobResult.Unavailable("the browser worker is stopped"))
        job.key?.let { byKey[it] }?.let { existing ->
            // Only a waiting entry moves; one already running must not be put back in the queue.
            if (job.priority < existing.priority && queue.remove(existing)) {
                existing.priority = job.priority
                queue.add(existing)
            }
            return existing.future as CompletableFuture<JobResult<T>>
        }
        if (job.failFastWhenUnavailable) {
            unavailableReason()?.let { return CompletableFuture.completedFuture(JobResult.Unavailable(it)) }
        }
        if (job.priority == Priority.BATCH && queue.size >= config.maxQueue) {
            return CompletableFuture.completedFuture(JobResult.Unavailable("the queue is full (${config.maxQueue})"))
        }
        val entry = Entry(job, job.priority, seq++, CompletableFuture<JobResult<T>>())
        queue.add(entry)
        job.key?.let { byKey[it] = entry }
        lock.notifyAll()
        entry.future
    }

    /** Whether a job with this key is waiting or running. */
    fun isQueued(key: String): Boolean = synchronized(lock) { key in byKey }

    fun queuedCount(): Int = synchronized(lock) { queue.size }

    /** Closes the browser and holds every job until [resume] or [minutes] pass, so a person can use the profile. */
    fun pause(minutes: Long) {
        synchronized(lock) {
            pausedUntil = clock() + minutes.coerceAtLeast(1) * 60_000
            setState(WorkerState.PAUSED, "paused by the operator for $minutes min")
            failFastQueued("browser checks are paused by the operator")
            lock.notifyAll()
        }
    }

    fun resume() {
        synchronized(lock) {
            pausedUntil = 0
            lock.notifyAll()
        }
    }

    fun status(): BrowserStatus = synchronized(lock) { statusUnlocked() }

    /** Stops taking work, fails what is queued and closes the browser. */
    fun stop() {
        val t: Thread?
        synchronized(lock) {
            if (stopped) return
            stopped = true
            setState(WorkerState.STOPPED, null)
            queue.toList().forEach { complete(it, JobResult.Unavailable("the browser worker stopped")) }
            queue.clear()
            byKey.clear()
            t = thread
            lock.notifyAll()
        }
        t?.join(config.closeTimeoutMillis + 5_000)
        if (t?.isAlive == true) synchronized(lock) { session }?.let { runCatching { it.kill() } }
        events.shutdown()
    }

    // ---------------------------------------------------------------- the worker thread

    private fun startThread() {
        val gen = generation
        thread = Thread({ loop(gen) }, "$name-worker-$gen").apply { isDaemon = true; start() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun loop(gen: Int) {
        while (true) {
            val action = try {
                synchronized(lock) { if (stopped || gen != generation) null else nextAction() }
            } catch (t: Throwable) {
                log("[$name] worker error: ${t.message}")
                Action.Idle
            } ?: break
            try {
                when (action) {
                    Action.Idle -> {}
                    Action.Launch -> launch(gen)
                    is Action.Close -> closeSession(action.session as S, action.why, gen)
                    is Action.Probe -> probe(action.state as HumanState<S>, gen)
                    is Action.Run -> run(action.entry as Entry<S, Any?>, gen)
                    is Action.ShowIdle -> showIdle(action.session as S, gen)
                }
            } catch (t: Throwable) {
                // Nothing is allowed to end this loop but stop() or abandonment: an unexpected error costs one
                // step, not the worker. The pause keeps a persistent fault from spinning.
                log("[$name] worker step failed: ${t.message}")
                runCatching { Thread.sleep(1_000) }
            }
        }
        val leftover = synchronized(lock) { if (gen == generation) session.also { session = null } else null }
        leftover?.let { closeQuietly(it) }
    }

    /** Decides the next step, under the lock. Waiting happens here so a submit wakes it immediately. */
    private fun nextAction(): Action {
        val now = clock()
        if (pausedUntil > now) {
            session?.let { s -> session = null; return Action.Close(s, "paused by the operator") }
            lock.wait((pausedUntil - now).coerceIn(1, 1_000))
            return Action.Idle
        }
        if (state == WorkerState.PAUSED) {
            pausedUntil = 0
            setState(WorkerState.STARTING, null)
            log("[$name] resumed")
        }
        val s = session
        if (s == null) {
            if (now < nextLaunchAt) {
                lock.wait((nextLaunchAt - now).coerceIn(1, 1_000))
                return Action.Idle
            }
            return Action.Launch
        }
        human?.let { h ->
            announceHumanIfDue(h, now)
            if (now >= h.until) {
                log("[$name] nobody cleared \"${h.ask.reason}\" in ${config.humanCooldownMillis / 60_000} min — trying again")
                human = null
                setState(WorkerState.READY, null)
            } else if (now >= h.nextProbe) {
                return Action.Probe(h)
            } else {
                lock.wait((h.nextProbe - now).coerceIn(1, 1_000))
                return Action.Idle
            }
        }
        if (now - sessionStartedAt >= config.recycleAfterMillis) {
            session = null
            return Action.Close(s, "recycling after ${config.recycleAfterMillis / 3_600_000}h")
        }
        while (true) {
            val e = queue.pollFirst() ?: break
            // A caller that gave up and cancelled is not worth a page load.
            if (e.future.isDone) {
                e.job.key?.let { k -> if (byKey[k] === e) byKey.remove(k) }
                continue
            }
            idleSince = 0
            idleShown = false
            return Action.Run(e)
        }
        if (onIdle != null && !idleShown) {
            if (idleSince == 0L) idleSince = now
            val due = idleSince + config.idleAfterMillis
            if (now >= due) {
                idleShown = true
                return Action.ShowIdle(s)
            }
            lock.wait((due - now).coerceIn(1, 1_000))
            return Action.Idle
        }
        lock.wait(1_000)
        return Action.Idle
    }

    private fun launch(gen: Int) {
        val op = beginOp("starting the browser", config.launchTimeoutMillis, null, null, gen)
        val result = runCatching { engine.launch() }
        endOp(op)
        synchronized(lock) {
            if (gen != generation || stopped) {
                result.getOrNull()?.let { runCatching { it.kill() } }
                return
            }
            val now = clock()
            result.onSuccess { s ->
                session = s
                sessionStartedAt = now
                idleSince = 0
                idleShown = false
                launches++
                launchFailures = 0
                setState(if (human != null) WorkerState.NEEDS_HUMAN else WorkerState.READY, human?.ask?.reason)
                log("[$name] browser open")
                resolve(IncidentKind.LAUNCH)
            }.onFailure { e ->
                launchFailures++
                lastError = e.message ?: e.javaClass.simpleName
                val wait = backoff(launchFailures)
                nextLaunchAt = now + wait
                setState(WorkerState.DOWN, "could not start the browser: $lastError")
                log("[$name] could not start the browser (attempt $launchFailures): $lastError — retrying in ${wait / 1000}s")
                failFastQueued(stateReason!!)
                if (launchFailures >= config.alertAfterLaunchFailures) {
                    raise(IncidentKind.LAUNCH, "$launchFailures attempts failed. Last error: $lastError")
                }
            }
        }
    }

    private fun probe(h: HumanState<S>, gen: Int) {
        val s = synchronized(lock) { session } ?: return
        val op = beginOp("waiting for a person", config.probeTimeoutMillis, null, s, gen)
        val outcome = runCatching { h.ask.cleared(s) }
        endOp(op)
        val lost = outcome.exceptionOrNull()?.let { op.killed || isSessionLost(it) } ?: false
        synchronized(lock) {
            if (gen != generation) return
            when {
                outcome.getOrNull() == true -> {
                    human = null
                    setState(WorkerState.READY, null)
                    log("[$name] \"${h.ask.reason}\" cleared — resuming")
                    resolve(IncidentKind.HUMAN)
                }
                lost -> {
                    // The person closed the window, or it crashed. Start a fresh one and keep waiting: the next
                    // job will find out whether the site still wants a human.
                    noteLoss("the browser closed while waiting for a person")
                    session = null
                    human = null
                    setState(WorkerState.STARTING, null)
                }
                else -> h.nextProbe = clock() + config.humanProbeEveryMillis
            }
        }
        if (lost) closeQuietly(s)
    }

    private fun showIdle(s: S, gen: Int) {
        val op = beginOp("showing the idle page", config.probeTimeoutMillis, null, s, gen)
        val error = runCatching { onIdle?.invoke(s) }.exceptionOrNull()
        endOp(op)
        if (error == null && !op.killed) return
        val lost = op.killed || (error != null && isSessionLost(error))
        if (!lost) {
            // Cosmetic: the browser still works, and the next job navigates away regardless.
            log("[$name] could not show the idle page: ${error?.message?.lineSequence()?.firstOrNull()}")
            return
        }
        // Closed while it sat idle (a person closing the window, most likely). Open a fresh one now rather than
        // finding out on the next job.
        synchronized(lock) {
            if (gen != generation || session !== s) return
            session = null
            noteLoss("the browser closed while idle")
            setState(WorkerState.STARTING, null)
        }
        closeQuietly(s)
    }

    private fun <T> run(entry: Entry<S, T>, gen: Int) {
        val s = synchronized(lock) {
            if (gen != generation) { queue.add(entry); return }
            setState(WorkerState.RUNNING, entry.job.name)
            session
        } ?: synchronized(lock) { queue.add(entry); return }

        val op = beginOp(entry.job.name, entry.job.timeoutMillis, entry, s, gen)
        val startedWall = System.currentTimeMillis()
        val ctx = JobContext(s, this, op)
        val outcome = runCatching { entry.job.run(ctx) }
        endOp(op)

        val error = outcome.exceptionOrNull()
        // A job the watchdog killed is never trusted, even if it then returned: its browser is gone.
        // Asked outside the lock: a health probe is a browser call and may itself be slow.
        val lost = op.killed ||
            (error != null && error !is HumanSignal && (isSessionLost(error) || !healthyGuarded(s, gen)))

        var toClose: S? = null
        synchronized(lock) {
            if (gen != generation) {
                complete(entry, JobResult.Failed(JobTimeout("${entry.job.name} froze and was abandoned")))
                return
            }
            if (state == WorkerState.RUNNING) setState(WorkerState.READY, null)
            when {
                error == null && !lost -> {
                    complete(entry, JobResult.Done(outcome.getOrThrow()))
                    record(entry.job.name, JobOutcome.DONE, null, startedWall)
                    completed++
                    consecutiveFailures = 0
                    resolve(IncidentKind.JOBS)
                    resolve(IncidentKind.STUCK)
                    if (human == null && ctx.human == null) resolve(IncidentKind.HUMAN)
                    trimLosses()
                    if (losses.size < config.unstableRestarts) resolve(IncidentKind.UNSTABLE)
                    ctx.human?.let { enterHuman(it) }
                }
                error is HumanSignal && !lost -> {
                    val ask = ctx.human!!
                    enterHuman(ask)
                    record(entry.job.name, JobOutcome.NEEDS_HUMAN, ask.reason, startedWall)
                    if (entry.job.onHuman == OnHuman.REQUEUE) queue.add(entry)
                    else complete(entry, JobResult.NeedsHuman(ask.reason))
                }
                lost -> {
                    toClose = session
                    session = null
                    noteLoss(if (op.killed) "\"${entry.job.name}\" ran past its ${entry.job.timeoutMillis / 1000}s limit" else error?.message ?: "the browser stopped answering")
                    record(entry.job.name, JobOutcome.BROWSER_LOST, if (op.killed) "ran past ${entry.job.timeoutMillis / 1000}s" else firstLine(error), startedWall)
                    when {
                        op.killed -> {
                            failed++
                            complete(entry, JobResult.Failed(JobTimeout("${entry.job.name} did not finish within ${entry.job.timeoutMillis / 1000}s; the browser was restarted")))
                        }
                        entry.losses < entry.job.retriesOnSessionLoss -> {
                            entry.losses++
                            log("[$name] the browser was lost during ${entry.job.name} — retrying it in a fresh one")
                            queue.add(entry)
                        }
                        else -> {
                            failed++
                            complete(entry, JobResult.Failed(error ?: JobTimeout("the browser was lost")))
                        }
                    }
                }
                else -> {
                    error!!
                    failed++
                    lastError = error.message ?: error.javaClass.simpleName
                    complete(entry, JobResult.Failed(error))
                    record(entry.job.name, JobOutcome.FAILED, firstLine(error), startedWall)
                    consecutiveFailures++
                    if (consecutiveFailures >= config.alertAfterJobFailures) {
                        raise(IncidentKind.JOBS, "The last $consecutiveFailures checks failed. Last error: $lastError")
                    }
                }
            }
        }
        toClose?.let { closeQuietly(it) }
    }

    private fun healthyGuarded(s: S, gen: Int): Boolean {
        val op = beginOp("checking the browser", config.probeTimeoutMillis, null, s, gen)
        val ok = runCatching { s.healthy() }.getOrDefault(false)
        endOp(op)
        return ok && !op.killed
    }

    private fun closeSession(s: S, why: String, gen: Int) {
        log("[$name] closing the browser ($why)")
        val op = beginOp("closing the browser", config.closeTimeoutMillis, null, s, gen)
        runCatching { s.close() }
        endOp(op)
    }

    private fun closeQuietly(s: S) {
        val op = beginOp("closing the browser", config.closeTimeoutMillis, null, s, generation)
        runCatching { s.close() }
        endOp(op)
    }

    // ---------------------------------------------------------------- watchdog

    private fun watch() {
        while (!stopped) {
            runCatching { Thread.sleep(config.watchdogEveryMillis) }
            if (stopped) break
            try {
                val op = running
                val now = clock()
                if (op != null && !op.killed && now > op.deadline) {
                    op.killed = true
                    op.killedAt = now
                    op.step = if (op.session == null && op.entry == null) engine.launchStep() else null
                    log("[$name] \"${op.described()}\" ran past ${(op.deadline - op.startedAt) / 1000}s — killing the browser")
                    runCatching { op.session?.kill() ?: engine.abort() }
                } else if (op != null && op.killed && now > op.killedAt + config.abandonAfterMillis) {
                    abandon(op)
                }
                val t = synchronized(lock) { thread }
                if (t != null && !t.isAlive && !stopped) {
                    synchronized(lock) {
                        generation++
                        session = null
                        startThread()
                        raise(IncidentKind.STUCK, "The worker thread ended unexpectedly; a new one was started.")
                    }
                }
            } catch (t: Throwable) {
                log("[$name] watchdog error: ${t.message}")
            }
        }
    }

    /** The browser was killed and the thread still did not come back: leave it and carry on without it. */
    private fun abandon(op: Op) {
        synchronized(lock) {
            if (op.gen != generation || running !== op) return
            log("[$name] \"${op.described()}\" is still stuck after the browser was killed — starting a new worker thread")
            generation++
            running = null
            op.entry?.let { complete(it, JobResult.Failed(JobTimeout("${op.label} froze and was abandoned"))) }
            session = null
            noteLoss("\"${op.described()}\" froze")
            setState(WorkerState.STARTING, "restarting after a frozen step")
            startThread()
            raise(IncidentKind.STUCK, "\"${op.described()}\" froze and did not recover after the browser was killed. A fresh worker took over.")
        }
    }

    // ---------------------------------------------------------------- helpers (call under the lock)

    private fun enterHuman(ask: HumanAsk<S>) {
        val now = clock()
        human = HumanState(ask, since = now, until = now + config.humanCooldownMillis, nextProbe = now + config.humanProbeEveryMillis)
        setState(WorkerState.NEEDS_HUMAN, ask.reason)
        log("[$name] needs a person: ${ask.reason} — pausing the queue (${queue.size} waiting)")
        failFastQueued("needs a person: ${ask.reason}")
        // Not announced yet: a page that clears by itself within [BrowserWorkerConfig.humanAlertGraceMillis]
        // never reaches anyone. See [announceHumanIfDue].
        if (config.humanAlertGraceMillis <= 0) raise(IncidentKind.HUMAN, "${ask.reason}\n${ask.instructions}")
    }

    /** Announces a pause for a person once it has outlasted the grace period. Under the lock. */
    private fun announceHumanIfDue(h: HumanState<S>, now: Long) {
        if (now - h.since >= config.humanAlertGraceMillis) raise(IncidentKind.HUMAN, "${h.ask.reason}\n${h.ask.instructions}")
    }

    private fun unavailableReason(): String? = when {
        pausedUntil > clock() -> "browser checks are paused by the operator"
        human != null -> "needs a person: ${human!!.ask.reason}"
        session == null && launchFailures > 0 -> "the browser could not start: $lastError"
        else -> null
    }

    private fun failFastQueued(reason: String) {
        queue.filter { it.job.failFastWhenUnavailable }.forEach {
            queue.remove(it)
            complete(it, JobResult.Unavailable(reason))
        }
    }

    private fun noteLoss(why: String) {
        losses.addLast(clock())
        lastError = why
        trimLosses()
        if (losses.size >= config.unstableRestarts) {
            raise(IncidentKind.UNSTABLE, "The browser was restarted ${losses.size} times in the last hour. Last cause: $why")
        }
    }

    private fun trimLosses() {
        val now = clock()
        while (losses.isNotEmpty() && now - losses.first() >= config.unstableWindowMillis) losses.removeFirst()
    }

    private fun backoff(failures: Int): Long {
        val shift = (failures - 1).coerceIn(0, 20)
        return (config.launchBackoffMillis shl shift).coerceAtMost(config.maxLaunchBackoffMillis)
    }

    private fun setState(s: WorkerState, reason: String?) {
        state = s
        stateReason = reason
    }

    private fun record(job: String, outcome: JobOutcome, detail: String?, startedWall: Long) {
        val end = System.currentTimeMillis()
        recent.addFirst(JobRecord(job, outcome, detail, end, end - startedWall))
        while (recent.size > config.recentJobs) recent.removeLast()
    }

    private fun firstLine(e: Throwable?): String? =
        e?.let { (it.message ?: it.javaClass.simpleName).lineSequence().firstOrNull()?.take(200) }

    private fun <T> complete(entry: Entry<S, T>, result: JobResult<T>) {
        entry.job.key?.let { k -> if (byKey[k] === entry) byKey.remove(k) }
        entry.future.complete(result)
    }

    private fun raise(kind: IncidentKind, detail: String) {
        if (incidents.raise(kind, detail)) emit(BrowserEvent(kind, recovered = false, detail = detail, status = statusUnlocked()))
    }

    private fun resolve(kind: IncidentKind) {
        incidents.resolve(kind)?.let { openFor ->
            emit(BrowserEvent(kind, recovered = true, detail = "", status = statusUnlocked(), openMillis = openFor))
        }
    }

    private fun statusUnlocked(): BrowserStatus {
        val now = clock()
        return BrowserStatus(
            state, stateReason, queue.size, running?.label,
            if (session != null) now - sessionStartedAt else null,
            launches, losses.count { now - it < config.unstableWindowMillis }, lastError, incidents.open(), completed, failed,
            recent = recent.toList(),
            pausedForMillis = if (pausedUntil > now) pausedUntil - now else null,
            humanSinceMillis = human?.let { now - it.since },
            nextLaunchInMillis = if (session == null && nextLaunchAt > now) nextLaunchAt - now else null,
        )
    }

    private fun emit(event: BrowserEvent) {
        log("[$name] ${if (event.recovered) "recovered" else "ALERT"} ${event.kind}: ${event.detail.lines().firstOrNull().orEmpty()}")
        runCatching {
            events.execute { runCatching { onEvent(event) }.onFailure { log("[$name] could not send the alert: ${it.message}") } }
        }
    }

    private fun beginOp(label: String, timeout: Long, entry: Entry<S, *>?, s: S?, gen: Int): Op {
        val now = clock()
        return Op(label, now, now + timeout, entry, s, gen).also { running = it }
    }

    private fun endOp(op: Op) {
        synchronized(lock) { if (running === op) running = null }
    }

    /** Called by [JobContext.pace] on the worker thread. */
    internal fun pace(op: Op) = pacer.await { op.killed || stopped }

    // ---------------------------------------------------------------- types

    internal class Entry<S : BrowserSession, T>(
        val job: Job<S, T>,
        var priority: Priority,
        val seq: Long,
        val future: CompletableFuture<JobResult<T>>,
    ) {
        var losses = 0
    }

    internal inner class Op(
        val label: String,
        val startedAt: Long,
        val deadline: Long,
        val entry: Entry<S, *>?,
        val session: S?,
        val gen: Int,
    ) {
        @Volatile var killed = false
        @Volatile var killedAt = 0L

        /** For a launch: the engine's step when the watchdog caught it overrunning (see [BrowserEngine.launchStep]). */
        @Volatile var step: String? = null

        fun described(): String = step?.let { "$label: $it" } ?: label
    }

    private class HumanState<S>(val ask: HumanAsk<S>, val since: Long, val until: Long, var nextProbe: Long)

    /** Untyped so the sealed hierarchy needs no type parameter; [loop] casts back to `S`. */
    private sealed interface Action {
        data object Idle : Action
        data object Launch : Action
        class Close(val session: Any, val why: String) : Action
        class Probe(val state: Any) : Action
        class Run(val entry: Any) : Action
        class ShowIdle(val session: Any) : Action
    }

}

/** Tunables. The defaults are what the Amazon profile runs with; see the class comment for what each guards. */
data class BrowserWorkerConfig(
    /** Gap between page loads across every job, plus or minus [jitterMillis]. */
    val pauseMillis: Long = 8_000,
    val jitterMillis: Long = 2_000,
    val recycleAfterMillis: Long = 12 * 3_600_000L,
    val maxQueue: Int = 500,
    /** How long the queue waits for a person before trying again by itself. */
    val humanCooldownMillis: Long = 60 * 60_000L,
    val humanProbeEveryMillis: Long = 5_000,
    /**
     * How long a pause for a person must last before anyone is told. A wall or a lost cookie that clears by
     * itself in seconds is not worth a Discord post; one that is still there after a minute is. 0 tells at once.
     */
    val humanAlertGraceMillis: Long = 60_000,
    val probeTimeoutMillis: Long = 30_000,
    val launchTimeoutMillis: Long = 120_000,
    val closeTimeoutMillis: Long = 30_000,
    val launchBackoffMillis: Long = 30_000,
    val maxLaunchBackoffMillis: Long = 15 * 60_000L,
    val alertAfterLaunchFailures: Int = 3,
    val alertAfterJobFailures: Int = 5,
    val unstableRestarts: Int = 4,
    val unstableWindowMillis: Long = 60 * 60_000L,
    val reminderMillis: Long = 2 * 3_600_000L,
    /** After the watchdog kills the browser, how long the stuck thread gets before it is abandoned. */
    val abandonAfterMillis: Long = 60_000,
    val watchdogEveryMillis: Long = 2_000,
    /** How long the queue must stay empty before the window is handed to `onIdle`, so a batch does not flicker. */
    val idleAfterMillis: Long = 5_000,
    /** How many finished jobs [BrowserStatus.recent] keeps. */
    val recentJobs: Int = 12,
)

/** A running browser. Only the worker thread calls [healthy] and [close]; [kill] may come from any thread. */
interface BrowserSession {
    /** A cheap liveness check, asked after a job fails. */
    fun healthy(): Boolean

    /** Orderly shutdown. Must not throw. */
    fun close()

    /** Forcible stop from any thread: ends the processes without calling the driver. Must not throw. */
    fun kill()
}

interface BrowserEngine<S : BrowserSession> {
    /** Starts a browser. Throws (ideally a [LaunchFailure] that says why) when it cannot. */
    fun launch(): S

    /** Ends a launch that hangs. Called from the watchdog thread. */
    fun abort() {}

    /** The step a launch in progress is on, for a stuck launch's report; null when not launching. */
    fun launchStep(): String? = null
}

class LaunchFailure(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** A job that ran past its timeout. */
class JobTimeout(message: String) : RuntimeException(message)

/** Thrown out of a job the watchdog has stopped, so a paced wait does not outlive its browser. */
class JobAborted : RuntimeException("stopped by the browser watchdog")

enum class Priority { INTERACTIVE, FETCH, BATCH }

/** What happens to a job that hits a "needs a person" page. */
enum class OnHuman {
    /** Put it back at the front; it runs again once the page clears. For batch work, so nothing is lost. */
    REQUEUE,

    /** Return [JobResult.NeedsHuman] now. For a caller that is waiting and would rather hear it. */
    FAIL,
}

class Job<S : BrowserSession, T>(
    val name: String,
    val priority: Priority = Priority.BATCH,
    /** Jobs with the same key are queued once. */
    val key: String? = null,
    val timeoutMillis: Long = 180_000,
    val onHuman: OnHuman = OnHuman.REQUEUE,
    /** Answer [JobResult.Unavailable] at once while the browser is down or waiting for a person, instead of queueing. */
    val failFastWhenUnavailable: Boolean = false,
    val retriesOnSessionLoss: Int = 1,
    val run: (JobContext<S>) -> T,
)

sealed interface JobResult<out T> {
    data class Done<T>(val value: T) : JobResult<T>
    data class Failed(val error: Throwable) : JobResult<Nothing>
    data class Unavailable(val reason: String) : JobResult<Nothing>
    data class NeedsHuman(val reason: String) : JobResult<Nothing>
}

/** What a job sees: the browser, the shared pace, and a way to say a person is needed. */
class JobContext<S : BrowserSession> internal constructor(
    val session: S,
    private val worker: BrowserWorker<S>,
    private val op: BrowserWorker<S>.Op,
) {
    internal var human: HumanAsk<S>? = null

    /** Jobs still waiting behind this one. */
    val queued: Int get() = worker.queuedCount()

    /** Call before every page load: waits out the shared gap since the last load by any job. */
    fun pace() = worker.pace(op)

    /** Stops this job and pauses the queue until [cleared] says the page is usable again. */
    fun humanNeeded(reason: String, instructions: String, cleared: (S) -> Boolean): Nothing {
        human = HumanAsk(reason, instructions, cleared)
        throw HumanSignal()
    }

    /** Like [humanNeeded], but lets this job finish normally; the queue pauses after it. */
    fun flagHuman(reason: String, instructions: String, cleared: (S) -> Boolean) {
        human = HumanAsk(reason, instructions, cleared)
    }

    /** Throws [JobAborted] once the watchdog has stopped this job. For long loops inside a job. */
    fun checkAborted() {
        if (op.killed) throw JobAborted()
    }
}

class HumanAsk<S>(val reason: String, val instructions: String, val cleared: (S) -> Boolean)

internal class HumanSignal : RuntimeException("needs a person", null, false, false)

enum class WorkerState { STARTING, READY, RUNNING, NEEDS_HUMAN, DOWN, PAUSED, STOPPED }

data class BrowserStatus(
    val state: WorkerState,
    val reason: String?,
    val queued: Int,
    val running: String?,
    val sessionAgeMillis: Long?,
    val launches: Int,
    val restartsLastHour: Int,
    val lastError: String?,
    val openIncidents: Set<IncidentKind>,
    val completed: Long,
    val failed: Long,
    /** The last few finished jobs, newest first. */
    val recent: List<JobRecord> = emptyList(),
    val pausedForMillis: Long? = null,
    /** How long the queue has been waiting for a person, when it is. */
    val humanSinceMillis: Long? = null,
    /** When the browser is down: how long until the next attempt to start it. */
    val nextLaunchInMillis: Long? = null,
) {
    fun describe(): String = buildString {
        append("state: $state")
        reason?.let { append(" — $it") }
        append("\nqueued: $queued")
        running?.let { append("\nrunning: $it") }
        append("\nbrowser open for: ${sessionAgeMillis?.let { "${it / 60_000} min" } ?: "not open"}")
        append("\nlaunches: $launches, restarts in the last hour: $restartsLastHour")
        append("\njobs done: $completed, failed: $failed")
        lastError?.let { append("\nlast error: $it") }
        if (openIncidents.isNotEmpty()) append("\nopen incidents: ${openIncidents.joinToString()}")
    }
}

enum class JobOutcome { DONE, FAILED, NEEDS_HUMAN, BROWSER_LOST }

/** One finished job, for the status page. [finishedAt] is wall-clock epoch millis. */
data class JobRecord(val job: String, val outcome: JobOutcome, val detail: String?, val finishedAt: Long, val tookMillis: Long)

/** Something the operator should hear about, or hear has cleared. */
data class BrowserEvent(
    val kind: IncidentKind,
    val recovered: Boolean,
    val detail: String,
    val status: BrowserStatus,
    val openMillis: Long = 0,
)
