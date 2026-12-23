package com.nuvio.tv.core.diagnostics

import io.sentry.EventProcessor
import io.sentry.Hint
import io.sentry.SentryEvent
import java.util.concurrent.TimeUnit

/**
 * TUVORA-ANDROID-TV-R on Android 11 and older: Sentry's own signal handler reports `abort` and nothing
 * else - no reason, no thread, often one frame. The system prints all three to the `crash` log buffer, and
 * an app may read its own lines there. [parse] picks this app's crash out of that text; pure, so it is
 * tested without a device.
 *
 * Everything kept is scrubbed: thread names and abort messages lose hosts, URLs, IPs and long numbers, and a
 * frame keeps its library's file name, not its path.
 */
internal object NativeCrashLog {
    data class Crash(val atMs: Long, val thread: String, val abortMessage: String?, val frames: List<String>) {
        fun toContext(): Map<String, Any> = buildMap {
            put("thread", thread)
            abortMessage?.let { put("abort_message", it) }
            put("frames", frames)
        }
    }

    /** The system prints the crash just after the handler that timed the event; a slow box needs seconds. */
    private const val MATCH_WINDOW_MS = 30_000L
    private const val MAX_FRAMES = 20
    private const val MAX_ABORT_CHARS = 200
    private const val MAX_SYMBOL_CHARS = 120

    // `logcat -v epoch`: "  1766455190.967  1869  1901 F DEBUG   : <text>"
    private val LINE = Regex("""^\s*(\d{9,11})\.(\d{3})\s+\d+\s+\d+\s+[A-Z]\s+(\S+)\s*:\s?(.*)$""")
    private val HEADER = Regex("""^pid: \d+, tid: \d+, name: (.*?)\s+>>> (\S+) <<<""")
    private val ABORT = Regex("""^Abort message: '?(.*?)'?$""")
    private val FRAME = Regex("""^\s*#\d+ pc ([0-9a-fA-F]+)\s+(\S+)(.*)$""")
    private val BUILD_ID = Regex("""\s*\(BuildId: [0-9a-f]+\)""")
    private val OFFSET = Regex("""\s*\(offset 0x[0-9a-f]+\)""")

    /** The last crash of [packageName] printed around [crashAtMs], or null. */
    fun parse(log: String, packageName: String, crashAtMs: Long): Crash? {
        var current: Crash? = null
        var found: Crash? = null
        for (raw in log.lineSequence()) {
            val line = LINE.find(raw) ?: continue
            if (line.groupValues[3] != "DEBUG") continue
            val text = line.groupValues[4]
            val header = HEADER.find(text)
            if (header != null) {
                val process = header.groupValues[2]
                val atMs = line.groupValues[1].toLong() * 1_000L + line.groupValues[2].toLong()
                val ours = process == packageName || process.startsWith("$packageName:")
                current = if (ours && atMs - crashAtMs in -MATCH_WINDOW_MS..MATCH_WINDOW_MS) {
                    Crash(atMs, NativePlayerBlackBoxPolicy.scrub(header.groupValues[1]), null, emptyList())
                } else {
                    null
                }
                found = current ?: found
                continue
            }
            val crash = current ?: continue
            val abort = ABORT.find(text)
            val frame = FRAME.find(text)
            current = when {
                abort != null && crash.abortMessage == null ->
                    crash.copy(abortMessage = NativePlayerBlackBoxPolicy.scrub(abort.groupValues[1], MAX_ABORT_CHARS))
                frame != null && crash.frames.size < MAX_FRAMES -> crash.copy(frames = crash.frames + frameOf(frame))
                else -> crash
            }
            found = current
        }
        return found
    }

    private fun frameOf(match: MatchResult): String {
        val library = match.groupValues[2].substringAfterLast('/').substringAfterLast('!')
        val symbol = match.groupValues[3].replace(BUILD_ID, "").replace(OFFSET, "").trim()
            .removePrefix("(").removeSuffix(")").take(MAX_SYMBOL_CHARS)
        return if (symbol.isEmpty()) "$library ${match.groupValues[1]}" else "$library $symbol"
    }
}

/**
 * Adds [NativeCrashLog] to the event Sentry's signal handler left behind. Runs on Sentry's own thread at the
 * launch after a crash, and only then: no other event, and no normal start, reads the log. Android 12+ has the
 * full tombstone already.
 */
internal class NativeCrashLogEventProcessor(
    private val packageName: String,
    private val sdkInt: Int,
    private val readLog: () -> String? = ::readCrashLog,
) : EventProcessor {
    override fun process(event: SentryEvent, hint: Hint): SentryEvent {
        if (sdkInt >= FIRST_SDK_WITH_TOMBSTONES) return event
        if (event.exceptions.orEmpty().none { it.mechanism?.type == "signalhandler" }) return event
        val crashAtMs = event.timestamp?.time ?: return event
        val crash = runCatching { readLog()?.let { NativeCrashLog.parse(it, packageName, crashAtMs) } }.getOrNull()
        crash?.let { event.contexts.put(CONTEXT, it.toContext()) }
        return event
    }

    companion object {
        const val CONTEXT = "native_crash_log"
        private const val FIRST_SDK_WITH_TOMBSTONES = 31
        private const val READ_TIMEOUT_MS = 3_000L
        private const val MAX_LINES = 600

        private fun readCrashLog(): String? {
            val process = ProcessBuilder("logcat", "-b", "crash", "-d", "-v", "epoch", "-t", "$MAX_LINES")
                .redirectErrorStream(true)
                .start()
            // Killing logcat ends the read below, so a logcat that never answers cannot hold Sentry's thread.
            val killer = Thread({
                runCatching { if (!process.waitFor(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)) process.destroyForcibly() }
            }, "crash-log-timeout").apply { isDaemon = true }
            killer.start()
            return try {
                process.inputStream.bufferedReader().use { it.readText() }
            } finally {
                process.destroy()
            }
        }
    }
}
