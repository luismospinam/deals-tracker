package com.luis.dealstracker.sources.amazon

import com.luis.dealstracker.browser.ChromeSession
import com.luis.dealstracker.browser.Job
import com.luis.dealstracker.browser.JobContext
import com.luis.dealstracker.browser.JobResult
import com.luis.dealstracker.browser.OnHuman
import com.luis.dealstracker.browser.Priority
import com.luis.dealstracker.sources.PoliteHttp
import com.luis.dealstracker.sources.RequestTally
import com.luis.dealstracker.sources.failureReason
import com.luis.dealstracker.sources.tallyReason
import com.luis.dealstracker.verify.AmazonBrowser
import com.luis.dealstracker.verify.AmazonBrowserSettings
import com.luis.dealstracker.verify.botWallMarkers
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.Page
import com.microsoft.playwright.options.Cookie
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/**
 * Fetches amazon.com HTML, cheaply when Amazon allows it and through the trusted browser
 * profile when it does not.
 *
 * ## Why two transports rather than one
 *
 * Measured on 2026-09-17 with the project's own user agent, no spoofing:
 *
 * | request | result |
 * |---|---|
 * | 1st | **200**, full markup — 48 result tiles, 240 price nodes |
 * | 2nd | **200**, same |
 * | 3rd | **503** "Sorry! Something went wrong!", carrying `api-services-support@amazon.com` |
 *
 * So plain HTTP genuinely works and returns everything this adapter needs — for a couple of
 * requests. It is far too cheap to give up on (no browser, no window, no profile lock, no
 * 15-second pacing) and far too fragile to rely on alone.
 *
 * The browser half already exists for the shipping verifier: a persistent Chrome profile in
 * `.amazon-profile` that has accumulated real trust and is driven headed. Reusing it means the
 * fallback is a known quantity rather than a second thing to get blocked.
 *
 * ## Sharing the profile safely
 *
 * Chrome takes an exclusive lock on its `--user-data-dir`, so this adapter never launches one. Its
 * browser reads are jobs on [AmazonBrowser]'s worker (2026-11-18), the same long-lived Chrome the
 * shipping and page checks use, queued ahead of those checks so an ingest cycle waits at most for the
 * one in progress. When the browser is down or waiting for a person the fetch is turned away at once
 * and the item is skipped: the next poll retries.
 *
 * ## What this deliberately does not do
 *
 * No user-agent spoofing, no header games, no challenge solving. `robots.txt` permits `/s` and
 * `/dp/` for a generic agent — the blanket `Disallow: /` entries there apply to named AI
 * crawlers, which this is not — and the honest way to stay inside that permission is to
 * identify ourselves, go slowly, and stop when told to. A 503 is Amazon saying no; the
 * response is to back off, which is why a wall marker ends the attempt rather than triggering
 * a retry.
 */
internal class AmazonFetcher(
    private val http: PoliteHttp,
    private val allowBrowser: Boolean,
    private val profileDir: String = ".amazon-profile",
    private val logPrefix: String = "amazon",
) {

    /**
     * Set only once the **browser itself** has been walled.
     *
     * Deliberately not "a browser fetch was attempted". The first version set this before
     * escalating, so a *successful* browser read disabled every later fallback in the run: the
     * live log showed `read ... via the browser profile` followed by `already blocked in the
     * browser this run` for every subsequent request, and a run that had a working browser
     * session fell back to nothing and tracked 2 items instead of 12. Giving up is a response
     * to being refused, not to having tried.
     */
    private var browserWalled = false

    /**
     * Returns the page HTML, or null when it could not be read — always having logged why.
     *
     * Null covers three different failures on purpose (transport error, throttle, wall);
     * the caller's response to all three is the same, which is to drop this item from the
     * batch and let a later poll retry.
     *
     * @param expect a selector that must be present for the page to count as rendered. The
     *   browser path waits for it, which is what makes a server-rendered search page reliable
     *   rather than a race against Amazon's own scripts.
     */
    suspend fun html(url: String, expect: String? = null): String? {
        val direct = fetchDirect(url)
        direct.body?.let { return it }

        if (!allowBrowser) {
            println("[$logPrefix] blocked and browser fallback is off; skipping $url")
            return null
        }
        if (browserWalled) {
            // The trusted profile has already been refused this run. Hammering it spends the
            // session's remaining goodwill for nothing.
            println("[$logPrefix] the browser was already walled this run; skipping $url")
            return null
        }
        val viaBrowser = fetchViaBrowser(url, expect)
        // The page was read after all, so the refused plain request lost nothing: take it back
        // off the run's failure count (see RequestTally.recovered).
        if (viaBrowser != null) direct.tallied?.let { currentCoroutineContext()[RequestTally]?.recovered(it) }
        return viaBrowser
    }

    /** What the plain request gave: the page, or null, and the reason the run's tally counted it failed. */
    private class Direct(val body: String?, val tallied: String? = null)

    /**
     * The cheap path. Null means "do not trust this response", not necessarily an error.
     *
     * `Accept-Language` is overridden because `PoliteHttp` hardcodes `es-CO,es;q=0.9,en;q=0.8`
     * for the Colombian retailers, and amazon.com honours it by serving Spanish — which would
     * change the very strings the extractor matches on.
     */
    private suspend fun fetchDirect(url: String): Direct {
        pace()

        val result = try {
            http.get(
                url,
                mapOf(
                    "Accept" to "text/html,application/xhtml+xml",
                    // Overrides PoliteHttp's es-CO default. Two jobs: it keeps size labels in
                    // English ("8.5 Women/7.5 Men" rather than "8,5 mujer/7,5 hombre", which once
                    // cost 33 false "size unavailable" verdicts), and it asks for the US locale
                    // whose currency is USD.
                    "Accept-Language" to "en-US,en;q=0.9",
                    // PoliteHttp keeps no cookie jar, so the currency cannot be carried in one --
                    // it is sent explicitly on every request instead. Without this the HTTP path,
                    // which serves most fetches, was free to come back in COP while the browser
                    // path returned USD, putting both units in one item's price history.
                    "Cookie" to "i18n-prefs=$CURRENCY; lc-main=en_US",
                ),
            )
        } catch (e: Exception) {
            println("[$logPrefix] $url failed: ${e.message}")
            return Direct(null, failureReason(e))
        }

        val body = result.body
        if (body == null || !result.ok) {
            println("[$logPrefix] $url -> HTTP ${result.status}")
            return Direct(null, tallyReason(result))
        }

        val walls = botWallMarkers(body)
        if (walls.isNotEmpty()) {
            println("[$logPrefix] throttled by Amazon (${walls.first()}) on $url")
            return Direct(null)
        }
        return Direct(body)
    }

    /**
     * The trusted path: a job on the shared Amazon browser.
     *
     * Headed, because a headless session on this profile walls after ~9 page loads where a
     * headed one reaches 40-55 — and because a headless run appeared to spend the profile's
     * accumulated trust.
     */
    private suspend fun fetchViaBrowser(url: String, expect: String?): String? {
        val worker = AmazonBrowser.get(AmazonBrowserSettings(profileDir = profileDir))
        val future = worker.submit(
            Job<ChromeSession, String>(
                name = "fetch ${url.removePrefix("https://www.amazon.com").take(70)}",
                priority = Priority.FETCH,
                timeoutMillis = 120_000,
                onHuman = OnHuman.FAIL,
                failFastWhenUnavailable = true,
            ) { ctx -> readInBrowser(ctx, url, expect) },
        )
        val result = try {
            withContext(Dispatchers.IO) { future.get(BROWSER_WAIT_MILLIS, TimeUnit.MILLISECONDS) }
        } catch (_: TimeoutException) {
            future.cancel(false)
            println("[$logPrefix] the browser queue did not reach $url within ${BROWSER_WAIT_MILLIS / 1000}s; skipping")
            return null
        }
        return when (result) {
            is JobResult.Done -> {
                println("[$logPrefix] read $url via the browser profile")
                result.value
            }
            is JobResult.Unavailable -> {
                browserWalled = true
                println("[$logPrefix] the browser is unavailable (${result.reason}) — no browser fetches for the rest of this run")
                null
            }
            is JobResult.NeedsHuman -> {
                // Only here is the browser genuinely refused, and only here do we stop trying.
                browserWalled = true
                println("[$logPrefix] the browser was walled too — backing off for the rest of this run; checks pause until it is cleared")
                null
            }
            is JobResult.Failed -> {
                println("[$logPrefix] browser fetch failed: ${result.error.message?.lineSequence()?.firstOrNull()}")
                null
            }
        }
    }

    /** Runs on the browser worker's thread. */
    private fun readInBrowser(ctx: JobContext<ChromeSession>, url: String, expect: String?): String {
        val context = ctx.session.context
        pinCurrency(context)
        var page = ctx.session.page()
        ctx.pace()
        page.navigate(url)
        page.waitForLoadState()

        // A stale Amazon session cookie, not a blocked IP, is what usually gets us refused.
        //
        // Measured 2026-09-21, headed, same machine and same minute: this profile received
        // Amazon's 503 refusal (2,316 bytes, 0 results) while a FRESH profile got 48 results.
        // `clearCookies()` on the very same context then returned 48 results immediately. The
        // profile was not burnt and the IP was not blocked — one `session-id` had simply gone
        // sour, and it persisted because the profile persists.
        //
        // So a refusal earns exactly one retry with the Amazon cookies dropped. Deliberately
        // once: if a clean session is refused too, that is a real block and retrying would
        // just spend the profile's remaining goodwill.
        if (botWallMarkers(page.content()).isNotEmpty()) {
            println("[$logPrefix] refused — dropping the stale session and retrying once")
            resetSession(context)
            page = ctx.session.page()
            ctx.pace()
            page.navigate(url)
            page.waitForLoadState()
        }

        // Still walled after a clean session: the "Click the button below to continue shopping" screen,
        // a single button a person can clear in one click. It is never clicked automatically -- the button
        // is Amazon asking whether a human is present. The worker pauses every browser check, alerts, and
        // resumes on its own once the page clears.
        if (botWallMarkers(page.content()).isNotEmpty()) {
            showBanner(page)
            ctx.humanNeeded(
                reason = "Amazon is showing its \"Continue shopping\" check",
                instructions = "Click \"Continue shopping\" in the Amazon Chrome window on the Mac. Nothing clicks it automatically.",
                cleared = { s -> botWallMarkers(s.page().content()).isEmpty() },
            )
        }

        // Wait for the content that proves the page rendered, rather than trusting
        // `waitForLoadState`. Amazon's search results are server-rendered but the document
        // reports loaded before the result grid is in the DOM, so reading immediately
        // returned markup with **zero** tiles -- which the adapter then reported as "the
        // markup may have changed". A short explicit wait for the real selector is the
        // difference between a usable page and a false selector alarm.
        if (expect != null) {
            runCatching { page.waitForSelector(expect, Page.WaitForSelectorOptions().setTimeout(15_000.0)) }
        }
        return page.content()
    }

    /**
     * Spaces requests to amazon.com far further apart than `PoliteHttp`'s per-host default.
     *
     * `perHostDelayMillis` is 1200, tuned for the Colombian retailers, and this adapter inherited
     * it. Amazon is a different proposition: the shipping verifier that drives the same host
     * deliberately waits **15 seconds** between product pages, a figure arrived at empirically and
     * recorded in `config/sources.yaml`.
     *
     * The measured consequence of ignoring that: a run fetching shoe pages 1.2s apart had 14 of 15
     * correctly-resolved items refused, while hoodies later in the same run — by then further from
     * the burst — came back fine. Pacing is the one lever that costs nothing but wall-clock, and a
     * tracked item only needs one request per hour, so there is no reason to hurry.
     *
     * 6 seconds rather than the verifier's 15: this fetches more items per run than a verification
     * batch does, and a full pass still finishes inside a few minutes. Deliberately conservative
     * relative to 1.2s, deliberately not as slow as a browser-driven batch.
     */
    private suspend fun pace() {
        val since = System.currentTimeMillis() - lastRequestAt
        if (lastRequestAt > 0 && since < AMAZON_DELAY_MILLIS) {
            kotlinx.coroutines.delay(AMAZON_DELAY_MILLIS - since)
        }
        lastRequestAt = System.currentTimeMillis()
    }

    private var lastRequestAt = 0L

    /**
     * Amber banner explaining why the window is sitting there.
     *
     * Without it the operator sees an Amazon page and no indication that anything is waiting on
     * them. Excised from wall detection by `AmazonVerifier.wallMarkersOn`, which strips
     * `#dt-help-banner` before matching — an earlier version of that check matched its own banner
     * text and could never report the wall as cleared.
     */
    private fun showBanner(page: Page) {
        runCatching {
            page.evaluate(
                """
                () => {
                  let b = document.getElementById('dt-help-banner');
                  if (!b) {
                    b = document.createElement('div');
                    b.id = 'dt-help-banner';
                    b.style.cssText = 'position:fixed;top:0;left:0;right:0;z-index:2147483647;' +
                      'background:#f2761b;color:#1b1b1b;font:600 15px system-ui;padding:12px 16px;' +
                      'text-align:center';
                    document.body.appendChild(b);
                  }
                  b.textContent = 'deals-tracker: please click the button on this page to continue. ' +
                    'Nothing is clicked automatically; checks resume by themselves once it clears.';
                }
                """.trimIndent(),
            )
        }
    }

    /**
     * Forces Amazon to quote in one currency, rather than letting it decide per request.
     *
     * Amazon picks a currency from the session, and for an anonymous profile with a Colombian
     * delivery country it flip-flops. Measured on real stored history, same ASIN across three
     * consecutive hourly runs:
     *
     * ```
     * B0D2JGVVJN  COP 126,952  ->  USD 49.00  ->  USD 49.00
     * B0CKZ98F9H  COP 282,790  ->  USD 71.97  ->  USD 71.97
     * ```
     *
     * That is not a price change, it is the same price in two units — but `price_observations`
     * stores one number per observation, so a series like that makes "lowest ever" and the change
     * percentage meaningless: 49.00 reads as a 99.96% crash from 126,952. The tracked tab exists
     * to measure movement, so an unpinned currency defeats its entire purpose.
     *
     * USD is chosen because it is what the operator sees in their own signed-in browser, what the
     * existing Slickdeals Amazon rows already use, and a true list price rather than one carrying
     * Amazon's FX conversion. `i18n-prefs` is the cookie that holds it.
     */
    private fun pinCurrency(ctx: BrowserContext) {
        runCatching {
            ctx.addCookies(
                listOf(
                    Cookie("i18n-prefs", CURRENCY).apply { domain = ".amazon.com"; path = "/" },
                    Cookie("lc-main", "en_US").apply { domain = ".amazon.com"; path = "/" },
                ),
            )
        }.onFailure { println("[$logPrefix] could not pin currency to $CURRENCY: ${it.message}") }
    }

    /**
     * Drops the soured session cookies while **preserving the delivery country**.
     *
     * A blanket `clearCookies()` fixes the refusal but takes `sp-cdn` with it — and `sp-cdn` is
     * exactly how `AmazonVerifier.countryOf` knows the profile is set to Colombia. Without it the
     * verifier does not fail loudly; it opens amazon.com, prints "destination is not Colombia
     * yet", and **waits for a human to set it**, timing out after `wallWaitMillis` and reporting
     * itself blocked. So an unattended shipping run would quietly stop resolving deals because a
     * price fetch had cleaned up after itself too thoroughly.
     *
     * This session and the country are different things that happen to live in the same jar. Only
     * the session identity is dropped; everything the other tools depend on is restored.
     *
     * Playwright has no per-cookie delete, so the jar is read, filtered and re-added.
     */
    private fun resetSession(ctx: BrowserContext) {
        val keep = runCatching {
            ctx.cookies().filter { it.name in PRESERVED_COOKIES }
        }.getOrDefault(emptyList())

        ctx.clearCookies()
        if (keep.isNotEmpty()) {
            runCatching { ctx.addCookies(keep) }
                .onFailure { println("[$logPrefix] could not restore ${keep.map { c -> c.name }}: ${it.message}") }
        }
    }

    /**
     * Nothing to release: the browser belongs to [AmazonBrowser]'s worker and stays open. Kept so the
     * callers' try/finally blocks need not change.
     */
    fun close() {}

    private companion object {
        /**
         * The currency Amazon is told to quote in.
         *
         * A constant rather than config: mixing currencies within one item's price history is not a
         * preference, it is a defect, and the whole point is that every observation agrees. If this
         * ever needs to vary per provider it should become an option — but it must still be one
         * value for the lifetime of a tracked item's series.
         */
        const val CURRENCY = "USD"

        /**
         * How long an ingest cycle waits for its browser read. Fetches go ahead of the queued checks,
         * so this covers the one check in progress (up to 150s) and the fetch itself.
         */
        const val BROWSER_WAIT_MILLIS = 240_000L

        /**
         * Minimum gap between amazon.com requests, in ms. See `pace`.
         *
         * Five times PoliteHttp's per-host default and well under the verifier's 15s, because this
         * fetches more items per run than a verification batch but is in no hurry either.
         */
        const val AMAZON_DELAY_MILLIS = 6_000L

        /**
         * Cookies another tool depends on, which a session reset must not take with it.
         *
         * `sp-cdn` holds the delivery country (`"L5Z9:CO"`) that `AmazonVerifier` reads to decide
         * whether the profile is pointed at Colombia. `i18n-prefs` and `lc-main` hold the currency
         * and locale, which is what keeps size labels arriving in English rather than as
         * `8,5 mujer/7,5 hombre` — a Spanish response already cost 33 false "size unavailable"
         * verdicts once.
         */
        val PRESERVED_COOKIES = setOf("sp-cdn", "i18n-prefs", "lc-main")
    }
}
