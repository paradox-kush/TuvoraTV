@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.assistant

import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.assistant.api.Reply
import com.nuvio.tv.core.assistant.internal.AssistantGreetingPolicy
import com.nuvio.tv.core.assistant.internal.chat.AssistantChatController
import com.nuvio.tv.core.assistant.internal.chat.AssistantPanelState
import com.nuvio.tv.core.assistant.internal.chat.ConnectionUi
import com.nuvio.tv.core.assistant.internal.chat.PanelScreen
import com.nuvio.tv.core.assistant.internal.chat.PickTargets
import com.nuvio.tv.core.assistant.internal.chat.RecentChatsUi
import com.nuvio.tv.core.assistant.internal.pairing.TvPairingController
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.QrHandOffDialog
import com.nuvio.tv.ui.screens.collection.NuvioTextField
import com.nuvio.tv.ui.screens.settings.SettingsToggleRow
import com.nuvio.tv.ui.theme.NuvioTheme

/** §4.3: the panel takes 40 % of the screen's width (384 dp of 960); the screen behind stays live under a scrim. */
private const val PANEL_WIDTH_FRACTION = 0.4f
private const val PANEL_SCRIM = 0.3f

/**
 * Ask on Android TV (PATTERN §4.3, §4.5), drawn from [AssistantPanelState]. It lives in its own window, the way
 * `QrHandOffDialog` does, so the D-pad cannot wander into the rows behind it (a focus trap); only Back closes it.
 * While pairing, the same window shows the full-screen Connect ChatGPT screen instead.
 *
 * [handOffUrl] is a link the assistant wanted to open (Manage usage, See ChatGPT plans, a source): a TV has no
 * browser for these, so it is shown as a QR code to open on a phone.
 */
@Composable
internal fun AssistantPanelHost(
    state: AssistantPanelState,
    controller: AssistantChatController,
    newPairing: () -> TvPairingController,
    /** The monotonic clock the pairing code was stamped with, for its countdown. */
    pairingClock: () -> Long,
    handOffUrl: String?,
    onHandOffClosed: () -> Unit,
    nowMs: () -> Long,
    /** The shell opens a title's details page (the app's content type, id, name); the panel never navigates itself. */
    onOpenTitle: (type: String, id: String, name: String) -> Unit,
) {
    if (!state.open) return
    // A pick opens its details page: the panel covers the screen on TV, so it closes first (the chat is kept).
    val openPick: (String) -> Unit = { id ->
        PickTargets.of(id, controller.state.value.titles[id])?.let { t ->
            controller.close()
            onOpenTitle(t.type, t.id, t.name)
        }
    }
    Dialog(
        onDismissRequest = controller::close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect { window?.setDimAmount(PANEL_SCRIM) }
        // More is a view of the chat, not a controller screen; it closes with any screen change.
        var moreOpen by remember { mutableStateOf(false) }
        LaunchedEffect(state.screen, state.connection::class) { moreOpen = false }
        if (state.connection is ConnectionUi.Pairing) {
            AssistantConnectScreen(chat = controller, newPairing = newPairing, clock = pairingClock)
        } else {
            // Back is read here first, for every view of the panel (a child's own handler would never see it).
            Box(modifier = Modifier.fillMaxSize().assistantBackKey { if (moreOpen) moreOpen = false else onPanelBack(state, controller) }) {
                Row(modifier = Modifier.fillMaxSize()) {
                    Spacer(modifier = Modifier.weight(1f - PANEL_WIDTH_FRACTION))
                    CompositionLocalProvider(LocalOpenPick provides openPick) {
                        PanelSurface(
                            state = state,
                            controller = controller,
                            nowMs = nowMs,
                            moreOpen = moreOpen,
                            onMore = { moreOpen = it },
                            modifier = Modifier.weight(PANEL_WIDTH_FRACTION).fillMaxHeight(),
                        )
                    }
                }
            }
        }
    }
    if (handOffUrl != null) {
        QrHandOffDialog(url = handOffUrl, instruction = HAND_OFF_INSTRUCTION, onClose = onHandOffClosed)
    }
}

private const val HAND_OFF_INSTRUCTION = "Scan with your phone to open it there."

/** Back: a sub-screen returns to the chat; on the chat it closes the panel, and a working turn keeps running (§2.3). */
private fun onPanelBack(state: AssistantPanelState, controller: AssistantChatController) {
    when (state.screen) {
        PanelScreen.Chat -> controller.close()
        PanelScreen.ConfirmDeleteChats -> controller.showRecentChats()
        PanelScreen.ConfirmDisconnect -> controller.showSettings()
        PanelScreen.RecentChats, PanelScreen.Settings -> controller.backToChat()
    }
}

@Composable
private fun PanelSurface(
    state: AssistantPanelState,
    controller: AssistantChatController,
    nowMs: () -> Long,
    moreOpen: Boolean,
    onMore: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val edge = NuvioTheme.colors.Border
    val hairline = NuvioTheme.spacing.hairline
    Column(
        modifier = modifier
            .background(NuvioTheme.colors.BackgroundElevated)
            .drawBehind { drawLine(color = edge, start = Offset(0f, 0f), end = Offset(0f, size.height), strokeWidth = hairline.toPx()) }
            // The right edge is the screen's edge, so it keeps the TV safe margin.
            .padding(start = NuvioTheme.spacing.xl, end = AssistantSafeHorizontal, top = AssistantSafeVertical, bottom = AssistantSafeVertical),
    ) {
        PanelHeader(state, moreOpen)
        Spacer(modifier = Modifier.height(NuvioTheme.spacing.sm))
        val connection = state.connection
        when {
            // F14/F17: no Tuvora account. This comes first, so no relay or ChatGPT request is ever made for it.
            state.needsTuvoraAccount -> NeedsAccountView(controller)
            // E2: the confirm is upstream's dialog over the screen it came from, never a screen of its own.
            state.screen == PanelScreen.ConfirmDisconnect -> {
                SettingsView(state, controller)
                AssistantConfirmDialog(
                    title = AssistantCopy.DISCONNECT_TITLE,
                    body = AssistantCopy.DISCONNECT_BODY,
                    verb = AssistantCopy.DISCONNECT_CONFIRM,
                    onCancel = controller::showSettings,
                    onConfirm = controller::confirmDisconnect,
                )
            }
            state.screen == PanelScreen.ConfirmDeleteChats -> {
                RecentChatsView(state, controller, nowMs)
                AssistantConfirmDialog(
                    title = AssistantCopy.DELETE_CHATS_TITLE,
                    body = AssistantCopy.deleteChatsBody(state.recentCount(), state.profileName),
                    verb = AssistantCopy.DELETE_CHATS,
                    onCancel = controller::showRecentChats,
                    onConfirm = controller::confirmDeleteChats,
                )
            }
            state.screen == PanelScreen.RecentChats -> RecentChatsView(state, controller, nowMs)
            state.screen == PanelScreen.Settings -> SettingsView(state, controller)
            connection is ConnectionUi.Checking -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                LoadingIndicator()
            }
            connection is ConnectionUi.SignedOut || connection is ConnectionUi.Pairing -> FirstRunView(controller)
            connection is ConnectionUi.ConnectFailed -> MessageView(
                title = AssistantCopy.connectFailure(connection.reason).first,
                body = AssistantCopy.connectFailure(connection.reason).second,
                action = AssistantCopy.RETRY,
                onAction = controller::connect,
            )
            connection is ConnectionUi.PlanNotice -> MessageView(
                title = AssistantCopy.PLAN_NOTICE_TITLE,
                body = AssistantCopy.PLAN_NOTICE_BODY + "\n\n" + AssistantCopy.DATA_NOTICE,
                action = AssistantCopy.GOT_IT,
                onAction = controller::dismissPlanNotice,
            )
            connection is ConnectionUi.Expired -> MessageView(
                title = AssistantCopy.EXPIRED_TITLE,
                body = AssistantCopy.EXPIRED_BODY,
                action = AssistantCopy.CONNECT,
                onAction = controller::connect,
            )
            moreOpen -> MoreView(state = state, controller = controller, onPicked = { onMore(false) })
            else -> ChatView(state, controller, nowMs, onMore = { onMore(true) })
        }
        // DR-50: the outcome line ("Deleted.") stays until the next action; it never fades by itself.
        state.toast?.let { toast ->
            Spacer(Modifier.height(NuvioTheme.spacing.xs))
            PanelNote(toast, color = NuvioTheme.colors.TextSecondary, modifier = Modifier.fillMaxWidth())
        }
    }
}

private fun AssistantPanelState.recentCount(): Int = (recent as? RecentChatsUi.Loaded)?.chats?.size ?: 0

/** "Ask" on the left; on the right, whose plan this runs on, or the limit once it is reached (E2). */
@Composable
private fun PanelHeader(state: AssistantPanelState, moreOpen: Boolean) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = when {
                state.screen == PanelScreen.RecentChats -> AssistantCopy.RECENT_CHATS
                state.screen == PanelScreen.Settings -> AssistantCopy.SETTINGS
                moreOpen -> AssistantCopy.MORE
                else -> AssistantCopy.PANEL_TITLE
            },
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            color = NuvioTheme.colors.TextPrimary,
            modifier = Modifier.weight(1f),
        )
        when {
            state.limitReached -> PanelNote(AssistantCopy.LIMIT_LINE, color = NuvioTheme.colors.Warning)
            state.connection is ConnectionUi.SignedIn -> PanelNote(AssistantCopy.HEADER_PLAN)
        }
    }
}

// ------------------------------------------------------------------ the chat

/**
 * Thread, then the composer (§4.3). Focus table: an empty chat opens on Mic; Stop replaces Mic while working (one
 * composable, so focus stays); a reply's main control takes focus once when it lands; after Apply, focus goes to Undo
 * when it is offered (the TV has no "See it" target yet), else back to Mic.
 */
@Composable
private fun ColumnScope.ChatView(state: AssistantPanelState, controller: AssistantChatController, nowMs: () -> Long, onMore: () -> Unit) {
    val turns = state.thread?.turns.orEmpty()
    val scroll = rememberScrollState()
    val mic = remember { FocusRequester() }
    val send = remember { FocusRequester() }
    val main = remember { FocusRequester() }
    // The reply whose main control already took focus once; a key of turn id + reply shape.
    var focusedOnce by remember { mutableStateOf<String?>(null) }
    val newest = turns.lastOrNull()
    val newestKey = newest?.let { "${it.id}:${replyShape(it.reply)}" }

    if (state.dataNoticeBanner) {
        PanelCard {
            PanelCardTitle(AssistantCopy.DATA_NOTICE_BANNER_TITLE)
            PanelNote(AssistantCopy.DATA_NOTICE, color = NuvioTheme.colors.TextSecondary)
            PanelButton(AssistantCopy.GOT_IT, onClick = controller::dismissDataNotice)
        }
        Spacer(Modifier.height(NuvioTheme.spacing.sm))
    }

    Column(
        modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(NuvioTheme.spacing.xxs),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md, Alignment.Bottom),
    ) {
        if (turns.isEmpty()) {
            EmptyChat(state, controller)
        } else {
            if (state.thread?.earlierTurnsRemoved == true) PanelNote(AssistantCopy.TRIMMED)
            turns.forEach { turn ->
                TurnView(
                    turn = turn,
                    newest = turn.id == newest?.id,
                    state = state,
                    controller = controller,
                    main = if (turn.id == newest?.id) main else null,
                    nowMs = nowMs,
                )
            }
            if (newest != null && newest.chips.isNotEmpty() && !newest.reply.isRunning) {
                ChipRow(newest.chips, onChip = controller::chip)
            }
        }
    }

    // New content shows at the bottom; the reader moves up through it with the D-pad.
    LaunchedEffect(turns.size, newestKey, state.steps.size) { scroll.animateScrollTo(scroll.maxValue) }
    // Every entry has a target: the reply's main control once, else Mic (focus-lands-nowhere rule).
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(newestKey) {
        val landed = if (newest != null && newestKey != focusedOnce && hasMainControl(newest.reply)) {
            focusedOnce = newestKey
            main.landFocus(frames = 20)
        } else {
            false
        }
        if (!landed && (!entered || newest?.reply is Reply.Preview)) mic.landFocus()
        entered = true
    }

    Spacer(Modifier.height(NuvioTheme.spacing.sm))
    Composer(state, controller, mic, send, onMore)
}

/** A reply's shape for "focus its main control once": a live preview that became applied gets its own turn at it. */
private fun replyShape(reply: Reply): String = when (reply) {
    is Reply.Preview -> "preview:${reply.status}"
    else -> reply::class.simpleName.orEmpty()
}

private fun hasMainControl(reply: Reply): Boolean = when (reply) {
    is Reply.Preview, is Reply.Failed, is Reply.Stopped -> true
    is Reply.Question -> !reply.quiet
    else -> false
}

@Composable
private fun EmptyChat(state: AssistantPanelState, controller: AssistantChatController) {
    Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
        Text(
            text = state.greeting.ifEmpty { AssistantGreetingPolicy.greeting(20) },
            style = MaterialTheme.typography.headlineSmall,
            color = NuvioTheme.colors.TextPrimary,
        )
        PanelNote(AssistantGreetingPolicy.SUBLINE)
        Spacer(Modifier.height(NuvioTheme.spacing.xs))
        // On an empty chat the chips are a column, one stop each (§4.3).
        AssistantGreetingPolicy.chips.forEach { chip ->
            PanelChip(chip, onClick = { controller.chip(chip) }, modifier = Modifier.fillMaxWidth())
        }
    }
}

/**
 * Mic · field · (Send) · More, and a caption that names the focused control. The mic opens the system's speech
 * screen; what it heard goes into the box, and nothing is sent until Send (D8). OK on the field opens the keyboard.
 */
@Composable
private fun Composer(
    state: AssistantPanelState,
    controller: AssistantChatController,
    mic: FocusRequester,
    send: FocusRequester,
    onMore: () -> Unit,
) {
    val draft = state.thread?.draft.orEmpty()
    val working = state.thread?.workingTurn != null
    val writing = state.thread?.applyingTurn != null
    val canSend = draft.isNotBlank() && !working && !writing
    var focusedControl by remember { mutableStateOf<String?>(null) }
    var heard by remember { mutableStateOf(false) }
    var refocusMic by remember { mutableStateOf(false) }
    LaunchedEffect(refocusMic) {
        if (refocusMic) {
            mic.landFocus()
            refocusMic = false
        }
    }

    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!text.isNullOrBlank()) {
            controller.draftChanged(text)
            heard = true
        }
    }
    // What was heard waits on Send, which takes focus (one press to send, Back to change it).
    LaunchedEffect(heard) {
        if (heard) {
            send.landFocus(frames = 20)
            heard = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xs)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // One composable for mic and Stop, so focus stays on it when one turns into the other.
            PanelIconButton(
                icon = if (working) Icons.Default.Stop else Icons.Default.Mic,
                contentDescription = if (working) AssistantCopy.STOP else AssistantCopy.MIC,
                onClick = {
                    if (working) {
                        controller.stop()
                    } else {
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                        // No speech service on this box: the keyboard is the way in (the caption says so).
                        try { speech.launch(intent) } catch (_: ActivityNotFoundException) { focusedControl = NO_VOICE }
                    }
                },
                focusRequester = mic,
                onFocused = { if (focusedControl != NO_VOICE) focusedControl = if (working) STOP_KEY else MIC_KEY },
            )
            NuvioTextField(
                value = draft,
                onValueChange = controller::draftChanged,
                placeholder = AssistantCopy.COMPOSER_PLACEHOLDER,
                modifier = Modifier.weight(1f).onFocusChanged { if (it.hasFocus) focusedControl = FIELD_KEY },
            )
            if (canSend) {
                PanelIconButton(
                    icon = Icons.Default.ArrowUpward,
                    contentDescription = AssistantCopy.SEND,
                    // Send leaves the row once sent: focus moves to Mic, which becomes Stop while it works.
                    onClick = {
                        controller.send()
                        refocusMic = true
                    },
                    focusRequester = send,
                    onFocused = { focusedControl = SEND_KEY },
                )
            }
            PanelIconButton(
                icon = Icons.Default.MoreHoriz,
                contentDescription = AssistantCopy.MORE,
                onClick = onMore,
                onFocused = { focusedControl = MORE_KEY },
            )
        }
        PanelNote(
            text = when (focusedControl) {
                MIC_KEY -> AssistantCopy.CAPTION_MIC
                STOP_KEY -> AssistantCopy.CAPTION_STOP
                FIELD_KEY, NO_VOICE -> AssistantCopy.CAPTION_FIELD
                SEND_KEY -> AssistantCopy.CAPTION_SEND
                MORE_KEY -> AssistantCopy.CAPTION_MORE
                else -> ""
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 30.dp),
        )
    }
}

private const val MIC_KEY = "mic"
private const val STOP_KEY = "stop"
private const val FIELD_KEY = "field"
private const val SEND_KEY = "send"
private const val MORE_KEY = "more"
private const val NO_VOICE = "no_voice"

// ------------------------------------------------------------------ More, recent chats, settings, confirms

@Composable
private fun ColumnScope.MoreView(state: AssistantPanelState, controller: AssistantChatController, onPicked: () -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { first.landFocus() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .verticalScroll(rememberScrollState())
            .padding(NuvioTheme.spacing.xxs),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
    ) {
        PanelRow(title = AssistantCopy.NEW_CHAT, onClick = { onPicked(); controller.newChat() }, modifier = Modifier.focusRequester(first))
        PanelRow(title = AssistantCopy.RECENT_CHATS, onClick = { onPicked(); controller.showRecentChats() })
        PanelRow(title = AssistantCopy.SETTINGS, onClick = { onPicked(); controller.showSettings() })
        if (state.limitReached) PanelRow(title = AssistantCopy.MANAGE_USAGE, onClick = { onPicked(); controller.openManageUsage() })
    }
}

/** Chats kept on this TV for this profile, newest first; a failed read is said, never drawn as "no chats" (§5). */
@Composable
private fun ColumnScope.RecentChatsView(state: AssistantPanelState, controller: AssistantChatController, nowMs: () -> Long) {
    val first = remember { FocusRequester() }
    val recent = state.recent
    LaunchedEffect(recent::class) { first.landFocus() }
    Column(
        modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(NuvioTheme.spacing.xxs),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
    ) {
        when (recent) {
            RecentChatsUi.Loading -> Box(Modifier.fillMaxWidth().focusRequester(first), contentAlignment = Alignment.Center) { LoadingIndicator() }
            RecentChatsUi.Failed -> {
                ReplyText(AssistantCopy.RECENT_FAILED, color = NuvioTheme.colors.TextSecondary)
                PanelButton(AssistantCopy.RETRY, onClick = controller::retryRecentChats, primary = true, modifier = Modifier.focusRequester(first))
            }
            is RecentChatsUi.Loaded -> if (recent.chats.isEmpty()) {
                ReplyText(AssistantCopy.NO_RECENT_CHATS, color = NuvioTheme.colors.TextSecondary)
                PanelButton(AssistantCopy.CLOSE, onClick = controller::backToChat, modifier = Modifier.focusRequester(first))
            } else {
                val now = nowMs()
                recent.chats.forEachIndexed { i, chat ->
                    PanelRow(
                        title = chat.title,
                        subtitle = AssistantCopy.ageLabel(now - chat.lastMessageAtMs),
                        onClick = { controller.openChat(chat.id) },
                        modifier = if (i == 0) Modifier.focusRequester(first) else Modifier,
                    )
                }
                PanelRow(title = AssistantCopy.DELETE_CHATS, onClick = controller::askDeleteChats)
                PanelNote(AssistantCopy.RECENT_NOTE)
            }
        }
    }
}

/** Assistant settings inside the panel: who is signed in, the watch-history switch, Disconnect (§4.6, §7). */
@Composable
private fun ColumnScope.SettingsView(state: AssistantPanelState, controller: AssistantChatController) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { first.landFocus() }
    Column(
        modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(NuvioTheme.spacing.xxs),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
    ) {
        (state.connection as? ConnectionUi.SignedIn)?.email?.let { PanelNote("${AssistantCopy.SIGNED_IN_AS} $it", color = NuvioTheme.colors.TextSecondary) }
        SettingsToggleRow(
            title = AssistantCopy.SETTINGS_WATCH_TITLE,
            subtitle = AssistantCopy.SETTINGS_WATCH_BODY,
            checked = state.watchSharingOn,
            onToggle = { controller.setWatchSharing(!state.watchSharingOn) },
            modifier = Modifier.focusRequester(first),
        )
        PanelRow(title = AssistantCopy.MANAGE_USAGE, onClick = controller::openManageUsage)
        if (state.connection is ConnectionUi.SignedIn) PanelRow(title = AssistantCopy.DISCONNECT, onClick = controller::askDisconnect)
    }
}

// ------------------------------------------------------------------ before there is a chat (§4.1)

/**
 * "Ask needs a Tuvora account" (owner decision 2026-12-08, DR-56). Sign in to Tuvora has focus; Not now (and Back)
 * closes. No Retry: nothing here can work until the TV has an account.
 */
@Composable
private fun ColumnScope.NeedsAccountView(controller: AssistantChatController) {
    val signIn = remember { FocusRequester() }
    LaunchedEffect(Unit) { signIn.landFocus() }
    Column(
        modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(NuvioTheme.spacing.xxs),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
    ) {
        PanelCardTitle(AssistantCopy.NEEDS_ACCOUNT_TITLE)
        ReplyText(AssistantCopy.NEEDS_ACCOUNT_BODY, color = NuvioTheme.colors.TextSecondary)
        PanelNote(AssistantCopy.NEEDS_ACCOUNT_NOTE)
        PanelButton(AssistantCopy.SIGN_IN_TUVORA, onClick = controller::signIn, primary = true, modifier = Modifier.fillMaxWidth().focusRequester(signIn))
        PanelButton(AssistantCopy.NOT_NOW, onClick = controller::close, modifier = Modifier.fillMaxWidth())
    }
}

/** What it is, what it costs, where the data goes, and one button: Connect ChatGPT opens the pairing screen. */
@Composable
private fun ColumnScope.FirstRunView(controller: AssistantChatController) {
    val connect = remember { FocusRequester() }
    LaunchedEffect(Unit) { connect.landFocus() }
    Column(
        modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(NuvioTheme.spacing.xxs),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
    ) {
        PanelCardTitle(AssistantCopy.CONNECT_PANEL_TITLE)
        ReplyText(AssistantCopy.CONNECT_PANEL_BODY, color = NuvioTheme.colors.TextSecondary)
        AssistantCopy.CONNECT_POINTS.forEach { PanelNote("•  $it", color = NuvioTheme.colors.TextSecondary) }
        PanelNote(AssistantCopy.DATA_NOTICE)
        PanelButton(AssistantCopy.CONNECT, onClick = controller::connect, primary = true, modifier = Modifier.fillMaxWidth().focusRequester(connect))
    }
}

/** A plain message with one action that has focus: plan notice, a connect failure, signed out by ChatGPT. */
@Composable
private fun ColumnScope.MessageView(title: String, body: String, action: String, onAction: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(title) { focus.landFocus() }
    Column(
        modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(NuvioTheme.spacing.xxs),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
    ) {
        PanelCardTitle(title)
        ReplyText(body, color = NuvioTheme.colors.TextSecondary)
        PanelButton(action, onClick = onAction, primary = true, modifier = Modifier.fillMaxWidth().focusRequester(focus))
    }
}
