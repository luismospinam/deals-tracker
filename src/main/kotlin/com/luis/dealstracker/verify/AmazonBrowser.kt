package com.luis.dealstracker.verify

import com.luis.dealstracker.browser.BrowserEvent
import com.luis.dealstracker.browser.BrowserWorker
import com.luis.dealstracker.browser.BrowserWorkerConfig
import com.luis.dealstracker.browser.ChromeEngine
import com.luis.dealstracker.browser.ChromeSession
import com.luis.dealstracker.browser.IncidentKind
import com.luis.dealstracker.browser.isBrowserGone
import com.luis.dealstracker.i18n.AppLanguage
import com.luis.dealstracker.i18n.Lang
import com.luis.dealstracker.i18n.tr
import com.microsoft.playwright.Page
import java.io.File

/** How the Amazon profile's browser is started. Pacing comes from `coShippingDelayMillis` and its jitter. */
data class AmazonBrowserSettings(
    val profileDir: String = ".amazon-profile",
    val headless: Boolean = false,
    val pauseMillis: Long = 8_000,
    val jitterMillis: Long = 2_000,
    val maxProfileCacheMb: Long = 400,
    /** Where the window goes while there is nothing to do: the app's `/browser` page. Null leaves it as it is. */
    val idleUrl: String? = null,
)

/**
 * The one browser worker on the Amazon profile, for everything in this process that needs it: the shipping
 * and page checks, the Verify button, and the Amazon fetcher's fallback.
 *
 * The app [install]s its worker at boot, wired to the ops alert (desktop + Discord). A process that never
 * installed one (`./dt run --args="--fetch-once"`, `./dt verify` with the app down) gets its own on first use
 * from [get], which logs alerts instead of posting them and stops at JVM exit.
 */
object AmazonBrowser {
    const val NAME = "amazon-browser"

    @Volatile private var current: BrowserWorker<ChromeSession>? = null

    fun install(worker: BrowserWorker<ChromeSession>) {
        current = worker
    }

    /** The installed worker, if any, without starting one. */
    fun installed(): BrowserWorker<ChromeSession>? = current

    fun get(settings: AmazonBrowserSettings = AmazonBrowserSettings()): BrowserWorker<ChromeSession> =
        current ?: synchronized(this) {
            current ?: create(settings) { title, body -> println("[$NAME] $title — $body") }.also { w ->
                current = w
                w.start()
                Runtime.getRuntime().addShutdownHook(Thread { w.stop() })
            }
        }

    fun create(settings: AmazonBrowserSettings, alert: (String, String) -> Unit): BrowserWorker<ChromeSession> {
        val engine = ChromeEngine(
            profileDir = File(settings.profileDir),
            headless = settings.headless,
            // Both the fetcher and the shipping extractor read English: size labels and "Ships to Colombia".
            locale = "en-US",
            beforeLaunch = { trimProfileCache(it.path, settings.maxProfileCacheMb) },
        )
        return BrowserWorker(
            name = NAME,
            engine = engine,
            config = BrowserWorkerConfig(pauseMillis = settings.pauseMillis, jitterMillis = settings.jitterMillis),
            onEvent = { e ->
                val (title, body) = alertText(e, AppLanguage.current)
                alert(title, body)
            },
            isSessionLost = ::isBrowserGone,
            onIdle = settings.idleUrl?.let { url -> { s -> s.page().navigate(url, Page.NavigateOptions().setTimeout(10_000.0)) } },
        )
    }
}

/** The title and body of an alert about the Amazon browser, in [lang]. Error details stay as the browser gave them. */
internal fun alertText(e: BrowserEvent, lang: Lang): Pair<String, String> {
    val queued = e.status.queued
    if (e.recovered) {
        val minutes = (e.openMillis / 60_000).coerceAtLeast(1)
        val what = when (e.kind) {
            IncidentKind.LAUNCH -> lang.tr("The browser starts again", "El navegador vuelve a arrancar")
            IncidentKind.HUMAN -> lang.tr("Amazon's check was cleared", "Se resolvió la verificación de Amazon")
            IncidentKind.UNSTABLE -> lang.tr("The browser has stopped crashing", "El navegador dejó de caerse")
            IncidentKind.JOBS -> lang.tr("Checks are succeeding again", "Las revisiones vuelven a funcionar")
            IncidentKind.STUCK -> lang.tr("The new worker is running checks", "El nuevo proceso está revisando")
        }
        return lang.tr("Amazon browser checks are running again", "Las revisiones del navegador de Amazon funcionan de nuevo") to
            lang.tr("$what after $minutes min. $queued checks waiting.", "$what después de $minutes min. $queued revisiones en espera.")
    }
    return when (e.kind) {
        IncidentKind.LAUNCH ->
            lang.tr("Amazon browser won't start", "El navegador de Amazon no arranca") to
                e.detail + "\n" + lang.tr(
                    "$queued checks are waiting; it keeps retrying every few minutes, up to every 15.",
                    "$queued revisiones en espera; sigue reintentando cada pocos minutos, hasta cada 15.",
                )
        IncidentKind.HUMAN ->
            lang.tr("Amazon needs you in the Chrome window", "Amazon te necesita en la ventana de Chrome") to
                e.detail + "\n" + lang.tr(
                    "Browser checks are paused ($queued waiting) and resume by themselves within seconds of it clearing. If nobody does, they try again in an hour.",
                    "Las revisiones están en pausa ($queued en espera) y siguen solas segundos después de resolverlo. Si nadie lo hace, reintentan en una hora.",
                )
        IncidentKind.UNSTABLE ->
            lang.tr("Amazon browser keeps crashing", "El navegador de Amazon se cae seguido") to
                e.detail + "\n" + lang.tr(
                    "Checks carry on in a fresh browser each time. If it keeps up, look for a Chrome update or the window being closed, or restart the app.",
                    "Las revisiones siguen en un navegador nuevo cada vez. Si continúa, revisa si Chrome se actualizó o si la ventana se está cerrando, o reinicia la app.",
                )
        IncidentKind.JOBS ->
            lang.tr("Amazon browser checks are failing", "Las revisiones del navegador de Amazon están fallando") to
                e.detail + "\n" + lang.tr(
                    "The browser itself is fine, so this is likely the database or a bug. See logs/app.log.",
                    "El navegador está bien, así que probablemente es la base de datos o un error. Mira logs/app.log.",
                )
        IncidentKind.STUCK ->
            lang.tr("Amazon browser froze", "El navegador de Amazon se congeló") to
                e.detail + "\n" + lang.tr(
                    "Checks carry on in a new worker. If it happens again, restart the app.",
                    "Las revisiones siguen en un proceso nuevo. Si vuelve a pasar, reinicia la app.",
                )
    }
}
