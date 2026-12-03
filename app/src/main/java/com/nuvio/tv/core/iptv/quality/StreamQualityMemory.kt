package com.nuvio.tv.core.iptv.quality

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Where a stored quality came from: the player (measured) or a Recheck of the HLS master playlist (declared). */
enum class StreamQualitySource { PLAYED, CHECKED }

/** One remembered channel quality, as persisted. Short field names: this list can hold a thousand rows. */
@Serializable
data class StoredStreamQuality(
    /** The channel's content id. */
    val id: String,
    /** [StreamResolutionClass.name]; an unknown name (a newer build wrote it) reads as "nothing learned". */
    val res: String,
    val fps: Int? = null,
    /** When it was observed (epoch ms). */
    val at: Long,
    /** [StreamQualitySource.name]. */
    val src: String = StreamQualitySource.PLAYED.name,
) {
    fun quality(): StreamQuality? {
        val cls = StreamResolutionClass.entries.firstOrNull { it.name == res } ?: return null
        return StreamQuality(cls, fps?.takeIf { it == 50 || it == 60 })
    }
}

/**
 * How long a learned quality is shown, when it is rewritten, and how many are kept. Pure, so the
 * "don't write on every tune" and "don't grow forever" rules are tested without storage.
 */
object StreamQualityCachePolicy {
    /** A badge older than this is hidden: providers re-encode, and a stale "4K" misleads worse than none. */
    const val TTL_MS: Long = 30L * 24 * 60 * 60 * 1000

    /** An unchanged observation still refreshes the timestamp this often, so a channel you watch never expires. */
    const val REFRESH_AFTER_MS: Long = 7L * 24 * 60 * 60 * 1000

    /** Rows kept; the oldest go first. A few hundred watched channels is a heavy user. */
    const val MAX_ENTRIES: Int = 1_000

    fun isFresh(observedAtMs: Long, nowMs: Long): Boolean = nowMs - observedAtMs in 0 until TTL_MS

    /**
     * Whether [next] must be written over [existing]. A changed quality always writes; the same quality
     * writes only once [REFRESH_AFTER_MS] has passed — every tune re-observes the channel, and a write per
     * zap would be a disk write per channel change for no new information.
     */
    fun shouldWrite(existing: StoredStreamQuality?, next: StreamQuality, nextSource: StreamQualitySource, nowMs: Long): Boolean {
        if (existing == null) return true
        if (existing.quality() != next) return true
        if (existing.src != nextSource.name) return true
        return nowMs - existing.at >= REFRESH_AFTER_MS || nowMs < existing.at
    }

    /** Drop expired rows and keep the newest [MAX_ENTRIES]. */
    fun prune(rows: List<StoredStreamQuality>, nowMs: Long): List<StoredStreamQuality> =
        rows.filter { isFresh(it.at, nowMs) }
            .sortedByDescending { it.at }
            .take(MAX_ENTRIES)
}

/**
 * The device-local memory of each live channel's quality, exposed as a [StateFlow] the guide, the Sports
 * channel sheet read. Device-local on purpose: it is a cache of observations, never synced
 * and never reported. Loaded lazily on first read; every caller is on the main thread (the player's
 * snapshot callback, the Recheck result), so writes need no lock beyond the flow's own atomic update.
 */
class StreamQualityMemory(
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val nowMs: () -> Long,
) {
    private val rows = MutableStateFlow<Map<String, StoredStreamQuality>?>(null)
    private val visible = MutableStateFlow<Map<String, StreamQuality>>(emptyMap())

    /** contentId -> badge, fresh entries only. */
    val badges: StateFlow<Map<String, StreamQuality>>
        get() {
            ensureLoaded()
            return visible.asStateFlow()
        }

    fun qualityOf(contentId: String): StreamQuality? {
        ensureLoaded()
        return visible.value[contentId]
    }

    /** Record an observation; writes only when [StreamQualityCachePolicy.shouldWrite] says so. */
    fun record(contentId: String, quality: StreamQuality, source: StreamQualitySource) {
        if (contentId.isBlank()) return
        ensureLoaded()
        val now = nowMs()
        val current = rows.value.orEmpty()
        if (!StreamQualityCachePolicy.shouldWrite(current[contentId], quality, source, now)) return
        val next = current + (contentId to StoredStreamQuality(contentId, quality.resolution.name, quality.highFrameRate, now, source.name))
        publish(StreamQualityCachePolicy.prune(next.values.toList(), now).associateBy { it.id }, now)
        persist()
    }

    private fun ensureLoaded() {
        if (rows.value != null) return
        val now = nowMs()
        val decoded = runCatching {
            load()?.takeIf { it.isNotBlank() }?.let { json.decodeFromString(listSerializer, it) }
        }.getOrNull().orEmpty()
        publish(StreamQualityCachePolicy.prune(decoded, now).associateBy { it.id }, now)
    }

    private fun publish(next: Map<String, StoredStreamQuality>, now: Long) {
        rows.value = next
        visible.value = next.values
            .filter { StreamQualityCachePolicy.isFresh(it.at, now) }
            .mapNotNull { row -> row.quality()?.let { row.id to it } }
            .toMap()
    }

    private fun persist() {
        val snapshot = rows.value?.values?.toList() ?: return
        runCatching { save(json.encodeToString(listSerializer, snapshot)) }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
        val listSerializer = ListSerializer(StoredStreamQuality.serializer())
    }
}
