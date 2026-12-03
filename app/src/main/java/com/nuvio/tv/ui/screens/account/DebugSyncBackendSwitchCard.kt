@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.account

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.network.SYNC_BACKEND_NUVIO_ID
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.settings.SettingsToggleRow
import com.nuvio.tv.ui.theme.NuvioTheme

@Composable
fun DebugSyncBackendSwitchCard(
    uiState: AccountUiState,
    requireConfirmation: Boolean,
    modifier: Modifier = Modifier,
    onSwitchBackend: () -> Unit,
) {
    if (!uiState.debugBackendSwitchEnabled) return

    val isNuvioSelected = uiState.syncBackendId == SYNC_BACKEND_NUVIO_ID
    val targetBackendName = if (isNuvioSelected) "Hosted" else "Tuvora"
    var showConfirm by remember { mutableStateOf(false) }

    fun requestSwitch() {
        if (uiState.isDebugBackendSwitching) return
        if (requireConfirmation) {
            showConfirm = true
        } else {
            onSwitchBackend()
        }
    }

    // Upstream's settings toggle row: one focus target (the row), its pill shows the state. The old
    // card held a second, separately focusable Switch inside a focusable card (DR-12: one target per card).
    // Stays enabled while switching so focus never drops; requestSwitch() ignores presses meanwhile.
    SettingsToggleRow(
        title = stringResource(R.string.account_sync_backend_label),
        subtitle = when {
            uiState.isDebugBackendSwitching -> stringResource(R.string.debug_backend_switching)
            !uiState.debugBackendSwitchError.isNullOrBlank() -> uiState.debugBackendSwitchError
            else -> uiState.syncBackendName
        },
        checked = isNuvioSelected,
        onToggle = ::requestSwitch,
        modifier = modifier,
    )

    if (showConfirm) {
        NuvioDialog(
            onDismiss = { showConfirm = false },
            title = stringResource(R.string.debug_backend_switch_confirm_title),
            subtitle = stringResource(R.string.debug_backend_switch_confirm_message, targetBackendName),
            suppressFirstKeyUp = false,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = { showConfirm = false },
                    colors = ButtonDefaults.colors(
                        containerColor = NuvioTheme.colors.BackgroundCard,
                        contentColor = NuvioTheme.colors.TextPrimary,
                    ),
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
                Button(
                    onClick = {
                        showConfirm = false
                        onSwitchBackend()
                    },
                    enabled = !uiState.isDebugBackendSwitching,
                    colors = ButtonDefaults.colors(
                        containerColor = NuvioTheme.colors.FocusBackground,
                        contentColor = NuvioTheme.colors.TextPrimary,
                    ),
                ) {
                    Text(stringResource(R.string.action_switch))
                }
            }
        }
    }
}
