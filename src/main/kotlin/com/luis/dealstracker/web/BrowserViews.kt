package com.luis.dealstracker.web

import com.luis.dealstracker.browser.BrowserStatus
import com.luis.dealstracker.browser.IncidentKind
import com.luis.dealstracker.browser.JobOutcome
import com.luis.dealstracker.browser.WorkerState
import com.luis.dealstracker.i18n.tr
import kotlinx.html.FlowContent
import kotlinx.html.MAIN
import kotlinx.html.ThScope
import kotlinx.html.caption
import kotlinx.html.dd
import kotlinx.html.div
import kotlinx.html.dl
import kotlinx.html.dt
import kotlinx.html.h2
import kotlinx.html.p
import kotlinx.html.span
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.tr
import kotlinx.html.stream.createHTML
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * `/browser`: what the shared Amazon browser is doing.
 *
 * The browser's own window lands here whenever its queue has been empty for a few seconds, so a person
 * glancing at it sees "waiting for work" instead of a blank tab or the last product it read. It is also an
 * ordinary page in the app. The panel refreshes itself over htmx rather than with a meta refresh: a page
 * reload in the browser's window could collide with a check navigating it to Amazon, an XHR cannot.
 */
internal const val BROWSER_PATH = "/browser"
internal const val BROWSER_PANEL_PATH = "/browser/panel"

/** The headline: one plain sentence for the state, and its tone. */
internal fun browserHeadline(s: BrowserStatus): Pair<String, String> = when (s.state) {
    WorkerState.READY ->
        if (s.queued == 0) tr("Idle — waiting for the next check", "En espera de la próxima revisión") to "ok"
        else tr("Ready — ${s.queued} check(s) about to start", "Listo — ${s.queued} revisión(es) por empezar") to "ok"
    WorkerState.RUNNING -> tr("Working: ${s.running ?: s.reason.orEmpty()}", "Trabajando: ${s.running ?: s.reason.orEmpty()}") to "busy"
    WorkerState.STARTING -> tr("Starting the browser", "Abriendo el navegador") to "busy"
    WorkerState.NEEDS_HUMAN -> tr("Amazon needs you in this window", "Amazon te necesita en esta ventana") to "bad"
    WorkerState.DOWN -> tr("The browser won't start", "El navegador no arranca") to "bad"
    WorkerState.PAUSED -> tr("Paused", "En pausa") to "muted"
    WorkerState.STOPPED -> tr("Stopped", "Detenido") to "muted"
}

/** "3 min", "2 h 5 min", "40 s". */
internal fun shortDuration(millis: Long): String {
    val secs = (millis / 1000).coerceAtLeast(0)
    return when {
        secs < 60 -> "$secs s"
        secs < 3600 -> "${secs / 60} min"
        else -> "${secs / 3600} h ${(secs % 3600) / 60} min"
    }
}

private fun incidentName(k: IncidentKind) = when (k) {
    IncidentKind.LAUNCH -> tr("won't start", "no arranca")
    IncidentKind.HUMAN -> tr("needs a person", "necesita a alguien")
    IncidentKind.UNSTABLE -> tr("keeps crashing", "se cae seguido")
    IncidentKind.JOBS -> tr("checks failing", "revisiones fallando")
    IncidentKind.STUCK -> tr("froze", "se congeló")
}

private fun outcomeLabel(o: JobOutcome) = when (o) {
    JobOutcome.DONE -> tr("done", "hecho") to "ok"
    JobOutcome.FAILED -> tr("failed", "falló") to "bad"
    JobOutcome.NEEDS_HUMAN -> tr("needs a person", "necesita a alguien") to "bad"
    JobOutcome.BROWSER_LOST -> tr("browser lost", "se perdió el navegador") to "bad"
}

internal fun MAIN.browserPage(status: BrowserStatus?, zone: ZoneId = ZoneId.systemDefault()) {
    p("tracked-intro") {
        +tr(
            "The tracker's Amazon window. It opens product pages there for the shipping and price checks, one at a time, and comes back to this page when there is nothing to do. Leave it open: if it is closed, the tracker opens a new one.",
            "La ventana de Amazon del rastreador. Ahí abre páginas de productos para revisar envío y precio, una a la vez, y vuelve a esta página cuando no hay nada que hacer. Déjala abierta: si se cierra, el rastreador abre otra.",
        )
    }
    browserPanel(status, zone)
}

internal fun FlowContent.browserPanel(status: BrowserStatus?, zone: ZoneId = ZoneId.systemDefault(), now: Long = System.currentTimeMillis()) {
    div("bw") {
        attributes["hx-get"] = BROWSER_PANEL_PATH
        attributes["hx-trigger"] = "every 5s"
        attributes["hx-swap"] = "outerHTML"
        if (status == null) {
            p("bw-head bw-muted") { +tr("No browser in this process (the poller is off).", "No hay navegador en este proceso (el sondeo está apagado).") }
            return@div
        }
        val (headline, tone) = browserHeadline(status)
        h2("bw-head bw-$tone") {
            span("bw-dot") { attributes["aria-hidden"] = "true" }
            +headline
        }
        // The reason, when the headline alone leaves the operator guessing what to do.
        when (status.state) {
            WorkerState.NEEDS_HUMAN -> p("bw-why") {
                +(status.reason ?: "")
                status.humanSinceMillis?.let { +tr(" — waiting ${shortDuration(it)}. Checks resume by themselves once it clears.", " — esperando hace ${shortDuration(it)}. Las revisiones siguen solas cuando se resuelva.") }
            }
            WorkerState.DOWN -> p("bw-why") {
                +(status.reason ?: "")
                status.nextLaunchInMillis?.let { +tr(" — next try in ${shortDuration(it)}.", " — próximo intento en ${shortDuration(it)}.") }
            }
            WorkerState.PAUSED -> p("bw-why") {
                +tr("Paused by hand", "Pausado a mano")
                status.pausedForMillis?.let { +tr(" for another ${shortDuration(it)}.", " por ${shortDuration(it)} más.") }
            }
            else -> {}
        }

        dl("bw-stats") {
            stat(tr("Waiting", "En cola"), status.queued.toString())
            stat(tr("Open for", "Abierto hace"), status.sessionAgeMillis?.let(::shortDuration) ?: tr("not open", "cerrado"))
            stat(tr("Done", "Hechas"), status.completed.toString())
            stat(tr("Failed", "Fallidas"), status.failed.toString(), bad = status.failed > 0)
            stat(tr("Restarts, last hour", "Reinicios, última hora"), status.restartsLastHour.toString(), bad = status.restartsLastHour > 0)
            stat(
                tr("Problems", "Problemas"),
                if (status.openIncidents.isEmpty()) tr("none", "ninguno") else status.openIncidents.joinToString { incidentName(it) },
                bad = status.openIncidents.isNotEmpty(),
            )
        }
        status.lastError?.let { err ->
            p("bw-err") {
                span("bw-err-h") { +tr("Last error ", "Último error ") }
                +err.lineSequence().first().take(220)
            }
        }

        if (status.recent.isEmpty()) {
            p("bw-muted") { +tr("No checks yet since the app started.", "Aún no hay revisiones desde que arrancó la app.") }
        } else {
            val clock = DateTimeFormatter.ofPattern("HH:mm:ss")
            status.recent.first().let {
                p("bw-muted") { +tr("Last one finished ${shortDuration(now - it.finishedAt)} ago.", "La última terminó hace ${shortDuration(now - it.finishedAt)}.") }
            }
            div("order-scroll") {
                table("order-table bw-recent") {
                    caption("sr-only") { +tr("Latest checks, newest first", "Últimas revisiones, la más reciente primero") }
                    thead {
                        tr {
                            th(scope = ThScope.col) { +tr("Finished", "Terminó") }
                            th(scope = ThScope.col) { +tr("Check", "Revisión") }
                            th(scope = ThScope.col) { +tr("Result", "Resultado") }
                            th(scope = ThScope.col, classes = "num") { +tr("Took", "Duró") }
                        }
                    }
                    tbody {
                        status.recent.forEach { r ->
                            tr {
                                td("num bw-time") { +Instant.ofEpochMilli(r.finishedAt).atZone(zone).format(clock) }
                                td("bw-job") { +r.job }
                                td {
                                    val (label, t) = outcomeLabel(r.outcome)
                                    span("bw-out bw-$t") { +label }
                                    r.detail?.let { span("order-diff") { +it } }
                                }
                                td("num") { +shortDuration(r.tookMillis) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The panel alone, for htmx to swap in place of itself. */
internal fun browserPanelFragment(status: BrowserStatus?): String =
    createHTML(prettyPrint = false).div { browserPanel(status) }.removePrefix("<div>").removeSuffix("</div>")

private fun kotlinx.html.DL.stat(label: String, value: String, bad: Boolean = false) {
    div("bw-stat") {
        // HTML allows a div around each dt/dd pair; the DSL needs the receiver spelled out to agree.
        this@stat.dt { +label }
        this@stat.dd(if (bad) "bw-bad" else null) { +value }
    }
}
