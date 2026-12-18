package com.nuvio.tv

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sync 21: upstream's merge brought Polish Usenet strings naming Nuvio, and ten more locales already carried
 * the same Usenet copy. A user-visible value may say "Nuvio" only under an attribution key (the same skip
 * list as `scripts/upstream-merge/strings_union.py`) or as a frozen legacy entry in
 * `branding/nuvio-string-baseline.txt`, which only shrinks.
 */
class NoNuvioBrandInStringsTest {

    private val attributionKeys = Regex(
        "licenses_attributions|p2p_consent|library_local_tab_title|nuvio_title|settings_licenses_attributions|about_made_with"
    )
    private val entry = Regex("""<(string|plurals|string-array)\s+name="([^"]+)"[^>]*>(.*?)</\1>""", RegexOption.DOT_MATCHES_ALL)

    private fun resDir(): File {
        val cwd = File(System.getProperty("user.dir"))
        return listOf(File(cwd, "src/main/res"), File(cwd, "app/src/main/res")).firstOrNull { it.isDirectory }
            ?: error("res dir not found from ${cwd.absolutePath}")
    }

    private fun leaks(): Set<String> {
        val files = resDir().listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("values") }
            .flatMap { dir -> dir.listFiles().orEmpty().filter { it.extension == "xml" } }
        assertTrue("no string resource files found", files.isNotEmpty())
        return files.flatMap { file ->
            entry.findAll(file.readText()).mapNotNull { m ->
                val key = m.groupValues[2]
                if (m.groupValues[3].contains("Nuvio") && !attributionKeys.containsMatchIn(key)) "${file.parentFile.name}:$key" else null
            }.toList()
        }.toSet()
    }

    private fun baseline(): Set<String> =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("branding/nuvio-string-baseline.txt")) { "baseline missing" }
            .bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSet()

    @Test
    fun `no new user-visible string names Nuvio`() {
        assertEquals("rebrand these values to Tuvora (attribution keys excepted)", emptyList<String>(), (leaks() - baseline()).sorted())
    }

    @Test
    fun `the legacy baseline only shrinks`() {
        assertEquals("these no longer leak: delete them from the baseline", emptyList<String>(), (baseline() - leaks()).sorted())
    }

    @Test
    fun `usenet copy is never grandfathered`() {
        assertEquals("usenet_* keys", emptyList<String>(), baseline().filter { it.substringAfter(':').startsWith("usenet_") })
    }
}
