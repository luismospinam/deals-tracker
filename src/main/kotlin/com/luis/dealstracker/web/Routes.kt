package com.luis.dealstracker.web

import com.luis.dealstracker.ask.AskService
import com.luis.dealstracker.config.AppConfig
import com.luis.dealstracker.db.DealRepository
import com.luis.dealstracker.db.DigestRange
import com.luis.dealstracker.db.FeedFilter
import com.luis.dealstracker.db.GroceryFilter
import com.luis.dealstracker.db.GroceryRepository
import com.luis.dealstracker.db.WatchDraft
import com.luis.dealstracker.db.ManualItemRepository
import com.luis.dealstracker.db.TrackedSection
import com.luis.dealstracker.db.WatchRepository
import com.luis.dealstracker.db.SettingsRepository
import com.luis.dealstracker.config.LiveConfig
import com.luis.dealstracker.model.HeldCards
import com.luis.dealstracker.ingest.Categorizer
import com.luis.dealstracker.ingest.ExchangeRates
import com.luis.dealstracker.ingest.IngestService
import com.luis.dealstracker.ingest.ManualItemService
import com.luis.dealstracker.model.CoShipping
import com.luis.dealstracker.model.fitsMinScreen
import com.luis.dealstracker.model.Deal
import com.luis.dealstracker.model.DealState
import com.luis.dealstracker.model.withExcludedTerm
import com.luis.dealstracker.i18n.tr
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.response.header
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondBytes
import io.ktor.server.request.uri
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.html.p
import kotlinx.html.span
import kotlinx.html.strong
import io.ktor.server.http.content.staticResources
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

fun Application.routes(
    repo: DealRepository,
    watches: WatchRepository,
    ingest: IngestService,
    manual: ManualItemService,
    manualItems: ManualItemRepository,
    bootApp: AppConfig,
    categorizer: Categorizer,
    scope: CoroutineScope,
    ask: AskService,
    rates: ExchangeRates,
    groceries: GroceryRepository,
    disabledSearches: com.luis.dealstracker.db.DisabledSearchRepository,
    dailyChanges: com.luis.dealstracker.db.DailyChangeRepository,
    exitoCart: com.luis.dealstracker.exito.ExitoCart,
    settings: SettingsRepository = SettingsRepository(com.luis.dealstracker.db.Db.dataSource),
    /** The sign-in for requests that do not come from this Mac. Null only in tests that build the routes bare. */
    gate: TunnelGate? = null,
    /** The stored Exito orders, for Groceries > Orders. */
    placedOrders: () -> List<com.luis.dealstracker.exito.PlacedOrder> = {
        com.luis.dealstracker.exito.ExitoOrderRepository(com.luis.dealstracker.db.Db.dataSource).placed()
    },
    /** Called after a grocery is pinned, so its aisle is chosen (ask.AisleClassifier). Must not block. */
    onGroceryPinned: () -> Unit = {},
    /** Backups and source health, for the Config tab. Null in a UI-only copy without the jobs. */
    ops: com.luis.dealstracker.ops.OpsJobs? = null,
    /** Re-read after a cart-button add, so the purchase is logged at the moment it was made. */
    purchaseLog: com.luis.dealstracker.agent.PurchaseLog? = null,
    /** The grocery agent, for Config's Agents section. Null in a copy that does not own the MCP server. */
    agents: com.luis.dealstracker.agent.AgentJobs? = null,
    /** The order agent's carts, for its panel on Pinned. Null with no agents, which hides the panel. */
    agentOrders: com.luis.dealstracker.agent.OrderRepository? = null,
    suggestions: com.luis.dealstracker.agent.SuggestionRepository = com.luis.dealstracker.agent.SuggestionRepository(com.luis.dealstracker.db.Db.dataSource),
    /** The Amazon checks on the shared browser, for the Verify button and the /browser endpoints. */
    amazonChecks: com.luis.dealstracker.verify.AmazonChecks? = null,
) {
    // Read on every use: the Config tab changes it while the app runs (LiveConfig).
    val app: AppConfig by kotlin.properties.ReadOnlyProperty { _, _ -> LiveConfig.currentOr(bootApp) }
    // Today's unordered agent cart at [store], which the 🛒 button and the Open cart link use while it lasts.
    fun agentCartFor(store: com.luis.dealstracker.exito.CartStore): com.luis.dealstracker.agent.AgentOrder? =
        runCatching { agentOrders?.openForStore(store, java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant()) }.getOrNull()
    // First, before anything else looks at the request: nobody but this Mac gets in without a session.
    gate?.install(this)
    // Every request runs in its own language, wherever its coroutine resumes: see I18n.element.
    intercept(io.ktor.server.application.ApplicationCallPipeline.Plugins) {
        kotlinx.coroutines.withContext(com.luis.dealstracker.i18n.I18n.element(call.lang)) { proceed() }
    }
    routing {
        gate?.routes(this)
        configRoutes(settings, repo, ops, scope, agents)
        askRoutes(ask, repo, watches, manualItems, app, rates, groceries)
        languageRoute()

        // Serves src/main/resources/static/*. Keeping the CSS on disk rather than in a
        // Kotlin constant means style edits need only a browser refresh.
        staticResources("/static", "static")

        get("/") {
            val params = call.request.queryParameters
            val q = FILTER_PARAMS.associateWith { params[it].orEmpty() } + ("source" to feedSourceParam(params, app))
            val filter = feedScreenFilter(params, app)

            val page = repo.feedPage(filter)
            val sources = feedSourceOptions(app, FeedScreen.FEED, q["source"])
            // For the scope row's badge. Unscoped by the current filters on purpose: it answers "how
            // many pins do I have", not "how many match what I am currently searching for" -- a
            // count that fell to 0 because of an unrelated search would read as having lost them.
            val pinnedCount = repo.countMatching(pinnedFeedFilter(Parameters.Empty, app))

            call.respondPage {
                page("Deals Tracker") {
                    feedScopes(q, FeedScreen.FEED, pinnedCount)
                    filterForm(sources, categorizer.categoryNames, q)
                    p("result-count") {
                        // State the total explicitly when the page is capped -- showing
                        // only the page size reads as a total and hides that rows exist.
                        if (page.truncated) {
                            +tr("showing ", "mostrando ")
                            strong { +"${page.deals.size}" }
                            +tr(" of ", " de ")
                            strong { +"${page.totalMatching}" }
                            +tr(" matching deals", " ofertas que coinciden")
                        } else {
                            strong { +"${page.totalMatching}" }
                            +tr(" deals", " ofertas")
                        }
                    }
                    askPanel(
                        "feed",
                        tr(
                            "e.g. which of these are real discounts, not inflated list prices?",
                            "p. ej. ¿cuáles de estos son descuentos reales y no precios de lista inflados?",
                        ),
                    )
                    dealTable(page.deals)
                    recentRuns(repo.recentRuns())
                }
            }
        }

        /**
         * Excel export of the current filter selection.
         *
         * Reached by the Export button, which is a submit button on the same GET filter
         * form with `formaction` pointed here — so it receives byte-identical query
         * parameters to the page and reuses [feedFilterFrom]. The filter shown and the
         * filter exported cannot disagree.
         *
         * The display limit is deliberately raised: see DealsExport.
         */
        get("/export.xlsx") {
            val filter = feedScreenFilter(call.request.queryParameters, app)
            val zone = ZoneId.systemDefault()
            val lang = call.lang

            // Both the queries and the workbook build are blocking, and an export can be
            // far larger than a rendered page, so keep all of it off the event loop.
            val (bytes, meta) = withContext(Dispatchers.IO) {
                val totalMatching = repo.countMatching(filter)
                val deals = repo.feed(filter.copy(limit = DealsExport.MAX_ROWS))
                val meta = DealsExport.Meta(Instant.now(), filter, totalMatching, deals.size)
                DealsExport.build(deals, meta, zone, lang) to meta
            }

            // Counted in the log as well as in the file, matching how ingest reports
            // exclusions -- a short export should never be silent.
            println(
                "[export] ${meta.rowsExported} row(s) of ${meta.totalMatching} matching" +
                    (if (meta.truncated) " -- TRUNCATED at ${DealsExport.MAX_ROWS}" else ""),
            )

            call.response.header(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment
                    .withParameter(ContentDisposition.Parameters.FileName, DealsExport.filename(LocalDate.now(zone)))
                    .toString(),
            )
            call.respondBytes(bytes, ContentType.parse(DealsExport.CONTENT_TYPE))
        }

        /**
         * The feed's Pinned screen: the feed rows Luis pinned, and only those. (Favorites until V33.)
         *
         * Reuses the feed's own [filterForm] and [dealTable] rather than a bespoke table — Pinned
         * IS the feed restricted to chosen rows, so search, sort, the chip presets and the Excel
         * export all work here for free, and a second presentation would be a second thing to keep
         * in step. [FeedScreen] carries the three things that differ.
         *
         * `recentRuns` is deliberately omitted: fetch bookkeeping is about whether the poller is
         * healthy, which belongs on the feed and says nothing about a chosen row.
         */
        get("/pinned") {
            val params = call.request.queryParameters
            val q = FILTER_PARAMS.associateWith { params[it].orEmpty() }
            val filter = pinnedFeedFilter(params, app)

            val page = repo.feedPage(filter)
            val sources = feedSourceOptions(app, FeedScreen.PINNED, q["source"])

            call.respondPage {
                page(tr("Pinned — Deals Tracker", "Fijados — Deals Tracker")) {
                    // `page.totalMatching` is this scope's own unfiltered-by-nothing total only when
                    // no filter is applied, so the badge reuses the same unscoped count the feed
                    // computes rather than the possibly-narrowed number shown below.
                    feedScopes(q, FeedScreen.PINNED, repo.countMatching(pinnedFeedFilter(Parameters.Empty, app)))
                    filterForm(sources, categorizer.categoryNames, q, FeedScreen.PINNED)
                    p("result-count") {
                        if (page.truncated) {
                            +tr("showing ", "mostrando ")
                            strong { +"${page.deals.size}" }
                            +tr(" of ", " de ")
                            strong { +"${page.totalMatching}" }
                            +tr(" pinned", " fijados")
                        } else {
                            strong { +"${page.totalMatching}" }
                            +tr(" pinned", " fijado(s)")
                        }
                        // Stated up front rather than left to be inferred from the chips, because
                        // this page breaks the rule every other view follows: a retired deal is
                        // shown, and its price is the last one recorded rather than a live one.
                        val expired = page.deals.count { !it.isActive }
                        if (expired > 0) {
                            span("tracked-note") { +tr(" · $expired whose offer has since expired", " · $expired cuya oferta ya venció") }
                        }
                    }
                    askPanel(
                        "pinned",
                        tr("e.g. which of my pinned deals is the best buy right now?", "p. ej. ¿cuál de mis ofertas fijadas es la mejor compra ahora mismo?"),
                    )
                    // Whether a control is NARROWING the page, which is what changes the meaning of
                    // an empty one. `sort` only reorders and `state` is fixed by pinnedFeedFilter,
                    // so neither can be why a pin is missing.
                    dealTable(
                        page.deals,
                        FeedScreen.PINNED,
                        filtered = q.any { (k, v) -> k !in NON_NARROWING_PARAMS && v.isNotBlank() },
                    )
                }
            }
        }

        /** As `/export.xlsx`, scoped to Pinned. See [pinnedFeedFilter]. */
        get("/pinned/export.xlsx") {
            val filter = pinnedFeedFilter(call.request.queryParameters, app)
            val zone = ZoneId.systemDefault()
            val lang = call.lang

            val (bytes, meta) = withContext(Dispatchers.IO) {
                val totalMatching = repo.countMatching(filter)
                val deals = repo.feed(filter.copy(limit = DealsExport.MAX_ROWS))
                val meta = DealsExport.Meta(Instant.now(), filter, totalMatching, deals.size)
                DealsExport.build(deals, meta, zone, lang) to meta
            }

            println("[export] ${meta.rowsExported} pinned of ${meta.totalMatching} matching")

            call.response.header(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment
                    .withParameter(
                        ContentDisposition.Parameters.FileName,
                        "pinned-${LocalDate.now(zone)}.xlsx",
                    )
                    .toString(),
            )
            call.respondBytes(bytes, ContentType.parse(DealsExport.CONTENT_TYPE))
        }

        // The old Favorites screen, kept for bookmarks: favorites became pins in V33.
        get("/favorites") {
            call.respondRedirect("/pinned" + call.request.uri.substringAfter("/favorites", ""), permanent = true)
        }
        get("/favorites/export.xlsx") {
            call.respondRedirect("/pinned/export.xlsx" + call.request.uri.substringAfter("/favorites/export.xlsx", ""), permanent = true)
        }

        /**
         * Unpins a deal from the Pinned screen itself.
         *
         * Distinct from `POST /deal/{id}/unpin` — which performs the same update — because that one
         * answers with a rendered row. Swapped into this page it would leave a row that no longer
         * belongs here still sitting among the pins, which is the "stale row claiming to be
         * tracked" problem `POST /tracked/{id}/hide` exists to avoid. An empty body plus htmx's
         * `outerHTML` swap removes it instead.
         */
        post("/pinned/{id}/remove") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)

            withContext(Dispatchers.IO) { repo.setPinned(listOf(id), false) }
            call.respondText("", ContentType.Text.Html)
        }

        /**
         * Pins or unpins a feed row and answers with the row, as the state buttons do. Pinning also
         * lifts a hide: a row you chose to keep is not one you chose to stop seeing.
         */
        post("/deal/{id}/{action}") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val pinned = when (call.parameters["action"]) {
                "pin" -> true
                "unpin" -> false
                else -> return@post call.respondText(tr("unknown action", "acción desconocida"), status = HttpStatusCode.NotFound)
            }
            withContext(Dispatchers.IO) {
                repo.setPinned(listOf(id), pinned)
                if (pinned && repo.findById(id)?.state == DealState.DISMISSED) repo.updateState(id, DealState.SEEN)
            }
            respondRow(id, repo)
        }

        /**
         * The tracked-items tab.
         *
         * Reads the same rows through the same `feed` query as the page at `/`, filtered to the
         * providers whose job is tracking named items rather than surfacing offers, and sorted
         * cheapest-first because that is the question being asked here.
         *
         * `onlyPromoted` is deliberately left off: a tracked item is interesting because you
         * chose it, not because it cleared a discount threshold, and these rows carry no list
         * price for a threshold to be computed from in the first place.
         */
        get("/tracked") {
            val sources = trackingSources(app)
            val section = TrackedSection.of(call.request.queryParameters["section"])
            val everything = withContext(Dispatchers.IO) { trackedDeals(repo, sources) }
            val electronicsAsins = withContext(Dispatchers.IO) { manualItems.asinsIn(TrackedSection.ELECTRONICS) }
            val deals = inSection(everything, section, electronicsAsins)
            // Unknown labels are ignored rather than rejected, so a hand-edited or stale URL
            // degrades to "no filter" instead of a 400.
            val selected = call.request.queryParameters["type"]
                ?.split(',')
                ?.mapNotNull { label ->
                    ProductType.entries.firstOrNull { it.label.equals(label.trim(), ignoreCase = true) }
                }
                ?.toSet()
                .orEmpty()

            // Unknown values fall back to the default rather than erroring, same as `type`.
            val sort = TrackedSort.of(call.request.queryParameters["sort"])
            // A brand that matches nothing simply shows an empty result with a way back, rather
            // than erroring -- same tolerance as `type` and `sort`.
            val brand = call.request.queryParameters["brand"]?.trim()?.takeIf { it.isNotEmpty() }

            val notice = call.request.queryParameters["notice"]?.trim()?.takeIf { it.isNotEmpty() }
            // Unknown values fall back to "no filter", same tolerance as type/sort/brand.
            val origin = TrackedOrigin.of(call.request.queryParameters["origin"])
            val manualAsins = withContext(Dispatchers.IO) { manualItems.trackedAsins() }
            // Items Amazon refuses to ship to Colombia are hidden unless this is set.
            val showNoShip = call.request.queryParameters["noship"] == "show"
            val searchToggles = withContext(Dispatchers.IO) {
                app.enabledProviders.filter { it.id in sources }.flatMap { p ->
                    val off = disabledSearches.disabled(p.id)
                    p.list("trackSearches").map { Triple(p.id, it, it !in off) }
                }
            }
            // The searches are clothes searches, so switching one off hides nothing elsewhere.
            val visible = if (section == TrackedSection.CLOTHES) withoutSwitchedOffSearches(deals, searchToggles, manualAsins) else deals
            // What each section's table shows by default: one per product, the clothes searches'
            // switches applied, and no item Amazon refuses to ship to Colombia.
            val sectionCounts = TrackedSection.entries.associateWith { s ->
                val rows = inSection(everything, s, electronicsAsins)
                collapseVariants(
                    if (s == TrackedSection.CLOTHES) withoutSwitchedOffSearches(rows, searchToggles, manualAsins) else rows,
                    manualAsins,
                ).rows.count { it.coShipping != CoShipping.NO }
            }
            // The rows the table will show, so the banner follows every control at once.
            val shownRows = trackedShown(visible, selected, brand, origin, manualAsins, sort, showNoShip, call.request.queryParameters["freeship"] == "1")
            val digestRange = DigestRange.of(call.request.queryParameters["range"])
            val digest = withContext(Dispatchers.IO) {
                digestLines(
                    dailyChanges.forDeals(shownRows.map { it.id }, digestRange), shownRows,
                    idOf = { it.id }, titleOf = { it.title }, currencyOf = { it.currency },
                )
            }

            val pageNo = call.request.queryParameters["page"]?.toIntOrNull() ?: 1
            // The trend line of each row on this page; a failure costs the lines, not the page.
            val trends = withContext(Dispatchers.IO) {
                runCatching { groceries.dailyPrices(trackedPageRows(shownRows, pageNo).map { it.id }) }.getOrDefault(emptyMap())
            }
            call.respondPage {
              PriceTrends.with(trends) {
                page(tr("Tracked — Deals Tracker", "Seguimiento — Deals Tracker")) {
                    askPanel(
                        "tracked",
                        tr(
                            "e.g. which of these has dropped the most, and is it worth buying now?",
                            "p. ej. ¿cuál de estos ha bajado más, y vale la pena comprarlo ahora?",
                        ),
                    )
                    digestBanner(digest, digestRange)
                    trackedPage(
                        visible, sources, selected, sort, brand, notice, manualAsins, origin, showNoShip,
                        searchToggles = searchToggles, searchesOpen = call.request.queryParameters["searches"] == "open",
                        freeShip = call.request.queryParameters["freeship"] == "1",
                        // A missing or garbled page is page 1; one past the end is clamped to the last.
                        page = pageNo,
                        section = section,
                        sectionCounts = sectionCounts,
                    )
                }
              }
            }
        }

        /**
         * Hides a tracked item: a soft delete via the existing `DISMISSED` state.
         *
         * Deliberately NOT a row DELETE. Three reasons, in order of how much they would hurt:
         *
         *  - **It would come straight back.** The next poll re-fetches the same search, and
         *    `upsertDeal` is keyed on `(source, source_deal_id)` — a deleted row is simply inserted
         *    again, as brand new. Dismissing survives because `upsertDeal` deliberately never
         *    touches `state` on conflict: "those are Luis's decisions".
         *  - It would take the item's `price_observations` with it (ON DELETE CASCADE), discarding
         *    history that is the whole point of the tab and cannot be recovered.
         *  - It is reversible. The feed's State filter can show dismissed rows, so a mis-click is
         *    not destructive.
         *
         * Distinct from `POST /deal/{id}/state` — which exists and does the same update — because
         * that one responds with a *feed*-shaped row fragment. Swapped into the tracked table it
         * would inject the wrong columns. Here the row is simply removed from the DOM, which is
         * also the honest thing to show: the item no longer belongs on this page.
         */
        /**
         * Adds an item by URL and fetches it immediately.
         *
         * Synchronous on purpose. The add costs a live Amazon request that can take seconds, and the
         * operator needs to know whether it worked — a fire-and-forget would report success for a URL
         * that names no product. The result is carried back as a `notice` on the redirect target, so a
         * reload does not re-submit.
         */
        post("/tracked/search") {
            val params = call.receiveParameters()
            val enabled = params["enabled"] == "true"
            // Each value is "provider<TAB>term"; a group switch sends several. Only a term that is
            // actually configured can be toggled, so this cannot grow junk rows.
            val picks = params.getAll("search").orEmpty().mapNotNull { v ->
                val (provider, term) = v.split('\t', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
                (provider to term).takeIf { app.enabledProviders.any { p -> p.id == provider && term in p.list("trackSearches") } }
            }
            if (picks.isEmpty()) return@post call.respondText(tr("unknown search", "búsqueda desconocida"), status = HttpStatusCode.BadRequest)
            withContext(Dispatchers.IO) { picks.forEach { (p, t) -> disabledSearches.setEnabled(p, t, enabled) } }
            call.respondRedirect("/tracked?searches=open#searches")
        }

        post("/tracked/add") {
            val params = call.receiveParameters()
            val section = TrackedSection.of(params["section"])
            // Back to the section the item went into, where the notice and the new row both are.
            val back = if (section == TrackedSection.DEFAULT) "/tracked?notice=" else "/tracked?section=${section.key}&notice="
            val url = params["url"]?.trim().orEmpty()
            if (url.isEmpty()) {
                val msg = call.lang.tr("paste a URL first", "primero pega una URL")
                return@post call.respondRedirect(back + java.net.URLEncoder.encode(msg, "UTF-8"))
            }

            val outcome = manual.add(
                url = url,
                brand = params["brand"]?.trim()?.takeIf { it.isNotEmpty() },
                productType = params["productType"]?.trim()?.takeIf { it.isNotEmpty() },
                lang = call.lang,
                section = section,
            )

            call.respondRedirect(back + java.net.URLEncoder.encode(outcome.message, "UTF-8"))
        }

        /**
         * Exito and Carulla's grocery aisles at Laureles -- see [groceryPage].
         *
         * Every row is loaded and the view filtered in Kotlin, as `/tracked` does: the deal rule is a
         * property of [com.luis.dealstracker.db.GroceryRow], and a second copy of it in SQL would be
         * the drift `DealScore` exists to prevent. The subcategory filter IS pushed to SQL, since it
         * is a plain column and the one that makes a full-catalogue view small.
         */
        // One handler for both shelf tabs: /groceries and /household differ only in which providers they read.
        ShelfSection.entries.forEach { section ->
        get(section.path) {
            val stores = groceryStores(app, section)
            val controls = GroceryControls.from(call.request.queryParameters, section)
            // The store filter narrows the sources read, so the aisle counts, the pinned badge and the
            // rows all describe the chosen stores. The sync footer keeps every store: it is about the
            // crawls, not the page's selection.
            val allSources = grocerySources(app, section)
            val sources = sourcesForChains(stores, controls.chains)
            val chainCounts = withContext(Dispatchers.IO) {
                val counts = groceries.chainProductCounts(stores.mapValues { it.value.chain })
                chainNames(stores).map { (chain, name) -> Triple(chain, name, counts[chain] ?: 0) }
                    .sortedByDescending { it.third }
            }
            val (rows, groups, pinnedCount) = withContext(Dispatchers.IO) {
                // The Pinned view ignores the aisle filter (it is the whole shopping list) but takes a search.
                val filter = if (controls.view == GroceryView.PINNED) {
                    GroceryFilter(sources, search = controls.search, pinnedOnly = true)
                } else {
                    GroceryFilter(sources, controls.groups.toList(), controls.search)
                }
                // Rivals come from every grocery store, not just the filtered ones: "Exito only" still
                // wants to know what Carulla charges.
                val merged = withRivalsFor(storeRows(groceries.rows(filter), stores, splitByStore(controls), preferredSources(controls)), controls, stores) { keys ->
                    groceries.shelfPrices(keys, allSources)
                }
                Triple(merged, groceries.groups(sources), groceries.pinnedCount(sources))
            }
            val (sync, storage) = withContext(Dispatchers.IO) {
                grocerySyncLines(app, groceries.syncStatus(allSources), section = section) to runCatching { groceries.storage() }.getOrNull()
            }
            // The same filter the table uses (stores, aisles, search, Pinned), so the banner describes
            // the rows on screen. Only the listings that moved are loaded with their usual price, so
            // this costs a few hundred rows rather than the whole catalogue.
            val digestRange = DigestRange.of(call.request.queryParameters["range"])
            val digest = withContext(Dispatchers.IO) {
                val moved = dailyChanges.forSources(sources, digestRange)
                val filter = if (controls.view == GroceryView.PINNED) {
                    GroceryFilter(sources, search = controls.search, pinnedOnly = true, ids = moved.keys)
                } else {
                    GroceryFilter(sources, controls.groups.toList(), controls.search, ids = moved.keys)
                }
                val movedRows = mergeStores(groceries.rows(filter), stores)
                digestLines(
                    moved, movedRows,
                    idOf = { it.deal.id }, titleOf = { it.deal.title }, currencyOf = { it.deal.currency },
                    noteOf = { it.store.takeIf { s -> s.isNotBlank() } },
                    extraKinds = { row, ch -> if (newlyUnderUsual(row, ch)) setOf(DigestKind.NEW_DEAL) else emptySet() },
                )
            }
            // The Ask panel and the agent's suggestions read the grocery stores only, so they stay on that tab.
            val isGroceries = section == ShelfSection.GROCERIES
            val suggestionList = if (!isGroceries) emptyList() else withContext(Dispatchers.IO) { runCatching { suggestions.open() }.getOrDefault(emptyList()) }
            // The order agent's cart, on Pinned of the grocery tab: its shopping list is where buying happens.
            val orderPanel = if (!isGroceries || controls.view != GroceryView.PINNED || agentOrders == null || agents == null) null
            else withContext(Dispatchers.IO) { runCatching { agentOrders.recentRuns(limit = 6) }.getOrNull() }?.let { runs ->
                OrderPanelModel(runs, agents.running, nextTimeOfDay(app.defaults.orderAgentTimes, java.time.Instant.now(), java.time.ZoneId.systemDefault()))
            }
            // The trend line of each row on screen; a failure costs the lines, not the page.
            val trends = withContext(Dispatchers.IO) { runCatching { groceries.dailyPrices(groceryVisibleIds(rows, controls)) }.getOrDefault(emptyMap()) }
            call.respondPage {
              PriceTrends.with(trends) {
                page(if (isGroceries) tr("Groceries — Deals Tracker", "Mercado — Deals Tracker") else tr("Household — Deals Tracker", "Aseo — Deals Tracker")) {
                    if (isGroceries) askPanel(
                        "groceries",
                        tr(
                            "e.g. what meat is well under its usual price this week?",
                            "p. ej. ¿qué carne está bastante por debajo de su precio habitual esta semana?",
                        ),
                    )
                    digestBanner(digest, digestRange)
                    if (isGroceries) suggestionsPanel(suggestionList)
                    groceryPage(rows, groups, controls, allSources, pinnedCount, sync, storage, chainCounts, orderPanel?.let { m -> { orderAgentPanel(m) } })
                }
              }
            }
        }
        }

        // Groceries > Orders: a view of the Groceries tab, reached from its Deals / All items / Pinned strip.
        get(ORDERS_PATH) {
            val (orders, pinnedCount) = withContext(Dispatchers.IO) {
                placedOrders() to groceries.pinnedCount(sourcesForChains(groceryStores(app), emptySet()))
            }
            call.respondPage {
                page(tr("Orders — Groceries — Deals Tracker", "Pedidos — Mercado — Deals Tracker")) {
                    groceryOrdersPage(orders, pinnedCount)
                }
            }
        }

        // Same shape as the feed's pin toggle: on Deals and All items the row is swapped for itself
        // with the new pin state; on Pinned an unpin answers with an empty body, so htmx's outerHTML swap
        // removes the row -- leaving it there would put an unpinned item on the Pinned list.
        post("/groceries/{id}/{action}") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val pinned = when (call.parameters["action"]) {
                "pin" -> true
                "unpin" -> false
                else -> return@post call.respondText(tr("unknown action", "acción desconocida"), status = HttpStatusCode.NotFound)
            }
            val fromDetail = call.request.queryParameters["view"] == DETAIL_VIEW
            val split = call.request.queryParameters["split"] == "1"
            val view = GroceryView.of(call.request.queryParameters["view"])
            var notice: PinNotice? = null
            val row = withContext(Dispatchers.IO) {
                // The one pin endpoint serves both shelf tabs. The section is read off the row's own
                // provider first -- setPinned always changes the row it is given, whatever sources it is
                // passed -- and the row is then pinned and re-read among that section's providers alone.
                val section = shelfSectionOf(app, repo.findById(id)?.source)
                if (section == null || groceries.setPinned(id, pinned, grocerySources(app, section)).isEmpty()) null
                // Re-merged, so the swapped row still shows the cheaper store and the other one's price; in a
                // search's one-row-per-store table, this store's row alone, as it was shown.
                else {
                    val sources = grocerySources(app, section)
                    val stores = groceryStores(app, section)
                    val copies = groceries.rows(GroceryFilter(sources, id = id))
                    if (pinned) notice = pinNotice(copies, id, stores)
                    val fresh = if (split) labelStores(copies.filter { it.deal.id == id }, stores)
                    else mergeStores(copies, stores)
                    fresh.firstOrNull()?.let { row ->
                        withRivals(listOf(row), groceries.shelfPrices(listOfNotNull(row.deal.matchKey), sources), stores).first()
                    }
                }
            } ?: return@post call.respondText(tr("no such item", "no existe ese producto"), status = HttpStatusCode.NotFound)
            if (pinned) onGroceryPinned()
            notice?.let { call.response.header("HX-Trigger", it.header()) }
            val trends = withContext(Dispatchers.IO) { runCatching { groceries.dailyPrices(listOf(row.deal.id)) }.getOrDefault(emptyMap()) }
            call.respondFragment {
                when {
                    fromDetail -> groceryDetailPinFragment(id, pinned)
                    view == GroceryView.PINNED && !pinned -> ""
                    else -> PriceTrends.with(trends) { groceryRowFragment(row, view, split) }
                }
            }
        }

        // Answers an agent's suggestion in place. Pin also pins the row at every store of its chain,
        // the same toggle the table's pin button makes.
        post("/suggestions/{id}/{action}") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val answer = when (call.parameters["action"]) {
                "pin" -> com.luis.dealstracker.agent.SuggestionAnswer.PIN
                "dismiss" -> com.luis.dealstracker.agent.SuggestionAnswer.DISMISS
                else -> com.luis.dealstracker.agent.SuggestionAnswer.ACCEPT
            }
            val note = call.receiveParameters()["note"]
            withContext(Dispatchers.IO) {
                val dealId = suggestions.answer(id, answer, note)
                if (answer == com.luis.dealstracker.agent.SuggestionAnswer.PIN && dealId != null) {
                    groceries.setPinned(dealId, true, grocerySources(app))
                    onGroceryPinned()
                }
            }
            call.respondFragment { suggestionAnswered(call.parameters["action"].orEmpty()) }
        }

        // Puts the Exito Laureles copy of a product in the signed-in Exito cart. Answers with a toast
        // fragment rather than a row: nothing on the page changes, the cart is Exito's.
        post("/groceries/{id}/cart") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val deal = withContext(Dispatchers.IO) { repo.findById(id) }
            // Read once for the whole request: the row must be the chosen store's, and the toast names it.
            val buyingAt = com.luis.dealstracker.exito.MyCartStore.current
            // Today's agent cart at this store, while it is not ordered: the one cart to pay, so the button adds there.
            val agentCart = withContext(Dispatchers.IO) { agentCartFor(buyingAt) }
            val result = if (deal == null || deal.source !in buyingAt.sources) {
                // Only the store being bought at has the button; a request for another store's row -- a page
                // drawn before the switch, or a hand-made one -- is refused, not added at the wrong store.
                com.luis.dealstracker.exito.CartResult.Refused("the cart button is set to ${buyingAt.label}; reload the page")
            } else if (agentCart != null && agentOrders != null) {
                exitoCart.addTo(
                    buyingAt, saved = agentCart.cartId, others = exitoCart.manualCartIds(),
                    adopt = { agentOrders.setCart(agentCart.id, it) }, productId = deal.sourceDealId,
                ).also { r ->
                    if (r is com.luis.dealstracker.exito.CartResult.Added) withContext(Dispatchers.IO) {
                        // One line per product: a second press is a second unit in Exito's cart, not a second line here.
                        if (agentOrders.items(agentCart.id).none { it.productId == deal.sourceDealId }) {
                            agentOrders.addItem(
                                agentCart.id,
                                com.luis.dealstracker.agent.AgentOrderItem(
                                    deal.id, deal.sourceDealId, r.title ?: deal.title, deal.price, null, null, "",
                                    addedBy = com.luis.dealstracker.agent.OPERATOR_ADDED,
                                ),
                            )
                        }
                    }
                }
            } else {
                exitoCart.add(deal.sourceDealId)
            }
            if (result == com.luis.dealstracker.exito.CartResult.SoldOut && deal != null) {
                withContext(Dispatchers.IO) { groceries.markSoldOut(deal.id) }
                println("[exito-cart] ${deal.sourceDealId} sold out at ${buyingAt.short}; marked off the shelf until the next crawl")
            }
            if (result is com.luis.dealstracker.exito.CartResult.Added && purchaseLog != null) {
                scope.launch(Dispatchers.IO) { runCatching { purchaseLog.syncExitoCart()?.let(::println) } }
            }
            val openLink = if (agentCart != null) orderOpenPath(agentCart.id) else openCartVia(exitoCart.cartLink())
            call.respondFragment { cartToast(result, deal?.title, openLink, lastSeen = deal?.lastSeenAt, store = buyingAt) }
        }

        // Run now on the order agent's panel. Started in the background (a run takes a few minutes) and
        // answered with the page, which shows it running until it is done.
        post(ORDER_RUN_PATH) {
            val jobs = agents ?: return@post call.respondText(tr("the order agent is off in this copy", "el agente de pedidos está apagado en esta copia"), status = HttpStatusCode.NotFound)
            if (!jobs.running) {
                // `store` (laureles, colombia) asks for the cart at that store; absent, the agent chooses.
                val store = call.request.queryParameters["store"]?.let { k -> com.luis.dealstracker.exito.CartStore.entries.firstOrNull { it.key == k } }
                scope.launch(Dispatchers.IO) { runCatching { println(jobs.runOrder("manual", store = store)) }.onFailure { println("[agent] order failed: ${it.message}") } }
                // Let the run claim the runner, so the page it redirects to says "running".
                repeat(20) { if (!jobs.running) kotlinx.coroutines.delay(50) }
            }
            call.respondRedirect(com.luis.dealstracker.agent.ORDER_PANEL_PATH)
        }

        post("/order-agent/runs/{id}/feedback") {
            val repo = agentOrders ?: return@post call.respondText("", status = HttpStatusCode.NotFound)
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post call.respondText("", status = HttpStatusCode.BadRequest)
            val text = call.receiveParameters()["feedback"]
            val ok = withContext(Dispatchers.IO) { repo.saveFeedback(id, text) }
            if (!ok) return@post call.respondText("", status = HttpStatusCode.NotFound)
            call.respondFragment { feedbackFragment(id, text?.trim()?.take(1000)) }
        }

        // The agent's cart opens through here, as the 🛒 cart does: pickup at its store is checked first.
        get("/order-agent/orders/{id}/open") {
            val order = call.parameters["id"]?.toLongOrNull()?.let { id -> withContext(Dispatchers.IO) { agentOrders?.byId(id) } }
            val cartId = order?.cartId ?: return@get call.respondRedirect(com.luis.dealstracker.agent.ORDER_PANEL_PATH)
            withContext(Dispatchers.IO) { exitoCart.ensurePickup(order.store, cartId) }
            call.respondRedirect(exitoCart.cartLinkFor(cartId))
        }

        // The "Buying at" switch on Pinned: which Exito the cart button buys at. Saved, so it survives a
        // restart, and answered with a redirect back to the page, which is drawn again for the new store.
        post(CART_STORE_PATH) {
            val form = call.receiveParameters()
            val store = com.luis.dealstracker.exito.CartStore.entries.firstOrNull { it.key == form["store"] }
            if (store != null) {
                val switched = withContext(Dispatchers.IO) {
                    com.luis.dealstracker.exito.MyCartStore.switchTo(store) { settings.set(mapOf(SettingsRepository.EXITO_STORE to it.key)) }
                }
                if (switched) println("[exito-cart] now buying at ${store.label}")
            }
            call.respondRedirect(form["back"]?.takeIf { it.startsWith("/") && !it.startsWith("//") } ?: ShelfSection.GROCERIES.path)
        }

        // The Open cart link at the top of Groceries; an empty answer removes its slot until there is a cart.
        get("/groceries/exito-cart/link") {
            // Today's agent cart at the store being bought at, while it is not ordered, is the cart; else the operator's own.
            val agentCart = withContext(Dispatchers.IO) { agentCartFor(com.luis.dealstracker.exito.MyCartStore.current) }
            call.respondFragment { openCartLink(agentCart?.let { orderOpenPath(it.id) } ?: openCartVia(exitoCart.cartLink())) }
        }

        // Both Open cart links come through here: the cart is set to Compra y Recoge first, since choosing it
        // on Exito's site starts a new, empty cart instead of changing this one.
        get(OPEN_CART_PATH) {
            withContext(Dispatchers.IO) { exitoCart.ensurePickup() }
            call.respondRedirect(exitoCart.cartLink() ?: ShelfSection.GROCERIES.path)
        }

        get("/groceries/exito-cart") {
            call.respondFragment { exitoCartPanel(exitoCart.cookie(), exitoCart.cartId()) }
        }

        post("/groceries/exito-cart") {
            val form = call.receiveParameters()
            if (form["clear"] != null) {
                exitoCart.clear()
            } else {
                form["cookie"]?.takeIf { it.isNotBlank() }?.let { exitoCart.save(it) }
            }
            call.respondFragment { exitoCartPanel(exitoCart.cookie(), exitoCart.cartId()) }
        }

        // Pins or unpins a tracked row. Answers with the button in its new state; on the Pinned list an
        // unpin of a hand-pinned row answers empty and the row swap removes it. Added items stay on that
        // list whatever their pin, so they get the button back.
        post("/tracked/{id}/{action}") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val pinned = when (call.parameters["action"]) {
                "pin" -> true
                "unpin" -> false
                else -> return@post call.respondText(tr("unknown action", "acción desconocida"), status = HttpStatusCode.NotFound)
            }
            val also = call.request.queryParameters["also"]
                ?.split(',')?.mapNotNull { it.trim().toLongOrNull() }.orEmpty()
            val onPinnedView = call.request.queryParameters["view"] == "pinned"
            val (deal, added) = withContext(Dispatchers.IO) {
                repo.setPinned(listOf(id) + also, pinned)
                repo.findById(id) to manualItems.trackedAsins()
            }
            if (deal == null) return@post call.respondText(tr("no such item", "no existe ese producto"), status = HttpStatusCode.NotFound)
            val isAdded = deal.asin != null && deal.asin in added
            val removesRow = onPinnedView && !isAdded
            call.respondFragment {
                if (removesRow && !pinned) "" else pinButtonFragment(id, pinned, also, onPinnedView, removesRow)
            }
        }

        post("/tracked/{id}/hide") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)

            // `also` carries the variants folded into this row (see collapseVariants), which must go
            // with it. Non-numeric entries are dropped rather than failing the whole hide.
            val also = call.request.queryParameters["also"]
                ?.split(',')?.mapNotNull { it.trim().toLongOrNull() }.orEmpty()
            withContext(Dispatchers.IO) { (listOf(id) + also).forEach { repo.updateState(it, DealState.DISMISSED) } }

            // Empty body + an outerHTML swap removes the <tr>. No reload, and no stale row left
            // claiming to be tracked.
            call.respondText("", ContentType.Text.Html)
        }

        get("/deal/{id}") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@get call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val deal = repo.findById(id)
                ?: return@get call.respondText(tr("not found", "no encontrado"), status = HttpStatusCode.NotFound)
            val history = withContext(Dispatchers.IO) { repo.priceHistory(id) }
            val elsewhere = withContext(Dispatchers.IO) { repo.sameProductElsewhere(deal) }
            val pinnable = deal.source in trackingSources(app)
            val groceryPinnable = ShelfSection.entries.any { deal.source in grocerySources(app, it) }
            call.respondPage {
                page(deal.title) {
                    dealDetail(
                        deal, history, pinnable = pinnable, groceryPinnable = groceryPinnable, elsewhere = elsewhere,
                        // The feed's pin and hide buttons, for a row the feed can show; the others pin on their own tab.
                        feedRow = !pinnable && !groceryPinnable && deal.source !in feedHiddenSources(app),
                    )
                }
            }
        }

        post("/deal/{id}/state") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val state = call.request.queryParameters["value"]
                ?.let { runCatching { DealState.valueOf(it) }.getOrNull() }
                ?: return@post call.respondText(tr("bad state", "estado no válido"), status = HttpStatusCode.BadRequest)

            repo.updateState(id, state)
            // A dismissed row is not on the page after a reload, so it must not be after the click
            // either. Re-rendering it looked like Hide had done nothing: the row has no dismissed
            // styling, so it stayed put until the next reload. Empty body + the button's outerHTML
            // swap removes the <tr>, the same way /tracked/{id}/hide does.
            if (state == DealState.DISMISSED) return@post call.respondText("", ContentType.Text.Html)
            respondRow(id, repo)
        }

        post("/deal/{id}/co-shipping") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val value = call.request.queryParameters["value"]
                ?.let { runCatching { CoShipping.valueOf(it) }.getOrNull() }
                ?: return@post call.respondText(tr("bad value", "valor no válido"), status = HttpStatusCode.BadRequest)

            repo.updateCoShipping(id, value)
            respondRow(id, repo)
        }

        /**
         * Runs the real browser check for one deal.
         *
         * Synchronous on purpose, unlike `/refresh`: the click is a question and the answer belongs in the
         * row that asked it. It goes to the front of the shared browser's queue, so it waits at most for the
         * check in progress; past `coShippingPollWallWaitMillis` the row says it is still queued, and the
         * verdict lands on its own.
         */
        post("/deal/{id}/verify") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val checks = amazonChecks
                ?: return@post respondRow(id, repo, call.lang.tr("browser checks are not running in this copy of the app", "las revisiones con navegador no corren en esta copia de la app"))
            val click = withContext(Dispatchers.IO) {
                runCatching { checks.checkNow(id, app.defaults.coShippingPollWallWaitMillis) }.getOrElse { e ->
                    println("[verify] click failed for deal $id: ${e.message}")
                    com.luis.dealstracker.verify.AmazonChecks.Click.Failed(e.message ?: "error")
                }
            }
            respondRow(id, repo, verifyClickNote(click, call.lang))
        }

        // --- the shared Amazon browser: plain text, for the CLI and for looking in on it ---

        // The page the browser's own window rests on while idle; see BrowserViews.kt.
        get(BROWSER_PATH) {
            val status = com.luis.dealstracker.verify.AmazonBrowser.installed()?.status()
            call.respondPage { page(tr("Browser — Deals Tracker", "Navegador — Deals Tracker")) { browserPage(status) } }
        }

        get(BROWSER_PANEL_PATH) {
            val status = com.luis.dealstracker.verify.AmazonBrowser.installed()?.status()
            call.respondFragment { browserPanelFragment(status) }
        }

        get("/browser/status") {
            val w = com.luis.dealstracker.verify.AmazonBrowser.installed()
                ?: return@get call.respondText("no browser worker in this process", status = HttpStatusCode.NotFound)
            call.respondText(w.status().describe())
        }

        // Queues a batch now, as `./dt verify` does. Answers at once; the checks show in logs/app.log.
        post("/browser/verify") {
            val checks = amazonChecks
                ?: return@post call.respondText("no browser worker in this process", status = HttpStatusCode.NotFound)
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: app.defaults.coShippingBatchSize
            val (queued, _) = withContext(Dispatchers.IO) { checks.feed(limit, "verify") }
            val waiting = com.luis.dealstracker.verify.AmazonBrowser.installed()?.queuedCount() ?: queued
            call.respondText(
                if (queued == 0) "nothing new to check (all decided, MANUAL, in backoff, or already queued); $waiting waiting"
                else "queued $queued Amazon check(s); $waiting waiting in the browser queue. Follow logs/app.log.",
            )
        }

        // Closes the browser and holds the queue, so the profile can be used by hand (`./dt assisted`).
        post("/browser/pause") {
            val w = com.luis.dealstracker.verify.AmazonBrowser.installed()
                ?: return@post call.respondText("no browser worker in this process", status = HttpStatusCode.NotFound)
            val minutes = call.request.queryParameters["minutes"]?.toLongOrNull()?.coerceIn(1, 24 * 60) ?: 30
            w.pause(minutes)
            call.respondText("browser checks paused for $minutes min; the browser closes after the current check")
        }

        post("/browser/resume") {
            val w = com.luis.dealstracker.verify.AmazonBrowser.installed()
                ?: return@post call.respondText("no browser worker in this process", status = HttpStatusCode.NotFound)
            w.resume()
            call.respondText("browser checks resumed")
        }

        // --- watches ---

        get("/watches") {
            val all = watches.all()
            val counts = watches.alertCounts()
            // What the digest banner links to: everything waiting, plus the last day's sent alerts.
            val digest = if (app.defaults.watchDigestTimes.isEmpty()) null
            else watches.digestRows(sentSince = java.time.Instant.now().minus(java.time.Duration.ofHours(24)))
            call.respondPage {
                page(tr("Watches", "Búsquedas")) {
                    watchesPage(
                        all, counts, sourceNames(repo, app), categorizer.categoryNames, digest, app.defaults.watchDigestTimes,
                        heldCards = HeldCards.current,
                    )
                }
            }
        }

        get("/watches/{id}") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@get call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val watch = watches.findById(id)
                ?: return@get call.respondText(tr("not found", "no encontrado"), status = HttpStatusCode.NotFound)

            val fx = rates.current()
            val (candidates, matches, dealsById) = withContext(Dispatchers.IO) {
                val candidates = watches.candidates(watch, fx)
                val all = watches.matches(id)
                // Titles for the alert list. Looked up in one pass rather than per row.
                val deals = all.mapNotNull { repo.findById(it.dealId) }.associateBy { it.id }
                // Alerts that fired before the watch had its smallest screen go with the listings.
                val matches = all.filter { m -> deals[m.dealId]?.let { fitsMinScreen(watch.minScreenInches, it.title) } ?: true }
                Triple(candidates, matches, deals)
            }

            // Both tables sort independently, so each has its own parameter. An unknown column
            // falls back to the default rather than erroring, so a stale link still renders.
            val params = call.request.queryParameters
            val matchingSort = watchSortFrom(params, WatchSort.MATCHING_PARAM)
            val alertsSort = watchSortFrom(params, WatchSort.ALERTS_PARAM)
            val matchingPage = watchPageFrom(params)
            val matchingSource = watchSourceFrom(params)
            val digestRange = DigestRange.of(params["range"])
            val digest = withContext(Dispatchers.IO) {
                val inView = filterBySource(candidates, matchingSource)
                val moved = dailyChanges.forDeals(inView.map { it.dealId }, digestRange)
                val lines = digestLines(
                    moved, inView,
                    idOf = { it.dealId }, titleOf = { it.title }, currencyOf = { it.currency },
                    noteOf = { it.source },
                ).associateBy { it.dealId }.toMutableMap()
                // Alerts that fired in the range (today, for the default), whether or not their price moved.
                val windowStart = LocalDate.now().minusDays(digestRange.days - 1L).atStartOfDay(ZoneId.systemDefault()).toInstant()
                matches.filter { it.matchedAt >= windowStart }.forEach { m ->
                    val deal = dealsById[m.dealId]?.takeIf { matchingSource == null || it.source == matchingSource } ?: return@forEach
                    val existing = lines[m.dealId]
                    lines[m.dealId] = existing?.copy(kinds = existing.kinds + DigestKind.ALERT)
                        ?: DigestLine(m.dealId, deal.title, deal.currency, null, m.priceAtMatch, setOf(DigestKind.ALERT), m.evidence?.let { com.luis.dealstracker.i18n.localizeEvidence(it) })
                }
                lines.values.toList()
            }

            val hidden = withContext(Dispatchers.IO) { watches.hidden(watch.id) }

            call.respondPage {
                page(watch.name) {
                    askPanel(
                        "watch:${watch.id}",
                        tr(
                            "e.g. which is the best option for what I'm looking for, and why?",
                            "p. ej. ¿cuál es la mejor opción para lo que busco, y por qué?",
                        ),
                        offerSpecs = true,
                    )
                    digestBanner(digest, digestRange)
                    watchDetail(
                        watch, candidates, matches, dealsById,
                        sourceNames(repo, app), categorizer.categoryNames,
                        matchingSort, alertsSort, matchingPage, fx, matchingSource,
                        hidden = hidden,
                    )
                }
            }
        }

        post("/watches") {
            val draft = watchDraftFrom(call.receiveParameters())
                ?: return@post call.respondText(tr("a watch needs a name and terms", "una búsqueda necesita un nombre y términos"), status = HttpStatusCode.BadRequest)
            watches.create(draft)
            call.respondRedirect("/watches")
        }

        post("/watches/{id}") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val draft = watchDraftFrom(call.receiveParameters())
                ?: return@post call.respondText(tr("a watch needs a name and terms", "una búsqueda necesita un nombre y términos"), status = HttpStatusCode.BadRequest)
            if (!watches.update(id, draft)) {
                return@post call.respondText(tr("not found", "no encontrado"), status = HttpStatusCode.NotFound)
            }
            call.respondRedirect("/watches/$id")
        }

        post("/watches/{id}/enabled") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val value = call.request.queryParameters["value"]?.toBooleanStrictOrNull()
                ?: return@post call.respondText(tr("bad value", "valor no válido"), status = HttpStatusCode.BadRequest)

            watches.setEnabled(id, value)
            val updated = watches.findById(id)
                ?: return@post call.respondText("", status = HttpStatusCode.OK)
            call.respondFragment { watchRowFragment(updated, watches.alertCounts()[id]) }
        }

        // Hides one listing from one watch. Answers an empty body, so the row's outerHTML swap removes it.
        post("/watches/{id}/hide/{dealId}") {
            val id = call.parameters["id"]?.toLongOrNull()
            val dealId = call.parameters["dealId"]?.toLongOrNull()
            if (id == null || dealId == null) return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            watches.setHidden(id, dealId, hidden = true)
            call.respondText("", ContentType.Text.Html)
        }

        post("/watches/{id}/unhide/{dealId}") {
            val id = call.parameters["id"]?.toLongOrNull()
            val dealId = call.parameters["dealId"]?.toLongOrNull()
            if (id == null || dealId == null) return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            watches.setHidden(id, dealId, hidden = false)
            call.respondRedirect("/watches/$id#hidden")
        }

        // Adds one word to a watch's exclusions, from the "exclude word" field on a matching row.
        post("/watches/{id}/exclude") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            val watch = watches.findById(id) ?: return@post call.respondText(tr("not found", "no encontrado"), status = HttpStatusCode.NotFound)
            val term = call.receiveParameters()["term"].orEmpty()
            val updated = withExcludedTerm(watch.excludeTerms, term)
                ?: return@post call.respondText(tr("an exclusion is one word or phrase, without |", "una exclusión es una palabra o frase, sin |"), status = HttpStatusCode.BadRequest)
            watches.setExcludeTerms(id, updated)
            call.respondRedirect("/watches/$id")
        }

        post("/watches/{id}/delete") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondText(tr("bad id", "id no válido"), status = HttpStatusCode.BadRequest)
            watches.delete(id)
            // Empty body with an outerHTML swap removes the row, the same convention
            // respondRow uses when a deal vanishes mid-request.
            call.respondText("", ContentType.Text.Html)
        }

        // "Sync now" in a shelf tab's Last sync table: one store's crawl, started at once. Shelf
        // providers only -- the feed's sources have /refresh -- and never two crawls at a time.
        post("/sync/{source}") {
            val source = call.parameters["source"].orEmpty()
            val outcome = if (shelfSectionOf(app, source) == null) com.luis.dealstracker.ingest.IngestService.ManualRun.UNKNOWN
            else ingest.runNow(source) { crawl -> scope.launch(Dispatchers.IO) { crawl() } }
            println("[sync] manual sync of $source: $outcome")
            call.respondText(syncNowAnswer(outcome), ContentType.Text.Html)
        }

        // What a page's own script saw go wrong (thumbnails that failed or stalled: THUMB_LOADER_JS).
        // Only printed: the phone's browser cannot be watched from here, so it says what it saw.
        post("/client-log") {
            println("[client] " + clientLogLine(call.receiveText()))
            call.respondText("", status = HttpStatusCode.NoContent)
        }

        post("/refresh") {
            // Fire and forget: a full poll takes far longer than a request should.
            scope.launch(Dispatchers.IO) {
                runCatching { ingest.runAll() }
                    .onFailure { println("[refresh] failed: ${it.message}") }
            }
            call.respondText("started")
        }

        get("/health") {
            call.respondText("ok")
        }
    }
}

private suspend fun io.ktor.util.pipeline.PipelineContext<Unit, io.ktor.server.application.ApplicationCall>.respondRow(
    id: Long,
    repo: DealRepository,
    note: String? = null,
) {
    val updated = repo.findById(id)
    if (updated == null) {
        // Row vanished (e.g. deactivated mid-request); tell HTMX to remove it.
        call.respondText("", status = HttpStatusCode.OK)
    } else {
        call.respondFragment { rowFragment(updated, note) }
    }
}

/**
 * Sources for a dropdown: config plus whatever is already stored, so a provider added to
 * sources.yaml appears immediately, and one removed from it still lists its stored deals.
 */
private fun sourceNames(repo: DealRepository, app: AppConfig): List<String> =
    (app.providers.map { it.id } + repo.knownSources()).distinct().sorted()

/**
 * The Source dropdown on the feed and on Pinned: enabled providers only, and none of
 * [feedHiddenSources]. It used to list every provider and every source ever stored -- 24 on
 * 2026-11-02, among them the grocery stores, both Amazon providers, two disabled ones and a feed
 * last fetched in August -- and choosing any of those gave an empty page with no reason given.
 *
 * Pinned leaves them out too: their pins are listed on their own tabs (see [pinnedFeedFilter]). The
 * source the URL asks for is always kept, so a link to a since-disabled provider still shows what it
 * selects.
 */
internal fun feedSourceOptions(app: AppConfig, @Suppress("UNUSED_PARAMETER") screen: FeedScreen, current: String?): List<String> {
    val hidden = feedHiddenSources(app).toSet()
    val offered = app.enabledProviders.map { it.id }.filterNot { it in hidden }
    return (offered + listOfNotNull(current?.takeIf { it.isNotBlank() })).distinct().sorted()
}

/**
 * Providers whose rows belong on the tracked tab.
 *
 * Derived from the provider's declared intent rather than hardcoding `"amazon"`: a tracking
 * provider is one configured with `trackSearches`, the key that means "watch these specific
 * items" as opposed to `searches`, which means "sweep this retailer for offers". A second
 * tracking provider therefore appears on this tab by adding config, which is the same promise
 * the adapter layer already makes about adding a retailer.
 */
internal fun trackingSources(app: AppConfig): List<String> =
    app.enabledProviders.filter { it.list("trackSearches").isNotEmpty() }.map { it.id }.sorted()

/**
 * Every row the tracked tab can show, for the page and the Ask panel alike.
 *
 * Uncapped, unlike the feed. The tab filters and sorts in Kotlin, so the feed's default
 * `limit = 1000` truncated BEFORE any of that ran — and with the cheapest-first order the cut fell
 * on the dearest items. At 1,850 active amazon rows, an item added by URL at US$125 ranked #1,798
 * and was silently missing from the tab, as were two earlier additions: the add had worked, the
 * page just never loaded it.
 */
internal fun trackedDeals(repo: DealRepository, sources: List<String>): List<Deal> =
    if (sources.isEmpty()) emptyList()
    else repo.feed(FeedFilter(sources = sources, sort = "price", limit = Int.MAX_VALUE))

/**
 * Builds a [WatchDraft] from the form, or null when the two required fields are missing.
 *
 * Blank optional fields become null rather than empty strings or zeros, following the rule
 * the rest of the app holds to: blank means unknown, never zero. A `maxPrice` of 0 would
 * silently match nothing, and an empty `excludeTerms` string would be parsed as a term.
 */
internal fun watchDraftFrom(params: Parameters): WatchDraft? {
    val name = params["name"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val terms = params["terms"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return WatchDraft(
        name = name,
        terms = terms,
        excludeTerms = params["excludeTerms"]?.trim()?.takeIf { it.isNotEmpty() },
        categoryGroup = params["categoryGroup"]?.trim()?.takeIf { it.isNotEmpty() },
        sources = listOfNotNull(params["source"]?.trim()?.takeIf { it.isNotEmpty() }),
        minPrice = params["minPrice"]?.takeIf { it.isNotBlank() }?.toBigDecimalOrNull(),
        maxPrice = params["maxPrice"]?.takeIf { it.isNotBlank() }?.toBigDecimalOrNull(),
        currency = params["currency"]?.trim()?.takeIf { it.isNotEmpty() } ?: "COP",
        // Coerced rather than rejected: a 0-day window would make every rule dead, and a
        // silently useless watch is worse than a clamped one.
        lookbackDays = params["lookbackDays"]?.toIntOrNull()?.coerceIn(1, 365) ?: 30,
        crossSiteMinSpread = params["crossSiteMinSpread"]?.takeIf { it.isNotBlank() }
            ?.toBigDecimalOrNull()?.coerceAtLeast(BigDecimal.ZERO) ?: BigDecimal("15.00"),
        amazonTerms = params["amazonTerms"]?.trim()?.takeIf { it.isNotEmpty() },
        // A checkbox sends nothing when unticked, so absence is "off". Safe because the form
        // always renders it; the default-on lives in the form's checked state, not here.
        requireCoShipping = params["requireCoShipping"] != null,
        maxShippingCost = params["maxShippingCost"]?.takeIf { it.isNotBlank() }
            ?.toBigDecimalOrNull()?.coerceAtLeast(BigDecimal.ZERO),
        // Clamped into the column's range rather than rejected, like the lookback window.
        minScreenInches = params["minScreenInches"]?.trim()?.toIntOrNull()?.coerceIn(10, 150),
    )
}

/**
 * The note under a row after a Verify click, or null when the verdict itself says it all.
 *
 * Every answer that leaves the verdict UNKNOWN needs words, or the row swaps back looking untouched and the
 * button appears broken.
 */
internal fun verifyClickNote(click: com.luis.dealstracker.verify.AmazonChecks.Click, l: com.luis.dealstracker.i18n.Lang): String? {
    return when (click) {
        com.luis.dealstracker.verify.AmazonChecks.Click.NothingToCheck -> l.tr(
            "nothing to check — already decided, your own verdict, or no ASIN",
            "nada que revisar: ya está decidido, lo marcaste tú, o no tiene ASIN",
        )
        com.luis.dealstracker.verify.AmazonChecks.Click.StillQueued -> l.tr(
            "still queued behind another check — the verdict appears here on its own; reload in a minute",
            "sigue en cola detrás de otra revisión; el resultado aparece aquí solo, recarga en un minuto",
        )
        // Actionable rather than merely accurate: the wall is a button in the Chrome window on the Mac.
        is com.luis.dealstracker.verify.AmazonChecks.Click.NeedsHuman -> l.tr(
            "Amazon asked for a human check. Click \"Continue shopping\" in the Amazon Chrome window, then verify again.",
            "Amazon pidió una verificación humana. Haz clic en \"Continue shopping\" en la ventana de Chrome de Amazon y vuelve a verificar.",
        )
        is com.luis.dealstracker.verify.AmazonChecks.Click.Unavailable -> l.tr(
            "the browser can't check right now (${click.reason}) — try again in a few minutes",
            "el navegador no puede revisar ahora (${click.reason}); intenta en unos minutos",
        )
        is com.luis.dealstracker.verify.AmazonChecks.Click.Failed -> l.tr(
            "the check failed (${click.reason}) — see the app log",
            "la revisión falló (${click.reason}); mira el log de la app",
        )
        is com.luis.dealstracker.verify.AmazonChecks.Click.Checked -> when {
            click.outcome.unclear > 0 -> l.tr("the page did not state it either way", "la página no lo indicaba en ningún sentido")
            click.outcome.checked == 0 && click.outcome.protectedManual == 0 -> l.tr("nothing to check", "nada que revisar")
            else -> null
        }
    }
}

/** Query parameters the filter form round-trips, so a submitted value survives re-render. */
internal val FILTER_PARAMS = listOf(
    "q", "source", "category", "minDiscount", "maxPrice", "minScore", "co", "state", "sort", "only", "hideWatched", "hideNoShip",
)

/**
 * Filter parameters that cannot remove a row from the page.
 *
 * `sort` only reorders, and `state` is fixed server-side by [pinnedFeedFilter] and has no control
 * on that screen. So neither can be the reason a pin is missing, and treating either as a
 * narrowing filter would offer to clear something that was never excluding anything.
 */
private val NON_NARROWING_PARAMS = setOf("sort", "state", "hideWatched", "hideNoShip")

/**
 * Builds a [FeedFilter] from the filter form's query parameters.
 *
 * Shared by the feed page and the Excel export rather than duplicated, for the same reason
 * `IngestService.excludePatterns` is shared between ingest and `--purge-excluded`: two
 * copies of a filter definition drift, and the failure is silent — an export that quietly
 * disagrees with the page it was taken from.
 *
 * Note what the defaults do when the form is untouched, since it is not "no filter":
 * dismissed deals are excluded, and `DealRepository.criteria` additionally restricts every
 * query to active deals. [DealsExport] writes both facts into the exported file.
 */
internal fun feedFilterFrom(params: Parameters): FeedFilter = FeedFilter(
    sources = listOfNotNull(params["source"]?.takeIf { it.isNotBlank() }),
    search = params["q"]?.takeIf { it.isNotBlank() },
    minDiscount = params["minDiscount"]?.takeIf { it.isNotBlank() }?.toBigDecimalOrNull(),
    maxPrice = params["maxPrice"]?.takeIf { it.isNotBlank() }?.toBigDecimalOrNull(),
    states = params["state"]?.takeIf { it.isNotBlank() }
        ?.let { runCatching { listOf(DealState.valueOf(it)) }.getOrNull() }
        // Dismissed deals are hidden by default -- that is the point of dismissing
        // them -- but remain reachable via the State filter.
        ?: listOf(DealState.NEW, DealState.SEEN),
    coShipping = params["co"]?.takeIf { it.isNotBlank() }
        ?.let { runCatching { listOf(CoShipping.valueOf(it)) }.getOrNull() }.orEmpty(),
    minScore = params["minScore"]?.takeIf { it.isNotBlank() }?.toIntOrNull(),
    categoryGroups = listOfNotNull(params["category"]?.takeIf { it.isNotBlank() }),
    onlyPromoted = params["only"] == "promoted",
    onlyLowestEver = params["only"] == "lowest",
    // On unless the form says otherwise. An unchecked checkbox submits nothing, so the form
    // sends a trailing hidden `0`; `params[]` returns the FIRST value, which is the box's `1`
    // when it is ticked and that `0` when it is not.
    hideWatched = params["hideWatched"] != "0",
    hideNoShip = params["hideNoShip"] != "0",
    // "relevance" (promoted first, then recency, then discount) rather than "discount",
    // which buries every source that publishes no list price.
    sort = params["sort"]?.takeIf { it.isNotBlank() } ?: "relevance",
)

/**
 * Provider types whose rows stay off the feed: the ones that fetch items whether or not they are
 * on offer.
 *
 * The feed ranks offers. `amazon` stores the operator's clothing in their size and
 * `amazon-watch` stores whatever a watch searched Amazon for — both at full price as often as not,
 * and both already shown where they belong (Tracked, and each watch's page). `vtex-grocery` is the
 * whole food catalogue of two stores, ~15,000 rows that would bury the feed's cap, judged on its own
 * tab against its own history. By type rather than by id, so a second provider of either kind stays off the feed without a code change.
 */
private val FEED_HIDDEN_TYPES = setOf("amazon", "amazon-watch") + GROCERY_TYPES

/** The provider ids [FEED_HIDDEN_TYPES] resolves to, enabled or not — disabling one keeps its rows. */
internal fun feedHiddenSources(app: AppConfig): List<String> =
    app.providers.filter { it.type in FEED_HIDDEN_TYPES }.map { it.id }.sorted()

/**
 * The feed's own filter: [feedFilterFrom] with the fetch-everything providers left out.
 *
 * Shared by the feed, its export and its Ask panel, for the reason [feedFilterFrom] is shared.
 * Pinned does not use it, since it does not default to one source: see [pinnedFeedFilter].
 */
internal fun feedScreenFilter(params: Parameters, app: AppConfig): FeedFilter {
    val source = feedSourceParam(params, app)
    return feedFilterFrom(params).copy(
        sources = listOfNotNull(source.takeIf { it.isNotBlank() }),
        excludeSources = feedHiddenSources(app),
    )
}

/** The provider the feed opens on, because it is the one whose deals are community-vetted. */
internal const val FEED_DEFAULT_SOURCE = "slickdeals"

/**
 * The feed's effective `source`: what the form sent, or [FEED_DEFAULT_SOURCE] when the URL has no
 * `source` at all. A blank value is a choice -- the "all" option submits `source=` -- so only an
 * absent parameter falls back, and "all" stays one click away. Blank means all. The default is
 * skipped when that provider is not enabled, so a config without it still shows something.
 */
internal fun feedSourceParam(params: Parameters, app: AppConfig): String {
    if (params.contains("source")) return params["source"].orEmpty()
    return FEED_DEFAULT_SOURCE.takeIf { id -> app.providers.any { it.id == id && it.enabled } }.orEmpty()
}

/**
 * The feed's Pinned scope, as a [FeedFilter].
 *
 * Shared by `/pinned`, `/pinned/export.xlsx` and the Ask panel for the same reason [feedFilterFrom] is
 * shared by the feed and its export: two copies of a filter drift, and the failure is silent.
 *
 * The overrides are deliberate:
 *
 *  - **`states` is fixed, not read from the query string.** The screen renders no State control
 *    (see [FeedScreen]), so honouring `?state=DISMISSED` here would let a hand-edited URL turn the
 *    page into a general feed while its heading still said "pinned". Every state is shown: a pin
 *    is a pin whatever else the row says.
 *  - **`includeInactive`** is what keeps a pin visible after its offer ends. See the field's
 *    own comment: retirement is keyed on `last_seen_at` alone and never consults the pin.
 *  - **The feed's hidden sources stay out**, as on the feed. Tracked and grocery rows are pinned too,
 *    but their pins live on their own tabs' Pinned lists -- 300 staples here would bury the deals.
 *
 * Everything else — search, source, category, sort, the chip presets — comes straight from
 * [feedFilterFrom], so the feed's whole filter bar works here unchanged.
 */
internal fun pinnedFeedFilter(params: Parameters, app: AppConfig): FeedFilter = feedFilterFrom(params).copy(
    excludeSources = feedHiddenSources(app),
    states = emptyList(),
    pinnedOnly = true,
    includeInactive = true,
    // The checkbox is not rendered here, and a pin is yours whether or not a watch covers it.
    hideWatched = false,
    hideNoShip = false,
)

private fun String.toBigDecimalOrNull(): BigDecimal? = runCatching { BigDecimal(this) }.getOrNull()
