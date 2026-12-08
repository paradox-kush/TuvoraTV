package com.nuvio.tv.core.assistant.internal.chat

import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.ApplyCall
import com.nuvio.tv.core.assistant.api.AssistantFailure
import com.nuvio.tv.core.assistant.api.AssistantHostPort
import com.nuvio.tv.core.assistant.api.AssistantProfile
import com.nuvio.tv.core.assistant.api.AssistantThread
import com.nuvio.tv.core.assistant.api.AssistantToolsPort
import com.nuvio.tv.core.assistant.api.ChatHistoryStore
import com.nuvio.tv.core.assistant.api.FailureAction
import com.nuvio.tv.core.assistant.api.HandedOutKind
import com.nuvio.tv.core.assistant.api.PreviewStatus
import com.nuvio.tv.core.assistant.api.Reply
import com.nuvio.tv.core.assistant.api.RetryRule
import com.nuvio.tv.core.assistant.api.StoredChat
import com.nuvio.tv.core.assistant.api.ThreadEffect
import com.nuvio.tv.core.assistant.api.ThreadEvent
import com.nuvio.tv.core.assistant.api.ThreadStep
import com.nuvio.tv.core.assistant.api.ToolCard
import com.nuvio.tv.core.assistant.api.ToolKind
import com.nuvio.tv.core.assistant.api.ToolManifest
import com.nuvio.tv.core.assistant.api.ToolValue
import com.nuvio.tv.core.assistant.api.ToolsError
import com.nuvio.tv.core.assistant.api.ToolsResult
import com.nuvio.tv.core.assistant.api.TurnResult
import com.nuvio.tv.core.assistant.api.TurnToolFacts
import com.nuvio.tv.core.assistant.api.ValidatedAnswer
import com.nuvio.tv.core.assistant.connection.api.AssistantStreamEvent
import com.nuvio.tv.core.assistant.connection.api.ChatGptConnection
import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.api.ConnectionResult
import com.nuvio.tv.core.assistant.connection.api.ConnectionStatus
import com.nuvio.tv.core.assistant.connection.api.ResponsesInput
import com.nuvio.tv.core.assistant.connection.api.ResponsesRequest
import com.nuvio.tv.core.assistant.internal.AssistantErrorPolicy
import com.nuvio.tv.core.assistant.internal.AskEntry
import com.nuvio.tv.core.assistant.internal.AssistantEntryPolicy
import com.nuvio.tv.core.assistant.internal.AssistantGreetingPolicy
import com.nuvio.tv.core.assistant.internal.AssistantInstructions
import com.nuvio.tv.core.assistant.internal.AssistantSmallTalkPolicy
import com.nuvio.tv.core.assistant.internal.AssistantStatusLine
import com.nuvio.tv.core.assistant.internal.AssistantThreadReducer
import com.nuvio.tv.core.assistant.internal.ChatHistoryPolicy
import com.nuvio.tv.core.assistant.internal.ConnectionFailurePolicy
import com.nuvio.tv.core.assistant.internal.ErrorDecision
import com.nuvio.tv.core.assistant.internal.HistoryWrite
import com.nuvio.tv.core.assistant.internal.ModelContextPolicy
import com.nuvio.tv.core.assistant.internal.ModelRole
import com.nuvio.tv.core.assistant.internal.PreviewCardPolicy
import com.nuvio.tv.core.assistant.internal.ReopenDecision
import com.nuvio.tv.core.assistant.internal.genui.OpenUiStream
import com.nuvio.tv.core.assistant.internal.history.ToolValues
import com.nuvio.tv.core.assistant.internal.TurnContext
import com.nuvio.tv.core.assistant.internal.TurnContextPolicy
import com.nuvio.tv.core.assistant.internal.device.DeviceToolCatalog
import com.nuvio.tv.core.assistant.internal.device.DeviceToolOutcome
import com.nuvio.tv.core.assistant.internal.device.DeviceToolRunner
import com.nuvio.tv.core.assistant.internal.device.WatchSharing
import com.nuvio.tv.core.assistant.internal.device.WatchSharingPolicy
import com.nuvio.tv.core.assistant.api.AssistantPrefsPort
import com.nuvio.tv.core.assistant.internal.MemoryAssistantPrefs
import com.nuvio.tv.core.assistant.connection.api.AssistantFunctionTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The Ask panel's state holder on Android TV (thin composables, no ViewModel layer): runs the thread machine
 * ([AssistantThreadReducer]) and executes its effects — the model loop on the user's ChatGPT plan, Tuvora's tools,
 * Apply with the confirm token, recent chats on this device, sign-in and sign-out.
 *
 * Rules it keeps (PATTERN §2):
 *  - The model gets only [ModelContextPolicy] output: never a confirm token, never a card.
 *  - A model call to an `apply` tool is refused in the loop; only [apply] sends `confirm`.
 *  - Every running reply carries the reducer's deadlines; a 1 s UI tick ends it even if the network never returns.
 *  - Nothing repeats on a timer except that tick, which runs only while a turn works (no network in it).
 *
 * TV hand-port of the Desktop controller (NuvioDesktop `internal/chat`). Differences, all OS- or surface-driven:
 *  - Connecting is the QR pairing screen (PATTERN 4.5), run by `TvPairingController`; [connect] only shows it and
 *    [pairingDelivered] / [pairingClosed] end it. A TV never runs the browser sign-in.
 *  - DR-50: nothing leaves by itself on a TV. [AssistantPanelState.toast] is a line that stays until the next action
 *    (no timer), and a save that lands while the panel is closed shows only as the Done line in the thread.
 *
 * All methods are called on [scope]'s dispatcher (the UI thread in the app, a test dispatcher in tests).
 */
class AssistantChatController(
    private val connection: ChatGptConnection,
    private val tools: AssistantToolsPort,
    private val history: ChatHistoryStore,
    private val host: AssistantHostPort,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val hourOfDay: () -> Int,
    private val newChatId: () -> String,
    /** "Keep recent chats on this device" (§7). The settings switch is not built yet: on, as its default. */
    private val historyOn: () -> Boolean = { true },
    /** The device tools (titles, watch data, stored guide); null offers the model only the server's tools. */
    private val deviceTools: DeviceToolRunner? = null,
    /** "Use what I watched for suggestions" per profile (§4.6). */
    private val prefs: AssistantPrefsPort = MemoryAssistantPrefs(),
    /** Takes the person to this TV's Tuvora sign-in (QR / code) screen. The panel closes first; Ask is re-checked on its next open. */
    private val onSignIn: () -> Unit = {},
) {
    private val _state = MutableStateFlow(AssistantPanelState())
    val state: StateFlow<AssistantPanelState> = _state.asStateFlow()

    private val _isOpen = MutableStateFlow(false)
    /** Open or closed, for the shell's "Ask" entry. */
    val isOpen: StateFlow<Boolean> = _isOpen.asStateFlow()

    private var turnJob: Job? = null
    private var tickJob: Job? = null
    private var connectJob: Job? = null
    private var saveJob: Job? = null
    private var model: String? = null
    private var profile: AssistantProfile? = null
    private var stored: List<StoredChat> = emptyList()

    /** Device-only: how each preview was made, so Apply can preview again for a fresh token (never stored). */
    private val previewSources = mutableMapOf<String, PreviewSource>()

    /** E3 automatic retries made for the newest turn, and the failed reply the last one was scheduled for. */
    private var autoRetries = 0
    private var retryScheduledFor: Reply.Failed? = null

    /** The last message sent, for Up-in-an-empty-box (§4.2). */
    private var lastMessage: String? = null

    /** Device-only: the server-issued Undo of each applied turn (D44). Never stored, never sent to the model. */
    private val undoCalls = mutableMapOf<String, ApplyCall>()

    private data class PreviewSource(val tool: String, val argumentsJson: String)

    private class PreviewMade(val source: PreviewSource, val built: PreviewCardPolicy.Built)

    init {
        scope.launch {
            _state.update { it.copy(connection = statusUi(connection.status())) }
            if (_state.value.open) showDataNoticeIfNeeded()
        }
        scope.launch {
            host.activeProfile.collect { onProfile(it) }
        }
    }

    // ------------------------------------------------------------------ panel

    fun toggle() = if (_state.value.open) close() else open()

    fun open() {
        val thread = _state.value.thread
        val keep = thread != null && ChatHistoryPolicy.onReopen(thread, nowMs()) == ReopenDecision.SAME_CHAT
        // F14/F17: with no Tuvora account the gate shows first, so nothing is asked of the relay or of ChatGPT.
        val gated = AssistantEntryPolicy.onOpen(host.isSignedInToTuvora()) == AskEntry.NeedsTuvoraAccount
        _state.update {
            it.copy(
                open = true,
                needsTuvoraAccount = gated,
                connection = if (gated && it.connection is ConnectionUi.Pairing) ConnectionUi.SignedOut else it.connection,
                screen = if (it.screen == PanelScreen.Chat) it.screen else PanelScreen.Chat,
                thread = if (keep || thread?.workingTurn != null) thread else null,
                greeting = AssistantGreetingPolicy.greeting(hourOfDay()),
            )
        }
        _isOpen.value = true
        if (!gated) showDataNoticeIfNeeded()
    }

    /** "Sign in to Tuvora": the panel closes and the TV's own sign-in screen opens. Back there returns to the app; Ask re-checks on its next open. */
    fun signIn() {
        close()
        onSignIn()
    }

    /** Tuvora's relay answered 401 (pairing): the same gate as a signed-out open, with no ChatGPT step half done. */
    fun tuvoraAccountRequired() {
        connectJob?.cancel()
        connectJob = null
        _state.update {
            it.copy(
                needsTuvoraAccount = true,
                connection = if (it.connection is ConnectionUi.Pairing) ConnectionUi.SignedOut else it.connection,
            )
        }
    }

    /** Closing keeps the chat and its draft; a working turn keeps running inside its deadlines (§2.3). */
    fun close() {
        _state.update { it.copy(open = false) }
        _isOpen.value = false
    }

    fun setWidth(widthDp: Int) = _state.update { it.copy(widthDp = AssistantPanelSizing.clamp(widthDp)) }

    fun toggleFullWidth() = _state.update { it.copy(fullWidth = !it.fullWidth) }

    /** Esc: Stop while working, otherwise close the panel (the chat is kept). */
    fun escape() {
        val s = _state.value
        when {
            s.screen != PanelScreen.Chat -> _state.update { it.copy(screen = PanelScreen.Chat) }
            s.thread?.workingTurn != null -> stop()
            else -> close()
        }
    }

    // ------------------------------------------------------------------ connection

    /** "Continue with ChatGPT": the full-screen Connect ChatGPT pairing screen takes over (PATTERN 4.5). */
    fun connect() {
        if (connectJob?.isActive == true) return
        _state.update { it.copy(connection = ConnectionUi.Pairing(nowMs()), toast = null) }
    }

    /**
     * The pairing screen took the handed-over session and its test request passed. Connecting is the consent
     * (PATTERN 4.6): the plan notice that follows names the data the assistant uses.
     */
    fun pairingDelivered(email: String?) {
        connectJob = scope.launch {
            prefs.recordDataNotice(WatchSharingPolicy.NOTICE_VERSION)
            _state.update { it.copy(connection = ConnectionUi.PlanNotice(email)) }
        }
    }

    /** Back on the pairing screen, or its terminal "not eligible": back to the first-run text, nothing connected. */
    fun pairingClosed(failure: ConnectFailure? = null) {
        connectJob?.cancel()
        connectJob = null
        _state.update { it.copy(connection = failure?.let { f -> ConnectionUi.ConnectFailed(f) } ?: ConnectionUi.SignedOut) }
    }

    fun cancelConnect() = pairingClosed(ConnectFailure.CANCELLED)

    fun backToConnect() = _state.update { it.copy(connection = ConnectionUi.SignedOut) }

    fun dismissPlanNotice() = _state.update {
        val email = (it.connection as? ConnectionUi.PlanNotice)?.email
        it.copy(connection = ConnectionUi.SignedIn(email), greeting = AssistantGreetingPolicy.greeting(hourOfDay()))
    }

    fun askDisconnect() = _state.update { it.copy(screen = PanelScreen.ConfirmDisconnect) }

    /** Revokes at OpenAI, then clears; the chats stay (Q7). Works offline: the local tokens go anyway. */
    fun confirmDisconnect() {
        turnJob?.cancel()
        _state.update { it.copy(screen = PanelScreen.Chat) }
        scope.launch {
            connection.signOut()
            prefs.clearDataNotice()
            model = null
            _state.update { it.copy(connection = ConnectionUi.SignedOut, limitReached = false) }
        }
    }

    // ------------------------------------------------------------------ chat

    fun draftChanged(text: String) {
        if (_state.value.thread == null) setThread(emptyThread().copy(draft = text))
        else dispatch(ThreadEvent.DraftChanged(text, nowMs()))
    }

    fun send(text: String = _state.value.thread?.draft.orEmpty()) {
        if (text.isBlank()) return
        if (_state.value.thread == null) setThread(emptyThread())
        autoRetries = 0
        lastMessage = text.trim()
        dispatch(ThreadEvent.Send(text, nowMs()))
    }

    /** A chip is the next message; one ending in "…" fills the box instead (§3.0). */
    fun chip(text: String) {
        if (text.endsWith("…")) draftChanged(text.removeSuffix("…") + " ") else send(text)
    }

    /** Up in an empty box: the last message comes back for editing (§4.2). */
    fun recallLastMessage(): Boolean {
        val last = lastMessage ?: return false
        if (_state.value.thread?.draft.orEmpty().isNotEmpty()) return false
        draftChanged(last)
        return true
    }

    fun stop() = dispatch(ThreadEvent.Stop(nowMs()))

    fun tryAgain(turnId: String) {
        autoRetries = 0
        dispatch(ThreadEvent.TryAgain(turnId, nowMs()))
    }

    fun failureAction(turnId: String, action: FailureAction) {
        when (action) {
            FailureAction.RETRY -> tryAgain(turnId)
            FailureAction.EDIT_REQUEST -> editRequest(turnId)
            FailureAction.SEE_PLANS -> host.openInBrowser(CHATGPT_PLANS_URL)
            FailureAction.MANAGE_USAGE -> host.openInBrowser(MANAGE_USAGE_URL)
            FailureAction.DISCONNECT -> askDisconnect()
            FailureAction.CONTINUE_WITH_CHATGPT -> connect()
            FailureAction.SIGN_IN_TUVORA -> signIn()
            FailureAction.OPEN_PLAYLIST_SETTINGS, FailureAction.PICK_ANOTHER_COUNTRY, FailureAction.OK -> editRequest(turnId)
        }
    }

    /** Edit request: the message goes back in the box; nothing is re-run. */
    fun editRequest(turnId: String) {
        val message = _state.value.thread?.turns?.firstOrNull { it.id == turnId }?.message ?: return
        draftChanged(message)
    }

    /** "Ask again" under a Stopped or Expired reply: the original message, as a new turn. */
    fun askAgain(turnId: String) {
        val message = _state.value.thread?.turns?.firstOrNull { it.id == turnId }?.message ?: return
        send(message)
    }

    fun apply(turnId: String) = dispatch(ThreadEvent.Apply(turnId, nowMs()))

    /** ⌘Enter: Apply on the live preview when it needs no guard (§4.2). */
    fun applyLiveShortcut(): Boolean {
        val turn = _state.value.thread?.turns?.lastOrNull {
            (it.reply as? Reply.Preview)?.let { p -> p.status == PreviewStatus.LIVE && !p.card.destructive && p.card.apply != null } == true
        } ?: return false
        apply(turn.id)
        return true
    }

    fun keep(turnId: String) = dispatch(ThreadEvent.Keep(turnId, nowMs()))

    fun undo(turnId: String) = dispatch(ThreadEvent.Undo(turnId, nowMs()))

    fun newChat() {
        if (_state.value.thread?.workingTurn != null) stop()
        _state.update { it.copy(thread = null, screen = PanelScreen.Chat, greeting = AssistantGreetingPolicy.greeting(hourOfDay())) }
    }

    // ------------------------------------------------------------------ recent chats

    fun showRecentChats() {
        _state.update { it.copy(screen = PanelScreen.RecentChats) }
        profile?.let { loadRecent(it.id) }
    }

    fun retryRecentChats() = profile?.let { loadRecent(it.id) }

    fun backToChat() = _state.update { it.copy(screen = PanelScreen.Chat) }

    fun openChat(chatId: String) {
        val chat = stored.firstOrNull { it.id == chatId } ?: return
        if (_state.value.thread?.workingTurn != null) stop()
        _state.update { it.copy(thread = ChatHistoryPolicy.restore(chat, nowMs()), screen = PanelScreen.Chat) }
    }

    fun deleteChat(chatId: String) {
        val p = profile ?: return
        scope.launch {
            history.delete(p.id, chatId).onSuccess {
                stored = stored.filterNot { it.id == chatId }
                _state.update { s ->
                    s.copy(
                        recent = RecentChatsUi.Loaded(stored.sortedByDescending { it.lastUsedAtMs }),
                        thread = if (s.thread?.id == chatId) null else s.thread,
                    )
                }
            }
        }
    }

    fun askDeleteChats() = _state.update { it.copy(screen = PanelScreen.ConfirmDeleteChats) }

    /** Works offline; the changes already applied stay (§7). */
    fun confirmDeleteChats() {
        val p = profile ?: return
        if (_state.value.thread?.workingTurn != null) stop()
        scope.launch {
            history.deleteAll(p.id).onSuccess {
                stored = emptyList()
                _state.update { it.copy(recent = RecentChatsUi.Loaded(emptyList()), thread = null, screen = PanelScreen.RecentChats) }
                showToast("Deleted.")
            }.onFailure {
                _state.update { it.copy(screen = PanelScreen.RecentChats) }
                showToast("Couldn't delete the chats. Nothing was removed.")
            }
        }
    }

    fun openManageUsage() = host.openInBrowser(MANAGE_USAGE_URL)

    /** A web source of an answer (§3.2): the system browser, never inside the app. */
    fun openSource(url: String) {
        if (url.startsWith("https://")) host.openInBrowser(url)
    }

    // ------------------------------------------------------------------ the machine

    private fun dispatch(event: ThreadEvent): ThreadStep {
        if (_state.value.toast != null && event !is ThreadEvent.Tick) clearNotice()
        val current = _state.value.thread ?: return ThreadStep(emptyThread())
        val step = AssistantThreadReducer.reduce(current, event)
        if (step.thread !== current) setThread(step.thread)
        step.effects.forEach(::onEffect)
        afterChange(step.thread)
        return step
    }

    private fun setThread(thread: AssistantThread) = _state.update { it.copy(thread = thread) }

    private fun onEffect(effect: ThreadEffect) {
        when (effect) {
            is ThreadEffect.StartTurn -> startTurn(effect.turnId, effect.message)
            is ThreadEffect.CancelTurn -> {
                turnJob?.cancel()
                turnJob = null
            }
            is ThreadEffect.CallApply -> scope.launch { runApply(effect.turnId, effect.apply, effect.rePreviewFirst) }
            is ThreadEffect.CallUndo -> scope.launch { runUndo(effect.turnId) }
            // These two answer the turn loop, which reads them from the step it dispatched.
            is ThreadEffect.RunTool, is ThreadEffect.FinishWithoutTools -> Unit
        }
    }

    private fun afterChange(thread: AssistantThread) {
        val working = thread.workingTurn
        if (working == null) {
            _state.update { it.copy(statusLine = null) }
            tickJob?.cancel()
            tickJob = null
            maybeAutoRetry(thread)
            if (thread.applyingTurn == null) persistSoon(thread)
        } else if (tickJob?.isActive != true) {
            startTicker()
        }
    }

    /** The UI's own clock (bounded-load rule 3): only while a turn works, no network. */
    private fun startTicker() {
        tickJob = scope.launch {
            var stepStarted = nowMs()
            var lastLine = _state.value.statusLine
            while (_state.value.thread?.workingTurn != null) {
                delay(TICK_MS)
                val line = _state.value.statusLine
                if (line != lastLine) { stepStarted = nowMs(); lastLine = line }
                if (line != null && !line.endsWith(AssistantStatusLine.STILL_ON_IT)) {
                    val patient = AssistantStatusLine.withPatience(line, nowMs() - stepStarted)
                    if (patient != line) { _state.update { it.copy(statusLine = patient) }; lastLine = patient }
                }
                dispatch(ThreadEvent.Tick(nowMs()))
            }
        }
    }

    /** E3: automatic retries after 2 s and 8 s, then manual (§6). */
    private fun maybeAutoRetry(thread: AssistantThread) {
        val last = thread.turns.lastOrNull() ?: return
        val failed = last.reply as? Reply.Failed ?: return
        val rule = failed.failure.retry as? RetryRule.Backoff ?: return
        if (retryScheduledFor === failed) return
        val wait = rule.delaysMs.getOrNull(autoRetries) ?: return
        retryScheduledFor = failed
        autoRetries++
        scope.launch {
            delay(wait)
            val now = _state.value.thread?.turns?.lastOrNull()
            if (now?.id == last.id && now.reply === failed) {
                dispatch(ThreadEvent.TryAgain(last.id, nowMs()))
            }
        }
    }

    // ------------------------------------------------------------------ the turn

    private fun startTurn(turnId: String, message: String) {
        turnJob?.cancel()
        _state.update { it.copy(statusLine = AssistantStatusLine.THINKING) }
        turnJob = scope.launch {
            try {
                runTurn(turnId, message)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // A bug or an unexpected shape: the turn still ends with a card, never a spinner.
                dispatch(ThreadEvent.TurnFailed(turnId, AssistantErrorPolicy.onModelError(503, null, refreshedAlready = true).failure(), nowMs()))
            }
        }
    }

    private suspend fun runTurn(turnId: String, message: String) {
        val thread = _state.value.thread ?: return
        // Device replies cost nothing: no model request (§3.0 "Local replies").
        val hasLive = thread.turns.any { (it.reply as? Reply.Preview)?.status == PreviewStatus.LIVE }
        AssistantSmallTalkPolicy.reply(message, hasLive)?.let { text ->
            dispatch(ThreadEvent.AnswerEnded(turnId, ValidatedAnswer.Laid(listOf(AnswerBlock.Text(text)), emptyList()), nowMs = nowMs()))
            return
        }

        val manifest = when (val m = tools.manifest()) {
            is ToolsResult.Ok -> m.value
            is ToolsResult.Err -> return fail(turnId, ConnectionFailurePolicy.tools(m.error))
        }
        val modelId = model ?: pickModel().also { model = it }
        val context = turnContext()
        val functions = manifest.tools + deviceFunctions()
        val instructions = AssistantInstructions.build(manifest.rules, context)
        _state.update { it.copy(steps = emptyList()) }

        var facts = TurnToolFacts()
        val stream = OpenUiStream({ facts }, suggestionRequest = false)
        val input = mutableListOf<JsonObject>()
        val earlier = thread.copy(turns = thread.turns.filterNot { it.id == turnId })
        ModelContextPolicy.history(earlier).forEach { line ->
            input += if (line.role == ModelRole.USER) ResponsesInput.userText(line.text) else ResponsesInput.assistantText(line.text)
        }
        input += ResponsesInput.userText(message)

        var finishing = false
        var resultCount = 0
        var preview: PreviewMade? = null
        val citations = mutableListOf<SourceLink>()

        while (true) {
            val request = ResponsesRequest(
                model = modelId,
                instructions = instructions,
                input = input.toList(),
                functions = if (finishing) emptyList() else functions,
                namespaceDescription = NAMESPACE_DESCRIPTION,
                webSearch = false,
            )
            val calls = mutableListOf<AssistantStreamEvent.FunctionCall>()
            val items = mutableListOf<JsonObject>()
            var failure: ConnectionError? = null
            connection.respond(request).collect { event ->
                when (event) {
                    is AssistantStreamEvent.TextDelta -> {
                        progress(turnId)
                        if (_state.value.thread?.turns?.firstOrNull { it.id == turnId }?.reply is Reply.Working) {
                            _state.update { it.copy(statusLine = AssistantStatusLine.PUTTING_TOGETHER) }
                        }
                        stream.append(event.delta).forEach { block -> dispatch(ThreadEvent.BlockSettled(turnId, block, nowMs())) }
                    }
                    is AssistantStreamEvent.OutputItemDone -> { items += event.item; progress(turnId) }
                    is AssistantStreamEvent.FunctionCall -> { calls += event; progress(turnId) }
                    is AssistantStreamEvent.WebSearchProgress -> progress(turnId)
                    is AssistantStreamEvent.Citation -> citations += SourceLink(event.title ?: event.url, event.url)
                    is AssistantStreamEvent.Completed -> Unit
                    is AssistantStreamEvent.Failed -> failure = event.error
                }
            }
            failure?.let { error ->
                when (val decision = ConnectionFailurePolicy.decide(error, webSearchRequested = false)) {
                    is ErrorDecision.Show -> {
                        if (decision.clearCredentials || error is ConnectionError.SignInExpired || error is ConnectionError.NotSignedIn) {
                            _state.update { it.copy(connection = ConnectionUi.Expired) }
                        }
                        if (error == ConnectionError.UsageLimitReached) _state.update { it.copy(limitReached = true) }
                        return fail(turnId, decision.failure)
                    }
                    // Neither is reachable here: no web search is sent in v1 and C1 already refreshed.
                    ErrorDecision.RefreshThenRetry, ErrorDecision.RetryWithoutWebSearch ->
                        return fail(turnId, AssistantErrorPolicy.onModelError(503, null, refreshedAlready = true).failure())
                }
            }
            if (calls.isEmpty()) break

            input += ResponsesInput.replayable(items)
            for (call in calls) {
                val step = dispatch(ThreadEvent.ToolCallRequested(turnId, nowMs()))
                val effect = step.effects.firstOrNull()
                when {
                    effect is ThreadEffect.FinishWithoutTools || (effect == null && finishing) -> {
                        finishing = true
                        input += ResponsesInput.functionCallOutput(call.callId, NOT_RUN_BUDGET)
                    }
                    effect is ThreadEffect.RunTool || (effect == null && step.thread.turns.any { it.id == turnId && it.reply.isRunning }) -> {
                        val ran = runTool(turnId, call, manifest, context) ?: return
                        if (ran.result != null) {
                            resultCount++
                            facts = if (ran.device != null) facts.withDevice("r$resultCount", ran.result, call.name, ran.device)
                            else facts.withResult("r$resultCount", ran.result, call.name)
                        }
                        ran.preview?.let { preview = it }
                        input += ResponsesInput.functionCallOutput(call.callId, ran.modelOutput)
                    }
                    // Cancelled (too big, stopped) or no longer running.
                    else -> return
                }
            }
        }

        if (citations.isNotEmpty()) _state.update { it.copy(sources = it.sources + (turnId to citations.distinctBy { c -> c.url })) }
        val previewNow = preview
        if (previewNow != null) {
            val built = previewNow.built
            val apply = built.card.apply
            if (apply == null) {
                dispatch(ThreadEvent.Settled(turnId, TurnResult.NothingToDo, nowMs()))
            } else {
                previewSources[turnId] = previewNow.source
                _state.update {
                    it.copy(previews = it.previews + (turnId to PreviewExtras(built.collections, built.details, PreviewCardPolicy.surfaceFor(built.card.kind, apply.tool), apply.tool)))
                }
                dispatch(ThreadEvent.Settled(turnId, TurnResult.Preview(built.card, built.chips), nowMs()))
            }
            return
        }
        dispatch(ThreadEvent.AnswerEnded(turnId, stream.finish(), nowMs = nowMs()))
    }

    private class Ran(
        val modelOutput: String,
        val result: JsonObject?,
        val preview: PreviewMade?,
        val device: DeviceToolOutcome.Done? = null,
    )

    /** Runs one model-requested tool. Null: the turn ended (a tool that failed is `Failed`, never an empty answer). */
    private suspend fun runTool(turnId: String, call: AssistantStreamEvent.FunctionCall, manifest: ToolManifest, context: TurnContext): Ran? {
        val name = call.name
        if (deviceTools != null && DeviceToolCatalog.isDeviceTool(name)) return runDeviceTool(turnId, call, deviceTools)
        val kind = manifest.kinds[name]
        // The model never writes: an apply/delete/reset call (or an unknown name) is refused here (§2.2).
        if (kind == null || kind == ToolKind.APPLY) {
            return Ran(REFUSED_WRITE, null, null)
        }
        stepStarted(name)
        // The active profile and this device's country go in by themselves (live check gap 2); the model's own
        // values (another profile the person named) are kept.
        val parameters = manifest.tools.firstOrNull { it.name == name }?.parameters
        val arguments = TurnContextPolicy.fillServerArgs(call.arguments.ifBlank { "{}" }, parameters, context)
        val response = when (val r = tools.call(name, arguments)) {
            is ToolsResult.Ok -> r.value
            is ToolsResult.Err -> { fail(turnId, ConnectionFailurePolicy.tools(r.error)); return null }
        }
        progress(turnId)
        if (response.isError && response.errorCode in TURN_ENDING_TOOL_ERRORS) {
            fail(turnId, AssistantErrorPolicy.onToolError(response.errorCode!!, response.retryAfterSeconds))
            return null
        }
        val thread = _state.value.thread ?: return null
        val forModel = ModelContextPolicy.toolOutputForModel(response.modelOutput, thread)
        val previewCard = (response.card as? ToolCard.Preview)?.takeIf { kind == ToolKind.PREVIEW }
        val built = previewCard?.let { PreviewMade(PreviewSource(name, arguments), PreviewCardPolicy.build(name, it, nowMs())) }
        stepDone(name)
        return Ran(forModel, response.output?.takeUnless { response.isError }, built)
    }

    /** One device tool (titles, watch data, stored guide): runs here, nothing goes to Tuvora's servers. */
    private suspend fun runDeviceTool(turnId: String, call: AssistantStreamEvent.FunctionCall, runner: DeviceToolRunner): Ran? {
        val name = call.name
        stepStarted(name)
        return when (val out = runner.run(name, call.arguments.ifBlank { "{}" }, watchSharing())) {
            DeviceToolOutcome.TitleDatabaseDown -> {
                fail(turnId, AssistantErrorPolicy.titleDatabase())
                null
            }
            is DeviceToolOutcome.Done -> {
                progress(turnId)
                _state.update {
                    it.copy(
                        titles = it.titles + out.titles.mapValues { (_, a) -> TitleArt(a.name, a.posterUrl, a.type) },
                        programmes = it.programmes + out.programmes,
                        progressOf = it.progressOf + out.progress,
                    )
                }
                stepDone(name)
                val thread = _state.value.thread ?: return null
                Ran(ModelContextPolicy.toolOutputForModel(out.modelOutput, thread), out.facts, null, out)
            }
        }
    }

    private fun stepStarted(tool: String) = _state.update { it.copy(statusLine = AssistantStatusLine.forTool(tool)) }

    /** The steps already done this turn, shown under the working line (UX: more than "Putting it together…"). */
    private fun stepDone(tool: String) = _state.update {
        val label = AssistantStatusLine.doneStep(tool) ?: return@update it
        if (label in it.steps) it else it.copy(steps = it.steps + label)
    }

    private fun deviceFunctions(): List<AssistantFunctionTool> =
        if (deviceTools == null) emptyList()
        else DeviceToolCatalog.specs.map { AssistantFunctionTool(it.name, it.description, it.parameters, strict = false) }

    private fun turnContext(): TurnContext = TurnContext(
        profileNumber = profile?.id?.toIntOrNull(),
        profileName = profile?.name,
        regionCode = TurnContextPolicy.regionFromLocale(host.regionCode()),
    )

    // ------------------------------------------------------------------ watch data (§4.6, owner decision 2026-12-06)

    /** Consent is the connection's (shown at connect); the one switch is Assistant settings. Whichever profile is active. */
    private suspend fun watchSharing(): WatchSharing =
        WatchSharingPolicy.sharing(prefs.dataNoticeVersion(), prefs.watchSharingOn())

    /** A connection made before the notice named data use sees it once, as a banner; showing it is the notice. */
    private fun showDataNoticeIfNeeded() {
        scope.launch {
            val connected = _state.value.connection is ConnectionUi.SignedIn
            if (!WatchSharingPolicy.needsBanner(connected, prefs.dataNoticeVersion())) return@launch
            prefs.recordDataNotice(WatchSharingPolicy.NOTICE_VERSION)
            _state.update { it.copy(dataNoticeBanner = true) }
        }
    }

    fun dismissDataNotice() = _state.update { it.copy(dataNoticeBanner = false) }

    fun showSettings() {
        scope.launch { _state.update { it.copy(watchSharingOn = prefs.watchSharingOn()) } }
        _state.update { it.copy(screen = PanelScreen.Settings, dataNoticeBanner = false) }
    }

    /** Assistant settings › "Use this profile's watch history". */
    fun setWatchSharing(on: Boolean) {
        _state.update { it.copy(watchSharingOn = on) }
        scope.launch { prefs.setWatchSharingOn(on) }
    }

    private suspend fun fail(turnId: String, failure: AssistantFailure) {
        dispatch(ThreadEvent.TurnFailed(turnId, failure, nowMs()))
    }

    private fun progress(turnId: String) {
        dispatch(ThreadEvent.Progress(turnId, nowMs()))
    }

    private suspend fun pickModel(): String = when (val listed = connection.listModels()) {
        is ConnectionResult.Ok -> AssistantInstructions.pickModel(listed.value.filter { it.listed }.map { it.slug })
        is ConnectionResult.Err -> AssistantInstructions.PREFERRED_MODEL
    }

    private fun TurnToolFacts.withResult(handle: String, output: JsonObject, tool: String): TurnToolFacts {
        val value = ToolValues.fromJson(output)
        val titleTool = tool.removePrefix("tuvora_").startsWith("titles_")
        val titleIds = if (titleTool) {
            ((value as? ToolValue.Obj)?.fields?.get("titles") as? ToolValue.Arr)?.items.orEmpty()
                .mapNotNull { ((it as? ToolValue.Obj)?.fields?.get("id") as? ToolValue.Str)?.value }
        } else emptyList()
        val names = _state.value.titles.filterKeys { it in titleIds }.mapValues { it.value.name }
        return copy(
            results = results + (handle to value),
            handedOut = if (titleIds.isEmpty()) handedOut else handedOut + (HandedOutKind.TITLE to (ids(HandedOutKind.TITLE) + titleIds)),
            titleNames = titleNames + names,
            titleToolsCalled = titleToolsCalled || titleTool,
        )
    }

    /** A device tool's result: its facts, the ids it handed out (by kind) and the names of its titles. */
    private fun TurnToolFacts.withDevice(handle: String, output: JsonObject, tool: String, out: DeviceToolOutcome.Done): TurnToolFacts {
        val handed = handedOut.toMutableMap()
        out.handedOut.forEach { (kind, ids) -> handed[kind] = ids(kind) + ids }
        return copy(
            results = results + (handle to ToolValues.fromJson(output)),
            handedOut = handed,
            titleNames = titleNames + out.titles.mapValues { it.value.name },
            titleToolsCalled = titleToolsCalled || tool.startsWith("titles_") || tool == DeviceToolCatalog.WATCH_HISTORY,
        )
    }

    // ------------------------------------------------------------------ apply

    private suspend fun runApply(turnId: String, call: ApplyCall, rePreviewFirst: Boolean) {
        var send = call
        if (rePreviewFirst) {
            val fresh = rePreview(turnId) ?: return applyFailed(turnId)
            val freshCall = fresh.card.apply
            // The same change, only a fresh token: apply it. A different one: the user sees it first (A1).
            if (freshCall == null || freshCall.argumentsJson != call.argumentsJson) return stale(turnId, fresh)
            send = freshCall
        }
        val response = when (val r = tools.call(send.tool, send.argumentsJson, confirm = send.confirm)) {
            is ToolsResult.Ok -> r.value
            is ToolsResult.Err -> {
                if (r.error is ToolsError.ConfirmRefused) {
                    val fresh = rePreview(turnId) ?: return applyFailed(turnId)
                    return stale(turnId, fresh)
                }
                dispatch(ThreadEvent.ApplyFailed(turnId, ConnectionFailurePolicy.tools(r.error), nowMs()))
                return
            }
        }
        when (val card = response.card) {
            is ToolCard.Done -> {
                // D44: Undo is the server's pre-confirmed inverse; without one the Done line says there is none.
                card.undo?.let { undoCalls[turnId] = it }
                _state.update { s ->
                    s.previews[turnId]?.let { s.copy(previews = s.previews + (turnId to it.copy(undoOffered = card.undo != null))) } ?: s
                }
                dispatch(ThreadEvent.ApplySucceeded(turnId, undoAvailable = card.undo != null, nowMs = nowMs()))
                // AppliedSurfaceRefresh: one pull of the touched surface, so the screen behind changes in place.
                _state.value.previews[turnId]?.let { host.refreshSurface(it.surface) }
                // DR-50: no toast on a TV; the Done line in the thread is the record of it.
            }
            is ToolCard.Preview -> {
                val source = previewSources[turnId]
                stale(turnId, PreviewCardPolicy.build(source?.tool ?: "", card, nowMs()))
            }
            null -> {
                dispatch(ThreadEvent.ApplyFailed(turnId, AssistantErrorPolicy.onToolError(response.errorCode ?: "backend_unavailable", response.retryAfterSeconds), nowMs()))
            }
        }
    }

    /** Undo (D44): sends the server's inverse with its own confirm token; only the Done line's button gets here. */
    private suspend fun runUndo(turnId: String) {
        val call = undoCalls[turnId]
        if (call == null || nowMs() >= call.expiresAtMs) {
            dispatch(ThreadEvent.UndoFailed(turnId, AssistantErrorPolicy.undoChanged(), nowMs()))
            return
        }
        when (val r = tools.call(call.tool, call.argumentsJson, confirm = call.confirm)) {
            is ToolsResult.Ok -> {
                val response = r.value
                if (response.card is ToolCard.Done && !response.isError) {
                    undoCalls.remove(turnId)
                    dispatch(ThreadEvent.UndoSucceeded(turnId, nowMs()))
                    _state.value.previews[turnId]?.let { host.refreshSurface(it.surface) }
                } else {
                    val code = response.errorCode
                    val failure = if (code == null || code in UNDO_CHANGED_CODES) AssistantErrorPolicy.undoChanged()
                    else AssistantErrorPolicy.onToolError(code, response.retryAfterSeconds)
                    dispatch(ThreadEvent.UndoFailed(turnId, failure, nowMs()))
                }
            }
            is ToolsResult.Err -> dispatch(
                ThreadEvent.UndoFailed(
                    turnId,
                    if (r.error is ToolsError.ConfirmRefused) AssistantErrorPolicy.undoChanged() else ConnectionFailurePolicy.tools(r.error),
                    nowMs(),
                ),
            )
        }
    }

    private suspend fun rePreview(turnId: String): PreviewCardPolicy.Built? {
        val source = previewSources[turnId] ?: return null
        val response = (tools.call(source.tool, source.argumentsJson) as? ToolsResult.Ok)?.value ?: return null
        val card = response.card as? ToolCard.Preview ?: return null
        return PreviewCardPolicy.build(source.tool, card, nowMs())
    }

    private fun applyFailed(turnId: String) {
        dispatch(ThreadEvent.ApplyFailed(turnId, AssistantErrorPolicy.onToolError("backend_unavailable"), nowMs()))
    }

    /** A1: the old card becomes Replaced; the fresh one is added below with the notice (reducer). */
    private fun stale(turnId: String, fresh: PreviewCardPolicy.Built) {
        val step = dispatch(ThreadEvent.ApplyStale(turnId, fresh.card, nowMs()))
        val newTurn = step.thread.turns.lastOrNull() ?: return
        if (newTurn.id == turnId) return
        previewSources[turnId]?.let { previewSources[newTurn.id] = it }
        val applyTool = fresh.card.apply?.tool.orEmpty()
        _state.update {
            it.copy(previews = it.previews + (newTurn.id to PreviewExtras(fresh.collections, fresh.details, PreviewCardPolicy.surfaceFor(fresh.card.kind, applyTool), applyTool)))
        }
    }

    // ------------------------------------------------------------------ history

    private fun onProfile(next: AssistantProfile?) {
        if (next?.id == profile?.id) {
            _state.update { it.copy(profileName = next?.name) }
            return
        }
        // Switching profile closes the open chat (kept in its own profile's history); nothing is carried across.
        turnJob?.cancel()
        profile = next
        stored = emptyList()
        previewSources.clear()
        undoCalls.clear()
        _state.update {
            it.copy(thread = null, previews = emptyMap(), recent = RecentChatsUi.Loading, profileName = next?.name, screen = PanelScreen.Chat)
        }
        next?.let { loadRecent(it.id) }
    }

    /** Runs when the assistant opens or the list is asked for — never on a timer (§2.4). */
    private fun loadRecent(profileId: String) {
        scope.launch {
            history.load(profileId)
                .onSuccess { chats ->
                    val trimmed = ChatHistoryPolicy.trim(chats, nowMs())
                    if (trimmed.removedIds.isNotEmpty()) history.replaceAll(profileId, trimmed.kept)
                    stored = trimmed.kept
                    _state.update { it.copy(recent = RecentChatsUi.Loaded(stored.sortedByDescending { c -> c.lastUsedAtMs })) }
                }
                .onFailure { _state.update { it.copy(recent = RecentChatsUi.Failed) } }
        }
    }

    private fun persistSoon(thread: AssistantThread) {
        val p = profile ?: return
        if (thread.profileId != p.id) return
        val write = ChatHistoryPolicy.onChatChanged(historyOn(), thread, stored, nowMs())
        if (write !is HistoryWrite.ReplaceAll) return
        if (write.chats == stored) return
        stored = write.chats
        _state.update { it.copy(recent = RecentChatsUi.Loaded(stored.sortedByDescending { c -> c.lastUsedAtMs })) }
        saveJob?.cancel()
        saveJob = scope.launch { history.replaceAll(write.profileId, write.chats) }
    }

    // ------------------------------------------------------------------ helpers

    private fun emptyThread(): AssistantThread {
        val now = nowMs()
        return AssistantThread(id = newChatId(), profileId = profile?.id.orEmpty(), createdAtMs = now, lastActiveAtMs = now)
    }

    /** DR-50: on a TV nothing leaves by itself; the line stays until the next action clears it ([clearNotice]). */
    private fun showToast(text: String) = _state.update { it.copy(toast = text) }

    fun clearNotice() = _state.update { it.copy(toast = null) }

    private fun statusUi(status: ConnectionStatus): ConnectionUi = when (status) {
        ConnectionStatus.SignedOut -> ConnectionUi.SignedOut
        is ConnectionStatus.SignedIn -> ConnectionUi.SignedIn(status.email)
    }

    private fun ErrorDecision.failure(): AssistantFailure = (this as ErrorDecision.Show).failure

    companion object {
        const val TICK_MS = 1_000L
        const val MANAGE_USAGE_URL = "https://chatgpt.com/settings/usage"
        const val CHATGPT_PLANS_URL = "https://chatgpt.com/pricing"

        /** Told to the model when its call would write: only the person's Apply button saves. */
        val REFUSED_WRITE: String = buildJsonObject {
            put("error", "not_allowed")
            put("message", "Changes are saved only by the person's Apply button on a preview card. Preview the change instead.")
        }.toString()

        /** The per-turn tool cap was reached (8): answer with what is known. */
        val NOT_RUN_BUDGET: String = buildJsonObject {
            put("error", "not_run")
            put("message", "The tool budget for this request is used up. Answer now with what you have, or say it needs a smaller request.")
        }.toString()

        /** The namespace's description: the server's account tools and this device's title tools share it. */
        const val NAMESPACE_DESCRIPTION = "Tuvora: the person's account (tuvora_*) and this device's titles, watch history and TV guide"

        /** The inverse found the thing changed or gone since the apply. */
        val UNDO_CHANGED_CODES = setOf("preview_stale", "preview_required", "not_found", "ambiguous_name")

        /** Tool errors that end the turn with an error card (§6 T1–T7); anything else goes back to the model. */
        val TURN_ENDING_TOOL_ERRORS = setOf(
            "rate_limited", "backend_unavailable", "timeout", "busy_try_again", "provider_unreachable", "provider_timeout",
            "addon_unreachable", "provider_auth_failed", "provider_blocked", "collections_not_editable", "limit_exceeded",
            "group_limit", "too_many_channels", "service_unavailable_in_region",
        )

        fun connectFailure(error: ConnectionError): ConnectFailure = when (error) {
            is ConnectionError.SignIn.Denied -> ConnectFailure.CANCELLED
            ConnectionError.SignIn.TimedOut -> ConnectFailure.TIMED_OUT
            ConnectionError.SignIn.PortInUse -> ConnectFailure.PORT_IN_USE
            ConnectionError.SignIn.BrowserUnavailable -> ConnectFailure.BROWSER_UNAVAILABLE
            ConnectionError.SignIn.PlanScopeMissing, ConnectionError.NotEligible -> ConnectFailure.NOT_ELIGIBLE
            ConnectionError.SecureStorageUnavailable -> ConnectFailure.NO_SECURE_STORAGE
            else -> ConnectFailure.FAILED
        }
    }
}
