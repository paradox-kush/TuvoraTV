package com.nuvio.tv.core.analytics

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * 12-10 ANR study: AppExitReporter's run-context writes used SharedPreferences `apply()`, whose pending work Android
 * drains on the main thread when a job or service stops (QueuedWork.processPendingWork ANRs). Every write now goes
 * through the reporter's own writer thread with `commit()`. This pins it: no `apply()` may come back.
 */
class AppExitReporterWritesTest {

    @Test
    fun runContextWritesNeverUseApply() {
        val source = File("src/main/java/com/nuvio/tv/core/analytics/AppExitReporter.kt").readText()
        assertEquals("apply() calls in AppExitReporter", 0, Regex("""\.apply\(\)""").findAll(source).count())
    }
}
