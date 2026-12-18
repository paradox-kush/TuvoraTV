package com.nuvio.tv.updater

import com.nuvio.tv.updater.InstallRetryPolicy.Retry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sentry TUVORA-ANDROID-TV-Y: the failed-install retry ran PackageInstaller fsync on Main inside onReceive. */
class InstallRetryPolicyTest {

    @Test
    fun `a failed install with dex metadata retries a plain session`() {
        assertEquals("dm retry", Retry.SessionWithoutDexMetadata, InstallRetryPolicy.decide(true, background = true, withDexMetadata = true))
    }

    @Test
    fun `a failed foreground install falls back to the system installer`() {
        assertEquals("fallback", Retry.SystemInstaller, InstallRetryPolicy.decide(true, background = false, withDexMetadata = false))
    }

    @Test
    fun `a failed background install without dex metadata or a missing apk does nothing`() {
        assertEquals("background", Retry.None, InstallRetryPolicy.decide(true, background = true, withDexMetadata = false))
        assertEquals("no apk", Retry.None, InstallRetryPolicy.decide(false, background = false, withDexMetadata = true))
    }

    @Test
    fun `the retry never runs on the calling thread and finishes once after the work`() {
        val events = mutableListOf<String>()
        val queued = mutableListOf<() -> Unit>()
        InstallRetryPolicy.runRetry(
            retry = Retry.SessionWithoutDexMetadata,
            runOffMain = { queued += it },
            perform = { events += "perform:$it" },
            onDone = { events += "done" },
        )
        assertTrue("nothing ran inline on the receiver thread", events.isEmpty())
        assertEquals("handed off once", 1, queued.size)
        queued.single().invoke()
        assertEquals("work then finish", listOf("perform:SessionWithoutDexMetadata", "done"), events)
    }

    @Test
    fun `a failing retry still finishes the pending result`() {
        var done = 0
        val queued = mutableListOf<() -> Unit>()
        InstallRetryPolicy.runRetry(Retry.SystemInstaller, { queued += it }, { error("boom") }, { done++ })
        runCatching { queued.single().invoke() }
        assertEquals("finished once", 1, done)
    }

    @Test
    fun `nothing to retry finishes at once without a thread`() {
        var done = 0
        var handedOff = false
        InstallRetryPolicy.runRetry(Retry.None, { handedOff = true }, { error("never") }, { done++ })
        assertEquals("finished", 1, done)
        assertEquals("no thread", false, handedOff)
    }
}
