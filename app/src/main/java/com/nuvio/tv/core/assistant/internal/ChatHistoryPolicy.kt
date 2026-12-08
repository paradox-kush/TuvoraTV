package com.nuvio.tv.core.assistant.internal

import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.AnswerPhase
import com.nuvio.tv.core.assistant.api.AssistantFailure
import com.nuvio.tv.core.assistant.api.AssistantThread
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.api.PreviewCard
import com.nuvio.tv.core.assistant.api.PreviewKind
import com.nuvio.tv.core.assistant.api.PreviewStatus
import com.nuvio.tv.core.assistant.api.Reply
import com.nuvio.tv.core.assistant.api.RetryRule
import com.nuvio.tv.core.assistant.api.StopReason
import com.nuvio.tv.core.assistant.api.StoredCard
import com.nuvio.tv.core.assistant.api.StoredCardKind
import com.nuvio.tv.core.assistant.api.StoredChat
import com.nuvio.tv.core.assistant.api.StoredTurn
import com.nuvio.tv.core.assistant.api.TableCell
import com.nuvio.tv.core.assistant.api.ToolValue
import com.nuvio.tv.core.assistant.api.Turn

/**
 * Recent chats on this device (D41, PATTERN §2.4). Pure: decides what is kept, what a stored chat holds, and what
 * a restored chat looks like. Runs when the assistant opens — never on a timer.
 *
 * Trimming order (§2.5): count, age, turns, size. History off writes nothing.
 */
object ChatHistoryPolicy {
    const val MAX_CHATS_PER_PROFILE: Int = 20
    const val MAX_AGE_MS: Long = 30L * 24 * 60 * 60 * 1000
    const val MAX_TURNS_PER_CHAT: Int = 50
    const val MAX_BYTES_PER_PROFILE: Long = 2L * 1024 * 1024
    const val TITLE_MAX_CHARS: Int = 60

    /** Closing and reopening within this keeps the same chat; later, a new one (§2.3). History off: the chat's whole lifetime. */
    const val REOPEN_SAME_CHAT_MS: Long = 10 * 60_000L

    fun trim(chats: List<StoredChat>, nowMs: Long): TrimResult {
        val removed = mutableListOf<String>()
        // 1. Count: the chat used longest ago goes first.
        val byUse = chats.sortedByDescending { it.lastUsedAtMs }
        var kept = byUse.take(MAX_CHATS_PER_PROFILE)
        removed += byUse.drop(MAX_CHATS_PER_PROFILE).map { it.id }
        // 2. Age: 30 days since the last message.
        val (fresh, old) = kept.partition { nowMs - it.lastMessageAtMs < MAX_AGE_MS }
        kept = fresh
        removed += old.map { it.id }
        // 3. Turns: the oldest turns of a long chat go; the thread then says so.
        kept = kept.map { chat ->
            if (chat.turns.size <= MAX_TURNS_PER_CHAT) chat
            else chat.copy(turns = chat.turns.takeLast(MAX_TURNS_PER_CHAT), earlierTurnsRemoved = true)
        }
        // 4. Size: drop the chat used longest ago until the profile fits.
        while (kept.isNotEmpty() && kept.sumOf { estimatedBytes(it) } > MAX_BYTES_PER_PROFILE) {
            val oldest = kept.minBy { it.lastUsedAtMs }
            kept = kept - oldest
            removed += oldest.id
        }
        return TrimResult(kept = kept, removedIds = removed)
    }

    /**
     * What to write when the open chat changes. History off (or an empty chat) → nothing at all. Otherwise the
     * profile's chats with this one replacing its earlier copy, trimmed.
     */
    fun onChatChanged(
        historyOn: Boolean,
        thread: AssistantThread,
        stored: List<StoredChat>,
        nowMs: Long,
    ): HistoryWrite {
        if (!historyOn) return HistoryWrite.Nothing
        val snapshot = snapshot(thread) ?: return HistoryWrite.Nothing
        val merged = stored.filterNot { it.id == snapshot.id } + snapshot
        return HistoryWrite.ReplaceAll(thread.profileId, trim(merged, nowMs).kept)
    }

    /** Deleting a profile, signing out of Tuvora and "Delete chats" remove them; disconnecting ChatGPT keeps them (Q7). */
    fun deletesChats(event: AccountEvent): Boolean = when (event) {
        AccountEvent.PROFILE_DELETED, AccountEvent.SIGNED_OUT_OF_TUVORA, AccountEvent.DELETE_CHATS_PRESSED -> true
        AccountEvent.CHATGPT_DISCONNECTED -> false
    }

    /** On reopen: the same chat inside 10 minutes, else a new, empty one (the old one is under Recent chats). */
    fun onReopen(thread: AssistantThread?, nowMs: Long): ReopenDecision =
        if (thread != null && nowMs - thread.lastActiveAtMs < REOPEN_SAME_CHAT_MS) ReopenDecision.SAME_CHAT
        else ReopenDecision.NEW_CHAT

    fun title(firstMessage: String): String {
        val text = firstMessage.trim().replace(Regex("\\s+"), " ")
        if (text.length <= TITLE_MAX_CHARS) return text
        val cut = text.take(TITLE_MAX_CHARS)
        val space = cut.lastIndexOf(' ')
        return (if (space >= TITLE_MAX_CHARS / 2) cut.take(space) else cut).trimEnd() + "…"
    }

    /**
     * The stored copy of a chat. Holds what was shown, never what could act: no apply call (hash or confirm token), no ops, no tool results. A
     * preview that could still be applied is stored as Expired; a reply still running is stored as Stopped.
     */
    fun snapshot(thread: AssistantThread): StoredChat? {
        val first = thread.turns.firstNotNullOfOrNull { it.message } ?: return null
        val lastMessageAt = thread.lastActiveAtMs
        return StoredChat(
            id = thread.id,
            profileId = thread.profileId,
            title = title(first),
            createdAtMs = thread.createdAtMs,
            lastMessageAtMs = lastMessageAt,
            lastUsedAtMs = thread.lastActiveAtMs,
            turns = thread.turns.map(::storedTurn),
            earlierTurnsRemoved = thread.earlierTurnsRemoved,
        )
    }

    /** A chat opened from Recent chats: shown as it ended. It has no applicable preview and nothing running. */
    fun restore(chat: StoredChat, nowMs: Long): AssistantThread = AssistantThread(
        id = chat.id,
        profileId = chat.profileId,
        turns = chat.turns.mapIndexed { i, turn -> Turn(id = "t${i + 1}", message = turn.message, reply = restoredReply(turn)) },
        createdAtMs = chat.createdAtMs,
        lastActiveAtMs = nowMs,
        earlierTurnsRemoved = chat.earlierTurnsRemoved,
        nextTurnSeq = chat.turns.size + 1,
    )

    /** UTF-8 size estimate of what the store writes: text fields plus a fixed overhead per turn and block. */
    fun estimatedBytes(chat: StoredChat): Long {
        var bytes = 64L + utf8(chat.title)
        for (turn in chat.turns) {
            bytes += 32 + utf8(turn.message) + utf8(turn.replyText)
            val card = turn.card ?: continue
            bytes += 32 + utf8(card.caption) + utf8(card.summary)
            for (block in card.blocks) bytes += 16 + blockBytes(block)
        }
        return bytes
    }

    // ------------------------------------------------------------------ internals

    private fun storedTurn(turn: Turn): StoredTurn {
        val reply = turn.reply
        val card = when (reply) {
            is Reply.Working -> StoredCard(StoredCardKind.STOPPED)
            is Reply.Question -> StoredCard(StoredCardKind.QUESTION, caption = reply.text, summary = reply.picked)
            is Reply.Answer -> StoredCard(
                if (reply.isSuggestions) StoredCardKind.SUGGESTIONS else StoredCardKind.ANSWER,
                summary = reply.criteria.joinToString(" · ").ifEmpty { null },
                // Chips are next requests for the newest reply only; a stored chat has none.
                blocks = reply.blocks.filterNot { it is AnswerBlock.Chips },
            )
            is Reply.Preview -> StoredCard(
                StoredCardKind.PREVIEW,
                caption = reply.card.caption,
                summary = reply.card.summary,
                previewStatus = storedStatus(reply.status),
                previewKind = reply.card.kind,
            )
            Reply.NothingToDo -> StoredCard(StoredCardKind.NOTHING_TO_DO)
            is Reply.NoMatches -> StoredCard(StoredCardKind.NO_MATCHES, summary = reply.criteria.joinToString(" · "))
            is Reply.Failed -> StoredCard(StoredCardKind.FAILED, failure = reply.failure.copy)
            is Reply.Stopped -> StoredCard(StoredCardKind.STOPPED, summary = reply.reason.name)
        }
        val text = (reply as? Reply.Answer)?.blocks?.filterIsInstance<AnswerBlock.Text>()?.firstOrNull()?.body
        return StoredTurn(message = turn.message, replyText = text, card = card)
    }

    private fun storedStatus(status: PreviewStatus): PreviewStatus = when (status) {
        // Never applicable again once stored.
        PreviewStatus.LIVE, PreviewStatus.APPLY_FAILED -> PreviewStatus.EXPIRED
        // The save's outcome is not known to the stored copy; it is a record, not a control.
        PreviewStatus.APPLYING -> PreviewStatus.EXPIRED
        PreviewStatus.UNDOING -> PreviewStatus.APPLIED
        else -> status
    }

    private fun restoredReply(turn: StoredTurn): Reply {
        val card = turn.card ?: return Reply.Answer(
            blocks = listOfNotNull(turn.replyText?.let { AnswerBlock.Text(it) }),
            phase = AnswerPhase.Complete,
        )
        return when (card.kind) {
            StoredCardKind.ANSWER, StoredCardKind.SUGGESTIONS -> Reply.Answer(
                blocks = card.blocks,
                phase = AnswerPhase.Complete,
                criteria = card.summary?.split(" · ").orEmpty(),
            )
            StoredCardKind.PREVIEW -> Reply.Preview(
                card = PreviewCard(
                    kind = card.previewKind ?: PreviewKind.COLLECTION,
                    caption = card.caption.orEmpty(),
                    summary = card.summary.orEmpty(),
                    apply = null,
                    destructive = false,
                    createdAtMs = 0L,
                    undoSupported = false,
                ),
                status = storedStatus(card.previewStatus ?: PreviewStatus.EXPIRED),
            )
            StoredCardKind.QUESTION -> Reply.Question(card.caption.orEmpty(), emptyList(), picked = card.summary, quiet = true)
            StoredCardKind.NOTHING_TO_DO -> Reply.NothingToDo
            StoredCardKind.NO_MATCHES -> Reply.NoMatches(card.summary?.split(" · ").orEmpty())
            StoredCardKind.FAILED -> Reply.Failed(
                AssistantFailure(card.failure ?: FailureCopy.E3_UNAVAILABLE, emptyList(), RetryRule.Never, reason = "restored"),
            )
            StoredCardKind.STOPPED -> Reply.Stopped(
                StopReason.entries.firstOrNull { it.name == card.summary } ?: StopReason.USER,
            )
        }
    }

    private fun utf8(text: String?): Long = text?.encodeToByteArray()?.size?.toLong() ?: 0L

    private fun blockBytes(block: AnswerBlock): Long = when (block) {
        is AnswerBlock.Text -> utf8(block.body)
        is AnswerBlock.Posters -> block.ids.sumOf { utf8(it) + 4 } + utf8(block.name) + utf8(block.anchor)
        is AnswerBlock.Stats -> block.items.sumOf { utf8(it.fact.ref) + valueBytes(it.fact.value) + utf8(it.note) }
        is AnswerBlock.ListFromTool -> utf8(block.ref) + utf8(block.title) + block.rows.sumOf { valueBytes(it) }
        is AnswerBlock.ListOfWords -> utf8(block.title) + block.items.sumOf { utf8(it) + 4 }
        is AnswerBlock.Table -> block.columns.sumOf { utf8(it) } + block.rows.sumOf { row ->
            row.sumOf { cell ->
                when (cell) {
                    is TableCell.Fact -> utf8(cell.fact.ref) + valueBytes(cell.fact.value)
                    is TableCell.Words -> utf8(cell.text)
                }
            }
        }
        is AnswerBlock.Guide -> block.slots.sumOf { utf8(it) + 4 }
        is AnswerBlock.Progress -> utf8(block.titleId)
        AnswerBlock.Sources -> 0
        is AnswerBlock.Chips -> block.requests.sumOf { utf8(it) }
        is AnswerBlock.SaveAsCollection -> utf8(block.name)
    }

    private fun valueBytes(value: ToolValue): Long = when (value) {
        is ToolValue.Str -> utf8(value.value) + 2
        is ToolValue.Num, is ToolValue.Bool, ToolValue.Null -> 8
        is ToolValue.Arr -> 2 + value.items.sumOf { valueBytes(it) }
        is ToolValue.Obj -> 2 + value.fields.entries.sumOf { utf8(it.key) + valueBytes(it.value) }
    }
}

data class TrimResult(val kept: List<StoredChat>, val removedIds: List<String>)

sealed interface HistoryWrite {
    data object Nothing : HistoryWrite
    data class ReplaceAll(val profileId: String, val chats: List<StoredChat>) : HistoryWrite
}

enum class AccountEvent { PROFILE_DELETED, SIGNED_OUT_OF_TUVORA, DELETE_CHATS_PRESSED, CHATGPT_DISCONNECTED }

enum class ReopenDecision { SAME_CHAT, NEW_CHAT }
