package com.nuvio.tv.core.sound

/**
 * B268 prototype: what the app remembers about one live channel's sound timing. Positive
 * [delayMs] = the sound plays later (the same sign as mpv `audio-delay`).
 */
data class LiveSoundRecord(
    /** The viewer's per-channel delay in ms; 0 = none (the key is removed from storage). */
    val delayMs: Int = 0,
    /** The viewer changed the value or pressed Done: the notice never shows again. */
    val decided: Boolean = false,
    /** Times the notice was dismissed without deciding (0 to [LiveSoundTimingPolicy.MAX_DISMISSALS]). */
    val noticeDismissals: Int = 0,
    /** The value was set while the channel was reported as repaired. */
    val setWhileRepaired: Boolean = false,
    /** The one-time "this channel looks fixed" notice was already shown. */
    val fixedNoticeShown: Boolean = false,
)

/**
 * Where the live player gets and keeps a channel's sound timing. Neutral, so the guide's playback
 * owner, the clean live player and the host can depend on it without the data layer.
 */
interface LiveSoundTimingPort {
    suspend fun load(channelId: String): LiveSoundRecord
    suspend fun save(channelId: String, record: LiveSoundRecord)

    companion object {
        /** No memory (tests, previews): every channel starts at 0 and nothing is kept. */
        val Unremembered: LiveSoundTimingPort = object : LiveSoundTimingPort {
            override suspend fun load(channelId: String): LiveSoundRecord = LiveSoundRecord()
            override suspend fun save(channelId: String, record: LiveSoundRecord) = Unit
        }
    }
}

/**
 * The delay the engine must carry for a channel from its FIRST tune: the debug fake (if any) plus
 * the viewer's saved channel delay, clamped. Asked by the playback host on every live tune / zap.
 */
fun interface LiveAudioOffsetSource {
    suspend fun offsetMs(channelId: String): Int

    companion object {
        val None = LiveAudioOffsetSource { 0 }
    }
}

/** Channels whose notice already showed in this app session (process lifetime), shared by all hosts. */
internal object LiveSoundTimingSession {
    val shown: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
}
