package com.nuvio.tv.core.telemetry.playback

/** Closed vocabularies of the playback telemetry contract. Every value that leaves the device is one of these. */
enum class PlayKind(val wire: String) {
    LIVE("live"), VOD("vod"), PREVIEW("preview"), MULTIVIEW_TILE("multiview_tile");
}

enum class PlayEngine(val wire: String) {
    MEDIA3("media3"), LIBMPV("libmpv"), AVPLAYER("avplayer"), OTHER("other");

    companion object {
        /** Breadcrumb / engine labels (`media3`, `libmpv`, legacy `exoplayer`, `mpv`) to the enum; anything else is `other`. */
        fun fromLabel(label: String?): PlayEngine = when (label?.lowercase()) {
            "media3", "exoplayer", "exo" -> MEDIA3
            "libmpv", "mpv" -> LIBMPV
            "avplayer" -> AVPLAYER
            else -> OTHER
        }
    }
}

enum class FallbackTrigger(val wire: String) {
    MANIFEST_INVALID("manifest_invalid"),
    DEMUX_FAILED("demux_failed"),
    DECODER_FAILED("decoder_failed"),
    RENDERER_FAILED("renderer_failed"),
    NETWORK("network"),
    TIMEOUT("timeout"),
    WATCHDOG("watchdog"),
    USER("user"),
    OTHER("other");
}

/** `abandoned`: the viewer left (Back / zapped away) while the picture was still stalled. */
enum class StallOutcome(val wire: String) { RECOVERED("recovered"), GAVE_UP("gave_up"), ABANDONED("abandoned") }
enum class TeardownOutcome(val wire: String) { CLEAN("clean"), SLOW("slow"), FAILED("failed") }
enum class MultiviewEvent(val wire: String) { OPENED("opened"), CLOSED("closed"), TILE_FAILED("tile_failed") }
enum class MultiviewEndReason(val wire: String) {
    USER("user"), ERROR("error"), MEMORY("memory"), APP_BACKGROUND("app_background"), OTHER("other");
}

/** What the playback telemetry builds count keys from. Same strings on every platform. */
/**
 * 12-19: why playback failed, as a closed set for `session_health` counts (`fail:<kind>:<engine>:<reason>`). Same
 * names as NuvioMobile's `FailureReason`. Built from an HTTP status and an engine failure NAME (Media3
 * `ERROR_CODE_*`, libmpv `MPV_ERROR_*`), never from message text. Statuses kept by name are the ones support keeps
 * seeing; the rest collapse into their class.
 */
enum class FailReason(val wire: String) {
    NETWORK("network"), TIMEOUT("timeout"), DECODER("decoder"), UNSUPPORTED("unsupported"),
    SOURCE_NOT_FOUND("source_not_found"), EMPTY_RESPONSE("empty_response"), OPEN_FAILED("open_failed"),
    HTTP_401("http_401"), HTTP_403("http_403"), HTTP_404("http_404"), HTTP_407("http_407"), HTTP_410("http_410"),
    HTTP_429("http_429"), HTTP_456("http_456"), HTTP_511("http_511"), HTTP_4XX_OTHER("http_4xx_other"),
    HTTP_5XX("http_5xx"), UNKNOWN("unknown");

    companion object {
        private val named = setOf(401, 403, 404, 407, 410, 429, 456, 511)

        fun of(httpStatus: Int?, failureName: String?): FailReason {
            if (httpStatus != null) {
                return when {
                    httpStatus in named -> valueOf("HTTP_$httpStatus")
                    httpStatus in 400..499 -> HTTP_4XX_OTHER
                    httpStatus in 500..599 -> HTTP_5XX
                    else -> UNKNOWN
                }
            }
            val n = failureName?.uppercase() ?: return UNKNOWN
            return when {
                "TIMEOUT" in n || "TIMED_OUT" in n -> TIMEOUT
                "DECODER" in n || "DECODING" in n || "AUDIO_TRACK" in n -> DECODER
                "PARSING" in n || "DEMUX" in n || "UNKNOWN_FORMAT" in n || "UNRECOGNIZED" in n ||
                    "CONTAINER" in n || "UNSUPPORTED" in n -> UNSUPPORTED
                "FILE_NOT_FOUND" in n || "NOT_FOUND" in n -> SOURCE_NOT_FOUND
                "LOADING_FAILED" in n -> OPEN_FAILED
                "NETWORK" in n || "CONNECTION" in n || "ERROR_CODE_IO" in n || "UNREACHABLE" in n -> NETWORK
                else -> UNKNOWN
            }
        }
    }
}

/** What a VOD start of 8 s or more spent its time on (12-23: 15% of TV movie starts, with no way to tell why). */
enum class SlowStartCause(val wire: String) {
    /** The server sent the whole file although a part was asked for, so everything before that part was downloaded. */
    RANGE_IGNORED("range_ignored"),
    /** At least one request failed and was asked again. */
    RETRIES("retries"),
    /** Mostly waiting for the server's answer to each request. */
    SERVER_WAIT("server_wait"),
    /** Mostly waiting for the bytes to arrive. */
    SLOW_DOWNLOAD("slow_download"),
    /** The network was not the larger part: link lookup, decoder, device. */
    APP("app"),
}

object PlaybackTelemetryKeys {
    const val MULTIVIEW_TILES_MIN = 1
    const val MULTIVIEW_TILES_MAX = 9

    fun ttff(kind: PlayKind, engine: PlayEngine, bucket: String) = "ttff:${kind.wire}:${engine.wire}:$bucket"
    fun fallback(from: PlayEngine, to: PlayEngine, trigger: FallbackTrigger) = "fallback:${from.wire}:${to.wire}:${trigger.wire}"
    fun stall(kind: PlayKind, outcome: StallOutcome) = "stall:${kind.wire}:${outcome.wire}"
    fun stallMs(kind: PlayKind, bucket: String) = "stall_ms:${kind.wire}:$bucket"
    fun teardown(engine: PlayEngine, outcome: TeardownOutcome) = "teardown:${engine.wire}:${outcome.wire}"
    fun fail(kind: PlayKind, engine: PlayEngine, reason: FailReason) = "fail:${kind.wire}:${engine.wire}:${reason.wire}"
    fun slowStart(cause: SlowStartCause) = "slow_start:vod:${cause.wire}"
    fun multiview(event: MultiviewEvent) = "multiview:${event.wire}"
    fun multiviewTilesMax(tiles: Int) =
        "multiview_tiles_max:${tiles.coerceIn(MULTIVIEW_TILES_MIN, MULTIVIEW_TILES_MAX)}"

    /**
     * Maps a failure name to a fallback trigger. Accepts the clean pipeline's `FailureCode` names, Media3's
     * `ERROR_CODE_*` names and libmpv's `MPV_ERROR_*` names. Only the enum comes out; the input is never kept.
     */
    fun triggerForFailureName(name: String?): FallbackTrigger {
        val n = name?.uppercase() ?: return FallbackTrigger.OTHER
        return when {
            "WATCHDOG" in n -> FallbackTrigger.WATCHDOG
            "MANIFEST" in n -> FallbackTrigger.MANIFEST_INVALID
            "DEMUX" in n || "PARSING_CONTAINER" in n || "CONTAINER_MALFORMED" in n || "UNKNOWN_FORMAT" in n ->
                FallbackTrigger.DEMUX_FAILED
            "RENDERER" in n || "SURFACE" in n -> FallbackTrigger.RENDERER_FAILED
            "DECODER" in n || "DECODING" in n || "DECODE" in n -> FallbackTrigger.DECODER_FAILED
            "TIMEOUT" in n || "NO_PROGRESS" in n -> FallbackTrigger.TIMEOUT
            "NETWORK" in n || "ERROR_CODE_IO" in n || "HTTP" in n || "TLS" in n || "UNREACHABLE" in n ||
                "AUTHORIZATION" in n || "CONNECTION" in n || "NOT_FOUND" in n -> FallbackTrigger.NETWORK
            else -> FallbackTrigger.OTHER
        }
    }

    /** `ext_class` from a container / extension code (`m3u8`, `ts`, `mp4`, `mkv`; `unknown` or null means none). */
    fun extClass(containerCode: String?): String = when (containerCode?.lowercase()) {
        "m3u8", "hls" -> "m3u8"
        "ts" -> "ts"
        "mp4" -> "mp4"
        "mkv" -> "mkv"
        null, "", "unknown" -> "none"
        else -> "other"
    }

    /** What the first bytes of a response look like (see [bodyClass]). */
    val BODY_CLASS = setOf("mp4", "mkv", "ts", "hls", "xml", "html", "json", "text", "binary", "empty")

    private val MP4_BOXES = setOf("ftyp", "moov", "mdat", "free", "skip", "wide", "styp", "moof")

    /**
     * The first bytes of a response reduced to a class: a video container by its magic bytes, or the shape of a text
     * answer (an HTML error page, a JSON refusal, a playlist). 12-13: an Xtream "movie" that was an HTML page failed
     * as "unsupported", and only this tells it apart from a file the engine could not read. The bytes are never kept.
     * Twin of NuvioMobile's PlaybackFailureProps.bodyClass.
     */
    fun bodyClass(head: ByteArray): String {
        if (head.isEmpty()) return "empty"
        if (head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()) {
            return "mkv"
        }
        if (head.size >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) in MP4_BOXES) return "mp4"
        if (head[0] == 0x47.toByte()) return "ts"
        val text = String(head, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n').lowercase()
        return when {
            text.isEmpty() -> "empty"
            text.startsWith("#extm3u") -> "hls"
            text.startsWith("<?xml") || text.startsWith("<mpd") -> "xml"
            text.startsWith("<") -> "html"
            text.startsWith("{") || text.startsWith("[") -> "json"
            head.all { it in 0x20..0x7E || it == 0x09.toByte() || it == 0x0A.toByte() || it == 0x0D.toByte() } -> "text"
            else -> "binary"
        }
    }

    /** `content_type_class` from a response Content-Type header value; null when there is none. */
    fun contentTypeClass(mime: String?): String? {
        val m = mime?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            "mpegurl" in m -> "hls"
            "mp2t" in m -> "mp2t"
            "octet-stream" in m -> "octet"
            "html" in m -> "html"
            m.startsWith("text/") -> "text"
            m.startsWith("video/") -> "video"
            else -> "other"
        }
    }

    /** The wire name of a clean-pipeline source type for `source_type` (`xtream`, `stalker`, `m3u`). */
    fun sourceType(name: String?): String? = when (name?.lowercase()) {
        "xtream" -> "xtream"
        "stalker" -> "stalker"
        "m3u" -> "m3u"
        "file" -> "file"
        "addon" -> "addon"
        "media_server", "mediaserver" -> "media_server"
        else -> null
    }
}
