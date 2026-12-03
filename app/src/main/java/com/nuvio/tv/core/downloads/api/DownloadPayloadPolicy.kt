package com.nuvio.tv.core.downloads.api

/**
 * Is the answer the video, and is a finished body complete? Pure. This is the guard that stops a
 * spent single-use link, an expired debrid link or an HLS playlist from being saved as a "movie".
 */
object DownloadPayloadPolicy {
    /** Bytes to look at before writing anything. */
    const val PEEK_BYTES = 64

    /** A body with no declared length that ends below this is an error page, not a film or an episode. */
    const val MIN_PLAUSIBLE_BYTES = 1L * 1024 * 1024

    enum class Kind { MEDIA, HLS_PLAYLIST, DASH_MANIFEST, PAGE }

    fun classify(contentType: String?, firstBytes: ByteArray): Kind {
        val type = contentType?.lowercase()?.substringBefore(';')?.trim().orEmpty()
        when {
            "mpegurl" in type -> return Kind.HLS_PLAYLIST
            type == "application/dash+xml" -> return Kind.DASH_MANIFEST
            type.startsWith("text/") || type == "application/json" || type == "application/xml" ||
                type == "application/xhtml+xml" -> return sniffText(firstBytes) ?: Kind.PAGE
        }
        return sniffText(firstBytes) ?: Kind.MEDIA
    }

    /** Recognises text bodies by their first bytes (UTF-8 BOM and leading blanks tolerated). */
    private fun sniffText(bytes: ByteArray): Kind? {
        var i = 0
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) i = 3
        while (i < bytes.size && bytes[i].toInt().toChar().let { it == ' ' || it == '\n' || it == '\r' || it == '\t' }) i++
        val head = String(bytes, i, bytes.size - i, Charsets.ISO_8859_1).lowercase()
        return when {
            head.startsWith("#extm3u") -> Kind.HLS_PLAYLIST
            head.startsWith("<mpd") || (head.startsWith("<?xml") && "<mpd" in head) -> Kind.DASH_MANIFEST
            head.startsWith("<!doctype") || head.startsWith("<html") || head.startsWith("<?xml") ||
                head.startsWith("{") || head.startsWith("[") -> Kind.PAGE
            else -> null
        }
    }

    sealed interface Verdict {
        data object Complete : Verdict
        data object ShortRead : Verdict

        /** No declared length and too small: an error answer, not the video. */
        data object TooSmall : Verdict
    }

    /** What counts as complete: exactly the declared length; with no declared length, a plausible size. */
    fun verdict(writtenBytes: Long, declaredTotal: Long?): Verdict = when {
        declaredTotal != null && declaredTotal > 0 -> if (writtenBytes == declaredTotal) Verdict.Complete else Verdict.ShortRead
        writtenBytes >= MIN_PLAUSIBLE_BYTES -> Verdict.Complete
        else -> Verdict.TooSmall
    }
}
