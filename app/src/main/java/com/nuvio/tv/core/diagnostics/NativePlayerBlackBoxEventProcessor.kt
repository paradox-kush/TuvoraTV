package com.nuvio.tv.core.diagnostics

import io.sentry.EventProcessor
import io.sentry.Hint
import io.sentry.SentryEvent
import java.io.File

/**
 * TUVORA-ANDROID-TV-R — on the launch after a native crash, Sentry backfills the tombstone event. This adds
 * the previous run's black box ([NativePlayerBlackBox.crashRunFile]) to it as the `native_player_log` context
 * when it was written in the two minutes before the crash, then deletes the file so it is reported once.
 * Any other event (a Java exception, an ANR) is returned untouched and the file is left alone.
 *
 * The lines were scrubbed by [NativePlayerBlackBoxPolicy.sanitize] before they ever reached the disk.
 */
class NativePlayerBlackBoxEventProcessor(
    private val file: () -> File?,
) : EventProcessor {

    override fun process(event: SentryEvent, hint: Hint): SentryEvent {
        if (!isNativeCrash(event)) return event
        val box = file()?.takeIf { it.exists() } ?: return event
        val snapshot = runCatching { NativePlayerBlackBoxPolicy.parse(box.readText()) }.getOrNull()
        if (snapshot == null) {
            runCatching { box.delete() }
            return event
        }
        val crashAtMs = event.timestamp?.time ?: return event
        if (!NativePlayerBlackBoxPolicy.attachTo(crashAtMs, snapshot.writtenAtMs)) return event
        event.contexts.put(
            CONTEXT_LOG,
            mapOf(
                "lines" to NativePlayerBlackBoxPolicy.contextLines(snapshot),
                "age_ms" to (crashAtMs - snapshot.writtenAtMs).coerceAtLeast(0L),
            ),
        )
        runCatching { box.delete() }
        return event
    }

    companion object {
        const val CONTEXT_LOG = "native_player_log"

        /** Sentry Android's tombstone mechanisms (`NativeExceptionMechanism`) and sentry-native's signal handler. */
        private val NATIVE_CRASH_MECHANISMS = setOf("Tombstone", "TombstoneMerged", "signalhandler")

        fun isNativeCrash(event: SentryEvent): Boolean =
            event.exceptions.orEmpty().any { it.mechanism?.type in NATIVE_CRASH_MECHANISMS }
    }
}
