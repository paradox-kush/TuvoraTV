package com.nuvio.tv.core.assistant

import com.nuvio.tv.core.assistant.api.PairingRelayErrors
import com.nuvio.tv.core.assistant.internal.AskEntry
import com.nuvio.tv.core.assistant.internal.AssistantEntryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantEntryPolicyTest {
    @Test
    fun `an adult profile on Tuvora's backend has Ask`() {
        assertTrue(AssistantEntryPolicy.available(activeProfileIsKids = false, selfHosted = false))
    }

    @Test
    fun `a kids profile never has Ask`() {
        assertFalse("kids: no assistant", AssistantEntryPolicy.available(activeProfileIsKids = true, selfHosted = false))
    }

    @Test
    fun `no profile chosen yet shows no entry`() {
        assertFalse(AssistantEntryPolicy.available(activeProfileIsKids = null, selfHosted = false))
    }

    @Test
    fun `a self-hosted build has no Ask, its backend has no assistant`() {
        assertFalse(AssistantEntryPolicy.available(activeProfileIsKids = false, selfHosted = true))
    }

    @Test
    fun `an adult signed in to Tuvora opens straight into Ask`() {
        assertEquals(AskEntry.Ready, AssistantEntryPolicy.entry(activeProfileIsKids = false, selfHosted = false, signedInToTuvora = true))
    }

    @Test
    fun `an adult with no Tuvora account is still offered Ask but gets the sign-in gate, not a pairing attempt (F14)`() {
        assertEquals(
            "signed out must not be Ready: Ready runs the relay and fails with a 401",
            AskEntry.NeedsTuvoraAccount,
            AssistantEntryPolicy.entry(activeProfileIsKids = false, selfHosted = false, signedInToTuvora = false),
        )
        assertEquals(AskEntry.NeedsTuvoraAccount, AssistantEntryPolicy.onOpen(signedInToTuvora = false))
        assertEquals(AskEntry.Ready, AssistantEntryPolicy.onOpen(signedInToTuvora = true))
    }

    @Test
    fun `kids and self-hosted stay hidden whether or not there is a Tuvora account`() {
        listOf(true, false).forEach { signedIn ->
            assertEquals(AskEntry.Hidden, AssistantEntryPolicy.entry(true, false, signedIn))
            assertEquals(AskEntry.Hidden, AssistantEntryPolicy.entry(false, true, signedIn))
            assertEquals(AskEntry.Hidden, AssistantEntryPolicy.entry(null, false, signedIn))
        }
    }

    @Test
    fun `a 401 from the relay is not_authenticated even when the message names no code`() {
        assertEquals("not_authenticated", PairingRelayErrors.codeFor(401, "Unauthorized"))
        assertEquals("not_authenticated", PairingRelayErrors.codeFor(401, null))
    }

    @Test
    fun `a code the server named wins, and other failures name none`() {
        assertEquals("too_many_pairings", PairingRelayErrors.codeFor(400, "too_many_pairings"))
        assertEquals("invalid_label", PairingRelayErrors.codeFor(401, "invalid_label"))
        assertNull(PairingRelayErrors.codeFor(500, "boom"))
        assertNull(PairingRelayErrors.codeFor(null, null))
    }
}
