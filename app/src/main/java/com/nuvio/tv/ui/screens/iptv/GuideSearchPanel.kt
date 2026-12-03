@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.iptv

import android.view.KeyEvent
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.FilterChip
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy
import com.nuvio.tv.core.iptv.GuideSearchTab
import com.nuvio.tv.core.iptv.LoadStatus
import com.nuvio.tv.core.iptv.defaultGuideSearchTab
import com.nuvio.tv.core.reminders.ProgrammeReminderPolicy
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.account.InputFieldKeys
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.dpadRepeatThrottle

/**
 * F01 + F5: the guide's search box. Typing counts the channel matches and searches the stored guide for shows; two
 * tabs choose the list — "Channels (n)" (the old behaviour: Search / "Show matching channels" fills the guide's
 * Search row) and "Shows in the guide (m)" (one group per show, a row per airing with Watch / Replay / Record /
 * Remind). Default tab: Channels when a channel name matches, else Shows ([defaultGuideSearchTab]); a tab the viewer
 * picks sticks until the box is cleared.
 *
 * Focus: the field on open; Search on the keyboard in Shows lands on the first result (once it is there); Down
 * leaves the field for the tabs. Back anywhere below the field returns to the field; Back on the field closes.
 * The shows list always ends (Loaded / Empty / Failed with Retry) — see [GuideShowSearchController].
 */
@Composable
internal fun GuideSearchPanel(
    query: String,
    onQueryChange: (String) -> Unit,
    channelCount: Int?,
    showState: GuideShowSearchState,
    nowMs: Long,
    reminderIds: Set<String>,
    onSearchChannels: (String) -> Unit,
    onAction: (GuideProgrammeSearchPolicy.Airing, GuideProgrammeSearchPolicy.Action) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val fieldFocus = remember { FocusRequester() }
    val firstResultFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var fieldFocused by remember { mutableStateOf(false) }
    // The tab the viewer picked; null = the default for what matched. Reset when the box is cleared.
    var pickedTab by remember(query.isBlank()) { mutableStateOf<GuideSearchTab?>(null) }
    val tab = pickedTab ?: defaultGuideSearchTab(channelCount ?: 1)
    // Search pressed in Shows before the answer landed: go to the first result when it does.
    var focusFirstWhenReady by remember(query) { mutableStateOf(false) }
    val status = rememberEffectiveLoadStatus(showState.status)

    LaunchedEffect(Unit) { fieldFocus.requestFocusOrFalse() }

    fun goToResults() {
        when {
            status is LoadStatus.Failed -> if (retryFocus.requestFocusOrFalse()) keyboard?.hide()
            showState.groups.isNotEmpty() && status !is LoadStatus.Loading ->
                if (firstResultFocus.requestFocusOrFalse()) keyboard?.hide()
            status is LoadStatus.Loading -> focusFirstWhenReady = true
        }
    }
    LaunchedEffect(focusFirstWhenReady, status, showState.groups) {
        if (focusFirstWhenReady && status !is LoadStatus.Loading) {
            focusFirstWhenReady = false
            goToResults()
        }
    }

    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.iptv_guide_search_shows_title),
        subtitle = stringResource(R.string.iptv_guide_search_shows_subtitle),
        width = 900.dp,
        usePlatformDefaultWidth = false,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onPreviewKeyEvent { event ->
                    val native = event.nativeKeyEvent
                    // Back below the field returns to the field (both halves consumed, so the dialog never closes
                    // on the Up of a Back whose Down moved focus).
                    if (native.keyCode == KeyEvent.KEYCODE_BACK && !fieldFocused) {
                        if (native.action == KeyEvent.ACTION_DOWN) fieldFocus.requestFocusOrFalse()
                        return@onPreviewKeyEvent true
                    }
                    false
                },
            verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
        ) {
            androidx.compose.material3.OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(fieldFocus)
                    .onFocusChanged { fieldFocused = it.isFocused }
                    // B69: Up/Down leave the field (Left/Right stay with the cursor).
                    .onPreviewKeyEvent { event ->
                        val native = event.nativeKeyEvent
                        val dir = InputFieldKeys.exitDirection(true, native.action == KeyEvent.ACTION_DOWN, native.keyCode)
                            ?: return@onPreviewKeyEvent false
                        focusManager.moveFocus(dir)
                        true
                    },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    imeAction = androidx.compose.ui.text.input.ImeAction.Search,
                    autoCorrectEnabled = false,
                ),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = {
                    if (query.isBlank()) return@KeyboardActions
                    if (tab == GuideSearchTab.CHANNELS) onSearchChannels(query) else goToResults()
                }),
                colors = androidx.compose.material3.TextFieldDefaults.colors(
                    focusedContainerColor = NuvioTheme.colors.BackgroundCard,
                    unfocusedContainerColor = NuvioTheme.colors.BackgroundCard,
                    focusedIndicatorColor = NuvioTheme.colors.FocusRing,
                    unfocusedIndicatorColor = NuvioTheme.colors.Border,
                    focusedTextColor = NuvioTheme.colors.TextPrimary,
                    unfocusedTextColor = NuvioTheme.colors.TextPrimary,
                    cursorColor = NuvioTheme.colors.FocusRing,
                ),
            )

            if (query.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.focusGroup()) {
                    FilterChip(
                        selected = tab == GuideSearchTab.CHANNELS,
                        onClick = { pickedTab = GuideSearchTab.CHANNELS },
                    ) {
                        Text(
                            channelCount?.let { stringResource(R.string.iptv_guide_search_tab_channels_count, it) }
                                ?: stringResource(R.string.iptv_guide_search_tab_channels),
                        )
                    }
                    FilterChip(
                        selected = tab == GuideSearchTab.SHOWS,
                        onClick = { pickedTab = GuideSearchTab.SHOWS },
                    ) {
                        Text(
                            if (status == LoadStatus.Loaded) stringResource(R.string.iptv_guide_search_tab_shows_count, showState.groups.size)
                            else stringResource(R.string.iptv_guide_search_tab_shows),
                        )
                    }
                }
                if (tab == GuideSearchTab.CHANNELS) {
                    if (channelCount == 0) {
                        Text(
                            stringResource(R.string.iptv_guide_search_no_match, query.trim()),
                            color = NuvioTheme.colors.TextSecondary,
                        )
                    } else {
                        Button(onClick = { onSearchChannels(query) }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.iptv_guide_search_show_channels))
                        }
                    }
                } else {
                    GuideShowResults(
                        query = query,
                        state = showState,
                        status = status,
                        nowMs = nowMs,
                        reminderIds = reminderIds,
                        firstResultFocus = firstResultFocus,
                        retryFocus = retryFocus,
                        onAction = onAction,
                        onRetry = onRetry,
                    )
                }
            }
            Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_cancel)) }
        }
    }
}

/** One row of the shows list: a show's header or one of its airings. */
private sealed interface ShowRow {
    val key: String
    data class Header(val group: GuideProgrammeSearchPolicy.Group) : ShowRow { override val key get() = "h:" + group.key }
    data class Airing(val airing: GuideProgrammeSearchPolicy.Airing, val first: Boolean) : ShowRow {
        override val key get() = "a:" + airing.channel.contentId + "@" + airing.startMs
    }
}

@Composable
private fun GuideShowResults(
    query: String,
    state: GuideShowSearchState,
    status: LoadStatus,
    nowMs: Long,
    reminderIds: Set<String>,
    firstResultFocus: FocusRequester,
    retryFocus: FocusRequester,
    onAction: (GuideProgrammeSearchPolicy.Airing, GuideProgrammeSearchPolicy.Action) -> Unit,
    onRetry: () -> Unit,
) {
    val secondary = NuvioTheme.colors.TextSecondary
    when {
        status == LoadStatus.Idle ->
            Text(stringResource(R.string.iptv_guide_search_shows_too_short), color = secondary)
        status is LoadStatus.Failed -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.iptv_guide_search_shows_failed), color = secondary, modifier = Modifier.weight(1f))
            Button(onClick = onRetry, modifier = Modifier.focusRequester(retryFocus)) { Text(stringResource(R.string.action_retry)) }
        }
        status is LoadStatus.Loading && state.groups.isEmpty() ->
            Text(stringResource(R.string.iptv_guide_search_shows_searching), color = secondary)
        status == LoadStatus.Empty || state.groups.isEmpty() ->
            Text(stringResource(R.string.iptv_guide_search_shows_none, query.trim()), color = secondary)
        else -> {
            val rows = remember(state.groups) {
                var firstPlaced = false
                state.groups.flatMap { g ->
                    listOf<ShowRow>(ShowRow.Header(g)) + g.airings.map { a ->
                        ShowRow.Airing(a, first = !firstPlaced && a.actions.isNotEmpty()).also { if (it.first) firstPlaced = true }
                    }
                }
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp).dpadRepeatThrottle(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(rows, key = { it.key }) { row ->
                    when (row) {
                        is ShowRow.Header -> Text(
                            text = row.group.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = NuvioTheme.colors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        is ShowRow.Airing -> AiringRow(
                            airing = row.airing,
                            nowMs = nowMs,
                            reminderSet = ProgrammeReminderPolicy.idOf(row.airing.channel.contentId, row.airing.startMs) in reminderIds,
                            firstFocus = if (row.first) firstResultFocus else null,
                            onAction = onAction,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AiringRow(
    airing: GuideProgrammeSearchPolicy.Airing,
    nowMs: Long,
    reminderSet: Boolean,
    firstFocus: FocusRequester?,
    onAction: (GuideProgrammeSearchPolicy.Airing, GuideProgrammeSearchPolicy.Action) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().focusGroup(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = airing.channel.name,
                style = MaterialTheme.typography.bodyLarge,
                color = NuvioTheme.colors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = when (airing.timing) {
                    GuideProgrammeSearchPolicy.Timing.NOW -> stringResource(R.string.iptv_guide_search_airing_now, guideHhMm(airing.endMs))
                    else -> stringResource(R.string.iptv_guide_search_airing_at, guideDayLabel(airing.startMs, nowMs), guideHhMm(airing.startMs))
                },
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.TextSecondary,
            )
        }
        airing.actions.forEachIndexed { i, action ->
            val label = when (action) {
                GuideProgrammeSearchPolicy.Action.WATCH -> stringResource(R.string.iptv_guide_search_watch)
                GuideProgrammeSearchPolicy.Action.REPLAY -> stringResource(R.string.iptv_guide_search_replay)
                GuideProgrammeSearchPolicy.Action.RECORD -> stringResource(R.string.iptv_guide_search_record)
                GuideProgrammeSearchPolicy.Action.REMIND ->
                    if (reminderSet) stringResource(R.string.iptv_guide_search_reminder_set) else stringResource(R.string.iptv_guide_search_remind)
            }
            Button(
                onClick = { onAction(airing, action) },
                modifier = if (i == 0 && firstFocus != null) Modifier.focusRequester(firstFocus) else Modifier,
            ) { Text(label, maxLines = 1) }
        }
    }
}
