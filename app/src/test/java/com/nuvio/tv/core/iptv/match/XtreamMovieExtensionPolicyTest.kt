package com.nuvio.tv.core.iptv.match

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The container extension a movie URL is built with (2026-12-19 device pass: synced match played 202.mp4 → 404). */
class XtreamMovieExtensionPolicyTest {

    @Test
    fun `a synced match with no extension takes the panel's container extension`() = runTest {
        val asked = mutableListOf<Int>()
        val exts = XtreamMovieExtensionPolicy.extensions(listOf(202 to null)) { sid -> asked += sid; "mkv" }
        assertEquals("the panel's mkv, not the mp4 guess", listOf("mkv"), exts)
        assertEquals("one get_vod_info for the one unknown sid", listOf(202), asked)
    }

    @Test
    fun `a blank catalog extension is asked of the panel too`() = runTest {
        val exts = XtreamMovieExtensionPolicy.extensions(listOf(9 to "  ")) { "mkv" }
        assertEquals("blank is unknown, not an extension", listOf("mkv"), exts)
    }

    @Test
    fun `a known catalog extension is used without asking the panel`() = runTest {
        var calls = 0
        val exts = XtreamMovieExtensionPolicy.extensions(listOf(1 to "mkv", 2 to "avi")) { calls++; "mp4" }
        assertEquals("catalog extensions kept", listOf("mkv", "avi"), exts)
        assertEquals("no lookup when every extension is known", 0, calls)
    }

    @Test
    fun `a lookup that fails or says nothing falls back to mp4`() = runTest {
        val exts = XtreamMovieExtensionPolicy.extensions(listOf(1 to null, 2 to "")) { sid ->
            if (sid == 1) null else error("panel down")
        }
        assertEquals("fallback keeps the old behaviour, never drops the source", listOf("mp4", "mp4"), exts)
    }

    @Test
    fun `a lookup that never returns is cut off at the deadline`() = runTest {
        val exts = XtreamMovieExtensionPolicy.extensions(listOf(7 to null)) {
            delay(XtreamMovieExtensionPolicy.LOOKUP_TIMEOUT_MS * 10); "mkv"
        }
        assertEquals("deadline then fallback", listOf("mp4"), exts)
    }

    @Test
    fun `lookups are capped and each sid is asked once`() = runTest {
        val asked = mutableListOf<Int>()
        val items = listOf(1 to null, 1 to null, 2 to null, 3 to "mkv", 4 to null, 5 to null)
        val exts = XtreamMovieExtensionPolicy.extensions(items) { sid -> synchronized(asked) { asked += sid }; "mkv" }
        assertEquals("first MAX_LOOKUPS distinct unknown sids", listOf(1, 2, 4), asked.sorted())
        assertEquals("past the cap falls back", listOf("mkv", "mkv", "mkv", "mkv", "mkv", "mp4"), exts)
    }

    @Test
    fun `an extension that is not a short token is rejected`() {
        assertEquals("leading dot dropped", "mkv", XtreamMovieExtensionPolicy.usable(".mkv"))
        assertEquals("panel spelling kept", "MKV", XtreamMovieExtensionPolicy.usable(" MKV "))
        assertNull("blank", XtreamMovieExtensionPolicy.usable("  "))
        assertNull("path", XtreamMovieExtensionPolicy.usable("mkv/../x"))
        assertNull("query", XtreamMovieExtensionPolicy.usable("mkv?token=1"))
        assertNull("too long", XtreamMovieExtensionPolicy.usable("averyverylongext"))
        assertEquals("junk panel answer → fallback", "mp4", XtreamMovieExtensionPolicy.choose(null, "mkv?x"))
    }
}
