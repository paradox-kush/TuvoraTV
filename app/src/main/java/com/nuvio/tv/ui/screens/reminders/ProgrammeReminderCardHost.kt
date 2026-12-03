package com.nuvio.tv.ui.screens.reminders

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.reminders.ProgrammeReminderPolicy
import com.nuvio.tv.ui.components.NuvioDialog
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

/**
 * F5: the programme-reminder card, over any screen while the app is in front (mounted beside the other app-wide
 * overlays in MainActivity). From [ProgrammeReminderPolicy.LEAD_MS] before the start until
 * [ProgrammeReminderPolicy.GRACE_AFTER_START_MS] after it: "<show> starts in N min" / "<show> is starting", on
 * <channel>, with Watch (plays the channel in the live player) and Dismiss (Back too).
 *
 * TV has no OS notification for this: Android TV launchers do not surface ordinary notifications (there is no
 * shade a viewer ever opens), so the in-app card is the whole delivery.
 *
 * No polling: the wait runs inside `repeatOnLifecycle(RESUMED)` (stops in the background, can never stack) and
 * sleeps until [ProgrammeReminderPolicy.nextCardChangeAtMs] — the next card to appear or leave, or, while a card is
 * up, its minute label changing. With nothing pending it waits for the reminder list itself to change.
 *
 * Focus (decision): the card is a dialog window and takes focus on Watch, so the remote acts on it at once, and
 * closing it hands focus back to the screen underneath untouched (a separate window never disturbs the screen's own
 * focused node). It never steals focus mid-typing: while a text field is taking input
 * ([InputMethodManager.isAcceptingText]) the card waits, re-checking at most every [TYPING_RECHECK_MS] while one
 * is due — a bounded re-check for the minutes a card lives, not a standing poll.
 */
@Composable
fun ProgrammeReminderCardHost(viewModel: ProgrammeReminderViewModel) {
    val reminders by viewModel.reminders.collectAsStateWithLifecycle()
    val dismissed by viewModel.dismissed.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var typing by remember { mutableStateOf(false) }

    LaunchedEffect(lifecycleOwner, reminders, dismissed) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                nowMs = System.currentTimeMillis()
                val due = ProgrammeReminderPolicy.due(reminders, nowMs, dismissed).isNotEmpty()
                typing = due && isTyping(context)
                val next = ProgrammeReminderPolicy.nextCardChangeAtMs(reminders, nowMs, dismissed) ?: awaitCancellation()
                var wait = (next - nowMs).coerceAtLeast(MIN_WAIT_MS)
                if (typing) wait = wait.coerceAtMost(TYPING_RECHECK_MS)
                delay(wait)
            }
        }
    }

    val card = ProgrammeReminderPolicy.due(reminders, nowMs, dismissed).firstOrNull() ?: return
    if (typing) return
    val watchFocus = remember(card.id) { FocusRequester() }
    // The dialog window attaches a frame or more after composition: a bounded retry, checked (never assumed).
    LaunchedEffect(card.id) {
        repeat(FOCUS_ATTEMPTS) {
            if (watchFocus.requestFocusLanded()) return@LaunchedEffect
            withFrameNanos { }
        }
    }
    val title = if (ProgrammeReminderPolicy.hasStarted(card, nowMs)) {
        stringResource(R.string.programme_reminder_title_now, card.title)
    } else {
        stringResource(R.string.programme_reminder_title_soon, card.title, ProgrammeReminderPolicy.minutesUntil(card, nowMs))
    }
    NuvioDialog(
        onDismiss = { viewModel.dismiss(card.id) },
        title = title,
        subtitle = stringResource(R.string.programme_reminder_body, card.channelName),
        width = 520.dp,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { viewModel.watch(card) },
                modifier = Modifier.weight(1f).focusRequester(watchFocus),
            ) { Text(stringResource(R.string.programme_reminder_watch)) }
            Button(
                onClick = { viewModel.dismiss(card.id) },
                modifier = Modifier.weight(1f),
            ) { Text(stringResource(R.string.programme_reminder_dismiss)) }
        }
    }
}

/**
 * Requests focus and says whether it landed (Compose returns false, it does not throw, when nothing is attached).
 * A local copy of the guide's `requestFocusOrFalse`: this app-wide host is not part of the IPTV feature and must not
 * import it (ArchitectureTest firewall).
 */
private fun FocusRequester.requestFocusLanded(): Boolean =
    runCatching { requestFocus(FocusDirection.Enter) }.getOrDefault(false)

private fun isTyping(context: Context): Boolean =
    runCatching { (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.isAcceptingText == true }
        .getOrDefault(false)

private const val MIN_WAIT_MS = 250L
private const val FOCUS_ATTEMPTS = 10
private const val TYPING_RECHECK_MS = 15_000L
