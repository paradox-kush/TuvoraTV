@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.account

import com.nuvio.tv.ui.theme.NuvioTheme

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.ui.components.BrandWordmark
import com.nuvio.tv.ui.components.QrHandOffDialog
import com.nuvio.tv.ui.components.RestoreFocusOnClose
import com.nuvio.tv.ui.components.rememberExternalLinkOpener
import com.nuvio.tv.ui.components.SkeletonBar
import com.nuvio.tv.ui.components.rememberShimmerBrush
import com.nuvio.tv.ui.screens.detail.requestFocusAfterFrames
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay

private val AuthTextPrimary = Color(0xFFF5F7F8)
private val AuthTextSecondary = Color(0xFF969CA3)
private val AuthPaneBackground = Color.White.copy(alpha = 0.022f)
private val AuthPaneBorder = Color.White.copy(alpha = 0.07f)
private val AuthSecondaryButtonBackground = Color.White.copy(alpha = 0.05f)
private val AuthSecondaryButtonBorder = Color.White.copy(alpha = 0.09f)

@Composable
fun AuthQrSignInScreen(
    onBackPress: () -> Unit = {},
    onContinue: (() -> Unit)? = null,
    // Required (B71): a silent {} default left first-run "Sign in with email" dead. Null hides the
    // button (self-hosted builds are QR-only).
    onNavigateToEmailSignIn: (() -> Unit)?,
    viewModel: AccountViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val fullAccount = uiState.authState as? AuthState.FullAccount
    val isSignedIn = fullAccount != null
    val isOnboardingMode = onContinue != null
    val isApproved = remember(uiState.qrLoginStatus) {
        uiState.qrLoginStatus?.contains("approved", ignoreCase = true) == true
    }
    var onboardingTransitionHandled by remember(isOnboardingMode) { mutableStateOf(false) }
    var exitRequested by remember { mutableStateOf(false) }
    var showSignOutConfirmation by remember { mutableStateOf(false) }

    fun leaveAuthScreen() {
        exitRequested = true
        viewModel.clearQrLoginSession()
        onBackPress()
    }

    fun continueFromAuthScreen() {
        exitRequested = true
        if (onContinue != null && !isSignedIn) {
            viewModel.signOut()
        }
        viewModel.clearQrLoginSession()
        if (onContinue != null) {
            onContinue()
        } else {
            onBackPress()
        }
    }

    BackHandler {
        leaveAuthScreen()
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.clearQrLoginSession()
        }
    }

    LaunchedEffect(uiState.authState, isSignedIn, uiState.qrLoginCode, uiState.isLoading, uiState.error, exitRequested) {
        if (
            !BuildConfig.SELF_HOSTED &&
            !exitRequested &&
            uiState.authState !is AuthState.Loading &&
            !isSignedIn &&
            uiState.qrLoginCode.isNullOrBlank() &&
            uiState.error.isNullOrBlank() &&
            !uiState.isLoading
        ) {
            viewModel.startQrLogin()
        }
    }

    LaunchedEffect(isSignedIn) {
        if (!BuildConfig.SELF_HOSTED && isSignedIn && !uiState.qrLoginCode.isNullOrBlank()) {
            viewModel.clearQrLoginSession()
        }
    }

    LaunchedEffect(isApproved, uiState.isLoading) {
        if (!BuildConfig.SELF_HOSTED && isApproved && !uiState.isLoading) {
            viewModel.exchangeQrLogin()
        }
    }

    LaunchedEffect(isOnboardingMode, isSignedIn) {
        if (!isOnboardingMode || onboardingTransitionHandled) return@LaunchedEffect
        if (isSignedIn) {
            onboardingTransitionHandled = true
            exitRequested = true
            viewModel.clearQrLoginSession()
            onContinue.invoke()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .authGradientBackground()
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize(),
        ) {
            AuthQrBrandPanel(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(start = 56.dp, end = 56.dp),
                isSignedIn = isSignedIn,
                fullAccount = fullAccount,
                selfHosted = BuildConfig.SELF_HOSTED,
                emailSignInAvailable = onNavigateToEmailSignIn != null
            )

            AuthQrLoginPane(
                modifier = Modifier
                    .width(460.dp)
                    .fillMaxHeight()
                    .background(AuthPaneBackground)
                    .drawBehind {
                        drawLine(
                            color = AuthPaneBorder,
                            start = Offset(0f, 0f),
                            end = Offset(0f, size.height),
                            strokeWidth = 1.dp.toPx()
                        )
                    },
                uiState = uiState,
                isSignedIn = isSignedIn,
                isOnboardingMode = isOnboardingMode,
                selfHosted = BuildConfig.SELF_HOSTED,
                onSignIn = viewModel::signIn,
                onRefreshOrSignOut = {
                    if (isSignedIn) {
                        showSignOutConfirmation = true
                    } else {
                        viewModel.startQrLogin()
                    }
                },
                onBackOrContinue = {
                    if (isOnboardingMode) {
                        continueFromAuthScreen()
                    } else {
                        leaveAuthScreen()
                    }
                },
                onNavigateToEmailSignIn = onNavigateToEmailSignIn
            )
        }
    }

    if (showSignOutConfirmation) {
        AccountSignOutConfirmationDialog(
            onConfirm = {
                viewModel.signOut()
                showSignOutConfirmation = false
            },
            onDismiss = { showSignOutConfirmation = false }
        )
    }
}

@Composable
private fun AuthQrBrandPanel(
    modifier: Modifier,
    isSignedIn: Boolean,
    fullAccount: AuthState.FullAccount?,
    selfHosted: Boolean,
    emailSignInAvailable: Boolean
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.Center
    ) {
        Image(
            painter = painterResource(id = R.drawable.app_logo_wordmark),
            contentDescription = stringResource(R.string.cd_nuvio),
            modifier = Modifier.height(60.dp),
            contentScale = ContentScale.Fit
        )
        Spacer(modifier = Modifier.height(32.dp))
        Text(
            text = stringResource(R.string.auth_qr_tagline),
            modifier = Modifier.widthIn(max = 440.dp),
            style = MaterialTheme.typography.displayLarge.copy(
                color = AuthTextPrimary,
                fontSize = 40.sp,
                lineHeight = 45.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
        Spacer(modifier = Modifier.height(18.dp))
        Text(
            text = if (isSignedIn) {
                stringResource(R.string.auth_qr_connected)
            } else if (selfHosted) {
                stringResource(R.string.auth_email_hint)
            } else {
                // UX81: never "QR-only" next to a "Sign in with email" button.
                when (AuthQrCopyPolicy.phoneHint(emailSignInAvailable)) {
                    AuthQrCopyPolicy.PhoneHint.SCAN_OR_EMAIL -> stringResource(R.string.auth_qr_phone_hint_scan_or_email)
                    AuthQrCopyPolicy.PhoneHint.SCAN_ONLY -> stringResource(R.string.auth_qr_phone_hint_scan_only)
                }
            },
            modifier = Modifier.widthIn(max = 400.dp),
            style = MaterialTheme.typography.bodyLarge.copy(
                color = AuthTextSecondary,
                fontSize = 17.sp,
                lineHeight = 26.sp,
                fontWeight = FontWeight.Normal
            )
        )
        if (isSignedIn && fullAccount != null) {
            Spacer(modifier = Modifier.height(24.dp))
            Text(
                text = fullAccount.email,
                style = MaterialTheme.typography.titleMedium,
                color = Color(0xFF7CFF9B)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = fullAccount.userId,
                style = MaterialTheme.typography.bodySmall,
                color = AuthTextSecondary
            )
        }
    }
}

@Composable
private fun AuthQrLoginPane(
    modifier: Modifier,
    uiState: AccountUiState,
    isSignedIn: Boolean,
    isOnboardingMode: Boolean,
    selfHosted: Boolean,
    onSignIn: (String, String) -> Unit,
    onRefreshOrSignOut: () -> Unit,
    onBackOrContinue: () -> Unit,
    onNavigateToEmailSignIn: (() -> Unit)?
) {
    // Default focus to "Continue without account" during onboarding so it's reachable
    // immediately (otherwise focus lands on the inline "Terms" link and is awkward to escape).
    val continueFocus = remember { FocusRequester() }
    LaunchedEffect(isOnboardingMode, isSignedIn) {
        if (isOnboardingMode && !isSignedIn) {
            runCatching { continueFocus.requestFocus() }
        }
    }
    Column(
        modifier = modifier
            .padding(horizontal = 48.dp)
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = if (isSignedIn) {
                stringResource(R.string.auth_qr_synced_data)
            } else if (selfHosted) {
                stringResource(R.string.auth_email_instruction)
            } else {
                // UX86: "enter the short code" only when a short code is actually shown.
                when (
                    AuthQrCopyPolicy.instruction(
                        AuthQrCopyPolicy.manualCode(uiState.qrLoginVerificationUri, uiState.qrLoginUserCode)
                    )
                ) {
                    AuthQrCopyPolicy.Instruction.SCAN_OR_ENTER_CODE -> stringResource(R.string.auth_qr_scan_instruction)
                    AuthQrCopyPolicy.Instruction.SCAN_ONLY -> stringResource(R.string.auth_qr_scan_only_instruction)
                }
            },
            style = MaterialTheme.typography.bodyLarge.copy(
                color = AuthTextSecondary,
                fontSize = 15.sp,
                lineHeight = 21.sp
            ),
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(28.dp))

        if (isSignedIn && !isOnboardingMode) {
            AccountConnectedStatsStrip(
                stats = uiState.connectedStats,
                isLoading = uiState.isStatsLoading
            )
        } else if (isSignedIn && isOnboardingMode) {
            StatusPill(
                text = stringResource(R.string.auth_qr_finishing),
                containerColor = AuthSecondaryButtonBackground,
                contentColor = AuthTextSecondary
            )
        } else if (selfHosted) {
            AuthEmailLoginForm(
                uiState = uiState,
                onSignIn = onSignIn
            )
        } else {
            AuthQrCodeBlock(uiState = uiState)
        }

        Spacer(modifier = Modifier.height(28.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isSignedIn || !selfHosted) {
                Button(
                    onClick = onRefreshOrSignOut,
                    enabled = !uiState.isLoading,
                    colors = ButtonDefaults.colors(
                        containerColor = AuthSecondaryButtonBackground,
                        focusedContainerColor = NuvioTheme.colors.Secondary,
                        contentColor = AuthTextPrimary,
                        focusedContentColor = NuvioTheme.colors.OnSecondary,
                        disabledContainerColor = AuthSecondaryButtonBackground.copy(alpha = 0.45f)
                    ),
                    border = ButtonDefaults.border(
                        border = androidx.tv.material3.Border(
                            border = androidx.compose.foundation.BorderStroke(1.dp, AuthSecondaryButtonBorder),
                            shape = RoundedCornerShape(16.dp)
                        )
                    )
                ) {
                    Text(
                        when {
                            isSignedIn -> stringResource(R.string.account_sign_out)
                            uiState.isLoading -> stringResource(R.string.auth_qr_please_wait)
                            else -> stringResource(R.string.auth_qr_refresh)
                        }
                    )
                }
            }
            Button(
                onClick = onBackOrContinue,
                modifier = Modifier.focusRequester(continueFocus),
                colors = ButtonDefaults.colors(
                    containerColor = AuthSecondaryButtonBackground,
                    focusedContainerColor = NuvioTheme.colors.Secondary,
                    contentColor = AuthTextPrimary,
                    focusedContentColor = NuvioTheme.colors.OnSecondary
                ),
                border = ButtonDefaults.border(
                    border = androidx.tv.material3.Border(
                        border = androidx.compose.foundation.BorderStroke(1.dp, AuthSecondaryButtonBorder),
                        shape = RoundedCornerShape(16.dp)
                    )
                )
            ) {
                Text(
                    if (isOnboardingMode) {
                        if (isSignedIn) stringResource(R.string.auth_qr_continue) else stringResource(R.string.auth_qr_continue_without_account)
                    } else {
                        stringResource(R.string.auth_qr_back)
                    }
                )
            }
        }
        // Escape hatch to the email screen (Sign In + Create Account); QR stays primary.
        // Own full-width row; the pane now scrolls (verticalScroll) so this can't clip off-screen.
        if (!isSignedIn && onNavigateToEmailSignIn != null) {
            Spacer(modifier = Modifier.height(NuvioTheme.spacing.md))
            Button(
                onClick = onNavigateToEmailSignIn,
                colors = ButtonDefaults.colors(
                    containerColor = AuthSecondaryButtonBackground,
                    focusedContainerColor = NuvioTheme.colors.Secondary,
                    contentColor = AuthTextPrimary,
                    focusedContentColor = NuvioTheme.colors.OnSecondary
                ),
                border = ButtonDefaults.border(
                    border = androidx.tv.material3.Border(
                        border = androidx.compose.foundation.BorderStroke(1.dp, AuthSecondaryButtonBorder),
                        shape = RoundedCornerShape(16.dp)
                    )
                )
            ) {
                Text(stringResource(R.string.auth_qr_email_sign_in))
            }
        }
    }
}

@Composable
private fun AuthEmailLoginForm(
    uiState: AccountUiState,
    onSignIn: (String, String) -> Unit
) {
    var email by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    val canSignIn = email.isNotBlank() && password.isNotBlank() && !uiState.isLoading
    val submit = {
        if (canSignIn) {
            onSignIn(email.trim(), password)
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
    ) {
        InputField(
            value = email,
            onValueChange = { email = it },
            placeholder = stringResource(R.string.auth_email_placeholder),
            keyboardType = KeyboardType.Email,
            imeAction = ImeAction.Next
        )
        InputField(
            value = password,
            onValueChange = { password = it },
            placeholder = stringResource(R.string.auth_password_placeholder),
            keyboardType = KeyboardType.Password,
            isPassword = true,
            imeAction = ImeAction.Done,
            onImeAction = submit
        )
        Button(
            onClick = submit,
            enabled = canSignIn,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.colors(
                // Primary action: the accent, a step brighter when focused (White theme: E0E0E0 -> F5F5F5).
                containerColor = NuvioTheme.colors.SecondaryVariant,
                focusedContainerColor = NuvioTheme.colors.Secondary,
                contentColor = NuvioTheme.colors.OnSecondaryVariant,
                focusedContentColor = NuvioTheme.colors.OnSecondary,
                disabledContainerColor = Color.White.copy(alpha = 0.12f),
                disabledContentColor = AuthTextPrimary.copy(alpha = 0.58f)
            ),
            shape = ButtonDefaults.shape(RoundedCornerShape(16.dp))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (uiState.isLoading) {
                        stringResource(R.string.auth_email_signing_in)
                    } else {
                        stringResource(R.string.auth_email_sign_in)
                    },
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )
            }
        }
        AuthTermsAcknowledgement()
        uiState.error?.takeIf { it.isNotBlank() }?.let { error ->
            StatusPill(
                text = error,
                containerColor = Color(0x33C62828),
                contentColor = Color(0xFFFF6E6E)
            )
        }
    }
}

@Composable
private fun AuthQrCodeBlock(
    uiState: AccountUiState
) {
    val qrBitmap = remember(uiState.qrLoginBitmap) { uiState.qrLoginBitmap?.asImageBitmap() }
    if (qrBitmap != null) {
        Image(
            bitmap = qrBitmap,
            contentDescription = stringResource(R.string.cd_qr_login),
            modifier = Modifier
                .size(206.dp)
                .background(Color.White, RoundedCornerShape(8.dp))
                .padding(8.dp),
            contentScale = ContentScale.Fit
        )
    } else {
        Box(
            modifier = Modifier
                .size(206.dp)
                .background(AuthSecondaryButtonBackground, RoundedCornerShape(8.dp))
                .border(1.dp, AuthSecondaryButtonBorder, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (uiState.isLoading) stringResource(R.string.auth_qr_generating) else stringResource(R.string.auth_qr_unavailable),
                color = AuthTextSecondary,
                textAlign = TextAlign.Center
            )
        }
    }

    // UX86: only a short user_code is typeable; the long session code is never offered.
    val manualCode = AuthQrCopyPolicy.manualCode(uiState.qrLoginVerificationUri, uiState.qrLoginUserCode)
    AuthQrManualCodeDetails(
        verificationUri = manualCode?.verificationUri,
        qrLoginCode = manualCode?.code,
        expiresAtMillis = uiState.qrLoginExpiresAtMillis,
        isLoading = uiState.isLoading
    )

    Spacer(modifier = Modifier.height(12.dp))
    AuthTermsAcknowledgement()

    val statusText = uiState.error ?: uiState.qrLoginStatus
    if (!statusText.isNullOrBlank()) {
        Spacer(modifier = Modifier.height(14.dp))
        if (uiState.error != null) {
            StatusPill(
                text = statusText,
                containerColor = Color(0x33C62828),
                contentColor = Color(0xFFFF6E6E)
            )
        } else {
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = AuthTextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun AuthQrManualCodeDetails(
    verificationUri: String?,
    qrLoginCode: String?,
    expiresAtMillis: Long?,
    isLoading: Boolean
) {
    val displayUri = verificationUri?.takeIf { it.isNotBlank() }
    val displayCode = qrLoginCode?.takeIf { it.isNotBlank() }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (displayUri != null && displayCode != null) {
            Spacer(modifier = Modifier.height(18.dp))
            Text(
                text = stringResource(R.string.auth_qr_manual_instruction, displayVerificationUri(displayUri)),
                style = MaterialTheme.typography.bodyMedium,
                color = AuthTextSecondary,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = formatDeviceLoginCode(displayCode),
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontSize = if (displayCode.length == 6) 24.sp else 14.sp,
                    letterSpacing = if (displayCode.length == 6) 3.sp else 0.sp
                ),
                color = AuthTextPrimary,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            )
            if (expiresAtMillis != null) {
                Spacer(modifier = Modifier.height(6.dp))
                AuthQrExpiresText(expiresAtMillis = expiresAtMillis)
            }
        } else if (isLoading) {
            val shimmerBrush = rememberShimmerBrush(backdropAware = true)
            Spacer(modifier = Modifier.height(18.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(20.dp),
                contentAlignment = Alignment.Center
            ) {
                SkeletonBar(width = 238.dp, height = 12.dp, brush = shimmerBrush, cornerRadius = 6.dp)
            }
            Spacer(modifier = Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(32.dp),
                contentAlignment = Alignment.Center
            ) {
                SkeletonBar(width = 116.dp, height = 22.dp, brush = shimmerBrush, cornerRadius = 8.dp)
            }
            Spacer(modifier = Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(16.dp),
                contentAlignment = Alignment.Center
            ) {
                SkeletonBar(width = 84.dp, height = 8.dp, brush = shimmerBrush, cornerRadius = 4.dp)
            }
        }
    }
}

// Owns the 1 s ticker so only this line recomposes while the code counts down.
@Composable
private fun AuthQrExpiresText(expiresAtMillis: Long) {
    val nowMillis by produceState(initialValue = System.currentTimeMillis(), key1 = expiresAtMillis) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val remainingMillis = (expiresAtMillis - nowMillis).coerceAtLeast(0L)
    Text(
        text = stringResource(R.string.auth_qr_expires, formatDuration(remainingMillis)),
        style = MaterialTheme.typography.bodySmall,
        color = AuthTextSecondary
    )
}

private fun formatDeviceLoginCode(value: String): String =
    if (value.length == 6) "${value.take(3)}-${value.drop(3)}" else value

private fun displayVerificationUri(value: String): String = value
    .removePrefix("https://")
    .removePrefix("http://")
    .trimEnd('/')

@Composable
private fun AuthTermsAcknowledgement() {
    // Many Android TV devices ship no browser: try it, otherwise hand the page off as a QR.
    val openLink = rememberExternalLinkOpener()
    var showTermsQr by remember { mutableStateOf(false) }
    val termsLinkFocusRequester = remember { FocusRequester() }
    // B72: the link goes directly under its sentence. As a Row sibling the wrapped sentence left
    // "Terms" stranded in a column far to the right, reading "…agreement to the" + a stray word.
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = stringResource(R.string.auth_qr_terms_prefix),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium.copy(
                color = AuthTextSecondary,
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
        )
        Spacer(modifier = Modifier.height(2.dp))
        AuthTextLink(
            text = stringResource(R.string.auth_qr_terms_link),
            onClick = { if (!openLink(TUVORA_TERMS_URL)) showTermsQr = true },
            style = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 13.sp,
                lineHeight = 18.sp,
            ),
            color = AuthTextPrimary,
            modifier = Modifier.focusRequester(termsLinkFocusRequester),
        )
    }
    if (showTermsQr) {
        QrHandOffDialog(
            url = TUVORA_TERMS_URL,
            instruction = stringResource(R.string.link_qr_no_browser_instruction),
            onClose = { showTermsQr = false },
        )
    }
    RestoreFocusOnClose(open = showTermsQr, target = termsLinkFocusRequester)
}

@Composable
private fun StatusPill(
    text: String,
    containerColor: Color,
    contentColor: Color
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .border(NuvioTheme.spacing.hairline, NuvioTheme.colors.Border.copy(alpha = 0.35f), RoundedCornerShape(NuvioTheme.radii.md))
            .background(containerColor, RoundedCornerShape(NuvioTheme.radii.md))
            .padding(horizontal = NuvioTheme.spacing.md, vertical = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = contentColor,
            textAlign = TextAlign.Center,
            modifier = Modifier.wrapContentHeight()
        )
    }
}

@Composable
private fun AccountConnectedStatsStrip(
    stats: AccountConnectedStats?,
    isLoading: Boolean
) {
    val values = if (isLoading) {
        listOf("...", "...", "...", "...")
    } else {
        listOf(
            (stats?.addons ?: 0).toString(),
            (stats?.plugins ?: 0).toString(),
            (stats?.library ?: 0).toString(),
            (stats?.watchProgress ?: 0).toString()
        )
    }
    val labels = listOf(
        stringResource(R.string.account_stat_addons),
        stringResource(R.string.account_stat_plugins),
        stringResource(R.string.account_stat_library),
        stringResource(R.string.account_stat_progress)
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(NuvioTheme.spacing.hairline)
                .background(NuvioTheme.colors.Border.copy(alpha = 0.8f))
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            repeat(values.size) { index ->
                AccountStatItem(
                    value = values[index],
                    label = labels[index],
                    modifier = Modifier.weight(1f)
                )
                if (index != values.lastIndex) {
                    Box(
                        modifier = Modifier
                            .height(44.dp)
                            .width(NuvioTheme.spacing.hairline)
                            .background(NuvioTheme.colors.Border.copy(alpha = 0.75f))
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(NuvioTheme.spacing.hairline)
                .background(NuvioTheme.colors.Border.copy(alpha = 0.8f))
        )
    }
}

@Composable
private fun AccountStatItem(
    value: String,
    label: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = NuvioTheme.colors.TextPrimary,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(NuvioTheme.spacing.xxs))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = NuvioTheme.colors.TextSecondary,
            textAlign = TextAlign.Center
        )
    }
}

private fun Modifier.authGradientBackground(): Modifier = drawWithCache {
    val angleRadians = 122.0 * PI / 180.0
    val directionX = sin(angleRadians).toFloat()
    val directionY = (-cos(angleRadians)).toFloat()
    val halfLength = (abs(size.width * directionX) + abs(size.height * directionY)) / 2f
    val center = Offset(size.width / 2f, size.height / 2f)
    val start = Offset(
        x = center.x - directionX * halfLength,
        y = center.y - directionY * halfLength
    )
    val end = Offset(
        x = center.x + directionX * halfLength,
        y = center.y + directionY * halfLength
    )
    val brush = Brush.linearGradient(
        colorStops = arrayOf(
            0f to Color(0xFF21113B),
            0.14f to Color(0xFF21113B),
            0.26f to Color(0xFF1A0E2F),
            0.36f to Color(0xFF130A23),
            0.48f to Color(0xFF0A060F),
            0.60f to Color(0xFF050408),
            0.70f to Color.Black,
            1f to Color.Black
        ),
        start = start,
        end = end
    )
    onDrawBehind {
        drawRect(brush = brush)
    }
}

private fun formatDuration(millis: Long): String {
    val totalSeconds = (millis / 1000).coerceAtLeast(0L)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%02d:%02d".format(minutes, seconds)
}
