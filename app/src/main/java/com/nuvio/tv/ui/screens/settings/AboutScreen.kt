@file:OptIn(ExperimentalTvMaterial3Api::class, ExperimentalFoundationApi::class)

package com.nuvio.tv.ui.screens.settings

import com.nuvio.tv.ui.theme.NuvioTheme

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.R
import com.nuvio.tv.core.build.AppFeaturePolicy
import com.nuvio.tv.ui.components.MemberBrandWordmark
import com.nuvio.tv.ui.components.QrHandOffDialog
import com.nuvio.tv.ui.components.RestoreFocusOnClose
import com.nuvio.tv.ui.components.rememberExternalLinkOpener
import androidx.compose.material.icons.automirrored.filled.OpenInNew

// Fork: permanent Discord invite. On TV this is never opened as a URL - most Android TV devices ship
// no browser at all, so ACTION_VIEW would throw ActivityNotFoundException. It is rendered as a QR for
// the viewer's phone instead, the same way the addon and donate flows hand a URL off the telly.
private const val DISCORD_URL = "https://discord.gg/wFu9T2nS8X"
// Fork (811cde409): Tuvora's own privacy policy, not upstream's nuvio.tv one.
private const val PRIVACY_URL = "https://tuvora.co/privacy"

/** A URL currently shown as a QR hand-off. */
private data class AboutQrLink(val url: String, val instructionRes: Int)

@Composable
fun AboutScreen(
    onNavigateToSupportersContributors: () -> Unit = {},
    onNavigateToLicensesAttributions: () -> Unit = {},
    onBackPress: () -> Unit = {}
) {
    BackHandler { onBackPress() }

    SettingsStandaloneScaffold(
        title = stringResource(R.string.about_title),
        subtitle = stringResource(R.string.about_subtitle)
    ) {
        AboutSettingsContent(
            onNavigateToSupportersContributors = onNavigateToSupportersContributors,
            onNavigateToLicensesAttributions = onNavigateToLicensesAttributions
        )
    }
}

@Composable
fun AboutSettingsContent(
    onNavigateToSupportersContributors: () -> Unit = {},
    onNavigateToLicensesAttributions: () -> Unit = {},
    initialFocusRequester: FocusRequester? = null
) {
    // Fork: support code (Telemetry v2), Discord / privacy / donate links with the no-browser QR fallback.
    val supportCodeViewModel: SupportCodeViewModel = hiltViewModel()
    var qrLink by remember { mutableStateOf<AboutQrLink?>(null) }
    var lastQrOrigin by remember { mutableStateOf<FocusRequester?>(null) }
    val discordFocusRequester = remember { FocusRequester() }
    val privacyFocusRequester = remember { FocusRequester() }
    val donateFocusRequester = remember { FocusRequester() }
    fun showQr(url: String, instructionRes: Int, origin: FocusRequester) {
        lastQrOrigin = origin // focus returns to the row that opened the QR
        qrLink = AboutQrLink(url, instructionRes)
    }
    // Links try the browser first; a TV without one gets the QR hand-off instead of a crash.
    val openLink = rememberExternalLinkOpener()
    fun openLinkFrom(url: String, origin: FocusRequester) {
        if (!openLink(url)) showQr(url, R.string.link_qr_no_browser_instruction, origin)
    }

    val aboutScrollState = rememberScrollState()
    var firstRowFocused by remember { mutableStateOf(false) }
    val firstRowModifier = Modifier.onFocusChanged { firstRowFocused = it.isFocused }
    val defaultBringIntoViewSpec = LocalBringIntoViewSpec.current
    val aboutBringIntoViewSpec = remember(aboutScrollState, defaultBringIntoViewSpec) {
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        object : BringIntoViewSpec {
            override val scrollAnimationSpec = defaultBringIntoViewSpec.scrollAnimationSpec

            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                return if (firstRowFocused && offset + aboutScrollState.value + size <= containerSize) {
                    -aboutScrollState.value.toFloat()
                } else {
                    defaultBringIntoViewSpec.calculateScrollDistance(offset, size, containerSize)
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        SettingsDetailHeader(
            title = stringResource(R.string.about_title),
            subtitle = stringResource(R.string.about_subtitle)
        )

        SettingsGroupCard(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            title = null
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalBringIntoViewSpec provides aboutBringIntoViewSpec) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(aboutScrollState),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CompositionLocalProvider(LocalBringIntoViewSpec provides defaultBringIntoViewSpec) {
                            Spacer(modifier = Modifier.height(NuvioTheme.spacing.xs))

                            MemberBrandWordmark(
                                height = 40.dp,
                                contentDescription = stringResource(R.string.cd_nuvio_logo)
                            )

                            Text(
                                text = stringResource(R.string.about_made_with_love),
                                style = MaterialTheme.typography.labelSmall,
                                color = NuvioTheme.colors.TextSecondary,
                                textAlign = TextAlign.Center
                            )

                            Text(
                                text = stringResource(R.string.about_version, BuildConfig.VERSION_NAME),
                                style = MaterialTheme.typography.labelSmall,
                                color = NuvioTheme.colors.TextSecondary,
                                textAlign = TextAlign.Center
                            )

                            Spacer(modifier = Modifier.height(NuvioTheme.spacing.xxs))

                            // The support code is the first focusable row, so it carries the
                            // scroll-to-top modifier (23d1fe478) that upstream puts on its first row.
                            SupportCodeRow(
                                displayCode = supportCodeViewModel.displayCode,
                                modifier = firstRowModifier
                            )

                            if (AppFeaturePolicy.inAppUpdatesEnabled) {
                                UpdateChannelSettings(initialFocusRequester)
                            }

                            SettingsActionRow(
                                title = stringResource(R.string.about_discord),
                                subtitle = stringResource(R.string.about_discord_subtitle),
                                trailingIcon = Icons.AutoMirrored.Filled.OpenInNew,
                                modifier = Modifier.focusRequester(discordFocusRequester),
                                onClick = {
                                    showQr(DISCORD_URL, R.string.about_discord_qr_instruction, discordFocusRequester)
                                }
                            )

                            SettingsActionRow(
                                title = stringResource(R.string.about_privacy_policy),
                                subtitle = stringResource(R.string.about_privacy_policy_subtitle),
                                trailingIcon = Icons.AutoMirrored.Filled.OpenInNew,
                                modifier = if (!AppFeaturePolicy.inAppUpdatesEnabled && initialFocusRequester != null) {
                                    Modifier.focusRequester(initialFocusRequester)
                                } else {
                                    Modifier
                                }.focusRequester(privacyFocusRequester),
                                onClick = { openLinkFrom(PRIVACY_URL, privacyFocusRequester) }
                            )

                            // Fork (811cde409): upstream's Supporters & Contributors page fetches THEIR
                            // donation/contributor feeds, which this fork does not configure, so it could only
                            // show an error: that row stays out. A Donate row appears once DONATIONS_DONATE_URL is set.
                            val donateUrl = BuildConfig.DONATIONS_DONATE_URL.trim()
                            if (donateUrl.isNotBlank()) {
                                SettingsActionRow(
                                    title = stringResource(R.string.supporters_contributors_donate_button),
                                    subtitle = stringResource(R.string.settings_donate_description),
                                    trailingIcon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                    modifier = Modifier.focusRequester(donateFocusRequester),
                                    onClick = { openLinkFrom(donateUrl, donateFocusRequester) }
                                )
                            }

                            SettingsActionRow(
                                title = stringResource(R.string.about_licenses_attributions),
                                subtitle = stringResource(R.string.about_licenses_attributions_subtitle),
                                trailingIcon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                onClick = onNavigateToLicensesAttributions
                            )
                        }
                    }
                }
                SettingsVerticalScrollIndicators(state = aboutScrollState)
                qrLink?.let { link ->
                    QrHandOffDialog(
                        url = link.url,
                        instruction = stringResource(link.instructionRes),
                        onClose = { qrLink = null }
                    )
                }
                lastQrOrigin?.let { origin ->
                    RestoreFocusOnClose(open = qrLink != null, target = origin)
                }
            }
        }
    }
}

/**
 * Fork (Telemetry v2, 091da41a9): read-only support code, large `XXXX-XXXX` so it can be read off a TV
 * from the couch. Focusable (like the rows around it, so D-pad scrolling never skips it) with the same
 * focus border.
 */
@Composable
private fun SupportCodeRow(displayCode: String, modifier: Modifier = Modifier) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) NuvioTheme.colors.FocusRing else NuvioTheme.colors.Border,
                shape = shape
            )
            .focusable()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = stringResource(R.string.support_code_title),
            style = MaterialTheme.typography.labelMedium,
            color = NuvioTheme.colors.TextSecondary
        )
        Text(
            text = displayCode,
            style = MaterialTheme.typography.headlineLarge,
            color = NuvioTheme.colors.TextPrimary,
            letterSpacing = 4.sp
        )
        Text(
            text = stringResource(R.string.support_code_hint),
            style = MaterialTheme.typography.bodySmall,
            color = NuvioTheme.colors.TextSecondary,
            textAlign = TextAlign.Center
        )
    }
}
