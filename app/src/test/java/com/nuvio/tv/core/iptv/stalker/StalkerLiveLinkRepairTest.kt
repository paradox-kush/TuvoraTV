package com.nuvio.tv.core.iptv.stalker

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Field report (Desktop 1.23.3, every live channel HTTP 405 at open, stream on the portal host): an Xtream-Codes-style
 * panel's create_link mints `/play/live.php?...&stream=&...` - a play token with NO stream id - and the panel refuses
 * that URL. The channel's own cmd names the stream; the link is repaired from it (StreamVault's repairCreateLinkUrl).
 * Twin of the KMP repos' StalkerLiveLinkRepairTest (JUnit: message, expected, actual).
 */
class StalkerLiveLinkRepairTest {

    private val cmd = "ffmpeg http://localhost/ch/61523_"

    @Test
    fun `an empty stream id is filled in from the channel cmd`() {
        assertEquals(
            "empty stream",
            "http://panel.test:8080/play/live.php?mac=00:1A:79:BA:73:FA&stream=61523&extension=ts&play_token=abc123",
            StalkerLiveLinkRepair.repair(
                "http://panel.test:8080/play/live.php?mac=00:1A:79:BA:73:FA&stream=&extension=ts&play_token=abc123", cmd,
            ),
        )
    }

    @Test
    fun `a zero or null stream id is filled in too`() {
        assertEquals(
            "zero",
            "http://panel.test/play/live.php?mac=m&stream=61523&play_token=t",
            StalkerLiveLinkRepair.repair("http://panel.test/play/live.php?mac=m&stream=0&play_token=t", cmd),
        )
        assertEquals(
            "null",
            "http://panel.test/play/live.php?mac=m&stream=61523&play_token=t",
            StalkerLiveLinkRepair.repair("http://panel.test/play/live.php?mac=m&stream=null&play_token=t", cmd),
        )
    }

    @Test
    fun `a missing stream parameter is added`() {
        assertEquals(
            "missing",
            "http://panel.test/play/live.php?mac=m&extension=ts&play_token=t&stream=61523",
            StalkerLiveLinkRepair.repair("http://panel.test/play/live.php?mac=m&extension=ts&play_token=t", cmd),
        )
    }

    @Test
    fun `the id is read from a stream parameter in the cmd`() {
        assertEquals(
            "cmd stream param",
            "http://panel.test/play/live.php?mac=m&stream=777&play_token=t",
            StalkerLiveLinkRepair.repair(
                "http://panel.test/play/live.php?mac=m&stream=&play_token=t",
                "ffmpeg http://panel.test/play/live.php?mac=m&stream=777&extension=ts",
            ),
        )
    }

    @Test
    fun `a link that names its stream is left exactly as minted`() {
        val good = "http://panel.test/play/live.php?mac=m&stream=390414&extension=ts&play_token=t"
        assertEquals("good link", good, StalkerLiveLinkRepair.repair(good, cmd))
    }

    @Test
    fun `other link shapes are left exactly as minted`() {
        val ministra = "http://portal.test/ch/a1b2c3"
        assertEquals("stock Ministra temporary link", ministra, StalkerLiveLinkRepair.repair(ministra, cmd))
        val hls = "http://cdn.test/live/u/p/61523.m3u8?stream="
        assertEquals("not a play/live.php link", hls, StalkerLiveLinkRepair.repair(hls, cmd))
    }

    @Test
    fun `a cmd that names no stream leaves the link unchanged`() {
        val broken = "http://panel.test/play/live.php?mac=m&stream=&play_token=t"
        assertEquals("no id", broken, StalkerLiveLinkRepair.repair(broken, "ffmpeg http://localhost/ch/"))
        assertEquals("not a channel cmd", broken, StalkerLiveLinkRepair.repair(broken, "auto /media/12.mpg"))
    }
}
