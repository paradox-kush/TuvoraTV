package com.nuvio.tv.core.multiview

import com.nuvio.tv.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TileFailurePolicyTest {
    private fun c(s: TileSignal) = TileFailurePolicy.classify(s)

    @Test
    fun `provider refusal statuses map to ProviderRefused`() {
        listOf(401, 403, 429, 456, 458, 509).forEach {
            assertEquals("HTTP $it", TileFailure.ProviderRefused, c(TileSignal.Http(it)))
        }
    }

    @Test
    fun `other http statuses are a network problem not a refusal`() {
        listOf(400, 500, 502, 503).forEach {
            assertEquals("HTTP $it", TileFailure.Network, c(TileSignal.Http(it)))
        }
    }

    @Test
    fun `404 and 410 mean the stream is gone`() {
        listOf(404, 410).forEach {
            assertEquals("HTTP $it", TileFailure.StreamGone, c(TileSignal.Http(it)))
        }
    }

    @Test
    fun `a stream that is gone offers replace and remove and no retry`() {
        assertEquals(R.string.multiview_fail_gone_body, TileFailure.StreamGone.bodyRes)
        assertEquals(listOf(TileAction.REPLACE, TileAction.REMOVE), TileFailure.StreamGone.actions)
        assertFalse("no retry", TileAction.RETRY in TileFailure.StreamGone.actions)
    }

    @Test
    fun `insufficient resource and reclaimed codec codes mean decoders ran out`() {
        assertEquals(TileFailure.DecoderUnavailable, c(TileSignal.Codec(1100)))
        assertEquals(TileFailure.DecoderUnavailable, c(TileSignal.Codec(1101)))
        assertEquals(TileFailure.DecoderUnavailable, c(TileSignal.Codec(TileFailurePolicy.MEDIA3_DECODER_INIT_FAILED)))
        assertEquals(TileFailure.DecoderUnavailable, c(TileSignal.Codec(TileFailurePolicy.MEDIA3_FORMAT_EXCEEDS_CAPABILITIES)))
        assertEquals("unknown codec code", TileFailure.DecoderUnavailable, c(TileSignal.Codec(-1)))
    }

    @Test
    fun `unsupported format codes map to Unsupported`() {
        assertEquals(TileFailure.Unsupported, c(TileSignal.Codec(TileFailurePolicy.MEDIA3_FORMAT_UNSUPPORTED)))
        assertEquals(TileFailure.Unsupported, c(TileSignal.UnsupportedFormat))
    }

    @Test
    fun `stall and open timeout mean no data`() {
        assertEquals(TileFailure.NoData, c(TileSignal.Stall(20_000)))
        assertEquals(TileFailure.NoData, c(TileSignal.OpenTimeout(20_000)))
    }

    @Test
    fun `network signal maps to Network`() {
        assertEquals(TileFailure.Network, c(TileSignal.Network))
    }

    @Test
    fun `unknown signal is the generic failure with plain text and retry`() {
        assertEquals(TileFailure.Other, c(TileSignal.Unknown))
        assertEquals(R.string.multiview_fail_other_body, TileFailure.Other.bodyRes)
        assertEquals(
            listOf(TileAction.RETRY, TileAction.REPLACE, TileAction.OPEN_IN_PLAYER, TileAction.REMOVE),
            TileFailure.Other.actions,
        )
    }

    @Test
    fun `a channel missing from the playlist is its own failure with replace as the main action`() {
        assertEquals(TileFailure.ChannelUnavailable, c(TileSignal.ChannelUnavailable))
        assertEquals(R.string.multiview_fail_unavailable_body, TileFailure.ChannelUnavailable.bodyRes)
        assertEquals(R.string.multiview_fail_unavailable_title, TileFailure.ChannelUnavailable.titleRes)
        assertEquals(listOf(TileAction.REPLACE, TileAction.REMOVE), TileFailure.ChannelUnavailable.actions)
        assertEquals("main action", TileAction.REPLACE, TileFailure.ChannelUnavailable.primary)
        assertFalse("never retried on a timer", TileFailurePolicy.autoRetryAllowed(TileFailure.ChannelUnavailable))
        assertFalse("no backup channel", TileFailurePolicy.backupAllowed(TileFailure.ChannelUnavailable))
        assertFalse("not decoder evidence", TileFailurePolicy.countsTowardDecoderCeiling(TileFailure.ChannelUnavailable))
        TileFailure.entries.filter { it != TileFailure.ChannelUnavailable }
            .forEach { assertTrue("$it may have a backup", TileFailurePolicy.backupAllowed(it)) }
    }

    @Test
    fun `OK on a failed tile runs the main action for that failure`() {
        assertEquals(TileAction.RETRY, TileFailure.ProviderRefused.primary)
        assertEquals(TileAction.RETRY, TileFailure.NoData.primary)
        assertEquals(TileAction.RETRY, TileFailure.Network.primary)
        assertEquals(TileAction.RETRY, TileFailure.DecoderUnavailable.primary)
        assertEquals(TileAction.RETRY, TileFailure.Other.primary)
        assertEquals("the full player has one more engine", TileAction.OPEN_IN_PLAYER, TileFailure.Unsupported.primary)
        assertEquals(TileAction.REPLACE, TileFailure.StreamGone.primary)
    }

    @Test
    fun `retry only appears where the same link can work and removal is always last`() {
        listOf(TileFailure.StreamGone, TileFailure.ChannelUnavailable, TileFailure.Unsupported)
            .forEach { assertFalse("$it", TileAction.RETRY in it.actions) }
        listOf(TileFailure.StreamGone, TileFailure.ChannelUnavailable)
            .forEach { assertFalse("$it: the stream is not there, so the full player cannot help", TileAction.OPEN_IN_PLAYER in it.actions) }
        TileFailure.entries.forEach { assertEquals("$it", TileAction.REMOVE, it.actions.last()) }
    }

    @Test
    fun `every failure maps to its own title and body resources`() {
        val titles = TileFailure.entries.map { it.titleRes }
        val bodies = TileFailure.entries.map { it.bodyRes }
        assertEquals("titles are distinct", titles.size, titles.toSet().size)
        assertEquals("bodies are distinct", bodies.size, bodies.toSet().size)
    }

    @Test
    fun `the provider side failures name the playlist and the device facts do not`() {
        listOf(
            TileFailure.Network, TileFailure.ProviderRefused, TileFailure.NoData,
            TileFailure.StreamGone, TileFailure.ChannelUnavailable, TileFailure.Other,
        ).forEach { assertTrue("$it names the playlist", it.namesPlaylist) }
        listOf(TileFailure.DecoderUnavailable, TileFailure.Unsupported)
            .forEach { assertFalse("$it is a device fact", it.namesPlaylist) }
    }

    @Test
    fun `refused gone and unplayable are never retried automatically but others may be`() {
        listOf(TileFailure.ProviderRefused, TileFailure.StreamGone, TileFailure.ChannelUnavailable, TileFailure.Unsupported)
            .forEach { assertFalse("$it", TileFailurePolicy.autoRetryAllowed(it)) }
        listOf(TileFailure.DecoderUnavailable, TileFailure.NoData, TileFailure.Network, TileFailure.Other)
            .forEach { assertTrue("$it", TileFailurePolicy.autoRetryAllowed(it)) }
    }

    @Test
    fun `titles bodies and actions follow the UX387 table`() {
        val retryFirst = listOf(TileAction.RETRY, TileAction.REPLACE, TileAction.OPEN_IN_PLAYER, TileAction.REMOVE)
        assertEquals(R.string.multiview_fail_refused_title, TileFailure.ProviderRefused.titleRes)
        assertEquals(R.string.multiview_fail_refused_body, TileFailure.ProviderRefused.bodyRes)
        assertEquals(retryFirst, TileFailure.ProviderRefused.actions)
        assertEquals(R.string.multiview_fail_decoder_title, TileFailure.DecoderUnavailable.titleRes)
        assertEquals(R.string.multiview_fail_decoder_body, TileFailure.DecoderUnavailable.bodyRes)
        assertEquals(retryFirst, TileFailure.DecoderUnavailable.actions)
        assertEquals(R.string.multiview_fail_nodata_title, TileFailure.NoData.titleRes)
        assertEquals(R.string.multiview_fail_nodata_body, TileFailure.NoData.bodyRes)
        assertEquals(retryFirst, TileFailure.NoData.actions)
        assertEquals(R.string.multiview_fail_format_title, TileFailure.Unsupported.titleRes)
        assertEquals(R.string.multiview_fail_format_body, TileFailure.Unsupported.bodyRes)
        assertEquals(
            listOf(TileAction.OPEN_IN_PLAYER, TileAction.REPLACE, TileAction.REMOVE),
            TileFailure.Unsupported.actions,
        )
        assertEquals(R.string.multiview_fail_network_title, TileFailure.Network.titleRes)
        assertEquals(R.string.multiview_fail_network_body, TileFailure.Network.bodyRes)
        assertEquals(retryFirst, TileFailure.Network.actions)
        assertEquals(R.string.multiview_fail_other_title, TileFailure.Other.titleRes)
        assertEquals(R.string.multiview_fail_gone_title, TileFailure.StreamGone.titleRes)
    }

    @Test
    fun `only decoder failures feed the ceiling ledger`() {
        assertTrue(TileFailurePolicy.countsTowardDecoderCeiling(TileFailure.DecoderUnavailable))
        TileFailure.entries.filter { it != TileFailure.DecoderUnavailable }
            .forEach { assertFalse("$it", TileFailurePolicy.countsTowardDecoderCeiling(it)) }
    }
}
