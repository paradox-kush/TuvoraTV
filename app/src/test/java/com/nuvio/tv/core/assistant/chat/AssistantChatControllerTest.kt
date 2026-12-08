package com.nuvio.tv.core.assistant.chat

import com.nuvio.tv.core.assistant.api.ApplyCall
import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.AssistantDeviceDataPort
import com.nuvio.tv.core.assistant.api.AssistantHostPort
import com.nuvio.tv.core.assistant.api.GuideRead
import com.nuvio.tv.core.assistant.api.WatchProgressFact
import com.nuvio.tv.core.assistant.api.WatchedFact
import com.nuvio.tv.core.assistant.internal.MemoryAssistantPrefs
import com.nuvio.tv.core.assistant.internal.device.DeviceToolRunner
import com.nuvio.tv.core.assistant.internal.device.WatchSharingPolicy
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import com.nuvio.tv.core.assistant.api.AssistantProfile
import com.nuvio.tv.core.assistant.api.AssistantToolsPort
import com.nuvio.tv.core.assistant.api.ChatHistoryStore
import com.nuvio.tv.core.assistant.api.FailureAction
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.api.RetryRule
import com.nuvio.tv.core.assistant.api.PreviewStatus
import com.nuvio.tv.core.assistant.api.Reply
import com.nuvio.tv.core.assistant.api.StoredChat
import com.nuvio.tv.core.assistant.api.ToolCallResponse
import com.nuvio.tv.core.assistant.api.ToolCard
import com.nuvio.tv.core.assistant.api.ToolKind
import com.nuvio.tv.core.assistant.api.ToolManifest
import com.nuvio.tv.core.assistant.api.ToolsError
import com.nuvio.tv.core.assistant.api.ToolsResult
import com.nuvio.tv.core.assistant.connection.api.AssistantFunctionTool
import com.nuvio.tv.core.assistant.connection.api.AssistantStreamEvent
import com.nuvio.tv.core.assistant.connection.api.ChatGptConnection
import com.nuvio.tv.core.assistant.connection.api.ChatGptHandoverRecord
import com.nuvio.tv.core.assistant.connection.api.ChatGptModel
import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.api.ConnectionResult
import com.nuvio.tv.core.assistant.connection.api.ConnectionStatus
import com.nuvio.tv.core.assistant.connection.api.ResponsesRequest
import com.nuvio.tv.core.assistant.connection.api.SignOutOutcome
import com.nuvio.tv.core.assistant.internal.AssistantSmallTalkPolicy
import com.nuvio.tv.core.assistant.internal.chat.AssistantChatController
import com.nuvio.tv.core.assistant.internal.chat.ConnectionUi
import com.nuvio.tv.core.assistant.internal.chat.PanelScreen
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.Assert.assertEquals
import kotlin.test.assertIs
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantChatControllerTest {
    // ------------------------------------------------------------------ fakes

    private class FakeConnection : ChatGptConnection {
        var status: ConnectionStatus = ConnectionStatus.SignedIn("me@example.com", "app_x")
        val scripts = ArrayDeque<List<AssistantStreamEvent>>()
        val requests = mutableListOf<ResponsesRequest>()

        override suspend fun status() = status
        override suspend fun signOut() = SignOutOutcome(revoked = true)
        override suspend fun listModels(): ConnectionResult<List<ChatGptModel>> = ConnectionResult.Err(ConnectionError.Network)
        override fun respond(request: ResponsesRequest): Flow<AssistantStreamEvent> {
            requests += request
            return flowOf(*scripts.removeFirst().toTypedArray())
        }
        override suspend fun acceptHandover(record: ChatGptHandoverRecord): ConnectionResult<Unit> = ConnectionResult.Ok(Unit)
    }

    private data class ToolCall(val tool: String, val argumentsJson: String, val confirm: String?)

    private class FakeTools : AssistantToolsPort {
        val calls = mutableListOf<ToolCall>()
        val answers = mutableMapOf<String, ArrayDeque<ToolsResult<ToolCallResponse>>>()

        fun answer(tool: String, vararg results: ToolsResult<ToolCallResponse>) {
            answers.getOrPut(tool) { ArrayDeque() }.addAll(results)
        }

        val params = mutableMapOf<String, JsonObject>()

        override suspend fun manifest(): ToolsResult<ToolManifest> = ToolsResult.Ok(
            ToolManifest(
                tools = listOf(PREVIEW, APPLY, LIST).map { AssistantFunctionTool(it, "", params[it] ?: JsonObject(emptyMap()), false) },
                rules = "",
                kinds = mapOf(PREVIEW to ToolKind.PREVIEW, APPLY to ToolKind.APPLY, LIST to ToolKind.READ),
                version = "1",
            ),
        )

        override suspend fun call(tool: String, argumentsJson: String, confirm: String?): ToolsResult<ToolCallResponse> {
            calls += ToolCall(tool, argumentsJson, confirm)
            return answers[tool]?.removeFirstOrNull() ?: error("no scripted answer for $tool")
        }
    }

    private class FakeHistory : ChatHistoryStore {
        val byProfile = mutableMapOf<String, List<StoredChat>>()
        val loads = mutableListOf<String>()
        val deletedAll = mutableListOf<String>()
        override suspend fun load(profileId: String): Result<List<StoredChat>> {
            loads += profileId
            return Result.success(byProfile[profileId].orEmpty())
        }
        override suspend fun replaceAll(profileId: String, chats: List<StoredChat>): Result<Unit> {
            byProfile[profileId] = chats
            return Result.success(Unit)
        }
        override suspend fun delete(profileId: String, chatId: String): Result<Unit> {
            byProfile[profileId] = byProfile[profileId].orEmpty().filterNot { it.id == chatId }
            return Result.success(Unit)
        }
        override suspend fun deleteAll(profileId: String): Result<Unit> {
            deletedAll += profileId
            byProfile.remove(profileId)
            return Result.success(Unit)
        }
    }

    private class FakeHost : AssistantHostPort {
        val profile = MutableStateFlow<AssistantProfile?>(AssistantProfile("1", "Kai"))
        override val activeProfile: StateFlow<AssistantProfile?> = profile
        val refreshed = mutableListOf<String>()
        val opened = mutableListOf<String>()
        override fun refreshSurface(surface: String) { refreshed += surface }
        override fun openInBrowser(url: String) { opened += url }
        override fun regionCode(): String? = "gb"
        var signedIn = true
        override fun isSignedInToTuvora(): Boolean = signedIn
    }

    private class FakeDeviceData : AssistantDeviceDataPort {
        var progress = listOf<WatchProgressFact>()
        override suspend fun titleDatabase(path: String, query: Map<String, String>): String = """{"results":[]}"""
        override fun titleLanguage() = "en-US"
        override suspend fun watchProgress() = progress
        override suspend fun watched() = emptyList<WatchedFact>()
        override suspend fun guide(query: String?, fromMs: Long, toMs: Long, limit: Int): GuideRead = GuideRead.Failed
    }

    private class Rig(scope: TestScope, withDevice: Boolean = false) {
        val device = FakeDeviceData()
        val prefs = MemoryAssistantPrefs()
        val connection = FakeConnection()
        val tools = FakeTools()
        val history = FakeHistory()
        val host = FakeHost()
        private var ids = 0
        var signIns = 0
        val controller = AssistantChatController(
            connection = connection,
            tools = tools,
            history = history,
            host = host,
            scope = scope.backgroundScope,
            nowMs = { BASE_MS + scope.testScheduler.currentTime },
            hourOfDay = { 20 },
            newChatId = { "chat-${++ids}" },
            deviceTools = if (!withDevice) null else DeviceToolRunner(
                data = device, nowMs = { BASE_MS }, zone = { ZoneOffset.UTC }, currentYear = { 2026 }, today = { "2026-12-05" }, region = { "GB" },
            ),
            prefs = prefs,
            onSignIn = { signIns++ },
        )
        val thread get() = controller.state.value.thread
        val lastReply get() = thread?.turns?.last()?.reply
    }

    private fun previewResponse(hash: String, token: String) = ToolsResult.Ok(
        ToolCallResponse(
            tool = PREVIEW, kind = ToolKind.PREVIEW, isError = false, modelOutput = """{"ok":true}""", output = null,
            errorCode = null, retryAfterSeconds = null,
            card = ToolCard.Preview(
                preview = JsonObject(mapOf("summary" to JsonPrimitive("1 collection created"))),
                apply = ApplyCall(APPLY, """{"preview_hash":"$hash"}""", token, BASE_MS + 10 * 60_000),
                destructive = false, stale = false, collections = emptyList(),
            ),
        ),
    )

    private val doneResponse = ToolsResult.Ok(
        ToolCallResponse(APPLY, ToolKind.APPLY, false, """{"ok":true}""", null, null, null, ToolCard.Done(JsonObject(emptyMap()))),
    )

    private fun callPreview() = listOf(
        AssistantStreamEvent.FunctionCall("call-1", PREVIEW, "tuvora", """{"name":"Rainy Sunday"}"""),
        AssistantStreamEvent.Completed(null),
    )

    private val textReply = listOf(AssistantStreamEvent.TextDelta(null, "Here it is.\n"), AssistantStreamEvent.Completed(null))

    /** Sends one message that previews a collection; returns the rig with a Live preview. */
    private fun TestScope.livePreview(): Rig {
        val rig = Rig(this)
        runCurrent()
        rig.connection.scripts += callPreview()
        rig.connection.scripts += textReply
        rig.tools.answer(PREVIEW, previewResponse("h1", "tok-1"))
        rig.controller.open()
        rig.controller.send("Make a rainy Sunday collection")
        runCurrent()
        return rig
    }

    // ------------------------------------------------------------------ tests

    // ------------------------------------------------------------------ F14 / F17: no Tuvora account

    @Test
    fun `opening Ask with no Tuvora account shows the gate and asks nothing`() = runTest {
        val rig = Rig(this)
        rig.host.signedIn = false
        runCurrent()
        rig.controller.open()
        runCurrent()
        assertTrue("the gate shows", rig.controller.state.value.needsTuvoraAccount)
        assertTrue("the panel is open on it", rig.controller.state.value.open)
        assertTrue("no model request", rig.connection.requests.isEmpty())
        assertTrue("no tool call", rig.tools.calls.isEmpty())
    }

    @Test
    fun `opening Ask with a Tuvora account shows no gate`() = runTest {
        val rig = Rig(this)
        runCurrent()
        rig.controller.open()
        assertFalse(rig.controller.state.value.needsTuvoraAccount)
    }

    @Test
    fun `Sign in closes the panel and goes to the sign-in screen, then the next open re-checks`() = runTest {
        val rig = Rig(this)
        rig.host.signedIn = false
        runCurrent()
        rig.controller.open()
        rig.controller.signIn()
        assertEquals("one trip to sign-in", 1, rig.signIns)
        assertFalse("the panel closed first", rig.controller.state.value.open)
        rig.host.signedIn = true
        rig.controller.open()
        assertFalse("signed in on return: the gate is gone", rig.controller.state.value.needsTuvoraAccount)
        assertTrue(rig.controller.state.value.open)
    }

    @Test
    fun `Not now closes the panel without signing in`() = runTest {
        val rig = Rig(this)
        rig.host.signedIn = false
        runCurrent()
        rig.controller.open()
        rig.controller.close()
        assertFalse(rig.controller.state.value.open)
        assertEquals(0, rig.signIns)
    }

    @Test
    fun `a relay 401 during connect lands on the gate and leaves the pairing screen`() = runTest {
        val rig = Rig(this)
        runCurrent()
        rig.controller.open()
        rig.controller.connect()
        assertIs<ConnectionUi.Pairing>(rig.controller.state.value.connection)
        rig.controller.tuvoraAccountRequired()
        assertTrue(rig.controller.state.value.needsTuvoraAccount)
        assertEquals("back to the first-run text, nothing half connected", ConnectionUi.SignedOut, rig.controller.state.value.connection)
    }

    @Test
    fun `a Tuvora 401 mid-chat is a sign-in card with no Retry, never the server-didn't-answer card`() = runTest {
        val rig = Rig(this)
        runCurrent()
        rig.connection.scripts += callPreview()
        rig.tools.answer(PREVIEW, ToolsResult.Err(ToolsError.NotSignedInToTuvora))
        rig.controller.open()
        rig.controller.send("Make a rainy Sunday collection")
        runCurrent()
        val failure = assertIs<Reply.Failed>(rig.lastReply).failure
        assertEquals(FailureCopy.A1_NEEDS_TUVORA_ACCOUNT, failure.copy)
        assertEquals(listOf(FailureAction.SIGN_IN_TUVORA), failure.actions)
        assertEquals(RetryRule.Never, failure.retry)
        rig.controller.failureAction(rig.thread!!.turns.last().id, FailureAction.SIGN_IN_TUVORA)
        assertEquals(1, rig.signIns)
    }

    @Test
    fun `a preview tool call settles a live preview card and never sends a confirm token`() = runTest {
        val rig = livePreview()
        val reply = assertIs<Reply.Preview>(rig.lastReply)
        assertEquals(PreviewStatus.LIVE, reply.status)
        assertEquals(listOf(ToolCall(PREVIEW, """{"name":"Rainy Sunday"}""", null)), rig.tools.calls)
        assertEquals("the tool output went back to the model once", 2, rig.connection.requests.size)
        assertTrue("the token never reaches the model", rig.connection.requests.none { r -> r.input.any { "tok-1" in it.toString() } })
    }

    @Test
    fun `apply sends the confirm token and pulls the touched surface`() = runTest {
        val rig = livePreview()
        rig.tools.answer(APPLY, doneResponse)
        val turnId = rig.thread!!.turns.last().id
        rig.controller.apply(turnId)
        runCurrent()
        assertEquals(ToolCall(APPLY, """{"preview_hash":"h1"}""", "tok-1"), rig.tools.calls.last())
        assertEquals(PreviewStatus.APPLIED, assertIs<Reply.Preview>(rig.lastReply).status)
        assertEquals(listOf("collections"), rig.host.refreshed)
    }

    @Test
    fun `a write the model asks for is refused and never reaches the server`() = runTest {
        val rig = Rig(this)
        runCurrent()
        rig.connection.scripts += listOf(
            AssistantStreamEvent.FunctionCall("call-1", APPLY, "tuvora", """{"preview_hash":"h1"}"""),
            AssistantStreamEvent.Completed(null),
        )
        rig.connection.scripts += textReply
        rig.controller.open()
        rig.controller.send("Just save it")
        runCurrent()
        assertTrue("no tool call reached the server", rig.tools.calls.isEmpty())
        assertTrue("the model was told no", rig.connection.requests[1].input.any { "not_allowed" in it.toString() })
        assertIs<Reply.Answer>(rig.lastReply)
    }

    @Test
    fun `a refused confirm token shows the fresh preview and replaces the old one`() = runTest {
        val rig = livePreview()
        val first = rig.thread!!.turns.last().id
        rig.tools.answer(APPLY, ToolsResult.Err(ToolsError.ConfirmRefused("confirm_invalid")))
        rig.tools.answer(PREVIEW, previewResponse("h2", "tok-2"))
        rig.controller.apply(first)
        runCurrent()
        val turns = rig.thread!!.turns
        assertEquals(PreviewStatus.REPLACED, (turns.first { it.id == first }.reply as Reply.Preview).status)
        val fresh = assertIs<Reply.Preview>(turns.last().reply)
        assertEquals(PreviewStatus.LIVE, fresh.status)
        assertEquals("tok-2", fresh.card.apply?.confirm)
        assertTrue("nothing was saved", rig.host.refreshed.isEmpty())
    }

    @Test
    fun `small talk is answered on the device with no model request`() = runTest {
        val rig = Rig(this)
        runCurrent()
        rig.controller.open()
        rig.controller.send("hi")
        runCurrent()
        assertTrue(rig.connection.requests.isEmpty())
        assertEquals(listOf<AnswerBlock>(AnswerBlock.Text("Hello. What can I help with?")), assertIs<Reply.Answer>(rig.lastReply).blocks)
        rig.controller.send("apply it")
        runCurrent()
        assertEquals(AssistantSmallTalkPolicy.NO_PREVIEW, (assertIs<Reply.Answer>(rig.lastReply).blocks.single() as AnswerBlock.Text).body)
    }

    @Test
    fun `chats are kept per profile and switching profile closes the chat`() = runTest {
        val rig = Rig(this)
        runCurrent()
        rig.connection.scripts += textReply
        rig.controller.open()
        rig.controller.send("What should I watch tonight?")
        runCurrent()
        assertEquals("saved under profile 1", listOf("chat-1"), rig.history.byProfile["1"]?.map { it.id })
        rig.host.profile.value = AssistantProfile("2", "Sam")
        runCurrent()
        assertNull("profile 1's chat is not shown to profile 2", rig.thread)
        assertEquals(listOf("1", "2"), rig.history.loads)
        assertNull(rig.history.byProfile["2"])
    }

    @Test
    fun `delete chats removes this profile's chats`() = runTest {
        val rig = Rig(this)
        runCurrent()
        rig.connection.scripts += textReply
        rig.controller.open()
        rig.controller.send("What should I watch tonight?")
        runCurrent()
        rig.controller.askDeleteChats()
        assertEquals(PanelScreen.ConfirmDeleteChats, rig.controller.state.value.screen)
        rig.controller.confirmDeleteChats()
        runCurrent()
        assertEquals(listOf("1"), rig.history.deletedAll)
        assertNull(rig.thread)
    }

    @Test
    fun `connecting shows the pairing screen then the plan notice then the signed in chat`() = runTest {
        val rig = Rig(this)
        rig.connection.status = ConnectionStatus.SignedOut
        runCurrent()
        assertEquals(ConnectionUi.SignedOut, rig.controller.state.value.connection)
        rig.controller.connect()
        assertIs<ConnectionUi.Pairing>(rig.controller.state.value.connection, "TV: the QR pairing screen, never a browser")
        rig.controller.pairingDelivered("me@example.com")
        runCurrent()
        assertEquals(ConnectionUi.PlanNotice("me@example.com"), rig.controller.state.value.connection)
        rig.controller.dismissPlanNotice()
        assertEquals(ConnectionUi.SignedIn("me@example.com"), rig.controller.state.value.connection)
    }

    @Test
    fun `a pairing without an eligible plan says so instead of retrying`() = runTest {
        val rig = Rig(this)
        rig.connection.status = ConnectionStatus.SignedOut
        runCurrent()
        rig.controller.connect()
        rig.controller.pairingClosed(com.nuvio.tv.core.assistant.internal.chat.ConnectFailure.NOT_ELIGIBLE)
        runCurrent()
        assertEquals(ConnectionUi.ConnectFailed(com.nuvio.tv.core.assistant.internal.chat.ConnectFailure.NOT_ELIGIBLE), rig.controller.state.value.connection)
    }

    @Test
    fun `the usage limit ends the turn with E2 and marks the plan line`() = runTest {
        val rig = Rig(this)
        runCurrent()
        rig.connection.scripts += listOf(AssistantStreamEvent.Failed(ConnectionError.UsageLimitReached))
        rig.controller.open()
        rig.controller.send("What should I watch tonight?")
        runCurrent()
        assertEquals(FailureCopy.E2_USAGE_LIMIT, assertIs<Reply.Failed>(rig.lastReply).failure.copy)
        assertTrue(rig.controller.state.value.limitReached)
    }

    @Test
    fun `DR-50 the Deleted line stays until the next action and never fades by itself`() = runTest {
        val rig = Rig(this)
        runCurrent()
        rig.controller.open()
        rig.controller.showRecentChats()
        runCurrent()
        rig.controller.askDeleteChats()
        rig.controller.confirmDeleteChats()
        runCurrent()
        assertEquals("the line is shown", "Deleted.", rig.controller.state.value.toast)
        testScheduler.advanceTimeBy(10 * 60_000L)
        runCurrent()
        assertEquals("still there ten minutes later: nothing leaves by itself on a TV", "Deleted.", rig.controller.state.value.toast)
        rig.connection.scripts += textReply
        rig.controller.send("What should I watch tonight?")
        assertNull("the next action clears it", rig.controller.state.value.toast)
    }

    @Test
    fun `sources open in the system browser and only over https`() = runTest {
        val rig = Rig(this)
        rig.controller.openSource("https://example.com/a")
        rig.controller.openSource("javascript:alert(1)")
        assertEquals(listOf("https://example.com/a"), rig.host.opened)
    }

    // ------------------------------------------------------------------ device facts, consent, undo

    @Test
    fun `server tool calls get this profile and country without asking`() = runTest {
        val rig = Rig(this)
        rig.tools.params[PREVIEW] = Json.parseToJsonElement("""{"type":"object","properties":{"profile":{},"region":{},"name":{}}}""") as JsonObject
        runCurrent()
        rig.connection.scripts += callPreview()
        rig.connection.scripts += textReply
        rig.tools.answer(PREVIEW, previewResponse("h1", "tok-1"))
        rig.controller.open()
        rig.controller.send("Make a rainy Sunday collection")
        runCurrent()
        assertEquals(
            Json.parseToJsonElement("""{"name":"Rainy Sunday","profile":1,"region":"GB"}"""),
            Json.parseToJsonElement(rig.tools.calls.single().argumentsJson))
        assertTrue(rig.connection.requests.first().instructions.contains("never ask which profile or which country"))
    }

    @Test
    fun `a history question on a connected account runs the tool with no consent card`() = runTest {
        val rig = Rig(this, withDevice = true)
        rig.connection.status = ConnectionStatus.SignedOut
        rig.device.progress = listOf(WatchProgressFact("tt1", "movie", "Heat", null, null, null, 50, false, 1))
        runCurrent()
        rig.controller.open()
        rig.controller.connect()
        rig.controller.pairingDelivered("me@example.com")
        runCurrent()
        rig.controller.dismissPlanNotice()
        rig.connection.scripts += listOf(
            AssistantStreamEvent.FunctionCall("call-h", "watch_history", "tuvora", "{}"),
            AssistantStreamEvent.Completed(null),
        )
        rig.connection.scripts += textReply
        rig.controller.send("Something like what I watched")
        runCurrent()
        assertIs<Reply.Answer>(rig.lastReply, "no consent question: connecting was the consent")
        assertTrue("the history went into the request", rig.connection.requests.last().input.any { "Heat" in it.toString() })
    }

    private val historyCall = listOf(
        AssistantStreamEvent.FunctionCall("call-h", "watch_history", "tuvora", "{}"),
        AssistantStreamEvent.Completed(null),
    )

    @Test
    fun `with history sharing off the tool says so and nothing is read or asked`() = runTest {
        val rig = Rig(this, withDevice = true)
        rig.prefs.recordDataNotice(WatchSharingPolicy.NOTICE_VERSION)
        rig.device.progress = listOf(WatchProgressFact("tt1", "movie", "Heat", null, null, null, 50, false, 1))
        runCurrent()
        rig.controller.open()
        rig.controller.showSettings()
        rig.controller.setWatchSharing(false)
        runCurrent()
        assertFalse(rig.prefs.watchSharingOn())
        rig.controller.backToChat()
        rig.connection.scripts += historyCall
        rig.connection.scripts += textReply
        rig.controller.send("Something like what I watched")
        runCurrent()
        assertIs<Reply.Answer>(rig.lastReply, "no card: the reply relays it")
        val sent = rig.connection.requests.last().input.joinToString { it.toString() }
        assertTrue("the model is told sharing is off", DeviceToolRunner.SHARING_OFF in sent)
        assertFalse("Heat" in sent)
    }

    @Test
    fun `a connection older than the notice sees it once as a banner and that records it`() = runTest {
        val rig = Rig(this, withDevice = true)
        runCurrent()
        rig.controller.open()
        runCurrent()
        assertTrue(rig.controller.state.value.dataNoticeBanner)
        assertEquals(WatchSharingPolicy.NOTICE_VERSION, rig.prefs.dataNoticeVersion())
        rig.controller.dismissDataNotice()
        rig.controller.close()
        rig.controller.open()
        runCurrent()
        assertFalse("once only", rig.controller.state.value.dataNoticeBanner)
    }

    @Test
    fun `connecting records the notice and disconnecting forgets it`() = runTest {
        val rig = Rig(this)
        rig.connection.status = ConnectionStatus.SignedOut
        runCurrent()
        rig.controller.connect()
        rig.controller.pairingDelivered("me@example.com")
        runCurrent()
        assertEquals(WatchSharingPolicy.NOTICE_VERSION, rig.prefs.dataNoticeVersion())
        rig.controller.dismissPlanNotice()
        rig.controller.open()
        runCurrent()
        assertFalse("the connect screen already said it", rig.controller.state.value.dataNoticeBanner)
        rig.controller.confirmDisconnect()
        runCurrent()
        assertNull(rig.prefs.dataNoticeVersion())
    }

    @Test
    fun `undo sends the server's inverse with its own token and refreshes the surface`() = runTest {
        val rig = livePreview()
        val undo = ApplyCall("tuvora_delete_collection", """{"profile":1,"collection":"Rainy Sunday","preview_hash":"u1"}""", "undo-tok", BASE_MS + 15 * 60_000)
        rig.tools.answer(APPLY, ToolsResult.Ok(ToolCallResponse(APPLY, ToolKind.APPLY, false, "{}", null, null, null, ToolCard.Done(JsonObject(emptyMap()), undo))))
        rig.tools.answer("tuvora_delete_collection", doneResponse)
        val turnId = rig.thread!!.turns.last().id
        rig.controller.apply(turnId)
        runCurrent()
        rig.controller.undo(turnId)
        runCurrent()
        assertEquals(ToolCall("tuvora_delete_collection", undo.argumentsJson, "undo-tok"), rig.tools.calls.last())
        assertEquals(PreviewStatus.UNDONE, assertIs<Reply.Preview>(rig.lastReply).status)
        assertEquals(listOf("collections", "collections"), rig.host.refreshed)
    }

    @Test
    fun `an undo the server refuses says the change moved on`() = runTest {
        val rig = livePreview()
        val undo = ApplyCall("tuvora_delete_collection", "{}", "undo-tok", BASE_MS + 15 * 60_000)
        rig.tools.answer(APPLY, ToolsResult.Ok(ToolCallResponse(APPLY, ToolKind.APPLY, false, "{}", null, null, null, ToolCard.Done(JsonObject(emptyMap()), undo))))
        rig.tools.answer("tuvora_delete_collection", ToolsResult.Ok(ToolCallResponse("tuvora_delete_collection", ToolKind.APPLY, true, "{}", null, "preview_stale", null, null)))
        val turnId = rig.thread!!.turns.last().id
        rig.controller.apply(turnId)
        runCurrent()
        rig.controller.undo(turnId)
        runCurrent()
        val reply = assertIs<Reply.Preview>(rig.lastReply)
        assertEquals(PreviewStatus.APPLIED, reply.status)
        assertEquals(FailureCopy.U1_UNDO_CHANGED, reply.failure?.copy)
    }

    private companion object {
        const val BASE_MS = 1_800_000_000_000L
        const val PREVIEW = "tuvora_preview_collection_changes"
        const val APPLY = "tuvora_apply_collection_changes"
        const val LIST = "tuvora_list_collections"
    }
}
