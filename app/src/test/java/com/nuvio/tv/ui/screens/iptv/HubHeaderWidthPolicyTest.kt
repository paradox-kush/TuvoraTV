package com.nuvio.tv.ui.screens.iptv

import org.junit.Assert.assertEquals
import org.junit.Test

/** F2 — the Live TV header gives the playlist chip its width first (JUnit: message, expected, actual). */
class HubHeaderWidthPolicyTest {

    /** The F2 screen: 4 utility chips + "Playlist 1" with ~60 px too few. The playlist chip used to read "Play…". */
    @Test
    fun playlistChipKeepsItsWidthWhenTheHeaderIsShort() {
        val widths = HubHeaderWidthPolicy.allot(
            natural = listOf(150, 230, 170, 200, 180), available = 940, gap = 10, switcherCap = 400,
        )
        assertEquals("playlist chip is whole", 180, widths.last())
        assertEquals("the shortfall lands on the chip before it", listOf(150, 230, 170, 170), widths.dropLast(1))
    }

    @Test
    fun everyChipGetsWhatItAsksWhenThereIsRoom() {
        assertEquals(
            "all natural widths",
            listOf(150, 230, 170, 200, 180),
            HubHeaderWidthPolicy.allot(listOf(150, 230, 170, 200, 180), available = 2000, gap = 10, switcherCap = 400),
        )
    }

    @Test
    fun aLongPlaylistNameIsCappedNotAllowedToCrowdOutTheOthers() {
        val widths = HubHeaderWidthPolicy.allot(listOf(150, 230, 900), available = 1000, gap = 10, switcherCap = 400)
        assertEquals("capped", 400, widths.last())
        assertEquals("others whole", listOf(150, 230), widths.dropLast(1))
    }

    @Test
    fun noRoomAtAllNeverGoesNegative() {
        assertEquals("all zero", listOf(0, 0), HubHeaderWidthPolicy.allot(listOf(100, 100), available = 0, gap = 10, switcherCap = 400))
    }
}
