package com.nuvio.tv.core.assistant.internal.genui

import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.DropReason
import com.nuvio.tv.core.assistant.api.FactValue
import com.nuvio.tv.core.assistant.api.GenNode
import com.nuvio.tv.core.assistant.api.HandedOutKind
import com.nuvio.tv.core.assistant.api.TableCell
import com.nuvio.tv.core.assistant.api.ToolValue
import com.nuvio.tv.core.assistant.api.TurnToolFacts
import com.nuvio.tv.core.assistant.api.ValidatedAnswer

/**
 * Registry v1 validation for generated answers (PATTERN §3.3 "Safety and validation"; reference rules:
 * research/siwc-desktop-assistant/probe/genui/registry.mjs + run.mjs). Input is the parsed root (references
 * resolved by the parser); output is the settled block list, or [ValidatedAnswer.Unusable] (G1).
 *
 * The recovery rule is OpenUI's: a mistake removes the smallest unit and everything else renders.
 *  - Unknown component / a construct outside the profile → that block is dropped.
 *  - Missing or wrong-typed required argument → that block is dropped. Wrong-typed optional / extra → ignored.
 *  - Over a limit → cut (rows, items, characters at a word or sentence end), never an error.
 *  - An id a tool did not hand out IN THIS TURN → that item is dropped; a fact that does not resolve → that stat,
 *    row or cell is dropped. A block left empty is dropped.
 *  - Suggestions: in a suggestion request, model-written list items that are not titles a tool returned are
 *    dropped (titles from memory, PROBE_RESULTS #5).
 *  - Numbers: a sentence in Text holding a number no tool returned is dropped (PROBE_RESULTS #5: ~30% of answers
 *    typed numbers into Text).
 *  - Nothing left → the model's prose as one Text, else Unusable. Raw OpenUI Lang is never shown.
 */
object AnswerValidator {
    const val MAX_BLOCKS = 6
    const val TEXT_MAX = 280
    const val POSTERS_MAX_IDS = 12
    const val POSTERS_MIN_IDS = 3
    const val ROW_NAME_MAX = 40
    const val STATS_MAX = 4
    const val NOTE_MAX = 40
    const val LIST_MAX_ROWS = 20
    const val LIST_TITLE_MAX = 40
    const val LIST_ITEM_MAX = 60
    const val TABLE_MAX_COLUMNS = 4
    const val TABLE_MAX_ROWS = 8
    const val TABLE_COLUMN_MAX = 16
    const val TABLE_CELL_MAX = 24
    const val GUIDE_MAX = 12
    const val CHIPS_MAX = 4
    const val CHIP_MAX = 48
    const val COLLECTION_NAME_MAX = 60

    /** Per-kind maximum in one answer (registry v1: Answer's limits; Progress ≤ 2). */
    val MAX_PER_KIND: Map<String, Int> = mapOf(
        "Posters" to 3, "Text" to 2, "Table" to 1, "Guide" to 1, "Chips" to 1, "Sources" to 1,
        "SaveAsCollection" to 1, "Progress" to 2, "Stats" to MAX_BLOCKS, "List" to MAX_BLOCKS,
    )

    /**
     * Validates a whole answer. [prose] is any plain text the reply held outside OpenUI Lang (the fallback).
     * [suggestionRequest] is true when the user asked for something to watch (then recommendations must be titles a
     * tool returned).
     */
    fun validate(
        root: GenNode?,
        facts: TurnToolFacts,
        prose: String? = null,
        suggestionRequest: Boolean = false,
    ): ValidatedAnswer {
        val drops = mutableListOf<DropReason>()
        val raw = rootBlocks(root)
        if (raw == null) return fallback(prose, facts, drops, emptyList())
        if (raw.size > MAX_BLOCKS) repeat(raw.size - MAX_BLOCKS) { drops += DropReason.TOO_MANY_BLOCKS }

        val kept = mutableListOf<AnswerBlock>()
        val perKind = mutableMapOf<String, Int>()
        for (node in raw.take(MAX_BLOCKS)) {
            val name = (node as? GenNode.Call)?.name
            val limit = name?.let { MAX_PER_KIND[it] }
            if (name != null && limit != null && (perKind[name] ?: 0) >= limit) {
                drops += DropReason.TOO_MANY_OF_KIND
                continue
            }
            when (val checked = block(node, facts, suggestionRequest)) {
                is Checked.Ok -> {
                    kept += checked.block
                    drops += checked.partialDrops
                    perKind[name!!] = (perKind[name] ?: 0) + 1
                }
                is Checked.Dropped -> drops += checked.reasons
            }
        }

        var blocks = foldThinPosterRows(kept)
        if (blocks.none { it is AnswerBlock.Posters } && blocks.any { it is AnswerBlock.SaveAsCollection }) {
            blocks = blocks.filterNot { it is AnswerBlock.SaveAsCollection }
            drops += DropReason.SAVE_WITHOUT_POSTERS
        }
        if (facts.webSearchRan && blocks.none { it == AnswerBlock.Sources }) blocks = blocks + AnswerBlock.Sources

        // A card with only chips or a Sources line says nothing: treat it as no answer and fall back.
        if (blocks.none { it.isContent }) return fallback(prose, facts, drops, blocks.filterIsInstance<AnswerBlock.Chips>())
        return ValidatedAnswer.Laid(blocks, drops)
    }

    /** Validates one block alone — for streaming, where blocks settle one by one (D33). Counts and folding are the whole answer's. */
    fun block(node: GenNode, facts: TurnToolFacts, suggestionRequest: Boolean = false): Checked {
        if (node !is GenNode.Call) return Checked.Dropped(DropReason.UNKNOWN_COMPONENT)
        if (containsUnsupported(node)) return Checked.Dropped(DropReason.UNSUPPORTED_FEATURE)
        return when (node.name) {
            "Text" -> text(node, facts)
            "Posters" -> posters(node, facts)
            "Stats" -> stats(node, facts)
            "List" -> list(node, facts, suggestionRequest)
            "Table" -> table(node, facts)
            "Guide" -> guide(node, facts)
            "Progress" -> progress(node, facts)
            "Sources" -> if (facts.webSearchRan) Checked.Ok(AnswerBlock.Sources) else Checked.Dropped(DropReason.SOURCES_WITHOUT_WEB_SEARCH)
            "Chips" -> chips(node)
            "SaveAsCollection" -> Checked.Ok(AnswerBlock.SaveAsCollection(optionalString(node, 0)?.let { cutAtWord(it, COLLECTION_NAME_MAX) }))
            else -> Checked.Dropped(DropReason.UNKNOWN_COMPONENT)
        }
    }

    /** Resolves `"r2.episodes_left"` / `"r3.groups.0.name"` against this turn's tool results. Null when absent. */
    fun resolve(ref: String, facts: TurnToolFacts): ToolValue? {
        val parts = ref.split('.')
        var value: ToolValue? = facts.results[parts.first()] ?: return null
        for (part in parts.drop(1)) {
            value = when (val v = value) {
                is ToolValue.Obj -> v.fields[part]
                is ToolValue.Arr -> part.toIntOrNull()?.let { v.items.getOrNull(it) }
                else -> null
            } ?: return null
        }
        return value
    }

    // ------------------------------------------------------------------ blocks

    private fun text(node: GenNode.Call, facts: TurnToolFacts): Checked {
        val body = node.args.getOrNull(0) as? GenNode.Str ?: return Checked.Dropped(DropReason.MISSING_ARGUMENT)
        val cleaned = cleanText(body.value, facts)
        return if (cleaned.text.isEmpty()) Checked.Dropped(cleaned.drops.ifEmpty { listOf(DropReason.EMPTY_AFTER_CHECKS) })
        else Checked.Ok(AnswerBlock.Text(cleaned.text), cleaned.drops)
    }

    private fun posters(node: GenNode.Call, facts: TurnToolFacts): Checked {
        val ids = node.args.getOrNull(0) as? GenNode.Arr ?: return Checked.Dropped(DropReason.MISSING_ARGUMENT)
        val handedOut = facts.ids(HandedOutKind.TITLE)
        val drops = mutableListOf<DropReason>()
        val kept = ids.items.mapNotNull { item ->
            val id = (item as? GenNode.Str)?.value
            if (id != null && id in handedOut) id else { drops += DropReason.ID_NOT_FROM_TOOLS; null }
        }.distinct().take(POSTERS_MAX_IDS)
        if (kept.isEmpty()) return Checked.Dropped(drops.ifEmpty { listOf(DropReason.EMPTY_AFTER_CHECKS) })
        val name = optionalString(node, 1)?.let { cutAtWord(it, ROW_NAME_MAX) }
        val anchor = optionalString(node, 2)?.takeIf { it in handedOut }
        return Checked.Ok(AnswerBlock.Posters(kept, name, anchor), drops)
    }

    private fun stats(node: GenNode.Call, facts: TurnToolFacts): Checked {
        val items = node.args.getOrNull(0) as? GenNode.Arr ?: return Checked.Dropped(DropReason.MISSING_ARGUMENT)
        val drops = mutableListOf<DropReason>()
        val stats = items.items.mapNotNull { item ->
            val stat = item as? GenNode.Call
            if (stat == null || stat.name != "Stat") { drops += DropReason.WRONG_TYPE; return@mapNotNull null }
            // The value is a fact reference and nothing else: a typed number or sentence fails (D32).
            val ref = factRef(stat.args.getOrNull(0))
            if (ref == null) { drops += DropReason.WRONG_TYPE; return@mapNotNull null }
            val value = resolve(ref, facts)?.takeIf { it.isScalar }
            if (value == null) { drops += DropReason.FACT_NOT_RESOLVED; return@mapNotNull null }
            AnswerBlock.Stat(FactValue(ref, value), optionalString(stat, 1)?.let { cutAtWord(it, NOTE_MAX) })
        }.take(STATS_MAX)
        return if (stats.isEmpty()) Checked.Dropped(drops.ifEmpty { listOf(DropReason.EMPTY_AFTER_CHECKS) })
        else Checked.Ok(AnswerBlock.Stats(stats), drops)
    }

    private fun list(node: GenNode.Call, facts: TurnToolFacts, suggestionRequest: Boolean): Checked {
        val title = optionalString(node, 1)?.let { cutAtWord(it, LIST_TITLE_MAX) }
        return when (val items = node.args.getOrNull(0)) {
            is GenNode.Obj -> {
                val each = (items.fields["each"] as? GenNode.Str)?.value ?: return Checked.Dropped(DropReason.MISSING_ARGUMENT)
                val show = (items.fields["show"] as? GenNode.Str)?.value ?: return Checked.Dropped(DropReason.MISSING_ARGUMENT)
                val detail = (items.fields["detail"] as? GenNode.Str)?.value
                val rows = (resolve(each, facts) as? ToolValue.Arr)?.items ?: return Checked.Dropped(DropReason.FACT_NOT_RESOLVED)
                val drawable = rows.filter { row -> (row as? ToolValue.Obj)?.fields?.get(show)?.isScalar == true }
                if (drawable.isEmpty()) return Checked.Dropped(DropReason.EMPTY_AFTER_CHECKS)
                val shown = drawable.take(LIST_MAX_ROWS)
                Checked.Ok(AnswerBlock.ListFromTool(each, shown, show, detail, moreCount = drawable.size - shown.size, title = title))
            }
            is GenNode.Arr -> {
                val drops = mutableListOf<DropReason>()
                val titles = facts.titleNames.values.map(::normalise).toSet()
                val words = items.items.mapNotNull { item ->
                    val s = (item as? GenNode.Str)?.value?.trim()
                    when {
                        s.isNullOrEmpty() -> { drops += DropReason.WRONG_TYPE; null }
                        hasLinkOrMarkup(s) -> { drops += DropReason.LINK_OR_MARKUP; null }
                        // A recommendation is only a title a tool returned (and then it belongs in Posters).
                        suggestionRequest && normalise(s) !in titles -> { drops += DropReason.RECOMMENDATION_NOT_FROM_TOOLS; null }
                        else -> cutAtWord(s, LIST_ITEM_MAX)
                    }
                }.take(LIST_MAX_ROWS)
                if (words.isEmpty()) Checked.Dropped(drops.ifEmpty { listOf(DropReason.EMPTY_AFTER_CHECKS) })
                else Checked.Ok(AnswerBlock.ListOfWords(words, title), drops)
            }
            null -> Checked.Dropped(DropReason.MISSING_ARGUMENT)
            else -> Checked.Dropped(DropReason.WRONG_TYPE)
        }
    }

    private fun table(node: GenNode.Call, facts: TurnToolFacts): Checked {
        val columnsNode = node.args.getOrNull(0) as? GenNode.Arr ?: return Checked.Dropped(DropReason.MISSING_ARGUMENT)
        val rowsNode = node.args.getOrNull(1) as? GenNode.Arr ?: return Checked.Dropped(DropReason.MISSING_ARGUMENT)
        val columns = columnsNode.items.map { (it as? GenNode.Str)?.value ?: return Checked.Dropped(DropReason.WRONG_TYPE) }
            .take(TABLE_MAX_COLUMNS).map { cutAtWord(it, TABLE_COLUMN_MAX) }
        if (columns.isEmpty()) return Checked.Dropped(DropReason.EMPTY_AFTER_CHECKS)
        val drops = mutableListOf<DropReason>()
        val rows = rowsNode.items.mapNotNull { rowNode ->
            val cells = (rowNode as? GenNode.Arr)?.items ?: run { drops += DropReason.WRONG_TYPE; return@mapNotNull null }
            // A cell that does not resolve drops its row, so the columns stay aligned.
            cells.take(columns.size).map { cell ->
                val ref = factRef(cell)
                when {
                    ref != null -> resolve(ref, facts)?.takeIf { it.isScalar }?.let { TableCell.Fact(FactValue(ref, it)) }
                        ?: run { drops += DropReason.FACT_NOT_RESOLVED; return@mapNotNull null }
                    cell is GenNode.Str -> TableCell.Words(cutAtWord(cell.value, TABLE_CELL_MAX))
                    else -> { drops += DropReason.WRONG_TYPE; return@mapNotNull null }
                }
            }.takeIf { it.isNotEmpty() }
        }.take(TABLE_MAX_ROWS)
        return if (rows.isEmpty()) Checked.Dropped(drops.ifEmpty { listOf(DropReason.EMPTY_AFTER_CHECKS) })
        else Checked.Ok(AnswerBlock.Table(columns, rows), drops)
    }

    private fun guide(node: GenNode.Call, facts: TurnToolFacts): Checked {
        val slots = node.args.getOrNull(0) as? GenNode.Arr ?: return Checked.Dropped(DropReason.MISSING_ARGUMENT)
        val handedOut = facts.ids(HandedOutKind.PROGRAMME)
        val drops = mutableListOf<DropReason>()
        val kept = slots.items.mapNotNull { item ->
            val id = (item as? GenNode.Str)?.value
            if (id != null && id in handedOut) id else { drops += DropReason.ID_NOT_FROM_TOOLS; null }
        }.distinct().take(GUIDE_MAX)
        return if (kept.isEmpty()) Checked.Dropped(drops.ifEmpty { listOf(DropReason.EMPTY_AFTER_CHECKS) })
        else Checked.Ok(AnswerBlock.Guide(kept), drops)
    }

    private fun progress(node: GenNode.Call, facts: TurnToolFacts): Checked {
        val id = (node.args.getOrNull(0) as? GenNode.Str)?.value ?: return Checked.Dropped(DropReason.MISSING_ARGUMENT)
        return if (id in facts.ids(HandedOutKind.PROGRESS)) Checked.Ok(AnswerBlock.Progress(id))
        else Checked.Dropped(DropReason.ID_NOT_FROM_TOOLS)
    }

    private fun chips(node: GenNode.Call): Checked {
        val requests = node.args.getOrNull(0) as? GenNode.Arr ?: return Checked.Dropped(DropReason.MISSING_ARGUMENT)
        val drops = mutableListOf<DropReason>()
        val kept = requests.items.mapNotNull { item ->
            val s = (item as? GenNode.Str)?.value?.trim()?.replace(Regex("\\s+"), " ")
            when {
                s.isNullOrEmpty() -> { drops += DropReason.WRONG_TYPE; null }
                hasLinkOrMarkup(s) -> { drops += DropReason.LINK_OR_MARKUP; null }
                else -> cutAtWord(s, CHIP_MAX)
            }
        }.distinct().take(CHIPS_MAX)
        return if (kept.isEmpty()) Checked.Dropped(drops.ifEmpty { listOf(DropReason.EMPTY_AFTER_CHECKS) })
        else Checked.Ok(AnswerBlock.Chips(kept), drops)
    }

    // ------------------------------------------------------------------ whole-answer rules

    /** A row needs 3 resolved posters; a thinner one folds into the first row (cut at 12). */
    private fun foldThinPosterRows(blocks: List<AnswerBlock>): List<AnswerBlock> {
        val rows = blocks.filterIsInstance<AnswerBlock.Posters>()
        if (rows.size < 2) return blocks
        val first = rows.first()
        val thin = rows.drop(1).filter { it.ids.size < POSTERS_MIN_IDS }
        if (thin.isEmpty()) return blocks
        val merged = first.copy(ids = (first.ids + thin.flatMap { it.ids }).distinct().take(POSTERS_MAX_IDS))
        return blocks.mapNotNull { block ->
            when {
                block === first -> merged
                thin.any { it === block } -> null
                else -> block
            }
        }
    }

    private fun fallback(
        prose: String?,
        facts: TurnToolFacts,
        drops: MutableList<DropReason>,
        chips: List<AnswerBlock.Chips>,
    ): ValidatedAnswer {
        val cleaned = prose?.let { cleanText(stripOpenUiLines(it), facts) }
        if (cleaned == null || cleaned.text.isEmpty()) {
            cleaned?.let { drops += it.drops }
            return ValidatedAnswer.Unusable(drops)
        }
        return ValidatedAnswer.Laid(listOf(AnswerBlock.Text(cleaned.text)) + chips, drops + cleaned.drops, fellBackToProse = true)
    }

    // ------------------------------------------------------------------ text rules

    private class Cleaned(val text: String, val drops: List<DropReason>)

    /**
     * One line, no markup, no links, at most 280 characters cut at a sentence end, and every number in it is one a
     * tool returned this turn (else that sentence goes).
     */
    private fun cleanText(raw: String, facts: TurnToolFacts): Cleaned {
        val drops = mutableListOf<DropReason>()
        val flat = raw.replace(Regex("[\\r\\n\\t]+"), " ")
            .replace("**", "").replace("__", "").replace("`", "")
            .replace(Regex("(^|\\s)#+\\s"), " ")
            .replace(Regex("\\s+"), " ").trim()
        val toolNumbers = toolNumbers(facts)
        val sentences = splitSentences(flat).filter { sentence ->
            when {
                hasLinkOrMarkup(sentence) -> { drops += DropReason.LINK_OR_MARKUP; false }
                numbersIn(sentence).any { it !in toolNumbers } -> { drops += DropReason.NUMBER_NOT_FROM_TOOLS; false }
                else -> true
            }
        }
        val out = StringBuilder()
        for (sentence in sentences) {
            val next = if (out.isEmpty()) sentence else "$out $sentence"
            if (next.length > TEXT_MAX) {
                if (out.isEmpty()) out.append(cutAtWord(sentence, TEXT_MAX - 1)).append('…')
                break
            }
            out.clear(); out.append(next)
        }
        return Cleaned(out.toString(), drops)
    }

    /** Sentences end at . ! ? or … followed by a space (no lookbehind: the same code runs on Kotlin/Native). */
    private fun splitSentences(text: String): List<String> {
        val out = mutableListOf<String>()
        var start = 0
        for (i in text.indices) {
            val endsHere = text[i] in ".!?…" && (i + 1 == text.length || text[i + 1] == ' ')
            if (endsHere) {
                out += text.substring(start, i + 1).trim()
                start = i + 1
            }
        }
        if (start < text.length) out += text.substring(start).trim()
        return out.filter { it.isNotEmpty() }
    }

    /** Digit runs, read as numbers: "1,234" → 1234, "4.5" → 4.5, "50%" → 50. */
    private val NUMBER = Regex("\\d[\\d,]*(?:\\.\\d+)?")
    internal fun numbersIn(text: String): List<Double> =
        NUMBER.findAll(text).mapNotNull { m ->
            val token = m.value.trimEnd(',')
            // A comma followed by exactly three digits is a thousands separator; otherwise it ends the number.
            val digits = if (Regex("^\\d{1,3}(,\\d{3})+(\\.\\d+)?$").matches(token)) token.replace(",", "") else token.substringBefore(',')
            digits.toDoubleOrNull()
        }.toList()

    private fun toolNumbers(facts: TurnToolFacts): Set<Double> {
        val out = mutableSetOf<Double>()
        fun walk(v: ToolValue) {
            when (v) {
                is ToolValue.Num -> out += v.value
                is ToolValue.Str -> v.value.trim().toDoubleOrNull()?.let { out += it }
                is ToolValue.Arr -> v.items.forEach(::walk)
                is ToolValue.Obj -> v.fields.values.forEach(::walk)
                is ToolValue.Bool, ToolValue.Null -> Unit
            }
        }
        facts.results.values.forEach(::walk)
        return out
    }

    private val LINK = Regex("(https?://|www\\.|\\]\\(|<a\\s)", RegexOption.IGNORE_CASE)
    private fun hasLinkOrMarkup(text: String): Boolean = LINK.containsMatchIn(text)

    /** Lines that look like OpenUI Lang statements are never shown as prose. */
    private fun stripOpenUiLines(text: String): String =
        text.lines().filterNot { Regex("^\\s*[A-Za-z_][A-Za-z0-9_]*\\s*=").containsMatchIn(it) }.joinToString(" ")

    // ------------------------------------------------------------------ helpers

    private fun rootBlocks(root: GenNode?): List<GenNode>? {
        val call = root as? GenNode.Call ?: return null
        if (call.name != "Answer") return null
        return (call.args.getOrNull(0) as? GenNode.Arr)?.items
    }

    private fun factRef(node: GenNode?): String? =
        ((node as? GenNode.Obj)?.fields?.get("f") as? GenNode.Str)?.value?.takeIf { it.isNotBlank() }

    private fun optionalString(call: GenNode.Call, index: Int): String? =
        (call.args.getOrNull(index) as? GenNode.Str)?.value?.trim()?.takeIf { it.isNotEmpty() }

    private fun containsUnsupported(node: GenNode): Boolean = when (node) {
        is GenNode.Unsupported -> true
        is GenNode.Call -> node.args.any(::containsUnsupported)
        is GenNode.Arr -> node.items.any(::containsUnsupported)
        is GenNode.Obj -> node.fields.values.any(::containsUnsupported)
        else -> false
    }

    internal fun cutAtWord(text: String, max: Int): String {
        val t = text.trim()
        if (t.length <= max) return t
        val cut = t.take(max)
        val space = cut.lastIndexOf(' ')
        return (if (space >= max / 2) cut.take(space) else cut).trimEnd()
    }

    private fun normalise(s: String): String =
        s.lowercase().map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("").split(' ').filter { it.isNotEmpty() }.joinToString(" ")

    private val ToolValue.isScalar: Boolean get() = this is ToolValue.Str || this is ToolValue.Num || this is ToolValue.Bool

    private val AnswerBlock.isContent: Boolean
        get() = this !is AnswerBlock.Chips && this != AnswerBlock.Sources && this !is AnswerBlock.SaveAsCollection

    sealed interface Checked {
        data class Ok(val block: AnswerBlock, val partialDrops: List<DropReason> = emptyList()) : Checked
        data class Dropped(val reasons: List<DropReason>) : Checked {
            constructor(reason: DropReason) : this(listOf(reason))
        }
    }
}
