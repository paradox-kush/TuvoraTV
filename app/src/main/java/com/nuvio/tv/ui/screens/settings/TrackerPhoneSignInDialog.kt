package com.nuvio.tv.ui.screens.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.trackersync.PhoneLoginState
import com.nuvio.tv.core.trackersync.TrackerKind
import com.nuvio.tv.core.trackersync.TrackerSignInCopy
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.theme.NuvioTheme

/**
 * "Sign in from your phone" for Trakt / Simkl: the TV shows a code and QR for tuvora.co/link/tracker (the same QR /
 * code / countdown layout as the tracker's own device-code dialog); the phone signs in to Tuvora and the tracker, and
 * the tokens come back here. Ends in Signed in (the viewer closes it with Done — nothing leaves by itself, DR-12/DR-50)
 * or Failed with what happened and Retry (DR-46). The wait runs only while this dialog is on screen and the app is
 * started: it stops on ON_STOP and when the dialog leaves, and restarts on ON_START if it was cut short.
 */
@Composable
internal fun TrackerPhoneSignInDialog(
    kind: TrackerKind,
    logo: Painter,
    logoContentDescription: String,
    state: PhoneLoginState,
    onVisible: () -> Unit,
    onHidden: () -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val visible by rememberUpdatedState(onVisible)
    val hidden by rememberUpdatedState(onHidden)
    val close by rememberUpdatedState(onClose)
    DisposableEffect(lifecycleOwner, kind) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> visible()
                Lifecycle.Event.ON_STOP -> hidden()
                else -> Unit
            }
        }
        // Adding the observer replays ON_START when the screen is already started: that is the first start.
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            close()
        }
    }

    NuvioDialog(
        onDismiss = onClose,
        title = TrackerSignInCopy.phoneTitle(kind),
        width = 720.dp,
        titleTextAlign = TextAlign.Center,
        suppressFirstKeyUp = false
    ) {
        when (state) {
            is PhoneLoginState.SignedIn -> {
                Text(
                    text = TrackerSignInCopy.phoneSignedIn(kind),
                    style = MaterialTheme.typography.titleLarge,
                    color = NuvioTheme.colors.TextPrimary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                SettingsDialogActionRow(horizontalAlignment = Alignment.CenterHorizontally) {
                    SettingsDialogActionButton(text = TrackerSignInCopy.PHONE_DONE, onClick = onClose, primary = true)
                }
            }
            else -> {
                val waiting = state as? PhoneLoginState.Waiting
                val failure = (state as? PhoneLoginState.Failed)?.let { TrackerSignInCopy.phoneFailure(it.reason) }
                TrackingDeviceAuthContent(
                    providerName = kind.name.lowercase().replaceFirstChar { it.uppercase() },
                    logo = logo,
                    logoContentDescription = logoContentDescription,
                    qrContentDescription = TrackerSignInCopy.phoneTitle(kind),
                    instruction = TrackerSignInCopy.phoneInstruction(kind),
                    userCode = waiting?.code,
                    displayUrl = waiting?.shortUrl,
                    // The approve page with the code. It carries no token.
                    qrUrl = waiting?.url,
                    expiresAtEpochMs = waiting?.deadlineEpochMs,
                    isLoading = state is PhoneLoginState.Starting || state is PhoneLoginState.Idle,
                    isPolling = waiting != null,
                    credentialsConfigured = true,
                    statusMessage = if (waiting != null) TrackerSignInCopy.PHONE_WAITING else TrackerSignInCopy.PHONE_STARTING,
                    errorMessage = failure,
                    missingCredentialsMessage = "",
                    // Failed has no code, so the content's own Retry (no code yet) starts a new wait.
                    onStartConnection = onRetry,
                    onRetryPolling = onRetry,
                    onDismiss = onClose
                )
            }
        }
    }
}
