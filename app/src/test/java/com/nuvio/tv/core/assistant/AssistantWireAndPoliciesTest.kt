package com.nuvio.tv.core.assistant

import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.api.PreviewKind
import com.nuvio.tv.core.assistant.api.PreviewStatus
import com.nuvio.tv.core.assistant.api.StoredCard
import com.nuvio.tv.core.assistant.api.StoredCardKind
import com.nuvio.tv.core.assistant.api.StoredChat
import com.nuvio.tv.core.assistant.api.StoredTurn
import com.nuvio.tv.core.assistant.api.ToolCard
import com.nuvio.tv.core.assistant.api.ToolKind
import com.nuvio.tv.core.assistant.api.ToolsError
import com.nuvio.tv.core.assistant.internal.AssistantSmallTalkPolicy
import com.nuvio.tv.core.assistant.internal.PreviewCardPolicy
import com.nuvio.tv.core.assistant.internal.history.StoredChatCodec
import com.nuvio.tv.core.assistant.internal.endpoint.ToolsWire
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/** The `/api/assistant/tools` contract (nuvio-web endpoint.ts), decoded without the network. */
class ToolsWireTest {
    private val previewBody = """
        {"tool":"tuvora_preview_collection_changes","kind":"preview","is_error":false,"model_output":"Preview ready.",
         "card":{"kind":"preview","preview":{"summary":{"collections_created":1,"tabs_added":3,"tabs_removed":0},"warnings":["One tab has no cover yet."]},
           "apply":{"tool":"tuvora_apply_collection_changes","arguments":{"preview_hash":"h1","ops":[1]},"destructive":false,
                    "confirm":"tok-secret","expires_at":"2026-12-04T10:15:00Z"},
           "collections":[{"id":"c1","title":"Rainy Sunday","is_new":true,"tabs":[{"id":"t1","title":"Noir","cover_emoji":"🌧","cover_renders_on_apply":true}]}]}}
    """.trimIndent()

    @Test
    fun `manifest reads tools kinds and rules`() {
        val m = assertNotNull(ToolsWire.manifest("""{"version":"1","rules":"Be kind.","namespace":{"tools":[{"name":"tuvora_list_collections","description":"d","parameters":{"type":"object"},"strict":true}]},"kinds":{"tuvora_list_collections":"read","tuvora_apply_x":"apply"}}"""))
        assertEquals(listOf("tuvora_list_collections"), m.tools.map { it.name })
        assertTrue(m.tools.single().strict)
        assertEquals(ToolKind.APPLY, m.kinds["tuvora_apply_x"])
        assertEquals("Be kind.", m.rules)
    }

    @Test
    fun `a preview card keeps the confirm token and the arguments as an object`() {
        val r = assertNotNull(ToolsWire.callResponse(previewBody))
        assertEquals(ToolKind.PREVIEW, r.kind)
        val card = assertIs<ToolCard.Preview>(r.card)
        val apply = assertNotNull(card.apply)
        assertEquals("tok-secret", apply.confirm)
        assertEquals("tuvora_apply_collection_changes", apply.tool)
        assertEquals("h1", Json.parseToJsonElement(apply.argumentsJson).jsonObject["preview_hash"]?.jsonPrimitive?.content)
        assertEquals(1_796_379_300_000L, apply.expiresAtMs)
        assertEquals("Rainy Sunday", card.collections.single().title)
        assertTrue(card.collections.single().tabs.single().coverRendersOnApply)
        assertFalse("the token never reaches a log line", apply.toString().contains("tok-secret"))
    }

    @Test
    fun `http refusals map to typed errors`() {
        assertEquals(ToolsError.NotSignedInToTuvora, ToolsWire.httpError(401, "", null))
        assertEquals(ToolsError.RateLimited(30), ToolsWire.httpError(429, "{}", "30"))
        assertEquals(ToolsError.ConfirmRefused("confirm_invalid"), ToolsWire.httpError(403, """{"error":{"code":"confirm_invalid"}}""", null))
        assertEquals(ToolsError.Unavailable(503), ToolsWire.httpError(503, "", null))
        assertEquals(ToolsError.Unavailable(404), ToolsWire.httpError(404, "", null))
        assertEquals(ToolsError.BadRequest(400, "bad_args"), ToolsWire.httpError(400, """{"error":{"code":"bad_args"}}""", null))
    }

    @Test
    fun `the request body sends arguments as an object and confirm only when given`() {
        val withConfirm = Json.parseToJsonElement(ToolsWire.requestBody("t", """{"a":1}""", "tok")).jsonObject
        assertIs<JsonObject>(withConfirm["arguments"])
        assertEquals("tok", withConfirm["confirm"]?.jsonPrimitive?.content)
        val without = Json.parseToJsonElement(ToolsWire.requestBody("t", """{"a":1}""", null)).jsonObject
        assertNull(without["confirm"])
    }

    @Test
    fun `an unreadable body is null rather than a guess`() {
        assertNull(ToolsWire.callResponse("not json"))
        assertNull(ToolsWire.callResponse("""{"tool":"x","kind":"weird"}"""))
    }
}

class PreviewCardPolicyTest {
    @Test
    fun `a new collection preview builds its caption summary and surface`() {
        val r = assertNotNull(ToolsWire.callResponse(
            """{"tool":"tuvora_preview_collection_changes","kind":"preview","model_output":"","card":{"kind":"preview",
               "preview":{"summary":{"collections_created":1,"tabs_added":3,"tabs_removed":0},"warnings":["w1"]},
               "apply":{"tool":"tuvora_apply_collection_changes","arguments":{},"confirm":"c","expires_at":"2026-12-04T10:15:00Z"},
               "collections":[{"id":"c1","title":"Rainy Sunday","is_new":true,"tabs":[]}]}}""",
        ))
        val built = PreviewCardPolicy.build("tuvora_preview_collection_changes", r.card as ToolCard.Preview, nowMs = 5)
        assertEquals(PreviewKind.COLLECTION, built.card.kind)
        assertEquals("A new collection: Rainy Sunday", built.card.caption)
        assertEquals("zeros left out, singular for one", "1 collection created · 3 tabs added", built.card.summary)
        assertEquals(listOf("w1"), built.details)
        assertEquals("c1", built.card.target)
        assertTrue("a collection apply can come back with an Undo (D44)", built.card.undoSupported)
        assertEquals("collections", PreviewCardPolicy.surfaceFor(built.card.kind, "tuvora_apply_collection_changes"))
    }

    @Test
    fun `kinds and surfaces follow the tool names`() {
        assertEquals(PreviewKind.DELETE, PreviewCardPolicy.kindOf("tuvora_preview_x", "tuvora_delete_playlist"))
        assertEquals(PreviewKind.HOME_LAYOUT, PreviewCardPolicy.kindOf("tuvora_preview_home_layout_changes"))
        assertEquals("home_catalog_settings", PreviewCardPolicy.surfaceFor(PreviewKind.HOME_LAYOUT, ""))
        assertEquals("iptv_playlists", PreviewCardPolicy.surfaceFor(PreviewKind.DELETE, "tuvora_delete_playlist"))
        assertEquals("iptv_overlay", PreviewCardPolicy.surfaceFor(PreviewKind.LIVE_TV, ""))
    }
}

class AssistantSmallTalkPolicyTest {
    @Test
    fun `greetings and thanks never reach the model`() {
        assertEquals("Hello. What can I help with?", AssistantSmallTalkPolicy.reply("Hi!", hasLivePreview = false))
        assertEquals("Any time.", AssistantSmallTalkPolicy.reply("thanks.", hasLivePreview = false))
    }

    @Test
    fun `typing apply never applies and says to press the button`() {
        assertEquals(AssistantSmallTalkPolicy.NEEDS_BUTTON, AssistantSmallTalkPolicy.reply("apply it", hasLivePreview = true))
        assertEquals(AssistantSmallTalkPolicy.NO_PREVIEW, AssistantSmallTalkPolicy.reply("go ahead", hasLivePreview = false))
    }

    @Test
    fun `yes and real requests go to the model`() {
        assertNull("yes answers questions", AssistantSmallTalkPolicy.reply("yes", hasLivePreview = true))
        assertNull(AssistantSmallTalkPolicy.reply("make a collection of rainy day films", hasLivePreview = false))
    }
}

class StoredChatCodecTest {
    private val chat = StoredChat(
        id = "a", profileId = "1", title = "Rainy films", createdAtMs = 1, lastMessageAtMs = 2, lastUsedAtMs = 3,
        turns = listOf(
            StoredTurn("Rainy films", null, StoredCard(StoredCardKind.ANSWER, blocks = listOf(AnswerBlock.Text("Here."), AnswerBlock.Posters(listOf("tt1"), "Rain", null)))),
            StoredTurn("Make it a collection", null, StoredCard(StoredCardKind.PREVIEW, caption = "A new collection", summary = "1 collection created", previewStatus = PreviewStatus.APPLIED, previewKind = PreviewKind.COLLECTION)),
            StoredTurn("again", null, StoredCard(StoredCardKind.FAILED, failure = FailureCopy.E2_USAGE_LIMIT)),
        ),
        earlierTurnsRemoved = true,
    )

    @Test
    fun `chats round trip`() {
        assertEquals(listOf(chat), StoredChatCodec.decode(StoredChatCodec.encode(listOf(chat))))
    }

    @Test
    fun `the file never holds a confirm token or hash because the type has none`() {
        val text = StoredChatCodec.encode(listOf(chat))
        assertFalse("confirm" in text || "preview_hash" in text)
    }

    @Test
    fun `an unreadable or newer file is a failure not an empty list`() {
        assertNull(StoredChatCodec.decode("{garbage"))
        assertNull(StoredChatCodec.decode("""{"version":99,"chats":[]}"""))
    }
}
