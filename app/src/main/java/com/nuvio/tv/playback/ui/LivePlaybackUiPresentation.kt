package com.nuvio.tv.playback.ui

import com.nuvio.tv.playback.core.FailureCode
import com.nuvio.tv.playback.core.PlaybackSnapshot
import com.nuvio.tv.playback.core.PlaybackState
import com.nuvio.tv.playback.core.PreviewAvailability
import com.nuvio.tv.playback.core.PreviewUnavailableReason
import com.nuvio.tv.playback.core.SessionProfile
import com.nuvio.tv.playback.core.StreamAvailability
import com.nuvio.tv.playback.core.StreamUnavailableReason

/** Stable, localizable bottom-of-player status codes. No user/provider text crosses this contract. */
enum class LivePlaybackUiStatusCode {
    RESOLVING,
    STARTING,
    BUFFERING,
    RECOVERING,
    HANDING_OFF,
    RECONNECTING,
    PAUSED,
    RELEASING,
    STOPPED,
}

/** Stable error code families; every payload is an engine-neutral enum from the clean core. */
sealed interface LivePlaybackUiErrorCode {
    data class PreviewUnavailable(val reasonCode: PreviewUnavailableReason) : LivePlaybackUiErrorCode
    data class StreamUnavailable(val reasonCode: StreamUnavailableReason) : LivePlaybackUiErrorCode
    data class PlaybackFailed(
        val reasonCode: FailureCode,
        /** B259: a minted link whose stream server sent nothing ([ProviderNoVideoPolicy]). */
        val providerSentNoVideo: Boolean = false,
        /** The panel's own "max connections" answer (HTTP 458 / 509); 429 keeps the generic copy. */
        val accountConnectionLimit: Boolean = false,
        /** The provider's server answered 5xx: its problem, not the viewer's connection. */
        val providerServerError: Boolean = false,
    ) : LivePlaybackUiErrorCode
}

/**
 * Compact, secret-free presentation state for the future guide/fullscreen live host.
 *
 * Text and icons are intentionally absent: the Compose host localizes these stable codes. Preview
 * and stream availability remain separate because a guide render failure does not prove that the
 * provider stream is unavailable in fullscreen.
 */
data class LivePlaybackUiState(
    val spinnerVisible: Boolean,
    val bottomStatusCode: LivePlaybackUiStatusCode?,
    val bottomErrorCode: LivePlaybackUiErrorCode?,
    val controlsEnabled: Boolean,
    val openFullscreenEnabled: Boolean,
    val playWhenReady: Boolean,
    val isPlaying: Boolean,
    val isPaused: Boolean,
    val previewAvailability: PreviewAvailability,
    val streamAvailability: StreamAvailability,
    /** Set only while [bottomStatusCode] is RECONNECTING: "attempt N of M" and why. */
    val reconnect: LiveReconnectStatus? = null,
)

/** Pure projection only. Recovery, retry, engine selection, and provider resolution stay upstream. */
object LivePlaybackUiPresenter {
    fun present(snapshot: PlaybackSnapshot): LivePlaybackUiState {
        val terminalStream = snapshot.streamAvailability as? StreamAvailability.TerminallyUnavailable
        val recoveryInProgress = snapshot.state in RECOVERY_STATES
        val error = when {
            terminalStream != null -> LivePlaybackUiErrorCode.StreamUnavailable(terminalStream.reason)
            recoveryInProgress -> null
            snapshot.profile == SessionProfile.GUIDE &&
                snapshot.previewAvailability is PreviewAvailability.Unavailable ->
                LivePlaybackUiErrorCode.PreviewUnavailable(snapshot.previewAvailability.reason)
            snapshot.state == PlaybackState.FAILED ->
                LivePlaybackUiErrorCode.PlaybackFailed(
                    snapshot.failure?.code ?: FailureCode.UNKNOWN,
                    providerSentNoVideo = ProviderNoVideoPolicy.applies(snapshot),
                    accountConnectionLimit = snapshot.failure?.code == FailureCode.PROVIDER_CONNECTION_LIMIT &&
                        snapshot.failure.httpStatus in ACCOUNT_CONNECTION_LIMIT_STATUSES,
                    providerServerError = snapshot.failure?.code in SERVER_ERROR_CODES &&
                        snapshot.failure?.httpStatus in 500..599,
                )
            else -> null
        }
        val active = snapshot.state in CONTROL_STATES && terminalStream == null
        val status = if (error != null) null else snapshot.bottomStatusCode()
        return LivePlaybackUiState(
            spinnerVisible = error == null && snapshot.shouldShowSpinner(),
            bottomStatusCode = status,
            bottomErrorCode = error,
            controlsEnabled = active,
            // B306: promoting a FAILED session restarts nothing; with a playback failure the guide's OK
            // is Retry. A guide-only preview restriction still opens fullscreen, where it may play.
            openFullscreenEnabled = snapshot.canOpenFullscreen(terminalStream) &&
                error !is LivePlaybackUiErrorCode.PlaybackFailed,
            playWhenReady = snapshot.playWhenReady,
            isPlaying = snapshot.isPlaying,
            isPaused = active && !snapshot.playWhenReady,
            previewAvailability = snapshot.previewAvailability,
            streamAvailability = snapshot.streamAvailability,
            reconnect = if (status == LivePlaybackUiStatusCode.RECONNECTING) snapshot.reconnectStatus() else null,
        )
    }

    private fun PlaybackSnapshot.reconnectStatus(): LiveReconnectStatus {
        val progress = liveReconnect
        return LiveReconnectStatus(
            attempt = progress?.attempt,
            maxAttempts = progress?.maxAttempts,
            reason = LiveReconnectReasonPolicy.reason(progress?.cause ?: failure),
        )
    }

    private fun PlaybackSnapshot.canOpenFullscreen(
        terminalStream: StreamAvailability.TerminallyUnavailable?,
    ): Boolean =
        profile == SessionProfile.GUIDE &&
            requestSummary != null &&
            terminalStream == null &&
            state !in FULLSCREEN_ACTION_DISABLED_STATES

    private fun PlaybackSnapshot.shouldShowSpinner(): Boolean = when (state) {
        PlaybackState.RESOLVING,
        PlaybackState.SELECTING_GRAPH,
        PlaybackState.ATTACHING_SURFACE,
        PlaybackState.STARTING_PRIMARY,
        PlaybackState.RECOVERING_IN_PLACE,
        PlaybackState.HANDING_OFF_ONCE,
        PlaybackState.LIVE_RECONNECTING,
        -> true

        PlaybackState.DEGRADED,
        PlaybackState.PLAYING,
        -> isBuffering || (livePictureStalled && playWhenReady)

        PlaybackState.IDLE,
        PlaybackState.RELEASING,
        PlaybackState.STOPPED,
        PlaybackState.FAILED,
        -> false
    }

    private fun PlaybackSnapshot.bottomStatusCode(): LivePlaybackUiStatusCode? = when (state) {
        PlaybackState.RESOLVING -> LivePlaybackUiStatusCode.RESOLVING
        PlaybackState.SELECTING_GRAPH,
        PlaybackState.ATTACHING_SURFACE,
        PlaybackState.STARTING_PRIMARY,
        -> LivePlaybackUiStatusCode.STARTING
        PlaybackState.RECOVERING_IN_PLACE -> LivePlaybackUiStatusCode.RECOVERING
        PlaybackState.HANDING_OFF_ONCE -> LivePlaybackUiStatusCode.HANDING_OFF
        PlaybackState.LIVE_RECONNECTING -> LivePlaybackUiStatusCode.RECONNECTING
        PlaybackState.PLAYING,
        PlaybackState.DEGRADED,
        -> when {
            isBuffering -> LivePlaybackUiStatusCode.BUFFERING
            !playWhenReady -> LivePlaybackUiStatusCode.PAUSED
            // Lane A (B315 / P4-T3b / UX353): a frozen picture the engine still calls playing says so within 2 s.
            livePictureStalled -> LivePlaybackUiStatusCode.BUFFERING
            else -> null
        }
        PlaybackState.RELEASING -> LivePlaybackUiStatusCode.RELEASING
        PlaybackState.STOPPED -> LivePlaybackUiStatusCode.STOPPED
        PlaybackState.IDLE,
        PlaybackState.FAILED,
        -> null
    }

    private val ACCOUNT_CONNECTION_LIMIT_STATUSES = setOf(458, 509)
    private val SERVER_ERROR_CODES = setOf(
        FailureCode.NETWORK_UNREACHABLE,
        FailureCode.NETWORK_TIMEOUT,
        FailureCode.LIVE_RECONNECT_EXHAUSTED,
    )

    private val RECOVERY_STATES = setOf(
        PlaybackState.RESOLVING,
        PlaybackState.SELECTING_GRAPH,
        PlaybackState.ATTACHING_SURFACE,
        PlaybackState.STARTING_PRIMARY,
        PlaybackState.RECOVERING_IN_PLACE,
        PlaybackState.HANDING_OFF_ONCE,
        PlaybackState.LIVE_RECONNECTING,
    )

    private val CONTROL_STATES = RECOVERY_STATES + setOf(
        PlaybackState.PLAYING,
        PlaybackState.DEGRADED,
    )

    private val FULLSCREEN_ACTION_DISABLED_STATES = setOf(
        PlaybackState.IDLE,
        PlaybackState.RELEASING,
        PlaybackState.STOPPED,
    )
}
