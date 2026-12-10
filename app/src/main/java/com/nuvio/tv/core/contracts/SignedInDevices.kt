package com.nuvio.tv.core.contracts

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

/**
 * Neutral seam between upstream's Account screen and the fork's Settings › Account › "Signed-in devices"
 * (core/devices + ui/screens/devices, bound in `core/di/SignedInDevicesModule`). Twin of NuvioMobile
 * `core/contracts/SignedInDevices.kt`. The Account page only asks the section to draw itself and hands it the
 * page's own sign-out (with its confirm), which is what the current device's row does.
 */
interface SignedInDevicesSection {
    @Composable
    fun Group(onSignOutThisDevice: () -> Unit)
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SignedInDevicesSectionEntryPoint {
    fun signedInDevicesSection(): SignedInDevicesSection
}

/** The one slot the upstream Account screen calls. */
fun LazyListScope.signedInDevicesSection(onSignOutThisDevice: () -> Unit) {
    item(key = "account_signed_in_devices") {
        val context = LocalContext.current
        val section = remember {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                SignedInDevicesSectionEntryPoint::class.java,
            ).signedInDevicesSection()
        }
        section.Group(onSignOutThisDevice)
    }
}
