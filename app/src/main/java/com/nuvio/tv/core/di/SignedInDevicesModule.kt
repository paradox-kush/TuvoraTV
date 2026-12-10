package com.nuvio.tv.core.di

import com.nuvio.tv.core.contracts.SignedInDevicesSection
import com.nuvio.tv.ui.screens.devices.SignedInDevicesSectionImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Binds the fork's Signed-in devices section into the neutral contract the Account screen uses (composition root). */
@Module
@InstallIn(SingletonComponent::class)
abstract class SignedInDevicesModule {
    @Binds abstract fun bindSection(impl: SignedInDevicesSectionImpl): SignedInDevicesSection
}
