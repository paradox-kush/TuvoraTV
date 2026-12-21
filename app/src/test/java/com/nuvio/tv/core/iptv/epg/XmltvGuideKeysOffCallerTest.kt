package com.nuvio.tv.core.iptv.epg

import com.nuvio.tv.core.iptv.PlaylistServerFailover
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.iptv.content.IptvContentDb
import com.nuvio.tv.core.iptv.match.XtreamMatchIndex
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * Sentry TUVORA-ANDROID-TV-1Z (12-19, TV 1.30.4, Android 14): the guide called [XmltvClient.guideKeysBySid] from
 * viewModelScope (Main), and its lineup walk hashed every channel's identity there — the main thread blocked 12 s
 * on a big Stalker lineup and the system killed the app for an ANR. The walk must hop to [XmltvClient.cpuDispatcher].
 * Twin of NuvioMobile's XmltvIngestOffCallerThreadTest case.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class XmltvGuideKeysOffCallerTest {

    private class CountingDispatcher : CoroutineDispatcher() {
        val dispatched = AtomicInteger()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatched.incrementAndGet()
            Dispatchers.Default.dispatch(context, block)
        }
    }

    @Test
    fun `guideKeysBySid runs off the calling thread`() {
        val app = RuntimeEnvironment.getApplication()
        val xmltv = XmltvClient(IptvContentDb(app), OkHttpClient(), com.nuvio.tv.core.iptv.dns.PlaylistDns(), XtreamMatchIndex(app), PlaylistServerFailover.detached())
        val counting = CountingDispatcher()
        xmltv.cpuDispatcher = counting
        val acc = XtreamAccount(id = "m3u|guidekeys", name = "t", baseUrl = "http://example.invalid/p.m3u", username = "", password = "", sourceType = "m3u_url")

        runBlocking { xmltv.guideKeysBySid(acc) }

        assertTrue("the lineup walk hopped off the caller (Main in the app)", counting.dispatched.get() > 0)
    }
}
