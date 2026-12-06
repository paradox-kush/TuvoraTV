package com.nuvio.tv.core.assistant.api

/**
 * Port: recent chats kept per Tuvora profile, on THIS device only (D41, PATTERN §2.4). The implementation writes to
 * the app's private storage. It is never synced, never sent to Tuvora's server, and never part of the sync payload
 * or its backup. Provided at the composition root.
 *
 * Reads return a [Result] so "couldn't read" is never mistaken for "no chats yet" (PATTERN §5: "Couldn't open your
 * earlier chats." + Retry).
 */
interface ChatHistoryStore {
    suspend fun load(profileId: String): Result<List<StoredChat>>

    /** Replaces the profile's stored chats with exactly [chats] (already trimmed by `ChatHistoryPolicy`). */
    suspend fun replaceAll(profileId: String, chats: List<StoredChat>): Result<Unit>

    suspend fun delete(profileId: String, chatId: String): Result<Unit>

    /** "Delete chats", signing out of Tuvora, deleting the profile. */
    suspend fun deleteAll(profileId: String): Result<Unit>
}

/**
 * One stored chat. Holds what the user saw, never what could act: no raw tool results, no `preview_hash`, no op
 * list, no ChatGPT token or id (PATTERN §2.4).
 */
data class StoredChat(
    val id: String,
    val profileId: String,
    /** The first message cut to 60 characters. User text: stays on the device, never in telemetry. */
    val title: String,
    val createdAtMs: Long,
    /** Age is counted from here (30 days since the last message). */
    val lastMessageAtMs: Long,
    /** "Used longest ago" goes first when trimming by count or size. */
    val lastUsedAtMs: Long,
    val turns: List<StoredTurn>,
    /** The thread then starts with "Earlier messages were removed to save space." */
    val earlierTurnsRemoved: Boolean = false,
)

data class StoredTurn(
    /** Null for a reply the device added on its own (a fresh preview after A1). */
    val message: String?,
    val replyText: String?,
    val card: StoredCard?,
)

enum class StoredCardKind { ANSWER, SUGGESTIONS, PREVIEW, QUESTION, NOTHING_TO_DO, NO_MATCHES, FAILED, STOPPED }

data class StoredCard(
    val kind: StoredCardKind,
    val caption: String? = null,
    val summary: String? = null,
    /** The settled blocks with the values that were shown (title ids for poster rows included). */
    val blocks: List<AnswerBlock> = emptyList(),
    /** A preview's final status; a preview that was still Live is stored as [PreviewStatus.EXPIRED]. */
    val previewStatus: PreviewStatus? = null,
    val previewKind: PreviewKind? = null,
    val failure: FailureCopy? = null,
)
