package com.nuvio.tv.core.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The normal background SIGKILL (cached process reclaimed for RAM) must NOT be reported — it was
 * ~89% of app_exit volume and is not a crash. App faults and user-visible reclaims still report.
 */
class AppExitReportPolicyTest {

    // Android RunningAppProcessInfo importance values.
    private val FOREGROUND = 100
    private val FOREGROUND_SERVICE = 125
    private val PERCEPTIBLE = 230
    private val SERVICE = 300
    private val CACHED = 400
    private val GONE = 1000

    @Test
    fun `cached background SIGKILL is dropped (the 89 percent skew)`() {
        assertFalse("cached signaled is normal reclaim, not a crash",
            AppExitReportPolicy.shouldReport("signaled", CACHED))
        assertFalse("gone signaled is normal reclaim",
            AppExitReportPolicy.shouldReport("signaled", GONE))
        assertFalse("service (background) signaled is normal reclaim",
            AppExitReportPolicy.shouldReport("signaled", SERVICE))
    }

    @Test
    fun `foreground or perceptible SIGKILL is still reported (user-perceived)`() {
        assertTrue("foreground signaled — app died while visible",
            AppExitReportPolicy.shouldReport("signaled", FOREGROUND))
        assertTrue("foreground-service signaled",
            AppExitReportPolicy.shouldReport("signaled", FOREGROUND_SERVICE))
        assertTrue("perceptible signaled — user could see/hear the app",
            AppExitReportPolicy.shouldReport("signaled", PERCEPTIBLE))
    }

    @Test
    fun `os reclaim reasons follow the same visibility rule`() {
        assertFalse(AppExitReportPolicy.shouldReport("low_memory_kill", CACHED))
        assertTrue(AppExitReportPolicy.shouldReport("low_memory_kill", FOREGROUND))
        assertFalse(AppExitReportPolicy.shouldReport("excessive_resource_usage", CACHED))
        assertTrue(AppExitReportPolicy.shouldReport("excessive_resource_usage", PERCEPTIBLE))
    }

    @Test
    fun `app faults always report regardless of importance`() {
        for (imp in listOf(FOREGROUND, CACHED, GONE, 0)) {
            assertTrue("crash@$imp", AppExitReportPolicy.shouldReport("crash", imp))
            assertTrue("native_crash@$imp", AppExitReportPolicy.shouldReport("native_crash", imp))
            assertTrue("anr@$imp", AppExitReportPolicy.shouldReport("anr", imp))
            assertTrue("initialization_failure@$imp", AppExitReportPolicy.shouldReport("initialization_failure", imp))
        }
    }

    @Test
    fun `unknown importance on a reclaim reason is dropped, not guessed as visible`() {
        assertFalse("unknown/unset importance (0) is not user-visible",
            AppExitReportPolicy.shouldReport("signaled", 0))
    }

    @Test
    fun `the visibility boundary is inclusive at 270 and excludes 300 plus`() {
        assertTrue(AppExitReportPolicy.shouldReport("signaled", AppExitReportPolicy.USER_VISIBLE_IMPORTANCE_MAX))
        assertFalse(AppExitReportPolicy.shouldReport("signaled", AppExitReportPolicy.USER_VISIBLE_IMPORTANCE_MAX + 1))
    }

    // 12-10: our own record of whether a screen was showing decides, not importance alone.

    @Test
    fun `a perceptible kill of a process that never showed a screen is reported but never filed as an issue`() {
        for (reason in listOf("signaled", "low_memory_kill", "memory_limiter")) {
            assertEquals(
                "$reason headless job process",
                AppExitReportPolicy.Outcome.Report(promote = false),
                AppExitReportPolicy.classify(reason, 230, null, ExitUiState.HEADLESS),
            )
            assertEquals(
                "$reason hidden",
                AppExitReportPolicy.Outcome.Report(promote = false),
                AppExitReportPolicy.classify(reason, 230, null, ExitUiState.HIDDEN),
            )
        }
    }

    @Test
    fun `a kill while a screen was showing is a visible crash whatever the importance says`() {
        assertEquals(
            "visible",
            AppExitReportPolicy.Outcome.Report(promote = true),
            AppExitReportPolicy.classify("low_memory_kill", 400, null, ExitUiState.VISIBLE),
        )
    }

    @Test
    fun `a cached kill with no screen is still dropped`() {
        assertEquals(
            "cached headless",
            AppExitReportPolicy.Outcome.Drop,
            AppExitReportPolicy.classify("signaled", 400, null, ExitUiState.HEADLESS),
        )
    }

    @Test
    fun `app faults ignore the ui state and runs from older builds keep the importance rule`() {
        assertEquals("crash", AppExitReportPolicy.Outcome.Report(promote = true), AppExitReportPolicy.classify("crash", 400, null, ExitUiState.HEADLESS))
        assertEquals(
            "unknown ui: as before",
            AppExitReportPolicy.Outcome.Report(promote = true),
            AppExitReportPolicy.classify("signaled", 230, null, ExitUiState.UNKNOWN),
        )
    }

    @Test
    fun `ui state at death comes from the run record`() {
        assertEquals("no run", ExitUiState.UNKNOWN, ExitUiState.of(null, false, false))
        assertEquals("older build", ExitUiState.UNKNOWN, ExitUiState.of(false, true, true))
        assertEquals("visible", ExitUiState.VISIBLE, ExitUiState.of(true, true, true))
        assertEquals("hidden", ExitUiState.HIDDEN, ExitUiState.of(true, true, false))
        assertEquals("headless", ExitUiState.HEADLESS, ExitUiState.of(true, false, false))
    }

    @Test
    fun `android 17 memory limiter is reported under either reason code`() {
        assertEquals("code 17", "memory_limiter", AppExitReportPolicy.reasonName(17, null))
        assertEquals("other + description", "memory_limiter", AppExitReportPolicy.reasonName(13, "Killed by MemoryLimiter: rss over limit"))
        assertEquals("other without it", null, AppExitReportPolicy.reasonName(13, "something else"))
        assertEquals("low memory", "low_memory_kill", AppExitReportPolicy.reasonName(3, null))
        assertEquals("crash", "crash", AppExitReportPolicy.reasonName(4, null))
        assertEquals("user requested is lifecycle", null, AppExitReportPolicy.reasonName(10, null))
        assertEquals(
            "limiter kill with a screen is a visible crash",
            AppExitReportPolicy.Outcome.Report(promote = true),
            AppExitReportPolicy.classify("memory_limiter", 100, null, ExitUiState.VISIBLE),
        )
    }

    @Test
    fun `a background anr is reported but only an anr on screen is filed as an issue`() {
        assertEquals("headless", AppExitReportPolicy.Outcome.Report(promote = false), AppExitReportPolicy.classify("anr", 230, null, ExitUiState.HEADLESS))
        assertEquals("hidden", AppExitReportPolicy.Outcome.Report(promote = false), AppExitReportPolicy.classify("anr", 400, null, ExitUiState.HIDDEN))
        assertEquals("visible", AppExitReportPolicy.Outcome.Report(promote = true), AppExitReportPolicy.classify("anr", 100, null, ExitUiState.VISIBLE))
        assertEquals("older build", AppExitReportPolicy.Outcome.Report(promote = true), AppExitReportPolicy.classify("anr", 400, null, ExitUiState.UNKNOWN))
        assertEquals("crash unaffected", AppExitReportPolicy.Outcome.Report(promote = true), AppExitReportPolicy.classify("crash", 400, null, ExitUiState.HEADLESS))
    }
}
