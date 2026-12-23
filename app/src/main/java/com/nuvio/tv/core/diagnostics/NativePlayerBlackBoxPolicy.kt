package com.nuvio.tv.core.diagnostics

/**
 * TUVORA-ANDROID-TV-R — a native crash inside libmpv/FFmpeg (SIGABRT from libavcodec's `av_assert0`) arrived
 * in Sentry with nothing saying what the player was decoding or what FFmpeg said last. This is the pure half
 * of the "black box" that fixes that:
 *
 * - [sanitize] turns one mpv log line into a closed, scrubbed form (or drops it). Only error/fatal lines, plus
 *   warn lines from the decode/demux modules, are kept. FFmpeg's `Assertion <expr> failed at <file>:<line>`
 *   becomes `assert libavcodec/<file>.c:<line>`; anything else keeps at most [MAX_TEXT] characters after every
 *   URL, host, IP, non-library path, long digit run, `key=value` value and query is removed.
 * - [Ring] keeps the last [RING_SIZE] kept lines (a repeat folds into a count) and [serialize]/[parse] give the
 *   tiny text blob written to disk on every kept line.
 * - [attachTo] decides whether a black box belongs to a crash: written at most [ATTACH_WINDOW_MS] before it.
 * - [NativePlayerFacts] is the closed vocabulary of the `native_player` Sentry context.
 *
 * Nothing here ever holds a URL, host, title or credential. Logic-identical twin: NuvioMobile
 * `com.nuvio.app.core.diag.NativePlayerBlackBoxPolicy`, tested with the same vectors.
 */
object NativePlayerBlackBoxPolicy {
    const val RING_SIZE = 8
    const val MAX_TEXT = 60
    const val ATTACH_WINDOW_MS = 120_000L

    /** The exit timestamp is taken after the process died; this only absorbs clock rounding. */
    const val ATTACH_SKEW_MS = 2_000L
    const val STALE_AFTER_MS = 24L * 60 * 60 * 1000
    const val MAX_WRITES_PER_SECOND = 20

    /** mpv client.h `mpv_log_level`: lower is more severe. */
    const val LEVEL_FATAL = 10
    const val LEVEL_ERROR = 20
    const val LEVEL_WARN = 30

    private const val FORMAT_TAG = "nbb1"
    private val PREFIX_SHAPE = Regex("^[a-z0-9_/]{1,24}$")
    private val ASSERTION = Regex("Assertion\\b[\\s\\S]*\\bfailed at\\s+(\\S+?):(\\d{1,6})\\b")
    /** `libavcodec/<file>` or `libavcodec/<arch>/<file>` at the end of the path; a build-machine prefix is dropped. */
    private val LIB_SOURCE = Regex("(?:^|/)(lib[a-z0-9_]+/(?:[A-Za-z0-9_.-]+/)?[A-Za-z0-9_.-]+\\.(?:c|h|cpp|S|asm))$")
    private val URL = Regex("(?i)\\b[a-z][a-z0-9+.\\-]*://\\S*")
    private val USERINFO = Regex("\\S*@\\S*")
    private val IPV4 = Regex("\\b\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d+)?\\b")
    private val IPV6 = Regex("\\[?\\b(?:[0-9A-Fa-f]{0,4}:){2,7}[0-9A-Fa-f]{0,4}\\]?(?::\\d+)?")
    private val HOST = Regex("(?i)\\b(?:[a-z0-9-]+\\.)+[a-z]{2,24}(?::\\d+)?\\b")
    private val PATH_TOKEN = Regex("\\S*/\\S*")
    private val LIB_PATH_TOKEN = Regex("^[\"'(\\[]*lib[a-z0-9_]+/[A-Za-z0-9_./-]+(?::\\d{1,6})?[\"'),.:;\\]]*$")
    private val KEY_VALUE = Regex("=\\S+")
    private val LONG_DIGITS = Regex("\\d{7,}")
    private val WHITESPACE = Regex("\\s+")

    /** A kept line, or null when the line is not black-box material. Never returns the raw text. */
    fun sanitize(prefix: String, level: Int, text: String): String? {
        val module = prefix.trim().lowercase().takeIf { PREFIX_SHAPE.matches(it) } ?: "other"
        val levelLabel = when {
            level <= LEVEL_FATAL -> "fatal"
            level <= LEVEL_ERROR -> "error"
            level <= LEVEL_WARN && isDecodeOrDemuxModule(module) -> "warn"
            else -> return null
        }
        val head = "$module:$levelLabel"
        ASSERTION.find(text)?.let { match ->
            val source = LIB_SOURCE.find(match.groupValues[1])?.groupValues?.get(1)
            return if (source != null) "$head assert $source:${match.groupValues[2]}" else "$head assert"
        }
        val body = scrub(text)
        return if (body.isEmpty()) head else "$head $body"
    }

    /** Free text with everything that could identify a provider or a person removed; at most [maxChars] chars. */
    fun scrub(text: String, maxChars: Int = MAX_TEXT): String {
        var t = text.substringBefore('?')
        t = URL.replace(t, "<url>")
        t = USERINFO.replace(t, "<redacted>")
        t = IPV4.replace(t, "<ip>")
        t = IPV6.replace(t) { m -> if (m.value.count { it == ':' } >= 2) "<ip>" else m.value }
        t = PATH_TOKEN.replace(t) { m -> if (LIB_PATH_TOKEN.matches(m.value)) m.value else "<path>" }
        t = HOST.replace(t, "<host>")
        t = KEY_VALUE.replace(t, "=<v>")
        t = LONG_DIGITS.replace(t, "<n>")
        t = WHITESPACE.replace(t, " ").trim()
        return t.take(maxChars).trim()
    }

    private fun isDecodeOrDemuxModule(module: String): Boolean =
        module == "ffmpeg" || module.startsWith("ffmpeg/") || module == "vd" || module == "ad" ||
            module == "demux" || module.startsWith("demux/") || module == "lavf"

    /** The black box belongs to the crash only when it was written in the [ATTACH_WINDOW_MS] before it. */
    fun attachTo(eventTimestampMs: Long, blackBoxWrittenAtMs: Long): Boolean {
        val age = eventTimestampMs - blackBoxWrittenAtMs
        return age >= -ATTACH_SKEW_MS && age <= ATTACH_WINDOW_MS
    }

    fun isStale(nowMs: Long, writtenAtMs: Long): Boolean = nowMs - writtenAtMs > STALE_AFTER_MS || writtenAtMs > nowMs + STALE_AFTER_MS

    /** One small text blob: a header line, then `<count>\t<line>` per kept line. */
    fun serialize(writtenAtMs: Long, entries: List<Entry>): String = buildString {
        append(FORMAT_TAG).append(' ').append(writtenAtMs).append('\n')
        entries.forEach { append(it.count).append('\t').append(it.line).append('\n') }
    }

    fun parse(blob: String): Snapshot? {
        val lines = blob.split('\n').filter { it.isNotEmpty() }
        val header = lines.firstOrNull()?.split(' ') ?: return null
        if (header.size != 2 || header[0] != FORMAT_TAG) return null
        val writtenAt = header[1].toLongOrNull() ?: return null
        val entries = lines.drop(1).take(RING_SIZE).mapNotNull { row ->
            val count = row.substringBefore('\t', "").toIntOrNull() ?: return@mapNotNull null
            val line = row.substringAfter('\t').take(MAX_TEXT + 64)
            if (line.isEmpty()) null else Entry(line, count.coerceAtLeast(1))
        }
        return Snapshot(writtenAt, entries)
    }

    /** What travels in the crash event's `native_player_log` context. */
    fun contextLines(snapshot: Snapshot): List<String> =
        snapshot.entries.map { if (it.count > 1) "${it.line} (x${it.count})" else it.line }

    data class Entry(val line: String, val count: Int = 1)
    data class Snapshot(val writtenAtMs: Long, val entries: List<Entry>)

    /** Last [capacity] kept lines; an immediate repeat folds into the previous entry's count. Not thread-safe. */
    class Ring(private val capacity: Int = RING_SIZE) {
        private val entries = ArrayDeque<Entry>()

        fun add(line: String) {
            val last = entries.lastOrNull()
            if (last != null && last.line == line) {
                entries.removeLast()
                entries.addLast(last.copy(count = if (last.count == Int.MAX_VALUE) last.count else last.count + 1))
                return
            }
            entries.addLast(Entry(line))
            while (entries.size > capacity) entries.removeFirst()
        }

        fun snapshot(): List<Entry> = entries.toList()
        fun clear() = entries.clear()
    }

    /** At most [maxPerSecond] disk writes in any one-second window. Not thread-safe. */
    class WriteLimiter(private val maxPerSecond: Int = MAX_WRITES_PER_SECOND) {
        private var windowStartMs = Long.MIN_VALUE
        private var writes = 0

        fun tryAcquire(nowMs: Long): Boolean {
            if (windowStartMs == Long.MIN_VALUE || nowMs - windowStartMs >= 1_000L || nowMs < windowStartMs) {
                windowStartMs = nowMs
                writes = 0
            }
            if (writes >= maxPerSecond) return false
            writes += 1
            return true
        }
    }
}

/**
 * The `native_player` Sentry context: what libmpv was playing, in closed codes only. Each field is normalised
 * here, so a raw codec description, URL or option string never reaches the scope.
 */
data class NativePlayerFacts(
    val surface: String = UNKNOWN,
    val hwdec: String = UNKNOWN,
    val videoCodec: String = UNKNOWN,
    val container: String = UNKNOWN,
    val heightBucket: String = UNKNOWN,
    val sourceType: String = UNKNOWN,
) {
    fun toContext(): Map<String, String> = linkedMapOf(
        "engine" to ENGINE,
        "surface" to surface,
        "hwdec" to hwdec,
        "video_codec" to videoCodec,
        "container" to container,
        "height_bucket" to heightBucket,
        "source_type" to sourceType,
    )

    companion object {
        const val ENGINE = "libmpv"
        const val UNKNOWN = "unknown"

        fun surfaceOf(isLive: Boolean?): String = when (isLive) {
            true -> "live"
            false -> "vod"
            null -> UNKNOWN
        }

        /** mpv `hwdec` / `hwdec-current`: the first listed mode only. */
        fun hwdecOf(raw: String?): String {
            val first = raw?.trim()?.lowercase()?.substringBefore(',')?.trim().orEmpty()
            return when (first) {
                "" -> UNKNOWN
                "no" -> "no"
                "auto", "auto-safe", "yes" -> "auto"
                "auto-copy", "auto-copy-safe" -> "auto-copy"
                "mediacodec" -> "mediacodec"
                "mediacodec-copy" -> "mediacodec-copy"
                "videotoolbox" -> "videotoolbox"
                "videotoolbox-copy" -> "videotoolbox-copy"
                else -> "other"
            }
        }

        /** A codec short name (`h264`) or mpv's long description (`H.264 / AVC / MPEG-4 AVC ...`). */
        fun videoCodecOf(raw: String?): String {
            val c = raw?.trim()?.lowercase().orEmpty()
            return when {
                c.isEmpty() -> UNKNOWN
                "hevc" in c || "h265" in c || "h.265" in c -> "hevc"
                "h264" in c || "h.264" in c || "avc" in c -> "h264"
                "av1" in c -> "av1"
                "vp9" in c -> "vp9"
                "vp8" in c -> "vp8"
                "mpeg2" in c || "mpeg-2" in c -> "mpeg2"
                "mpeg4" in c || "mpeg-4" in c -> "mpeg4"
                "vc1" in c || "vc-1" in c -> "vc1"
                else -> "other"
            }
        }

        /** A container/delivery code (`ts`, `m3u8`, `hls`, `mp4`, ...). */
        fun containerOf(code: String?): String = when (code?.trim()?.lowercase()) {
            null, "", "unknown", "none" -> UNKNOWN
            "m3u8", "m3u", "hls" -> "hls"
            "ts", "mpegts", "mp2t" -> "ts"
            "mp4", "m4v", "fmp4", "mov" -> "mp4"
            "mkv", "matroska" -> "mkv"
            "webm" -> "webm"
            "mpd", "dash" -> "dash"
            else -> "other"
        }

        /** The path's extension class only; the URL itself never leaves this function. */
        fun containerOfUrl(url: String?): String {
            val path = url?.substringBefore('?')?.substringBefore('#') ?: return UNKNOWN
            val last = path.substringAfterLast('/')
            if ('.' !in last) return UNKNOWN
            return containerOf(last.substringAfterLast('.'))
        }

        fun heightBucketOf(height: Int?): String = when {
            height == null || height <= 0 -> UNKNOWN
            height <= 576 -> "sd"
            height <= 720 -> "720"
            height <= 1080 -> "1080"
            height <= 1440 -> "1440"
            height <= 2160 -> "2160"
            else -> "above_2160"
        }

        fun sourceTypeOf(raw: String?): String = when (raw?.trim()?.lowercase()) {
            null, "" -> UNKNOWN
            "xtream" -> "xtream"
            "stalker" -> "stalker"
            "m3u" -> "m3u"
            "addon" -> "addon"
            "iptv" -> "iptv"
            else -> "other"
        }

        /**
         * The VOD player only knows a content id: `xtream:` (shared by Xtream and Stalker items) is `iptv`,
         * `m3u:` is `m3u`, any other id came from an add-on.
         */
        fun sourceTypeOfContentId(contentId: String?): String = when {
            contentId.isNullOrBlank() -> UNKNOWN
            contentId.startsWith("xtream:") -> "iptv"
            contentId.startsWith("m3u:") -> "m3u"
            else -> "addon"
        }
    }
}
