package com.nuvio.tv.core.di

import com.nuvio.tv.core.contracts.HeadlessWorkPlanner
import com.nuvio.tv.core.memory.AndroidHeadlessWorkPlanner
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds the neutral headless-work planner to its device-tier implementation (composition root). */
@Module
@InstallIn(SingletonComponent::class)
abstract class HeadlessWorkModule {
    @Binds
    @Singleton
    abstract fun bindHeadlessWorkPlanner(impl: AndroidHeadlessWorkPlanner): HeadlessWorkPlanner
}
