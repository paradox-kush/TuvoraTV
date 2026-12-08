package com.nuvio.tv.core.assistant

import com.nuvio.tv.core.assistant.internal.AssistantDeadlines
import com.nuvio.tv.core.assistant.internal.AssistantTurnBudget
import com.nuvio.tv.core.iptv.LoadSurface
import org.junit.Test
import org.junit.Assert.assertEquals

/** DR-53: the assistant's deadlines are the rows of style guide 12.6, held in one place. */
class AssistantDeadlinesTest {

    @Test
    fun `a reply stalls after 25 seconds without a token or tool step`() {
        assertEquals(25_000L, AssistantDeadlines.REPLY_STALL_MS)
        assertEquals("the turn's BoundedLoad surface uses the same stall", AssistantDeadlines.REPLY_STALL_MS, LoadSurface.ASSISTANT_TURN.stallMs)
    }

    @Test
    fun `a whole turn ends at 120 seconds`() {
        assertEquals(120_000L, AssistantDeadlines.WHOLE_TURN_MS)
        assertEquals(AssistantDeadlines.WHOLE_TURN_MS, AssistantTurnBudget.WHOLE_TURN_CAP_MS)
    }

    @Test
    fun `apply and undo get 20 seconds and reads keep the 60 second text limit`() {
        assertEquals("a call with a confirm token is a write", 20_000L, AssistantDeadlines.toolCallMs(confirm = "token"))
        assertEquals(60_000L, AssistantDeadlines.toolCallMs(confirm = null))
    }

    @Test
    fun `connect waits 3 minutes on a phone and 5 on desktop and TV pairing`() {
        assertEquals(3 * 60_000L, AssistantDeadlines.connectWaitMs(AssistantDeadlines.ConnectSurface.PHONE))
        assertEquals(5 * 60_000L, AssistantDeadlines.connectWaitMs(AssistantDeadlines.ConnectSurface.DESKTOP))
        assertEquals(5 * 60_000L, AssistantDeadlines.connectWaitMs(AssistantDeadlines.ConnectSurface.TV_PAIRING))
    }
}
