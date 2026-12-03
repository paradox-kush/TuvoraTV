package com.nuvio.tv.playback.host

import com.nuvio.tv.core.picture.AspectMode
import com.nuvio.tv.core.picture.VideoZoom
import com.nuvio.tv.BuildConfig
import android.app.Activity
import android.content.Context
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import com.nuvio.tv.playback.android.AndroidPlaybackLifecyclePort
import com.nuvio.tv.playback.android.output.AndroidPlaybackOutputController
import com.nuvio.tv.playback.core.PlaybackProfileId
import com.nuvio.tv.playback.core.PlaybackSnapshot
import com.nuvio.tv.playback.core.PlaybackTrackId
import com.nuvio.tv.playback.core.ProviderPlaybackSelection
import com.nuvio.tv.playback.core.SessionProfile
import com.nuvio.tv.playback.core.SurfaceMode
import com.nuvio.tv.playback.core.TileHostConfig
import com.nuvio.tv.playback.wiring.NoopPlaybackOutputController
import com.nuvio.tv.playback.wiring.TileHostComposition
import com.nuvio.tv.playback.core.VideoDimensions
import com.nuvio.tv.playback.mediasession.CleanMediaSessionMetadata
import com.nuvio.tv.playback.wiring.ProductionPlaybackSessionFactory
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** Engine-neutral command facade shared by Android clean live surfaces. */
internal interface CleanLiveHost {
    val snapshot: StateFlow<PlaybackSnapshot>

    suspend fun tune(
        selection: ProviderPlaybackSelection,
        profile: SessionProfile,
        metadata: CleanMediaSessionMetadata,
    ): Long

    suspend fun zap(
        selection: ProviderPlaybackSelection,
        profile: SessionProfile,
        metadata: CleanMediaSessionMetadata,
    ): Long

    suspend fun pause()
    suspend fun resume()
    suspend fun retry()

    // Live pause / rewind. Defaults keep every other implementer (guide host, test fakes) unaffected.
    suspend fun seekTo(positionMs: Long) {}
    suspend fun tuneLocalBuffer(playlistUri: String, metadata: CleanMediaSessionMetadata): Long = 0L
    suspend fun tuneCatchUp(
        selection: ProviderPlaybackSelection,
        profile: SessionProfile,
        metadata: CleanMediaSessionMetadata,
    ): Long = 0L
    suspend fun setLiveCacheBudget(maxBytes: Long, maxBackBytes: Long, cacheSecs: Long) {}

    /** Muted game preview: audio off, decoder idle where the engine allows it. */
    suspend fun setAudioEnabled(enabled: Boolean) {}

    /** F28: live track choices, the same session commands VOD uses. */
    suspend fun selectAudioTrack(trackId: PlaybackTrackId)
    suspend fun selectSubtitleTrack(trackId: PlaybackTrackId)
    suspend fun disableSubtitles()

    /** F28: the viewer's aspect mode and manual zoom (lane F's picture model). */
    suspend fun applyPicture(mode: AspectMode, zoom: VideoZoom)

    /** B268: the channel on screen's extra audio delay (its sound timing), applied to the running session in place. */
    suspend fun setAudioDelayOffsetMs(offsetMs: Int) {}

    /** F58: playback speed, offered only while time-shifted (LiveSpeedPolicy); 1x everywhere else. */
    suspend fun setPlaybackRate(rate: Float) {}
    suspend fun changeProfile(profile: SessionProfile)
    suspend fun stop()
    suspend fun release()
}

/** Android ownership required to build one clean live host without exposing an engine API. */
internal class AndroidCleanLiveHostInput(
    val context: Context,
    val preferenceProfileId: PlaybackProfileId,
    val parentScope: CoroutineScope,
    val activity: Activity,
    val lifecycle: Lifecycle,
    val surfaceOwner: FrameLayout,
    val previewViewport: VideoDimensions? = null,
    /** Multiview tile mode (see [TileHostConfig]); null = the single full-screen / guide host. */
    val tile: TileHostConfig? = null,
) {
    override fun toString(): String =
        "AndroidCleanLiveHostInput(profileBound=true, surfaceOwnerBound=true, " +
            "previewViewportKnown=${previewViewport != null}, tile=${tile != null})"
}

internal fun interface CleanLiveHostFactory {
    suspend fun create(input: AndroidCleanLiveHostInput): CleanLiveHost
}

/** Production Android composition shared by fullscreen now and the clean guide host later. */
internal class AndroidCleanLiveHostFactory @Inject constructor(
    private val sessionFactory: ProductionPlaybackSessionFactory,
    /** UX345: the viewer's Retry clears the provider's panel breaker before the re-mint. */
    private val userRetry: com.nuvio.tv.playback.core.ProviderUserRetryPort,
    /** B268: the saved per-channel sound timing (+ the debug fake) every live tune starts with. */
    private val audioOffsets: com.nuvio.tv.data.local.LiveSoundTimingPreferences,
) : CleanLiveHostFactory {
    override suspend fun create(input: AndroidCleanLiveHostInput): CleanLiveHost {
        val tilePlan = TileHostComposition.plan(input.tile)
        val surfaces = withContext(Dispatchers.Main.immediate) {
            CleanLiveSurfaceCoordinator(
                owner = input.surfaceOwner,
                callbackScope = input.parentScope,
                // A tile can only be Media3: no mpv surface is ever offered to it.
                constructibleModes = tilePlan.surfaceModes ?: PRODUCTION_CONSTRUCTIBLE_SURFACE_MODES,
                secureMedia3SurfaceViewSupported = true,
                // A tile's ExoPlayer lives on its own application thread (B271); PlayerView would call it from Main.
                media3PlayerViewEnabled = input.tile == null && BuildConfig.IS_DEBUG_BUILD && BuildConfig.LIVE_PLAYER_VIEW_PROTOTYPE,
            )
        }
        val host = CleanLivePlaybackHost.create(
            context = input.context,
            preferenceProfileId = input.preferenceProfileId,
            parentScope = input.parentScope,
            sessionFactory = sessionFactory,
            surfaces = surfaces,
            outputController = if (tilePlan.switchesDisplayMode) {
                AndroidPlaybackOutputController(input.activity)
            } else {
                NoopPlaybackOutputController
            },
            lifecycle = AndroidPlaybackLifecyclePort(input.lifecycle),
            previewViewport = input.previewViewport,
            userRetry = userRetry,
            tile = input.tile,
            audioOffsets = audioOffsets,
        )
        return AndroidCleanLiveHost(host)
    }

    private companion object {
        val PRODUCTION_CONSTRUCTIBLE_SURFACE_MODES = setOf(
            SurfaceMode.SURFACE_VIEW,
            SurfaceMode.TEXTURE_VIEW,
            SurfaceMode.NATIVE_EMBED,
            SurfaceMode.GPU_RENDER,
        )
    }
}

private class AndroidCleanLiveHost(
    private val host: CleanLivePlaybackHost,
) : CleanLiveHost {
    override val snapshot: StateFlow<PlaybackSnapshot> = host.snapshot

    override suspend fun tune(
        selection: ProviderPlaybackSelection,
        profile: SessionProfile,
        metadata: CleanMediaSessionMetadata,
    ): Long = host.tune(selection, profile, metadata)

    override suspend fun zap(
        selection: ProviderPlaybackSelection,
        profile: SessionProfile,
        metadata: CleanMediaSessionMetadata,
    ): Long = host.zap(selection, profile, metadata)

    override suspend fun pause() = host.pause()
    override suspend fun resume() = host.resume()
    override suspend fun retry() = host.retry()
    override suspend fun seekTo(positionMs: Long) = host.seekTo(positionMs)
    override suspend fun tuneLocalBuffer(playlistUri: String, metadata: CleanMediaSessionMetadata): Long =
        host.tuneLocalBuffer(playlistUri, metadata)
    override suspend fun tuneCatchUp(
        selection: ProviderPlaybackSelection,
        profile: SessionProfile,
        metadata: CleanMediaSessionMetadata,
    ): Long = host.tuneCatchUp(selection, profile, metadata)
    override suspend fun setLiveCacheBudget(maxBytes: Long, maxBackBytes: Long, cacheSecs: Long) =
        host.setLiveCacheBudget(maxBytes, maxBackBytes, cacheSecs)
    override suspend fun setAudioEnabled(enabled: Boolean) = host.setAudioEnabled(enabled)
    override suspend fun selectAudioTrack(trackId: PlaybackTrackId) = host.selectAudioTrack(trackId)
    override suspend fun selectSubtitleTrack(trackId: PlaybackTrackId) = host.selectSubtitleTrack(trackId)
    override suspend fun disableSubtitles() = host.disableSubtitles()
    override suspend fun applyPicture(mode: AspectMode, zoom: VideoZoom) = host.applyPicture(mode, zoom)
    override suspend fun setAudioDelayOffsetMs(offsetMs: Int) = host.setAudioDelayOffsetMs(offsetMs)
    override suspend fun setPlaybackRate(rate: Float) = host.setPlaybackRate(rate)
    override suspend fun changeProfile(profile: SessionProfile) = host.changeProfile(profile)
    override suspend fun stop() = host.stop()
    override suspend fun release() = host.release()
}
