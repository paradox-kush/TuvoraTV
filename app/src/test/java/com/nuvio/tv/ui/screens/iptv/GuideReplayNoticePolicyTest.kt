package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.XtreamProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import com.nuvio.tv.core.iptv.stalker.StalkerReplayOutcome.Kind

class GuideReplayNoticePolicyTest {
    private val channel = GuideChannel("xtream:list:live:5", "BBC", null, "", 5)
    private val programme = XtreamProgram("Show", "", 1_000L, 2_000L, nowPlaying = false)
    private val idle = LiveGuideUiState(focusedChannelId = channel.contentId)

    @Test fun `a refused replay carries Retry for the same channel and programme`() {
        val next = GuideReplayNoticePolicy.refused(idle, "This portal is already streaming on another device", channel, programme)
        assertEquals("message", "This portal is already streaming on another device", next.actionError)
        val retry = next.replayRetry
        assertNotNull("a refusal must offer Retry", retry)
        assertEquals("retry channel", channel, retry!!.channel)
        assertEquals("retry programme", programme, retry.programme)
    }

    @Test fun `a request failure is retryable too`() {
        val next = GuideReplayNoticePolicy.refused(idle, GuideReplayMessages.openFailed("Show"), channel, programme)
        assertNotNull("an open failure must offer Retry", next.replayRetry)
    }

    @Test fun `a programme with no recording says so without Retry`() {
        val next = GuideReplayNoticePolicy.noRecording(idle, GuideReplayMessages.noRecording("Show"))
        assertEquals("message", GuideReplayMessages.noRecording("Show"), next.actionError)
        assertNull("nothing to retry when the provider has no recording", next.replayRetry)
    }

    @Test fun `dismissing clears both the message and Retry`() {
        val shown = GuideReplayNoticePolicy.refused(idle, "x", channel, programme)
        val next = GuideReplayNoticePolicy.dismiss(shown)
        assertNull("message", next.actionError)
        assertNull("retry", next.replayRetry)
    }

    @Test fun `moving focus drops Retry with the message`() {
        val shown = GuideReplayNoticePolicy.refused(idle, "x", channel, programme)
        val other = GuideChannel("other", "Other", null, "", 6)
        val next = GuidePlaybackInteractionPolicy.focus(shown.copy(channels = listOf(channel, other)), "other")
        assertNull("message", next.actionError)
        assertNull("retry", next.replayRetry)
    }

    @Test fun `retrying consumes the notice so a second refusal can show again`() {
        val shown = GuideReplayNoticePolicy.refused(idle, "x", channel, programme)
        val retried = GuideReplayNoticePolicy.dismiss(shown)
        val again = GuideReplayNoticePolicy.refused(retried, "x", channel, programme)
        assertNotNull("retry", again.replayRetry)
    }

    /** UX278: the notice let go after 20 s, so a later OK fell through to the channel row and tuned a live preview. */
    @Test fun `the Retry notice outlives a slow viewer`() {
        org.junit.Assert.assertTrue(
            "a notice that lets go lets OK fall through to the row (UX278); it stays until dismissed or at least 60 s",
            GuideReplayNoticePolicy.RETRY_NOTICE_MS >= 60_000L,
        )
    }

    // UX281 / UX277 (TV) -------------------------------------------------------------------------------------

    @Test fun `Failed and Refused carry Retry and NoRecording does not`() {
        val failed = GuideReplayNoticePolicy.show(idle, GuideReplayMessage.Failed("Show"), channel, programme)
        val refused = GuideReplayNoticePolicy.show(idle, GuideReplayMessage.Refused("Show", "Session limit"), channel, programme)
        val none = GuideReplayNoticePolicy.show(idle, GuideReplayMessage.NoRecording("Show"), channel, programme)
        assertNotNull("Failed retries", failed.replayRetry)
        assertNotNull("Refused retries", refused.replayRetry)
        assertNull("no recording has nothing to retry", none.replayRetry)
    }

    @Test fun `neighbouring programmes of one channel differ only in the title`() {
        val a = GuideReplayMessage.Failed("News at Ten").english()
        val b = GuideReplayMessage.Failed("Weather").english()
        assertEquals("same shape", a.replace("News at Ten", "X"), b.replace("Weather", "X"))
        assertEquals("sentence", "Couldn’t open ‘Weather’. The provider didn’t answer in time.", b)
    }

    @Test fun `a refusal with a blank reason reads as the plain failure`() {
        assertEquals("blank", GuideReplayMessage.Failed("Show"), GuideReplayMessage.refused("Show", "  "))
        assertEquals("reason", GuideReplayMessage.Refused("Show", "x"), GuideReplayMessage.refused("Show", "x"))
    }

    @Test fun `a portal failure maps to the one message shape`() {
        fun f(kind: Kind) =
            GuideReplayMessage.from(com.nuvio.tv.core.iptv.stalker.StalkerReplayOutcome.Failure(kind, "reason text"), "Show")
        assertEquals("no recording", GuideReplayMessage.NoRecording("Show"), f(Kind.NOTHING_TO_PLAY))
        assertEquals("no answer", GuideReplayMessage.Failed("Show"), f(Kind.NO_ANSWER))
        assertEquals("session limit", GuideReplayMessage.Refused("Show", "reason text"), f(Kind.SESSION_LIMIT))
    }

    @Test fun `the no-recording line clears but a Retry notice stays`() {
        val none = GuideReplayNoticePolicy.show(idle, GuideReplayMessage.NoRecording("Show"), channel, programme)
        assertNull("cleared", GuideReplayNoticePolicy.clearNoRecording(none).actionError)
        val retry = GuideReplayNoticePolicy.show(idle, GuideReplayMessage.Failed("Show"), channel, programme)
        assertEquals("kept", retry, GuideReplayNoticePolicy.clearNoRecording(retry))
    }

    @Test fun `the opening line waits one second and ends at the deadline`() {
        val loading = com.nuvio.tv.core.iptv.BoundedLoad.begin(com.nuvio.tv.core.iptv.LoadSurface.LIVE_RESOLVE, nowMs = 10_000L)
        assertEquals("too early", false, GuideReplayOpenPolicy.showsOpening(loading, 10_500L))
        assertEquals("after 1 s", true, GuideReplayOpenPolicy.showsOpening(loading, 11_000L))
        assertEquals("deadline", false, GuideReplayOpenPolicy.showsOpening(loading, loading.deadlineAtMs))
        assertEquals("not loading", false, GuideReplayOpenPolicy.showsOpening(com.nuvio.tv.core.iptv.LoadStatus.Loaded, 11_000L))
        assertEquals("delay", 400L, GuideReplayOpenPolicy.showDelayMs(loading, 10_600L))
    }
}
