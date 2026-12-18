package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** TV-P: a play/pause outside a party must not read the player (mpv property calls on Main). */
class PartyPlaybackPublishPolicyTest {

    private var reads = 0
    private val readPaused: () -> Boolean = { reads++; false }
    private val readPosition: () -> Long? = { reads++; 42_000L }
    private val readRate: () -> Float = { reads++; 1.5f }

    @Test
    fun notInAPartyPublishesNothingAndReadsNothingFromThePlayer() {
        val update = PartyPlaybackPublishPolicy.resolve(false, null, null, null, readPaused, readPosition, readRate)
        assertNull("no party: nothing to publish", update)
        assertEquals("no party: the player is never read", 0, reads)
    }

    @Test
    fun notInAPartyWithCallerValuesStillPublishesNothing() {
        assertNull(PartyPlaybackPublishPolicy.resolve(false, true, 1_000L, 2f, readPaused, readPosition, readRate))
        assertEquals(0, reads)
    }

    @Test
    fun inAPartyMissingValuesAreReadFromThePlayer() {
        val update = PartyPlaybackPublishPolicy.resolve(true, null, null, null, readPaused, readPosition, readRate)
        assertEquals(PartyPlaybackPublishPolicy.Update(paused = false, positionMs = 42_000L, rate = 1.5f), update)
        assertEquals(3, reads)
    }

    @Test
    fun inAPartyCallerValuesWinAndAreNotReadAgain() {
        val update = PartyPlaybackPublishPolicy.resolve(true, true, 7_000L, 2f, readPaused, readPosition, readRate)
        assertEquals(PartyPlaybackPublishPolicy.Update(paused = true, positionMs = 7_000L, rate = 2f), update)
        assertEquals("every value supplied: no player read", 0, reads)
    }

    @Test
    fun inAPartyAnUnknownPositionPublishesZero() {
        val update = PartyPlaybackPublishPolicy.resolve(true, false, null, 1f, readPaused, { null }, readRate)
        assertEquals(0L, update?.positionMs)
    }
}
