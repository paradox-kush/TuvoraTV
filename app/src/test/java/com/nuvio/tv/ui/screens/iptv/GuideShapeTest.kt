package com.nuvio.tv.ui.screens.iptv

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.30.0 crashed on opening the IPTV hub (java.lang.VerifyError thrown from LiveGuide, on Fire TV and a Google TV box)
 * after the guide, already one ~2,000-line Composable compiled to ~16,600 dex code units and ~280 registers, grew by
 * a few lines. 1.29.1, a few lines smaller, did not crash. The guide is therefore split across composables
 * (XtreamLiveGuideDialogs.kt, XtreamLiveGuideNotices.kt); this keeps [LiveGuide] from growing back into one function.
 * When it nears the limit, move another self-contained section out instead of raising the number.
 */
class GuideShapeTest {
    private val source = listOf(
        "src/main/java/com/nuvio/tv/ui/screens/iptv/XtreamLiveGuideScreen.kt",
        "app/src/main/java/com/nuvio/tv/ui/screens/iptv/XtreamLiveGuideScreen.kt",
    ).map(::File).first { it.exists() }

    @Test fun `LiveGuide stays well under the size that crashed 1_30_0`() {
        val lines = source.readLines()
        val start = lines.indexOfFirst { it.startsWith("fun LiveGuide(") }
        assertTrue("fun LiveGuide( not found; update this test with the rename", start >= 0)
        val end = lines.drop(start + 1).indexOfFirst { it == "}" }
        assertTrue("end of LiveGuide not found", end >= 0)
        val size = end + 2
        assertTrue(
            "LiveGuide is $size lines (limit $MAX_LIVE_GUIDE_LINES). 1.30.0 shipped it at ~2,000 lines and the IPTV hub " +
                "crashed with a VerifyError on some devices. Move a self-contained section into its own composable.",
            size <= MAX_LIVE_GUIDE_LINES,
        )
    }

    @Test fun `the sections moved out of LiveGuide stay out`() {
        val text = source.readText()
        assertTrue("the dialogs belong in GuideDialogs", !text.contains("GuideStartOverSheet(") && text.contains("GuideDialogs("))
        assertTrue("the notices belong in GuideNotices", !text.contains("NuvioUndoToast(") && text.contains("GuideNotices("))
    }

    private companion object {
        const val MAX_LIVE_GUIDE_LINES = 1700
    }
}
