package com.luis.dealstracker.browser

import com.microsoft.playwright.Playwright
import java.io.File
import java.io.IOException

/**
 * Starts Playwright for driving the installed Google Chrome, without downloading browsers.
 *
 * Every browser this app opens is the installed Chrome (`setChannel("chrome")`), yet a plain
 * `Playwright.create()` downloads each bundled browser it finds missing (Chromium, Firefox, WebKit,
 * ~500MB) before returning. After the cache was cleared on 2026-11-22 that ran inside the browser
 * worker's 120s launch limit on a slow link: killed half-way, restarted on the next attempt, and the
 * Amazon browser did not start for hours. Use this instead of `Playwright.create()` in the app.
 */
fun playwrightForInstalledChrome(): Playwright =
    Playwright.create(Playwright.CreateOptions().setEnv(mapOf(SKIP_BROWSER_DOWNLOAD to "1")))

const val SKIP_BROWSER_DOWNLOAD = "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD"

/** Where Playwright's `chrome` channel looks for Google Chrome on a Mac. */
val INSTALLED_CHROME = File("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")

/**
 * What would stop Chrome starting on [profileDir], said plainly, or null when nothing found would.
 *
 * Checked before every launch so these fail at once with a reason, rather than as Playwright's call log
 * after a timeout:
 *
 *  - **Chrome missing** where Playwright looks ([chrome]).
 *  - **The profile folder unwritable.** Under `~/Documents`, macOS refuses a process it has not been
 *    given access to ("Operation not permitted"); this is how that shows when the access was denied.
 *    While macOS is still *asking* (the "would like to access files in your Documents folder" prompt),
 *    the write does not fail but waits for an answer, which is why the launch step is named for it
 *    (see [ChromeEngine]): a stuck launch then says what it is waiting on.
 */
internal fun preflightProblem(chrome: File, profileDir: File): String? {
    if (!chrome.exists()) {
        return "Google Chrome is not installed at ${chrome.path.substringBefore("/Contents/")} — the browser drives the installed Chrome"
    }
    val probe = File(profileDir, ".dt-preflight")
    return try {
        profileDir.mkdirs()
        probe.writeText("ok")
        probe.delete()
        null
    } catch (e: IOException) {
        profileProblem(profileDir, e.message)
    } catch (e: SecurityException) {
        profileProblem(profileDir, e.message)
    }
}

internal fun profileProblem(profileDir: File, message: String?): String =
    if (message.orEmpty().contains("Operation not permitted", ignoreCase = true)) {
        "macOS will not let the app write to ${profileDir.path}. Allow java in System Settings > Privacy & Security " +
            "(Files and Folders, or Full Disk Access), then the next try starts it"
    } else {
        "the browser profile ${profileDir.path} cannot be written: ${message ?: "unknown error"}"
    }

/** The steps of a Chrome launch, as a stuck launch reports them. */
object LaunchStep {
    const val PROFILE = "opening the profile folder (a macOS access prompt may be waiting)"
    const val PLAYWRIGHT = "starting Playwright"
    const val CHROME = "starting Chrome"
}
