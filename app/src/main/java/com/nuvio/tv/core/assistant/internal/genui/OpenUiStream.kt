package com.nuvio.tv.core.assistant.internal.genui

import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.GenNode
import com.nuvio.tv.core.assistant.api.TurnToolFacts
import com.nuvio.tv.core.assistant.api.ValidatedAnswer

/**
 * The streaming half (D33): text arrives in deltas; a block settles once its statement and everything it refers to
 * are complete, and every block before it has settled. Settled blocks are validated one by one
 * ([AnswerValidator.block]); the whole answer is validated again when the stream ends ([finish]), which applies the
 * per-kind counts, the poster folding and the prose fallback. Pure: feed text, read blocks.
 */
class OpenUiStream(
    private val facts: () -> TurnToolFacts,
    private val suggestionRequest: Boolean = false,
) {
    private val text = StringBuilder()

    /** Blocks of the root already looked at (settled or dropped), in order. */
    private var consumed = 0

    val raw: String get() = text.toString()

    /** Appends [delta]; returns the blocks that settled because of it (valid ones only, in order). */
    fun append(delta: String): List<AnswerBlock> {
        text.append(delta)
        val program = OpenUiParser.parse(text.toString(), completeOnly = true)
        val root = OpenUiParser.rootExpr(program) as? OpenUiParser.Expr.Call ?: return emptyList()
        if (root.name != "Answer") return emptyList()
        val items = (root.args.firstOrNull() as? OpenUiParser.Expr.Arr)?.items ?: return emptyList()
        val settled = mutableListOf<AnswerBlock>()
        while (consumed < items.size && consumed < AnswerValidator.MAX_BLOCKS) {
            val node = OpenUiParser.resolve(items[consumed], program, emptySet(), pendingIsError = false) ?: break
            consumed++
            (AnswerValidator.block(node, facts(), suggestionRequest) as? AnswerValidator.Checked.Ok)?.let { settled += it.block }
        }
        return settled
    }

    /** The stream ended: the whole answer, validated. */
    fun finish(): ValidatedAnswer {
        val program = OpenUiParser.parse(text.toString(), completeOnly = false)
        val root: GenNode? = OpenUiParser.root(program)
        return AnswerValidator.validate(root, facts(), prose = program.prose.ifBlank { null }, suggestionRequest = suggestionRequest)
    }
}
