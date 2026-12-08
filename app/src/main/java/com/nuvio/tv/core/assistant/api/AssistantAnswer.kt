package com.nuvio.tv.core.assistant.api

/**
 * Neutral value types for Tuvora Assistant's generated answers (PATTERN §3.3). No UI, no I/O.
 *
 * Three shapes meet here:
 *  - [ToolValue]: one tool result as data (what a Tuvora server tool, a device tool or the web search returned).
 *  - [GenNode]: one parsed OpenUI Lang value, references already resolved by the parser. Anything outside the
 *    Tuvora profile (`$state`, `Query`, `Mutation`, `Action`, `@` names, operators, ternaries, member access)
 *    reaches the validator as [GenNode.Unsupported], so it costs one block, never the whole answer.
 *  - [AnswerBlock]: a settled, validated block the renderers draw. Facts carry the resolved tool value; the
 *    label and formatting are the device's (D32), never the model's.
 */
sealed interface ToolValue {
    data class Str(val value: String) : ToolValue
    data class Num(val value: Double) : ToolValue
    data class Bool(val value: Boolean) : ToolValue
    data object Null : ToolValue
    data class Arr(val items: List<ToolValue>) : ToolValue
    data class Obj(val fields: Map<String, ToolValue>) : ToolValue
}

sealed interface GenNode {
    data class Str(val value: String) : GenNode
    data class Num(val value: Double) : GenNode
    data class Bool(val value: Boolean) : GenNode
    data object Null : GenNode
    data class Arr(val items: List<GenNode>) : GenNode
    data class Obj(val fields: Map<String, GenNode>) : GenNode
    /** A call to a component, arguments by position (OpenUI 1.1). */
    data class Call(val name: String, val args: List<GenNode>) : GenNode
    /** A construct the Tuvora profile parses but never runs (D29). [feature] is a short enum-like key, e.g. "query". */
    data class Unsupported(val feature: String) : GenNode
}

/** Which device tool handed an id out; an id is valid only for the block that takes that kind (PATTERN §3.3). */
enum class HandedOutKind { TITLE, PROGRAMME, PROGRESS }

/**
 * Everything the tools returned in THIS turn, as the validator needs it.
 *
 * [results] are keyed by handle (`r1`, `r2`, … in the order results arrived). [handedOut] are the ids each device
 * tool returned in this turn; [titleNames] maps title ids to their names (for the suggestion rule).
 * [titleToolsCalled] says whether the turn asked a title tool (titles_discover / titles_search / titles_lookup).
 */
data class TurnToolFacts(
    val results: Map<String, ToolValue> = emptyMap(),
    val handedOut: Map<HandedOutKind, Set<String>> = emptyMap(),
    val titleNames: Map<String, String> = emptyMap(),
    val titleToolsCalled: Boolean = false,
    val webSearchRan: Boolean = false,
) {
    fun ids(kind: HandedOutKind): Set<String> = handedOut[kind].orEmpty()
}

/** A fact a block shows: the reference the model chose and the scalar the tool returned for it. */
data class FactValue(val ref: String, val value: ToolValue)

sealed interface TableCell {
    data class Fact(val fact: FactValue) : TableCell
    /** The model's own words; the card then carries "In the assistant's words." */
    data class Words(val text: String) : TableCell
}

sealed interface AnswerBlock {
    data class Text(val body: String) : AnswerBlock
    data class Posters(val ids: List<String>, val name: String?, val anchor: String?) : AnswerBlock
    data class Stat(val fact: FactValue, val note: String?)
    data class Stats(val items: List<Stat>) : AnswerBlock

    /** Rows straight from a tool result. [moreCount] is "and N more" from the tool's own list, never implying it is complete. */
    data class ListFromTool(
        val ref: String,
        val rows: List<ToolValue>,
        val show: String,
        val detail: String?,
        val moreCount: Int,
        val title: String?,
    ) : AnswerBlock

    /** Plain strings written by the model: always drawn with the "In the assistant's words." marker. */
    data class ListOfWords(val items: List<String>, val title: String?) : AnswerBlock

    data class Table(val columns: List<String>, val rows: List<List<TableCell>>) : AnswerBlock {
        val hasModelWords: Boolean get() = rows.any { row -> row.any { it is TableCell.Words } }
    }

    data class Guide(val slots: List<String>) : AnswerBlock
    data class Progress(val titleId: String) : AnswerBlock
    data object Sources : AnswerBlock
    data class Chips(val requests: List<String>) : AnswerBlock
    data class SaveAsCollection(val name: String?) : AnswerBlock
}

/** Why something was dropped. Counted in telemetry (`assistant_layout`), never shown to the user. */
enum class DropReason {
    UNKNOWN_COMPONENT,
    UNSUPPORTED_FEATURE,
    MISSING_ARGUMENT,
    WRONG_TYPE,
    ID_NOT_FROM_TOOLS,
    FACT_NOT_RESOLVED,
    TOO_MANY_OF_KIND,
    TOO_MANY_BLOCKS,
    EMPTY_AFTER_CHECKS,
    NUMBER_NOT_FROM_TOOLS,
    LINK_OR_MARKUP,
    RECOMMENDATION_NOT_FROM_TOOLS,
    SAVE_WITHOUT_POSTERS,
    SOURCES_WITHOUT_WEB_SEARCH,
}

/** The validated reply: [Laid] when at least one block survived (or prose became a Text), else [Unusable] (G1). */
sealed interface ValidatedAnswer {
    val drops: List<DropReason>

    data class Laid(
        val blocks: List<AnswerBlock>,
        override val drops: List<DropReason>,
        /** True when no block survived and the model's prose became the one Text block (PATTERN §3.3 fallback). */
        val fellBackToProse: Boolean = false,
    ) : ValidatedAnswer {
        /** `Suggestions` when at least one Posters row survived, otherwise `Answer` (PATTERN §3.3, "How it fits"). */
        val isSuggestions: Boolean get() = blocks.any { it is AnswerBlock.Posters }
    }

    data class Unusable(override val drops: List<DropReason>) : ValidatedAnswer
}
