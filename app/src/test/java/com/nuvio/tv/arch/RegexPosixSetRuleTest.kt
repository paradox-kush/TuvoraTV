package com.nuvio.tv.arch

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android compiles `Regex` with ICU, which reads a character class opened with `[:` up to the next `:]` as a
 * POSIX class name (`[:alpha:]`). A pattern such as `[:\-]…[-|:]` is then an unknown class: the JVM and
 * Kotlin/Native accept it, Android throws PatternSyntaxException ("Incorrect Unicode property"), and a
 * `private val` regex takes its whole object down with ExceptionInInitializerError. That crashed Recordings
 * in Mobile 1.29.0 (TV shares the pattern). JVM tests cannot see it, so this rule reads the source: no regex may open a class with
 * `[:` when a `:]` follows it. Write the colon last instead (`[\-:]`).
 */
class RegexPosixSetRuleTest {
    @Test
    fun `no regex opens a character class with a colon that a later colon-bracket closes`() {
        val roots = listOf("src/main/java").map(::File).filter { it.isDirectory }
        assertTrue("source roots not found from ${File(".").absolutePath}", roots.isNotEmpty())
        val offenders = roots.flatMap { root ->
            root.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
                file.readLines().mapIndexedNotNull { i, line ->
                    if (RegexPosixSetRule.trips(line)) "${file.path}:${i + 1}: ${line.trim()}" else null
                }
            }
        }
        assertEquals("ICU reads these as POSIX class names and throws on Android", emptyList<String>(), offenders)
    }

    @Test
    fun `the rule flags the shipped pattern and passes the fixed and harmless ones`() {
        assertTrue(RegexPosixSetRule.trips("""Regex(""${'"'}^\s*new\s*[:\-]|\s[-|:]\s*new""${'"'})"""))
        assertTrue(!RegexPosixSetRule.trips("""Regex(""${'"'}^\s*new\s*[\-:]|\s[-|:]\s*new""${'"'})"""))
        assertTrue("no closing :] after it", !RegexPosixSetRule.trips("""Regex("(?:[:\\-][0-9A-Fa-f]{2}){5}")"""))
        assertTrue("a real POSIX class", !RegexPosixSetRule.trips("""Regex("[[:alpha:]]+")"""))
        assertTrue("an escaped bracket opens no class", !RegexPosixSetRule.trips("""Regex("\\[::1]")"""))
        assertTrue("not a regex line", !RegexPosixSetRule.trips("""val x = "[:a] and [b:]""""))
    }
}

internal object RegexPosixSetRule {
    private val REGEX_LINE = Regex("""Regex\(|\.toRegex\(|Pattern\.compile\(""")
    private val POSIX_NAME = Regex("""[a-zA-Z]+:]""")

    /** True when [line] builds a regex in which an unescaped `[:` is followed later by `:]` and is no POSIX class. */
    fun trips(line: String): Boolean {
        if (!REGEX_LINE.containsMatchIn(line)) return false
        var i = 0
        while (true) {
            val at = line.indexOf("[:", i)
            if (at < 0) return false
            val escaped = at > 0 && line[at - 1] == '\\'
            val posixClass = POSIX_NAME.find(line, at + 2)?.range?.first == at + 2
            if (!escaped && !posixClass && line.indexOf(":]", at + 2) >= 0) return true
            i = at + 2
        }
    }
}
