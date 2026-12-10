package com.nuvio.tv.core.di

import com.nuvio.tv.core.contracts.HeadlessWorkPlanner
import com.nuvio.tv.core.contracts.SessionMemoryPeakSource
import com.nuvio.tv.core.memory.AndroidHeadlessWorkPlanner
import com.nuvio.tv.core.memory.AndroidSessionMemoryPeakSource
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds the neutral memory ports (headless-work planner, session peak source) to their implementations (composition root). */
@Module
@InstallIn(SingletonComponent::class)
abstract class HeadlessWorkModule {
    @Binds
    @Singleton
    abstract fun bindHeadlessWorkPlanner(impl: AndroidHeadlessWorkPlanner): HeadlessWorkPlanner

    @Binds
    @Singleton
    abstract fun bindSessionMemoryPeakSource(impl: AndroidSessionMemoryPeakSource): SessionMemoryPeakSource
}
