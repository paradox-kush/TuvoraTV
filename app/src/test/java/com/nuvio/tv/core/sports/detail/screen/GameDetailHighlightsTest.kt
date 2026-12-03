package com.nuvio.tv.core.sports.detail.screen

import com.nuvio.tv.core.sports.detail.Availability
import com.nuvio.tv.core.sports.detail.GameBlock
import com.nuvio.tv.core.sports.detail.GameDetail
import com.nuvio.tv.core.sports.detail.GameHeader
import com.nuvio.tv.core.sports.detail.GameRef
import com.nuvio.tv.core.sports.detail.GameState
import com.nuvio.tv.core.sports.detail.Side
import com.nuvio.tv.core.sports.detail.SourceId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** S4: the TV game page gets Mobile's "Watch highlights" — played in the app when it can, a clear notice when not. */
class GameDetailHighlightsTest {
    private val ref = GameRef("tsdb:1", "4328", "Arsenal", "Chelsea", 0L)
    private fun model(vararg blocks: GameBlock) = GameDetailTvModel.from(
        GameDetail.skeleton(ref).copy(
            state = GameState.FINAL, availability = Availability.FULL,
            header = GameHeader.Teams(Side("Arsenal", score = "2"), Side("Chelsea", score = "1")),
            blocks = blocks.toList(),
        ),
        0,
    )

    @Test fun a_media_file_plays_in_the_app() {
        val h = model(GameBlock.Highlights(SourceId.TSDB, "https://cdn.example.com/hl.mp4", "https://cdn.example.com/t.jpg")).highlights
        assertNotNull(h)
        assertEquals(HighlightsLinkPolicy.Kind.PLAYABLE, h!!.kind)
        assertNull(h.notice)
        assertEquals("https://cdn.example.com/t.jpg", h.thumbnail)
    }

    @Test fun a_youtube_link_carries_a_notice_for_when_no_youtube_app_opens_it() {
        val h = model(GameBlock.Highlights(SourceId.TSDB, "https://www.youtube.com/watch?v=abc")).highlights
        assertEquals(HighlightsLinkPolicy.Kind.YOUTUBE, h!!.kind)
        assertNotNull(h.notice)
    }

    @Test fun no_block_or_a_blank_link_draws_no_row() {
        assertNull(model().highlights)
        assertNull(model(GameBlock.Highlights(SourceId.TSDB, "  ")).highlights)
    }
}
