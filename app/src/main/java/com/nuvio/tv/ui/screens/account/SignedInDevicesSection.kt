@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.account

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.devices.SignedInDevice
import com.nuvio.tv.core.devices.SignedInDevicesController
import com.nuvio.tv.core.devices.SignedInDevicesCopy
import com.nuvio.tv.core.iptv.BoundedLoad
import com.nuvio.tv.core.iptv.LoadStatus
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.settings.SettingsActionRow
import com.nuvio.tv.ui.screens.settings.SettingsGroupCard
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
internal interface SignedInDevicesEntryPoint {
    fun signedInDevicesController(): SignedInDevicesController
}

/**
 * Settings › Account › Signed-in devices (fork). The one slot the upstream Account screen calls: a settings group
 * (D2) of action rows (D3, min height 62-64, one action per row: OK = Sign out), the TV confirm dialog (E2, Cancel
 * pre-focused, signing a device out cannot be undone), and Failed with Retry (F5). This device's row opens the
 * Account screen's own sign-out confirm.
 *
 * Focus (tuvora-compose-ui): the section never drops focus when its content swaps (loading -> rows -> one row
 * fewer after a sign-out, or rows -> Failed): when the section held focus, its first focusable takes it back.
 */
internal fun LazyListScope.signedInDevicesSection(onSignOutThisDevice: () -> Unit) {
    item(key = "account_signed_in_devices") {
        val context = LocalContext.current
        val controller = remember {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context.applicationContext,
                SignedInDevicesEntryPoint::class.java,
            ).signedInDevicesController()
        }
        SignedInDevicesGroup(controller, onSignOutThisDevice)
    }
}

@Composable
private fun SignedInDevicesGroup(controller: SignedInDevicesController, onSignOutThisDevice: () -> Unit) {
    val state by controller.state.collectAsStateWithLifecycle()
    // One load per appearance of the Account screen; Retry and a sign-out re-ask. No timer.
    LaunchedEffect(controller) { controller.load() }

    // The UI's own backstop: a Loading past its deadline reads as Failed even if the work never returns.
    var now by remember { mutableStateOf(BoundedLoad.clock()) }
    LaunchedEffect(state.status) {
        val loading = state.status as? LoadStatus.Loading ?: return@LaunchedEffect
        val wait = loading.deadlineAtMs - BoundedLoad.clock()
        if (wait > 0) delay(wait)
        now = BoundedLoad.clock()
    }
    val status = BoundedLoad.effectiveAt(state.status, now)

    var sectionHasFocus by remember { mutableStateOf(false) }
    val firstFocus = remember { FocusRequester() }
    val contentKey = when (status) {
        is LoadStatus.Loaded -> "loaded:" + state.devices.joinToString(",") { it.sessionId }
        else -> status::class.simpleName.orEmpty()
    }
    LaunchedEffect(contentKey, state.pendingRevoke == null) {
        if (sectionHasFocus && state.pendingRevoke == null) runCatching { firstFocus.requestFocus() }
    }

    SettingsGroupCard(
        title = SignedInDevicesCopy.SECTION_TITLE,
        modifier = Modifier.onFocusChanged { sectionHasFocus = it.hasFocus },
    ) {
        when (status) {
            is LoadStatus.Idle, is LoadStatus.Loading -> SettingsActionRow(
                // A focus target while the list loads, so a Retry that leaves the screen never drops focus.
                title = SignedInDevicesCopy.SECTION_TITLE,
                subtitle = "Loading…",
                onClick = {},
                modifier = Modifier.focusRequester(firstFocus),
                trailingIcon = Icons.Default.HourglassEmpty,
            )
            is LoadStatus.Failed -> SettingsActionRow(
                title = SignedInDevicesCopy.LOAD_FAILED_TITLE,
                subtitle = if (status.timedOut) SignedInDevicesCopy.LOAD_TIMED_OUT_BODY else SignedInDevicesCopy.LOAD_FAILED_BODY,
                value = SignedInDevicesCopy.RETRY,
                onClick = controller::load,
                modifier = Modifier.focusRequester(firstFocus),
                trailingIcon = Icons.Default.Refresh,
            )
            is LoadStatus.Empty -> Text(
                text = SignedInDevicesCopy.EMPTY,
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.TextSecondary,
            )
            is LoadStatus.Loaded -> state.devices.forEachIndexed { index, device ->
                SettingsActionRow(
                    title = device.name,
                    subtitle = device.detail,
                    value = SignedInDevicesCopy.SIGN_OUT,
                    valueColor = Color(0xFFF44336),
                    onClick = { controller.select(device, onSignOutThisDevice) },
                    modifier = if (index == 0) Modifier.focusRequester(firstFocus) else Modifier,
                    trailingIcon = Icons.AutoMirrored.Filled.Logout,
                )
            }
        }
    }

    state.pendingRevoke?.let { device ->
        SignOutDeviceConfirmDialog(
            device = device,
            busy = state.revoking,
            error = state.revokeError,
            onConfirm = { controller.confirmRevoke(onSignOutThisDevice) },
            onDismiss = controller::cancelRevoke,
        )
    }
}

/** E2 on TV, same shape as AccountSignOutConfirmationDialog: Cancel pre-focused, Back cancels, never confirms. */
@Composable
private fun SignOutDeviceConfirmDialog(
    device: SignedInDevice,
    busy: Boolean,
    error: String?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val cancelFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { cancelFocusRequester.requestFocus() } }

    NuvioDialog(
        onDismiss = { if (!busy) onDismiss() },
        title = SignedInDevicesCopy.confirmTitle(device.name),
        subtitle = listOfNotNull(SignedInDevicesCopy.CONFIRM_BODY, error).joinToString("\n\n"),
        suppressFirstKeyUp = false,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
            ) {
                // Neither button is disabled while busy: a disabled focused button would drop D-pad focus.
                Button(
                    onClick = { if (!busy) onDismiss() },
                    modifier = Modifier.weight(1f).focusRequester(cancelFocusRequester),
                    colors = ButtonDefaults.colors(
                        containerColor = NuvioTheme.colors.BackgroundCard,
                        contentColor = NuvioTheme.colors.TextPrimary,
                    ),
                ) { Text(SignedInDevicesCopy.CANCEL) }
                Button(
                    onClick = { if (!busy) onConfirm() },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.colors(
                        containerColor = NuvioPrimitives.red600.copy(alpha = 0.25f),
                        contentColor = Color(0xFFF44336),
                    ),
                ) { Text(if (busy) "Signing out…" else SignedInDevicesCopy.SIGN_OUT) }
            }
        }
    }
}
