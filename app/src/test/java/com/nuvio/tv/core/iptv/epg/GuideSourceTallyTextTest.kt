package com.nuvio.tv.core.iptv.epg

import com.nuvio.tv.core.iptv.EpgSourceLadder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * F2 — the guide-source line in plain words. Hand-port of NuvioMobile's commonTest
 * GuideSourceTallyTextTest (same words; JUnit puts the message FIRST, then expected, actual).
 */
class GuideSourceTallyTextTest {

    /** The F2 screen read "guide sources this session: none 12". */
    @Test
    fun onlyChannelsWithoutAGuideReadAsAPlainSentence() {
        assertEquals(
            "Channels you opened this session: 12 have no guide yet.",
            GuideSourceTallyText.line(EpgSourceLadder.Tally(manual = 0, provider = 0, mirror = 0, none = 12)),
        )
    }

    @Test
    fun storeAndProviderAreOneFigureAndEveryRungIsNamed() {
        assertEquals(
            "Channels you opened this session: 5 from your provider's guide · 2 from the backup guide" +
                " · 1 from a guide you picked · 1 has no guide yet · 3 couldn't be checked because the provider didn't answer.",
            GuideSourceTallyText.line(
                EpgSourceLadder.Tally(manual = 1, provider = 3, mirror = 2, none = 1, unavailable = 3, store = 2),
            ),
        )
    }

    @Test
    fun nothingOpenedSaysNothing() {
        assertNull(GuideSourceTallyText.line(EpgSourceLadder.Tally(manual = 0, provider = 0, mirror = 0, none = 0)))
    }
}
