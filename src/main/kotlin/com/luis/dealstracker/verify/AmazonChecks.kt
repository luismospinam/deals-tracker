package com.luis.dealstracker.verify

import com.luis.dealstracker.browser.BrowserWorker
import com.luis.dealstracker.browser.ChromeSession
import com.luis.dealstracker.browser.Job
import com.luis.dealstracker.browser.JobResult
import com.luis.dealstracker.browser.OnHuman
import com.luis.dealstracker.browser.Priority
import com.luis.dealstracker.db.DealRepository
import com.luis.dealstracker.model.CoShipping
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Turns "what is due" into browser jobs: one per row, on the shared Amazon browser.
 *
 * The hourly shipping step and the 20-minute page recheck used to each run a whole batch in a Chrome of
 * their own. Now they only [feed] the queue, and one browser works through it at one pace. A row already
 * queued is not queued again, so feeding often costs nothing but a database query, and a long pause for a
 * person does not make the queue grow.
 */
class AmazonChecks(
    private val repo: DealRepository,
    private val worker: () -> BrowserWorker<ChromeSession>,
    private val config: () -> CoShippingConfig,
) {
    /**
     * Queues up to [limit] due rows that are not queued yet. Returns how many were added and the summed
     * outcome, which completes once all of them have been checked (or failed, or were turned away).
     */
    fun feed(limit: Int, label: String): Pair<Int, CompletableFuture<VerifyOutcome>> {
        val w = worker()
        val verifier = AmazonVerifier(repo, config())
        val items = verifier.plan(limit).filterNot { w.isQueued(itemKey(it.dealId)) }
        if (items.isEmpty()) return 0 to CompletableFuture.completedFuture(VerifyOutcome())
        val settled = items.map { item -> w.submit(itemJob(verifier, item, Priority.BATCH)).thenApply { settle(item, it) } }
        println("[$label] queued ${items.size} Amazon check(s); ${w.queuedCount()} waiting in the browser queue")
        val total = CompletableFuture.allOf(*settled.toTypedArray())
            .thenApply { settled.map { it.join() }.fold(VerifyOutcome()) { a, b -> a + b } }
        total.thenAccept { if (it.checked > 0 || it.blocked) println(summarize(it).replaceFirst("[verify]", "[$label]")) }
        return items.size to total
    }

    /** What a click on Verify learned, or why it could not say. */
    sealed interface Click {
        data class Checked(val outcome: VerifyOutcome) : Click
        data object NothingToCheck : Click
        data class Unavailable(val reason: String) : Click
        data class NeedsHuman(val reason: String) : Click
        data class Failed(val reason: String) : Click
        data object StillQueued : Click
    }

    /** Checks one row ahead of everything else, waiting up to [waitMillis] for the answer. */
    fun checkNow(dealId: Long, waitMillis: Long): Click {
        val verifier = AmazonVerifier(repo, config())
        val item = verifier.plan(only = dealId).firstOrNull() ?: return Click.NothingToCheck
        val job = itemJob(verifier, item, Priority.INTERACTIVE, key = "verify-click:$dealId", onHuman = OnHuman.FAIL, failFast = true)
        val answer = worker().submit(job).thenApply { r -> r to settle(item, r) }
        val (result, outcome) = try {
            answer.get(waitMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // Not cancelled: it is still worth doing, and its verdict lands on the row when it is done.
            return Click.StillQueued
        }
        return when (result) {
            is JobResult.Done -> Click.Checked(outcome)
            is JobResult.Unavailable -> Click.Unavailable(result.reason)
            is JobResult.NeedsHuman -> Click.NeedsHuman(result.reason)
            is JobResult.Failed -> Click.Failed(result.error.message ?: result.error.javaClass.simpleName)
        }
    }

    /**
     * The outcome of one job, recording a failed check as an attempt so the row backs off.
     *
     * Without that, a row whose check throws every time (a page this code cannot parse, say) stays a fresh
     * candidate and costs a page load on every feed. Turned-away jobs record nothing: the browser was down or
     * waiting for a person, which says nothing about the row.
     */
    private fun settle(item: AmazonVerifier.Item, result: JobResult<VerifyOutcome>): VerifyOutcome = when (result) {
        is JobResult.Done -> result.value
        is JobResult.Failed -> {
            val why = result.error.message?.lineSequence()?.firstOrNull()?.take(160) ?: result.error.javaClass.simpleName
            println("[verify] ${item.asin} → check failed: $why — will retry after backoff")
            runCatching {
                if (item.ship) repo.recordCoShippingCheck(item.dealId, CoShipping.UNKNOWN, unclear = true, evidence = "check failed: $why", importFree = null, shippingCost = null)
                if (item.page) repo.recordPageAttempt(item.dealId)
            }.onFailure { println("[verify] could not record the failed check for ${item.asin}: ${it.message}") }
            VerifyOutcome(checked = 1, unclear = 1)
        }
        is JobResult.Unavailable, is JobResult.NeedsHuman -> VerifyOutcome(blocked = true)
    }
}

internal fun itemKey(dealId: Long) = "amazon-item:$dealId"

internal fun itemJob(
    verifier: AmazonVerifier,
    item: AmazonVerifier.Item,
    priority: Priority,
    key: String = itemKey(item.dealId),
    onHuman: OnHuman = OnHuman.REQUEUE,
    failFast: Boolean = false,
) = Job<ChromeSession, VerifyOutcome>(
    name = "check ${item.asin}",
    priority = priority,
    key = key,
    // A page load (20s) and its shipping read (20s), possibly a sibling's as well, and the shared pause.
    timeoutMillis = 150_000,
    onHuman = onHuman,
    failFastWhenUnavailable = failFast,
) { ctx -> verifier.check(ctx, item) }

/** One log line for a set of checks. */
fun summarize(outcome: VerifyOutcome): String =
    "[verify] done: ${outcome.checked} checked — " +
        "${outcome.yes} ships, ${outcome.no} does not, ${outcome.unclear} unclear" +
        (if (outcome.protectedManual > 0) ", ${outcome.protectedManual} manual verdict(s) left untouched" else "") +
        (if (outcome.sizeRejected > 0) ", ${outcome.sizeRejected} retired for the wrong size" else "") +
        (if (outcome.gone > 0) ", ${outcome.gone} retired: no longer on Amazon" else "") +
        (if (outcome.siblingsAdded > 0) ", ${outcome.siblingsAdded} right-size replacement(s) added" else "") +
        (if (outcome.priceCorrected > 0) ", ${outcome.priceCorrected} price(s) corrected from the page" else "") +
        (if (outcome.blocked) "  [some were held: the browser was down or waiting for a person]" else "")
