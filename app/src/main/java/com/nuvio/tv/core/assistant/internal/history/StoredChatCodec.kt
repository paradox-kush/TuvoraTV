package com.nuvio.tv.core.assistant.internal.history

import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.FactValue
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.api.PreviewKind
import com.nuvio.tv.core.assistant.api.PreviewStatus
import com.nuvio.tv.core.assistant.api.StoredCard
import com.nuvio.tv.core.assistant.api.StoredCardKind
import com.nuvio.tv.core.assistant.api.StoredChat
import com.nuvio.tv.core.assistant.api.StoredTurn
import com.nuvio.tv.core.assistant.api.TableCell
import com.nuvio.tv.core.assistant.api.ToolValue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * The on-device format of recent chats (D41). Holds exactly what [StoredChat] holds — never an apply call, a hash,
 * an op list or a ChatGPT token (the type has no field for any of them). An unreadable file is a failure the store
 * reports, never "no chats".
 */
object StoredChatCodec {
    const val FORMAT_VERSION = 1

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    fun encode(chats: List<StoredChat>): String =
        json.encodeToString(FileDto.serializer(), FileDto(FORMAT_VERSION, chats.map(::chat)))

    /** Null when the text is not a chats file this version can read. */
    fun decode(text: String): List<StoredChat>? = runCatching {
        val file = json.decodeFromString(FileDto.serializer(), text)
        if (file.version > FORMAT_VERSION) return null
        file.chats.map(::chat)
    }.getOrNull()

    @Serializable
    private data class FileDto(val version: Int, val chats: List<ChatDto>)

    @Serializable
    private data class ChatDto(
        val id: String,
        val profileId: String,
        val title: String,
        val createdAtMs: Long,
        val lastMessageAtMs: Long,
        val lastUsedAtMs: Long,
        val turns: List<TurnDto>,
        val earlierTurnsRemoved: Boolean = false,
    )

    @Serializable
    private data class TurnDto(val message: String? = null, val replyText: String? = null, val card: CardDto? = null)

    @Serializable
    private data class CardDto(
        val kind: String,
        val caption: String? = null,
        val summary: String? = null,
        val blocks: List<BlockDto> = emptyList(),
        val previewStatus: String? = null,
        val previewKind: String? = null,
        val failure: String? = null,
    )

    @Serializable
    private data class BlockDto(
        val type: String,
        val text: String? = null,
        val ids: List<String> = emptyList(),
        val name: String? = null,
        val anchor: String? = null,
        val stats: List<StatDto> = emptyList(),
        val ref: String? = null,
        val rows: List<JsonElement> = emptyList(),
        val show: String? = null,
        val detail: String? = null,
        val more: Int = 0,
        val title: String? = null,
        val items: List<String> = emptyList(),
        val columns: List<String> = emptyList(),
        val cells: List<List<CellDto>> = emptyList(),
    )

    @Serializable
    private data class StatDto(val ref: String, val value: JsonElement, val note: String? = null)

    @Serializable
    private data class CellDto(val ref: String? = null, val value: JsonElement? = null, val words: String? = null)

    private fun chat(c: StoredChat) = ChatDto(
        c.id, c.profileId, c.title, c.createdAtMs, c.lastMessageAtMs, c.lastUsedAtMs,
        c.turns.map { TurnDto(it.message, it.replyText, it.card?.let(::card)) }, c.earlierTurnsRemoved,
    )

    private fun chat(c: ChatDto) = StoredChat(
        c.id, c.profileId, c.title, c.createdAtMs, c.lastMessageAtMs, c.lastUsedAtMs,
        c.turns.map { StoredTurn(it.message, it.replyText, it.card?.let(::card)) }, c.earlierTurnsRemoved,
    )

    private fun card(c: StoredCard) = CardDto(
        c.kind.name, c.caption, c.summary, c.blocks.mapNotNull(::block), c.previewStatus?.name, c.previewKind?.name, c.failure?.name,
    )

    private fun card(c: CardDto) = StoredCard(
        kind = enumOr(c.kind, StoredCardKind.ANSWER),
        caption = c.caption,
        summary = c.summary,
        blocks = c.blocks.mapNotNull(::block),
        previewStatus = c.previewStatus?.let { enumOrNull<PreviewStatus>(it) },
        previewKind = c.previewKind?.let { enumOrNull<PreviewKind>(it) },
        failure = c.failure?.let { enumOrNull<FailureCopy>(it) },
    )

    private fun block(b: AnswerBlock): BlockDto? = when (b) {
        is AnswerBlock.Text -> BlockDto("text", text = b.body)
        is AnswerBlock.Posters -> BlockDto("posters", ids = b.ids, name = b.name, anchor = b.anchor)
        is AnswerBlock.Stats -> BlockDto("stats", stats = b.items.map { StatDto(it.fact.ref, ToolValues.toJson(it.fact.value), it.note) })
        is AnswerBlock.ListFromTool -> BlockDto(
            "list_tool", ref = b.ref, rows = b.rows.map(ToolValues::toJson), show = b.show, detail = b.detail, more = b.moreCount, title = b.title,
        )
        is AnswerBlock.ListOfWords -> BlockDto("list_words", items = b.items, title = b.title)
        is AnswerBlock.Table -> BlockDto(
            "table", columns = b.columns,
            cells = b.rows.map { row ->
                row.map { cell ->
                    when (cell) {
                        is TableCell.Fact -> CellDto(ref = cell.fact.ref, value = ToolValues.toJson(cell.fact.value))
                        is TableCell.Words -> CellDto(words = cell.text)
                    }
                }
            },
        )
        is AnswerBlock.Guide -> BlockDto("guide", ids = b.slots)
        is AnswerBlock.Progress -> BlockDto("progress", ids = listOf(b.titleId))
        AnswerBlock.Sources -> BlockDto("sources")
        // Chips are for the newest reply only (D43); a stored chat never shows them again.
        is AnswerBlock.Chips -> null
        is AnswerBlock.SaveAsCollection -> BlockDto("save", name = b.name)
    }

    private fun block(b: BlockDto): AnswerBlock? = when (b.type) {
        "text" -> b.text?.let { AnswerBlock.Text(it) }
        "posters" -> AnswerBlock.Posters(b.ids, b.name, b.anchor)
        "stats" -> AnswerBlock.Stats(b.stats.map { AnswerBlock.Stat(FactValue(it.ref, ToolValues.fromJson(it.value)), it.note) })
        "list_tool" -> AnswerBlock.ListFromTool(b.ref.orEmpty(), b.rows.map(ToolValues::fromJson), b.show.orEmpty(), b.detail, b.more, b.title)
        "list_words" -> AnswerBlock.ListOfWords(b.items, b.title)
        "table" -> AnswerBlock.Table(
            b.columns,
            b.cells.map { row ->
                row.map { cell ->
                    if (cell.ref != null && cell.value != null) TableCell.Fact(FactValue(cell.ref, ToolValues.fromJson(cell.value)))
                    else TableCell.Words(cell.words.orEmpty())
                }
            },
        )
        "guide" -> AnswerBlock.Guide(b.ids)
        "progress" -> b.ids.firstOrNull()?.let { AnswerBlock.Progress(it) }
        "sources" -> AnswerBlock.Sources
        "save" -> AnswerBlock.SaveAsCollection(b.name)
        else -> null
    }

    private inline fun <reified E : Enum<E>> enumOrNull(name: String): E? = enumValues<E>().firstOrNull { it.name == name }
    private inline fun <reified E : Enum<E>> enumOr(name: String, fallback: E): E = enumOrNull<E>(name) ?: fallback
}

/** [ToolValue] ↔ JSON, for tool outputs (facts) and the stored blocks. */
object ToolValues {
    fun fromJson(element: JsonElement): ToolValue = when (element) {
        is JsonNull -> ToolValue.Null
        is JsonPrimitive -> when {
            element.isString -> ToolValue.Str(element.content)
            element.booleanOrNull != null -> ToolValue.Bool(element.booleanOrNull!!)
            element.doubleOrNull != null -> ToolValue.Num(element.doubleOrNull!!)
            else -> ToolValue.Str(element.content)
        }
        is JsonArray -> ToolValue.Arr(element.map(::fromJson))
        is JsonObject -> ToolValue.Obj(element.mapValues { fromJson(it.value) })
    }

    fun toJson(value: ToolValue): JsonElement = when (value) {
        is ToolValue.Str -> JsonPrimitive(value.value)
        is ToolValue.Num -> JsonPrimitive(value.value)
        is ToolValue.Bool -> JsonPrimitive(value.value)
        ToolValue.Null -> JsonNull
        is ToolValue.Arr -> JsonArray(value.items.map(::toJson))
        is ToolValue.Obj -> JsonObject(value.fields.mapValues { toJson(it.value) })
    }

    /** A scalar as the device writes it: whole numbers without ".0", yes/no for booleans. */
    fun display(value: ToolValue): String = when (value) {
        is ToolValue.Str -> value.value
        is ToolValue.Num -> if (value.value % 1.0 == 0.0 && kotlin.math.abs(value.value) < 1e15) value.value.toLong().toString() else value.value.toString()
        is ToolValue.Bool -> if (value.value) "Yes" else "No"
        ToolValue.Null -> "—"
        is ToolValue.Arr -> value.items.size.toString()
        is ToolValue.Obj -> "—"
    }
}
