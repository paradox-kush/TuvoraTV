package com.nuvio.tv.core.diagnostics

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sentry TUVORA-ANDROID-TV-2F / TV-R: `otherThread.stackTrace` makes ART suspend that thread, and ART
 * aborts the whole process when the thread does not stop in time ("Thread suspension timed out"). A stuck
 * main thread is exactly the one that does not. Nothing in the app may read another thread's stack.
 */
class NoForeignThreadStackTest {
    private val foreignStack = Regex("""[tT]hread(\(\))?\s*[?!]*\.\s*(stackTrace\b|getStackTrace\()|getAllStackTraces|allStackTraces""")
    private val ownStack = Regex("""currentThread\(\)\s*\.\s*(stackTrace\b|getStackTrace\()""")

    @Test
    fun noSourceReadsAnotherThreadsStack() {
        val root = generateSequence(File(System.getProperty("user.dir")!!).absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").exists() }
        val sources = listOf("app/src/main", "composeApp/src/androidMain", "composeApp/src/commonMain")
            .map { File(root, it) }.filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.extension == "kt" || it.extension == "java" }.toList() }
        assertTrue(sources.size > 100)
        val offenders = sources.flatMap { file ->
            file.readLines().withIndex()
                .filter { (_, line) ->
                    val code = line.trimStart()
                    !code.startsWith("*") && !code.startsWith("//") && foreignStack.containsMatchIn(ownStack.replace(code, ""))
                }
                .map { (index, _) -> "${file.name}:${index + 1}" }
        }
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun theRuleSeesTheShapesThatCrash() {
        assertTrue(foreignStack.containsMatchIn("Looper.getMainLooper().thread.stackTrace"))
        assertTrue(foreignStack.containsMatchIn("mainThread.getStackTrace()"))
        assertTrue(foreignStack.containsMatchIn("Thread.getAllStackTraces()"))
        assertFalse(foreignStack.containsMatchIn(ownStack.replace("Thread.currentThread().stackTrace", "")))
        assertFalse(foreignStack.containsMatchIn("error.stackTrace"))
        assertNull(foreignStack.find("throwable.stackTraceToString()"))
        assertNotNull(foreignStack.find("thread?.stackTrace"))
    }
}
