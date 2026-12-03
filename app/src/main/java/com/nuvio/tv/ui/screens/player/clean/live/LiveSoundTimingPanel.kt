@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.player.clean.live

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.tv.material3.Border
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy.StepButton
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * B268 prototype: "Line up sound". A compact undimmed panel at the bottom (the picture stays visible, like
 * [com.nuvio.tv.ui.components.player.VideoZoomDialog], whose shell, step-button focus treatment, value box
 * and Reset card it copies): four step buttons, the value, a plain-words line, Reset and Done.
 *
 * Every decision (steps, range, hold repeat, status, where focus goes) is [LiveSoundTimingPolicy]; this only
 * draws it and forwards presses. [state] carries the value the viewer sees; the pipeline hears of it after
 * the follower's debounce. Back and Done both end through [LiveSoundTimingActions.onClosePanel]; a panel
 * that leaves composition any other way (failure, standby, leaving full screen) flushes the same way.
 */
@Composable
internal fun LiveSoundTimingPanel(
    state: LiveSoundTimingState,
    actions: LiveSoundTimingActions,
    /** The channel is playing right now (false during an engine hand-off or reconnect after a change). */
    playing: Boolean,
    initialFocus: LiveSoundTimingPolicy.PanelFocus,
    onClose: () -> Unit,
) {
    val value = state.delayMs
    val focusFor = remember { StepButton.entries.associateWith { FocusRequester() } }
    val resetFocus = remember { FocusRequester() }
    val doneFocus = remember { FocusRequester() }
    val latestActions by rememberUpdatedState(actions)
    var lastStepFocused by remember { mutableStateOf<StepButton?>(null) }

    LaunchedEffect(Unit) {
        actions.onOpenPanel()
        val target = when (initialFocus) {
            LiveSoundTimingPolicy.PanelFocus.PLUS_COARSE -> focusFor.getValue(StepButton.PLUS_COARSE)
            LiveSoundTimingPolicy.PanelFocus.PLUS_FINE -> focusFor.getValue(StepButton.PLUS_FINE)
            LiveSoundTimingPolicy.PanelFocus.RESET -> if (LiveSoundTimingPolicy.showsReset(value)) resetFocus else doneFocus
        }
        // The dialog's content attaches a frame after the effect starts: ask until it lands (bounded).
        for (attempt in 1..30) {
            if (runCatching { target.requestFocus() }.isSuccess) break
            delay(16)
        }
    }
    // A flush on every way out: Done and Back already closed it, anything else (failure, standby) must too.
    DisposableEffect(Unit) { onDispose { latestActions.onClosePanel(false) } }

    // The focused step button went disabled at a limit: its inner neighbour takes focus, else Done.
    LaunchedEffect(value) {
        val from = lastStepFocused ?: return@LaunchedEffect
        if (LiveSoundTimingPolicy.enabled(from, value)) return@LaunchedEffect
        val next = LiveSoundTimingPolicy.focusFallback(from, value)
        runCatching { (next?.let { focusFor.getValue(it) } ?: doneFocus).requestFocus() }
    }

    Dialog(
        onDismissRequest = {
            actions.onClosePanel(false)
            onClose()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        (LocalView.current.parent as? DialogWindowProvider)?.window?.setDimAmount(0f)
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Column(
                modifier = Modifier
                    .padding(bottom = NuvioTheme.spacing.xl)
                    .width(720.dp)
                    .clip(RoundedCornerShape(NuvioTheme.radii.xl))
                    .background(NuvioTheme.colors.BackgroundElevated.copy(alpha = 0.94f))
                    .padding(NuvioTheme.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
            ) {
                val status = LiveSoundTimingPolicy.status(
                    valueMs = value,
                    pending = state.pending,
                    changedThisOpen = state.changedThisOpen,
                    engineBusy = !playing,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.live_sound_timing_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = NuvioTheme.colors.TextPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = statusText(status),
                        style = MaterialTheme.typography.bodyMedium,
                        color = NuvioTheme.colors.TextSecondary,
                    )
                }

                // Always left-to-right: "earlier" is on the left, "later" on the right, in every locale.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        StepPair(
                            caption = stringResource(R.string.live_sound_timing_earlier),
                            first = StepButton.MINUS_COARSE,
                            second = StepButton.MINUS_FINE,
                            value = value,
                            focusFor = focusFor,
                            onFocused = { lastStepFocused = it },
                            onStep = { latestActions.onStep(it) },
                        )
                        Box(
                            modifier = Modifier
                                .padding(horizontal = NuvioTheme.spacing.lg)
                                .widthIn(min = 140.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.White.copy(alpha = 0.12f))
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = LiveSoundTimingPolicy.valueText(value),
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                                maxLines = 1,
                            )
                        }
                        StepPair(
                            caption = stringResource(R.string.live_sound_timing_later),
                            first = StepButton.PLUS_FINE,
                            second = StepButton.PLUS_COARSE,
                            value = value,
                            focusFor = focusFor,
                            onFocused = { lastStepFocused = it },
                            onStep = { latestActions.onStep(it) },
                        )
                    }
                }

                Text(
                    text = plainWords(value),
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioTheme.colors.TextPrimary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.live_sound_timing_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = NuvioTheme.colors.TextSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (LiveSoundTimingPolicy.showsReset(value)) {
                        PanelCard(
                            label = stringResource(R.string.live_sound_timing_reset),
                            focusRequester = resetFocus,
                            onFocused = { lastStepFocused = null },
                            onClick = {
                                // Reset leaves the tree once it has nothing to reset: focus moves first.
                                runCatching { doneFocus.requestFocus() }
                                latestActions.onReset()
                            },
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    PanelCard(
                        label = stringResource(R.string.live_sound_timing_done),
                        focusRequester = doneFocus,
                        onFocused = { lastStepFocused = null },
                        onClick = {
                            latestActions.onClosePanel(true)
                            onClose()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun StepPair(
    caption: String,
    first: StepButton,
    second: StepButton,
    value: Int,
    focusFor: Map<StepButton, FocusRequester>,
    onFocused: (StepButton) -> Unit,
    onStep: (Int) -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xs)) {
        Text(
            text = caption,
            style = MaterialTheme.typography.labelMedium,
            color = NuvioTheme.colors.TextSecondary,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
            listOf(first, second).forEach { button ->
                SoundStepButton(
                    button = button,
                    enabled = LiveSoundTimingPolicy.enabled(button, value),
                    focusRequester = focusFor.getValue(button),
                    onFocused = { onFocused(button) },
                    onStep = onStep,
                )
            }
        }
    }
}

/**
 * One step button: a word label, brighter fill AND a focus ring when focused (the VideoZoomDialog treatment).
 * Held OK repeats per [LiveSoundTimingPolicy.holdStartMs] / [LiveSoundTimingPolicy.holdStepMs]; the click that
 * ends a hold that already repeated is swallowed, so releasing never adds one more step.
 */
@Composable
private fun SoundStepButton(
    button: StepButton,
    enabled: Boolean,
    focusRequester: FocusRequester,
    onFocused: () -> Unit,
    onStep: (Int) -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    var repeated by remember { mutableStateOf(false) }
    val latestOnStep by rememberUpdatedState(onStep)
    LaunchedEffect(pressed, enabled) {
        repeated = false
        if (!pressed || !enabled) return@LaunchedEffect
        val start = LiveSoundTimingPolicy.holdStartMs(button)
        val interval = LiveSoundTimingPolicy.holdIntervalMs(button)
        delay(start)
        var held = start
        while (isActive) {
            repeated = true
            latestOnStep(LiveSoundTimingPolicy.holdStepMs(button, held))
            delay(interval)
            held += interval
        }
    }
    val label = when (button) {
        StepButton.MINUS_COARSE -> stringResource(R.string.live_sound_timing_step_minus_coarse)
        StepButton.MINUS_FINE -> stringResource(R.string.live_sound_timing_step_minus_fine)
        StepButton.PLUS_FINE -> stringResource(R.string.live_sound_timing_step_plus_fine)
        StepButton.PLUS_COARSE -> stringResource(R.string.live_sound_timing_step_plus_coarse)
    }
    Card(
        onClick = {
            if (!enabled) return@Card
            if (repeated) repeated = false else onStep(button.deltaMs)
        },
        interactionSource = interactionSource,
        modifier = Modifier
            .widthIn(min = 96.dp)
            .focusRequester(focusRequester)
            .focusProperties { canFocus = enabled }
            .onFocusChanged { if (it.isFocused) onFocused() },
        colors = CardDefaults.colors(
            containerColor = Color.White.copy(alpha = if (enabled) 0.16f else 0.06f),
            focusedContainerColor = NuvioTheme.colors.FocusBackground,
        ),
        border = CardDefaults.border(
            focusedBorder = Border(
                border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs),
                shape = RoundedCornerShape(10.dp),
            ),
        ),
        shape = CardDefaults.shape(shape = RoundedCornerShape(10.dp)),
        scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f),
    ) {
        Box(
            modifier = Modifier
                .widthIn(min = 96.dp)
                .padding(horizontal = NuvioTheme.spacing.md, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = Color.White.copy(alpha = if (enabled) 1f else 0.35f),
                maxLines = 1,
            )
        }
    }
}

/** The Reset / Done card of the zoom dialog, sized to its label. */
@Composable
private fun PanelCard(label: String, focusRequester: FocusRequester, onFocused: () -> Unit, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier
            .focusRequester(focusRequester)
            .onFocusChanged { if (it.isFocused) onFocused() },
        colors = CardDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundCard,
            focusedContainerColor = NuvioTheme.colors.FocusBackground,
        ),
        border = CardDefaults.border(
            focusedBorder = Border(
                border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs),
                shape = RoundedCornerShape(10.dp),
            ),
        ),
        shape = CardDefaults.shape(shape = RoundedCornerShape(10.dp)),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = NuvioTheme.colors.TextPrimary,
            modifier = Modifier.padding(horizontal = NuvioTheme.spacing.lg, vertical = 12.dp),
        )
    }
}

@Composable
private fun statusText(status: LiveSoundTimingPolicy.Status): String = when (status) {
    LiveSoundTimingPolicy.Status.NONE -> ""
    LiveSoundTimingPolicy.Status.SAVED -> stringResource(R.string.live_sound_timing_status_saved)
    LiveSoundTimingPolicy.Status.APPLYING -> stringResource(R.string.live_sound_timing_status_applying)
    LiveSoundTimingPolicy.Status.BACK_TO_NORMAL -> stringResource(R.string.live_sound_timing_status_back_to_normal)
    LiveSoundTimingPolicy.Status.AT_LIMIT -> stringResource(R.string.live_sound_timing_status_at_limit)
}

@Composable
private fun plainWords(valueMs: Int): String = when (LiveSoundTimingPolicy.direction(valueMs)) {
    LiveSoundTimingPolicy.Direction.AS_SENT -> stringResource(R.string.live_sound_timing_plain_as_sent)
    LiveSoundTimingPolicy.Direction.LATER ->
        stringResource(R.string.live_sound_timing_plain_later, LiveSoundTimingPolicy.magnitudeText(valueMs))
    LiveSoundTimingPolicy.Direction.EARLIER ->
        stringResource(R.string.live_sound_timing_plain_earlier, LiveSoundTimingPolicy.magnitudeText(valueMs))
}
