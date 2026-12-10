package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CatchUpTitlePolicyTest {
    @Test
    fun `move to keeps the channel and swaps the programme`() {
        assertEquals("keeps the channel", "BBC One · News at Six", CatchUpTitlePolicy.retitled("BBC One · Weather", "News at Six"))
    }

    @Test
    fun `go live is the channel name alone`() {
        assertEquals("channel only", "BBC One", CatchUpTitlePolicy.retitled("BBC One · News at Six", null))
        assertEquals("blank programme", "BBC One", CatchUpTitlePolicy.title("BBC One", "  "))
    }

    @Test
    fun `a title with no separator is treated as the channel`() {
        assertEquals("channel", "BBC One", CatchUpTitlePolicy.channelOf("BBC One"))
        assertEquals("shape", "BBC One · Next", CatchUpTitlePolicy.retitled("BBC One", "Next"))
    }

    @Test
    fun `session update is needed only when the title changed`() {
        assertTrue("changed", CatchUpTitlePolicy.needsSessionUpdate("A · x", "A · y"))
        assertFalse("same", CatchUpTitlePolicy.needsSessionUpdate("A · x", "A · x"))
    }
}
