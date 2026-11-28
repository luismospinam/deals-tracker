# Deals Tracker

Tracks discounts across several sites, keeps every price observation so a real
discount can be told apart from an inflated list price, and shows everything in one
filterable local page.

## Quick start

Setting up on a new machine? See **[SETUP.md](SETUP.md)** — prerequisites, secret files,
verification and troubleshooting.

```bash
docker compose up -d          # Postgres (start Docker Desktop first)
./dt run                      # migrates on boot, serves http://localhost:8080
```

Use `./dt`, not `./gradlew`. It's a one-line wrapper that pins JDK 21 via macOS's
`/usr/libexec/java_home`, so it works regardless of which `java` is on your PATH — the
original machine's default was JDK 8, which cannot run Gradle 8.10. Nothing
machine-specific lives in `gradle.properties`.

One-off fetch without starting the server:

```bash
./dt run --args="--fetch-once"
./dt run --args="--fetch-once --source=exito"
```

Tests (no database or network needed — they run against captured fixtures):

```bash
./dt test
```

## Sources

| Provider | Type | Status |
|---|---|---|
| `slickdeals` | `rss-slickdeals` | working, filtered to Amazon-only |
| `exito` | `vtex` | working |
| `carulla` | `vtex` | working |
| `easy` | `vtex` | working — Cencosud home improvement, config-only |
| `olimpica` | `vtex` | working — config-only |
| `jumbo` | `vtex` | working — Cencosud hypermarket, config-only; **cleaning aisle excluded by category** |
| `alfa` | `vtex` | working — bathroom-fixture maker, config-only; **its prices never compare across sites** |
| `fullhogar` | `shopify` | working — public `products.json` |
| `kaiuhome` | `woocommerce` | working — Colombian furniture maker; public Store API, `salas` category (sofas, sofá camas, puffs) |
| `grupomansion` | `prestashop` | working — theme grid; selectors are config |
| `alkomprar` | `algolia` | working — public search key; **100% GTIN coverage** |
| `homecenter` | `falabella-next` | working — Sodimac; **category crawl only**, robots disallows its search |
| `falabella` | `falabella-next` | working — keyword search allowed |
| `amazon` | `amazon` | working — tracks named items **in your size**; heavily rate-limited |
| `amazon-watches` | `amazon-watch` | working — searches amazon.com for each watch's **Amazon terms** |
| `exito-grocery` | `vtex-grocery` | working — whole food catalogue **priced at Exito Laureles**, twice daily |
| `exito-colombia-grocery` | `vtex-grocery` | working — the same **at Exito Colombia** (Suramericana) |
| `carulla-grocery` | `vtex-grocery` | working — whole food catalogue **priced at Carulla Laureles**, twice daily |
| `pricesmart-americas-grocery` | `pricesmart` | working — PriceSmart food catalogue **at Medellín Las Américas**, twice daily |
| `pricesmart-poblado-grocery` | `pricesmart` | working — the same **at Medellín El Poblado** |
| `mercadolibre-co` | `mercadolibre` | **disabled** — search API policy-blocked |
| `rappi-medellin` | `rappi` | **disabled** — no adapter |
| Makro | — | **deferred** — RSC payload, store-scoped, see BLOCKERS.md |
| Corona | — | **blocked** — publishes no list price at all, see BLOCKERS.md |

Ten sources across eight independent owners, which is what makes the cross-site comparison
mean anything: Grupo Éxito (Éxito, Carulla), Falabella (Falabella, Homecenter), Cencosud
(Easy), Olímpica, Fullhogar, Grupo Mansión, Alkomprar, and Amazon via Slickdeals.

### "Cheaper elsewhere" means "cheaper among these nine"

It has never meant "cheapest in Colombia", and it cannot. The limit is worth knowing because
it is easy to forget: a Google search for `RS57DG4000B4CO` turned up **Grupo Mansión at
2,999,000** while the cheapest tracked source had it at 3,299,900. That is how Olímpica,
Fullhogar, Grupo Mansión and Alkomprar came to be added — Google as a *discovery* tool for which
retailers matter, then each one added as a first-class source.

**Google itself is deliberately not a source.** Its `robots.txt` disallows `/search`, and this
app respects robots elsewhere (Homecenter's search is off for exactly that reason; Rappi and
Corona are shelved over it). A paid SERP API would be legitimate but gives strictly worse data
than a direct fetch: a price snapshot with no dependable list price, no stock truth, and no
history — and `LOWEST_IN_WINDOW` is built from history that can only be accumulated by polling.

So when a watch fires, the wording names the rival it actually measured against rather than
claiming a market-wide best price.

See **[BLOCKERS.md](BLOCKERS.md)** for why the two disabled sources are blocked, the
evidence behind each conclusion, reproduction commands, and the V2 notes for tackling
them with a headless browser.

### Adding or removing a source

Adapters model a *protocol*, not a site, so most changes are config-only in
`config/sources.yaml`:

- another VTEX retailer → new block with `type: vtex` (Éxito, Carulla, Easy, Olímpica)
- another Shopify store → new block with `type: shopify` and its collection handles
- another PrestaShop store → `type: prestashop`, plus selector overrides if its theme differs
- another Algolia-backed store → `type: algolia` with its app id, public search key and index
- another Falabella-group store → `type: falabella-next`
- another Slickdeals feed → new block with `type: rss-slickdeals`
- another MercadoLibre country → change `siteId`
- turn any provider off → `enabled: false`

Four of the ten sources arrived as config alone. That is the whole return on modelling a
protocol rather than a site.

A genuinely new platform needs a new `DealSource` implementation plus one line in
the registry in `App.kt`. Everything downstream is provider-agnostic.

## Reading the columns: how do you know it's actually a deal?

Three independent signals, because no single one is available for every source.

**"Off" (discount %)** — computed from the source's own list price. Reliable for Éxito and
Carulla, which publish a real `ListPrice`. **Empty (`—`) for every Slickdeals row**: that
feed publishes a sale price with nothing to compare it against, so no discount can be
computed. An empty cell means *unknown*, not *zero*.

**"Score" (community vote)** — Slickdeals' Thumb Score, present on 100% of its items
(observed range −14..+384, median ≈20). This is the only deal-quality evidence available
where the discount is unknown: it's what the site's community concluded. **0 or below
means they voted it down** — several "Renewed MacBook Pro" listings score −14, and without
this column they looked identical to a +384 deal. Empty for Éxito, Carulla and
MercadoLibre, which publish no equivalent. Filter with **Min score**, sort by
**community score**.

**"Signals" (our own price history)** — the only signal we compute ourselves, and the one
that can't be gamed by an inflated list price. "lowest yet" and "↓ $X" require an actually
observed decline from a recorded peak. Worth little on day one and more every day the
poller runs.

So for a Slickdeals row today: the discount is unknown, the score tells you what the
community thought, and price history will tell you the truth in a few days.

## What counts as a deal

Éxito flags roughly **94%** of its catalog as discounted, so `ListPrice > Price` is
not a signal by itself. A deal is promoted when **either**:

1. the advertised discount clears `minDiscountPercent` (default 25%), or
2. the price is below the lowest value ever recorded for that item.

Rule 2 is immune to inflated list prices but produces nothing on the first run, so
expect the first day or two to be threshold-driven and noisier. Everything ingested
is stored and browsable regardless; the threshold only governs what gets flagged.

Slickdeals is a special case: it publishes no list price at all, so neither rule can
fire. Because the frontpage is already community-curated, it sets
`promoteAllNew: true` — otherwise the source would be silently filtered to nothing.

## Config tab

`/config` holds what used to need an editor and a restart. Values are stored as `cfg.*` rows in
`app_settings` on top of `config/sources.yaml`; each field shows the file's value greyed, and
clearing it (or saving the file's own value) deletes the row, so a later edit to the file is never
shadowed by a stale copy. `ConfigOverrides.apply` lays them over the file and `LiveConfig` holds the
result; the job loops read it on every tick, so a change applies without a restart except where the
page says "after restart" (the Ask panel, built once at boot).

- **My cards** — every card a crawl has priced, with its stores and reading count. See *Card-only
  prices* below for what ticking one does.
- **Schedules and jobs** — poll interval (15–720 min), shipping checks (every N polls, items per
  run), watch digest and pinned-post times (`off` allowed), history thinning, each scheduled crawl's
  run windows (validated: no overlaps, none across midnight), with the next run of each.
- **Sources** — pause a source the file enables; its rows stay. A source the file disables cannot
  be switched on here: those are off for reasons (`BLOCKERS.md`).
- **Notifications** — whether each Discord webhook is set. They are secrets, so they stay in `.env`.

A value that no longer parses is ignored rather than fatal, so a bad row cannot stop the app booting.
Amazon pacing (delays, wall waits) is deliberately not here: it was found empirically, and its history
lives in the comments of `sources.yaml`.

## Backups

The database is dumped every night at `defaults.backupTimes` (03:00) to **`backups/nightly/`** in the
project folder -- `/Users/luismiguelospina/Documents/projects/deals-tracker/backups/nightly/` on this
Mac, as `deals-YYYY-MM-DD-HHMM.dump`. The 14 newest are kept (`backupKeep`, ~60 MB each). The project
sits in `~/Documents`, which iCloud syncs here, so each dump also leaves the machine. `backups/` is
gitignored. Set `backupDir` in `sources.yaml` to an absolute path to put them elsewhere.

`pg_dump -Fc` runs inside the Postgres container (`docker exec deals-tracker-db ...`), so it always
matches the server's version and needs no password on a command line. Each dump is written as
`.partial`, read back with `pg_restore --list`, and only then renamed. A dump cut short never counts
as a good one and never pushes a good one out of the 14. A night the Mac slept through runs when it
wakes. A failure alerts once (desktop and Discord), is retried hourly, and shows on the Config tab,
which also has **Back up now**.

To restore one (this replaces the current data; stop the app first):

    pkill -f 'com.luis.dealstracker.AppKt'
    docker exec -i deals-tracker-db sh -c 'pg_restore -U "$POSTGRES_USER" -d "$POSTGRES_DB" --clean --if-exists' \
        < backups/nightly/deals-2026-11-03-0300.dump

To look inside one without touching the live database, restore into a scratch database instead
(`createdb` a `deals_check` in the container and pass `-d deals_check`).

## Source health

Every 5 minutes `ops.SourceHealth` reads each source's latest runs from `fetch_runs` and flags one
that stopped working. The adapters catch their own errors, so a store that blocks us or changes its
page shows up as runs that **return nothing**, not as errors. One empty run is routine (Amazon has
them); **3 in a row** (`healthFailAfterRuns`) is broken, and 2 for the scheduled grocery crawls,
which run only two or three times a day. A run left unfinished for over 3 hours since this boot
counts as hung. One left unfinished by a restart does not count. A source not tried for twice its
schedule plus an hour is **overdue**, but only while the poller is visibly running, so a Mac that
slept blames no source.

**A source can also be half broken**: still returning items while the store refuses most requests.
Fullhogar answered HTTP 429 to 4 of its 5 collections on 16 of 19 runs (2026-11-22), and health said
"ok", because a run with any items counted as good. Every request an adapter makes through
`PoliteHttp` is now counted against its run (`sources.RequestTally`, a coroutine-context element, so no
adapter had to change). `fetch_runs` keeps `requests`, `failed_requests` and `failure_note` (`V49`). A
run that returned items but lost **at least a quarter** of its requests (`LOSSY_SHARE`) is *lossy*.
Lossy and empty runs make one streak, and a streak of lossy runs reaches the same threshold to
alert as **losing requests**, with how many were lost and why ("the last lost 4 of 5 requests: HTTP 429 ×4").
A quarter catches one dead collection out of five. It ignores one search term in thirty timing out.
A 404 is an answer, not a failure. So is a status an endpoint gives when it has worked:
VTEX Intelligent Search answers 406 with a good body every time, and the VTEX adapters pass
`fineStatuses = INTELLIGENT_SEARCH_OK` so those are counted fine (without it, the first day raised a
false "losing requests" on Exito, "62 of 121 requests failed: HTTP 406 ×62"). And a refused request whose page the adapter then
reads another way lost nothing: Amazon's plain requests are mostly refused with a 503 and the same
page is read through the browser profile, so `AmazonFetcher` calls `RequestTally.recovered` after a
browser read succeeds (without it, every Amazon run read as "39 of 44 requests failed: HTTP 503 ×39").
A refusal the browser could not read either still counts. Runs from before `V49`, and the Amazon browser (which does not go
through `PoliteHttp`), are judged by their items alone.

**A store that rate-limits is asked less, not more.** `PoliteHttp` honours a `Retry-After` of up to
60s once per request. If the store still refuses after that wait, or asks for longer, the host is
left alone for the wait it asked for (one minute to 30), and its other requests fail at once without
being sent. Before this, three backed-off tries per collection, 2.4s and 4.8s apart, hit Fullhogar
fifteen times an hour against its `retry-after: 60`.

A source that breaks alerts once, with a desktop banner and a Discord post
(`DISCORD_HEALTH_WEBHOOK_URL`, or the watch digest's channel). It alerts once more when it works
again. The alerted set is kept in `app_settings`, so a restart does not repeat an alert. The Config
tab's Sources table shows each source's state and why.

## Promo reminders

Bank and payment codes that recur on a fixed day, like **BANCOLMARTES** (the first Tuesday of the
month: US$10 off Amazon from US$60 paying with Bancolombia), are applied at checkout, so no crawl
sees them. They live in `promo_reminders` (V37, seeded with BANCOLMARTES) and are managed on the
Config tab. On the promo day and the day before:
- a strip under the masthead on every page;
- under each qualifying row's price (right store prefix, currency, minimum), the price after the
  code ("BANCOLMARTES today → US$89.99");
- at the reminder time (08:00), a desktop banner and a Discord post (`DISCORD_PROMOS_WEBHOOK_URL`,
  or the watch digest's channel) listing your pinned and tracked items that qualify, with their
  price after the discount.

Each reminder is sent once, remembered as `promo_sent.<id>` in `app_settings`.

## Agents: MCP server, purchase log, suggestions

The app serves its data to AI agents over **MCP** (Model Context Protocol) at
`http://127.0.0.1:8091/mcp` (`agent.McpServer`, `agent.AgentTools`). Its tools:

- `grocery_search`, `grocery_pinned`, `grocery_aisles`: grocery rows with unit price, usual price and
  the other chain's price, the same rules the Groceries tab uses;
- `product`, `price_history`: one row in depth, history as the days the price changed;
- `purchases`, `promos`, `past_suggestions`;
- `sql`: read-only SQL for anything else;
- `suggest`: the only tool that writes. It adds a row to the suggestions inbox.

**Who can reach it.** Only this Mac, holding the token:
- It has its own port bound to 127.0.0.1. The Cloudflare tunnel forwards 8080 only.
- Every request needs `Authorization: Bearer <.mcp-token>`. The token is generated on first boot,
  owner-readable only and gitignored. Delete the file and restart to rotate it.
- Requests with Cloudflare headers, or a foreign `Origin` (a web page), are refused.
- `sql` connects as `deals_agent`: not a superuser, `SELECT` on an allow-list of tables only
  (never `app_settings`, which holds the Exito login), read-only transactions, a 10 s timeout and
  a 500-row cap. Postgres enforces this, not the app. The role's password is random per boot and
  never stored. A restore into a fresh server may report errors about `deals_agent` grants; they
  are harmless, and the next boot recreates the role.

The web UI and Postgres also listen on 127.0.0.1 only (`DEALS_HTTP_HOST=0.0.0.0` reopens the UI).
The phone keeps working through the tunnel, which connects from this Mac.

**Sign-in for anything that is not this Mac** (`web/TunnelGate.kt`). The tunnel's address is public, and
the UI can change config, fill the Exito cart and spend the Claude plan, so a request that did not come
from this machine needs a session:

- Set `DEALS_PASSCODE` in `.env`. It is read when the file changes, so no restart. **Unset or blank
  refuses every remote request** (HTTP 403) rather than letting it in.
- A request is local only when its socket is loopback and it carries no `Cf-*` header; cloudflared runs
  here, so tunnelled traffic is loopback too and the headers are what tell it apart. Local requests
  (the browser on the Mac, `curl`, the watchdog) never see the sign-in.
- The right passcode sets `dt_session` for 30 days: an expiry signed with `.session-secret` (created on
  first boot, gitignored) and the passcode, so changing the passcode or deleting the file signs
  everyone out.
- Five wrong passcodes from one address, or fifty overall, lock the sign-in for 15 minutes.
- Without a session only `/login` and `/static/` answer.

To use the tools from your own Claude Code (run in this folder):

    claude mcp add --transport http deals http://127.0.0.1:8091/mcp \
        --header "Authorization: Bearer $(cat .mcp-token)"

The tools also work headless on the Claude Code login (no API key), tested 2026-11-03. Pass
`--mcp-config` with the server and `--strict-mcp-config`, `--tools ""` and `--allowedTools
"mcp__deals__*"`. Do not pass `--safe-mode`: it turns MCP servers off. `--bare` needs an API key.

**Purchase log** (`purchases`, V38). Adding to the Exito cart is when the operator buys. The tracker's
own Exito cart is read every 30 minutes and right after a cart-button add. A product that appears or
grows is logged as bought, and one taken out of the still-open cart is un-logged. Items added in Exito's
phone app go to that app's own cart, which cannot be read, so they are not seen.

**Exito orders** (`exito_orders`, `exito_order_items`, V43; `exito.ExitoOrderSync`). Every
`exitoOrdersEveryHours` (12) the app reads the account's own order history from
`https://tienda.exito.com/api/oms/user/orders`, with the login the cart button already holds. Orders belong
to the account, not to a browser, so this also sees orders placed from the phone app. A normal read is
one request; an order's detail is read only when it is new or its `lastChange` moved (a status, a
substitution). `./dt run --args="--sync-exito-orders"` reads now.

- **Each line keeps three prices from the order**: `unit_price` (paid, after discounts), `store_price`
  (the shelf price) and `list_price`. The sum of `unit_price * quantity` is the order's total.
- **And what the tracker had at that moment**: the line's tracked row (`deal_id`), its latest reading
  when the order was placed (`tracked_price`, `tracked_card_price`) and its usual price then
  (`tracked_usual`, the Groceries definition). Orders from before a product was tracked have none.
- **A line is matched to the row of the store that sold it** (the item's seller is the store's
  `regionSeller`), then to any Exito row with its product id, then by barcode. Never to another retailer.
- **Weighed goods**: `unit_price` is per pack (`unit_multiplier` of a kg), while `store_price`,
  `list_price` and the tracked prices are per kg. Grapes at 9,980/kg in a 0.5 kg pack paid 3,493.
- **No personal data is stored.** The order document also carries the address, the account holder's name
  and the card's digits; the parser reads none of them. `payment_names` ("Mastercard") is kept.
- **The login behind it is renewed each morning without opening the shop**: one call to
  `tienda.exito.com/api/vtexid/refreshtoken/webstore` from the signed-in profile, which exchanges the
  30-day refresh token for a new 24-hour login. Loading `www.exito.com` headless ends at Cloudflare's
  check page (both runs on 2026-11-12), so the page is only the fallback. A run that leaves the old
  login in place posts once to the health channel.
- **Only `tienda.exito.com` answers**; `www.exito.com` returns 404 for the same path.

The agents' `purchases` tool reads the cart log and these orders as one series (cancelled orders left
out), and both tables are readable through `sql`. Placing an order empties the tracker's cart without
changing its id, which the cart log reads as everything being taken out, so on its own it ended up empty
after each order; the orders are what keeps the bought items.

**The grocery agent** (`agent.GroceryAgent`, `agent.AgentRunner`) runs daily at `groceryAgentTimes`
(08:15, after the morning crawl). A morning the Mac slept through runs on waking. It runs `claude -p` on
the Claude Code login, so it uses plan usage and needs no API key: Sonnet, medium effort, a US$1.00 cap
per run. The first runs (2026-11-03) cost US$0.10-0.19 and took 15-25 s. The command keeps it to the
MCP tools above (see `claudeCommand` for each flag and why), and it runs in
`~/Library/Application Support/deals-tracker/agents` so that no CLAUDE.md applies. Its brief
(`groceryAgentSystemPrompt`) works through:
- past answers;
- the pinned list, purchases and promos;
- searches beyond the pinned list (for switch and pin ideas);
- a history check on every candidate;
- at most `groceryAgentMaxSuggestions` (8) suggestions, each citing its numbers.

A good run posts its suggestions as a desktop banner and to Discord (`DISCORD_AGENTS_WEBHOOK_URL`, else
the groceries channel). A failed scheduled run alerts once and retries hourly. Each tool call is logged
as `[mcp] grocery#<run> <tool> <args> -> <size>`. The Config tab's **Agents** section lists recent runs
with outcome, suggestions and cost, and has **Run now**. Time, model, effort and budget are under
Schedules.

**Suggestions** (`suggestions`, V38) show above the grocery table, answered in place: *Pin it* or
*Got it*, or *Dismiss* with an optional reason. The answers and reasons are what the next agent run
reads. Open suggestions expire after 7 days.

**The order agent** (`agent.OrderAgent`, `agent.OrderTools`, V47) fills one Exito cart each morning at
`orderAgentTimes` (08:45, after both Exito morning crawls), for pickup and payment before noon. It runs like
the grocery agent (`claude -p`, the same model, effort and budget), with its own tools:
- `order_context`: what was bought on this weekday in the last 12 weeks, and every product bought before or
  pinned that is on promotion today, priced at both Exitos (shelf, usual, held cards' prices, the promotion's
  last day); and its own recent runs, with the operator's feedback and whether each cart was ordered.
- `exito_prices`, `basket_totals`: the basket at each store, in cash and with each held card. One cart is one
  store (one pickup point) and one payment, and card promotions do not stack, so it picks both for the whole cart.
  Stores are compared on the items both sell (`shared_items_total`): a clearly cheaper store wins; within ~3%, the
  one that sells more of the wanted items; and only when both sell the same items, Laureles.
- `order_begin`, `order_add`: the only tools besides `suggest` that change anything. Each run gets a fresh cart
  of its own (`agent_orders.cart_id`); the 🛒 button's carts are never touched, nor adopted. Adds go through
  `ExitoCart.addTo`, so the cart is Compra y Recoge at the chosen store, as the 🛒 button's is.

One unit of each product, no spending cap. A day with nothing on promotion makes no cart, which is expected.
The result is the **Today's cart** panel on Groceries > Pinned: store, card to pay with, total, the saving against
usual prices, each item with its reason, and **Open this cart**, which checks pickup and goes on to Exito (it works
on the phone through the tunnel). Under it, a feedback box saved on the run (`agent_runs.feedback`), which the next
runs read first, and the earlier runs. A ready cart posts a desktop banner and a Discord post (the agents' channel)
linking to the panel through the tunnel's current address, read from `logs/tunnel.log`. A morning slept through is
skipped rather than run in the afternoon, when the morning promotions are over; **Run now** works at any time.
A cart is "ordered" once an Exito order carries its `cart_id`.

## UI

Styles live in `src/main/resources/static/app.css`, served via Ktor `staticResources` —
**not** compiled into a Kotlin constant, so a style change needs only a browser refresh
rather than a Gradle rebuild. Bump `CSS_VERSION` in `Views.kt` when editing it, to defeat
browser caching.

The deal list is built for scanning several hundred rows. Three facts are meant to read
at a glance and everything else is deliberately quieter: discount magnitude, whether the
price genuinely came down, and Colombia shipping status.

Design decisions worth not undoing:

- **Do not put `overflow: hidden` on `.deals`.** It establishes a new containing block
  and breaks `position: sticky` on the header, which then covers the first row. Corners
  are rounded on the edge cells instead.
- **`width` on a `th` is only a hint** under table auto-layout. The actions column needs
  `flex-wrap: nowrap` to stop its buttons wrapping onto two lines.
- **Meta items are each wrapped in a `span`.** Bare text nodes are not flex items, so the
  container's `gap` doesn't separate them and values ran together as
  `exito exito.comAccesorios de computador`.
- **Signal chips require evidence.** `price <= minPriceEver` is trivially true for any
  deal whose price never moved (the minimum includes the current observation), so it put
  "lowest yet" on every row. It now also requires `maxPriceEver > price` — an actually
  observed decline. Likewise "new" is time-bounded to 24h rather than keyed on
  `state = NEW`, which never changes until you act on a row.
- **Colour is never the only cue.** The discount ramp always renders the number, and
  shipping states carry a glyph plus text.
- **Slickdeals' `category` is a forum name** ("Hot Deals" on nearly every row), so
  generic values are suppressed via `GENERIC_CATEGORIES`.

## The deal page

`/deal/{id}` is where a decision gets made, so it carries what the feed row does and more:

- **Links to the shop and to Amazon.** A Slickdeals row's link is the forum thread, so an ASIN also
  gets `amazon.com/dp/<ASIN>`. Each link is named after where it goes.
- **The feed's buttons** (pin, hide, ships / doesn't, verify). They post to the same endpoints as
  the feed and reload the page, rather than swapping in a feed-shaped row.
- **Colombia shipping**, for imports and anything not a plain yes.
- **Same product elsewhere**: active listings at other retailers sharing a GTIN or brand + model key,
  the watches' cross-site rule, cheapest first, with the difference in percent. Never across currencies.
- **A chart with axes.** Readings sit at their real time, not evenly spaced, and the line steps, since a
  price holds until the next reading. High and low on the left, first and last date below.

## Pinned (the feed's)

One gesture across the app: **☆ pin**. On the feed it marks a deal; on Tracked and Groceries it
marks an item or a staple. All three store it the same way, in `pinned_at`, and each tab lists its
own pins under its own **Pinned**: the feed's at `/pinned`, beside All deals. Tracked and grocery
pins stay off the feed's list, as their rows stay off the feed. A pin survives every poll and the
toggle reverses itself.

The screen reuses the feed's own `filterForm` and `dealTable` via `FeedScreen`, so search,
sort, the chip presets and the Excel export (which has a **Pinned** column) all work there
unchanged. It *is* the feed restricted to rows you chose, not a second presentation of them.

Three things here are load-bearing:

- **A retired pin is kept, marked `expired`.** This is the only query in the app that
  does not filter on `is_active`. Retirement is keyed on `last_seen_at` alone —
  `deactivateStale` never reads the pin — so without the exception a pin would vanish
  48h after its source stopped returning it, which reads as "it was never kept" rather
  than "the offer ended". The price on an expired row is the last one recorded, not a
  current one, which is why the chip is there at all.
- **Hide is not offered on a pinned row.** Hiding something you chose to keep is a contradiction;
  the button returns once you unpin. Pinning a hidden row (from its deal page) unhides it.
- **Unpinning from `/pinned` posts to `/pinned/{id}/remove`**, which answers with an empty body so
  htmx's `outerHTML` swap deletes the row. `POST /deal/{id}/unpin` performs the same update but
  answers with a rendered row, which on this page would leave something claiming to be pinned
  among the pins.

Until `V33__favorites_become_pins.sql` the feed had its own copy of the gesture, **Favorites**: a
`FAVORITE` value of the single-valued `state` column (`SAVED` before V14). V33 moved every favorite
to `pinned_at` (as `SEEN`) and dropped the value, and `/favorites` redirects to `/pinned`.

## Tracking Amazon items in one size

Slickdeals only carries what its community posted, so a Nike hoodie you actually want is
absent unless a stranger submitted it. The `amazon` provider queries amazon.com directly for
terms you name, and tracks **the child ASIN matching your size**.

Configure it entirely in `config/sources.yaml`:

```yaml
options:
  sizeShoes: "8"        # Amazon's own label, exactly
  sizeTops: "Medium"    # spelled out, NOT "M"
  sizeBottoms: "Small"
listOptions:
  trackSearches: ["nike men running shoes", "adidas men hoodie", ...]
```

Garment type is inferred from each term (`shoe`/`sneaker` → shoes, `hoodie`/`shirt` → tops,
`pant`/`jogger` → bottoms), so adding a search does not mean declaring its type.

### Why a size is a whole feature and not a filter

**On Amazon a size is a distinct child ASIN with its own price and stock.** "The price of this
hoodie" is not a fact; only "the price of this hoodie in Medium" is. Every other adapter here
deliberately collapses variants to the cheapest one — right for a fridge, wrong for clothing,
where it faithfully reports the price of a garment that does not fit. So one deal row is one
child ASIN is one size, the same call `FalabellaNextSource` makes keying on `skuId`.

The size is appended to the title (`… — Medium`) because `deals` has no size column, and two
sizes of one garment must not read as duplicate rows.

### Things that are easy to get wrong here

Each of these was a real bug caught by a live run, not a hypothetical:

- **Matching is exact — never a prefix.** One Nike listing offers `8`, `8 Wide`, `8 X-Wide`,
  `8.5` and `8 Women/7 Men`. A `startsWith("8")` matches all five, four of them the wrong shoe.
- **`M` is not translated to `Medium`.** Amazon spells sizes out. An alias table would be a
  guess that resolves to a real ASIN of the wrong size — a silent failure at a real price,
  strictly worse than tracking nothing.
- **`Accept-Language` must not be sent twice.** Ktor's `header()` *appends*, so `PoliteHttp`'s
  hardcoded `es-CO` plus a caller's `en-US` sent both and let the server choose. Amazon read
  the pair as Spanish and served `8,5 mujer/7,5 hombre`, so an exact match on `8.5` found
  nothing and **33 garments were cached as "size unavailable" when they stock it**. `PoliteHttp`
  now omits its default when the caller sets one; `SizeMatcher` also reads a decimal comma as a
  decimal point, so a Spanish page still resolves.
- **A page with no readable size dimension is a miss, not a one-size item.** Tracking the
  parent directly stored an adidas hoodie whose own title reads `X-Large` as the Medium being
  tracked.
- **Never conclude anything from a page that is not demonstrably a product page.** Amazon's
  interstitial replaces the listing, so it has no `#productTitle` and no variation payload —
  indistinguishable from "this size is not made" unless you check. A verdict is only cached
  when `#productTitle` is present.
- **Watch terms are deliberately ignored here.** `IngestService` merges every watch's terms
  into every provider's `searches`; this provider reads **`trackSearches`** instead. Before
  that, a run searched Amazon for `inodoro` and `televisor` and stored 33 TVs and toilets as
  `Fashion`, spending most of a scarce request budget on items it cannot size.

### Currency is read per row, not assumed

Amazon served this machine **COP** on some runs (`COP 234,124.82`) and **USD** on others
(`$49.00`), so neither is a safe constant and the currency is parsed from each price string.
That makes this a fourth money format: comma groups thousands *and* dot is the decimal, which
neither existing parser handles — applying one is a factor-of-100 error, and a test pins it.

Because one source can carry mixed currencies, watches convert before they compare — see
[Comparing across currencies](#comparing-across-currencies). A currency the rate does not cover
is still never compared: US$189.99 against COP 700,000 read raw is a ~100% "saving".

### Expect it to be partly refused

Measured with the project's own user agent and no spoofing: two requests returned full markup,
the **third returned 503**. `robots.txt` permits `/s` and `/dp/` for a generic agent (the
blanket `Disallow: /` entries there target named AI crawlers), so the approach is to identify
ourselves, go slowly, and stop when refused.

When plain HTTP is throttled the adapter escalates to the **headed Chrome profile the shipping
verifier already maintains**, as a job on the shared Amazon browser (see
[The shared Amazon browser](#the-shared-amazon-browser)), queued ahead of the checks so the two can
never fight over the profile. Sustained use gets that walled too, and then a run tracks few items or none. It
degrades to *fewer* items rather than wrong ones, and repeated polls accumulate coverage the
way Slickdeals does — so `maxItemsPerSearch` is deliberately small.

The size → child-ASIN mapping is cached in `build/amazon-size-cache.tsv` (gitignored, safe to
delete) because it is a fact about the catalogue rather than about price. That makes the steady
state roughly one request per tracked item.

### Shoes that are never tracked

`excludeShoeTitlePatterns` and `excludeShoeBrands` on the amazon provider drop a result at ingest, like
`excludeTitlePatterns`, but only when the row is a shoe (its size starts with a digit). Today: wrestling,
golf and basketball shoes, and any shoe by Wilson. Baseball items and pajamas of any type are in `excludeTitlePatterns`. Golf polos and basketball hoodies are untouched.
`--purge-excluded --source amazon` applies the same rules to stored rows (it deletes their history).

### Books and movies are kept off the feed

The slickdeals provider's `excludeTitlePatterns` drop books (eBook, Kindle Edition, hardcover, paperback,
audiobook, book sets) and movies (Blu-ray, DVD, Steelbook, "4K UHD + Digital", complete series). They
match the format words, not the "Books & Media" category, which also holds TVs, pens and vinyl.

### Types the title does not name

The type tags (shoes, hoodies, boxers, pants, shirts, other) come from the nouns in the title. Amazon's
search tiles truncate and abbreviate, so "Men's Tech 2.0 1/2 Zip" or "Mens Estro 19 JSY" names no
garment and landed under `other`. Those rows are sent to Claude once each (`ask/TypeClassifier.kt`, at
boot and after every crawl of a tracked source), and the answer is kept in `deals.type_ai` (V46).
`other` is an answer too, so a title that says too little ("Men's Slim") is not asked about again. A
title that does name a garment always wins over a stored answer.

### Rows that do not ship to Colombia are not re-read

A row with a "does not ship" verdict is hidden on the tab by default and its verdict is never asked for
again, so its page is no longer re-read every two days unless it is pinned (`WORTH_A_PAGE_READ`). With
no page read vouching for it, it is retired once the search stops returning it (`staleAfterHours`).

### Pinning says what the chain's other store has

A grocery pin covers every store of the chain: `setPinned` pins each copy that exists, and `inheritPins`
pins a copy that appears later. So pinning at Exito Laureles also pins the product at Exito Colombia.
The pin answers with a toast saying what was found at the other store: green with its price there, amber
when that store does not sell it or is out of it. The row itself is the response body, so the notice
travels in the `HX-Trigger` header (`pinNotice` in `web/GroceryViews.kt`). Chains with one store say nothing.

### Exito login renewal: what a "Success" with no token means

VTEX ID answers the refresh call with `status=Success` and a `refreshAfter` time, and issues no new token
before that time (about 20 hours after the last one). So the 06:00 renewal can run and get nothing. When that
happens the renewal keeps whichever login lasts longer, the saved one or the one already in the Chrome profile
(`outlastsSaved`), and retries hourly. "Exito login was not renewed" is only sent once the saved login is
expired or has under two hours left (`loginRunningOut`). The renewal itself has a limit: it runs on the
profile's refresh token (`vid_rt`), which lasts 30 days from the last real sign-in and is not extended by
renewing. Once it is gone the alert says "Exito sign-in ended" and only signing in again in the Chrome window
helps; its end date is kept in `exito_signin_ends`, and "Exito sign-in ends soon" is sent once a day in its
last three days. A headed `--exito-session --renew --save` now waits
for Cloudflare's check page to clear instead of closing at once.

## Watches — hunting one thing over weeks

The feed answers "what is discounted?". A **watch** answers the question you actually have:
*I want a fridge, keep looking and tell me when a good one turns up.* Manage them at
`/watches`; they live in Postgres, so adding one needs no restart.

A watch does two jobs, and the second is what makes it more than a saved search:

1. **It steers fetching.** Its terms are handed to every adapter that can search — VTEX via
   `?ft=`, Slickdeals via `q=` — so a fridge gets found even though nobody configured an
   appliance category on every site. Config-declared searches are merged, not replaced.
2. **It scores everything ingested**, on every source. Sources that cannot keyword-search
   (Homecenter's robots.txt disallows its search URLs) are covered by this half alone.

Two rules fire alerts, and both are deliberately hard to satisfy:

| Rule | Fires when |
|---|---|
| `LOWEST_IN_WINDOW` | the price beats the cheapest price *previously recorded* for anything the watch matches, across all sources, inside `lookback_days` |
| `CROSS_SITE_SPREAD` | the same product — same validated GTIN, or brand + model code — is at least `cross_site_min_spread`% cheaper here than at another retailer |

```bash
./dt run --args="--check-watches"              # evaluate now instead of waiting an hour
./dt run --args="--check-watches --dry-run"    # print what would fire, write nothing
```

Alerts arrive as **one macOS notification a day**, at `defaults.watchDigestTimes` (19:00), covering
every watch, biggest price gap first; clicking it opens the **Latest digest** table on `/watches`.
The hourly check still records each alert as it fires, and the watch page shows it at once; only the
banner waits. Sent per watch per cycle instead, Televisor and Nevera fired 98 between them in the week
to 2026-11-02. Set `watchDigestTimes: []` to go back to that.

```bash
./dt run --args="--watch-digest --dry-run"     # the banner and ranking the next digest would send
```

With `DISCORD_WATCHES_WEBHOOK_URL` set in `.env`, the digest is also posted to Discord: every alert, one
line each, linked to the retailer. An alert counts as sent if either the banner or the post went out.

The gap is stored per alert (`gap_percent`, V31): under the rival for a cross-site alert, under the
watch's earlier floor for a new low.

Tune a watch from the row that is wrong. Each Matching-now row has **hide**, which removes that one
listing from that watch (V32; the "Hidden from this watch" list brings it back), and **exclude word…**,
which adds a term to the watch's exclusions for a whole class of junk. The word is typed rather than
guessed: the only word unique to Nevera's 1.3 cu ft drinks cooler was its brand.

### Searching Amazon for a watch

A watch can also search amazon.com: fill in **Amazon terms** on its form, in English
(`55 inch 4k tv | smart tv 65`). The `amazon-watches` provider runs those searches each poll —
20 items per term, at most 3 pages — and links every row it finds to the watch that asked for it
(`watch_sourced_deals`, V15). Blank means the watch does not search Amazon.

- **A separate field, not the watch's terms.** Those are Spanish, for Colombian retailers, and
  amazon.com answers `televisor` poorly. Every Amazon page load is also scarce — the host starts
  refusing after a few — so each term should be one worth spending a request on.
- **Linked rows are candidates even though their titles do not match.** "SAMSUNG 55-Inch Class
  Crystal UHD" contains no Spanish term, so matching on the title alone would fetch rows for the
  watch and never show them to it. Only the matching is widened: exclusions, the price band and
  the category still apply.
- **Each row carries the watch's category**, so a TV found for a "TV & Video" watch lands there
  whatever its English title matches. `Categorizer` takes a source category that is already a
  bucket name as it stands.
- **Separate from the `amazon` provider** so that its rows stay off Tracked, and its requests are
  not spent from the clothing searches' budget.
- **Neither Amazon provider appears on the feed**, which ranks offers; both fetch items whether or
  not they are discounted. Pinned is unaffected. Slickdeals' Amazon deals are still on the feed.
- **Shipping is not counted.** An Amazon TV is compared at its item price, even though freight
  to Colombia can nearly match it (`$248.68` on a `$267.99` TV). The rows get the usual
  automatic shipping check, and it shows on the feed and the Tracked tab.

### Card-only prices (CMR)

Falabella and Homecenter charge less when you pay with the group's CMR card, and a watch's
"Matching now" table now shows it: the Sensi Dacqua toilet `487197` is **799,900 cash and
589,900 with CMR** at both stores, and that 210,000 used to be invisible. The chip reads
`CMR only −26.25% → $589,900`, under the cash price rather than instead of it, and the
**Price · card** header sorts by the biggest card saving. Éxito and Carulla's "Mastercard −20%"
rides the same column, so /groceries and a watch page word it identically.

- **The cash rules never read it, and both halves of that matter.** An alert has to rest on the price
  anyone can pay, since holding the card is not a given. And the data could not support the
  comparison anyway: a Homecenter category listing publishes a CMR price on **6 of 288 rows**
  (measured 2026-09-29 across all seven configured categories) against **37 of 56** on a
  Falabella search, so a row carrying one would appear to undercut rivals that merely do not
  publish theirs. Same call `/groceries` makes for "vs usual". A test pins it.
- **`cmrPrice` is still not the sale price.** `FalabellaNextSource.resolveOffer` keeps discarding
  it — reading it as the price would make Falabella win every cross-site comparison it enters —
  and `cardOfferOf` captures it separately. The two tests sit next to each other on purpose.
- **Two names for one field.** Falabella sends `cmrPrice`, Homecenter sends `CMR`. One adapter
  serves both, so accepting a single name would silently halve the coverage.
- **The percentage is derived, against the cash price.** This is the mirror image of VTEX, where
  the teaser publishes a percentage and the price must be computed. Against `normalPrice`
  instead, Falabella's first nevera would read 47% rather than 3% — that larger number is the
  shelf discount the **Off** column already reports, not what the card saves.
- **A CMR "Ahorra $150.000 por compras superiores a $1.699.900" is not a card price.** It arrives
  as a `multiPurposeIcon` blurb and is a condition on a whole basket, so it produces nothing.
- **`CMR` is its own `CardScope`**, not `STORE_CARD` (`V20`): that label names Tarjeta Éxito y
  Carulla, which cannot pay a Homecenter price.
- **On the feed, the deal page and the Excel export too** (`V34`). The latest reading's card price and
  the lowest card price ever are kept on `deals` by the same trigger as `obs_min_price`, so the feed
  shows the chip under the cash price without reading the history table. The deal page adds the
  lowest card price, and says so when there is no card price today — "no card price today · lowest
  with card $2,179,900" is what tells you whether to wait. The export gets **Card price**, **Card**
  and **Lowest card price** columns. Off, the score and every sort stay on the cash price.
- **`CARD_LOW`: the one rule that does read it, and only for cards you hold.** Tick them under
  **My cards** on the Config tab (`app_settings.held_cards`). A watch then also fires when a held
  card's price is under everything the watch could have been bought for before — cash, or with
  those cards — worded "new low with CMR" in the banner, the digest and Discord. Holding the store
  card also covers Mastercard offers (it is one); the reverse is not true. It stays quiet when the
  cash price is itself a new low (the cash alert already names the listing), on a listing converted
  from another currency, and with no history, like the cash rule. The 2%-coverage objection above
  is why it is opt-in rather than folded into `LOWEST_IN_WINDOW`: it can only ever see the stores
  that publish a price for your card.
- **"My cards" applies on every tab.** With cards picked, each card chip — feed, Tracked, Pinned,
  the deal page, Groceries, watch pages — shows the best price *your* card pays, ticked (`✓ CMR
  only …`), and fades the best offer of a card you don't hold rather than hiding it. The "Price ·
  card" sorts, the deal page's "lowest with your cards" and the export's Card price columns follow
  the same choice. With nothing picked, every screen behaves as it did before the setting existed.
- **Every offer is kept, not just the cheapest** (`V35`). `price_observations.card_offers` holds the
  best offer per card on each reading; `card_price` stays the cheapest of them, so older readers are
  unchanged. Without this, Exito's 423 L Electrolux (1,899,000 with a bank's BIN table, 1,999,000
  with Addi) recorded only the first, and an Addi holder saw a price they cannot pay. An Easy
  teaser good on both cards ("COD Y TMC") is now an offer for each, where it used to be TMC alone.
- **The cards on offer come from the crawls** (`card_programs`, one row per card and store, kept by
  the observation trigger). Exito's price tables name payment ids that used to be filed as an
  anonymous "Card": 2/209 are **Visa**, 4/210 Mastercard, 102 **Addi** (also Easy's `SW T. INT ADDI`
  teasers). Old readings were renamed where one card promotion explains them (`V35`), except Exito
  price-table readings that also carried an unnamed BIN table, which went back to "Card" (`V36`):
  a price table publishes no percentage, so nothing says which of the two the stored price was. A
  bank's BIN list is still not mapped to a bank, so those offers stay "Card" and never count as yours.

Easy runs two card programmes of its own, and the Milán toilet `1505557` is **299,900 cash and
269,900 with Tarjeta Más Cencosud** — captured as `TMC only −10% → $269,900`. Two things about
that store are unlike every other VTEX one here:

- **It is the only provider read over Intelligent Search** (`useIntelligentSearch` in
  `sources.yaml`). `catalog_system`, which serves every other VTEX store, returns `teasers: null`,
  so no card price exists to find — that is why `easy` had 0 card prices across 106,461
  observations. **Do not turn the flag on for Éxito.** Measured 2026-09-29 over the 13 live watch
  terms: Éxito answers `query=nevera` with nothing (`recordsFiltered=0`) while `ft=nevera` returns
  results, so three terms — `nevera`, `freidora de aire`, `air fryer` — would silently go to zero.
  Carulla and Easy lose none. Éxito's own card prices already arrive through `exito-grocery`.
- **`PRECMAX` is *precio máximo*, a price and not a discount.** `MaximumUnitPriceDiscount` is in
  cents, so the percentage is derived against the cash price, as with CMR. The toilet carries two
  such teasers, 269,900 and 299,900; the second merely restates the cash price and is dropped by
  the strict "must beat the shelf" rule.
- **A percentage teaser restricted by card BIN is deliberately ignored.** Those are frequently
  already applied in the shelf price — Combo Tairona is 411,920 with a `PriceWithoutDiscount` of
  514,900 and a 20% teaser, and 514,900 × 0.80 reproduces 411,920 exactly (7 of 32 such rows), and
  others compute to *more* than the cash price. With no way to tell a live one from a spent one,
  none is taken. Coverage is 41% of Easy's rows without them, and a wrong card price is worse than
  none.
- **`TMC` and `CODENSA` are separate scopes** (`V21`). Easy's BINs form two disjoint halves plus
  their union, and the teaser name agreed with the BIN set in 185 of 185 cases (`TMC`, `COD`,
  `COD Y TMC`). A teaser good on both is recorded as TMC, the card in hand.

### Comparing across currencies

A watch compares every candidate in its own currency. A USD listing is converted at Colombia's
official **TRM**, fetched once a day from datos.gov.co (dataset `32sa-8pi3`, no key). If that
fails, the app uses `defaults.usdCopRate` in `config/sources.yaml` (3200). The price band, the
30-day floor and the cross-site rule all use the converted price, so an Amazon TV can fire
"undercuts exito".

- **The alert says which rate it used**: `… — converted: amazon-watches US$399.99 at 3,264.39
  COP/USD (TRM 2026-09-24)`. A claim that rests on the fallback says `(config)`.
- **The ledger stores the quoted price**, in the deal's own currency. Storing the converted one
  would re-announce an unchanged dollar price every time the peso strengthened.
- **The watch page shows both**: `US$399.99 ≈ $1,305,723`. It sorts and highlights by the
  converted figure.
- **A currency the rate does not cover** (neither COP nor USD) is still judged only against its own kind.

### Set a minimum price. This is not optional.

Searching `nevera` on Éxito returns **fridge magnets, organiser trays, clamps and cooler
bags** — ranked above actual fridges. Measured on the real feed:

| Watch config | Candidates | Alerts |
|---|---|---|
| `nevera \| refrigerador`, no floor | 110 | **74, every one junk** |
| `+ min price 800.000, category Appliances` | 37 | 2 |
| `+ exclude "dispensador \| organizador \| portatil \| plegable"` | 34 | 0 |

Every one of those 74 "beat the floor" — a 15.900 fridge magnet beats a 949.900 floor
trivially. Without a floor the feature is pure noise on day one.

### Things that are easy to get wrong here

- **`min_price` is tested against the highest price the listing has ever *actually* reached**,
  not today's price. Testing today's price throws away exactly the deal you wanted: a fridge
  marked down from 1.09M to 849k falls below an 800k junk floor and disappears. It is
  deliberately **not** compared against `list_price` either — that let an 8-bottle wine
  cooler selling at 529.900 clear a 1.000.000 fridge floor on the strength of a self-declared
  1.399.900 "before" price. `max_price` is your budget, so that one *does* test the current
  price.
- **A watch is silent on its first run, by design.** The floor is built only from
  observations recorded *before* the one being judged, so with one observation per listing
  there is nothing to beat. "The cheapest of forty fridges" is a minimum, not news. This is
  the same trap `Deal.isAtLowestEver` fell into, where `price <= minPriceEver` was trivially
  true and put "lowest yet" on every row.
- **A brand-new listing with no history of its own still fires**, because the floor comes
  from the other candidates. That is the most valuable alert there is.
- **Term matching is accent-insensitive** (`unaccent`, V9). Éxito writes `Nevecon`, Carulla
  writes `Nevecón`, and the same Electrolux side-by-side is listed at both — the exact pair
  the cross-site rule exists to find. Note also that **`nevecón` is a different word from
  `nevera`**: 14 active listings matched neither `ILIKE` nor trigram until the term was added.
- **Alerts are announced once.** The `watch_matches` ledger re-announces only on a *lower*
  price, so a standing bargain does not banner every hour. A failed send leaves
  `notified_at` null so the next cycle retries.

## Groceries at Laureles

`/groceries` covers Exito's and Carulla's whole food catalogue, priced and stocked at **Exito
Laureles** and **Carulla Laureles**, and checks each item against its own history. The providers
are `exito-grocery` and `carulla-grocery`, of type `vtex-grocery`. Groceries no longer appear on
the feed, which keeps tech and appliances from Exito and Carulla.

### Store-scoped prices without a browser

The national catalogue gives the wrong price for a grocer, or no price at all.
`catalog_system`, the API `VtexSource` reads, returned *Mix de brotes 30 gr* at `Price 0, qty 0`.
At Carulla Laureles the same item costs **5,838** (list 8,340). Exito's pork cut cost 13,350
nationally and 14,160 at Exito Laureles.

The site's "¿Cómo quieres recibir tu pedido?" picker needs no cookie. Each store is its own VTEX
seller, and **Intelligent Search** takes a `regionId` equal to `base64("SW#<seller>")`, which
prices and stocks every product at that one seller:

| Store | `regionSeller` | how it was found |
|---|---|---|
| Carulla Laureles | `carulla729` | `/api/checkout/pub/pickup-points?geoCoordinates=-75.59;6.245` |
| Exito Laureles | `exitocol037` | same endpoint on exito.com |
| Exito Colombia | `exitocol031` | same endpoint on exito.com |

To change stores, change `regionSeller` in `config/sources.yaml`.

### Two Exitos, one row

Exito Laureles and Exito Colombia are separate providers, but the tab shows **one row per product
per chain**, priced at the cheaper store that has it in stock today. The **Store** column names
that store and lists the other store's price underneath. Stores join a chain through
`options.chain` and get their tag from `options.storeLabel`.

Each store keeps its own rows and price history, so **vs usual always compares a store with
itself**. Merging the histories would read Colombia's normal shelf price as a 39% drop from
Laureles'. Pinning a product pins it at both stores, so the pin survives when the cheaper store
changes. If one store's copy is out of stock, the other store's copy is shown, whatever the price.

**Across chains**, the Store column also shows the same barcode at the other chain — e.g.
"Carulla $10,080 +5.0%" under an Exito row — linked to that copy's history and in amber when the
other chain is cheaper. Only on-shelf copies in the same currency count, and only the page on screen
is looked up. Exito and Carulla share ~4,400 barcodes; PriceSmart lists none, so it has no rival.

Clicking the **Store** header (or the "Other chain" tag) sorts by how much cheaper the other chain
is; that looks up every row in view rather than the page (~0.3s on All items).

The first full crawl of both stores, on 2026-09-24:

| | items |
|---|---|
| at both stores | 6,021 |
| — same price | 5,815 |
| — cheaper at Laureles | 178 |
| — cheaper at Colombia | 28 |
| only at Laureles | 1,166 |
| only at Colombia | 1,587 |

Prices mostly match, and the gaps are in meat and produce. The bigger gain is **stock**: the second
store adds 1,587 items that Laureles doesn't carry.

### Things that are easy to get wrong here

- **Every Intelligent Search response is HTTP 406, successful ones included.** This holds whatever
  the headers are. The first live run trusted the status code and read 0 products, so the adapter
  judges a response by whether its body parses.
- **50 pages is a hard cap.** Page 51 returns 400 `"Page should not exceed 50 pages."`, which limits
  one query to 2,500 items. Exito's `despensa` holds 2,967, so any category over the cap is split
  into its children via the facets endpoint.
- **`hideUnavailableItems=true` means in stock at this store.** It cut Exito `mercado` from 66,214
  products to 12,891. An item missing from its store's latest crawl disappears from the tab the
  next day instead of lingering until `staleAfterHours`. A pinned one stays, greyed out as
  `unavailable`.
- **Weighed goods are priced per kg** on this API too. The existing `unitMultiplier` scaling
  applies unchanged, and the multiplier is also the pack weight used for unit pricing.

### What counts as a deal

An item is a deal when it is **at least 10% under its usual price**. The usual price is the
**median of its daily prices over the previous 30 days**. Today is excluded, and each day counts
once, using its last reading. Items with fewer than **3** earlier days are shown as `new` and never
count as deals, so **the Deals view is empty for the first three days by design**. The store's list
price is not used, because Exito flags ~94% of its catalogue as discounted.

### Unit price

The unit price is shown per 100 g, per litre, or per unit, and is sortable. The pack size comes
from the weighed multiplier or from the title (`(600  gr)`, `Espinaca Baby  150  gr`, `(12  und)`);
when a title names more than one size, the last one wins. A title with no unit word gets no size
rather than a guess. Coverage on the first crawl was 99.8% at Carulla and 98.9% at Exito.

### Pins

The ☆ pin button adds a staple to the **Pinned** screen, the third tab beside Deals and All items,
the way the feed's Pinned sits beside All deals. Pinned shows every pin whatever aisle is picked, and it
keeps a staple that Laureles stopped stocking, greyed out as `unavailable`. Unpinning there
removes the row immediately. Pins use their own column
(`pinned_at`, V16) rather than a `DealState`, so it never overwrites a hide (and since V33 the feed pins the same way). Pins
send no alerts.

**Pinned is grouped by aisle**, one accordion per aisle, closed until opened: with ~180 pins the flat
list was a long scroll to one product. Each heading gives the aisle's pin count and how many are a
deal today, so the bargains a closed list would hide are still announced. The aisle with the most pins
comes first, the page's sort applies inside each aisle, and nothing is paged. A search opens the aisles
it left. Which aisles are open is remembered in the browser (`localStorage`), so a pin, a sort or a
reload does not close them. **One list** (`?list=flat`) is the earlier ranked list across every aisle.
Deals and All items are not grouped.

### Where the price stands

Every grocery row, on all three views, says how today's shelf price sits against its own history
(`priceStanding` in `GroceryViews.kt`): a coloured left edge, and a chip under the price so the colour
is never the only cue.

| Standing | Rule | Edge | Chip |
|---|---|---|---|
| lowest | at the lowest price ever recorded, having been higher | green, full height | `lowest ever` |
| near | within 5% of that lowest | soft green, half | `+3.2% over lowest` |
| high | 10% or more over its usual price | amber, half | `+12.0% over usual` |

- **"Having been higher" is required**, as for the feed's "lowest yet": a price that never moved sits at
  its minimum trivially.
- **The shelf price only**, like "vs usual": a one-day card price does not light a row up.
- **Not for a row off the shelf**, whose price is the last one seen.
- The **Lowest ever** header sorts by how close today's price is to it (`sort=lowest`), and each aisle
  heading on Pinned counts its pins at their lowest.
- **Each row carries a 30-day price line** (`web/PriceTrend.kt`), under "30d low" on Groceries and
  under "Change" on Tracked: the day's cheapest reading, drawn as steps and placed by date, with the dot
  for today green at the line's low and amber at its high. Loaded for the rows on screen only
  (`GroceryRepository.dailyPrices`); a row with under two days of history has none.
- **Tracked uses the lowest and near rules too** (`trackedStanding` in `TrackedViews.kt`): the same
  edge, with the `↓ lowest` badge or a quieter `near +0.2%` in its Low column. It has no usual price,
  so no amber.
- **An aisle can be overridden per store subcategory**: `listOptions.aisleOverrides`, entries of
  `Store's subcategory name = Aisle`, matched against the product's own category trail (deepest level
  wins, accents and case ignored). Exito and Carulla file "Carnes especiales" under Charcutería; the
  override sends it to Meat & fish. It costs no extra requests.
- **Pinned items are filed by Claude, not by the store's category** (`ask/AisleClassifier.kt`). Exito
  keeps biscuits under Despensa and breaded nuggets under Pollo, so the Pinned accordions put them in
  Pantry and Meat & fish. Each pinned product is sent once to `claude -p` (title, brand, store category;
  no tools, same login as the Ask panel) and the answer is kept in `deals.aisle_ai` (V45), which every
  grocery screen reads ahead of `grocery_group`. Null there means "not asked yet": a pass runs a minute
  after boot, about 15 seconds after any pin, and once a day for whatever a failed call left behind.
  Only pinned rows are ever sent, the same title at two stores is asked once, and the answer stays if
  the item is unpinned. To have a product asked again, set its `aisle_ai` back to null.

### Orders

**Groceries > Orders** (`/groceries/orders`, `web/OrderViews.kt`) is the fourth button of the Groceries
strip, not a tab of its own. It lists the Exito orders stored by `ExitoOrderSync` (V43), newest first,
one accordion each, and compares every line with what the tracker knew when the order was placed:

- **Shelf then**: the price without a card, as last read before the order (`tracked_price`). On a
  phone it sits under Paid, and only where the two differ.
- **Usual then**: the item's usual price on that day, stored with the line (`tracked_usual`).
- **Lowest then**: the lowest price recorded up to the order, card prices included, read from
  `price_observations` when the page loads.
- **vs usual**: the percent and the money for the quantity bought. Fruit sold by the half kilo is
  compared with half the per-kilo price (`unit_multiplier`).

Each order's heading names how it was paid (`payment_names`: "Tarjeta Éxito y Carulla", "Mastercard",
"Pago contra entrega"). The saving is split in two: **by timing** is usual minus shelf (the shelf price
was low that day, whoever paid), **by card** is shelf minus paid. A line with no shelf reading counts
wholly as timing.

An order's saving and the totals at the top count only the lines that had a usual price, so an order
from before the tracker read those items says "no price history" rather than "saved $0". Lines the
tracker follows outside the grocery aisles (a fridge on the same account) are left out, and cancelled
orders are not listed.

### Cadence

Each grocery store is crawled inside daily **windows**, at a minute picked per store per day
(`runWindows`). The minute is random-looking but fixed for that day, so a restart doesn't re-roll it,
and requests don't land on the same :00 every morning. A dedicated check runs every **5 minutes**,
separate from the hourly cycle, so a 40-minute window can't fall between two polls. A window missed
while the Mac slept runs once at the next check.

| Store | Morning | Midday | Evening |
|---|---|---|---|
| Exito Laureles | 07:00–07:40 | 10:30–11:10 | 17:00–17:40 |
| Exito Colombia | 07:45–08:30 | 11:15–11:55 | 17:45–18:30 |
| Carulla Laureles | 07:00–08:00 | — | 17:00–18:00 |

The windows come from 2026-09-25's morning-vs-afternoon comparison:

- **Exito reprices during the day.** 220 of 7,202 Laureles items changed, and 204 of those went **up**:
  morning promotions ending. Its homepage said so: "30% con Mastercard en frutas y verduras 6:00 am a
  11:59 am". That's why the midday Exito window ends **before noon**; a 12:00 run would miss exactly
  those promotions.
- **Carulla barely moved** (7 of 4,736), so it runs twice a day.
- **The two Exitos share one website**, so their windows sit side by side and never overlap.

Fixed `runAtHours` and `intervalHours` still work for other providers; `runWindows` wins when a
provider sets more than one of them.

### Kept for analysis: promotions, stock, banners

Price readings say *that* a price moved, never *why*. Each grocery crawl also records the "why", with
no extra requests to the stores' APIs:

- **`promotions`:** one row per promotion name per store, such as
  `cmp_20_prov_mcdo_fruver_franja_ID19665_1ene_31dic`. The kind (shelf, card, multi-buy), percentage,
  card ids and date range are decoded from the name, and the raw name is always kept. Stored dates are
  the store's claim; `first_seen_at` and `last_seen_at` are what we observed.
- **`observation_promotions`:** which promotions were live on which price reading. This is the join
  that answers "which promotion ended at 11:59?".
- **`stock_qty`** on each reading. Almost every grocery offer reads **10,000**, VTEX's cap for
  "plenty", so only a value under the cap means anything.
- **`site_banners`:** the homepage announcement-bar configs, fetched once per crawl from the
  storefront root (which robots.txt allows), on one provider per website. **Caution:** the homepage
  embeds a *library* of these configs, not just the live one (11 at Exito, 6 at Carulla), each with
  its own `initialDate`/`endDate`, and every such date seen was in 2025. So a row means "configured",
  not "on screen today".

The Last sync footer shows the database size and these counts, so growth stays visible.

### The store's own discount

The **Store %** column, also shown on each item's detail page, is the discount the store advertises
against its own list price, **rounded down the way its badge rounds**. Checked against the rendered
pages: 11,215 against 14,160 is 20.8% and Exito shows `-20%`; 5,990 against 9,350 is 35.9% and
Carulla shows `-35%`. It is the store's claim. **vs usual** is what we measured.

### Card-only prices

Exito and Carulla often charge less when paying with a particular card, shown on their pages as
"$3.280 Mastercard / $4.100 Otros". Each grocery crawl captures that price from the offer's
`teasers` (a `PaymentMethodId` condition with a `PercentualDiscount` effect) and stores it **per
price observation** (V17), because these promotions change daily: a teaser named `…_sep25_sep25`
runs for one day only. On /groceries it appears as a chip under the shelf price, for example
`Mastercard −20% → $3,280`. The **Price · card** header sorts by the biggest card saving.

- **Payment ids:** `4` is Mastercard, and `501` is the store's own card (Tarjeta Éxito y Carulla at
  Exito, Carulla Mastercard at Carulla). A condition that includes `4` counts as any Mastercard. A
  condition of `501` alone is marked **Store card only**, since most Mastercards can't use it.
- **The discounts don't stack.** The percentage comes off `PriceWithoutDiscount`, the price before any
  shelf promotion. Checked against the rendered pages:
  - Arroz premium 1 kg: shelf 5,193, pre-promotion 6,110, card −25%. The page shows $4,583, not 3,895.
  - Gatorade manzana: `ListPrice` 4,220 but `PriceWithoutDiscount` 4,100. The page shows $3,280, which
    is 20% off the latter.
- **A card price that doesn't beat the shelf price is dropped.** The page shows no card price for
  those either.
- **The deal rule ignores the card price.** "vs usual", "30d low" and the deal rule stay on the shelf
  price, so a one-day card promotion never reads as the item getting cheaper.
- **Multi-buys are left out for now.** `paguexllevey` teasers are "pay X, take Y" offers, not card
  prices. `discountHighlights` are shelf promotions already included in `Price`.

On the first capture (Exito Laureles, 2026-09-25), 5,772 of 7,257 items carried a Mastercard price:
4,425 at −20%, 566 at −30%, 439 at −35%, 178 at −40% and 164 at −25%.

### Last sync

The bottom of the tab has a **Last sync** table with one line per store:

- **Prices read:** when the store was last read successfully (local time and how long ago), and how many items it returned.
- **Latest run:** how the most recent attempt went. `failed` covers zero-item runs as well as errors. `interrupted` means a run started but never finished because the app was stopped mid-crawl.
- **Next:** the next scheduled run.

When the latest attempt fails, the line still gives the last successful read, because those are the prices on screen.

A run counts as done when it **finishes**, not when it starts. On 2026-09-25 a catch-up crawl started at 06:43, before the 07:00 slot, and finished at 07:51. Counted by its start time, the store was crawled again at 07:57.

### Not crawled, on purpose

These categories were left out for now; each one is a single line in the provider's `categories`
list:

| Store | Category | In stock at Laureles, 2026-09-24 |
|---|---|---|
| Exito | `mercado/mascotas` | 3,310 |
| Exito | `cuidado-personal/salud-y-medicamentos` | 4,354 (2026-11-13) |
| Exito | `vinos-y-licores` | not counted |
| Carulla | `mascotas`, `aseo-del-hogar`, `salud-y-belleza`, `vinos-y-licores` | not counted |

Exito's `mercado/aseo-del-hogar` and the rest of `cuidado-personal` were on this list until
2026-11-13; they are now the Household tab, below.

### Household

**Household** (`/household`) is a second tab over the same machinery: cleaning, paper and personal
care at Exito Laureles -- toilet paper, toothpaste, detergent. It is a tab of its own so the shopping
list for the kitchen is not mixed with the one for the bathroom.

- **One option makes it.** The provider `exito-household` is an ordinary `vtex-grocery` provider with
  `options.section: household` (`web.ShelfSection`). The grocery tab, the Ask panel, the agent and the
  suggestions read the providers without that option; the household tab reads the ones with it. Every
  query already takes a list of sources, so nothing else tells the two apart.
- **Same page.** Deals, All items and Pinned, the usual-price rule, the 30-day line, card prices and
  the Exito cart button are the grocery tab's (`groceryPage`), with links that stay on `/household`.
  There is no Orders button: `/groceries/orders` already lists every Exito order, and a household
  line counts there from the day its item has a usual price.
- **Its own aisles**: Paper, Laundry & cleaning, Cleaning tools, Air & pests, Disposables, Oral care,
  Hair, Body, Sun & repellent, Baby care, Intimate care. `aseo-del-hogar` is one crawl, filed by the
  store's subcategory names through `aisleOverrides`. Pinned items are filed by Claude as groceries
  are, by a second `AisleClassifier` with this list and its own prompt (`HOUSEHOLD_AISLES`).
- **Pinned items on sale** go in the same twice-daily Discord post as pinned groceries.
- **Crawled twice a day**, 08:35-09:15 and 18:35-19:15, after the two grocery Exitos: all are the
  one host. About 9,600 products. A deal needs a few days of history, as on Groceries.

Exito Colombia has its own household provider, `exito-colombia-household` (09:20-10:00 and
19:20-20:00), so the tab shows each product once at the cheaper Exito, as Groceries does.

### Buying at Laureles or Colombia

The cart button buys at one Exito at a time. **Buying at: Exito Laureles | Exito Colombia**, on the
Pinned view of both shelf tabs, chooses which (`exito.CartStore`, saved as `app_settings.exito_store`,
Laureles when unset). The choice decides together:

- which store's copy of a row gets the cart button, and the "only items I can add" filter;
- the seller the add is priced and stocked at, and the **pickup store**: Exito reads it from the
  digits of that seller, sent with every add (`exitocol037` -> Laureles, `exitocol031` -> Colombia);
- **which cart**. Each store has its own (`exito_cart_id`, `exito_cart_id.colombia`), because an
  Exito cart has one pickup store. A store's first add asks Exito for a new cart (`forceNewCart`),
  and a cart id that is the other store's is never adopted. Switching back and forth keeps both carts
  as they were. "Open Exito … cart" opens the chosen store's.

The purchase log keeps one reading per cart for the same reason. In Exito's own app or website the
pickup store is still chosen by hand: those carts belong to the device and the tracker cannot reach them.

### Sync now

Each store in a shelf tab's **Last sync** table has a "Sync now" button (`POST /sync/{provider}`): the
crawl of that one store, started at once, for when an order is about to be placed and the morning's
prices are hours old. It takes the same lock as the scheduled crawls (`IngestService.runNow`), so
there is never more than one crawl at a time: a press while any store is being read is refused with
"Another store is being read right now", not queued. The button is replaced by the answer; reload
after about five minutes for the new prices. A store that is being read shows no button.

## PriceSmart

PriceSmart is the grocery tab's third chain, after Exito and Carulla, and covers two Medellín clubs:
**Las Américas** (club 6106) and **El Poblado** (6110). It uses the same tab, merge, usual price, pins and
schedule, but not the same adapter: the site runs Bloomreach Discovery behind its own
`POST /api/br_discovery/getProductsByKeyword`, not VTEX. Its prices are member prices.

### Choosing the club

No cookie or browser is needed. Every field that varies by club is published per club, suffixed with the
club id (`price_CO_6106`, `inventory_CO_6106`, `sold_by_weight_CO_6106`), and a request asks for the
suffixed fields it wants. The club ids and the site's public Bloomreach identifiers come from the page's
own config (`__NUXT__`), and the request mirrors what the category page's script builds. Other
Colombian clubs, in case one is wanted: 6101 Barranquilla, 6102/6103 Cali, 6104 Pereira, 6105/6108
Bogotá, 6107 Chía, 6109 Bucaramanga.

### Things that are easy to get wrong here

- **Prices are in cents and savings in pesos.** `price_CO_6106: 4850000` is $48,500, while the
  instant-saving fields are in pesos. For Silk almond milk, 48,500 + 11,400 = 59,900 (`original_price`).
  The pre-saving price becomes the row's list price, which shows as **Store %**.
- **A product without a club price is not sold at that club.** The national `price_CO` is a different
  number and is never used as a stand-in. That's the same mistake the Exito and Carulla adapters avoid.
- **Meat trays are sold by weight, and stored per kg.** `price_CO_<club>` is the tray's price,
  `sign_price` the per-kg price, and `weight` the tray's kg. Price = sign price × weight held on all 35
  trays checked. The tray on offer changes weight between crawls, so a tray price moves with the weight:
  a Ribeye went from 860,827 to 401,821 on 2026-11-02 and read as 52% under usual. These rows store the
  per-kg price, sized as 1 kg, and their titles end `(por kg)`. They carry the id `<pid>:kg`, because
  the history before 2026-11-02 holds tray prices whose weights were never stored.
- **Titles give the metric size first** (`508 g / 1.12 lb`), so the part before ` / ` is read first.
  Titles use a **non-breaking space** before the unit (`680 g`); size parsing now treats that as a
  space for every source.
- **Crawled aisle by aisle.** A category page's products don't say which subcategory they're in, so each
  Alimentos subcategory is its own query with its own aisle label. All 20 add up to the 1,092 in
  Alimentos.

### robots.txt

For generic agents (`User-agent: *`), PriceSmart's robots.txt allows `/api/`, disallowing only cart,
checkout, account and `?fq=` paths. The adapter sends none of those and identifies as `deals-tracker`.
The same file blocks **named AI agents** (ClaudeBot, Claude-User, GPTBot), **`curl`** and
**`python-requests`** with `Disallow: /`. Proceeding was decided explicitly on 2026-09-27, knowing that.
Each crawl is about 23 requests per club.

### First crawl, 2026-09-27

| | items |
|---|---|
| read at Las Américas / El Poblado | 954 / 964 (810 / 812 in stock) |
| at both clubs, same price | 689 of 753 |
| cheaper at Las Américas / El Poblado | 34 / 30 |
| only at Las Américas / El Poblado | 57 / 59 |
| with an instant saving (Las Américas) | 14 |

### Not crawled, on purpose

Alimentos only, like the other two chains. These are left out, with counts at Las Américas:

- **Hogar:** cleaning products (68), laundry (45), household paper (15).
- **Salud y belleza:** 170.
- **Licor, cerveza y vino:** 143.
- **Bebé:** diapers (18), formula (8), baby food (2).
- **Mascotas:** dog and cat food (18).

The category ids are in `config/sources.yaml`, and adding one is one line.

## Since yesterday

Tracked, Groceries and each watch page open with a collapsed **Since yesterday** banner: what got
cheaper compared with the last reading before today. Nothing is stored. It is computed on each load
from `price_observations`, so there is no job to miss while the Mac sleeps, and it shows nothing
when nothing moved.

- **Price drop:** today's latest price is below the last price recorded before today.
- **New low:** today's price is below every earlier recorded price.
- **Newly under usual (Groceries):** a deal by the tab's own rule today (10% under usual), and not yesterday.
- **Alerts fired today (watches):** the watch's own alerts, even when the price did not move.
- **It follows the page's filters.** Tracked uses `trackedShown`, Groceries the same `GroceryFilter`
  as the table (store, aisles, search, Pinned), and a watch its source filter. Several at once work.
- **Only downward moves**, and a first-ever reading never counts. A banner lists 40 rows, largest drop first.

Code: `db/DailyChanges.kt` (the query), `web/DailyDigest.kt` (lines and banner).

## Ask Claude about the rows on screen

The feed, Pinned, tracked and watch-detail screens each carry a collapsed **✦ Ask Claude
about these rows** panel. Ask "which of these is the best full-motion mount for a 55" TV?" and
the answer streams in, ranked, with every product it mentions linked to the retailer's page.

It runs the local `claude` CLI (`claude -p`) on the Claude Code login already on this machine —
there is no API key here, so the panel spends plan usage rather than a separate bill. Configure
it under `defaults:` in `config/sources.yaml`: `askModel` (default `sonnet`), `askEffort`
(`low`), `askMaxRows` (500), `askHistoryRows` (100), `askMaxBudgetUsd` (0.30), `askClaudePath` (blank = find it).

### What it sees

The server rebuilds the rows from the page's own query string, using the same functions the page
calls (`feedFilterFrom`, `pinnedFeedFilter`, `trackedShown`, `watches.candidates`). The browser
never sends rows, so an answer is always about what the page shows. A watch sends its whole
"Matching now" list, not the 15 on the current page.

Rows go as a compact pipe-separated table at ~50 tokens a row: the 335 candidates of the
"Soporte TV" watch are ~17K tokens. If a screen exceeds `askMaxRows`, the prompt says how many
were left out.

The first `askHistoryRows` rows also get a **Price history** block: per row, the days its price
*changed* over the last 90 days (at most the latest 8), so a question can be about a trend rather
than only the low/high/count. Flat rows are omitted and the prompt says how many rows were checked.
A row that flips price constantly (a few have 300+ changes in 90 days) shows only its latest 8
points. Set `askHistoryRows: 0` to turn it off.

### Why these settings

Each was measured, not guessed:

- **Sonnet, not Haiku.** On the same 139-row watch question, Haiku 4.5 spent 9.4K output tokens
  and cost $0.054 in 65s; Sonnet 5 answered in 1.8K tokens for $0.035 in 22s, and was the one that
  flagged the USD row. Cheaper per token is not cheaper per answer.
- **`--safe-mode` + our own `--system-prompt`.** Claude Code's default prompt was 8.5K tokens
  on a one-word reply — more than the rows. Replaced, the fixed overhead is ~350.
- **`--tools ""`.** It reads the rows and nothing else: no commands, files or web. A
  seller-written title cannot steer it into doing anything.
- **Follow-ups `--resume` the session**, so the rows are not re-sent. A follow-up after a filter
  change, or after 8 turns, starts fresh instead — resuming would answer about the old rows.

Typical cost: 3–10 cents per question depending on row count.

### Things that are easy to get wrong here

- **Links come from the database, never from the model.** URLs are not in the prompt (they would
  cost tokens on every row), so the server finds which sent rows the answer mentions — `[#id]`,
  `#id` or `id N` — and returns their real URLs. Only ids of rows actually sent count, so a
  screen size or price after a `#` never becomes a link.
- **The system prompt carries this README's rules** — blank is unknown, a list price is a claim,
  compare COP with USD only at the rate the screen states, Éxito vs Carulla is weak evidence — because a model reading these
  rows falls into the same traps the app already did.
- **Answers are inserted as text, never HTML**: they are model output about third-party titles.

### Specifications on watch screens

Adapters keep what a retailer says a product *is* — its spec table and description — in
`deal_specs` (`V26`): VTEX stores (Easy, Jumbo, Carulla, Éxito, Olímpica, Alfa) and Kaiu Home today,
because that data is already in the responses they read.

Falabella and Homecenter publish theirs only on each product's own page (~1 MB each), so a throttled
job reads those: `SpecPageJob`, a batch of `defaults.specPageBatch` pages (30) per poll cycle, only
for products an enabled watch is hunting (title matches its terms, none of its exclusions), newest
watch first. A page with no table is stored as an empty marker and retried after a week; a page whose
shape is unrecognised is *not* marked, so a site redesign cannot silently mark everything as checked.
Drain the backlog on demand, optionally for one watch:

```bash
./dt run --args="--fetch-specs --limit=100 --watch=8"
```

On a **watch** screen the first prompt carries just the ids that *have* specs. If the question
depends on them ("which has the chaise on the left?", "bed size?") the model replies
`NEED_SPECS: id, id, …` instead of an answer; that line is held back from the panel, the server
resumes the same session with those rows' specs (at most 100), and the answer streams from there.
Price questions never pay for it. The CLI keeps `--tools ""`: the model is asked, never given a way
to fetch. The row cap still applies (`askMaxRows`), so on a 700-row watch narrow the source first —
specs can only be requested for rows that were sent.

## Price history and page speed

`price_observations` is append-only and grows by thousands of rows an hour, so three things keep the
pages fast. All three were measured on 2026-10-10: the feed took 6.0s and Groceries 3.8s; after, 1.3s and 0.75s.

- **Per-deal summary on `deals` (`V27`).** `obs_min_price`, `obs_max_price` and `obs_count` are kept by a
  trigger on insert, so the feed no longer aggregates a deal's whole history per row per page load.
  `obs_count` counts *stored* readings, so pruning lowers it. Queries get it through
  `OBSERVATION_SUMMARY_JOIN` (`agg.min_price`, `agg.max_price`, `agg.n`).
- **Stored usual price (`V28`).** A grocery item's usual price is the median of its daily lows over the 30
  days before today, so it cannot change until the date does. It lives in `usual_price`, `usual_low`,
  `usual_days`, rebuilt by `GroceryRepository.refreshUsualPrices` on the scheduler's 5-minute tick (a
  no-op once every row is stamped with today's `usual_as_of`). A row from yesterday is shown until the
  first tick after midnight rebuilds it.
- **The watched-deal filter evaluates a watch's exclusions only after the deal matched it.** "Hide
  watched" is on by default; as plain `AND`s the planner ran every watch's exclusion terms against every
  deal first (~20,000 accent-stripping `ILIKE`s). The `CASE` in `WATCHED_DEAL_CLAUSE` fixes the order.
  The feed also fetches its total in the same query (`COUNT(*) OVER ()`) rather than a second one.

### Thinning old history

```bash
./dt run --args="--prune-history --dry-run"     # count what would go
./dt run --args="--prune-history"               # do it; --days=N overrides the cutoff
```

Readings older than `pruneHistoryAfterDays` (7 in `config/sources.yaml`; the code default is 14) that repeat the reading before them are deleted, keeping
the first of each unchanged stretch. "Repeat" means the same price, list price, currency, card price,
card percent, card scope **and set of promotions**; `stock_qty` is ignored. Never deleted: a deal's last
reading, anything on a pinned item, and any reading where something changed. The app runs it every
`pruneHistoryEveryDays` (1 in the config, so a repeat lives about a week; the code default is 7); the last run is in `app_settings.history_pruned_at`. The first run removed
869,782 of 3.27M rows (26%); a dump was taken first (`backups/`, gitignored). Moving the cutoff to 7
days (2026-11-08), when readings had reached ~1.5M a week and 96% repeated the one before, removed
1,187,578 of 3.29M (36%).

Because days inside an unchanged stretch have no reading after pruning, the Groceries usual price
(a median over days that *have* readings) weights a long flat stretch as one day. That was accepted.

## Cross-site product identity

The strongest evidence a price is good is a different retailer charging more for the same
item — a discount percentage is only a claim about the seller's own past price.

Establishing "same item" rests on published codes, never on titles looking alike:

1. **GTIN/EAN**, when it passes its GS1 check digit. Colombian appliances really do carry
   them (`7705191041773`, Challenger; `7909569417232`, Electrolux).
2. **Brand + model code**, from a published `model` field where there is one (Homecenter) or
   lifted from the title otherwise (`RMA247FXCG`, `CR290`, Haceb's bare `9003541`).

**Both are stored for every deal, and two listings match if they share either.** That is not
redundancy — it is the only reason the six sources can be compared at all, because they
disagree about which identifier they publish:

| | publishes |
|---|---|
| Éxito, Carulla, Easy | real GS1 barcodes |
| Falabella, Homecenter | no barcode; brand + model only |
| Slickdeals | neither |

With one key per listing, the same MABE side-by-side carried `gtin:…` at Éxito and `mdl:…` at
Homecenter and never matched itself. Measured before the fix: 119 multi-source clusters
existed and **not one** joined a Falabella-group store to an Éxito-group store — which is
exactly the comparison worth having, since one inside a single group is weak evidence. See
`V10__model_key`.

Two normalisations that each fixed a real miss:

- **Barcodes are left-padded to GTIN-14.** Éxito publishes the same fridge as
  `757638435765` (UPC-12) *and* `0757638435765` (EAN-13). Unpadded, one product had two keys.
  Padding cannot break the checksum — GS1 anchors the weights at the right — which is why GS1
  permits it. EAN-8 is a separate scheme and is left alone.
- **A published model is run through the same extractor as a title.** Homecenter sends
  `RS23T5B00S9/CO` where another retailer's title yields `RS23T5B00S9`. One canonicalisation
  path means those are one key.

Coverage on the live feed is 82–87% for the barcode-publishing retailers, and 0% for
Slickdeals. A known miss: Homecenter's `LUMINA CR 317` yields no code, because a spaced model
cannot be told from marketing words. Missing a match is the safe failure — a wrong one sends
you shopping for the wrong appliance.

**The check digit is the whole point, not a nicety.** Éxito publishes real GS1 codes and its
own internal references *in the same `ean` field* — `14636` and `IZ20000899908` alongside
valid ones. Both fail the checksum, so no heuristic about Éxito is needed.

Two things this deliberately refuses to do:

- **Cluster on title similarity.** A wrong "cheaper elsewhere" sends you shopping for the
  wrong appliance, which is worse than silence. Near-matches can be shown; they never alert.
- **Cluster on null.** Most groceries and every Slickdeals row have no usable key. NULL never
  matches NULL — hence the partial index in `V8__product_identity`.
- **Compare two listings at one retailer.** That is a duplicate, not a comparison.

A real result from the live feed:

```
CROSS_SITE_SPREAD $2,587,455  Nevecon Side By Side ELECTROLUX 528 LITROS ERSA53K3
    16.0% cheaper than carulla at $3,079,900 (same gtin:7909569417232)
```

### Éxito vs Carulla is weaker evidence than either vs Easy

They are the same corporate group on the same VTEX backend, and it shows. The largest gap
found so far — 42% on a MABE side-by-side — is the same product id (`3246410`) and GTIN at
both, where **Carulla's price is exactly Éxito's list price**:

| | price | list price |
|---|---|---|
| exito | 2,553,682 | 4,402,900 |
| carulla | 4,402,900 | — |

The saving is real and worth acting on, but the *signal* is not two independent retailers
disagreeing — it is one banner running a promotion the other is not, so it restates the
discount rather than corroborating it. A gap involving **Easy** (Cencosud, a different
company) is the genuinely independent comparison. Worth remembering before treating a big
number as proof.

## Categories

The **Category** dropdown filters across every source, using 14 broad English buckets
(plus `Other`) defined in `config/categories.yaml`.

A normalized bucket is necessary because the sources categorise incompatibly:

- **Éxito and Carulla** publish real 3-level taxonomies — but *different* ones, in Spanish,
  and they spell the same top level differently: **`Tecnología` vs `Tecnologia`**. 125
  distinct paths combined, far too many for a dropdown.
- **Slickdeals** publishes only its *forum* name — `Hot Deals` on 212 of 220 deals — so its
  rows carry no product information at all.

So each bucket matches two ways, case- and accent-insensitively:

| | matched against | used for |
|---|---|---|
| `sourcePatterns` | the source's own category path | Éxito, Carulla — tried **first**, since a retailer's taxonomy beats guessing |
| `titlePatterns` | the product title | Slickdeals, which has nothing else |

**Order in the file is priority — the first match wins.** Each of these orderings was
forced by a real misclassification, so don't reshuffle casually:

- *Gaming* before *Computers* — "gaming mouse" is a gaming deal.
- *Beauty* before *Tools* — an "LED face mask" is not an LED light.
- *Beauty* before *Fashion* — "Men's Bar Soap" is not clothing.
- *Books* before *Audio* — **"Player Piano: A Novel (eBook)"** matched Audio's `piano`.
- *TV & Video* before *Audio* — a "Soporte Para Televisor" sits under Éxito's
  "Accesorios audio y video", which *Audio* would otherwise claim.
- *Bathroom & Plumbing* before *Tools & Outdoor* and *Home & Kitchen* — Homecenter files taps
  under "griferias de bano y cocina", which *Home & Kitchen*'s `cocina` matches, and bathroom
  fittings sit under paths *Tools & Outdoor*'s `ferreteria` reaches. The bucket exists because
  two of the nine sources are home-improvement retailers: without it every toilet, basin and
  tap landed in `Other`, which also hid them from a watch pinned to a category.

Every ingest logs the category spread, so an over-broad or missing rule shows up as a
suspicious `Other` count rather than passing unnoticed.

After editing the rules, re-apply them to stored deals:

```bash
./dt run --args="--recategorize"                 # re-apply and print the spread
./dt run --args="--recategorize --show-other"    # also list what stayed unmatched
```

`--show-other` is the feedback loop: it lists uncategorised titles so you can decide
whether a new pattern is worth adding. That loop took `Other` from 73 down to 33 of 612.

## Searching

The search box matches titles. Separate terms with `|` to match **any** of them:

```
airpods | airtag | ssd          -> deals matching any of the three
apple watch | galaxy buds       -> multi-word terms work
airpods                         -> a query with no pipe behaves as a plain search
```

Terms are trimmed and deduplicated, stray or trailing pipes are ignored, and the list is
capped at 20 terms. `%` and `_` are matched literally rather than as SQL wildcards, so
searching `%` finds titles containing a percent sign instead of returning everything.

Backed by the `pg_trgm` GIN index on `title`, with an `ILIKE` clause alongside so short
terms still match exactly where trigram similarity is weak.

## Exporting to Excel

**Export to Excel** downloads the current selection as a real `.xlsx` — `deals-YYYY-MM-DD.xlsx`,
two sheets, 24 columns.

The button is a submit button on the filter form with `formaction="/export.xlsx"`, so it
sends the controls exactly as they stand — including edits you haven't clicked **Apply**
on yet. Both the page and the export build their `FeedFilter` from
`feedFilterFrom(params)`, so what you're looking at and what you download cannot drift
apart.

### What you get if you export without filtering anything

**An untouched form is not "no filter".** Three constraints apply before any input:

| Constraint | Effect |
|---|---|
| `d.is_active` | retired deals excluded — anything unseen for `staleAfterHours` (48h) |
| `state IN (NEW, SEEN)` | **dismissed deals excluded** — reachable only via the State filter |
| relevance sort | promoted first, then recency, then discount |

So it's every active, non-dismissed deal — not a dump of the `deals` table. Rather than
leave that to be rediscovered, the **Export info** sheet writes it into every file, along
with the generated timestamp, the row counts, and each filter's value.

The one exception is `/pinned/export.xlsx`, which keeps retired deals (see
[Pinned](#pinned-the-feeds)). Its **Export info** sheet says so explicitly rather than
repeating the guarantee above: a file whose rows include dead offers while its own sheet
promises "active deals only" would be read as evidence those offers are live.

### It exports all matching rows, not the page

`FeedFilter.limit` caps the *rendered* page at 1000 so the browser stays responsive, and
the header says "showing 1000 of 1420" when that bites. A spreadsheet can't say that in
passing, so inheriting the display cap would hand you a file that looks complete and
silently isn't. The export raises the limit to `DealsExport.MAX_ROWS` (50,000) instead. If
that ever bites, `Truncated` on the Export info sheet says so and names the shortfall —
and the `no` case is written too, so its absence is never ambiguous.

### Reading the sheet

- **Blank means unknown, never zero** — the same rule the feed UI follows. Slickdeals
  publishes no list price, so its **List price**, **Discount** and **Drop from peak** cells
  are empty; Éxito and Carulla publish no **Community score**, and neither publishes a
  **Posted at**. A `0` in any of those would sort and average as though the value were
  known to be zero.
- **Prices are typed numeric cells**, which is the reason for `.xlsx` over CSV: they sum
  and sort natively, and Excel can't reinterpret an accented category on open. COP and USD
  share the **Price** column with per-row currency formats (`$1,899,900` vs `US$18.99`), so
  the **Currency** column is what keeps a mixed export meaningful — don't total across it.
- The header row is frozen and every column carries an autofilter dropdown.

## Deal age

`maxAgeDays` (default **14**) drops anything the source published longer ago than that.

This is not cosmetic. Slickdeals' paginated `q=` search reaches back **over 400 days** —
a deal from 2025 turned up in the feed — and `first_seen_at` only records our own
discovery time, so it cannot tell a fresh deal from an old one found on a deep page.

Measured age of `q=apple` results by page, which is why `searchPages` is 3:

| page | median age | within 14 days |
|---|---|---|
| 1 | 2d | 25/25 |
| 2 | 14d | 13/25 |
| 3 | 34d | 0/25 |
| 8 | **437d** | 0/25 |

**Capping page depth is not sufficient on its own** — results are not ordered strictly by
date (page 7 came back *newer* than page 6), so the published date is the real guard and
the page cap is just an efficiency win.

Two gotchas the tests pin:

- **`pubDate` uses RFC 822 with a two-digit year** (`Wed, 01 Oct 25 22:06:29 +0000`),
  which `DateTimeFormatter.RFC_1123_DATE_TIME` rejects. Parsing it wrong nulls every date
  and silently disables the age filter altogether.
- **The cutoff compares whole elapsed days, not raw instants.** Comparing instants makes a
  deal posted exactly `maxAgeDays` ago land either side of the boundary depending on
  microsecond timing.

Deals with no `posted_at` are kept — VTEX and MercadoLibre publish no posting date, so
excluding them would empty the Colombian sources.

To clear stale rows already stored:

```bash
./dt run --args="--purge-old --dry-run"                    # preview
./dt run --args="--purge-old"                              # dated rows past the cutoff
./dt run --args="--purge-old --include-undated"            # also rows we could never date
```

`--include-undated` exists for rows ingested before `posted_at` existed. Since page depth
is now lower those are never re-fetched, so they can never acquire a date and would
otherwise linger forever. Anything still live comes back on the next fetch, with a date.

## Excluding things Amazon won't ship to Colombia

Amazon ships internationally, but not groceries, liquids or medicines — and bulky
low-value consumables aren't worth shipping even when permitted. Surfacing them wastes
the manual shipping check.

`excludeTitlePatterns` in `config/sources.yaml` is a list of case-insensitive regexes
matched against the title. It covers Amazon's grocery private labels (Amazon Grocery /
Fresh / Saver, Happy Belly, Wickedly Prime), food and drink nouns, supplements and OTC
medicine, and the `S&S` / `SnS` Subscribe & Save marker.

That `S&S` marker turned out to be the single most useful signal: it flags consumables
generally — food, OTC medicine, paper goods, cleaning supplies, personal care. Broader
than "grocery", but nearly everything it catches is restricted or uneconomic to ship.
Delete those two lines to get household consumables back.

Excluded titles are **logged, not dropped silently**, so an over-broad pattern shows up:

```
[slickdeals] 54 excluded by title patterns (e.g. [6-Pk 20-Oz Gatorade Lower Sugar...])
```

To remove deals already in the database, using the **same patterns** so ingest and
cleanup can't drift:

```bash
./dt run --args="--purge-excluded --dry-run"   # preview
./dt run --args="--purge-excluded"             # delete (cascades price history)
./dt run --args="--purge-excluded --source=slickdeals"
```

Two gotchas the tests pin down: `S&H` (free shipping) must not be read as `S&S`, and word
boundaries are required so "tea" doesn't match "Steam" or "rice" match "Price".

## Colombia shipping

Colombian retailers default to `co_shipping = YES`. Amazon deals start `UNKNOWN` and are
resolved either by clicking **ships / doesn't** in the UI, or by the automated verifier:

```bash
./dt run --args="--verify-co-shipping --limit=10"
```

With the app running this queues the batch on its browser (below); otherwise it opens a **headed**
Chrome using the persistent profile (`.amazon-profile/`, gitignored). The first run asks you to set the
delivery country — and optionally sign in, which you type
yourself; nothing about credentials is read or stored. After that the profile carries the
session, so later runs need no interaction.

Verdicts are stored with provenance, visible in the UI: an **auto** marker distinguishes an
automated call from one you made, hovering shows the exact page text it rests on, and a
**no import fees** flag appears when Amazon says charges are covered.

### Cost, not just eligibility

A YES verdict alone is misleading. Amazon's global-shipping widget reads either

```
No Import Charges & FREE Shipping to Colombia
No Import Charges & $60.66 Shipping to Colombia
```

Both are the same verdict with the same import-charge status, but a $60.66 fee usually
erases whatever discount made the deal interesting. So `co_shipping_cost` is stored
separately (NUMERIC; `0` = free, NULL = Amazon quoted nothing) and shown in the UI as an
amber **+US$60.66 ship** chip. Import charges get an amber **import fees** chip when they
*do* apply — previously only the harmless "no import fees" case was shown, which was
backwards.

### Things that are easy to get wrong here

- **`#availability` carries the refusal, not the delivery block.** A refused item leaves
  `#deliveryBlockMessage` **empty**, so reading only the delivery block returns "unclear"
  for every non-shippable item instead of NO.
- **Both regions are AJAX-filled and empty on load.** They must be polled; reading once
  yields `""`, which is indistinguishable from "the page said nothing".
- **An action timeout is not the navigation timeout, and absent regions are the slow ones.**
  `innerText()` is a Playwright *action*, so it ignores `setDefaultNavigationTimeout` and falls
  back to Playwright's own 30s default — which it then waits out in full for any selector that
  never appears. A region already in the DOM reads in single-digit milliseconds whether it has
  text or not; a *missing* one costs the whole 30s. Amazon renders no global-shipping widget on
  an item it refuses to ship, so this fell almost entirely on the items whose verdict is NO:
  measured on a real saved page, `#availability` was absent and cost 30,016ms while every
  present region cost under 30ms. That is why non-shippable items took 30s+ each while
  shippable ones took seconds, with every verdict correct throughout — so no test that checked
  verdicts could have caught it. `signalReadTimeoutMillis` (2s) now bounds each read;
  `PageRegionTimingTest` pins it, and fails if the bound is removed.
- **A YES requires the country to be named** ("… to Colombia"), never merely the absence of
  a refusal. An absent signal usually means a partly rendered page, and a wrong YES sends
  you to buy something that cannot arrive.
- **Manual verdicts are never overwritten**, enforced in SQL rather than by the caller
  remembering. `co_shipping_source` records who decided.
- **Failures back off exponentially** (`2^attempts` hours, capped at a week). Without this,
  an unreadable deal is retried on every cycle forever — the original 3-state enum could
  not express "checked and could not tell".
- **Amazon will block unattended traffic.** From a datacenter IP it blocked us after ~7
  page loads regardless of pacing. The wall is a single button, which is why this runs
  headed and pauses for you rather than trying to get around it. It never solves a
  challenge and never spoofs anything.

### The shared Amazon browser

Every Amazon browser read goes through **one Chrome that stays open**, owned by a worker in the app
(`browser/BrowserWorker.kt`). Before 2026-11-18 each job launched its own Chrome on `.amazon-profile`:
the hourly shipping step, the 20-minute page recheck, the Verify button and the Amazon fetcher's fallback.
Chrome lets one process hold a profile, so two starting together meant one failed or skipped (6 of 52
launches that day), and every batch paid ~8s of startup and a window popping up.

Now those callers only queue work. The hourly step and the page cleanup plan what is due and queue
**one job per row** (a row already queued is not queued twice); the worker takes them in priority order
(Verify clicks, then fetches an ingest is waiting on, then batch work in the order the SQL ranks it) at
**one shared pace**, `coShippingDelayMillis` ± `coShippingDelayJitterMillis` between page loads whoever
asks. A click waits at most for the check in progress.

The `browser` package knows nothing about deals or Amazon: an engine (how to start Chrome), jobs (what
to do in it), results and alert events. That is deliberate, so it can move into a service of its own.

**One browser failing must not stop the checks.** What it does about each failure:

| what goes wrong | what happens | alert |
|---|---|---|
| Chrome will not start (profile locked, a Chrome you opened on the profile, Chrome missing, the profile folder unwritable) | checked before each start, so these fail at once with the reason; retries at 30s, doubling to every 15 min; work stays queued; a click is told at once | after 3 failed starts |
| Chrome crashes, or its window is closed, mid-check | a fresh Chrome; that check runs again once | after 4 restarts in an hour |
| a check hangs past its limit (150s; 120s for a fetch) | the watchdog kills Chrome's processes, the check fails and backs off, the next gets a fresh Chrome | — |
| it stays hung even after the kill | the frozen thread is abandoned, a new worker thread takes over; a launch is reported by the step it froze on (opening the profile folder, starting Playwright, starting Chrome) | at once |
| Amazon shows its "Continue shopping" check, or the delivery country is lost | the queue pauses with the window on that page; it resumes within seconds of you clearing it, or tries again after an hour; the check that hit it runs again. A missing country cookie first gets a reload of amazon.com and 10s to come back | once the pause has lasted a minute |
| checks fail while Chrome is fine (database, a bug) | Chrome is kept; each failed row is recorded as an attempt so it backs off | after 5 in a row |
| Chrome has been up 12 hours | closed and reopened between checks; the profile cache is trimmed while it is closed | — |
| Chrome's own lock is left behind by a crash | removed when no process holds the profile (the "Opening in existing browser session" error) | — |

**Playwright never downloads browsers here.** Every Playwright start in the app goes through
`browser.playwrightForInstalledChrome()`, which sets `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD`. The app only
drives the installed Google Chrome, but a plain `Playwright.create()` downloads each bundled browser it
finds missing, about 500MB, before returning. After the cache was cleared on 2026-11-22, that download ran
inside the 120s launch limit on a slow link: it was killed half-way, started again on the next attempt,
and the Amazon browser did not start for hours.

Alerts go to the ops channel: a desktop banner and the Discord health webhook (`DISCORD_HEALTH_WEBHOOK_URL`,
else the watch digest's). Each incident is posted once, reminded every 2 hours while it lasts, and
followed by a "running again" post when it clears. A failing webhook never holds up a check.

**The window rests on `localhost:8080/browser`** once the queue has been empty for 5 seconds, so it
never sits on a blank tab or a stale product. That page shows the state (idle, working on which check,
waiting for a person and for how long, down and when it next retries), the queue, how long the browser has
been open, jobs done and failed, restarts in the last hour, open incidents, the last error and the latest
checks with their result and duration. It refreshes its panel every 5 seconds over htmx, not with a page
reload, which could collide with a check navigating the same window. Open it in any browser to look in.
If the window is closed while idle, a fresh one opens at once instead of on the next check.

Plain-text endpoints, for the terminal:

```bash
curl -s localhost:8080/browser/status                     # state, queue, open time, restarts, last error
curl -s -X POST 'localhost:8080/browser/verify?limit=20'  # queue a batch now (what ./dt verify does when the app runs)
curl -s -X POST 'localhost:8080/browser/pause?minutes=30' # close Chrome and hold the queue, to use the profile by hand
curl -s -X POST localhost:8080/browser/resume
```

`./dt run --args="--verify-co-shipping"` asks the running app to queue the batch; only with the app down
does it open a Chrome of its own. The Exito login renewal uses its own profile and is unaffected.

## Colombia shipping (manual fallback)

Colombian retailers default to `co_shipping = YES`. Amazon deals from Slickdeals
default to `UNKNOWN`: v1 does not determine eligibility automatically. Each unverified
row has **ships / doesn't** buttons, and the verdict is stored, so an item is only
ever checked once.

## Known limitations

- **No pagination, and the cap is close.** The feed renders up to 1000 rows in one page.
  That covered the volume comfortably at ~370 deals; as of 2026-08-27 it is **920 active
  deals across three sources**, so the cap is roughly 80 deals away from biting. When a
  page is capped the header says "showing X of Y" rather than reporting the page size as a
  total, so truncation stays visible — but real pagination is the fix, and it is now
  closer to needed than optional. The Excel export deliberately ignores this cap, so it
  is unaffected.
- **Default sort is `relevance`** (promoted first, then recency, then discount).
  Sorting purely by discount buried Slickdeals entirely, since Amazon deals have no
  list price and therefore a NULL discount.
- **`first_seen_at` records when *we* first saw a deal**, not when it was posted. On a
  first bulk load it mostly reflects ingest order, so "newest" is only meaningful once
  the poller has been running a while.
- **Postgres 16-alpine**, not 17: it was already present locally while pulling 17
  stalled. Nothing used here is version-specific. Override `POSTGRES_IMAGE` in `.env`.

## Notes on the sources

Things learned by probing the live APIs that are easy to get wrong:

- **`%20`, not `+`, for a space in a query.** `URLEncoder` does *form* encoding, where a space
  is `+`. olimpica.com answers **HTTP 400** to `ft=smart+tv` and 206 to `ft=smart%20tv`, while
  exito.com tolerates both — so a watch term like "smart tv" silently returned nothing on one
  source. Shared `encodeQueryValue` now handles it for every adapter.
- **Two opposite money conventions, one codebase.** Shopify sends `"1645900.00"` where the dot
  is a **decimal point**; Falabella and PrestaShop send `"1.829.900"` where dots **group
  thousands**. The strings look alike, and applying the wrong parser is a factor-of-100 error.
  Each adapter has a test pinning its own convention against the other's.
- **Shopify is the easiest source here.** `/collections/<handle>/products.json` is documented,
  first-party and stable, with `price`, `compare_at_price`, `sku` and `available`. `barcode` is
  absent from the public feed, so identity falls to brand + model. Roughly two thirds of a
  collection comes back out of stock, and unbuyable rows are dropped — otherwise they would
  plant a phantom cheaper rival in the cross-site comparison.
- **A 304 is the page you already have, not an empty one.** `PoliteHttp` revalidates with the ETag a
  server sent, and every adapter used to stop at `304 Not Modified` as if no products came back.
  Shopify sends ETags, so Fullhogar logged 114 zero-item `ok` runs in the week to 2026-11-02 and its
  rows went unseen whenever the catalogue was unchanged. The body is now cached with its validator
  (up to 64 MB, least recently used out first) and returned with the 304.
- **PrestaShop is read from the theme, not an API — the one adapter here that is.** Its
  *product* pages carry lovely JSON-LD with `gtin13` and `offers.price`, but a *category* page
  emits only an `ItemList` of names and URLs with **no prices**, so that route would cost one
  request per product against a small retailer. The default theme's grid has everything
  instead: an unformatted integer in `span.product-price[content]`, the was-price, the
  manufacturer reference as its own field, and the EAN appended to the URL slug. Because themes
  vary, the selectors are `options` rather than constants.
- **Grupo Mansión publishes no brand in its grid**, so those rows join the comparison on GTIN
  alone. Left null rather than guessed from the title: a wrong brand makes a wrong identity
  key, whereas a missing one only costs a match.

- **Jumbo's cleaning aisle is why `excludeCategories` exists.** It is a hypermarket, so
  `sanitario` matches its cleaning shelf more often than its bathroom fixtures: searched bare,
  only 26 of 50 hits were real toilets and the rest were "Limpiador Inodoro Pato" and tank
  tablets. Walking `/banos` as a category gives 50 of 50 — but watch terms are injected into
  every non-grocery provider, so the term reaches the whole store anyway. Excluding
  `Supermercado` and its neighbours on the store's own taxonomy dropped **62 rows** on the first
  fetch (canastillas, coconut oil) and left `0%` uncategorised. Same call `exito` makes with
  `excludeCategories: [Mercado]`; Jumbo has no single `Mercado` parent, so the aisles are named
  one by one, as at Carulla.
- **Alfa contributes candidates, never a cross-site comparison, and that is a property of the
  store.** It relabels its whole catalogue under its own GS1 prefix `7701154` — all 60 toilet
  barcodes shared it, including the Samsung and Challenger goods it resells — so its GTINs match
  no other retailer's. Its titles carry no model code either ("Nevera Top Mount Samsung 301L
  Refined Steel"; `301L` is a capacity, which `ProductIdentity` rejects on purpose), so the
  brand+model fallback finds nothing. Measured on the first fetch: of 220 rows, **186 Jumbo rows
  cluster with eight other retailers and zero Alfa rows cluster with any**. No configuration
  changes that. It still earns its place — 60 products no other source here carries, and a
  median 26.8% off list, unlike Corona (see `BLOCKERS.md`).
- **An Algolia search key in a page is meant to be public — but check it anyway.** Alkomprar
  ships its app id and API key to every browser, as every Algolia site does. Before using it,
  `GET /1/keys/<key>` confirmed the ACL is exactly `["search"]` and an `addObject` attempt was
  refused 403. Worth the two requests: the same-looking string could have been an admin key
  leaked by mistake, and that would be somebody else's incident, not a source.
- **Alkomprar publishes the EAN as its product code**, so `code_string` is both the id and the
  identity key — 100% GTIN coverage, the best of any source here, and it clusters with Éxito,
  Easy, Olímpica and Grupo Mansión on the first fetch.
- **It is browsed by category facet, not keyword.** Its robots.txt disallows `/search/` and
  `*?q=`. Those rules govern the storefront rather than the Algolia host, but honouring the
  site's evident intent is the same call made for Homecenter. An empty `query` plus a
  `allcategories_string_mv` filter is a category browse and returns the same rows its own
  category pages show.
- **`PoliteHttp` gained a `postJson`** for this, rather than the adapter reaching for a bare
  HTTP client: Algolia takes the query in a POST body, and an adapter that bypassed the shared
  layer would silently opt out of the per-host throttle and backoff that keep this tool's
  footprint small. It skips ETag caching deliberately — ETags are keyed by URL, and every query
  to an index shares one URL with a different body.
- **`cmrPrice` is not the price.** Falabella publishes several prices per product, and
  `cmrPrice` — the price with its own store credit card — is usually the lowest and appears on
  32 of 56 real rows. Reading it as the sale price would not merely be inaccurate: it would
  make Falabella win every cross-site comparison it takes part in. The adapter excludes it and
  reads `eventPrice`, then `internetPrice`. There is a test whose only job is this.
- **Homecenter and Falabella are one adapter, not two.** Same `falabella-b2c-ui` Next.js
  build, same product record shape. They differ in exactly two config values: where the
  results sit in `__NEXT_DATA__` (`props.pageProps.results` vs
  `props.pageProps.searchProps.searchData.results`) and how a product URL is formed.
- **Homecenter must not be keyword-searched.** Its robots.txt disallows `*/search?` while
  allowing category pages. Since a watch injects its terms into every provider's `searches`,
  the adapter gates search behind `searchEnabled`, defaulting to **off** — so forgetting the
  flag fails safe rather than quietly hitting disallowed URLs.
- **Neither publishes a category on the product.** A category *listing* implies one by
  construction, and the adapter attaches it. Without that, 98% of a Homecenter fetch landed in
  `Other`, which also made every row invisible to a watch pinned to a category.
- **Homecenter publishes no product URL.** `/{store}/product/{skuId}/` 302s to the canonical
  slug, which is what the adapter builds. Falabella does publish an absolute `url`.
- **`skuId` is the id, not `productId`.** They genuinely differ (`136275849` vs `136275851` on
  one real row), and the URL is built from the sku.
- **Read the merchant column on these two.** Both carry marketplace sellers, and one of
  Falabella's is Homecenter itself — so a "Falabella is cheaper than Homecenter" gap may be
  the same seller twice. The adapter stores `sellerName` so this is visible.
- **Don't chase the underlying BFF.** `/s/browse/v1/search/co` and `/s/browse/v1/listing/co`
  exist and even leak their schemas (`must have required property 'Ntt'`), but every
  well-formed call returns `404 {"responseType":"Bad Request"}`. Homecenter has no
  `/s/browse` at all.
- **Two VTEX false positives.** `www.makro.com.co/api/catalog_system/...` returns **200**
  (a legacy PHP site answering 200 with its homepage for any path) and
  `www.falabella.com.co/api/catalog_system/...` returns **200** after redirecting to their
  jobs site. Check the content type and `%{url_effective}`, not just the status code.

- **Slickdeals merchant detection** rests on the body text (`"<Merchant> has …"`),
  not on links. A deal can name its primary merchant in prose while linking only a
  secondary one, and `data-outclick-typeofoutclick` is `"Post Content Link"` on every
  link, so it cannot discriminate. See `SlickdealsSource.resolveMerchant`.
- **VTEX returns 206**, not 200, for `_from`/`_to` paged requests.
- **VTEX does not 404 on unknown categories.** It returns an unfiltered product list,
  so a wrong slug yields plausible but arbitrary data. `VtexSource` validates
  configured slugs against each store's live category tree and warns.
- **Carulla's taxonomy differs from Éxito's** despite the shared platform — it has no
  `mercado` category at all.
- **Prices never pass through `Double`.** COP amounts reach ~9,700,900 while USD needs
  cents; JSON numbers deserialize straight to `BigDecimal` and columns are
  `NUMERIC(14,2)`.
- **Never use VTEX's `link` field for the product URL.** It returns the store's
  *internal* host (`tienda.exito.com`, `secure.carulla.com`). Those hosts answer HTTP
  200 — so curl says the link is fine — but serve a bare SPA shell with no
  canonical/og:url/title, and a real browser bounces to the homepage. URLs are built
  from the configured public `baseUrl` instead. There's a regression test for this.
- **Slickdeals RSS returns 25 items per request** and `pp=100` does not raise it. Two
  ways past that, both established by probing:
  - Different feeds carry different sets — `frontpage` overlaps `popdeals`/`newdeals`
    by *zero*, and `newdeals` is identical to the unfiltered feed.
  - **`q=<term>` searches paginate; `mode=` feeds do not.** `page` is silently ignored
    on `mode=frontpage` (6 pages returned 150 rows but only 25 unique), while
    `q=apple` over 5 pages gave 114 unique deals. Paginated search is the only route
    to deals older than the ~25 most recent — a deal shown on the site as "1w ago"
    sat on page 8.
  - `filters[store][]` from the web UI is **ignored** by the RSS endpoint, so merchant
    filtering has to happen locally.

  Together these took Slickdeals from 18 Amazon deals to ~390.
- **A single poll is not an authoritative snapshot.** Slickdeals' search window shifts
  between requests, so a deal present one poll is absent the next while still live on
  the site. Deactivation is therefore age-based (`staleAfterHours`, default 48) rather
  than "absent from the latest fetch" — the latter made deals flap between active and
  inactive every cycle. A side effect: repeated polls *accumulate* coverage, since each
  one sees a different slice.
- **Slickdeals has more than one body template.** Besides
  `"<Merchant> has <product> for $X"` there is a bare form with no verb:
  `"Apple Watch Band - Sport Loop - 46mm $39.00"`. Both the link-slug merchant fallback
  and the title-price fallback are load-bearing for it.
- **When counting matches in minified HTML, use `grep -o | wc -l`, not `grep -c`.**
  `grep -c` counts lines, and these pages put everything on one line — which made a
  page with 177 prices look like it had 1.

## Running in the background

```bash
./scripts/install-launchd.sh
```

The script fills this machine's project path into the plist templates, so no absolute
paths are committed. It installs three jobs:

- **`com.luis.dealstracker`** runs `scripts/run-app.sh`: it starts Docker Desktop and Postgres if
  they are down (Docker is not set to start at login), then runs the app under `caffeinate -i`.
  launchd restarts it if it exits with an error, a minute apart at most. The app runs its own
  hourly poll, so launchd only keeps the one process alive. Restart it with
  `launchctl kickstart -k gui/$(id -u)/com.luis.dealstracker`; a `pkill` alone also brings it back.
- **`com.luis.dealstracker.watchdog`** runs `scripts/watchdog.sh` every 15 minutes. It posts to
  Discord when `/health` or the database stops answering, or no poll has finished in two hours,
  and once more when it recovers. A problem has to show on two checks in a row, so a Mac waking
  from sleep with an old last poll does not post a false alarm. Its rules are tested by
  `scripts/test-watchdog.sh`; `scripts/watchdog.sh --dry-run` shows what it would do now.

- **`com.luis.dealstracker.tunnel`** runs `scripts/run-tunnel.sh` (below), started at login and
  again whenever it exits.

Logs: `logs/app.log`, `logs/watchdog.log` and `logs/tunnel-watch.log`. The watchdog cannot run while
the Mac sleeps, so a sleep shows up as an alert on waking only if polling does not resume.

**The project lives under `~/Documents`, which macOS guards.** launchd itself cannot read it, so each
job starts only `/bin/bash -c 'cd <project> && exec ... >> logs/<job>.log'` and lets bash do the rest.
A `WorkingDirectory`, `StandardOutPath` or script path in the project fails the job with exit 78
(EX_CONFIG) before anything runs or logs (2026-11-22). Two grants are needed, once: `/bin/bash` in
System Settings > Privacy & Security > Full Disk Access, and the "java would like to access files in
your Documents folder" prompt on the first launchd start answered with Allow. Until it is, the JVM
hangs at boot with nothing in the log.

### The tunnel

The phone reaches the app through a Cloudflare quick tunnel, which needs no account but has a random
`trycloudflare.com` address. Cloudflare can forget such a tunnel after a network outage; cloudflared
then retries for ever with "Unauthorized: Tunnel not found" while looking healthy. `scripts/run-tunnel.sh`
keeps it alive: it checks every minute, replaces a tunnel Cloudflare has forgotten (or a cloudflared
that exited), and posts the new address to the health Discord channel. It runs as the
`com.luis.dealstracker.tunnel` launchd job; by hand, outside launchd:

    nohup caffeinate -i scripts/run-tunnel.sh > logs/tunnel-watch.log 2>&1 &

A tunnel that is already up is adopted, so starting the script does not change the address. To hand a
running tunnel to launchd without a new address, stop the hand-started script with `kill -9`: a plain
kill runs its trap, which stops cloudflared too.
cloudflared's own output is `logs/tunnel.log`. The rules are tested by `scripts/test-tunnel.sh`.

## Secrets

`.env` (Postgres password) and `local.properties` (MercadoLibre client secret) are
gitignored and `chmod 600`. `.env.example` and `local.properties.example` show the expected
shape.

This is now a git repository, and `.gitignore` predates it — written before `git init` so the
first `git add .` could never have committed either file. There is **no remote configured**,
so nothing has ever left this machine; see `SETUP.md` for moving the project to another Mac.
