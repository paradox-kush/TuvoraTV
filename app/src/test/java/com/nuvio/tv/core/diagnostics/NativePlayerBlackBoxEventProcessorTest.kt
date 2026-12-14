package com.nuvio.tv.core.diagnostics

import io.sentry.Hint
import io.sentry.SentryEvent
import io.sentry.protocol.Mechanism
import io.sentry.protocol.SentryException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Date

/** TUVORA-ANDROID-TV-R: the next launch's tombstone event carries the crashed run's black box. */
class NativePlayerBlackBoxEventProcessorTest {
    @get:Rule val folder = TemporaryFolder()

    private val crashAtMs = 1_700_000_120_000L

    private fun box(writtenAtMs: Long): File = folder.newFile("box.txt").apply {
        writeText(
            NativePlayerBlackBoxPolicy.serialize(
                writtenAtMs,
                listOf(
                    NativePlayerBlackBoxPolicy.Entry("vd:error Error while decoding frame!", 2),
                    NativePlayerBlackBoxPolicy.Entry("ffmpeg:fatal assert libavcodec/hevc_refs.c:97"),
                ),
            ),
        )
    }

    private fun event(mechanismType: String?): SentryEvent = SentryEvent().apply {
        timestamp = Date(crashAtMs)
        exceptions = listOf(
            SentryException().apply {
                type = "SIGABRT"
                mechanism = mechanismType?.let { t -> Mechanism().apply { type = t } }
            },
        )
    }

    @Test
    fun `a tombstone event gets the black box and the file is deleted`() {
        val file = box(crashAtMs - 5_000)
        val processed = NativePlayerBlackBoxEventProcessor { file }.process(event("Tombstone"), Hint())

        @Suppress("UNCHECKED_CAST")
        val context = processed.contexts[NativePlayerBlackBoxEventProcessor.CONTEXT_LOG] as Map<String, Any>
        assertEquals(
            "lines",
            listOf("vd:error Error while decoding frame! (x2)", "ffmpeg:fatal assert libavcodec/hevc_refs.c:97"),
            context["lines"],
        )
        assertEquals("age", 5_000L, context["age_ms"])
        assertFalse("reported once", file.exists())
    }

    @Test
    fun `a merged tombstone event gets the black box too`() {
        val file = box(crashAtMs - 1_000)
        val processed = NativePlayerBlackBoxEventProcessor { file }.process(event("TombstoneMerged"), Hint())
        assertTrue("attached", processed.contexts.containsKey(NativePlayerBlackBoxEventProcessor.CONTEXT_LOG))
    }

    @Test
    fun `a Java exception never gets the black box and leaves the file`() {
        val file = box(crashAtMs - 5_000)
        val processed = NativePlayerBlackBoxEventProcessor { file }.process(event("UncaughtExceptionHandler"), Hint())
        assertNull("not attached", processed.contexts[NativePlayerBlackBoxEventProcessor.CONTEXT_LOG])
        assertTrue("kept for its own crash", file.exists())
    }

    @Test
    fun `a box written long before the crash is not attached`() {
        val file = box(crashAtMs - 10 * 60_000)
        val processed = NativePlayerBlackBoxEventProcessor { file }.process(event("Tombstone"), Hint())
        assertNull("stale box", processed.contexts[NativePlayerBlackBoxEventProcessor.CONTEXT_LOG])
    }

    @Test
    fun `no file means the event passes untouched`() {
        val processed = NativePlayerBlackBoxEventProcessor { File(folder.root, "missing.txt") }.process(event("Tombstone"), Hint())
        assertNull("nothing attached", processed.contexts[NativePlayerBlackBoxEventProcessor.CONTEXT_LOG])
    }
}
