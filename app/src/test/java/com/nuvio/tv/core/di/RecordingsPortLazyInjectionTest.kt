package com.nuvio.tv.core.di

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.nuvio.tv.core.iptv.dns.PlaylistDnsResolver
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sentry TUVORA-ANDROID-TV-11: NuvioApplication injects RecordingsPort eagerly (Hilt, on Main, inside
 * Application.onCreate). Its provider took PlaylistDnsResolver directly, and the resolver's graph
 * (XtreamAccountStore -> ProfileManager -> ProfileDataStore -> Moshi) built Moshi's reflective adapters on Main.
 * Building the port must not resolve the resolver; a recording resolves it when it picks its client.
 *
 * Red on the old code: provideRecordingsPort took PlaylistDnsResolver, not dagger.Lazy (does not compile here).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RecordingsPortLazyInjectionTest {

    @Test
    fun `building the recordings port does not build the DNS resolver graph`() {
        val resolverGets = AtomicInteger()
        val resolver = dagger.Lazy<PlaylistDnsResolver> { resolverGets.incrementAndGet(); mockk(relaxed = true) }

        RecordingsModule.provideRecordingsPort(ApplicationProvider.getApplicationContext(), OkHttpClient(), resolver)

        assertEquals("PlaylistDnsResolver resolved while building RecordingsPort", 0, resolverGets.get())
    }
}
