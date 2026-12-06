package com.nuvio.tv.core.assistant

import com.nuvio.tv.core.assistant.internal.AssistantEntryPolicy
import org.junit.Assert.assertFalse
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
}
