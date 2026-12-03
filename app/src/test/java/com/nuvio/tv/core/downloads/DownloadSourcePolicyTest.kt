package com.nuvio.tv.core.downloads

import com.nuvio.tv.core.downloads.api.DownloadEnqueueResult
import com.nuvio.tv.core.downloads.api.DownloadLinkKind
import com.nuvio.tv.core.downloads.api.DownloadSourcePolicy as P
import com.nuvio.tv.core.downloads.api.DownloadSourcePolicy.Decision
import com.nuvio.tv.core.downloads.api.DownloadSourcePolicy.Facts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadSourcePolicyTest {
    @Test
    fun `stalker accounts are single-use sources and others are not`() {
        assertTrue("stalker", P.isSingleUseSourceType("stalker"))
        assertFalse("xtream", P.isSingleUseSourceType("xtream"))
        assertFalse("no account", P.isSingleUseSourceType(null))
    }

    @Test
    fun `the stalker value matches the iptv account constant`() {
        // Test-side only: production downloads code never names the fork's account type.
        assertEquals("pinned", com.nuvio.tv.core.iptv.XtreamAccount.SOURCE_STALKER, P.STALKER_SOURCE_TYPE)
    }


    private fun reject(f: Facts) = (P.decide(f) as? Decision.Reject)?.result
    private fun accept(f: Facts) = P.decide(f) as? Decision.Accept

    @Test
    fun `a plain http file is accepted as a stable link`() {
        assertEquals("plain mp4", Decision.Accept(DownloadLinkKind.STABLE, null), P.decide(Facts("https://cdn.example/movie.mkv")))
    }

    @Test
    fun `no link is MISSING_URL like Mobile`() {
        assertEquals("null url", DownloadEnqueueResult.MISSING_URL, reject(Facts(null)))
        assertEquals("blank url", DownloadEnqueueResult.MISSING_URL, reject(Facts("  ")))
    }

    @Test
    fun `playlists, manifests, magnets and torrents are unsupported`() {
        listOf(
            "https://x/a.m3u8", "https://x/a.m3u8?token=1", "https://x/manifest.mpd", "magnet:?xt=urn:btih:abc",
            "https://x/file.torrent", "ftp://x/a.mp4", "https://x/list.m3u",
        ).forEach { assertEquals(it, DownloadEnqueueResult.UNSUPPORTED_FORMAT, reject(Facts(it))) }
    }

    @Test
    fun `a query string that merely mentions m3u8 is still a file`() {
        assertTrue("query mention", P.isSupportedUrl("https://x/movie.mp4?src=a.m3u8"))
    }

    @Test
    fun `usenet, torrent-only, external and youtube streams are unsupported`() {
        assertEquals("usenet", DownloadEnqueueResult.UNSUPPORTED_FORMAT, reject(Facts("https://x/a.mp4", isUsenet = true)))
        assertEquals("torrent", DownloadEnqueueResult.UNSUPPORTED_FORMAT, reject(Facts(null, isTorrentOnly = true)))
        assertEquals("external", DownloadEnqueueResult.UNSUPPORTED_FORMAT, reject(Facts("https://x", isExternal = true)))
        assertEquals("youtube", DownloadEnqueueResult.UNSUPPORTED_FORMAT, reject(Facts(null, isYouTubeOnly = true)))
    }

    @Test
    fun `a deferred stalker edition is single-use and minted fresh each attempt`() {
        val d = accept(Facts("stalker-deferred:acc|movie|1|Film", isDeferred = true))
        assertEquals("kind", DownloadLinkKind.SINGLE_USE, d?.linkKind)
        assertEquals("renew url", "stalker-deferred:acc|movie|1|Film", d?.renewUrl)
    }

    @Test
    fun `a minted single-use link cannot be renewed`() {
        val d = accept(Facts("http://portal/play/movie.php?play_token=abc", singleUseProvider = true))
        assertEquals("kind", DownloadLinkKind.SINGLE_USE, d?.linkKind)
        assertEquals("no renew", null, d?.renewUrl)
    }

    @Test
    fun `a debrid-resolved link expires`() {
        assertEquals("debrid", DownloadLinkKind.EXPIRING, accept(Facts("https://rd.example/d/abc/file.mkv", debridResolved = true))?.linkKind)
    }

    @Test
    fun `non-http schemes are refused`() {
        assertFalse("file scheme", P.isSupportedUrl("file:///sdcard/a.mp4"))
    }
}
