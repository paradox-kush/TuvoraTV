package com.nuvio.tv

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B318: sign-in copy named upstream's nuvio.tv instead of tuvora.co. No user-visible string may
 * name the upstream host, except the explicit allowlist.
 */
class NoUpstreamHostInStringsTest {
    // Keys that deliberately name upstream's hosted backend (custom-server dialog, inert in Tuvora).
    private val allowedKeys = setOf("custom_server_error_official_active", "custom_server_error_official_available")

    private fun resDir(): File {
        val cwd = File(System.getProperty("user.dir"))
        return listOf(File(cwd, "src/main/res"), File(cwd, "app/src/main/res")).firstOrNull { it.isDirectory }
            ?: error("res dir not found from ${cwd.absolutePath}")
    }

    @Test
    fun noStringMentionsNuvioTvHostOutsideAllowlist() {
        val entry = Regex("""<string\s+name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
        val files = resDir().walkTopDown().filter { it.isFile && it.extension == "xml" && it.parentFile.name.startsWith("values") }.toList()
        assertTrue("no string resource files found", files.isNotEmpty())
        val offenders = files.flatMap { file ->
            entry.findAll(file.readText()).mapNotNull { m ->
                val (key, value) = m.destructured
                if (key !in allowedKeys && value.contains("nuvio.tv", ignoreCase = true)) "${file.parentFile.name}/${file.name}:$key" else null
            }.toList()
        }
        assertEquals("strings still name nuvio.tv (use tuvora.co)", emptyList<String>(), offenders)
    }
}
