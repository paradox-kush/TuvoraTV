package com.nuvio.tv.core.di

import android.content.Context
import com.nuvio.tv.core.downloads.api.DownloadsAndroid
import com.nuvio.tv.core.downloads.api.DownloadsPort
import com.nuvio.tv.domain.repository.StreamRepository
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Downloads: the one [DownloadsPort] of the process. Screens inject it; the job / worker read DownloadsAccess. */
@Module
@InstallIn(SingletonComponent::class)
object DownloadsModule {
    @Provides
    @Singleton
    fun provideDownloadsPort(
        @ApplicationContext context: Context,
        streams: Lazy<StreamRepository>,
    ): DownloadsPort = DownloadsAndroid.create(context) { deferred ->
        // A Stalker edition is minted the way the player mints it, once per attempt.
        streams.get().mintDeferredIptvUrl(deferred)?.takeUnless { streams.get().isDeferredIptvUrl(it) }
    }
}
