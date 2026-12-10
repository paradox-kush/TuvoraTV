package com.nuvio.tv.core.diagnostics

import io.sentry.android.core.SentryAndroidOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins what Android TV Sentry may collect and which crash signals it reports. */
class SentryInitializerCollectionTest {
    private fun configured(): SentryAndroidOptions =
        SentryAndroidOptions().also(SentryInitializer::configureCollection)

    @Test
    fun sendsNoUserDataIpScreenshotsOrViewHierarchy() {
        val options = configured()

        assertFalse("default PII must stay off", options.isSendDefaultPii)
        assertEquals("user info and connection IP must not be collected", false, options.dataCollection.userInfo)
        assertFalse("screenshots can show a user's library or playlist", options.isAttachScreenshot)
        assertFalse("the view hierarchy can carry on-screen text", options.isAttachViewHierarchy)
    }

    @Test
    fun reportsErrorsOnlyWithNoTracing() {
        val options = configured()

        assertEquals("tracing would spend the error quota", 0.0, options.tracesSampleRate!!, 0.0)
        assertFalse("frame tracking is performance data, not errors", options.isEnableFramesTracking)
    }

    @Test
    fun anrsCarryTheThreadDumpAndNativeCrashesComeFromTombstones() {
        val options = configured()

        assertTrue("the thread dump shows what blocked the main thread", options.isAttachAnrThreadDump)
        assertTrue("Android 12+ native crashes are read from the tombstone", options.isTombstoneEnabled)
        assertFalse("old ANRs from before install or opt-in must not flood the quota", options.isReportHistoricalAnrs)
    }
}
