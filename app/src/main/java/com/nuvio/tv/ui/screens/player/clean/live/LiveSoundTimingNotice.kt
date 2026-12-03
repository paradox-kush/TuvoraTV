@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.player.clean.live

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy.NoticeKind
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

/**
 * Keys that, pressed while the sound-timing notice is up, dismiss it ("not now") AND still do their normal job
 * in the same press: the viewer never presses twice to change channel. Everything else is the notice's own
 * (OK acts, Back / Left / Right dismiss).
 */
internal object LiveSoundNoticeKeyPolicy {
    private val passThrough = setOf(
        Key.DirectionUp, Key.DirectionDown, Key.ChannelUp, Key.ChannelDown, Key.LastChannel,
        Key.Zero, Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine,
        Key.NumPad0, Key.NumPad1, Key.NumPad2, Key.NumPad3, Key.NumPad4,
        Key.NumPad5, Key.NumPad6, Key.NumPad7, Key.NumPad8, Key.NumPad9,
    )

    fun passesThrough(key: Key): Boolean = key in passThrough
}

/** The notice on screen right now (NONE = no notice). Owned by the screen; cleared by whoever ends the notice. */
internal class LiveSoundNoticeHolder {
    var kind by mutableStateOf(NoticeKind.NONE)
    fun clear() { kind = NoticeKind.NONE }
}

/**
 * Decides when the notice shows. Shows the due kind once the channel has settled
 * ([LiveSoundTimingPolicy.settleRemainingMs]) while the screen is [quiet] and the channel is [playing]. It steps
 * aside (without counting as "not now") whenever the picture stops playing or other UI comes up, and the wait
 * starts over; it never comes back for a channel it already showed on in this session.
 *
 * [quiet] = fullscreen, control bar hidden, zap banner gone, no other panel or notice (the notice itself is
 * not "other"). Read the controls state INSIDE the composable that calls this, not in a screen-wide scope.
 */
@Composable
internal fun LiveSoundNoticeGate(
    holder: LiveSoundNoticeHolder,
    state: LiveSoundTimingState,
    channelKey: String?,
    playing: Boolean,
    quiet: Boolean,
    onShown: (NoticeKind) -> Unit,
) {
    var otherUiSeen by remember(channelKey) { mutableStateOf(false) }
    val startedAt = remember(channelKey) { SystemClock.elapsedRealtime() }
    val latestOnShown by rememberUpdatedState(onShown)
    // A notice belongs to the channel it was raised on.
    DisposableEffect(channelKey) { onDispose { holder.clear() } }
    val due = if (channelKey != null && state.loaded && state.channelId == channelKey) {
        LiveSoundTimingPolicy.noticeKind(state.record, state.repaired, state.noticeShownThisSession)
    } else {
        NoticeKind.NONE
    }
    LaunchedEffect(channelKey, due, playing, quiet) {
        if (!quiet) otherUiSeen = true
        if (!playing || !quiet) {
            holder.clear()
            return@LaunchedEffect
        }
        if (holder.kind != NoticeKind.NONE || due == NoticeKind.NONE) return@LaunchedEffect
        delay(LiveSoundTimingPolicy.settleRemainingMs(due, SystemClock.elapsedRealtime() - startedAt, otherUiSeen))
        holder.kind = due
        latestOnShown(due)
    }
}

/** The notice card: two text lines and ONE button. No timeout; the caller clears its holder on every way it ends. */
@Composable
internal fun LiveSoundTimingNotice(
    kind: NoticeKind,
    delayMs: Int,
    onAction: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val actionFocus = remember { FocusRequester() }
    // A long OK on the channel can raise this notice before that same OK is released: the newly focused
    // Button would treat the orphan release as a click on its action.
    var selectPressedHere by remember(kind) { mutableStateOf(false) }
    val latestDismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(kind) {
        // Same focus-landing loop as NuvioUndoToast: one ask per frame, at least three, until one has landed.
        var landed = false
        for (ask in 1..90) {
            withFrameNanos { }
            if (runCatching { actionFocus.requestFocus(FocusDirection.Enter) }.getOrDefault(false)) landed = true
            if (landed && ask >= 3) break
        }
        // No timeout: a message that carries an action never fades by itself (owner decision 2026-11-19).
    }
    BackHandler { latestDismiss() }
    val title: String
    val body: String
    val actionLabel: String
    if (kind == NoticeKind.FIXED) {
        title = stringResource(R.string.live_sound_timing_fixed_title)
        body = stringResource(R.string.live_sound_timing_fixed_body, LiveSoundTimingPolicy.valueText(delayMs))
        actionLabel = stringResource(R.string.live_sound_timing_fixed_action)
    } else {
        title = stringResource(R.string.live_sound_timing_notice_title)
        body = stringResource(R.string.live_sound_timing_notice_body)
        actionLabel = stringResource(R.string.live_sound_timing_notice_action)
    }
    Row(
        modifier = modifier
            .widthIn(max = 720.dp)
            .clip(RoundedCornerShape(NuvioTheme.radii.md))
            .background(NuvioTheme.colors.BackgroundElevated)
            .border(1.dp, NuvioTheme.colors.Border, RoundedCornerShape(NuvioTheme.radii.md))
            .padding(horizontal = NuvioTheme.spacing.lg, vertical = NuvioTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg),
    ) {
        Column(modifier = Modifier.weight(1f, fill = false)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall, color = NuvioTheme.colors.TextPrimary)
            Text(text = body, style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextSecondary)
        }
        Button(
            onClick = onAction,
            modifier = Modifier
                .focusRequester(actionFocus)
                .onPreviewKeyEvent { event ->
                    val select = event.key == Key.DirectionCenter || event.key == Key.Enter ||
                        event.key == Key.NumPadEnter
                    if (select) {
                        if (event.type == KeyEventType.KeyDown) {
                            // Repeats from the original held key are not a new press either.
                            if (event.nativeKeyEvent.repeatCount > 0 && !selectPressedHere) return@onPreviewKeyEvent true
                            selectPressedHere = true
                        } else if (event.type == KeyEventType.KeyUp) {
                            val hadDown = selectPressedHere
                            selectPressedHere = false
                            if (!hadDown) return@onPreviewKeyEvent true
                        }
                        return@onPreviewKeyEvent false
                    }
                    if (event.type != KeyEventType.KeyDown) {
                        // The release half of a key that already dismissed the notice is not ours to keep.
                        return@onPreviewKeyEvent event.key == Key.DirectionLeft || event.key == Key.DirectionRight
                    }
                    when (event.key) {
                        // Left / Right = Back = "not now"; consumed so focus never wanders behind the notice.
                        Key.DirectionLeft, Key.DirectionRight -> {
                            latestDismiss()
                            true
                        }
                        // Up / Down: dismiss and let the screen's own handler zap in the same press.
                        Key.DirectionUp, Key.DirectionDown -> {
                            latestDismiss()
                            false
                        }
                        else -> false
                    }
                },
            colors = ButtonDefaults.colors(
                containerColor = NuvioTheme.colors.BackgroundCard,
                contentColor = NuvioTheme.colors.TextPrimary,
                focusedContainerColor = NuvioTheme.colors.FocusBackground,
                focusedContentColor = NuvioTheme.colors.TextPrimary,
            ),
            border = ButtonDefaults.border(
                focusedBorder = Border(
                    border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs),
                    shape = RoundedCornerShape(NuvioTheme.radii.sm),
                ),
            ),
            shape = ButtonDefaults.shape(shape = RoundedCornerShape(NuvioTheme.radii.sm)),
        ) {
            Text(text = actionLabel, style = MaterialTheme.typography.titleSmall)
        }
    }
}
