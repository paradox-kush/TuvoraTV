package com.nuvio.tv.ui.screens.player.clean.live

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.playback.core.PlaybackTrackId
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.components.player.DialogButton
import com.nuvio.tv.ui.theme.NuvioTheme

/** Which picker the live overlay has open. */
internal enum class LivePanel { SUBTITLES, AUDIO, STREAM_INFO, ZOOM, SOUND_TIMING, SPEED }

/**
 * F28: the live subtitle/audio picker — the app's dialog with the VOD player's [DialogButton] rows,
 * the selected track drawn as the primary button and focused first.
 */
@Composable
internal fun LiveTrackDialog(
    title: String,
    choices: List<LiveTrackChoices.Choice>,
    onPick: (PlaybackTrackId?) -> Unit,
    onDismiss: () -> Unit,
    /** T6: why some rows can't be picked here, shown above them. */
    note: String? = null,
    /** B268: an extra last row (the audio dialog's "Sound timing  +6.00 s"): a second door, never the first focus. */
    extraRowLabel: String? = null,
    onExtraRow: () -> Unit = {},
) {
    val selectedFocus = remember { FocusRequester() }
    NuvioDialog(onDismiss = onDismiss, title = title, scrollable = true) {
        note?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextSecondary)
        }
        choices.forEach { choice ->
            DialogButton(
                text = choice.label,
                onClick = { onPick(choice.id) },
                isPrimary = choice.selected,
                enabled = choice.enabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (choice.selected) Modifier.focusRequester(selectedFocus) else Modifier),
            )
        }
        extraRowLabel?.let { label ->
            DialogButton(
                text = label,
                onClick = onExtraRow,
                isPrimary = false,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    LaunchedEffect(Unit) { runCatching { selectedFocus.requestFocus() } }
}

/** F28: stream info for support — the clean session's own facts, never a URL. */
@Composable
internal fun LiveStreamInfoDialog(lines: List<Pair<String, String>>, onDismiss: () -> Unit) {
    val closeFocus = remember { FocusRequester() }
    NuvioDialog(onDismiss = onDismiss, title = stringResource(R.string.cd_stream_info)) {
        lines.forEach { (label, value) ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextSecondary)
                Text(value, style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextPrimary)
            }
        }
        DialogButton(
            text = stringResource(R.string.live_action_close),
            onClick = onDismiss,
            isPrimary = true,
            modifier = Modifier.fillMaxWidth().focusRequester(closeFocus),
        )
    }
    LaunchedEffect(Unit) { runCatching { closeFocus.requestFocus() } }
}

/** B268: the audio dialog's second door to the panel: "Sound timing" with the channel's current value. */
@Composable
internal fun liveSoundTimingRowLabel(delayMs: Int): String {
    val title = stringResource(R.string.live_sound_timing_title)
    return if (delayMs == 0) title else title + "  " + com.nuvio.tv.core.sound.LiveSoundTimingPolicy.valueText(delayMs)
}

/** F58: the live speed picker (time-shift only), the VOD player's speed list as dialog rows; the current one focused first. */
@Composable
internal fun LiveSpeedDialog(current: Float, onPick: (Float) -> Unit, onDismiss: () -> Unit) {
    val selectedFocus = remember { FocusRequester() }
    val normal = stringResource(R.string.player_speed_normal)
    NuvioDialog(onDismiss = onDismiss, title = stringResource(R.string.player_speed_title), scrollable = true) {
        LiveSpeedPolicy.SPEEDS.forEach { speed ->
            val selected = speed == current
            DialogButton(
                text = if (speed == LiveSpeedPolicy.NORMAL) normal else "${speed}x",
                onClick = { onPick(speed) },
                isPrimary = selected,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (selected) Modifier.focusRequester(selectedFocus) else Modifier),
            )
        }
    }
    LaunchedEffect(Unit) { runCatching { selectedFocus.requestFocus() } }
}
