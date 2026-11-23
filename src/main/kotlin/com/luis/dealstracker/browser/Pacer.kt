package com.luis.dealstracker.browser

import kotlin.random.Random

/**
 * The one gap between page loads, shared by every job on a worker.
 *
 * Separate jobs used to pace themselves, so two running at once each kept their own 8s and the site saw
 * twice the rate. With one pacer per browser the site sees the same steady rate whoever is asking.
 *
 * The first call never waits; each later one waits until [base] ± [jitter] has passed since the previous
 * call returned. A fixed beat is the most machine-like pattern there is, so the gap is drawn afresh each time.
 */
class Pacer(
    private val base: Long,
    private val jitter: Long,
    private val clock: () -> Long,
    private val random: Random = Random.Default,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    private var nextAt: Long? = null

    /** Waits for the next slot, giving up with [JobAborted] as soon as [abort] says so. */
    fun await(abort: () -> Boolean = { false }) {
        nextAt?.let { at ->
            while (true) {
                if (abort()) throw JobAborted()
                val left = at - clock()
                if (left <= 0) break
                sleep(left.coerceAtMost(250))
            }
        }
        nextAt = clock() + jittered(base, jitter, random)
    }
}

/** [base] plus or minus up to [jitter], never below a second. */
fun jittered(base: Long, jitter: Long, random: Random = Random.Default): Long {
    if (jitter <= 0) return base
    return (base + random.nextLong(-jitter, jitter + 1)).coerceAtLeast(1_000)
}
