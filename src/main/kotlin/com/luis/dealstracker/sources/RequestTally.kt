package com.luis.dealstracker.sources

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * How one source run's requests went, counted by [PoliteHttp] while the run's coroutine carries this.
 *
 * Adapters catch their own failures: a collection, search term or page that is refused is logged and
 * skipped, and the run carries on with what the rest returned. So a store that refuses most requests
 * still finishes "ok" with a handful of items. Fullhogar answered HTTP 429 to 4 of its 5 collections
 * on 16 of 19 runs (2026-11-22), and source health, which only knew about empty runs, called it fine.
 * Counting at the HTTP layer catches that in every adapter without touching any of them.
 *
 * One request is counted once, after [PoliteHttp]'s own retries, by its final outcome.
 */
class RequestTally : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RequestTally>

    private var total = 0
    private var failed = 0
    private val reasons = HashMap<String, Int>()

    @Synchronized
    fun ok() {
        total++
    }

    @Synchronized
    fun failed(reason: String) {
        total++
        failed++
        reasons.merge(reason, 1, Int::plus)
    }

    /**
     * A request already counted as failed for [reason] whose page the adapter then read another way,
     * so nothing was lost. Amazon refuses most plain requests with a 503 and the same page is then
     * read through the browser profile, as designed; counted as failures, every Amazon run read as
     * "39 of 44 requests failed" and raised a false "losing requests" alert (2026-11-24). Does nothing
     * when no failure for [reason] is left to take back.
     */
    @Synchronized
    fun recovered(reason: String) {
        val n = reasons[reason] ?: return
        if (n <= 1) reasons.remove(reason) else reasons[reason] = n - 1
        failed--
    }

    @Synchronized
    fun counts(): RequestCounts = RequestCounts(total, failed, reasons.toMap())
}

data class RequestCounts(val requests: Int, val failed: Int, val reasons: Map<String, Int> = emptyMap()) {
    /** The commonest reasons, most frequent first: "HTTP 429 ×15, timeout ×1". Null when nothing failed. */
    fun note(): String? =
        reasons.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(3).joinToString(", ") { "${it.key} ×${it.value}" }.ifEmpty { null }
}

/**
 * Whether an answer means the store refused or failed us, as opposed to answering.
 *
 * 404 is an answer: a search term or page that does not exist. 304 never gets here (it is served from
 * the cache). Rate limits, blocks and server errors are failures; so is any other 4xx, which here has
 * always meant a request the store no longer accepts.
 */
internal fun isFailedStatus(status: Int): Boolean = status !in 200..399 && status != 404

/**
 * The reason [result] is counted failed on a run's tally, or null when it is counted fine. [PoliteHttp]
 * counts with this, and an adapter that recovers a request passes the same reason back to
 * [RequestTally.recovered].
 */
internal fun tallyReason(result: PoliteHttp.Result, fineStatuses: Set<Int> = emptySet()): String? = when {
    result.refused -> "skipped while rate-limited"
    result.ok || !isFailedStatus(result.status) || result.status in fineStatuses -> null
    else -> "HTTP ${result.status}"
}

/** A short, stable name for an exception, so the same failure adds up under one reason. */
internal fun failureReason(e: Throwable): String = when (e) {
    is io.ktor.client.plugins.HttpRequestTimeoutException,
    is java.net.SocketTimeoutException,
    -> "timeout"
    is java.net.UnknownHostException -> "DNS"
    is java.net.ConnectException -> "connection refused"
    else -> e::class.simpleName ?: "error"
}
