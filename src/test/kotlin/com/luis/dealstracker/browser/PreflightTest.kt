package com.luis.dealstracker.browser

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What is checked before Chrome is started, and how each problem is put. */
class PreflightTest {
    private val dir: File = Files.createTempDirectory("preflight").toFile().apply { deleteOnExit() }
    private val chrome = File(dir, "Google Chrome").apply { writeText("") }

    @Test
    fun `nothing to report when Chrome is there and the profile can be written`() {
        val profile = File(dir, "profile")
        assertNull(preflightProblem(chrome, profile))
        assertTrue(profile.isDirectory, "a missing profile folder is created, as Chrome would")
        assertTrue(profile.listFiles().orEmpty().isEmpty(), "the probe file is not left behind")
    }

    @Test
    fun `Chrome missing is said plainly, naming the app`() {
        val gone = File("/Applications/Nowhere Chrome.app/Contents/MacOS/Google Chrome")
        val problem = assertNotNull(preflightProblem(gone, File(dir, "profile")))
        assertTrue(problem.startsWith("Google Chrome is not installed at /Applications/Nowhere Chrome.app"), problem)
    }

    @Test
    fun `a profile that cannot be written fails before Chrome is tried`() {
        // A plain file where the folder should be: nothing can be created inside it.
        val notADir = File(dir, "taken").apply { writeText("x") }
        val problem = assertNotNull(preflightProblem(chrome, notADir))
        assertTrue(problem.startsWith("the browser profile ${notADir.path} cannot be written"), problem)
    }

    @Test
    fun `macOS refusing the Documents folder is named, with where to allow it`() {
        val problem = profileProblem(File("/Users/x/Documents/p/.amazon-profile"), "/Users/x/Documents/p/.amazon-profile/.dt-preflight (Operation not permitted)")
        assertTrue(problem.startsWith("macOS will not let the app write to /Users/x/Documents/p/.amazon-profile"), problem)
        assertTrue(problem.contains("Privacy & Security"), problem)
    }

    @Test
    fun `Playwright is told not to download browsers`() {
        assertEquals("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", SKIP_BROWSER_DOWNLOAD)
        assertEquals("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome", INSTALLED_CHROME.path)
    }
}
