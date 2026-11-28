package com.luis.dealstracker.browser

import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

/**
 * Starts Google Chrome on one persistent profile through Playwright, and knows how to stop it hard.
 *
 * Launch is where most of the trouble has been, so it checks, in order:
 *
 *  1. **Our own file lock** on the profile ([ProfileLock]), shared with `./dt verify` and the older
 *     `VerifySlot` callers: another deals-tracker process using the profile is named as that, not as an
 *     opaque Chrome error.
 *  2. **Leftover Chrome processes of ours** on the profile, from a session that did not exit cleanly. They are
 *     killed: no session is open at launch time, so anything of ours still holding the profile is stale.
 *  3. **A Chrome that is not ours** on the profile (the operator opened it by hand). Not touched; the launch
 *     fails saying which pid to close.
 *  4. **Chrome's own singleton lock** left behind by a crash, with nothing holding it. Removed, since that
 *     is what makes Chrome answer "Opening in existing browser session" and exit, the error behind the three
 *     failed cleanup runs on 2026-11-18.
 *
 * Before all of that, [preflightProblem]: Chrome installed, the profile folder writable. And while it runs,
 * [launchStep] says which step it is on, so a launch the watchdog has to kill is reported by what it was
 * waiting on, not only as "starting the browser".
 */
class ChromeEngine(
    private val profileDir: File,
    private val headless: Boolean = false,
    private val locale: String? = "en-US",
    private val viewport: Pair<Int, Int> = 1400 to 950,
    /** Run before each launch, while Chrome is closed: the only time its cache can be trimmed. */
    private val beforeLaunch: (File) -> Unit = {},
    private val launchTimeoutMillis: Long = 90_000,
    private val log: (String) -> Unit = ::println,
    private val chrome: File = INSTALLED_CHROME,
) : BrowserEngine<ChromeSession> {

    @Volatile
    private var step: String? = null

    override fun launchStep(): String? = step

    override fun launch(): ChromeSession = try {
        step = LaunchStep.PROFILE
        preflightProblem(chrome, profileDir)?.let { throw LaunchFailure(it) }
        launchChecked()
    } finally {
        step = null
    }

    private fun launchChecked(): ChromeSession {
        runCatching { beforeLaunch(profileDir) }.onFailure { log("[browser] pre-launch step failed: ${it.message}") }
        val held = ProfileLock.acquire(profileDir)
            ?: throw LaunchFailure(
                "another deals-tracker process is using ${profileDir.name} (a `./dt verify` run, or a second copy of the app)",
            )
        try {
            ChromeProcesses.killOurs(profileDir)
            val foreign = ChromeProcesses.holding(profileDir)
            if (foreign.isNotEmpty()) {
                throw LaunchFailure(
                    "a Chrome that this app did not start has ${profileDir.name} open (pid ${foreign.joinToString()}) — close that Chrome window",
                )
            }
            ChromeProcesses.clearStaleSingleton(profileDir).takeIf { it.isNotEmpty() }
                ?.let { log("[browser] removed Chrome's stale lock files: ${it.joinToString()}") }

            val before = ChromeProcesses.children()
            step = LaunchStep.PLAYWRIGHT
            val pw = playwrightForInstalledChrome()
            val driver = ChromeProcesses.children() - before
            step = LaunchStep.CHROME
            try {
                val options = BrowserType.LaunchPersistentContextOptions()
                    .setChannel("chrome")
                    .setHeadless(headless)
                    .setViewportSize(viewport.first, viewport.second)
                    .setTimeout(launchTimeoutMillis.toDouble())
                locale?.let { options.setLocale(it) }
                val ctx = pw.chromium().launchPersistentContext(Paths.get(profileDir.absolutePath), options)
                return ChromeSession(pw, ctx, profileDir, held, driver)
            } catch (e: Throwable) {
                runCatching { pw.close() }
                ChromeProcesses.kill(driver)
                ChromeProcesses.killOurs(profileDir)
                throw LaunchFailure(describeLaunchError(e), e)
            }
        } catch (e: Throwable) {
            held.release()
            throw if (e is LaunchFailure) e else LaunchFailure(e.message ?: e.javaClass.simpleName, e)
        }
    }

    override fun abort() {
        ChromeProcesses.killOurs(profileDir)
    }
}

/** One open Chrome. [page] is the tab jobs work in; a tab the operator closed is replaced. */
class ChromeSession internal constructor(
    val playwright: Playwright,
    val context: BrowserContext,
    val profileDir: File,
    private val lock: ProfileLock.Held,
    private val driverPids: Set<Long>,
) : BrowserSession {

    fun page(): Page = context.pages().firstOrNull { !it.isClosed } ?: context.newPage()

    override fun healthy(): Boolean = runCatching { page().evaluate("() => 1"); true }.getOrDefault(false)

    override fun close() {
        runCatching { context.close() }
        runCatching { playwright.close() }
        ChromeProcesses.waitGone(profileDir, 10_000)
        ChromeProcesses.killOurs(profileDir)
        ChromeProcesses.kill(driverPids)
        lock.release()
    }

    override fun kill() {
        ChromeProcesses.killOurs(profileDir)
        ChromeProcesses.kill(driverPids)
        lock.release()
    }
}

/** Exceptions that mean the browser itself is gone, not that one page misbehaved. */
fun isBrowserGone(t: Throwable): Boolean {
    var e: Throwable? = t
    while (e != null) {
        if (e is JobAborted) return true
        val m = e.message.orEmpty()
        if (GONE_MARKERS.any { m.contains(it, ignoreCase = true) }) return true
        e = e.cause
    }
    return false
}

private val GONE_MARKERS = listOf(
    "Target page, context or browser has been closed",
    "Target closed",
    "Browser has been closed",
    "browser has disconnected",
    "Playwright connection closed",
    "Connection closed",
    "pipe closed",
    "Browser closed",
)

/** The launch error as a person would want it: the cause, not Playwright's whole call log. */
internal fun describeLaunchError(e: Throwable): String {
    val m = e.message.orEmpty()
    return when {
        m.contains("Opening in existing browser session", true) || m.contains("ProcessSingleton", true) ->
            "Chrome says the profile is already open in another Chrome"
        m.contains("is not found", true) && m.contains("chrome", true) ->
            "Google Chrome is not installed where Playwright looks for it"
        m.contains("Timeout", true) -> "Chrome did not start within the time limit"
        else -> m.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(200) ?: e.javaClass.simpleName
    }
}

/**
 * An exclusive lock on a profile, held for as long as a browser has it open.
 *
 * The file is the one `VerifySlot` uses, so the two interoperate across processes: a `./dt verify` run and
 * the app's worker cannot both drive the profile. Within this JVM a second acquire releases the first, since
 * a previous session of ours that never released is stale by the time a new one starts.
 */
object ProfileLock {
    const val FILE_NAME = ".dt-verify.lock"

    fun fileFor(profileDir: File): File = File(profileDir, FILE_NAME)

    private val held = ConcurrentHashMap<String, Held>()

    class Held internal constructor(private val raf: RandomAccessFile, private val lock: FileLock, private val key: String) {
        fun release() {
            runCatching { lock.release() }
            runCatching { raf.close() }
            held.remove(key, this)
        }
    }

    /** The lock, or null when another process (or a `VerifySlot` caller here) holds it. */
    fun acquire(profileDir: File): Held? {
        val file = fileFor(profileDir)
        file.parentFile?.mkdirs()
        val key = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        held[key]?.release()
        val raf = RandomAccessFile(file, "rw")
        val lock = try {
            raf.channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        }
        if (lock == null) {
            runCatching { raf.close() }
            return null
        }
        return Held(raf, lock, key).also { held[key] = it }
    }
}

/** Chrome processes found by the profile they were started on. Works on OS processes only, never the driver. */
object ChromeProcesses {
    private val SINGLETON_FILES = listOf("SingletonLock", "SingletonSocket", "SingletonCookie")

    /** Whether a process started with [args] has [profileDir] as its Chrome profile. */
    fun holdsProfile(args: List<String>, profileDir: File): Boolean {
        val wanted = setOf(profileDir.absolutePath, runCatching { profileDir.canonicalPath }.getOrDefault(profileDir.absolutePath))
        return args.any { arg -> arg.startsWith("--user-data-dir=") && arg.removePrefix("--user-data-dir=").trimEnd('/') in wanted }
    }

    /** Pids of processes on [profileDir] that this JVM did not start. */
    fun holding(profileDir: File): List<Long> {
        val ours = ProcessHandle.current().descendants().map { it.pid() }.toList().toSet()
        return ProcessHandle.allProcesses()
            .filter { it.pid() !in ours && it.isAlive }
            .filter { p -> holdsProfile(p.info().arguments().map { it.toList() }.orElse(emptyList()), profileDir) }
            .map { it.pid() }
            .toList()
    }

    /** Pids of our own descendants on [profileDir]. */
    fun ours(profileDir: File): List<ProcessHandle> =
        ProcessHandle.current().descendants()
            .filter { p -> holdsProfile(p.info().arguments().map { it.toList() }.orElse(emptyList()), profileDir) }
            .toList()

    fun killOurs(profileDir: File) {
        val procs = runCatching { ours(profileDir) }.getOrDefault(emptyList())
        procs.forEach { runCatching { it.destroyForcibly() } }
        procs.forEach { runCatching { it.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS) } }
    }

    fun kill(pids: Set<Long>) {
        pids.forEach { pid -> ProcessHandle.of(pid).ifPresent { runCatching { it.destroyForcibly() } } }
    }

    /** Direct children of this JVM, to tell which processes `Playwright.create()` started. */
    fun children(): Set<Long> = ProcessHandle.current().children().map { it.pid() }.toList().toSet()

    fun waitGone(profileDir: File, maxMillis: Long) {
        val until = System.currentTimeMillis() + maxMillis
        while (System.currentTimeMillis() < until && runCatching { ours(profileDir).isNotEmpty() }.getOrDefault(false)) {
            Thread.sleep(200)
        }
    }

    /**
     * Deletes Chrome's singleton files when no process at all has the profile. Returns what was deleted.
     * `SingletonLock` is a symlink to a pid that no longer exists, so it is tested without following it.
     */
    fun clearStaleSingleton(profileDir: File, holders: () -> List<Long> = { holding(profileDir) + ours(profileDir).map { it.pid() } }): List<String> {
        val present = SINGLETON_FILES.filter { Files.exists(File(profileDir, it).toPath(), LinkOption.NOFOLLOW_LINKS) }
        if (present.isEmpty() || holders().isNotEmpty()) return emptyList()
        return present.filter { runCatching { Files.deleteIfExists(File(profileDir, it).toPath()) }.getOrDefault(false) }
    }
}
