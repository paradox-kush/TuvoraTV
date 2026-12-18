package com.nuvio.tv.core.iptv.stalker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Sentry TUVORA-ANDROID-TV-1B/1C/1D/1E/16/F/15/D: on Fire TV sticks (192 MB heap) every ANR had a
 * worker inside `StalkerSession.rawRequestAt -> JsonParser.parseString` building a Gson tree of the whole
 * `get_all_channels` body while the heap sat at 0 free bytes and Main waited on the GC. The lineup is now
 * split out of its envelope row by row (twin of NuvioMobile/NuvioDesktop's B76 parser).
 */
class StalkerJsArrayStreamParserTest {

    private fun ids(body: String, chunk: Int): List<String> {
        val p = StalkerJsArrayStreamParser { it.get("id")?.asString }
        body.chunked(chunk.coerceAtLeast(1)).forEach(p::accept)
        return p.finish()
    }

    private val envelope =
        """{"js":{"total_items":3,"max_page_items":14,"names":["a","b"],"meta":{"data":[9]},""" +
            """"data":[{"id":"1","name":"A [HD]","cmd":"ffmpeg http://x/ch/1"},""" +
            """{"id":"2","name":"q\"uote {x} ]","logo":"l.png","nested":{"a":[1,{"b":"}"}]}},{"id":"3","name":"C"}]}}"""

    @Test
    fun `rows under js data come out in order from any chunking`() {
        for (size in listOf(1, 2, 3, 7, 64, 10_000)) {
            assertEquals("chunk=$size", listOf("1", "2", "3"), ids(envelope, size))
        }
    }

    @Test
    fun `a bare js array works too`() {
        assertEquals(listOf("5", "6"), ids("""{"js":[{"id":"5"},{"id":"6"}]}""", 4))
    }

    @Test
    fun `an envelope without rows is empty not an error`() {
        assertEquals(emptyList<String>(), ids("""{"js":null}""", 3))
        assertEquals(emptyList<String>(), ids("""{"js":{"total_items":0}}""", 3))
        assertEquals(emptyList<String>(), ids("", 3))
        assertEquals(emptyList<String>(), ids("""{"js":{"data":[]}}""", 3))
    }

    @Test
    fun `a body cut inside the array throws`() {
        val p = StalkerJsArrayStreamParser { it }
        p.accept("""{"js":{"data":[{"id":"1"},{"id":""")
        try {
            p.finish()
            fail("a truncated lineup must not read as a short one")
        } catch (_: IllegalStateException) {
        }
    }

    @Test
    fun `nested data keys deeper in the envelope are not mistaken for the rows`() {
        assertEquals(listOf("real"), ids("""{"js":{"meta":{"data":[{"id":"x"}]},"data":[{"id":"real"}]}}""", 5))
    }

    @Test
    fun `rows are handed over while the body is still arriving`() {
        // The whole point: nothing body-sized is held. Half a lineup in -> its rows already mapped.
        val rows = (1..1000).joinToString(",") { """{"id":"$it","name":"Channel $it","cmd":"ffrt http://x/ch/$it"}""" }
        val body = """{"js":{"total_items":1000,"data":[$rows]}}"""
        val mapped = ArrayList<String>()
        val p = StalkerJsArrayStreamParser { o -> o.get("id").asString.also { mapped += it } }
        p.accept(body.substring(0, body.length / 2))
        assertTrue("rows mapped before the body ended: ${mapped.size}", mapped.size in 400..600)
        p.accept(body.substring(body.length / 2))
        assertEquals(1000, p.finish().size)
    }

    @Test
    fun `get_all_channels is never read through the materializing browse path`() {
        // Regression guard for the ANR cluster: on the old code StalkerClient fetched the lineup with
        // browse(acc, mapOf("type" to "itv", "action" to "get_all_channels")) -> StalkerSession.request ->
        // rawRequestAt, which reads the body into one String and JsonParser.parseString's it whole.
        val src = sourceOf("app/src/main/java/com/nuvio/tv/core/iptv/stalker/StalkerClient.kt")
        val materializing = Regex("""browse\(\s*acc\s*,\s*mapOf\([^)]*"get_all_channels"""")
        assertFalse("get_all_channels must not go through browse()/request()", materializing.containsMatchIn(src))
        assertTrue(
            "get_all_channels must be streamed through requestStreamOnce + StalkerJsArrayStreamParser",
            src.contains("StalkerJsArrayStreamParser") && Regex("""requestStreamOnce\(\s*params""").containsMatchIn(src),
        )
    }

    private fun sourceOf(path: String): String {
        val root = generateSequence(File(System.getProperty("user.dir")).canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory }
            ?: error("project root not found from ${System.getProperty("user.dir")}")
        return File(root, path).readText()
    }
}
