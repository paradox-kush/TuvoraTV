package com.nuvio.tv.core.iptv.quality

/**
 * F61 / S3a: a live channel's picture quality as a badge — resolution class plus a high frame rate.
 *
 * Learned, not declared: the value comes from what the player reported the last time the channel
 * played ([StreamQualityTuneLearner]) or from a user-asked Recheck of an HLS master playlist
 * ([StreamQualityRechecker]). Providers' own "FHD" / "4K" name tags are not trusted here — the
 * tracker asks to keep declared and measured quality apart, and a name tag is neither.
 *
 * Pure: a port of TuvoraMobile features/livetv/StreamQuality.kt (keep the two in step).
 */
data class StreamQuality(
    val resolution: StreamResolutionClass,
    /** 50 or 60 when the stream runs at a high frame rate; null for 25/30 fps (or unknown). */
    val highFrameRate: Int? = null,
) {
    /** `FHD`, `FHD 50`, `4K 60`. Technical shorthand, the same in every language. */
    val label: String get() = if (highFrameRate != null) "${resolution.label} $highFrameRate" else resolution.label
}

enum class StreamResolutionClass(val label: String) {
    SD("SD"),
    HD("HD"),
    FHD("FHD"),
    UHD_4K("4K"),
}

object StreamQualityClassifier {

    /**
     * The badge for a picture of [width] x [height] at [fps], or null when the size is unknown.
     *
     * The class is the HIGHER of what the width and the height each say (height alone when the width is unknown), because broadcast video
     * breaks either rule on its own: a 1920x804 scope film is FHD by width (its letterboxed height
     * says HD), and a 1440x1080 anamorphic sports feed — common on FHD channels — is FHD by height
     * (its width says HD). Width thresholds match the stream-info panel's tiers (StreamInfoFormat).
     */
    fun classify(width: Int?, height: Int?, fps: Float? = null): StreamQuality? {
        val h = height?.takeIf { it in 1..MAX_DIMENSION } ?: return null
        val w = width?.takeIf { it in 1..MAX_DIMENSION }
        // Height alone (Apple TV's lock-free decode-health read carries no width): classed by height, the
        // broadcast convention, so only a letterboxed film can read one class low.
        val landscapeW = if (w == null) 0 else maxOf(w, h)
        val landscapeH = if (w == null) h else minOf(w, h)
        val byWidth = when {
            landscapeW >= 3600 -> StreamResolutionClass.UHD_4K
            landscapeW >= 1800 -> StreamResolutionClass.FHD
            landscapeW >= 1200 -> StreamResolutionClass.HD
            else -> StreamResolutionClass.SD
        }
        val byHeight = when {
            landscapeH >= 2000 -> StreamResolutionClass.UHD_4K
            landscapeH >= 1000 -> StreamResolutionClass.FHD
            landscapeH >= 700 -> StreamResolutionClass.HD
            else -> StreamResolutionClass.SD
        }
        return StreamQuality(resolution = maxOf(byWidth, byHeight), highFrameRate = highFrameRate(fps))
    }

    /**
     * 50 or 60 for a high-frame-rate stream, else null. 59.94 reads as 60 and 49.95 as 50, which is how
     * people name them. 25/29.97/30 (and 50i reported as 25 frames) get no fps badge: the badge exists to
     * find the smooth sports feed, and a normal rate is the default nobody needs told.
     */
    fun highFrameRate(fps: Float?): Int? {
        val value = fps?.takeIf { it.isFinite() } ?: return null
        return when {
            value < 47f -> null
            value < 55f -> 50
            value < 65f -> 60
            // 100/120 fps live is vanishingly rare and more often a demuxer's field-rate guess.
            else -> null
        }
    }

    /**
     * The best variant an HLS master playlist offers — `RESOLUTION=` and `FRAME-RATE=` on its
     * `#EXT-X-STREAM-INF` lines — or null when the text is not a master playlist or no variant states a
     * resolution (then only playing the channel can tell). "Best" = most pixels, then highest rate.
     * This is the DECLARED ladder top: a player on a slow link may sit lower, which is why a played
     * observation overwrites it the next time the channel plays.
     */
    fun fromHlsMaster(text: String): StreamQuality? {
        var best: Triple<Int, Int, Float?>? = null
        text.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith(STREAM_INF, ignoreCase = true) }
            .forEach { line ->
                val attrs = parseAttributes(line.substring(STREAM_INF.length))
                val (w, h) = attrs["RESOLUTION"]?.let(::parseResolution) ?: return@forEach
                val fps = attrs["FRAME-RATE"]?.toFloatOrNull()
                val current = best
                if (current == null ||
                    w.toLong() * h > current.first.toLong() * current.second ||
                    (w.toLong() * h == current.first.toLong() * current.second && (fps ?: 0f) > (current.third ?: 0f))
                ) {
                    best = Triple(w, h, fps)
                }
            }
        return best?.let { (w, h, fps) -> classify(w, h, fps) }
    }

    /** `KEY=value,KEY="quoted, with commas"` — the HLS attribute-list grammar (RFC 8216 §4.2). */
    internal fun parseAttributes(list: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var i = 0
        while (i < list.length) {
            val eq = list.indexOf('=', i)
            if (eq < 0) break
            val key = list.substring(i, eq).trim().uppercase()
            var j = eq + 1
            val value: String
            if (j < list.length && list[j] == '"') {
                val close = list.indexOf('"', j + 1)
                if (close < 0) {
                    value = list.substring(j + 1)
                    j = list.length
                } else {
                    value = list.substring(j + 1, close)
                    j = close + 1
                }
            } else {
                val comma = list.indexOf(',', j).let { if (it < 0) list.length else it }
                value = list.substring(j, comma).trim()
                j = comma
            }
            if (key.isNotEmpty()) out[key] = value
            val next = list.indexOf(',', j)
            i = if (next < 0) list.length else next + 1
        }
        return out
    }

    private fun parseResolution(raw: String): Pair<Int, Int>? {
        val parts = raw.trim().split('x', 'X')
        if (parts.size != 2) return null
        val w = parts[0].trim().toIntOrNull() ?: return null
        val h = parts[1].trim().toIntOrNull() ?: return null
        return (w to h).takeIf { w > 0 && h > 0 }
    }

    private const val STREAM_INF = "#EXT-X-STREAM-INF:"
    private const val MAX_DIMENSION = 16_384
}
