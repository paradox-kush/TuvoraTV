package com.nuvio.tv.core.assistant.internal

import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.AnswerPhase
import com.nuvio.tv.core.assistant.api.AssistantThread
import com.nuvio.tv.core.assistant.api.PreviewStatus
import com.nuvio.tv.core.assistant.api.Reply

/**
 * Everything that may reach the model, and nothing else (PATTERN §2.4 "What the model gets"; nuvio-web S3).
 *
 * The confirm token of a preview card (`ApplyCall.confirm`) and the apply call itself never go to the model: the
 * model must not be able to write, and a token it saw could be replayed by it. A tool call's `function_call_output`
 * is the server's `model_output` only (it never carries a token); [toolOutputForModel] withholds any token anyway,
 * and [history] is built from what the cards showed, never from their apply calls.
 */
object ModelContextPolicy {
    /** The user's own messages are sent in full for the last 20 turns (§2.4). */
    const val FULL_MESSAGE_TURNS: Int = 20

    const val WITHHELD: String = "[withheld]"

    /**
     * The `function_call_output` for one tool call: the server's `model_output`, with any confirm token the device
     * holds removed (defence in depth — the server already leaves it out).
     */
    fun toolOutputForModel(modelOutput: String, thread: AssistantThread): String = scrub(modelOutput, tokens(thread))

    /** The earlier turns of [thread] as model input (the running turn's own message is sent by the loop itself). */
    fun history(thread: AssistantThread): List<ModelMessage> {
        val tokens = tokens(thread)
        val newestLive = thread.turns.lastOrNull { (it.reply as? Reply.Preview)?.status == PreviewStatus.LIVE }?.id
        val firstFull = thread.turns.size - FULL_MESSAGE_TURNS
        val out = mutableListOf<ModelMessage>()
        thread.turns.forEachIndexed { index, turn ->
            if (turn.reply.isRunning) return@forEachIndexed
            val message = turn.message
            if (message != null && index >= firstFull) out += ModelMessage(ModelRole.USER, scrub(message, tokens))
            replyLine(turn.reply, live = turn.id == newestLive)?.let { out += ModelMessage(ModelRole.ASSISTANT, scrub(it, tokens)) }
        }
        return out
    }

    private fun replyLine(reply: Reply, live: Boolean): String? = when (reply) {
        is Reply.Working -> null
        is Reply.Answer -> {
            val text = reply.blocks.filterIsInstance<AnswerBlock.Text>().joinToString(" ") { it.body }
            val posters = reply.blocks.filterIsInstance<AnswerBlock.Posters>().sumOf { it.ids.size }
            val cut = if (reply.phase is AnswerPhase.Cut) " (cut short)" else ""
            listOfNotNull(text.ifEmpty { null }, if (posters > 0) "showed $posters titles" else null)
                .joinToString(" · ").ifEmpty { "answered with a card" } + cut
        }
        // The newest live preview in full (what it shows); every other card as one line with its outcome.
        is Reply.Preview ->
            if (live) "preview waiting for the user's Apply: ${reply.card.caption} — ${reply.card.summary}"
            else "previewed: ${reply.card.caption} — ${reply.status.name.lowercase()}"
        is Reply.Question -> "asked: ${reply.text}" + (reply.picked?.let { " (picked: $it)" } ?: "")
        Reply.NothingToDo -> "nothing to change"
        is Reply.NoMatches -> "no titles matched: ${reply.criteria.joinToString(" · ")}"
        is Reply.Failed -> "that turn failed (${reply.failure.reason})"
        is Reply.Stopped -> "stopped; nothing was changed"
    }

    private fun tokens(thread: AssistantThread): List<String> =
        thread.turns.mapNotNull { (it.reply as? Reply.Preview)?.card?.apply?.confirm?.takeIf { token -> token.isNotEmpty() } }

    private fun scrub(text: String, tokens: List<String>): String =
        tokens.fold(text) { acc, token -> acc.replace(token, WITHHELD) }
}

enum class ModelRole { USER, ASSISTANT }

data class ModelMessage(val role: ModelRole, val text: String)
