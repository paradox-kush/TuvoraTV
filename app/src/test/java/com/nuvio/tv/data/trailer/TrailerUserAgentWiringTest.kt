package com.nuvio.tv.data.trailer

import com.nuvio.tv.ui.screens.player.PlayerSourceWiring.mainSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Trailer requests must say Tuvora (sync 19 follow-up): every trailer data path goes through
 * [TrailerUserAgentDataSource], and no trailer factory sets its own agent (which would override or duplicate it).
 */
class TrailerUserAgentWiringTest {
    @Test
    fun `the pooled trailer player names its media source factory with the trailer agent`() {
        val pool = mainSource("core/player/TrailerPlayerPool.kt")
        assertTrue("TrailerPlayerPool must set a media source factory", pool.contains(".setMediaSourceFactory("))
        assertTrue("TrailerPlayerPool must route HTTP through TrailerUserAgentDataSource", pool.contains("TrailerUserAgentDataSource.Factory("))
    }

    @Test
    fun `the youtube chunked factory names the app and sets no agent of its own`() {
        val chunked = mainSource("data/trailer/YoutubeChunkedDataSourceFactory.kt")
        assertTrue("chunked trailer requests must go through TrailerUserAgentDataSource", chunked.contains("TrailerUserAgentDataSource("))
        assertFalse("a factory agent would override the per-request one", chunked.contains("setUserAgent("))
    }
}
