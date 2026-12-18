package com.nuvio.tv.core.iptv.stalker

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Streams the row array out of a Stalker list envelope — `{"js":{"data":[…]}}` (what
 * `get_all_channels` answers) or a bare `{"js":[…]}` — one element at a time, fed by whatever
 * chunks the transport hands over (boundaries can fall anywhere: mid-token, mid-string, mid-escape).
 * Twin of NuvioMobile/NuvioDesktop's StalkerJsArrayStreamParser (B76; kotlinx there, Gson here).
 *
 * Why (Sentry TUVORA-ANDROID-TV-1B/1C/1D/1E/16/F/15/D, Fire TV sticks with a 192 MB heap):
 * `get_all_channels` is the one Stalker call whose body scales with the lineup (13 MB for 11k
 * channels on a real portal). It used to go through [StalkerSession.request], which held the
 * response as bytes AND as one String AND built a full Gson tree over it (one LinkedTreeMap node,
 * key and JsonPrimitive per field of every channel) before the first row was mapped — several times
 * the body size, all live at once. On a 192 MB heap that parse ran the heap to zero free bytes,
 * every thread queued on the GC, and Main (composing the IPTV hub, or just idle) missed its input
 * deadline: the ANR. Here nothing is retained but the element being read and the caller's mapped
 * rows, so peak memory no longer scales with the raw body.
 *
 * Each element is still parsed with Gson, so per-field handling matches the old tree walk exactly.
 * Not thread-safe: one instance per response.
 */
internal class StalkerJsArrayStreamParser<T : Any>(private val map: (JsonObject) -> T?) {

    // Envelope scan (before the row array is found).
    private var located = false
    private var depth = 0
    private var inString = false
    private var escaped = false
    private val currentString = StringBuilder()
    private var lastString: String? = null
    private var key: String? = null

    // Row array (after its '[').
    private var closed = false
    private var elementDepth = 0
    private val element = StringBuilder()
    private val rows = ArrayList<T>()

    /** Elements seen so far (mapped or not) — progress, and what the tests use to prove streaming. */
    var elementCount = 0
        private set

    fun accept(chunk: String) {
        for (c in chunk) {
            if (closed) return
            if (located) arrayChar(c) else envelopeChar(c)
        }
    }

    private fun envelopeChar(c: Char) {
        if (inString) {
            when {
                escaped -> { escaped = false; if (currentString.length < MAX_KEY) currentString.append(c) }
                c == '\\' -> escaped = true
                c == '"' -> { inString = false; lastString = currentString.toString() }
                else -> if (currentString.length < MAX_KEY) currentString.append(c)
            }
            return
        }
        when (c) {
            '"' -> { inString = true; currentString.clear() }
            ':' -> key = lastString
            ',' -> key = null
            '{' -> { depth++; key = null }
            '[' -> {
                if ((depth == 1 && key == "js") || (depth == 2 && key == "data")) {
                    located = true
                } else {
                    depth++
                    key = null
                }
            }
            '}', ']' -> depth--
        }
    }

    private fun arrayChar(c: Char) {
        if (elementDepth == 0) {
            // Between elements. A non-object element (null, a number, a string) is skipped — but a
            // skipped string is still tracked, so a ']' inside it cannot close the array.
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                return
            }
            when (c) {
                '"' -> inString = true
                '{' -> { element.append(c); elementDepth = 1 }
                ']' -> closed = true
            }
            return
        }
        element.append(c)
        if (inString) {
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> inString = false
            }
            return
        }
        when (c) {
            '"' -> inString = true
            '{', '[' -> elementDepth++
            '}', ']' -> {
                elementDepth--
                if (elementDepth == 0) emitElement()
            }
        }
    }

    private fun emitElement() {
        val text = element.toString()
        element.setLength(0)
        elementCount++
        val obj = runCatching { JsonParser.parseString(text) as? JsonObject }.getOrNull() ?: return
        map(obj)?.let(rows::add)
    }

    /**
     * The mapped rows, or an empty list when the envelope carried no row array at all (`{"js":null}`,
     * an object without `data` — a portal that does not offer the call). A body that ended INSIDE the
     * array throws: a truncated lineup must never replace a complete stored one.
     */
    fun finish(): List<T> {
        if (!located) return emptyList()
        check(closed) { "Stalker list body ended inside the row array (${elementCount} rows read)" }
        return rows
    }

    private companion object {
        /** Keys of interest are "js" / "data"; long string VALUES need not be kept. */
        const val MAX_KEY = 16
    }
}
