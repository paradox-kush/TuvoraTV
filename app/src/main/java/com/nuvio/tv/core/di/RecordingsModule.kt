package com.nuvio.tv.core.di

import android.content.Context
import com.nuvio.tv.core.iptv.IptvRecordingRuleGuide
import com.nuvio.tv.core.iptv.dns.PlaylistDnsResolver
import com.nuvio.tv.core.recordings.api.RecordingRulesAndroid
import com.nuvio.tv.core.recordings.api.RecordingRulesPort
import com.nuvio.tv.core.recordings.api.RecordingsAndroid
import com.nuvio.tv.core.recordings.internal.RecordingClientPolicy
import com.nuvio.tv.core.recordings.api.RecordingsPort
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Named
import javax.inject.Singleton
import okhttp3.OkHttpClient

/** Recordings: the one [RecordingsPort] of the process. Screens inject it; receivers and the service read RecordingsAccess. */
@Module
@InstallIn(SingletonComponent::class)
object RecordingsModule {
    @Provides
    @Singleton
    fun provideRecordingsPort(
        @ApplicationContext context: Context,
        @Named("m3uIngest") client: OkHttpClient,
        dnsResolver: PlaylistDnsResolver,
    ): RecordingsPort = RecordingsAndroid.create(context, client) { sourceId, base ->
        // The same account -> DNS lookup playback uses, applied through PlaylistDns.clientFor.
        RecordingClientPolicy.pick(
            sourceId, base, dnsResolver::providerForAccountId, dnsResolver::loadProviderForAccountId, dnsResolver::clientFor,
        )
    }

    /**
     * Recording rules (R2): evaluated when the stored guide changes, never on a timer. Built by the startup task
     * RECORDING_RULES (every process, off Main) so a guide the refresh worker ingests headless schedules too.
     */
    @Provides
    @Singleton
    fun provideRecordingRules(port: RecordingsPort, guide: IptvRecordingRuleGuide): RecordingRulesPort =
        RecordingRulesAndroid.start(port, guide)
}
