package com.nuvio.tv.core.diagnostics

import io.sentry.Hint
import io.sentry.SentryEvent
import io.sentry.protocol.Mechanism
import io.sentry.protocol.SentryException
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeCrashLogTest {
    private val crashAt = 1_766_455_190_967L
    private val app = "com.tuvora.tv"

    private fun log(vararg text: String, second: Long = 1_766_455_191L, tag: String = "DEBUG"): String =
        text.joinToString("\n") { "         $second.120  1869  1901 F $tag   : $it" }

    private val suspendTimeout = log(
        "*** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***",
        "Build fingerprint: 'x/y/z:11/R/1:userdebug/dev-keys'",
        "pid: 1809, tid: 1869, name: tuvora-stall-wa  >>> com.tuvora.tv <<<",
        "signal 6 (SIGABRT), code -1 (SI_QUEUE), fault addr --------",
        "Abort message: 'Thread suspension timed out: 0xbb2d5e74:main'",
        "    r0  00000000  r1  0000074d  r2  00000006  r3  8373d978",
        "backtrace:",
        "      #00 pc 000626b4  /apex/com.android.runtime/lib/bionic/libc.so (abort+172) (BuildId: e8f00361f5da5c5e)",
        "      #01 pc 003a13d8  /apex/com.android.art/lib/libart.so (art::Runtime::Abort(char const*)+1732) (BuildId: aa)",
        "      #02 pc 00012345  /data/app/~~Y4Vz==/com.tuvora.tv-SO8X==/lib/arm/libfoo.so (offset 0x1000)",
    )

    @Test
    fun readsTheReasonTheThreadAndTheFrames() {
        val crash = NativeCrashLog.parse(suspendTimeout, app, crashAt)

        assertNotNull(crash)
        assertEquals("tuvora-stall-wa", crash!!.thread)
        assertEquals("Thread suspension timed out: 0xbb2d5e74:main", crash.abortMessage)
        assertEquals(
            listOf("libc.so abort+172", "libart.so art::Runtime::Abort(char const*)+1732", "libfoo.so 00012345"),
            crash.frames,
        )
    }

    @Test
    fun ignoresAnotherAppsCrashAndOneFromAnotherTime() {
        assertNull(NativeCrashLog.parse(suspendTimeout, "com.other.app", crashAt))
        assertNull(NativeCrashLog.parse(suspendTimeout, "com.tuvora", crashAt))
        assertNull(NativeCrashLog.parse(suspendTimeout, app, crashAt - 600_000L))
        assertNull(NativeCrashLog.parse("", app, crashAt))
        assertNull(NativeCrashLog.parse("logcat: Unable to open log device", app, crashAt))
    }

    @Test
    fun linesOfALaterForeignCrashDoNotLeakIntoOurs() {
        val foreign = log(
            "pid: 7, tid: 7, name: other  >>> com.other.app <<<",
            "Abort message: 'not ours'",
            "      #00 pc 00000001  /system/lib/libother.so (boom+1)",
            second = 1_766_455_192L,
        )

        val crash = NativeCrashLog.parse(suspendTimeout + "\n" + foreign, app, crashAt)

        assertEquals("Thread suspension timed out: 0xbb2d5e74:main", crash?.abortMessage)
        assertEquals(3, crash?.frames?.size)
    }

    @Test
    fun hostsUrlsAndPathsNeverSurvive() {
        val crash = NativeCrashLog.parse(
            log(
                "pid: 1, tid: 2, name: OkHttp tv.example.com  >>> com.tuvora.tv <<<",
                "Abort message: 'open http://user:pw@tv.example.com:8080/live/1/2.ts failed on 10.1.2.3'",
            ),
            app,
            crashAt,
        )

        val all = crash!!.toContext().toString()
        for (secret in listOf("example", "user", "pw@", "8080", "10.1.2.3", "live/1")) assertFalse(all.contains(secret))
        assertTrue(crash.abortMessage!!.startsWith("open"))
    }

    private fun event(mechanism: String) = SentryEvent(Date(crashAt)).apply {
        exceptions = listOf(SentryException().apply { this.mechanism = Mechanism().apply { type = mechanism } })
    }

    @Test
    fun onlyAnOldAndroidSignalCrashReadsTheLog() {
        var reads = 0
        fun process(sdk: Int, mechanism: String): SentryEvent =
            NativeCrashLogEventProcessor(app, sdk) { reads++; suspendTimeout }.process(event(mechanism), Hint())

        assertNull(process(31, "signalhandler").contexts.get("native_crash_log"))
        assertNull(process(30, "UncaughtExceptionHandler").contexts.get("native_crash_log"))
        assertEquals(0, reads)

        assertNotNull(process(30, "signalhandler").contexts.get("native_crash_log"))
        assertEquals(1, reads)
    }

    @Test
    fun aLogThatCannotBeReadLeavesTheEventAsItWas() {
        val event = event("signalhandler")

        val result = NativeCrashLogEventProcessor(app, 28) { error("denied") }.process(event, Hint())

        assertTrue(result === event)
        assertNull(result.contexts.get("native_crash_log"))
    }
}
