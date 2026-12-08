package com.nuvio.tv.core.assistant.internal.genui

import com.nuvio.tv.core.assistant.api.GenNode

/**
 * A minimal OpenUI Lang parser for the Tuvora profile (PATTERN §3.3, D29). Pure, no I/O, the same code on every
 * runner (no regex lookbehind, no platform APIs).
 *
 * What it reads: one statement per line, `name = Expression`, where an expression is a string, number, boolean or
 * null literal, an array, an object, a reference to another statement, or a call `Component(arg, …)` with arguments
 * by position. A statement may run over several lines while a bracket or string is open. Names may be used before
 * they are defined. Rendering starts at `root`.
 *
 * What it never runs: `$state`, `@builtins`, `Query` / `Mutation` / `Action`, operators, ternaries and member
 * access are parsed far enough to be recognised and come out as [GenNode.Unsupported] — so they cost the one block
 * that holds them, never the whole answer (the validator drops it with `UNSUPPORTED_FEATURE`). A statement that does
 * not parse at all is [GenNode.Unsupported] (`"syntax"`). Everything that is not a statement is prose (the
 * validator's fallback); code fences are dropped.
 *
 * This is the minimal parser lane C2 needed; the full 1.1 grammar and the vendored upstream fixtures (D30) are
 * still to come.
 */
object OpenUiParser {
    /** Calls that exist in OpenUI 1.x but are outside the Tuvora profile. */
    private val UNSUPPORTED_CALLS = mapOf("Query" to "query", "Mutation" to "mutation", "Action" to "action")

    data class Program(
        /** Statement values by name, references NOT yet resolved. */
        val statements: Map<String, Expr>,
        /** Statement names in the order they were written. */
        val order: List<String>,
        val prose: String,
    )

    /** The unresolved expression tree. */
    sealed interface Expr {
        data class Lit(val node: GenNode) : Expr
        data class Arr(val items: List<Expr>) : Expr
        data class Obj(val fields: List<Pair<String, Expr>>) : Expr
        data class Call(val name: String, val args: List<Expr>) : Expr
        data class Ref(val name: String) : Expr
        data class Bad(val feature: String) : Expr
    }

    /**
     * Parses [text]. With [completeOnly] (streaming), a statement counts only once it is closed and a newline follows
     * it, so a half-written last line is never parsed as if it were whole.
     */
    fun parse(text: String, completeOnly: Boolean = false): Program {
        val statements = LinkedHashMap<String, Expr>()
        val order = mutableListOf<String>()
        val prose = StringBuilder()
        val lines = text.replace("\r\n", "\n").split('\n')
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val head = statementHead(line)
            if (head == null) {
                val t = line.trim()
                if (t.isNotEmpty() && !t.startsWith("```") && !(completeOnly && i == lines.lastIndex)) {
                    if (prose.isNotEmpty()) prose.append(' ')
                    prose.append(t)
                }
                i++
                continue
            }
            // Gather lines until brackets balance and no string is open.
            val body = StringBuilder(line.substring(head.second))
            var end = i
            while (!balanced(body) && end + 1 < lines.size) {
                end++
                body.append('\n').append(lines[end])
            }
            val closed = balanced(body)
            val followedByNewline = end < lines.lastIndex
            if (completeOnly && (!closed || !followedByNewline)) break
            if (head.first !in statements) order += head.first
            statements[head.first] = if (closed) expression(body.toString()) else Expr.Bad("syntax")
            i = end + 1
        }
        return Program(statements, order, prose.toString())
    }

    /** The root node, references resolved (an undefined name or a cycle is [GenNode.Unsupported]). Null: no root. */
    fun root(program: Program): GenNode? {
        val rootExpr = rootExpr(program) ?: return null
        return resolve(rootExpr, program, emptySet(), pendingIsError = true) ?: GenNode.Unsupported("undefined_reference")
    }

    internal fun rootExpr(program: Program): Expr? =
        program.statements["root"]
            ?: program.order.lastOrNull { (program.statements[it] as? Expr.Call)?.name == "Answer" }?.let { program.statements[it] }

    /**
     * Resolves [expr]. Returns null when it depends on a name not defined yet and [pendingIsError] is false (the
     * streaming case: wait for more text).
     */
    internal fun resolve(expr: Expr, program: Program, visiting: Set<String>, pendingIsError: Boolean): GenNode? = when (expr) {
        is Expr.Lit -> expr.node
        is Expr.Bad -> GenNode.Unsupported(expr.feature)
        is Expr.Arr -> GenNode.Arr(expr.items.map { resolve(it, program, visiting, pendingIsError) ?: return null })
        is Expr.Obj -> GenNode.Obj(expr.fields.associate { (k, v) -> k to (resolve(v, program, visiting, pendingIsError) ?: return null) })
        is Expr.Call -> {
            val unsupported = UNSUPPORTED_CALLS[expr.name]
            if (unsupported != null) GenNode.Unsupported(unsupported)
            else GenNode.Call(expr.name, expr.args.map { resolve(it, program, visiting, pendingIsError) ?: return null })
        }
        is Expr.Ref -> when {
            expr.name in visiting -> GenNode.Unsupported("cycle")
            else -> {
                val target = program.statements[expr.name]
                when {
                    target != null -> resolve(target, program, visiting + expr.name, pendingIsError)
                    pendingIsError -> GenNode.Unsupported("undefined_reference")
                    else -> null
                }
            }
        }
    }

    // ------------------------------------------------------------------ lines

    /** `name =` at the start of a line (not `==`): the name and where the expression starts. */
    private fun statementHead(line: String): Pair<String, Int>? {
        var p = 0
        while (p < line.length && line[p] == ' ' || p < line.length && line[p] == '\t') p++
        val start = p
        if (p >= line.length || !(line[p].isLetter() || line[p] == '_')) return null
        while (p < line.length && (line[p].isLetterOrDigit() || line[p] == '_')) p++
        val name = line.substring(start, p)
        while (p < line.length && line[p] == ' ') p++
        if (p >= line.length || line[p] != '=') return null
        if (p + 1 < line.length && line[p + 1] == '=') return null
        return name to (p + 1)
    }

    private fun balanced(text: CharSequence): Boolean {
        var depth = 0
        var quote: Char? = null
        var escaped = false
        for (c in text) {
            if (quote != null) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == quote -> quote = null
                }
                continue
            }
            when (c) {
                '"', '\'' -> quote = c
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
            }
        }
        return quote == null && depth <= 0
    }

    // ------------------------------------------------------------------ expressions

    private fun expression(source: String): Expr = try {
        val cursor = Cursor(source)
        val expr = cursor.expression()
        cursor.skipSpace()
        if (!cursor.atEnd()) Expr.Bad("syntax") else expr
    } catch (_: ParseError) {
        Expr.Bad("syntax")
    }

    private class ParseError : Exception()

    private class Cursor(val s: String) {
        var p = 0

        fun atEnd() = p >= s.length

        fun skipSpace() {
            while (p < s.length) {
                val c = s[p]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') p++
                else if (c == '/' && p + 1 < s.length && s[p + 1] == '/') { while (p < s.length && s[p] != '\n') p++ }
                else break
            }
        }

        fun peek(): Char? { skipSpace(); return s.getOrNull(p) }

        fun expect(c: Char) { if (peek() != c) throw ParseError(); p++ }

        /** A primary, then anything trailing that the profile does not run (operator, ternary, member access). */
        fun expression(): Expr {
            val primary = primary()
            val next = peek() ?: return primary
            val trailing = when {
                next == '.' && s.getOrNull(p + 1)?.isLetter() == true -> "member_access"
                next == '?' -> "ternary"
                next in "+-*/%<>!&|" || (next == '=' && s.getOrNull(p + 1) == '=') -> "operator"
                else -> null
            } ?: return primary
            // Consume the rest of this expression so the surrounding list or call still parses.
            skipExpressionTail()
            return Expr.Bad(trailing)
        }

        private fun skipExpressionTail() {
            var depth = 0
            var quote: Char? = null
            var escaped = false
            while (p < s.length) {
                val c = s[p]
                if (quote != null) {
                    when { escaped -> escaped = false; c == '\\' -> escaped = true; c == quote -> quote = null }
                    p++; continue
                }
                when (c) {
                    '"', '\'' -> quote = c
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> { if (depth == 0) return; depth-- }
                    ',' -> if (depth == 0) return
                }
                p++
            }
        }

        fun primary(): Expr {
            val c = peek() ?: throw ParseError()
            return when {
                c == '"' || c == '\'' -> Expr.Lit(GenNode.Str(string(c)))
                c == '[' -> array()
                c == '{' -> obj()
                c == '-' || c.isDigit() -> number()
                c == '$' -> { p++; identifier(); Expr.Bad("state") }
                c == '@' -> { p++; identifier(); if (peek() == '(') args(); Expr.Bad("builtin") }
                c == '!' -> { p++; primary(); Expr.Bad("operator") }
                c.isLetter() || c == '_' -> {
                    val name = identifier()
                    when {
                        peek() == '(' -> Expr.Call(name, args())
                        name == "true" -> Expr.Lit(GenNode.Bool(true))
                        name == "false" -> Expr.Lit(GenNode.Bool(false))
                        name == "null" -> Expr.Lit(GenNode.Null)
                        else -> Expr.Ref(name)
                    }
                }
                else -> throw ParseError()
            }
        }

        private fun identifier(): String {
            val start = p
            while (p < s.length && (s[p].isLetterOrDigit() || s[p] == '_')) p++
            if (p == start) throw ParseError()
            return s.substring(start, p)
        }

        private fun args(): List<Expr> = list('(', ')')

        private fun array(): Expr = Expr.Arr(list('[', ']'))

        private fun list(open: Char, close: Char): List<Expr> {
            expect(open)
            val items = mutableListOf<Expr>()
            if (peek() == close) { p++; return items }
            while (true) {
                items += expression()
                when (peek()) {
                    ',' -> { p++; if (peek() == close) { p++; return items } }
                    close -> { p++; return items }
                    else -> throw ParseError()
                }
            }
        }

        private fun obj(): Expr {
            expect('{')
            val fields = mutableListOf<Pair<String, Expr>>()
            if (peek() == '}') { p++; return Expr.Obj(fields) }
            while (true) {
                val key = when (val c = peek()) {
                    '"', '\'' -> string(c)
                    else -> if (c != null && (c.isLetter() || c == '_')) identifier() else throw ParseError()
                }
                expect(':')
                fields += key to expression()
                when (peek()) {
                    ',' -> { p++; if (peek() == '}') { p++; return Expr.Obj(fields) } }
                    '}' -> { p++; return Expr.Obj(fields) }
                    else -> throw ParseError()
                }
            }
        }

        private fun number(): Expr {
            skipSpace()
            val start = p
            if (s.getOrNull(p) == '-') p++
            while (p < s.length && (s[p].isDigit() || s[p] == '.' || s[p] == 'e' || s[p] == 'E' ||
                    ((s[p] == '+' || s[p] == '-') && (s[p - 1] == 'e' || s[p - 1] == 'E')))
            ) p++
            val value = s.substring(start, p).toDoubleOrNull() ?: throw ParseError()
            return Expr.Lit(GenNode.Num(value))
        }

        private fun string(quote: Char): String {
            skipSpace()
            p++ // opening quote
            val out = StringBuilder()
            while (p < s.length) {
                val c = s[p++]
                when {
                    c == quote -> return out.toString()
                    c == '\\' && p < s.length -> {
                        when (val e = s[p++]) {
                            'n' -> out.append('\n')
                            't' -> out.append('\t')
                            'r' -> out.append('\r')
                            'u' -> {
                                val hex = s.substring(p, minOf(p + 4, s.length))
                                out.append(hex.toIntOrNull(16)?.toChar() ?: throw ParseError())
                                p += 4
                            }
                            else -> out.append(e)
                        }
                    }
                    else -> out.append(c)
                }
            }
            throw ParseError()
        }
    }
}
