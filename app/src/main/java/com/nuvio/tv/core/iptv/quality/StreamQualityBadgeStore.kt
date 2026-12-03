package com.nuvio.tv.core.iptv.quality

import android.content.Context
import androidx.core.content.edit
import com.nuvio.tv.core.iptv.XtreamItemRegistry
import com.nuvio.tv.core.iptv.content.IptvContentDb
import com.nuvio.tv.data.local.XtreamAccountStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * F61 / S3a: the device-local memory of each live channel's quality badge, plus the user's "Recheck quality".
 *
 * SharedPreferences (like [com.nuvio.tv.core.iptv.CatchUpWinnerPrefs]) because it is read synchronously while the
 * guide composes, and it is device-local knowledge about streams — never synced, never reported. Lazy: nothing is
 * read until the guide first asks, so it adds nothing to app start. Every access is synchronised: the playback
 * view model records on Main, a Recheck records from IO.
 */
@Singleton
class StreamQualityBadgeStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val contentDb: IptvContentDb,
    private val accountStore: XtreamAccountStore,
    @Named("m3uIngest") private val http: OkHttpClient,
) {
    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val lock = Any()
    private val ledger = StreamQualityProbeLedger()

    private val memory by lazy {
        StreamQualityMemory(
            load = { prefs.getString(KEY, null) },
            save = { json -> prefs.edit { putString(KEY, json) } },
            nowMs = { System.currentTimeMillis() },
        )
    }

    /** contentId -> badge, fresh entries only. */
    val badges: StateFlow<Map<String, StreamQuality>> get() = synchronized(lock) { memory.badges }

    fun qualityOf(contentId: String): StreamQuality? = synchronized(lock) { memory.qualityOf(contentId) }

    /** A played observation, from the live playback view model's [StreamQualityTuneLearner]. */
    fun recordPlayed(contentId: String, quality: StreamQuality) = synchronized(lock) {
        memory.record(contentId, quality, StreamQualitySource.PLAYED)
    }

    sealed interface RecheckOutcome {
        data class Updated(val quality: StreamQuality) : RecheckOutcome
        data class OnNextPlay(val refusal: StreamQualityProbePolicy.Refusal) : RecheckOutcome
        data object Unknown : RecheckOutcome
    }

    /**
     * The user's Recheck for one channel. Never throws; bounded by the call timeout ([RECHECK_DEADLINE_MS]) and the
     * byte cap, and the outcome is terminal (a notice, no spinner). Stalker, Xtream, non-HLS and panel-shaped URLs
     * are never contacted ([StreamQualityProbePolicy]).
     */
    suspend fun recheck(contentId: String, playingContentId: String?): RecheckOutcome {
        val parsed = XtreamItemRegistry.parseId(contentId) ?: return RecheckOutcome.Unknown
        val streamId = parsed.streamId.toIntOrNull() ?: return RecheckOutcome.Unknown
        val account = runCatching { accountStore.accounts.first() }.getOrNull()
            ?.firstOrNull { it.id == parsed.accountId } ?: return RecheckOutcome.Unknown
        val now = System.currentTimeMillis()
        synchronized(lock) {
            StreamQualityProbePolicy.beforeResolve(
                sourceType = account.sourceType,
                isPlayingNow = playingContentId != null && playingContentId == contentId,
                lastChannelProbeAtMs = ledger.lastProbeAt(contentId),
                recentProbesAtMs = ledger.recent(now),
                nowMs = now,
            )
        }?.let { return it.toOutcome() }
        // M3U only from here: the stored line is local (no mint, no redirect probe).
        val url = runCatching { contentDb.channelUrl(account.id, streamId) }.getOrNull() ?: return RecheckOutcome.Unknown
        val decision = StreamQualityProbePolicy.forUrl(url, singleUseLink = false)
        if (decision is StreamQualityProbePolicy.Decision.LearnOnPlay) return decision.toOutcome()
        synchronized(lock) { ledger.note(contentId, now) }

        val text = try {
            withContext(Dispatchers.IO) { readPrefix(url) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        val quality = text?.let(StreamQualityClassifier::fromHlsMaster) ?: return RecheckOutcome.Unknown
        synchronized(lock) { memory.record(contentId, quality, StreamQualitySource.CHECKED) }
        return RecheckOutcome.Updated(quality)
    }

    private fun readPrefix(url: String): String? {
        val call = http.newCall(Request.Builder().url(url).get().build())
        call.timeout().timeout(RECHECK_DEADLINE_MS, TimeUnit.MILLISECONDS)
        call.execute().use { response ->
            if (!response.isSuccessful) return null
            val source = response.body.source()
            source.request(StreamQualityProbePolicy.MAX_MANIFEST_BYTES.toLong())
            val available = minOf(source.buffer.size, StreamQualityProbePolicy.MAX_MANIFEST_BYTES.toLong())
            return source.buffer.readUtf8(available)
        }
    }

    private fun StreamQualityProbePolicy.Decision.toOutcome(): RecheckOutcome = when (this) {
        is StreamQualityProbePolicy.Decision.LearnOnPlay -> RecheckOutcome.OnNextPlay(refusal)
        StreamQualityProbePolicy.Decision.Probe -> RecheckOutcome.Unknown
    }

    companion object {
        private const val PREFS = "live_stream_quality"
        private const val KEY = "badges"
        const val RECHECK_DEADLINE_MS = 15_000L

        /** The viewer-facing sentence for an outcome (same words as the phone's strings_stream_quality.xml). Pure. */
        fun recheckMessage(outcome: RecheckOutcome, channelName: String): String = when (outcome) {
            is RecheckOutcome.Updated -> "$channelName now shows ${outcome.quality.label}"
            RecheckOutcome.Unknown -> "Couldn't read $channelName's quality. Play the channel to measure it."
            is RecheckOutcome.OnNextPlay -> when (outcome.refusal) {
                StreamQualityProbePolicy.Refusal.PLAYING_NOW -> "$channelName is playing: its quality is being measured now."
                StreamQualityProbePolicy.Refusal.TOO_SOON -> "$channelName was checked moments ago. Try again in a few minutes."
                else -> "$channelName will show its quality next time it plays. This provider can't be checked without opening the stream."
            }
        }
    }
}
