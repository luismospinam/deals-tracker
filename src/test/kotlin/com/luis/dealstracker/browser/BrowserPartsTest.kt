package com.luis.dealstracker.browser

import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PacerTest {
    @Test
    fun `the first load goes at once and each later one waits the shared gap`() {
        var now = 0L
        val slept = mutableListOf<Long>()
        val pacer = Pacer(8_000, 0, clock = { now }, sleep = { slept += it; now += it })
        pacer.await()
        assertEquals(emptyList(), slept)
        now += 3_000
        pacer.await()
        assertEquals(5_000, slept.sum())
        // Time already spent elsewhere counts toward the gap.
        now += 9_000
        slept.clear()
        pacer.await()
        assertEquals(emptyList(), slept)
    }

    @Test
    fun `the gap is drawn afresh within the jitter`() {
        val random = Random(1)
        repeat(200) {
            val g = jittered(8_000, 2_000, random)
            assertTrue(g in 6_000..10_000)
        }
        assertEquals(8_000, jittered(8_000, 0))
    }

    @Test
    fun `a stopped job does not sit out its pause`() {
        var now = 0L
        val pacer = Pacer(8_000, 0, clock = { now }, sleep = { now += it })
        pacer.await()
        var threw = false
        try {
            pacer.await(abort = { true })
        } catch (_: JobAborted) {
            threw = true
        }
        assertTrue(threw)
    }
}

class IncidentLogTest {
    @Test
    fun `an incident is announced once, reminded later, and its recovery reported`() {
        var now = 0L
        val log = IncidentLog(reminderMillis = 1_000, clock = { now })
        assertTrue(log.raise(IncidentKind.LAUNCH, "x"))
        now = 500
        assertFalse(log.raise(IncidentKind.LAUNCH, "x"))
        now = 1_500
        assertTrue(log.raise(IncidentKind.LAUNCH, "x"))
        now = 2_000
        assertEquals(2_000, log.resolve(IncidentKind.LAUNCH))
        assertNull(log.resolve(IncidentKind.LAUNCH))
    }

    @Test
    fun `kinds are independent`() {
        val log = IncidentLog(1_000) { 0 }
        assertTrue(log.raise(IncidentKind.HUMAN, "a"))
        assertTrue(log.raise(IncidentKind.JOBS, "b"))
        assertEquals(setOf(IncidentKind.HUMAN, IncidentKind.JOBS), log.open())
        assertNull(log.resolve(IncidentKind.LAUNCH))
    }
}

class ChromeEngineRulesTest {
    private val profile = File("/tmp/x/.amazon-profile")

    @Test
    fun `a process is on the profile only when its user-data-dir is exactly that profile`() {
        assertTrue(ChromeProcesses.holdsProfile(listOf("--foo", "--user-data-dir=${profile.absolutePath}"), profile))
        assertTrue(ChromeProcesses.holdsProfile(listOf("--user-data-dir=${profile.absolutePath}/"), profile))
        assertFalse(ChromeProcesses.holdsProfile(listOf("--user-data-dir=/tmp/x/.exito-profile"), profile))
        assertFalse(ChromeProcesses.holdsProfile(listOf("--user-data-dir=${profile.absolutePath}-2"), profile))
        assertFalse(ChromeProcesses.holdsProfile(emptyList(), profile))
    }

    @Test
    fun `chrome's stale lock is removed only when nothing holds the profile`() {
        val dir = Files.createTempDirectory("profile").toFile()
        // SingletonLock is a symlink to "host-pid"; a dead one does not resolve, which is why it is tested unfollowed.
        Files.createSymbolicLink(File(dir, "SingletonLock").toPath(), File("mac-99999").toPath())
        File(dir, "SingletonCookie").writeText("1")
        assertEquals(emptyList(), ChromeProcesses.clearStaleSingleton(dir) { listOf(123L) })
        assertTrue(Files.exists(File(dir, "SingletonLock").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals(listOf("SingletonLock", "SingletonCookie"), ChromeProcesses.clearStaleSingleton(dir) { emptyList() })
        assertFalse(Files.exists(File(dir, "SingletonLock").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `the browser counts as gone on the driver's closed-target errors, through causes too`() {
        assertTrue(isBrowserGone(RuntimeException("Target page, context or browser has been closed")))
        assertTrue(isBrowserGone(RuntimeException("wrapper", RuntimeException("Playwright connection closed"))))
        assertTrue(isBrowserGone(JobAborted()))
        assertFalse(isBrowserGone(RuntimeException("Timeout 20000ms exceeded")))
        assertFalse(isBrowserGone(IllegalStateException("duplicate key")))
    }

    @Test
    fun `launch errors are said in plain words`() {
        assertEquals(
            "Chrome says the profile is already open in another Chrome",
            describeLaunchError(RuntimeException("Error: Opening in existing browser session.\n  - <launching> ...")),
        )
        assertEquals(
            "Google Chrome is not installed where Playwright looks for it",
            describeLaunchError(RuntimeException("Chromium distribution 'chrome' is not found at /Applications/...")),
        )
        assertEquals("first line", describeLaunchError(RuntimeException("\n first line \nsecond")))
    }

    @Test
    fun `the profile lock excludes a second holder and frees on release`() {
        val dir = Files.createTempDirectory("lock").toFile()
        val held = assertNotNull(ProfileLock.acquire(dir))
        // The older VerifySlot callers use the same file, so they see it as busy.
        val viaSlot = com.luis.dealstracker.verify.VerifySlot.tryWith(ProfileLock.fileFor(dir), onBusy = { "busy" }) { "ran" }
        assertEquals("busy", viaSlot)
        held.release()
        assertEquals("ran", com.luis.dealstracker.verify.VerifySlot.tryWith(ProfileLock.fileFor(dir), onBusy = { "busy" }) { "ran" })
    }

    @Test
    fun `a session of ours that never released does not lock the next one out`() {
        val dir = Files.createTempDirectory("lock2").toFile()
        assertNotNull(ProfileLock.acquire(dir))
        assertNotNull(ProfileLock.acquire(dir))
    }
}
