package com.nuvio.tv.core.assistant

import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.GenNode
import com.nuvio.tv.core.assistant.api.HandedOutKind
import com.nuvio.tv.core.assistant.api.ToolValue
import com.nuvio.tv.core.assistant.api.TurnToolFacts
import com.nuvio.tv.core.assistant.api.ValidatedAnswer
import com.nuvio.tv.core.assistant.internal.genui.OpenUiParser
import com.nuvio.tv.core.assistant.internal.genui.OpenUiStream
import org.junit.Test
import org.junit.Assert.assertEquals
import kotlin.test.assertIs
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class OpenUiParserTest {
    private fun root(text: String): GenNode? = OpenUiParser.root(OpenUiParser.parse(text))
    private fun s(v: String) = GenNode.Str(v)
    private fun blocks(node: GenNode?): List<GenNode> = ((assertIs<GenNode.Call>(node)).args.first() as GenNode.Arr).items

    @Test
    fun `references resolve even when used before they are defined`() {
        val node = root(
            """
            root = Answer([intro, picks])
            intro = Text("Three tense ones.")
            picks = Posters(["tt1", "tt2"], "Tense")
            """.trimIndent(),
        )
        assertEquals(
            GenNode.Call("Answer", listOf(GenNode.Arr(listOf(
                GenNode.Call("Text", listOf(s("Three tense ones."))),
                GenNode.Call("Posters", listOf(GenNode.Arr(listOf(s("tt1"), s("tt2"))), s("Tense"))),
            )))),
            node)
    }

    @Test
    fun `literals objects escapes and comments parse`() {
        val node = root("""root = Answer([Stats([Stat({"f": "r1.left"}, 'it\'s "6"'), Stat(-2.5, null, true)])]) // trailing""")
        val stat = blocks(node).single() as GenNode.Call
        val items = (stat.args.single() as GenNode.Arr).items.map { it as GenNode.Call }
        assertEquals(GenNode.Obj(mapOf("f" to s("r1.left"))), items[0].args[0])
        assertEquals(s("it's \"6\""), items[0].args[1])
        assertEquals(listOf(GenNode.Num(-2.5), GenNode.Null, GenNode.Bool(true)), items[1].args)
    }

    @Test
    fun `a statement may run over several lines`() {
        val node = root("root = Answer([\n  Text(\"a\"),\n  Text(\"b\")\n])")
        assertEquals(2, blocks(node).size)
    }

    @Test
    fun `prose is kept and code fences are dropped`() {
        val p = OpenUiParser.parse("Here you go.\n```openui\nroot = Answer([Text(\"x\")])\n```\nEnjoy.")
        assertEquals("Here you go. Enjoy.", p.prose)
        assertEquals(listOf("root"), p.order)
    }

    @Test
    fun `constructs outside the Tuvora profile cost one block, not the answer`() {
        val node = root(
            """
            root = Answer([Text("ok"), Query("x"), Text(${'$'}count), Text(@Now), Text(a + b), Text(x ? "y" : "z"), Text(r1.name), missing])
            """.trimIndent(),
        )
        val b = blocks(node)
        assertEquals(GenNode.Call("Text", listOf(s("ok"))), b[0])
        assertEquals(GenNode.Unsupported("query"), b[1])
        val features = b.drop(2).map { n -> (n as? GenNode.Unsupported)?.feature ?: ((n as GenNode.Call).args.single() as GenNode.Unsupported).feature }
        assertEquals(listOf("state", "builtin", "operator", "ternary", "member_access", "undefined_reference"), features)
    }

    @Test
    fun `a cycle is unsupported rather than a crash`() {
        val node = root("root = Answer([a])\na = Text(b)\nb = a")
        val text = blocks(node).single() as GenNode.Call
        assertEquals(GenNode.Unsupported("cycle"), text.args.single())
    }

    @Test
    fun `a line that does not parse is a syntax block`() {
        val node = root("root = Answer([bad])\nbad = Text(\"unterminated)")
        assertEquals(GenNode.Unsupported("syntax"), blocks(node).single())
    }

    @Test
    fun `without root the last Answer call is the root and no Answer means none`() {
        assertIs<GenNode.Call>(root("a = Answer([Text(\"x\")])"))
        assertNull(root("Just words, no layout."))
    }

    @Test
    fun `streaming waits for a closed line before it counts`() {
        val p = OpenUiParser.parse("root = Answer([Text(\"a\")])", completeOnly = true)
        assertTrue("no newline yet: not settled", p.statements.isEmpty())
        val q = OpenUiParser.parse("root = Answer([Text(\"a\")])\n", completeOnly = true)
        assertEquals(listOf("root"), q.order)
    }
}

class OpenUiStreamTest {
    private val facts = TurnToolFacts(
        results = mapOf("r1" to ToolValue.Obj(mapOf("left" to ToolValue.Num(6.0)))),
        handedOut = mapOf(HandedOutKind.TITLE to setOf("tt1", "tt2", "tt3")),
        titleToolsCalled = true,
    )

    @Test
    fun `blocks settle in order once everything they refer to is complete`() {
        val stream = OpenUiStream({ facts })
        assertEquals(emptyList<AnswerBlock>(), stream.append("root = Answer([intro, picks])\n"))
        val first = stream.append("intro = Text(\"Three picks.\")\n")
        assertEquals(listOf<AnswerBlock>(AnswerBlock.Text("Three picks.")), first)
        assertEquals("half a line is not settled", emptyList<AnswerBlock>(), stream.append("picks = Posters([\"tt1\", \"tt2\""))
        val second = stream.append(", \"tt3\"], \"Tense\")\n")
        assertEquals(listOf("tt1", "tt2", "tt3"), (second.single() as AnswerBlock.Posters).ids)
    }

    @Test
    fun `an invalid block is skipped without holding back the ones after it`() {
        val stream = OpenUiStream({ facts })
        val out = stream.append("root = Answer([Posters([\"tt-not-handed-out\"]), Text(\"After.\")])\n")
        assertEquals(listOf<AnswerBlock>(AnswerBlock.Text("After.")), out)
    }

    @Test
    fun `finish validates the whole answer and falls back to prose`() {
        val stream = OpenUiStream({ facts })
        stream.append("Nothing to lay out, just a sentence.")
        val result = stream.finish()
        val laid = assertIs<ValidatedAnswer.Laid>(result)
        assertEquals(listOf<AnswerBlock>(AnswerBlock.Text("Nothing to lay out, just a sentence.")), laid.blocks)
    }
}
