package com.nuvio.tv.core.downloads

import com.nuvio.tv.core.downloads.api.DownloadFailure as F
import com.nuvio.tv.core.downloads.api.DownloadLinkKind
import com.nuvio.tv.core.downloads.api.DownloadLinkKind.EXPIRING
import com.nuvio.tv.core.downloads.api.DownloadLinkKind.SINGLE_USE
import com.nuvio.tv.core.downloads.api.DownloadLinkKind.STABLE
import com.nuvio.tv.core.downloads.api.DownloadPayloadPolicy.Kind
import com.nuvio.tv.core.downloads.api.DownloadProblem
import com.nuvio.tv.core.downloads.api.DownloadRetryPolicy as P
import com.nuvio.tv.core.downloads.api.DownloadRetryPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadRetryPolicyTest {

    private fun fail(d: Decision): Decision.Fail {
        assertTrue("expected Fail but was $d", d is Decision.Fail)
        return d as Decision.Fail
    }

    private fun decide(f: F, kind: DownloadLinkKind = STABLE, canRenew: Boolean = false, retries: Int = 0) = P.decide(f, kind, canRenew, retries)

    @Test
    fun `transient server errors retry until the fourth attempt, like Mobile`() {
        listOf(408, 429, 500, 503).forEach { code ->
            assertTrue("$code retries", decide(F.Http(code)) is Decision.Retry)
            assertEquals("$code gives up", DownloadProblem.NETWORK, fail(decide(F.Http(code), retries = P.MAX_RETRIES)).problem)
        }
    }

    @Test
    fun `io errors retry on a stable link`() {
        assertTrue("io", decide(F.Io(timedOut = false)) is Decision.Retry)
        assertTrue("short read", decide(F.ShortRead) is Decision.Retry)
        val last = fail(decide(F.Io(timedOut = true), retries = P.MAX_RETRIES))
        assertEquals("problem", DownloadProblem.NETWORK, last.problem)
        assertEquals("partial kept for a later resume", true, last.keepPartial)
    }

    @Test
    fun `offline waits for the network and does not use an attempt`() {
        assertEquals("offline", Decision.WaitForNetwork, decide(F.Offline, retries = P.MAX_RETRIES))
    }

    @Test
    fun `a spent single-use link fails with its reason instead of re-requesting`() {
        val io = fail(decide(F.Io(false), kind = SINGLE_USE))
        assertEquals("io on spent token", DownloadProblem.SINGLE_USE_LINK, io.problem)
        assertEquals("no partial of a dead stream kept", false, io.keepPartial)
        assertEquals("403", DownloadProblem.SINGLE_USE_LINK, fail(decide(F.Http(403), kind = SINGLE_USE)).problem)
        assertEquals("error page", DownloadProblem.SINGLE_USE_LINK, fail(decide(F.NotMedia(Kind.PAGE), kind = SINGLE_USE)).problem)
    }

    @Test
    fun `a renewable single-use link is minted again and retried`() {
        assertTrue("io", decide(F.Io(false), kind = SINGLE_USE, canRenew = true) is Decision.Retry)
        assertTrue("403", decide(F.Http(403), kind = SINGLE_USE, canRenew = true) is Decision.Retry)
        assertEquals(
            "out of retries", DownloadProblem.SINGLE_USE_LINK,
            fail(decide(F.Http(403), kind = SINGLE_USE, canRenew = true, retries = P.MAX_RETRIES)).problem,
        )
    }

    @Test
    fun `an expired debrid link says so`() {
        listOf(401, 403, 404, 410).forEach {
            assertEquals("$it", DownloadProblem.LINK_EXPIRED, fail(decide(F.Http(it), kind = EXPIRING)).problem)
        }
        assertEquals("page", DownloadProblem.LINK_EXPIRED, fail(decide(F.NotMedia(Kind.PAGE), kind = EXPIRING)).problem)
    }

    @Test
    fun `a stable link refused is the provider refusing`() {
        assertEquals("403", DownloadProblem.PROVIDER_REFUSED, fail(decide(F.Http(403))).problem)
        assertEquals("400", DownloadProblem.PROVIDER_REFUSED, fail(decide(F.Http(400))).problem)
        assertEquals("page", DownloadProblem.NOT_A_VIDEO, fail(decide(F.NotMedia(Kind.PAGE))).problem)
    }

    @Test
    fun `a playlist is unsupported and never kept`() {
        val d = fail(decide(F.NotMedia(Kind.HLS_PLAYLIST), canRenew = true))
        assertEquals("problem", DownloadProblem.UNSUPPORTED_FORMAT, d.problem)
        assertEquals("partial", false, d.keepPartial)
        assertEquals("dash", DownloadProblem.UNSUPPORTED_FORMAT, fail(decide(F.NotMedia(Kind.DASH_MANIFEST))).problem)
    }

    @Test
    fun `no space carries the numbers and keeps the partial`() {
        val d = fail(decide(F.NoSpace(needBytes = 4_000L, freeBytes = 100L)))
        assertEquals("problem", DownloadProblem.NO_SPACE, d.problem)
        assertEquals("need", 4_000L, d.needBytes)
        assertEquals("free", 100L, d.freeBytes)
        assertEquals("partial", true, d.keepPartial)
    }

    @Test
    fun `a missing drive fails without retrying`() {
        assertEquals("drive", DownloadProblem.DRIVE_MISSING, fail(decide(F.DriveMissing)).problem)
    }

    @Test
    fun `a failed mint retries then says the provider refused`() {
        assertTrue("retry", decide(F.MintFailed, kind = SINGLE_USE, canRenew = true) is Decision.Retry)
        assertEquals("gives up", DownloadProblem.PROVIDER_REFUSED, fail(decide(F.MintFailed, retries = P.MAX_RETRIES)).problem)
    }

    @Test
    fun `back-off grows and is capped`() {
        assertEquals("first", 10_000L, P.backoffMs(0))
        assertEquals("second", 30_000L, P.backoffMs(1))
        assertEquals("cap", P.MAX_DELAY_MS, P.backoffMs(9))
    }
}
