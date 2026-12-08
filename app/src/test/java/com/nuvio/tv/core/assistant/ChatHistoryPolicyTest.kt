package com.nuvio.tv.core.assistant

import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.AnswerPhase
import com.nuvio.tv.core.assistant.api.ApplyCall
import com.nuvio.tv.core.assistant.api.AssistantThread
import com.nuvio.tv.core.assistant.api.PreviewCard
import com.nuvio.tv.core.assistant.api.PreviewKind
import com.nuvio.tv.core.assistant.api.PreviewStatus
import com.nuvio.tv.core.assistant.api.Reply
import com.nuvio.tv.core.assistant.api.StoredCardKind
import com.nuvio.tv.core.assistant.api.StoredChat
import com.nuvio.tv.core.assistant.api.StoredTurn
import com.nuvio.tv.core.assistant.api.ThreadEvent
import com.nuvio.tv.core.assistant.api.Turn
import com.nuvio.tv.core.assistant.api.TurnDeadline
import com.nuvio.tv.core.assistant.internal.AccountEvent
import com.nuvio.tv.core.assistant.internal.AssistantThreadReducer
import com.nuvio.tv.core.assistant.internal.AssistantTurnBudget
import com.nuvio.tv.core.assistant.internal.ChatHistoryPolicy
import com.nuvio.tv.core.assistant.internal.HistoryWrite
import com.nuvio.tv.core.assistant.internal.ReopenDecision
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import kotlin.test.assertIs
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class ChatHistoryPolicyTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 100 * day

    private fun chat(id: String, usedAt: Long, messageAt: Long = usedAt, turns: Int = 1, text: String = "hello") = StoredChat(
        id = id, profileId = "p1", title = id, createdAtMs = 0, lastMessageAtMs = messageAt, lastUsedAtMs = usedAt,
        turns = List(turns) { StoredTurn("$text $it", "reply", null) },
    )

    @Test
    fun `keeps the 20 chats used most recently`() {
        val chats = (1..23).map { chat("c$it", usedAt = now - it * 1000) }
        val result = ChatHistoryPolicy.trim(chats, now)
        assertEquals("20 per profile", 20, result.kept.size)
        assertEquals("used longest ago go first", listOf("c21", "c22", "c23"), result.removedIds.sorted())
    }

    @Test
    fun `drops chats whose last message is 30 days old`() {
        val result = ChatHistoryPolicy.trim(listOf(chat("new", now - day), chat("old", now - day, messageAt = now - 30 * day)), now)
        assertEquals("age counts from the last message", listOf("new"), result.kept.map { it.id })
    }

    @Test
    fun `keeps the newest 50 turns of a long chat and says so`() {
        val long = chat("long", now, turns = 60)
        val kept = ChatHistoryPolicy.trim(listOf(long), now).kept.single()
        assertEquals("50 turns", 50, kept.turns.size)
        assertEquals("oldest turns leave", "hello 10", kept.turns.first().message)
        assertTrue("Earlier messages were removed to save space", kept.earlierTurnsRemoved)
    }

    @Test
    fun `size cap drops the chat used longest ago until the profile fits 2 MB`() {
        val big = "x".repeat(20_000)
        // Each chat ~ 50 turns x 20 kB = ~1 MB.
        val chats = listOf(chat("a", now - 3, turns = 50, text = big), chat("b", now - 2, turns = 50, text = big), chat("c", now - 1, turns = 50, text = big))
        val result = ChatHistoryPolicy.trim(chats, now)
        assertEquals("least recently used goes", listOf("a"), result.removedIds)
        assertTrue("fits", result.kept.sumOf { ChatHistoryPolicy.estimatedBytes(it) } <= ChatHistoryPolicy.MAX_BYTES_PER_PROFILE)
    }

    @Test
    fun `trims by count before age`() {
        // 21 chats: the least used one is fresh, the most used one is 31 days old by message.
        val chats = (1..20).map { chat("c$it", usedAt = now - it * 1000) } + chat("stale", usedAt = now, messageAt = now - 31 * day)
        val result = ChatHistoryPolicy.trim(chats, now)
        assertEquals("count removes c20 first, then age removes stale", listOf("c20", "stale"), result.removedIds)
    }

    private fun threadWithLivePreview(): AssistantThread {
        val card = PreviewCard(PreviewKind.LIVE_TV, "Hide shopping channels", "214 hidden", apply = ApplyCall("tuvora_apply_live_tv_changes", "{\"preview_hash\":\"secret-hash\"}", confirm = "secret-confirm-token", expiresAtMs = now + 900_000), destructive = false, createdAtMs = now, undoSupported = true)
        val working = Reply.Working(TurnDeadline(com.nuvio.tv.core.iptv.BoundedLoad.begin(com.nuvio.tv.core.iptv.LoadSurface.ASSISTANT_TURN, now), now + 1))
        return AssistantThread(
            id = "c1", profileId = "p1", createdAtMs = now, lastActiveAtMs = now,
            turns = listOf(
                Turn("t1", "hide the shopping channels please", Reply.Preview(card, PreviewStatus.LIVE)),
                Turn("t2", "and a short answer", Reply.Answer(listOf(AnswerBlock.Text("Sure."), AnswerBlock.Chips(listOf("More"))), AnswerPhase.Complete)),
                Turn("t3", "still going", working),
            ),
        )
    }

    @Test
    fun `history off writes nothing`() {
        assertEquals("nothing written", HistoryWrite.Nothing, ChatHistoryPolicy.onChatChanged(false, threadWithLivePreview(), emptyList(), now))
    }

    @Test
    fun `a stored chat holds no hash and no applicable preview`() {
        val write = ChatHistoryPolicy.onChatChanged(true, threadWithLivePreview(), emptyList(), now)
        val stored = assertIs<HistoryWrite.ReplaceAll>(write).chats.single()
        assertFalse("preview_hash is never stored", stored.toString().contains("secret-hash"))
        assertFalse("the confirm token is never stored", stored.toString().contains("secret-confirm-token"))
        assertNull("a restored card has no apply call", (ChatHistoryPolicy.restore(stored, now).turns[0].reply as Reply.Preview).card.apply)
        assertEquals("a live preview is stored as expired", PreviewStatus.EXPIRED, stored.turns[0].card?.previewStatus)
        assertEquals("kind kept for drawing", PreviewKind.LIVE_TV, stored.turns[0].card?.previewKind)
        assertEquals("no chips stored", listOf<AnswerBlock>(AnswerBlock.Text("Sure.")), stored.turns[1].card?.blocks)
        assertEquals("a running reply is stored as stopped", StoredCardKind.STOPPED, stored.turns[2].card?.kind)
        assertEquals("title is the first message", "hide the shopping channels please", stored.title)
    }

    @Test
    fun `a restored chat has no live preview and cannot be applied`() {
        val stored = ChatHistoryPolicy.snapshot(threadWithLivePreview())!!
        val restored = ChatHistoryPolicy.restore(stored, now + day)
        assertTrue("no applicable preview", restored.turns.none { (it.reply as? Reply.Preview)?.status?.isApplicable == true })
        assertNull("nothing running", restored.workingTurn)
        val step = AssistantThreadReducer.reduce(restored, ThreadEvent.Apply("t1", now + day))
        assertTrue("Apply calls nothing", step.effects.isEmpty())
        // The user can carry on typing in it.
        val next = AssistantThreadReducer.reduce(restored, ThreadEvent.Send("ask again", now + day))
        assertEquals("new turn ids continue", "t4", next.thread.turns.last().id)
    }

    @Test
    fun `an empty chat is never stored`() {
        val empty = AssistantThread(id = "c", profileId = "p1", createdAtMs = now, lastActiveAtMs = now)
        assertEquals("nothing to keep", HistoryWrite.Nothing, ChatHistoryPolicy.onChatChanged(true, empty, emptyList(), now))
    }

    @Test
    fun `reopening within ten minutes returns the same chat and later a new one`() {
        val thread = AssistantThread(id = "c", profileId = "p1", createdAtMs = now, lastActiveAtMs = now)
        assertEquals("inside 10 min", ReopenDecision.SAME_CHAT, ChatHistoryPolicy.onReopen(thread, now + 9 * 60_000))
        assertEquals("after 10 min", ReopenDecision.NEW_CHAT, ChatHistoryPolicy.onReopen(thread, now + 10 * 60_000))
        assertEquals("no chat yet", ReopenDecision.NEW_CHAT, ChatHistoryPolicy.onReopen(null, now))
    }

    @Test
    fun `the title is the first message cut to 60 characters`() {
        val title = ChatHistoryPolicy.title("make me a collection of every Korean thriller from the last ten years on Netflix please")
        assertTrue("60 + ellipsis", title.length <= 61)
        assertTrue("marked as cut", title.endsWith("…"))
        assertEquals("whitespace tidied", "short one", ChatHistoryPolicy.title("  short   one "))
    }

    @Test
    fun `chats go with the profile or Tuvora sign-out but not with a ChatGPT disconnect`() {
        assertTrue("profile deleted", ChatHistoryPolicy.deletesChats(AccountEvent.PROFILE_DELETED))
        assertTrue("signed out", ChatHistoryPolicy.deletesChats(AccountEvent.SIGNED_OUT_OF_TUVORA))
        assertTrue("delete chats", ChatHistoryPolicy.deletesChats(AccountEvent.DELETE_CHATS_PRESSED))
        assertFalse("disconnect keeps them (Q7)", ChatHistoryPolicy.deletesChats(AccountEvent.CHATGPT_DISCONNECTED))
    }

    @Test
    fun `the turn stall is the house BoundedLoad deadline of 25 s`() {
        val deadline = AssistantTurnBudget.start(now)
        assertEquals("25 s stall", now + 25_000, deadline.stall.deadlineAtMs)
        assertEquals("120 s cap", now + 120_000, deadline.capAtMs)
    }
}
