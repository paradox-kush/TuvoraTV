package com.nuvio.tv.ui.screens.player.clean.live

import androidx.compose.ui.input.key.Key
import com.nuvio.tv.core.sound.LiveSoundRecord
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy.NoticeKind
import com.nuvio.tv.core.sound.LiveSoundTimingPort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B268: the sound timing follows the channel on screen. A press changes the shown value at once and the pipeline
 * hears of it ONE debounce after the last press; the value is saved for the channel it was made for.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveSoundTimingFollowerTest {

    private class FakePort : LiveSoundTimingPort {
        val stored = mutableMapOf<String, LiveSoundRecord>()
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        override suspend fun load(channelId: String): LiveSoundRecord {
            gates[channelId]?.await()
            return stored[channelId] ?: LiveSoundRecord()
        }
        override suspend fun save(channelId: String, record: LiveSoundRecord) { stored[channelId] = record }
    }

    private class Harness(scope: TestScope, val port: FakePort = FakePort(), fake: Int = 0) {
        val applied = mutableListOf<Int>()
        val session = mutableSetOf<String>()
        val follower = LiveSoundTimingFollower(
            port = port,
            scope = scope,
            applyOffset = { applied += it },
            fakeMs = { fake },
            shownThisSession = session,
        )
    }

    @Test
    fun `a channel opens with its saved record and nothing is applied by following`() = runTest {
        val h = Harness(this)
        h.port.stored["bbc"] = LiveSoundRecord(delayMs = 6_000, decided = true)
        h.follower.follow("bbc")
        advanceUntilIdle()
        assertEquals("delay", 6_000, h.follower.state.value.delayMs)
        assertTrue("loaded", h.follower.state.value.loaded)
        assertEquals("the host already started the tune with it", emptyList<Int>(), h.applied)
    }

    @Test
    fun `a slow load for a channel already left is dropped`() = runTest {
        val h = Harness(this)
        h.port.stored["bbc"] = LiveSoundRecord(delayMs = 6_000)
        h.port.gates["bbc"] = CompletableDeferred()
        h.follower.follow("bbc")
        h.follower.follow("itv")
        advanceUntilIdle()
        h.port.gates["bbc"]!!.complete(Unit)
        advanceUntilIdle()
        assertEquals("itv", h.follower.state.value.channelId)
        assertEquals("bbc's delay never reaches itv", 0, h.follower.state.value.delayMs)
    }

    @Test
    fun `a press shows at once but the pipeline hears of it 400 ms after the last press`() = runTest {
        val h = Harness(this)
        h.follower.follow("bbc")
        advanceUntilIdle()
        h.follower.step(1_000)
        assertEquals("shown at once", 1_000, h.follower.state.value.delayMs)
        assertTrue("pending", h.follower.state.value.pending)
        advanceTimeBy(399)
        assertEquals("not yet", emptyList<Int>(), h.applied)
        advanceTimeBy(2)
        assertEquals("applied once", listOf(1_000), h.applied)
        assertFalse("no longer pending", h.follower.state.value.pending)
    }

    @Test
    fun `a six second hold reaches the pipeline once, not once per press`() = runTest {
        val h = Harness(this)
        h.follower.follow("bbc")
        advanceUntilIdle()
        repeat(6) {
            h.follower.step(1_000)
            advanceTimeBy(300)
        }
        advanceUntilIdle()
        assertEquals("one apply for the whole hold", listOf(6_000), h.applied)
        assertEquals(6_000, h.port.stored["bbc"]?.delayMs)
    }

    @Test
    fun `the hidden debug fake rides along with the channel delay`() = runTest {
        val h = Harness(this, fake = 6_000)
        h.follower.follow("bbc")
        advanceUntilIdle()
        assertTrue("repaired while the fake is set", h.follower.state.value.repaired)
        repeat(6) { h.follower.step(-1_000) }
        advanceUntilIdle()
        assertEquals("the panel reads -6.00 s", -6_000, h.follower.state.value.delayMs)
        assertEquals("the engine is back at 0", listOf(0), h.applied)
    }

    @Test
    fun `no fake means the channel is not repaired`() = runTest {
        val h = Harness(this, fake = 0)
        h.follower.follow("bbc")
        advanceUntilIdle()
        assertFalse(h.follower.state.value.repaired)
    }

    @Test
    fun `a step past the limit changes nothing`() = runTest {
        val h = Harness(this)
        h.port.stored["bbc"] = LiveSoundRecord(delayMs = 10_000)
        h.follower.follow("bbc")
        advanceUntilIdle()
        h.follower.step(1_000)
        advanceUntilIdle()
        assertEquals(10_000, h.follower.state.value.delayMs)
        assertEquals(emptyList<Int>(), h.applied)
    }

    @Test
    fun `reset applies at once without waiting for the debounce`() = runTest {
        val h = Harness(this)
        h.port.stored["bbc"] = LiveSoundRecord(delayMs = 6_000)
        h.follower.follow("bbc")
        advanceUntilIdle()
        h.follower.reset()
        advanceTimeBy(1)
        assertEquals(0, h.follower.state.value.delayMs)
        assertEquals(listOf(0), h.applied)
        assertFalse("key removed at 0", h.port.stored["bbc"]!!.delayMs != 0)
    }

    @Test
    fun `Done saves, applies a pending change and marks the channel decided`() = runTest {
        val h = Harness(this)
        h.follower.follow("bbc")
        advanceUntilIdle()
        h.follower.openPanel()
        h.follower.step(1_000)
        h.follower.closePanel(done = true)
        advanceUntilIdle()
        assertEquals("flushed before the debounce", listOf(1_000), h.applied)
        assertEquals(LiveSoundRecord(delayMs = 1_000, decided = true), h.port.stored["bbc"])
        assertFalse(h.follower.state.value.pending)
    }

    @Test
    fun `Back with no change does not decide`() = runTest {
        val h = Harness(this)
        h.follower.follow("bbc")
        advanceUntilIdle()
        h.follower.openPanel()
        h.follower.closePanel(done = false)
        advanceUntilIdle()
        assertFalse(h.follower.state.value.record.decided)
    }

    @Test
    fun `Back after a change decides`() = runTest {
        val h = Harness(this)
        h.follower.follow("bbc")
        advanceUntilIdle()
        h.follower.openPanel()
        h.follower.step(50)
        h.follower.closePanel(done = false)
        advanceUntilIdle()
        assertTrue(h.follower.state.value.record.decided)
        assertEquals(50, h.port.stored["bbc"]?.delayMs)
    }

    @Test
    fun `a value made for a channel the viewer left is saved for THAT channel`() = runTest {
        val h = Harness(this)
        h.follower.follow("bbc")
        advanceUntilIdle()
        h.follower.step(2_000)
        h.follower.follow("itv")
        advanceUntilIdle()
        assertEquals("flushed to bbc", 2_000, h.port.stored["bbc"]?.delayMs)
        assertEquals("never carried over", 0, h.follower.state.value.delayMs)
        assertEquals("itv's record untouched", null, h.port.stored["itv"])
        assertEquals("nothing is applied to the channel now playing", emptyList<Int>(), h.applied)
    }

    @Test
    fun `a delay set while repaired is remembered as such`() = runTest {
        val h = Harness(this, fake = 6_000)
        h.follower.follow("bbc")
        advanceUntilIdle()
        h.follower.step(-1_000)
        advanceUntilIdle()
        assertTrue(h.port.stored["bbc"]!!.setWhileRepaired)
    }

    @Test
    fun `the notice counts a dismissal and shows once per session`() = runTest {
        val h = Harness(this, fake = 6_000)
        h.follower.follow("bbc")
        advanceUntilIdle()
        assertEquals(
            NoticeKind.BROKEN,
            h.follower.state.value.let { LiveSoundTimingPolicy.noticeKind(it.record, it.repaired, it.noticeShownThisSession) },
        )
        h.follower.noticeShown(NoticeKind.BROKEN)
        assertTrue(h.follower.state.value.noticeShownThisSession)
        assertTrue("session memory", "bbc" in h.session)
        h.follower.noticeDismissed(NoticeKind.BROKEN)
        advanceUntilIdle()
        assertEquals(1, h.port.stored["bbc"]?.noticeDismissals)
    }

    @Test
    fun `the fixed notice marks itself shown, and returns when the repair triggers again`() = runTest {
        val h = Harness(this, fake = 0)
        h.port.stored["bbc"] = LiveSoundRecord(delayMs = 6_000, decided = true, setWhileRepaired = true)
        h.follower.follow("bbc")
        advanceUntilIdle()
        h.follower.noticeShown(NoticeKind.FIXED)
        advanceUntilIdle()
        assertTrue(h.port.stored["bbc"]!!.fixedNoticeShown)
        h.follower.noticeDismissed(NoticeKind.FIXED)
        advanceUntilIdle()
        assertEquals("a fixed notice's dismissal is not counted", 0, h.port.stored["bbc"]!!.noticeDismissals)

        // The repair triggers again later: a new session sees the flag cleared.
        val again = Harness(this, port = h.port, fake = 6_000)
        again.follower.follow("bbc")
        advanceUntilIdle()
        assertFalse(h.port.stored["bbc"]!!.fixedNoticeShown)
    }

    @Test
    fun `the notice passes zap and number keys through and keeps the rest`() {
        // The pass-through set: exactly the keys whose normal job (zap, number entry) must still run.
        listOf(Key.DirectionUp, Key.DirectionDown, Key.ChannelUp, Key.ChannelDown, Key.LastChannel, Key.Zero, Key.Nine, Key.NumPad5)
            .forEach { assertTrue("$it passes", LiveSoundNoticeKeyPolicy.passesThrough(it)) }
        listOf(Key.DirectionLeft, Key.DirectionRight, Key.DirectionCenter, Key.Back, Key.Menu, Key.MediaPlayPause)
            .forEach { assertFalse("$it is the notice's own", LiveSoundNoticeKeyPolicy.passesThrough(it)) }
    }
}
