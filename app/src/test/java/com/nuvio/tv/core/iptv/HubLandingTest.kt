package com.nuvio.tv.core.iptv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HubLandingTest {
    @Test
    fun `a saved new playlist lands on its Live TV tab`() {
        assertEquals(
            "DR-40: add -> the hub on that playlist, Live TV",
            AfterSaveDestination.LiveTvOf("p1"),
            AfterSavePolicy.after(isEdit = false, savedId = "p1"),
        )
    }

    @Test
    fun `an edit save returns to the list`() {
        assertEquals(
            "DR-40: edit-save is unchanged",
            AfterSaveDestination.BackToList,
            AfterSavePolicy.after(isEdit = true, savedId = "p1"),
        )
    }

    @Test
    fun `an add with no known id stays on the list`() {
        assertEquals(
            "No id means nothing to land on",
            AfterSaveDestination.BackToList,
            AfterSavePolicy.after(isEdit = false, savedId = null),
        )
    }

    @Test
    fun `a request resolves once its playlist is in the list`() {
        val req = HubLanding.Request("p1", createdAtMs = 1_000)
        assertEquals("p1", HubLanding.resolve(req, listOf("a", "p1"), nowMs = 2_000))
        assertNull("playlist not synced in yet: keep waiting", HubLanding.resolve(req, listOf("a"), nowMs = 2_000))
    }

    @Test
    fun `a stale request is dropped`() {
        val req = HubLanding.Request("p1", createdAtMs = 0)
        assertNull("old requests never hijack a later visit", HubLanding.resolve(req, listOf("p1"), nowMs = HubLanding.MAX_AGE_MS + 1))
        assertEquals(true, HubLanding.isStale(req, HubLanding.MAX_AGE_MS + 1))
    }
}
