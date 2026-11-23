package com.luis.dealstracker

import com.luis.dealstracker.ask.AskService
import com.luis.dealstracker.ask.ClaudeCli
import com.luis.dealstracker.ask.SYSTEM_PROMPT
import com.luis.dealstracker.config.AppConfig
import com.luis.dealstracker.config.ConfigOverrides
import com.luis.dealstracker.config.LiveConfig
import com.luis.dealstracker.model.HeldCards
import com.luis.dealstracker.db.DealRepository
import com.luis.dealstracker.db.GroceryRepository
import com.luis.dealstracker.db.HistoryPruner
import com.luis.dealstracker.db.SettingsRepository
import com.luis.dealstracker.db.pruneDue
import com.luis.dealstracker.db.Db
import com.luis.dealstracker.db.ManualItemRepository
import com.luis.dealstracker.db.WatchRepository
import com.luis.dealstracker.ingest.Categorizer
import com.luis.dealstracker.ingest.WatchService
import com.luis.dealstracker.verify.CoShippingConfig
import com.luis.dealstracker.ingest.IngestService
import com.luis.dealstracker.ingest.ManualItemService
import com.luis.dealstracker.sources.PoliteHttp
import com.luis.dealstracker.sources.SourceRegistry
import com.luis.dealstracker.sources.algolia.AlgoliaSource
import com.luis.dealstracker.sources.amazon.AmazonSource
import com.luis.dealstracker.sources.amazon.AmazonWatchSource
import com.luis.dealstracker.ingest.ExchangeRates
import com.luis.dealstracker.sources.falabella.FalabellaNextSource
import com.luis.dealstracker.sources.mercadolibre.MercadoLibreSource
import com.luis.dealstracker.sources.prestashop.PrestashopSource
import com.luis.dealstracker.sources.shopify.ShopifySource
import com.luis.dealstracker.ingest.SpecPageJob
import com.luis.dealstracker.sources.woocommerce.WooCommerceSource
import com.luis.dealstracker.sources.slickdeals.SlickdealsSource
import com.luis.dealstracker.sources.vtex.VtexGrocerySource
import com.luis.dealstracker.sources.pricesmart.PriceSmartSource
import com.luis.dealstracker.sources.vtex.VtexSource
import com.luis.dealstracker.web.routes
import com.luis.dealstracker.web.trackingSources
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import com.luis.dealstracker.verify.AmazonBrowser
import com.luis.dealstracker.verify.AmazonBrowserSettings
import com.luis.dealstracker.verify.AmazonChecks
import com.luis.dealstracker.verify.summarize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

/**
 * How often the poller checks whether its next cycle is due.
 *
 * Short on purpose. This is not the poll interval -- it is the granularity with which an
 * overdue poll is noticed, which is what makes the loop survive the machine sleeping.
 */
private const val POLL_TICK_MILLIS = 60_000L

/** How often the scheduled grocery crawls check whether a window's minute has come. */
private const val SCHEDULE_TICK_MILLIS = 5 * 60_000L

fun main(args: Array<String>) {
    val projectDir = File(System.getProperty("user.dir"))
    // Before anything can create a Playwright: see pinPlaywrightDriverDir for why not the system temp.
    com.luis.dealstracker.verify.pinPlaywrightDriverDir(projectDir)
    // The file as written. `app`, below, is this with the Config tab's overrides laid over it.
    val fileApp = AppConfig.load(projectDir)

    // Lazy because the registry below needs it before the database is connected: the watches'
    // Amazon adapter reads their searches at fetch time, long after `Db.connect`.
    val watches by lazy { WatchRepository(Db.dataSource) }
    val disabledSearches by lazy { com.luis.dealstracker.db.DisabledSearchRepository(Db.dataSource) }

    val registry = SourceRegistry(
        listOf(
            SlickdealsSource(),
            VtexSource(),
            // The same stores' grocery aisles, priced at one physical store (Laureles) through
            // Intelligent Search rather than at the national catalogue price.
            VtexGrocerySource(recordBanners = { host, banners -> DealRepository(Db.dataSource).recordBanners(host, banners) }),
            // PriceSmart's food catalogue, priced at one warehouse club. Not VTEX -- Bloomreach Discovery
            // behind the site's own API -- but its rows go through the same grocery tab.
            PriceSmartSource(),
            // Serves homecenter.com.co and falabella.com.co: same Next.js build, same product
            // record shape, so the two stores differ only in config.
            FalabellaNextSource(),
            // Both are platform adapters, so the next retailer on either is config only.
            ShopifySource(),
            WooCommerceSource(),
            PrestashopSource(),
            AlgoliaSource(),
            MercadoLibreSource(),
            // Queries amazon.com directly for specific items in a specific size, which the
            // Slickdeals feed cannot do -- it carries whatever the community posted.
            AmazonSource { disabledSearches.disabled(it) },
            // The same site searched for what the watches ask for -- a TV, a fridge -- rather than
            // for clothing in one size. Its terms are each watch's own `amazonTerms`.
            AmazonWatchSource { watches.amazonSearches() },
            // Rappi has no adapter: services.rappi.com.co does not resolve and its
            // robots.txt disallows /api, /api-services and /base-api. The provider is
            // present in sources.yaml with enabled:false so this is a config change,
            // not a code change, once an approach exists.
        ),
    )

    // Fail at boot on a typo'd provider type rather than producing an empty feed.
    registry.validate(fileApp.providers).forEach { println("[config] $it") }

    Db.connect(fileApp.db)
    try {
        Db.migrate()
    } catch (e: Exception) {
        System.err.println(
            "[db] migration failed: ${e.message}\n" +
                "Is Postgres running? Start it with:  docker compose up -d",
        )
        throw e
    }

    // The Config tab's overrides (`cfg.*` in app_settings) over sources.yaml. Boot-time readers see them
    // through `app`; the job loops read `LiveConfig` on every tick, so a schedule change applies at once.
    val bootSettings = SettingsRepository(Db.dataSource)
    LiveConfig.set(fileApp, bootSettings.withPrefix(ConfigOverrides.PREFIX))
    HeldCards.current = SettingsRepository.heldCards(bootSettings.get(SettingsRepository.HELD_CARDS))
    val app = LiveConfig.currentOr(fileApp)
    fun live() = LiveConfig.currentOr(app)

    val repo = DealRepository(Db.dataSource, app.defaults.feedRotationHours)
    val http = PoliteHttp(app.defaults.userAgent, app.defaults.perHostDelayMillis)
    // The day's USD->COP rate for comparing watch candidates. Refreshed once per poll; read from
    // cache everywhere else, so rendering a watch page never waits on datos.gov.co.
    val rates = ExchangeRates(http, java.math.BigDecimal.valueOf(app.defaults.usdCopRate))
    val categorizer = Categorizer.load(projectDir)
    // Watch terms are injected rather than fetched by ingest, so a watch can steer what the
    // adapters go looking for without ingest knowing where watches are stored.
    // Rung after a crawl of a tracked source; the loop that asks Claude for garment types listens.
    val typeAsks = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    val ingest = IngestService(
        repo, registry, app, http, categorizer,
        liveApp = ::live,
        watchTerms = { watches.activeSearchTerms() },
        linkWatchDeals = { watches.linkSourced(it) },
        // A shelf crawl may bring a pinned product's copy at another store for the first time: it is
        // pinned too, so Pinned shows it at whichever store is being bought at.
        afterCrawl = { provider ->
            // New tracked rows may have a title that names no garment: ask about them (see TypeClassifier).
            if (provider.id in trackingSources(live())) typeAsks.trySend(Unit)
            com.luis.dealstracker.web.shelfSectionOf(live(), provider.id)?.let { section ->
                val n = GroceryRepository(Db.dataSource).inheritPins(com.luis.dealstracker.web.grocerySources(live(), section))
                if (n > 0) println("[${provider.id}] $n store copies of pinned products pinned too")
            }
        },
    )
    // Env override on top of defaults.httpPort, so a second copy can run alongside the usual
    // one -- a worktree or a branch under test -- without editing committed config and having
    // to remember to put it back. Resolved here rather than at the server, because a
    // notification needs the same value to link back to a watch.
    val port = System.getenv("DEALS_HTTP_PORT")?.toIntOrNull() ?: app.defaults.httpPort
    val promoRepo = com.luis.dealstracker.promo.PromoRepository(Db.dataSource)
    runCatching { promoRepo.refresh() }.onFailure { println("[promo] load failed: ${it.message}") }
    // Something is wrong and needs a person: a desktop notice and a post to the health channel.
    val opsAlert: (String, String) -> Unit = { title, body ->
        com.luis.dealstracker.notify.Notifier.notify(title, body, openUrl = "http://localhost:$port/config#health", group = "ops")
        (live().discordHealthWebhook ?: live().discordWatchesWebhook)?.let {
            com.luis.dealstracker.notify.DiscordWebhook(it).send(title, com.luis.dealstracker.notify.fitDescription(body.lines()), "Deals Tracker · /config", color = 0xE67E22)
        }
    }
    val ops = com.luis.dealstracker.ops.OpsJobs(projectDir, repo, SettingsRepository(Db.dataSource), ::live, alert = opsAlert)
    // Every Amazon browser check goes through the one long-lived browser (browser/BrowserWorker). The worker
    // itself is started below, and only by the copy that polls; this is how the jobs reach it.
    val amazonChecks = AmazonChecks(repo, { AmazonBrowser.get(amazonBrowserSettings(live())) }, { verifyConfig(live()) })
    val watchService = WatchService(
        watches, baseUrl = "http://localhost:$port", fx = rates::current,
        digest = { live().defaults.watchDigestTimes.isNotEmpty() },
        // Read per run, so ticking a card on the Config tab applies from the next cycle.
        heldCards = { HeldCards.current },
    )
    val watchDigest = com.luis.dealstracker.notify.WatchDigest(
        watches, SettingsRepository(Db.dataSource), { live().defaults.watchDigestTimes }, baseUrl = "http://localhost:$port",
        discord = app.discordWatchesWebhook?.let { com.luis.dealstracker.notify.DiscordWebhook(it) },
    )
    // Items tracked by pasted URL. Refreshed every poll alongside the searches: an un-refreshed row
    // is retired by deactivateStale after 48h and silently vanishes from the tab, which reads as
    // "the item stopped existing" rather than "the app stopped looking".
    val manualItems = ManualItemRepository(Db.dataSource)
    initAppLanguage()
    val manualService = ManualItemService(repo, manualItems, app, http, categorizer)

    val fetchOnce = args.contains("--fetch-once")
    val onlySource = args.firstOrNull { it.startsWith("--source=") }?.substringAfter("=")

    // Reads the Exito cart credentials from a signed-in browser profile. Without --save it only reports.
    if (args.contains("--exito-session")) {
        com.luis.dealstracker.exito.ExitoSessionProbe(
            headless = args.contains("--headless"),
            save = if (args.contains("--save")) SettingsRepository(Db.dataSource) else null,
            dropLoginFirst = args.contains("--drop-login"),
            openCartId = if (args.contains("--open-saved-cart")) SettingsRepository(Db.dataSource).get(SettingsRepository.EXITO_CART_ID) else null,
            renew = args.contains("--renew"),
        ).run()
        http.close()
        return
    }

    // Reads the Exito account's orders now instead of waiting for the next scheduled read.
    if (args.contains("--sync-exito-orders")) {
        println(kotlinx.coroutines.runBlocking { exitoOrderSync(app, http).sync() })
        http.close()
        return
    }

    if (args.contains("--verify-co-shipping")) {
        val limit = args.firstOrNull { it.startsWith("--limit=") }?.substringAfter("=")?.toIntOrNull()
            ?: app.defaults.coShippingBatchSize
        // The running app owns the Amazon profile's browser. Ask it to queue the batch rather than fight it
        // for the profile; only with the app down does this process open a browser of its own.
        val viaApp = askAppToVerify(port, limit)
        if (viaApp != null) {
            println("[verify] the app is running, so its browser does the checks: $viaApp")
            http.close()
            return
        }
        val headless = args.contains("--headless")
        val worker = AmazonBrowser.get(amazonBrowserSettings(app).copy(headless = headless))
        val checks = AmazonChecks(repo, { worker }, { verifyConfig(app, headless = headless) })
        val (queued, total) = checks.feed(limit, "verify")
        if (queued == 0) {
            println("[verify] nothing to check (all decided, MANUAL, or still in backoff)")
        } else {
            // Waits for the batch, but not for a browser that cannot start at all.
            while (!total.isDone) {
                Thread.sleep(2_000)
                val st = worker.status()
                if (st.state == com.luis.dealstracker.browser.WorkerState.DOWN && st.launches == 0) {
                    println("[verify] ${st.reason}")
                    break
                }
                if (st.state == com.luis.dealstracker.browser.WorkerState.NEEDS_HUMAN) {
                    println("[verify] waiting for you in the Chrome window: ${st.reason}")
                    Thread.sleep(15_000)
                }
            }
            total.getNow(null)?.let { println("\n${summarize(it)}") }
            repo.coShippingStats().forEach { (k, v) -> println("  ${k.padEnd(18)} $v") }
        }
        worker.stop()
        http.close()
        return
    }

    // Evaluates every watch now rather than waiting for the next hourly poll. `--dry-run`
    // prints what would be announced without writing the ledger or showing a banner, which
    // is how you tune a watch's floor and exclusions without being notified twenty times.
    if (args.contains("--check-watches")) {
        runBlocking { rates.refresh() }
        val reports = watchService.runAll(dryRun = args.contains("--dry-run"))
        if (reports.isEmpty()) println("no enabled watches. Add one at http://localhost:$port/watches")
        reports.forEach { println(it.summary()) }
        http.close()
        return
    }

    // Sends the watch digest now, ignoring its daily slots. `--dry-run` prints the banner and the ranking.
    if (args.contains("--watch-digest")) {
        println(watchDigest.runNow(dryRun = args.contains("--dry-run")))
        http.close()
        return
    }

    // Builds the pinned-on-sale posts now, ignoring the daily slots. `--dry-run` prints them instead of
    // sending. See docs/pinned-notifications.md.
    if (args.contains("--notify-pinned")) {
        val alerts = com.luis.dealstracker.notify.PinnedAlerts(
            app, repo, GroceryRepository(Db.dataSource), manualItems, SettingsRepository(Db.dataSource),
        )
        alerts.runNow(dryRun = args.contains("--dry-run")).forEach(::println)
        http.close()
        return
    }

    // Reads specification tables off Falabella/Homecenter product pages for watched products. The poll
    // does a small batch each cycle; this drains the backlog on demand, optionally for one watch.
    if (args.contains("--fetch-specs")) {
        val limit = args.firstOrNull { it.startsWith("--limit=") }?.substringAfter("=")?.toIntOrNull() ?: 100
        val watchId = args.firstOrNull { it.startsWith("--watch=") }?.substringAfter("=")?.toLongOrNull()
        val job = SpecPageJob(Db.dataSource, http, app.providers.filter { it.enabled && it.type == "falabella-next" }.map { it.id })
        println(runBlocking { job.run(limit, watchId) }.summary())
        http.close()
        return
    }

    if (args.contains("--recategorize")) {
        recategorize(repo, categorizer, showOther = args.contains("--show-other"))
        http.close()
        return
    }

    if (args.contains("--purge-old")) {
        purgeOld(
            repo, app,
            dryRun = args.contains("--dry-run"),
            includeUndated = args.contains("--include-undated"),
            onlySource = onlySource,
        )
        http.close()
        return
    }

    // Thins old price readings that repeat their predecessor. `--dry-run` counts without deleting;
    // `--days=N` overrides `defaults.pruneHistoryAfterDays`. Back the table up before a first real run.
    if (args.contains("--prune-history")) {
        val days = args.firstOrNull { it.startsWith("--days=") }?.substringAfter("=")?.toIntOrNull()
            ?: app.defaults.pruneHistoryAfterDays
        if (days <= 0) {
            println("pruning is off (pruneHistoryAfterDays = ${app.defaults.pruneHistoryAfterDays}); pass --days=N")
        } else {
            println(HistoryPruner(Db.dataSource).run(days, dryRun = args.contains("--dry-run")).summary())
        }
        http.close()
        return
    }

    if (args.contains("--purge-excluded")) {
        purgeExcluded(repo, ingest, app, dryRun = args.contains("--dry-run"), onlySource = onlySource)
        http.close()
        return
    }

    if (fetchOnce) {
        runBlocking {
            val providers = app.enabledProviders.filter { onlySource == null || it.id == onlySource }
            if (providers.isEmpty()) {
                println(
                    "no enabled provider matches ${onlySource ?: "(any)"}. " +
                        "Enabled: ${app.enabledProviders.map { it.id }}",
                )
            }
            providers.forEach { provider ->
                runCatching { ingest.run(provider) }
                    .onFailure { println("[${provider.id}] FAILED: ${it.message}") }
            }
            // `runAll` does this itself; this path drives providers one at a time, so the
            // drift check would otherwise never fire for a --fetch-once run.
            ingest.reportCategoryDrift()
        }
        http.close()
        return
    }

    val scope = CoroutineScope(SupervisorJob())
    // A second copy under test shares the live database; if it polled too, every store would be
    // crawled twice. DEALS_NO_POLLER=1 serves the UI and nothing else.
    val pollerEnabled = System.getenv("DEALS_NO_POLLER") != "1"
    if (!pollerEnabled) println("[poller] disabled by DEALS_NO_POLLER=1 -- serving the UI only")
    // The Amazon profile's browser opens now and stays open. Problems it cannot fix itself (it will not start,
    // Amazon wants a person, it keeps crashing or freezing, checks keep failing) go to the ops alert: a desktop
    // banner and the Discord health channel, once per incident and again when it clears.
    if (pollerEnabled) {
        // While idle the window rests on the app's /browser page instead of a blank tab or a stale product.
        val settings = amazonBrowserSettings(app).copy(idleUrl = "http://127.0.0.1:$port/browser")
        val worker = AmazonBrowser.create(settings, opsAlert)
        AmazonBrowser.install(worker)
        worker.start()
        Runtime.getRuntime().addShutdownHook(Thread { worker.stop() })
    }
    val falabellaSources = app.providers.filter { it.enabled && it.type == "falabella-next" }.map { it.id }

    // Hourly poll lives inside the app process rather than a separate cron entry
    // point, so the UI can also trigger a refresh on demand.
    if (pollerEnabled) scope.launch {
        var cycle = 0
        // First cycle is due immediately; every later one is scheduled off wall-clock time.
        var dueAt = System.currentTimeMillis()

        while (true) {
            // A wall-clock deadline checked on a short tick, NOT one delay() spanning the
            // whole interval. A single long delay does not survive the laptop sleeping: six
            // hours of wall clock produced exactly one poll cycle, while Hikari logged the
            // missing time as "clock leap detected" with deltas up to 1h27m. Verification
            // was never broken -- the loop meant to drive it simply was not ticking.
            //
            // Sleeping in short hops instead means a machine that wakes up finds the poll
            // already overdue and runs it at once, rather than waiting out the remainder of
            // a timer that stopped advancing.
            while (System.currentTimeMillis() < dueAt) {
                delay(POLL_TICK_MILLIS)
            }
            // Measured from the start of the work, so a slow cycle does not push the next
            // one progressively later. An overrun simply makes the next cycle due at once.
            // Read each cycle, so an interval changed on the Config tab applies from the next one.
            val intervalMillis = live().defaults.pollIntervalMinutes * 60_000
            val everyN = live().defaults.coShippingEveryNPolls
            val overdueBy = System.currentTimeMillis() - dueAt
            dueAt = System.currentTimeMillis() + intervalMillis
            if (overdueBy > intervalMillis) {
                // Worth saying out loud: it means the process was suspended, and it is the
                // signal that distinguishes "asleep" from "broken" in the log.
                println("[poller] cycle was overdue by ${overdueBy / 60_000}m — machine likely slept")
            }

            runCatching { ingest.runAll() }
                .onFailure { println("[poller] cycle failed: ${it.message}") }

            // After the searches, so a long manual list cannot starve discovery. Wrapped for the
            // same reason every other phase is: one failing item must not stop the cycle.
            // Skips anything a search already fetched this cycle -- otherwise an item that is both
            // manually tracked and returned by a search gets two observations seconds apart, which
            // reads as a price oscillating when nothing moved.
            runCatching {
                manualService.refreshAll(repo.recentlyObservedAsins("amazon"))
            }.onFailure { println("[manual] refresh failed: ${it.message}") }

            // Every cycle, not every Nth: a watch is only as fresh as the observations it
            // scores, and unlike the browser-based shipping verifier this costs one query
            // per watch and no network at all. Wrapped because a broken watch must never
            // stop deals being fetched.
            rates.refresh()
            runCatching { watchService.runAll() }
                .onFailure { println("[watch] evaluation failed: ${it.message}") }

            // A small batch of product pages per cycle, for watched Falabella/Homecenter items whose
            // specs are on the page and nowhere else. Quiet when there is nothing to read.
            if (app.defaults.specPageBatch > 0) {
                runCatching {
                    val report = SpecPageJob(Db.dataSource, http, falabellaSources).run(app.defaults.specPageBatch)
                    if (report.tried > 0) println(report.summary())
                }.onFailure { println("[specs] cycle failed: ${it.message}") }
            }

            // Counted even when the fetch failed: a failed fetch does not make the
            // already-stored backlog any less worth verifying.
            cycle++
            if (everyN > 0 && cycle % everyN == 0) {
                verifyPeriodically(amazonChecks, live())
            }
        }
    }

    // Weekly thinning of old price history. Due-ness comes from a timestamp in app_settings rather than
    // a timer, so a restart neither skips a week nor runs it again at once, and a Mac that slept through
    // the week catches up on its next tick. Delayed after boot so it never competes with startup.
    if (pollerEnabled) {
        scope.launch {
            val settings = SettingsRepository(Db.dataSource)
            delay(10 * 60_000L)
            while (true) {
                runCatching {
                    val d = live().defaults
                    val last = settings.get(SettingsRepository.HISTORY_PRUNED_AT)?.let { Instant.parse(it) }
                    // 0 days turns pruning off, checked per tick so the Config tab can turn it back on.
                    if (d.pruneHistoryAfterDays > 0 && pruneDue(last, Instant.now(), d.pruneHistoryEveryDays)) {
                        val report = withContext(Dispatchers.IO) {
                            HistoryPruner(Db.dataSource).run(d.pruneHistoryAfterDays, dryRun = false)
                        }
                        settings.set(mapOf(SettingsRepository.HISTORY_PRUNED_AT to Instant.now().toString()))
                        println("[prune] ${report.summary()}")
                    }
                }.onFailure { println("[prune] failed: ${it.message}") }
                delay(30 * 60_000L)
            }
        }
    }

    // The app watching itself: the nightly database dump, and an alert when a source stops returning
    // anything. Both on the 5-minute tick, with their state in app_settings (see ops.OpsJobs).
    if (pollerEnabled) scope.launch {
        // Let the first poll cycle land before judging any source.
        delay(10 * 60_000L)
        while (true) {
            withContext(Dispatchers.IO) {
                runCatching { ops.backupIfDue()?.let(::println) }.onFailure { println("[backup] failed: ${it.message}") }
                runCatching { ops.checkHealth()?.let(::println) }.onFailure { println("[health] failed: ${it.message}") }
            }
            delay(SCHEDULE_TICK_MILLIS)
        }
    }

    // Payment-promo reminders (V37): a banner and a Discord post on the promo day and the day before,
    // listing the pinned and tracked items that qualify. Remembered in app_settings like the digest.
    if (pollerEnabled) scope.launch {
        val promoNotifier = com.luis.dealstracker.promo.PromoNotifier(
            Db.dataSource, promoRepo, SettingsRepository(Db.dataSource), baseUrl = "http://localhost:$port",
            send = { title, lines ->
                val banner = com.luis.dealstracker.notify.Notifier.notify(
                    title, lines.first(), openUrl = "http://localhost:$port/config#promos", group = "promo",
                )
                val hook = live().discordPromosWebhook ?: live().discordWatchesWebhook
                val posted = hook?.let {
                    com.luis.dealstracker.notify.DiscordWebhook(it).send(title, com.luis.dealstracker.notify.fitDescription(lines), "Deals Tracker · /config", color = 0xF1C40F)
                } ?: false
                banner || posted
            },
        )
        while (true) {
            withContext(Dispatchers.IO) {
                runCatching {
                    com.luis.dealstracker.i18n.I18n.with(com.luis.dealstracker.i18n.AppLanguage.current) { promoNotifier.runDue() }.forEach(::println)
                }.onFailure { println("[promo] failed: ${it.message}") }
            }
            delay(SCHEDULE_TICK_MILLIS)
        }
    }

    // The scheduled grocery crawls, on their own short tick. Separate from the hourly loop above so a
    // 40-minute run window cannot fall between two hourly polls, and so a 6-minute crawl never delays
    // the rest of the cycle. `runScheduled` does nothing unless a window's chosen minute has passed.
    if (pollerEnabled) scope.launch {
        val groceries = GroceryRepository(Db.dataSource)
        while (true) {
            runCatching { ingest.runScheduled() }.onFailure { println("[schedule] failed: ${it.message}") }
            // Rebuilds the stored usual prices when the date has turned (V28); a no-op the rest of the day.
            runCatching { groceries.refreshUsualPrices().takeIf { it > 0 }?.let { println("[groceries] usual prices refreshed for $it rows") } }
                .onFailure { println("[groceries] usual-price refresh failed: ${it.message}") }
            delay(SCHEDULE_TICK_MILLIS)
        }
    }

    // The watch digest: one banner for every watch's alerts at defaults.watchDigestTimes. Due-ness is
    // remembered in app_settings like the pinned posts', so a restart neither repeats nor skips one.
    // Always ticking: with no times set `runDue` sends nothing, and the Config tab can set some at any time.
    if (pollerEnabled) scope.launch {
        while (true) {
            withContext(Dispatchers.IO) {
                runCatching { watchDigest.runDue()?.let(::println) }.onFailure { println("[watch-digest] failed: ${it.message}") }
            }
            delay(SCHEDULE_TICK_MILLIS)
        }
    }

    // The Discord posts of pinned items on sale. Groceries go at the configured times: due-ness is the latest
    // time already passed and not yet recorded in app_settings, so a restart neither repeats nor skips a post.
    // Tracked items are announced on the tick after they are first seen on sale (tracked_alerts, V44).
    if (pollerEnabled) scope.launch {
        val alerts = com.luis.dealstracker.notify.PinnedAlerts(
            app, repo, GroceryRepository(Db.dataSource), manualItems, SettingsRepository(Db.dataSource),
            timesFn = { live().defaults.pinnedAlertTimes },
            trackedAlerts = com.luis.dealstracker.notify.TrackedAlertRepository(Db.dataSource),
        )
        while (true) {
            withContext(Dispatchers.IO) {
                runCatching { alerts.runDue().forEach(::println) }.onFailure { println("[pinned-alerts] failed: ${it.message}") }
            }
            delay(SCHEDULE_TICK_MILLIS)
        }
    }

    // Renews the Exito login at the start of the day, headless, from the profile's 30-day refresh token, so the
    // cart button keeps working without a paste. Shares the Chrome profile lock; a busy slot just waits a turn.
    if (pollerEnabled) scope.launch {
        val exitoSettings = SettingsRepository(Db.dataSource)
        var lastAttempt: java.time.Instant? = null
        var alertedOn: java.time.LocalDate? = null
        var warnedEndingOn: java.time.LocalDate? = null
        var signInGone = false
        while (true) {
            // Days before the 30-day sign-in ends, once a day: signing in again then costs nothing, after it the
            // cart button is already down.
            runCatching {
                val ends = exitoSettings.get(SettingsRepository.EXITO_SIGNIN_ENDS)?.let(java.time.Instant::parse)
                val today = java.time.LocalDate.now()
                if (warnedEndingOn != today && com.luis.dealstracker.exito.signInEndingSoon(ends, java.time.Instant.now())) {
                    warnedEndingOn = today
                    val (title, body) = com.luis.dealstracker.exito.signInEndingAlert(ends!!, java.time.ZoneId.systemDefault())
                    opsAlert(title, body)
                }
            }
            val due = runCatching {
                com.luis.dealstracker.exito.renewalDue(
                    java.time.Instant.now(), exitoSettings.get(SettingsRepository.EXITO_COOKIE), lastAttempt, java.time.ZoneId.systemDefault(),
                )
            }.getOrDefault(false)
            if (due) {
                val ran = withContext(Dispatchers.IO) {
                    runCatching {
                        println("[exito] renewing the login for the day")
                        val probe = com.luis.dealstracker.exito.ExitoSessionProbe(headless = true, save = exitoSettings, renew = true)
                        probe.run().also { signInGone = probe.signInGone }
                    }.onFailure { println("[exito] daily login renewal failed: ${it.message}") }.getOrDefault(true)
                }
                // A run turned away by a busy profile did nothing, so it is not an attempt: the next tick
                // (15 minutes) tries again, not the next hour.
                if (ran) {
                    lastAttempt = java.time.Instant.now()
                    // Said once a day, on the first run that leaves yesterday's login in place: found here, not
                    // at the cart button. The hourly retries carry on quietly.
                    val today = java.time.LocalDate.now()
                    val stillOld = runCatching {
                        com.luis.dealstracker.exito.renewalDue(java.time.Instant.now(), exitoSettings.get(SettingsRepository.EXITO_COOKIE), null, java.time.ZoneId.systemDefault())
                    }.getOrDefault(false)
                    val runningOut = runCatching {
                        com.luis.dealstracker.exito.loginRunningOut(exitoSettings.get(SettingsRepository.EXITO_COOKIE), java.time.Instant.now())
                    }.getOrDefault(true)
                    if (stillOld && runningOut && alertedOn != today) {
                        alertedOn = today
                        runCatching {
                            val (title, body) = com.luis.dealstracker.exito.renewalFailedAlert(signInGone)
                            opsAlert(title, body)
                        }
                    }
                }
            }
            delay(15 * 60_000L)
        }
    }

    // Reads each search-found item's own page for its size and price, faster than the poll's drip while
    // a backlog exists. It only queues them: the shared Amazon browser reads them at one pace for all, so it
    // can no longer collide with the poll's checks or a click. Quiet once nothing is left to check.
    if (pollerEnabled && app.defaults.pageCleanupBatch > 0) {
        scope.launch {
            delay(5 * 60_000L)
            while (true) {
                val blocked = pageCleanupOnce(amazonChecks, repo, live())
                delay(if (blocked) 60 * 60_000L else app.defaults.pageCleanupEveryMinutes.coerceAtLeast(5) * 60_000L)
            }
        }
    }

    // Questions go to the local `claude` CLI on the operator's own login -- see ClaudeCli for why
    // not the API. Its working directory is an empty folder under build/, so its session files are
    // filed apart from this repo's own Claude Code history.
    val claudePath = ClaudeCli.resolveExecutable(app.defaults.askClaudePath)
    val ask = AskService(
        ClaudeCli(
            executable = claudePath,
            workDir = File(projectDir, "build/ask"),
            model = app.defaults.askModel,
            effort = app.defaults.askEffort,
            maxBudgetUsd = app.defaults.askMaxBudgetUsd,
            systemPrompt = SYSTEM_PROMPT,
        ),
        maxRows = app.defaults.askMaxRows,
        historyRows = app.defaults.askHistoryRows,
    )
    println("[ask] using $claudePath, model ${app.defaults.askModel}, effort ${app.defaults.askEffort}")

    // The cart button is Exito Laureles only; its seller is that store's own, read from config so the
    // two cannot drift apart.
    val laureles = app.providers.firstOrNull { it.id == com.luis.dealstracker.exito.EXITO_CART_SOURCE }
    // Which Exito the button buys at: Laureles until the switch on Pinned says otherwise. Each store's
    // seller is read from its own provider in config, so the cart and the crawl cannot drift apart.
    com.luis.dealstracker.exito.MyCartStore.current =
        com.luis.dealstracker.exito.CartStore.of(SettingsRepository(Db.dataSource).get(SettingsRepository.EXITO_STORE))
    println("[exito-cart] buying at ${com.luis.dealstracker.exito.MyCartStore.current.label}")
    val exitoCart = com.luis.dealstracker.exito.ExitoCart(
        http,
        SettingsRepository(Db.dataSource),
        baseUrl = laureles?.baseUrl ?: "https://www.exito.com",
        seller = laureles?.options?.get("regionSeller") ?: "exitocol037",
        store = { com.luis.dealstracker.exito.MyCartStore.current },
        sellerOf = { store ->
            app.providers.firstOrNull { it.id in store.sources }?.options?.get("regionSeller")?.takeIf { it.isNotBlank() } ?: store.seller
        },
    )

    // What was bought: the tracker's Exito cart, read every 30 minutes and right after a cart-button add.
    val purchaseLog = com.luis.dealstracker.agent.PurchaseLog(Db.dataSource, exitoCart, SettingsRepository(Db.dataSource))
    if (pollerEnabled) scope.launch {
        while (true) {
            runCatching { purchaseLog.syncExitoCart()?.let(::println) }.onFailure { println("[purchases] failed: ${it.message}") }
            delay(30 * 60_000L)
        }
    }

    // What was ordered: the account's own order history, which also sees orders placed from the phone
    // app's cart. Starts a few minutes after boot, so a restart loop does not hammer the endpoint.
    val exitoOrders = exitoOrderSync(app, http)
    if (pollerEnabled) scope.launch {
        delay(3 * 60_000L)
        while (true) {
            val hours = live().defaults.exitoOrdersEveryHours
            if (hours > 0) runCatching { println(exitoOrders.sync()) }.onFailure { println("[exito-orders] failed: ${it.message}") }
            delay((if (hours > 0) hours * 60L else 60L) * 60_000L)
        }
    }

    // The agents' window on the data: an MCP server on 127.0.0.1:8091 only, a port the Cloudflare tunnel
    // (which forwards 8080) does not reach, behind the token in .mcp-token. See agent.McpHttp.
    // The read-only role is set up only once the port is ours: a second copy (DEALS_HTTP_PORT=8081) finds
    // 8091 taken and must not reset the role's password under the first copy's pool.
    var agentDb: com.luis.dealstracker.agent.AgentDb? = null
    var mcpStarted = false
    val agentTools = com.luis.dealstracker.agent.AgentTools(Db.dataSource, { agentDb }, GroceryRepository(Db.dataSource), ::live)
    // The order agent's carts, and its tools: the only ones besides `suggest` that change anything.
    val agentOrders = com.luis.dealstracker.agent.OrderRepository(Db.dataSource)
    val orderTools = com.luis.dealstracker.agent.OrderTools(Db.dataSource, GroceryRepository(Db.dataSource), agentOrders, exitoCart, ::live)
    runCatching {
        val token = com.luis.dealstracker.agent.mcpToken(File(projectDir, ".mcp-token"))
        com.luis.dealstracker.agent.startMcpServer(com.luis.dealstracker.agent.McpServer(agentTools.tools() + orderTools.tools(), log = ::println), token)
        agentDb = runCatching { com.luis.dealstracker.agent.AgentDb.ensure(Db.dataSource, fileApp.db) }
            .onFailure { println("[mcp] read-only role not set up, the sql tool is off: ${it.message}") }.getOrNull()
        println("[mcp] http://${com.luis.dealstracker.agent.MCP_HOST}:${com.luis.dealstracker.agent.MCP_PORT}/mcp (token in .mcp-token)")
        mcpStarted = true
    }.onFailure { println("[mcp] not started (another copy has the port?): ${it.message}") }

    // The grocery agent: `claude -p` on the Claude Code login, every morning after the crawl, with only
    // the MCP tools above. It runs from a folder outside the repo (see agent.AgentRunner). Only the copy
    // that owns the MCP server runs it, so a second copy never doubles the morning's suggestions.
    val agentRuns = com.luis.dealstracker.agent.AgentRunRepository(Db.dataSource)
    runCatching { agentRuns.failAbandoned() }
    val agentJobs = com.luis.dealstracker.agent.AgentJobs(
        com.luis.dealstracker.agent.AgentRunner(
            ClaudeCli.resolveExecutable(app.defaults.askClaudePath),
            File(System.getProperty("user.home"), "Library/Application Support/deals-tracker/agents"),
            token = { com.luis.dealstracker.agent.mcpToken(File(projectDir, ".mcp-token")) },
            runs = agentRuns,
        ),
        agentRuns, ::live, lang = { com.luis.dealstracker.i18n.AppLanguage.current },
        notify = { title, lines ->
            com.luis.dealstracker.notify.Notifier.notify(title, lines.firstOrNull().orEmpty(), openUrl = "http://localhost:$port/groceries#suggestions", group = "agent")
            (live().discordAgentsWebhook ?: live().discordGroceriesWebhook ?: live().discordWatchesWebhook)?.let {
                com.luis.dealstracker.notify.DiscordWebhook(it).send(title, com.luis.dealstracker.notify.fitDescription(lines), "Deals Tracker · grocery agent", color = 0x2ECC71)
            }
        },
        baseUrl = "http://localhost:$port",
        orders = agentOrders,
        notifyOrder = { title, lines ->
            com.luis.dealstracker.notify.Notifier.notify(title, lines.firstOrNull().orEmpty(), openUrl = "http://localhost:$port${com.luis.dealstracker.agent.ORDER_PANEL_PATH}", group = "agent")
            (live().discordAgentsWebhook ?: live().discordGroceriesWebhook ?: live().discordWatchesWebhook)?.let {
                com.luis.dealstracker.notify.DiscordWebhook(it).send(title, com.luis.dealstracker.notify.fitDescription(lines), "Deals Tracker · order agent", color = 0x2ECC71)
            }
        },
        // The phone opens the post's link through the tunnel, whose address changes; cloudflared logs it.
        publicUrl = { runCatching { com.luis.dealstracker.agent.tunnelUrl(File(projectDir, "logs/tunnel.log").readText()) }.getOrNull() },
        // Orders are read every 12 hours; the agent reads them right before it judges yesterday's cart.
        beforeOrderRun = { kotlinx.coroutines.runBlocking { println(exitoOrders.sync()) } },
        // The cart just filled is the one to pay, so Pinned's 🛒 buys at its store from now on.
        followCart = { store ->
            com.luis.dealstracker.exito.MyCartStore.switchTo(store) { SettingsRepository(Db.dataSource).set(mapOf(SettingsRepository.EXITO_STORE to it.key)) }
        },
    )
    if (pollerEnabled && mcpStarted) scope.launch {
        delay(2 * 60_000L)
        while (true) {
            withContext(Dispatchers.IO) {
                runCatching { agentJobs.tick()?.let(::println) }.onFailure { println("[agent] failed: ${it.message}") }
            }
            delay(SCHEDULE_TICK_MILLIS)
        }
    }

    // Bound to this Mac only. The phone reaches the app through the Cloudflare tunnel, which connects
    // from here, so nothing on the Wi-Fi needs it. DEALS_HTTP_HOST=0.0.0.0 opens it again.
    // Pinned groceries are filed under an aisle by Claude, once each: every unfiled one shortly after
    // boot (which is also how the pins made before V45 get theirs), then whenever something is pinned,
    // and once a day for anything a failed call left behind. Never the unpinned shelf.
    val groceryRepo = GroceryRepository(Db.dataSource)
    // One classifier per shelf: the food aisles and the household ones are different lists, so each
    // gets its own prompt, its own providers' rows and its own work folder.
    fun aisleClassifier(
        name: String,
        section: com.luis.dealstracker.web.ShelfSection,
        prompt: String,
        names: List<String>,
    ): com.luis.dealstracker.ask.AisleClassifier {
        val cli = ClaudeCli(
            executable = claudePath,
            workDir = File(projectDir, "build/$name"),
            model = app.defaults.askModel,
            effort = app.defaults.askEffort,
            maxBudgetUsd = app.defaults.askMaxBudgetUsd,
            systemPrompt = prompt,
        )
        return com.luis.dealstracker.ask.AisleClassifier(
            pending = { groceryRepo.unfiledPinned(com.luis.dealstracker.web.grocerySources(app, section)) },
            save = groceryRepo::saveAisles,
            ask = { question ->
                val text = StringBuilder()
                val outcome = cli.run(question, java.util.UUID.randomUUID().toString(), resume = false) { text.append(it) }
                if (outcome.error != null) println("[$name] claude failed: ${outcome.error}")
                text.toString().takeIf { outcome.error == null && it.isNotBlank() }
            },
            aisles = names,
        )
    }
    val aisleClassifiers = listOf(
        "aisles" to aisleClassifier(
            "aisles", com.luis.dealstracker.web.ShelfSection.GROCERIES,
            com.luis.dealstracker.ask.AISLE_SYSTEM_PROMPT, com.luis.dealstracker.ask.GROCERY_AISLES,
        ),
        "household-aisles" to aisleClassifier(
            "household-aisles", com.luis.dealstracker.web.ShelfSection.HOUSEHOLD,
            com.luis.dealstracker.ask.HOUSEHOLD_AISLE_SYSTEM_PROMPT, com.luis.dealstracker.ask.HOUSEHOLD_AISLES,
        ),
    )
    val aislePins = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    scope.launch {
        if (pollerEnabled) delay(60_000L) else aislePins.receive()
        while (true) {
            // A few seconds' grace, so pinning five things in a row is one question rather than five.
            delay(15_000L)
            withContext(Dispatchers.IO) {
                aisleClassifiers.forEach { (name, classifier) ->
                    runCatching { classifier.run() }
                        .onSuccess { if (it.asked > 0) println("[$name] asked about ${it.asked} pinned product(s): ${it.filed} row(s) filed, ${it.moved} moved to another aisle, ${it.failedBatches} failed call(s)") }
                        .onFailure { println("[$name] failed: ${it.message}") }
                }
            }
            kotlinx.coroutines.withTimeoutOrNull(24 * 60 * 60_000L) { aislePins.receive() }
        }
    }

    // Tracked clothes whose title names no garment get their type from Claude, once each: at boot for
    // what is already there, then after every crawl of a tracked source.
    val typeClassifier = run {
        val cli = ClaudeCli(
            executable = claudePath,
            workDir = File(projectDir, "build/types"),
            model = app.defaults.askModel,
            effort = app.defaults.askEffort,
            maxBudgetUsd = app.defaults.askMaxBudgetUsd,
            systemPrompt = com.luis.dealstracker.ask.TYPE_SYSTEM_PROMPT,
        )
        com.luis.dealstracker.ask.AisleClassifier(
            pending = { com.luis.dealstracker.web.needingType(repo.untypedTracked(trackingSources(live()))) },
            save = repo::saveTypes,
            ask = { question ->
                val text = StringBuilder()
                val outcome = cli.run(question, java.util.UUID.randomUUID().toString(), resume = false) { text.append(it) }
                if (outcome.error != null) println("[types] claude failed: ${outcome.error}")
                text.toString().takeIf { outcome.error == null && it.isNotBlank() }
            },
            aisles = com.luis.dealstracker.ask.TRACKED_TYPES,
        )
    }
    scope.launch {
        if (pollerEnabled) delay(90_000L) else typeAsks.receive()
        while (true) {
            withContext(Dispatchers.IO) {
                runCatching { typeClassifier.run() }
                    .onSuccess { if (it.asked > 0) println("[types] asked about ${it.asked} tracked item(s) with no type in the title: ${it.filed} row(s) filed, ${it.failedBatches} failed call(s)") }
                    .onFailure { println("[types] failed: ${it.message}") }
            }
            typeAsks.receive()
        }
    }

    val host = System.getenv("DEALS_HTTP_HOST")?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
    println("[web] http://localhost:$port (listening on $host)")
    // Anyone not on this Mac -- the tunnel, or the Wi-Fi if the host is opened -- signs in with DEALS_PASSCODE.
    val gate = com.luis.dealstracker.web.TunnelGate(
        com.luis.dealstracker.web.PasscodeSource(File(projectDir, ".env")),
        com.luis.dealstracker.web.sessionSecret(File(projectDir, ".session-secret")),
    )
    embeddedServer(Netty, host = host, port = port) {
        routes(repo, watches, ingest, manualService, manualItems, app, categorizer, scope, ask, rates, groceryRepo, disabledSearches, com.luis.dealstracker.db.DailyChangeRepository(Db.dataSource), exitoCart, ops = ops, purchaseLog = purchaseLog, agents = if (mcpStarted) agentJobs else null, agentOrders = agentOrders, amazonChecks = if (pollerEnabled) amazonChecks else null, gate = gate, onGroceryPinned = { aislePins.trySend(Unit) })
    }.start(wait = true)
}

/**
 * Re-applies config/categories.yaml to every stored deal.
 *
 * Needed after editing the rules, and to backfill rows ingested before category_group
 * existed. `--show-other` lists what stayed unmatched, which is the feedback loop for
 * deciding whether a new rule is worth adding.
 */
private fun recategorize(repo: DealRepository, categorizer: Categorizer, showOther: Boolean) {
    val rows = repo.allForCategorization()
    val assignments = rows.map { (id, category, title) ->
        id to categorizer.categorize(category, title)
    }
    val updated = repo.setCategoryGroups(assignments)
    println("recategorized $updated deal(s)")

    repo.categoryGroupCounts().forEach { (group, count) ->
        println("  ${group.padEnd(20)} $count")
    }

    if (showOther) {
        val other = rows.filterIndexed { i, _ -> assignments[i].second == Categorizer.OTHER }
        println("\nuncategorised (${other.size}) -- add patterns to categories.yaml for any worth splitting out:")
        other.take(40).forEach { (_, _, title) -> println("    - ${title.take(88)}") }
        if (other.size > 40) println("    … and ${other.size - 40} more")
    }
}

/**
 * Deletes already-stored deals the source published longer ago than `maxAgeDays`.
 *
 * `--include-undated` also removes rows with no posted_at at all. Those are rows ingested
 * before the column existed; since page depth is now lower they will never be re-fetched
 * and so can never acquire a date.
 */
private fun purgeOld(
    repo: DealRepository,
    app: AppConfig,
    dryRun: Boolean,
    includeUndated: Boolean,
    onlySource: String?,
) {
    var total = 0
    app.providers
        .filter { onlySource == null || it.id == onlySource }
        .forEach { provider ->
            val maxAgeDays = provider.int("maxAgeDays", 0)
            if (maxAgeDays <= 0) return@forEach

            val stale = repo.staleByPostedAt(provider.id, maxAgeDays, includeUndated)
            if (stale.isEmpty()) {
                println("[${provider.id}] nothing older than ${maxAgeDays}d")
                return@forEach
            }
            println(
                "[${provider.id}] ${stale.size} deal(s) older than ${maxAgeDays}d" +
                    (if (includeUndated) " (including undated)" else ""),
            )
            stale.take(8).forEach { (_, title) -> println("    - ${title.take(84)}") }
            if (stale.size > 8) println("    … and ${stale.size - 8} more")

            if (dryRun) {
                println("[${provider.id}] --dry-run: nothing deleted")
            } else {
                total += repo.deleteDeals(stale.map { it.first })
                println("[${provider.id}] deleted ${stale.size} deal(s)")
            }
        }
    println(if (dryRun) "dry run complete" else "purged $total deal(s)")
}

/**
 * Deletes already-stored deals matching a provider's `excludeTitlePatterns`.
 *
 * Uses the exact same compiled patterns as ingest filtering, so a title that would be
 * rejected on fetch is also the one removed here — the two cannot drift apart.
 * Pass `--dry-run` to preview.
 */
private fun purgeExcluded(
    repo: DealRepository,
    ingest: IngestService,
    app: AppConfig,
    dryRun: Boolean,
    onlySource: String?,
) {
    var total = 0
    app.providers
        .filter { onlySource == null || it.id == onlySource }
        .forEach { provider ->
            val rules = ingest.exclusions(provider)
            if (rules.isEmpty) return@forEach

            val matches = repo.titlesFor(provider.id)
                .filter { (_, title, brand) -> rules.matches(title, brand) }
            if (matches.isEmpty()) {
                println("[${provider.id}] nothing to purge")
                return@forEach
            }

            println("[${provider.id}] ${matches.size} deal(s) match exclusion patterns:")
            matches.take(10).forEach { (_, title) -> println("    - ${title.take(88)}") }
            if (matches.size > 10) println("    … and ${matches.size - 10} more")

            if (dryRun) {
                println("[${provider.id}] --dry-run: nothing deleted")
            } else {
                val deleted = repo.deleteDeals(matches.map { it.first })
                println("[${provider.id}] deleted $deleted deal(s) and their price history")
                total += deleted
            }
        }
    println(if (dryRun) "dry run complete" else "purged $total deal(s)")
}

/**
 * Builds the verifier config from `defaults:` in sources.yaml.
 *
 * Shared by the CLI and the periodic run so the two cannot drift: the country and the
 * politeness delay are properties of Amazon, not of how the run was triggered. Only the
 * batch size and the wall-wait differ, and those are passed in.
 */
internal fun verifyConfig(
    app: AppConfig,
    headless: Boolean = false,
    batchSize: Int = app.defaults.coShippingBatchSize,
) = CoShippingConfig(
    country = app.defaults.coShippingCountry,
    batchSize = batchSize,
    delayMillis = app.defaults.coShippingDelayMillis,
    delayJitterMillis = app.defaults.coShippingDelayJitterMillis,
    maxPerRun = app.defaults.coShippingMaxPerRun,
    // The Tracked tab's own providers, so the tab and the queue's priority cannot drift apart.
    prioritySources = trackingSources(app),
    headless = headless,
    // The Amazon provider's selectors, so a corrected price selector reaches the page-price read too.
    amazonOptions = app.providers.firstOrNull { it.type == "amazon" }?.options.orEmpty(),
    pageRecheckDays = app.defaults.pageRecheckDays,
    pinnedPageRecheckHours = app.defaults.pinnedPageRecheckHours,
    shippingRecheckDays = app.defaults.shippingRecheckDays,
)

/**
 * The hourly shipping step: queues the poll's batch on the shared Amazon browser (see `AmazonChecks`).
 *
 * It no longer runs the checks itself, so it cannot take ingest down, hold a dispatcher, or collide with
 * the page cleanup over the profile. It only plans what is due and hands it over; the browser worker works
 * through the queue at its one pace and handles every browser failure itself.
 */
private suspend fun verifyPeriodically(checks: AmazonChecks, app: AppConfig) {
    withContext(Dispatchers.IO) {
        runCatching { checks.feed(app.defaults.coShippingPollBatch, "verify") }
            .onFailure { println("[verify] could not queue the automatic checks: ${it.message}") }
    }
}

/**
 * One page-cleanup round: queues the search-found items whose own page still needs reading. Quiet when
 * nothing is due. Always returns false now: a block pauses the shared browser, not this loop.
 */
private suspend fun pageCleanupOnce(checks: AmazonChecks, repo: DealRepository, app: AppConfig): Boolean =
    withContext(Dispatchers.IO) {
        runCatching {
            val sources = trackingSources(app)
            if (repo.pageCheckCandidates(
                    1, sources, recheckDays = app.defaults.pageRecheckDays,
                    pinnedRecheckHours = app.defaults.pinnedPageRecheckHours,
                    retireAfterHours = com.luis.dealstracker.verify.retireAfterHours(
                        app.providers.firstOrNull { it.type == "amazon" }?.options.orEmpty(),
                    ),
                ).isEmpty() &&
                repo.siblingRecoveryCandidates(1, sources).isEmpty()
            ) {
                return@runCatching false
            }
            checks.feed(app.defaults.pageCleanupBatch, "cleanup")
            false
        }.getOrElse {
            println("[cleanup] could not queue the page checks: ${it.message}")
            false
        }
    }

/** How the Amazon profile's browser runs, from config. */
internal fun amazonBrowserSettings(app: AppConfig) = AmazonBrowserSettings(
    profileDir = CoShippingConfig().profileDir,
    pauseMillis = app.defaults.coShippingDelayMillis,
    jitterMillis = app.defaults.coShippingDelayJitterMillis,
    maxProfileCacheMb = CoShippingConfig().maxProfileCacheMb,
)

/** Asks a running app on [port] to queue a verification batch. Its answer, or null when no app answers. */
private fun askAppToVerify(port: Int, limit: Int): String? = runCatching {
    val client = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3)).build()
    val req = java.net.http.HttpRequest.newBuilder(java.net.URI("http://127.0.0.1:$port/browser/verify?limit=$limit"))
        .timeout(java.time.Duration.ofSeconds(30))
        .POST(java.net.http.HttpRequest.BodyPublishers.noBody())
        .build()
    val res = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString())
    res.body().takeIf { res.statusCode() == 200 }
}.getOrNull()

/**
 * Loads the notification language from `app_settings` and saves it there when it changes. A
 * missing table or row leaves English, so a failure here costs Spanish banners, never the boot.
 */
private fun initAppLanguage() {
    val settings = com.luis.dealstracker.db.SettingsRepository(Db.dataSource)
    val saved = runCatching { settings.get(com.luis.dealstracker.db.SettingsRepository.LANGUAGE) }.getOrNull()
    val chosen = runCatching { settings.get(com.luis.dealstracker.db.SettingsRepository.LANGUAGE_CHOSEN) }.getOrNull()
    com.luis.dealstracker.i18n.AppLanguage.init(
        com.luis.dealstracker.i18n.Lang.fromCode(saved),
        chosen == "true",
    ) { lang, isChosen ->
        settings.set(
            mapOf(
                com.luis.dealstracker.db.SettingsRepository.LANGUAGE to lang.code,
                com.luis.dealstracker.db.SettingsRepository.LANGUAGE_CHOSEN to isChosen.toString(),
            ),
        )
    }
}

/** The order reader, with every provider that sells from exito.com and the store each is priced at. */
private fun exitoOrderSync(app: com.luis.dealstracker.config.AppConfig, http: com.luis.dealstracker.sources.PoliteHttp) =
    com.luis.dealstracker.exito.ExitoOrderSync(
        http,
        SettingsRepository(Db.dataSource),
        com.luis.dealstracker.exito.ExitoOrderRepository(Db.dataSource),
        com.luis.dealstracker.exito.exitoStores(app.providers.map { Triple(it.id, it.baseUrl, it.options["regionSeller"]) }),
    )
