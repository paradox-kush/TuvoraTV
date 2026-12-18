package com.nuvio.tv.core.diagnostics

import io.sentry.Sentry
import java.io.File
import java.io.FileOutputStream

/**
 * TUVORA-ANDROID-TV-R — the Android half of the native-player black box ([NativePlayerBlackBoxPolicy]).
 *
 * - [record] is called from mpv's log observer, which runs on libmpv-android's native `event_thread`
 *   (libplayer.so attaches it to the JVM and calls `MPV.logMessage` -> `MPVSession.logMessage` -> each
 *   observer, synchronously). Never the main thread. Each kept line (errors only, so rare) rewrites the ring
 *   to a tiny file in no-backup storage and fsyncs it, because Sentry's persisted scope is written
 *   asynchronously and a line logged just before `abort()` would be lost there. At most
 *   [NativePlayerBlackBoxPolicy.MAX_WRITES_PER_SECOND] writes a second.
 * - [noteFacts] sets the `native_player` scope context (closed codes); Sentry persists it, and the next
 *   launch's tombstone event is backfilled with it. [clearFacts] removes it when the player stops.
 * - On the next launch [NativePlayerBlackBoxEventProcessor] reads [crashRunFile] (the previous run's box,
 *   moved aside by [rotateAtStartup]) into the tombstone event.
 *
 * Writes only while crash reporting is on ([setEnabled]); the file never leaves the device otherwise.
 */
object NativePlayerBlackBox {
    private const val CURRENT_NAME = "native_player_blackbox.txt"
    private const val PREVIOUS_NAME = "native_player_blackbox.prev.txt"
    private const val TMP_NAME = "native_player_blackbox.tmp"
    const val CONTEXT_FACTS = "native_player"

    private val lock = Any()
    private val ring = NativePlayerBlackBoxPolicy.Ring()
    private val limiter = NativePlayerBlackBoxPolicy.WriteLimiter()
    @Volatile private var dir: File? = null
    @Volatile private var enabled = false
    private var pendingWrite = false
    @Volatile private var facts: NativePlayerFacts? = null

    /** The previous run's box: what a crash reported at this launch is matched against. */
    fun crashRunFile(): File? = dir?.let { File(it, PREVIOUS_NAME) }

    /**
     * Once per process, off the main thread: the last run's box becomes [crashRunFile] (so this run's
     * playback cannot overwrite it before Sentry reads it), and a crash-run box older than a day is deleted.
     */
    fun rotateAtStartup(directory: File, nowMs: Long = System.currentTimeMillis()) {
        dir = directory
        runCatching {
            val current = File(directory, CURRENT_NAME)
            val previous = File(directory, PREVIOUS_NAME)
            if (current.exists()) {
                previous.delete()
                current.renameTo(previous)
            }
            if (previous.exists()) {
                val writtenAt = NativePlayerBlackBoxPolicy.parse(previous.readText())?.writtenAtMs
                if (writtenAt == null || NativePlayerBlackBoxPolicy.isStale(nowMs, writtenAt)) previous.delete()
            }
            File(directory, TMP_NAME).delete()
        }
    }

    fun setEnabled(on: Boolean) {
        enabled = on
        if (!on) {
            synchronized(lock) { ring.clear() }
            dir?.let { d -> runCatching { File(d, CURRENT_NAME).delete() } }
        }
    }

    /** mpv log observer hook; mpv's event thread. Cheap for every line that is not kept. */
    fun record(prefix: String, level: Int, text: String) {
        if (!enabled) return
        val line = NativePlayerBlackBoxPolicy.sanitize(prefix, level, text) ?: return
        val directory = dir ?: return
        synchronized(lock) {
            ring.add(line)
            val now = System.currentTimeMillis()
            if (!limiter.tryAcquire(now)) {
                pendingWrite = true
                return
            }
            pendingWrite = false
            write(directory, NativePlayerBlackBoxPolicy.serialize(now, ring.snapshot()))
        }
    }

    /** Sets the `native_player` context when what is playing changed. Closed codes only. */
    fun noteFacts(next: NativePlayerFacts) {
        if (!enabled || next == facts) return
        facts = next
        runCatching { Sentry.configureScope { it.setContexts(CONTEXT_FACTS, next.toContext()) } }
    }

    /** The current facts with [update] applied (a source type known only to the screen, a late codec). */
    fun updateFacts(update: (NativePlayerFacts) -> NativePlayerFacts) {
        noteFacts(update(facts ?: NativePlayerFacts()))
    }

    /**
     * The screen's provider kind ([NativePlayerFacts.sourceTypeOf]); applied only while libmpv facts exist, so a
     * Media3 playback never grows a `native_player` context. Called per player snapshot: a no-op when unchanged.
     */
    fun noteSourceType(code: String?) {
        val current = facts ?: return
        val sourceType = NativePlayerFacts.sourceTypeOf(code)
        if (current.sourceType != sourceType) noteFacts(current.copy(sourceType = sourceType))
    }

    /** The player stopped or was released: the context no longer describes anything. */
    fun clearFacts() {
        if (facts == null) return
        facts = null
        runCatching { Sentry.configureScope { it.removeContexts(CONTEXT_FACTS) } }
        synchronized(lock) {
            if (pendingWrite) {
                pendingWrite = false
                dir?.let { write(it, NativePlayerBlackBoxPolicy.serialize(System.currentTimeMillis(), ring.snapshot())) }
            }
        }
    }

    private fun write(directory: File, blob: String) {
        runCatching {
            val tmp = File(directory, TMP_NAME)
            FileOutputStream(tmp).use { out ->
                out.write(blob.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            tmp.renameTo(File(directory, CURRENT_NAME))
        }
    }
}
