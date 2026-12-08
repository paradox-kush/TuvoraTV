package com.nuvio.tv.core.di

import com.nuvio.tv.core.contracts.AssistantEntry
import com.nuvio.tv.ui.screens.assistant.AssistantEntryImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Binds the fork's assistant ("Ask") into the neutral contract the sidebar uses (composition root). */
@Module
@InstallIn(SingletonComponent::class)
abstract class AssistantModule {
    @Binds abstract fun bindEntry(impl: AssistantEntryImpl): AssistantEntry
}
