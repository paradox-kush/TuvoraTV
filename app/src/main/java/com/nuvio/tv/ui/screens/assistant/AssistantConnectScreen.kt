@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.assistant

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.internal.chat.AssistantChatController
import com.nuvio.tv.core.assistant.internal.pairing.PairingCountdown
import com.nuvio.tv.core.assistant.internal.pairing.PairingUi
import com.nuvio.tv.core.assistant.internal.pairing.TvPairingController
import com.nuvio.tv.core.qr.QrCodeGenerator
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.screens.settings.SettingsActionRow
import com.nuvio.tv.ui.screens.settings.SettingsGroupCard
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

/**
 * Connect your ChatGPT plan (PATTERN §4.5), full screen, modelled on `AuthQrSignInScreen`: the steps and the two
 * other ways on the left, the QR, code, TV name and countdown on the right. A fresh [TvPairingController] per visit;
 * its poll runs only while the screen is RESUMED (`repeatOnLifecycle`), and leaving cancels the code on the relay.
 * Every state ends: Expired, LostTouch, CreateFailed, Refused and NotEligible each offer their one way on, focused.
 */
@Composable
internal fun AssistantConnectScreen(chat: AssistantChatController, newPairing: () -> TvPairingController, clock: () -> Long) {
    val pairing = remember { newPairing() }
    val ui by pairing.state.collectAsState()
    var deadEnd by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current

    LaunchedEffect(pairing) { pairing.start() }
    LaunchedEffect(pairing, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { pairing.pollWhileVisible() }
    }
    // Back, the panel closing, or the app leaving: the relay forgets the code (a delivered one is already gone).
    DisposableEffect(pairing) { onDispose { pairing.leave() } }

    // Back to the panel's first-run text; nothing was connected.
    val back: () -> Unit = { if (deadEnd) deadEnd = false else chat.pairingClosed() }
    Box(modifier = Modifier.fillMaxSize().background(NuvioTheme.colors.Background).assistantBackKey(back)) {
        if (deadEnd) DeadEndScreen(onBack = back) else PairingScreen(ui, pairing, clock, onNoDevice = { deadEnd = true }, onBack = back)
    }
}

@Composable
private fun PairingScreen(ui: PairingUi, pairing: TvPairingController, clock: () -> Long, onNoDevice: () -> Unit, onBack: () -> Unit) {
    val firstRow = remember { FocusRequester() }
    val action = remember { FocusRequester() }
    var showComputerSteps by remember { mutableStateOf(false) }
    val showing = ui as? PairingUi.Showing
    // The one way on takes focus in a terminal state; otherwise the first row, so the screen is never D-pad dead.
    val terminal = ui is PairingUi.Expired || ui is PairingUi.LostTouch || ui is PairingUi.CreateFailed ||
        ui is PairingUi.Refused || ui is PairingUi.NotEligible
    LaunchedEffect(ui::class) {
        if (!(if (terminal) action.landFocus() else false)) firstRow.landFocus()
    }

    Row(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(start = AssistantSafeHorizontal, end = NuvioTheme.spacing.xxl, top = AssistantSafeVertical, bottom = AssistantSafeVertical),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = AssistantCopy.CONNECT_TITLE,
                style = MaterialTheme.typography.displayMedium.copy(fontWeight = FontWeight.SemiBold),
                color = NuvioTheme.colors.TextPrimary,
            )
            Spacer(modifier = Modifier.height(NuvioTheme.spacing.xl))
            ConnectStep(1, AssistantCopy.CONNECT_STEP_1)
            Spacer(modifier = Modifier.height(NuvioTheme.spacing.md))
            ConnectStep(2, AssistantCopy.CONNECT_STEP_2)
            Spacer(modifier = Modifier.height(NuvioTheme.spacing.md))
            ConnectStep(3, AssistantCopy.CONNECT_STEP_3)
            Spacer(modifier = Modifier.height(NuvioTheme.spacing.xl))
            SettingsGroupCard {
                SettingsActionRow(
                    title = AssistantCopy.CONNECT_COMPUTER,
                    subtitle = if (showComputerSteps && showing != null) AssistantCopy.connectOnComputer(showing.code) else null,
                    leadingIcon = Icons.Default.Computer,
                    onClick = { showComputerSteps = !showComputerSteps },
                    modifier = Modifier.focusRequester(firstRow),
                )
                SettingsActionRow(
                    title = AssistantCopy.CONNECT_NO_DEVICE,
                    subtitle = null,
                    leadingIcon = Icons.Default.PhoneAndroid,
                    onClick = onNoDevice,
                )
            }
        }
        val paneBorder = NuvioTheme.colors.Border
        Column(
            modifier = Modifier
                .width(380.dp)
                .fillMaxHeight()
                .background(NuvioTheme.colors.BackgroundElevated)
                .drawBehind { drawLine(color = paneBorder, start = Offset(0f, 0f), end = Offset(0f, size.height), strokeWidth = 1.dp.toPx()) }
                .padding(horizontal = NuvioTheme.spacing.xxl, vertical = AssistantSafeVertical),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            when (ui) {
                is PairingUi.Showing -> ShowingCode(ui, clock)
                PairingUi.Creating -> Working(AssistantCopy.MAKING_CODE, null)
                PairingUi.Connecting, is PairingUi.Connected -> Working(AssistantCopy.CONNECTING, AssistantCopy.CONNECTING_BODY)
                PairingUi.Expired -> Ended(AssistantCopy.CODE_EXPIRED, AssistantCopy.NEW_CODE, pairing::newCode, action)
                PairingUi.Refused -> Ended(AssistantCopy.REFUSED, AssistantCopy.NEW_CODE, pairing::newCode, action)
                PairingUi.LostTouch -> Ended(AssistantCopy.LOST_TOUCH, AssistantCopy.RETRY, pairing::retry, action)
                is PairingUi.CreateFailed -> Ended(AssistantCopy.createFailed(ui.reason), AssistantCopy.RETRY, pairing::retry, action)
                PairingUi.NotEligible -> Ended(
                    AssistantCopy.failureTitle(FailureCopy.E1_NOT_ELIGIBLE) + "\n\n" + AssistantCopy.failureBody(FailureCopy.E1_NOT_ELIGIBLE, null),
                    AssistantCopy.BACK,
                    onBack,
                    action,
                )
            }
        }
    }
}

/** The QR, the code, the TV's name and "Good for 4:32", ticked once a second on this TV's clock (no network). */
@Composable
private fun ShowingCode(showing: PairingUi.Showing, clock: () -> Long) {
    var remainingMs by remember(showing) { mutableLongStateOf(PairingCountdown.remainingMs(showing.expiresAtLocalMs, clock())) }
    LaunchedEffect(showing) {
        while (remainingMs > 0) {
            delay(PairingCountdown.nextTickMs(remainingMs))
            remainingMs = PairingCountdown.remainingMs(showing.expiresAtLocalMs, clock())
        }
    }
    AssistantQrCode(url = showing.qrUrl, size = 220.dp)
    Spacer(modifier = Modifier.height(NuvioTheme.spacing.lg))
    Text(
        text = AssistantCopy.code(showing.code),
        style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 2.sp),
        color = NuvioTheme.colors.TextPrimary,
    )
    Spacer(modifier = Modifier.height(NuvioTheme.spacing.xs))
    Text(text = showing.tvName, style = MaterialTheme.typography.titleMedium, color = NuvioTheme.colors.TextSecondary)
    Spacer(modifier = Modifier.height(NuvioTheme.spacing.md))
    Text(
        text = AssistantCopy.goodFor(PairingCountdown.format(remainingMs)),
        style = MaterialTheme.typography.titleLarge,
        color = NuvioTheme.colors.Secondary,
    )
}

@Composable
private fun Working(title: String, body: String?) {
    LoadingIndicator(modifier = Modifier.size(48.dp))
    Spacer(modifier = Modifier.height(NuvioTheme.spacing.lg))
    Text(text = title, style = MaterialTheme.typography.titleLarge, color = NuvioTheme.colors.TextPrimary, textAlign = TextAlign.Center)
    if (body != null) {
        Spacer(modifier = Modifier.height(NuvioTheme.spacing.sm))
        Text(text = body, style = MaterialTheme.typography.bodyLarge, color = NuvioTheme.colors.TextSecondary, textAlign = TextAlign.Center)
    }
}

/** A terminal state: what happened, and its one way on, focused. Never a spinner. */
@Composable
private fun Ended(message: String, label: String, onClick: () -> Unit, focus: FocusRequester) {
    Box(
        modifier = Modifier
            .size(160.dp)
            .clip(RoundedCornerShape(NuvioTheme.radii.sm))
            .background(NuvioTheme.colors.BackgroundCard)
            .border(NuvioTheme.spacing.hairline, NuvioTheme.colors.Border, RoundedCornerShape(NuvioTheme.radii.sm)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(imageVector = Icons.Default.QrCode2, contentDescription = null, tint = NuvioTheme.colors.TextDisabled, modifier = Modifier.size(72.dp))
    }
    Spacer(modifier = Modifier.height(NuvioTheme.spacing.lg))
    Text(text = message, style = MaterialTheme.typography.titleMedium, color = NuvioTheme.colors.TextPrimary, textAlign = TextAlign.Center)
    Spacer(modifier = Modifier.height(NuvioTheme.spacing.lg))
    AssistantButton(label = label, onClick = onClick, primary = true, modifier = Modifier.focusRequester(focus))
}

@Composable
private fun ConnectStep(number: Int, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(NuvioTheme.colors.BackgroundCard)
                .border(NuvioTheme.spacing.hairline, NuvioTheme.colors.Border, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = number.toString(),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = NuvioTheme.colors.Secondary,
            )
        }
        Spacer(modifier = Modifier.width(NuvioTheme.spacing.lg))
        AssistantBodyText(
            text = text,
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Normal),
            color = NuvioTheme.colors.TextPrimary,
        )
    }
}

/** The app's own QR renderer on the white tile the sign-in screen uses. */
@Composable
private fun AssistantQrCode(url: String, size: Dp) {
    val bitmap = remember(url) { runCatching { QrCodeGenerator.generate(url, 420, margin = 1) }.getOrNull() }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = stringResource(R.string.cd_qr_code),
            modifier = Modifier
                .size(size)
                .background(Color.White, RoundedCornerShape(NuvioTheme.radii.sm))
                .padding(NuvioTheme.spacing.sm),
            contentScale = ContentScale.Fit,
        )
    } else {
        Box(modifier = Modifier.size(size))
    }
}

/** §4.5: the honest dead end, for a household with no phone or computer running Tuvora. */
@Composable
private fun DeadEndScreen(onBack: () -> Unit) {
    val backFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { backFocus.landFocus() }
    Row(
        modifier = Modifier.fillMaxSize().padding(horizontal = AssistantSafeHorizontal, vertical = AssistantSafeVertical),
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xxxl),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = AssistantCopy.DEAD_END_TITLE,
                style = MaterialTheme.typography.displayMedium.copy(fontWeight = FontWeight.SemiBold),
                color = NuvioTheme.colors.TextPrimary,
            )
            Spacer(modifier = Modifier.height(NuvioTheme.spacing.lg))
            Text(
                text = AssistantCopy.DEAD_END_BODY,
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Normal),
                color = NuvioTheme.colors.TextSecondary,
            )
            Spacer(modifier = Modifier.height(NuvioTheme.spacing.xxl))
            AssistantButton(label = AssistantCopy.BACK, onClick = onBack, modifier = Modifier.widthIn(min = 160.dp).focusRequester(backFocus))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            AssistantQrCode(url = AssistantCopy.DOWNLOAD_URL, size = 220.dp)
            Spacer(modifier = Modifier.height(NuvioTheme.spacing.md))
            Text(text = AssistantCopy.DEAD_END_LINK, style = MaterialTheme.typography.titleMedium, color = NuvioTheme.colors.TextSecondary)
        }
    }
}
