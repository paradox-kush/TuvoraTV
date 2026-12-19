package com.nuvio.tv.core.iptv

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.Executors

/**
 * Sentry TUVORA-ANDROID-TV-B (12-18, onn 4K Pro, 1.30.5): the guide called [ChannelCopies.copiesOf] from
 * viewModelScope (Main) on every tune, and the lineup walk ran there — folding thousands of channel names on Main
 * until the heap stalled on GC and the app was killed for an ANR. The walk must run off the caller's thread.
 */
class ChannelCopiesThreadTest {

    @Test
    fun `the lineup walk runs off the calling thread`() {
        val caller = Executors.newSingleThreadExecutor { r -> Thread(r, "fake-main") }
        val ranOn = mutableListOf<String>()
        val copies = ChannelCopies(lineupOf = {
            ranOn += Thread.currentThread().name
            listOf(ChannelCopies.LineupEntry(sid = 7, name = "BBC One HD", guideId = null))
        })
        val account = XtreamAccount(id = "p2", name = "Other", baseUrl = "http://example.invalid", username = "u", password = "p")
        try {
            val result = runBlocking(caller.asCoroutineDispatcher()) {
                copies.copiesOf(contentId = XtreamItemRegistry.liveId("p1", 1), name = "BBC One", guideId = null, accounts = listOf(account))
            }
            assertEquals("one playlist read", 1, ranOn.size)
            assertFalse("lineup walk ran on the caller (Main in the app): ${ranOn.single()}", ranOn.single().startsWith("fake-main"))
            assertEquals("tuned row first", XtreamItemRegistry.liveId("p1", 1), result.first().contentId)
        } finally {
            caller.shutdownNow()
        }
    }
}
