package com.nuvio.tv.ui.screens.player

import androidx.media3.common.MediaLibraryInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/** Fails on Media3 bump so SubtitlePainter BiDi interaction (1.9.0+ BidiUtils.wrapText) is re-checked.
 * Fork: we ship 1.11.0; the composition is checked by [PlayerSubtitleRtlFixMedia3WrapTest]. */
class PlayerSubtitleRtlFixMediaVersionTest {

    @Test
    fun media3VersionIsReviewedForBidiBehaviour() {
        assertEquals(
            "Media3 version changed: re-verify SubtitlePainter / BidiUtils.wrapText interaction with PlayerSubtitleRtlFix.",
            "1.11.0",
            MediaLibraryInfo.VERSION
        )
    }
}
