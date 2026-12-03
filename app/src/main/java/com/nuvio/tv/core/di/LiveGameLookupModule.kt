package com.nuvio.tv.core.di

import com.nuvio.tv.core.contracts.LiveGameLookup
import com.nuvio.tv.core.radar.LiveNowShowingGame
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Binds the fork's Sports answer to the live player's neutral [LiveGameLookup] port (S1b). */
@Module
@InstallIn(SingletonComponent::class)
abstract class LiveGameLookupModule {
    @Binds
    abstract fun bindLiveGameLookup(implementation: LiveNowShowingGame): LiveGameLookup
}
