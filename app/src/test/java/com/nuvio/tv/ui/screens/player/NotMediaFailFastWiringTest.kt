package com.nuvio.tv.ui.screens.player

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 12-18 wiring guards: the decision is NotMediaResponsePolicy (own test) and the guard NotMediaGuardDataSource (own
 * test); these assert the VOD player still routes through them, so an upstream merge cannot drop a call site.
 */
class NotMediaFailFastWiringTest {

    @Test
    fun `progressive VOD opens go through the not-media guard`() {
        val factory = source("PlayerMediaSourceFactory.kt")
        val guardAt = factory.indexOf("NotMediaGuardDataSource.Factory(networkProgressiveFactory, url)")
        assertTrue("the progressive network chain must be wrapped by the guard", guardAt >= 0)
        assertTrue(
            "the redirect reporter must sit on the guarded chain",
            factory.contains("RedirectReportingDataSource.Factory(guardedProgressiveFactory, url)")
        )
    }

    @Test
    fun `a not-media answer is never retried by the loader`() {
        val factory = source("PlayerMediaSourceFactory.kt")
        val policy = factory.substringAfter("private class PlayerLoadErrorHandlingPolicy", "")
        val retry = policy.substringAfter("override fun getRetryDelayMsFor(", "")
        assertTrue("PlayerLoadErrorHandlingPolicy.getRetryDelayMsFor must exist", retry.isNotEmpty())
        assertTrue(
            "the retry delay must refuse a NotMediaResponseException",
            retry.substringBefore("\n    }\n").contains("findCause<NotMediaResponseException>()")
        )
    }

    @Test
    fun `a not-media answer skips the auto-retry and the engine failover and gets its own message`() {
        val recovery = source("PlayerRuntimeControllerErrorRecovery.kt")
        val retryable = recovery.substringAfter("internal fun isRetryablePlaybackError(", "")
        assertTrue(
            "isRetryablePlaybackError must refuse a not-media answer",
            retryable.substringBefore("return when").contains("isNotMediaAnswer()")
        )
        val display = recovery.substringAfter("internal fun PlaybackException.toDisplayMessage(", "")
        assertTrue(
            "the error text must name a page instead of video",
            display.substringBefore("\n}\n").contains("R.string.player_error_source_not_media")
        )
        val init = source("PlayerRuntimeControllerInitialization.kt")
        assertTrue(
            "the startup engine failover must be off for a not-media answer",
            init.contains("allowEngineFailover = allowEngineFailover && !notMediaAnswer)")
        )
    }

    private fun source(name: String): String = File(playerDir(), name).readText()

    private fun playerDir(): File {
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).canonicalFile) {
            it.parentFile
        }.firstOrNull { File(it, "app/src/main").isDirectory }
            ?: error("Cannot locate NuvioTV root")
        return File(root, "app/src/main/java/com/nuvio/tv/ui/screens/player")
    }
}
