package com.nuvio.tv.core.di

import com.nuvio.tv.core.iptv.quality.StreamQualityLivePort
import com.nuvio.tv.playback.live.LiveStreamQualityPort
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** F61: the live player's quality facts feed the IPTV badge store (the only crossing, here at the wiring root). */
@Module
@InstallIn(SingletonComponent::class)
abstract class StreamQualityModule {
    @Binds
    abstract fun bindLiveStreamQualityPort(impl: StreamQualityLivePort): LiveStreamQualityPort
}
