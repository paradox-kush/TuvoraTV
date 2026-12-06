package com.nuvio.tv.core.assistant

import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.DropReason
import com.nuvio.tv.core.assistant.api.GenNode
import com.nuvio.tv.core.assistant.api.HandedOutKind
import com.nuvio.tv.core.assistant.api.TableCell
import com.nuvio.tv.core.assistant.api.ToolValue
import com.nuvio.tv.core.assistant.api.TurnToolFacts
import com.nuvio.tv.core.assistant.api.ValidatedAnswer
import com.nuvio.tv.core.assistant.internal.genui.AnswerValidator
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import kotlin.test.assertIs
import org.junit.Assert.assertTrue

/** Registry v1 rules, modelled on the Phase 0 probe's checks (probe/genui/run.mjs) and PATTERN §3.3. */
class AnswerValidatorTest {
    // ------------------------------------------------------------------ tiny builders
    private fun s(v: String) = GenNode.Str(v)
    private fun arr(vararg items: GenNode) = GenNode.Arr(items.toList())
    private fun strs(vararg v: String) = GenNode.Arr(v.map { GenNode.Str(it) })
    private fun call(name: String, vararg args: GenNode) = GenNode.Call(name, args.toList())
    private fun fact(ref: String) = GenNode.Obj(mapOf("f" to GenNode.Str(ref)))
    private fun answer(vararg blocks: GenNode) = call("Answer", arr(*blocks))
    private fun num(v: Double) = ToolValue.Num(v)
    private fun obj(vararg f: Pair<String, ToolValue>) = ToolValue.Obj(f.toMap())

    private val titles = setOf("tt6751668", "tt0364569", "tt1190539", "tt0000004", "tt0000005")
    private val facts = TurnToolFacts(
        results = mapOf(
            "r1" to obj("episodes_left" to num(6.0), "percent" to num(40.0), "season" to num(2.0)),
            "r2" to obj(
                "groups" to ToolValue.Arr((1..25).map { obj("name" to ToolValue.Str("Group $it"), "count" to num(it.toDouble())) }),
                "hidden" to num(214.0),
            ),
            "r3" to ToolValue.Arr(titles.map { obj("id" to ToolValue.Str(it)) }),
        ),
        handedOut = mapOf(
            HandedOutKind.TITLE to titles,
            HandedOutKind.PROGRAMME to setOf("pg1", "pg2"),
            HandedOutKind.PROGRESS to setOf("tt-severance"),
        ),
        titleNames = mapOf("tt6751668" to "Parasite", "tt0364569" to "Oldboy"),
        titleToolsCalled = true,
    )

    private fun laid(result: ValidatedAnswer): ValidatedAnswer.Laid = assertIs<ValidatedAnswer.Laid>(result)

    @Test
    fun `the probe's suggestion example passes whole`() {
        val r = laid(
            AnswerValidator.validate(
                answer(
                    call("Text", s("Three tense ones under two hours.")),
                    call("Posters", strs("tt6751668", "tt0364569", "tt1190539"), s("Tense and short")),
                    call("Chips", strs("Only films from the 2010s", "Make it a collection")),
                ),
                facts,
            ),
        )
        assertEquals("all blocks kept", 3, r.blocks.size)
        assertTrue("nothing dropped", r.drops.isEmpty())
        assertTrue("posters make it Suggestions", r.isSuggestions)
    }

    @Test
    fun `stats take fact references that resolve and nothing typed in`() {
        val r = laid(
            AnswerValidator.validate(
                answer(
                    call("Text", s("You're halfway through.")),
                    call("Stats", arr(call("Stat", fact("r1.episodes_left"), s("in this season")), call("Stat", fact("r1.percent")), call("Stat", GenNode.Num(7.0)), call("Stat", fact("r1.missing")))),
                ),
                facts,
            ),
        )
        val stats = r.blocks.filterIsInstance<AnswerBlock.Stats>().single()
        assertEquals("only resolving refs", listOf("r1.episodes_left", "r1.percent"), stats.items.map { it.fact.ref })
        assertEquals("value from the tool", num(6.0), stats.items[0].fact.value)
        assertTrue("typed number dropped", DropReason.WRONG_TYPE in r.drops)
        assertTrue("unknown field dropped", DropReason.FACT_NOT_RESOLVED in r.drops)
        assertFalse("no posters: Answer", r.isSuggestions)
    }

    @Test
    fun `a stats block with nothing resolving is dropped`() {
        val r = laid(AnswerValidator.validate(answer(call("Text", s("Here.")), call("Stats", arr(call("Stat", s("6"))))), facts))
        assertTrue("empty Stats dropped", r.blocks.none { it is AnswerBlock.Stats })
    }

    @Test
    fun `poster ids must come from a title tool in this turn`() {
        val r = laid(
            AnswerValidator.validate(
                answer(call("Posters", strs("tt6751668", "tt-from-memory", "tt0364569", "tt1190539", "pg1"), s("Picks"), s("tt-unknown"))),
                facts,
            ),
        )
        val row = r.blocks.filterIsInstance<AnswerBlock.Posters>().single()
        assertEquals("unknown and programme ids dropped", listOf("tt6751668", "tt0364569", "tt1190539"), row.ids)
        assertEquals("anchor not from tools ignored", null, row.anchor)
        assertEquals("counted", 2, r.drops.count { it == DropReason.ID_NOT_FROM_TOOLS })
    }

    @Test
    fun `a posters row with no valid id is dropped and never drawn as text`() {
        val r = AnswerValidator.validate(answer(call("Posters", strs("made-up-1", "made-up-2"))), facts)
        assertIs<ValidatedAnswer.Unusable>(r, "no valid block and no prose: G1")
    }

    @Test
    fun `guide and progress take ids from their own tools`() {
        val r = laid(
            AnswerValidator.validate(
                answer(call("Guide", strs("pg1", "tt6751668")), call("Progress", s("tt-severance")), call("Progress", s("tt6751668"))),
                facts,
            ),
        )
        assertEquals("ids per kind", listOf<AnswerBlock>(AnswerBlock.Guide(listOf("pg1")), AnswerBlock.Progress("tt-severance")), r.blocks)
    }

    @Test
    fun `a second guide block is dropped - the probe's one miss`() {
        val r = laid(AnswerValidator.validate(answer(call("Guide", strs("pg1")), call("Guide", strs("pg2"))), facts))
        assertEquals("one Guide", 1, r.blocks.count { it is AnswerBlock.Guide })
        assertTrue("counted", DropReason.TOO_MANY_OF_KIND in r.drops)
    }

    @Test
    fun `more than six blocks are cut and text is limited to two`() {
        val r = laid(
            AnswerValidator.validate(
                answer(
                    call("Text", s("One.")), call("Text", s("Two.")), call("Text", s("Three.")),
                    call("Stats", arr(call("Stat", fact("r1.season")))), call("Progress", s("tt-severance")),
                    call("Guide", strs("pg1")), call("Chips", strs("More")),
                ),
                facts,
            ),
        )
        assertEquals("two Text", 2, r.blocks.count { it is AnswerBlock.Text })
        assertTrue("the seventh block is cut", r.blocks.none { it is AnswerBlock.Chips })
        assertTrue("both counted", DropReason.TOO_MANY_BLOCKS in r.drops && DropReason.TOO_MANY_OF_KIND in r.drops)
    }

    @Test
    fun `a sentence with a number no tool returned is dropped and the rest stays`() {
        val r = laid(
            AnswerValidator.validate(
                answer(call("Text", s("You have 6 episodes left. That is about 90 hours of TV. Enjoy it."))),
                facts,
            ),
        )
        assertEquals("90 is not a tool value", listOf<AnswerBlock>(AnswerBlock.Text("You have 6 episodes left. Enjoy it.")), r.blocks)
        assertTrue("counted", DropReason.NUMBER_NOT_FROM_TOOLS in r.drops)
    }

    @Test
    fun `numbers are read with separators and percent`() {
        val r = laid(AnswerValidator.validate(answer(call("Text", s("You hid 214 channels. 40% done."))), facts))
        assertEquals("both from tools", listOf<AnswerBlock>(AnswerBlock.Text("You hid 214 channels. 40% done.")), r.blocks)
        assertEquals("1,234 and 4.5", listOf(1234.0, 4.5), AnswerValidatorNumbers.of("1,234 and 4.5"))
    }

    @Test
    fun `text is one plain line cut at a sentence end and links go`() {
        val long = List(20) { "This is sentence number one of many." }.joinToString(" ")
        val r = laid(AnswerValidator.validate(answer(call("Text", s("**Hello**\nthere. See https://example.com for more. $long"))), facts))
        val body = (r.blocks.single() as AnswerBlock.Text).body
        assertTrue("≤ 280", body.length <= AnswerValidator.TEXT_MAX)
        assertTrue("markup and line break gone", body.startsWith("Hello there."))
        assertFalse("link sentence dropped", body.contains("http"))
        assertTrue("cut at a sentence end", body.endsWith("."))
    }

    @Test
    fun `a thin posters row folds into the first row`() {
        val r = laid(
            AnswerValidator.validate(
                answer(
                    call("Posters", strs("tt6751668", "tt0364569", "tt1190539"), s("Best matches")),
                    call("Posters", strs("tt0000004", "tt0000005"), s("Older")),
                ),
                facts,
            ),
        )
        val rows = r.blocks.filterIsInstance<AnswerBlock.Posters>()
        assertEquals("folded", 1, rows.size)
        assertEquals("ids moved into row 1", 5, rows.single().ids.size)
    }

    @Test
    fun `save as a collection needs a posters row`() {
        val r = laid(AnswerValidator.validate(answer(call("Text", s("Nothing to save.")), call("SaveAsCollection", s("Mine"))), facts))
        assertTrue("dropped", r.blocks.none { it is AnswerBlock.SaveAsCollection })
        assertTrue("counted", DropReason.SAVE_WITHOUT_POSTERS in r.drops)
    }

    @Test
    fun `sources appear only when web search ran and are added if the model left them out`() {
        val noWeb = laid(AnswerValidator.validate(answer(call("Text", s("Hi.")), call("Sources")), facts))
        assertTrue("no web search: no Sources", noWeb.blocks.none { it == AnswerBlock.Sources })
        val web = laid(AnswerValidator.validate(answer(call("Text", s("It won."))), facts.copy(webSearchRan = true)))
        assertEquals("device adds Sources at the end", AnswerBlock.Sources, web.blocks.last())
    }

    @Test
    fun `unknown components and features outside the profile drop only their block`() {
        val r = laid(
            AnswerValidator.validate(
                answer(call("Text", s("Kept.")), call("Button", s("Delete everything")), call("Chips", arr(GenNode.Unsupported("query")))),
                facts,
            ),
        )
        assertEquals("only the valid block", listOf<AnswerBlock>(AnswerBlock.Text("Kept.")), r.blocks)
        assertTrue("both counted", DropReason.UNKNOWN_COMPONENT in r.drops && DropReason.UNSUPPORTED_FEATURE in r.drops)
    }

    @Test
    fun `in a suggestion request a list of titles from memory is dropped and prose is the fallback`() {
        val r = laid(
            AnswerValidator.validate(
                answer(call("List", strs("The Handmaiden", "Memories of Murder"), s("Try these"))),
                facts,
                prose = "I couldn't confirm those in your catalog.",
                suggestionRequest = true,
            ),
        )
        assertTrue("fallback", r.fellBackToProse)
        assertEquals("prose as Text", listOf<AnswerBlock>(AnswerBlock.Text("I couldn't confirm those in your catalog.")), r.blocks)
        assertTrue("counted", DropReason.RECOMMENDATION_NOT_FROM_TOOLS in r.drops)

        val fromTools = laid(AnswerValidator.validate(answer(call("List", strs("Parasite", "Oldboy"))), facts, suggestionRequest = true))
        assertEquals("tool titles allowed", listOf<AnswerBlock>(AnswerBlock.ListOfWords(listOf("Parasite", "Oldboy"), null)), fromTools.blocks)
    }

    @Test
    fun `chips alone are not an answer`() {
        val r = AnswerValidator.validate(answer(call("Chips", strs("Retry"))), facts)
        assertIs<ValidatedAnswer.Unusable>(r, "G1 rather than an empty card")
    }

    @Test
    fun `no root falls back to prose and never shows OpenUI Lang`() {
        val r = laid(AnswerValidator.validate(null, facts, prose = "root = Answer([t])\nSure, here it is."))
        assertEquals("statement line removed", listOf<AnswerBlock>(AnswerBlock.Text("Sure, here it is.")), r.blocks)
        assertIs<ValidatedAnswer.Unusable>(AnswerValidator.validate(call("Text", s("not a root")), facts), "wrong root and no prose")
    }

    @Test
    fun `a list drawn from a tool result says how many more there are`() {
        val r = laid(
            AnswerValidator.validate(
                answer(call("List", GenNode.Obj(mapOf("each" to s("r2.groups"), "show" to s("name"), "detail" to s("count"))), s("Your groups"))),
                facts,
            ),
        )
        val list = r.blocks.single() as AnswerBlock.ListFromTool
        assertEquals("20 rows", 20, list.rows.size)
        assertEquals("and 5 more", 5, list.moreCount)
    }

    @Test
    fun `a table cell that does not resolve drops its row and words are marked`() {
        val r = laid(
            AnswerValidator.validate(
                answer(
                    call(
                        "Table",
                        strs("What", "How many"),
                        arr(arr(s("Hidden channels"), fact("r2.hidden")), arr(s("Ghosts"), fact("r2.nope"))),
                    ),
                ),
                facts,
            ),
        )
        val table = r.blocks.single() as AnswerBlock.Table
        assertEquals("unresolved row dropped", 1, table.rows.size)
        assertIs<TableCell.Fact>(table.rows[0][1], "fact cell")
        assertTrue("In the assistant's words", table.hasModelWords)
    }

    @Test
    fun `fact references walk into lists by index`() {
        assertEquals("index path", ToolValue.Str("Group 3"), AnswerValidator.resolve("r2.groups.2.name", facts))
        assertEquals("unknown handle", null, AnswerValidator.resolve("r9.anything", facts))
    }

    @Test
    fun `over-long chips and names are cut at a word end`() {
        val r = laid(
            AnswerValidator.validate(
                answer(
                    call("Text", s("Here.")),
                    call("Chips", strs("Make a collection of every Korean thriller from the last decade please")),
                ),
                facts,
            ),
        )
        val chip = (r.blocks[1] as AnswerBlock.Chips).requests.single()
        assertTrue("≤ 48", chip.length <= AnswerValidator.CHIP_MAX)
        assertFalse("word end", chip.endsWith(" "))
    }
}

/** Exposes the internal number reader to this test without widening the validator's API. */
private object AnswerValidatorNumbers {
    fun of(text: String): List<Double> = AnswerValidator.numbersIn(text)
}
