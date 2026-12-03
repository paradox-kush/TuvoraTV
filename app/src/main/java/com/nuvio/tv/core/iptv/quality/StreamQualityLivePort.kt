package com.nuvio.tv.core.iptv.quality

import com.nuvio.tv.playback.live.LiveStreamQualityPort
import javax.inject.Inject

/**
 * F61: the badge store behind [LiveStreamQualityPort] — each session owns a [StreamQualityTuneLearner], so the
 * player samples the engine only after the first frame settles, at most a few times per tune, and records once.
 */
class StreamQualityLivePort @Inject constructor(
    private val store: StreamQualityBadgeStore,
) : LiveStreamQualityPort {
    override fun session(): LiveStreamQualityPort.Session {
        val learner = StreamQualityTuneLearner()
        return LiveStreamQualityPort.Session { contentId, started, width, height, fps, nowMs ->
            learner.onSnapshot(contentId, started, nowMs) { StreamQualityClassifier.classify(width, height, fps) }
                ?.let { quality -> runCatching { store.recordPlayed(contentId, quality) } }
        }
    }
}
