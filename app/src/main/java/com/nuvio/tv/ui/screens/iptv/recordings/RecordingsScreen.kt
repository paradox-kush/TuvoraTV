package com.nuvio.tv.ui.screens.iptv.recordings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.recordings.api.RecordingAction
import com.nuvio.tv.core.recordings.api.RecordingActionsPolicy
import com.nuvio.tv.core.recordings.api.RecordingProblem
import com.nuvio.tv.core.recordings.api.RecordingRow
import com.nuvio.tv.core.recordings.api.RecordingsAndroid
import com.nuvio.tv.core.recordings.api.RecordingSection
import com.nuvio.tv.core.recordings.api.RecordingStatus
import com.nuvio.tv.core.recordings.api.RecordingsLoadAttempt
import com.nuvio.tv.core.recordings.api.RecordingsLoadPolicy
import com.nuvio.tv.core.recordings.api.RecordingsPagePolicy
import com.nuvio.tv.core.recordings.api.RecordingsView
import com.nuvio.tv.core.recordings.api.RepeatCadence
import com.nuvio.tv.core.recordings.api.RuleEvaluation
import com.nuvio.tv.core.recordings.api.RuleKind
import com.nuvio.tv.core.recordings.api.RuleRow
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.iptv.GuideFocusRequestLoop
import com.nuvio.tv.ui.screens.iptv.launchExactAlarmSettings
import com.nuvio.tv.ui.screens.iptv.guideDayLabel
import com.nuvio.tv.ui.screens.iptv.guideHhMm
import com.nuvio.tv.ui.screens.iptv.requestFocusOrFalse
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

/** The last row the cursor was on; survives leaving for the player and coming back. */
private class FocusMemo(var id: String?)

private val FocusMemoSaver = Saver<FocusMemo, String>(
    save = { it.id.orEmpty() },
    restore = { FocusMemo(it.takeIf { id -> id.isNotEmpty() }) },
)

private sealed interface Entry {
    /** The id the cursor and focus memory use; null for a header (it never takes the cursor). */
    val focusId: String?
    val key: String

    data class Header(val section: RecordingSection, val count: Int) : Entry {
        override val focusId: String? get() = null
        override val key: String get() = "h:$section"
    }
    data class Item(val row: RecordingRow) : Entry {
        override val focusId: String get() = row.id
        override val key: String get() = row.id
    }
    data class RulesHeader(val count: Int) : Entry {
        override val focusId: String? get() = null
        override val key: String get() = "h:rules"
    }
    data class Rule(val rule: RuleRow) : Entry {
        override val focusId: String get() = RULE_PREFIX + rule.id
        override val key: String get() = RULE_PREFIX + rule.id
    }
}

private const val RULE_PREFIX = "rule:"

private const val REMOVAL_WAIT_MS = 3_000L

/**
 * Scheduled / Recording / Done / Failed recordings. Every state has a focus target: the first row
 * (content), a button (empty, failed), or a holder while the read is in flight.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RecordingsScreen(
    onBack: () -> Unit,
    onPlayFile: (uri: String, title: String) -> Unit,
    viewModel: RecordingsViewModel = hiltViewModel(),
) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    val view = rememberRecordingsView(ui.loaded, ui.attempt)
    var actionFailed by remember { mutableStateOf(false) }
    val actionFailedState = rememberUpdatedState(actionFailed)
    val openRowIdState = remember { mutableStateOf<String?>(null) }

    val latestPlay by rememberUpdatedState(onPlayFile)
    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is RecordingsEvent.Play -> latestPlay(event.uri, event.title)
                RecordingsEvent.ActionFailed -> actionFailed = true
            }
        }
    }

    val entries = remember(ui.page, ui.rules) {
        buildList {
            for (section in RecordingsPagePolicy.ORDER) {
                val rows = ui.page.rows(section)
                if (rows.isEmpty()) continue
                add(Entry.Header(section, rows.size))
                rows.forEach { add(Entry.Item(it)) }
            }
            // R2: the rules that make recordings, after them; each opens a sheet with Remove rule.
            if (ui.rules.isNotEmpty()) {
                add(Entry.RulesHeader(ui.rules.size))
                ui.rules.forEach { add(Entry.Rule(it)) }
            }
        }
    }
    val ids = remember(entries) { entries.mapNotNull { it.focusId } }
    val rulesById = remember(entries) { entries.filterIsInstance<Entry.Rule>().associate { it.focusId to it.rule } }
    var openRuleFocusId by remember { mutableStateOf<String?>(null) }
    val rowsById = remember(entries) { entries.filterIsInstance<Entry.Item>().associate { it.row.id to it.row } }

    val listState = rememberLazyListState()
    val requesters = remember { mutableMapOf<String, FocusRequester>() }
    fun requesterFor(id: String) = requesters.getOrPut(id) { FocusRequester() }
    val memo = rememberSaveable(saver = FocusMemoSaver) { FocusMemo(null) }
    var entered by remember { mutableStateOf(false) }
    val holder = remember { FocusRequester() }
    val actionFocus = remember { FocusRequester() }
    val bannerFocus = remember { FocusRequester() }
    var screenHasFocus by remember { mutableStateOf(false) }

    suspend fun focusRow(id: String): Boolean {
        val index = entries.indexOfFirst { it.focusId == id }
        if (index < 0) return false
        listState.scrollToItem(index)
        return GuideFocusRequestLoop.requestUntilLanded { requesterFor(id).requestFocusOrFalse() }
    }

    // Entry: the row the viewer was on (coming back from the player), else the first. The flag is set
    // from the result, never before it.
    LaunchedEffect(view, ids, entered) {
        if (entered || view !is RecordingsView.Ready) return@LaunchedEffect
        val target = RecordingsFocusPolicy.restore(memo.id, ids) ?: return@LaunchedEffect
        if (focusRow(target)) entered = true
    }
    // A row can lose the cursor without the viewer moving: a capture that starts or fails changes the
    // row's section, the lazy item is rebuilt, and focus falls out (the next DOWN then left the app on
    // the Onn). Put it back on the remembered row once things settle.
    LaunchedEffect(view, ids, screenHasFocus, entered) {
        if (view !is RecordingsView.Ready || !entered) return@LaunchedEffect
        delay(250)
        val target = RecordingsFocusPolicy.lostFocusTarget(
            listHasFocus = screenHasFocus,
            overlayOpen = openRowIdState.value != null || openRuleFocusId != null || actionFailedState.value,
            lastId = memo.id,
            ids = ids,
        ) ?: return@LaunchedEffect
        focusRow(target)
    }
    // The states without rows still hold the cursor somewhere.
    val rowless = view !is RecordingsView.Ready || ids.isEmpty()
    LaunchedEffect(view, rowless) {
        if (!rowless) return@LaunchedEffect
        val target = if (view is RecordingsView.Loading) holder else actionFocus
        GuideFocusRequestLoop.requestUntilLanded { target.requestFocusOrFalse() }
    }

    // Details sheet + where the cursor goes when its action removes the row.
    var openRowId by openRowIdState
    var removal by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    val openRow = openRowId?.let { rowsById[it] }
    // The row left the page (a capture ended and moved sections): close its sheet.
    LaunchedEffect(openRow == null) { if (openRow == null) openRowId = null }
    LaunchedEffect(ids, removal) {
        val (removedId, before) = removal ?: return@LaunchedEffect
        if (removedId in ids) {
            // Still there: the action has not landed (or failed). Give it a moment, then put the cursor back.
            delay(REMOVAL_WAIT_MS)
            if (removal?.first == removedId && removedId in ids) {
                removal = null
                focusRow(removedId)
            }
            return@LaunchedEffect
        }
        removal = null
        val target = RecordingsFocusPolicy.afterRemoval(before, removedId, ids)
        if (target != null) focusRow(target) else actionFocus.requestFocusOrFalse()
    }

    val nowMs = remember(ui.page) { System.currentTimeMillis() }

    // The "Allow exact times" offer lives here too, so closing the record confirmation without choosing
    // never loses it. Re-read on resume: the viewer may have just allowed it in the system screen.
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var systemAllowsExact by remember { mutableStateOf(canScheduleExactNow(context)) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) systemAllowsExact = canScheduleExactNow(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val exactSettings = remember { RecordingsAndroid.exactAlarmSettingsIntent(context) }
    val offerExact = ExactAlarmOfferPolicy.showOnRecordingsScreen(
        exactAllowed = ui.exactAllowed || systemAllowsExact,
        scheduledCount = ui.page.rows(RecordingSection.SCHEDULED).size,
        settingsAvailable = exactSettings != null,
    )

    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .onFocusChanged { screenHasFocus = it.hasFocus }
                .padding(horizontal = NuvioTheme.spacing.xxl, vertical = NuvioTheme.spacing.xl),
        ) {
            Text(
                text = stringResource(R.string.rec_screen_title),
                style = MaterialTheme.typography.headlineMedium,
                color = NuvioTheme.colors.TextPrimary,
                fontWeight = FontWeight.Bold,
            )
            if (offerExact) {
                Spacer(Modifier.height(NuvioTheme.spacing.sm))
                ExactTimesOffer(
                    requester = bannerFocus,
                    onClick = { exactSettings?.let { launchExactAlarmSettings(context, it) } },
                )
            } else if (ui.page.rows(RecordingSection.SCHEDULED).isNotEmpty() && !(ui.exactAllowed || systemAllowsExact)) {
                Spacer(Modifier.height(NuvioTheme.spacing.xs))
                Text(
                    text = stringResource(R.string.rec_hint_may_start_late),
                    style = MaterialTheme.typography.bodySmall,
                    color = NuvioTheme.colors.TextSecondary,
                )
            }
            Spacer(Modifier.height(NuvioTheme.spacing.lg))

            when (view) {
                is RecordingsView.Loading -> Box(
                    Modifier.fillMaxSize().focusRequester(holder).clickable { },
                    contentAlignment = Alignment.Center,
                ) { LoadingIndicator() }

                is RecordingsView.Failed -> CenteredMessage(
                    title = stringResource(if (view.timedOut) R.string.rec_load_timed_out else R.string.rec_load_failed),
                    actionLabel = stringResource(R.string.action_retry),
                    actionFocus = actionFocus,
                    onAction = { entered = false; viewModel.load() },
                )

                is RecordingsView.Ready -> if (ids.isEmpty()) {
                    CenteredMessage(
                        title = stringResource(R.string.rec_empty_title),
                        body = stringResource(R.string.rec_empty_body),
                        actionLabel = stringResource(R.string.rec_empty_action),
                        actionFocus = actionFocus,
                        onAction = onBack,
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
                        contentPadding = PaddingValues(bottom = NuvioTheme.spacing.xxl),
                    ) {
                        items(entries, key = { e -> e.key }) { entry ->
                            when (entry) {
                                is Entry.Header -> SectionHeader(entry)
                                is Entry.RulesHeader -> RulesHeader(entry.count)
                                is Entry.Rule -> RuleRowItem(
                                    rule = entry.rule,
                                    requester = requesterFor(entry.focusId),
                                    onFocused = { memo.id = entry.focusId; entered = true },
                                    onVertical = { down ->
                                        when (RecordingsFocusPolicy.vertical(ids, entry.focusId, down, offerExact)) {
                                            RecordingsFocusPolicy.Vertical.MOVE -> false
                                            RecordingsFocusPolicy.Vertical.STAY -> true
                                            RecordingsFocusPolicy.Vertical.TO_BANNER -> { bannerFocus.requestFocusOrFalse(); true }
                                        }
                                    },
                                    onClick = { memo.id = entry.focusId; openRuleFocusId = entry.focusId },
                                )
                                is Entry.Item -> RecordingRowItem(
                                    row = entry.row,
                                    nowMs = nowMs,
                                    requester = requesterFor(entry.row.id),
                                    onFocused = { memo.id = entry.row.id; entered = true },
                                    onVertical = { down ->
                                        // The bottom edge is a fence and the top edge goes to the banner: a
                                        // key nobody handles would hand focus to the launcher.
                                        when (RecordingsFocusPolicy.vertical(ids, entry.row.id, down, offerExact)) {
                                            RecordingsFocusPolicy.Vertical.MOVE -> false
                                            RecordingsFocusPolicy.Vertical.STAY -> true
                                            RecordingsFocusPolicy.Vertical.TO_BANNER -> { bannerFocus.requestFocusOrFalse(); true }
                                        }
                                    },
                                    onClick = { memo.id = entry.row.id; openRowId = entry.row.id },
                                )
                            }
                        }
                    }
                }
            }
        }

        openRow?.let { row ->
            RecordingDetailsDialog(
                row = row,
                fileAvailable = row.recordingId?.let { it in ui.playable } == true,
                nowMs = nowMs,
                onAction = { action ->
                    openRowId = null
                    when (action) {
                        RecordingAction.PLAY -> viewModel.play(row)
                        RecordingAction.CANCEL -> {
                            removal = row.id to ids
                            row.scheduleId?.let(viewModel::cancel)
                        }
                        RecordingAction.SKIP -> {
                            removal = row.id to ids
                            row.scheduleId?.let(viewModel::skip)
                        }
                        RecordingAction.RETRY -> {
                            removal = row.id to ids
                            row.recordingId?.let(viewModel::retry)
                        }
                        RecordingAction.DELETE -> {
                            removal = row.id to ids
                            row.recordingId?.let(viewModel::delete)
                        }
                    }
                },
                onDismiss = {
                    // Nothing changed: put the cursor back on the row that opened the sheet.
                    memo.id = row.id
                    openRowId = null
                    entered = false
                },
            )
        }

        openRuleFocusId?.let { focusId ->
            val rule = rulesById[focusId]
            if (rule == null) {
                // Removed (here or by a sync): nothing to show.
                LaunchedEffect(focusId) { openRuleFocusId = null }
            } else {
                RuleDetailsDialog(
                    rule = rule,
                    onRemove = {
                        openRuleFocusId = null
                        removal = focusId to ids
                        viewModel.removeRule(rule.id)
                    },
                    onDismiss = {
                        memo.id = focusId
                        openRuleFocusId = null
                        entered = false
                    },
                )
            }
        }

        if (actionFailed) {
            // Persistent, like the details sheet: a toast that timed out moved the cursor under the next OK.
            ActionFailedDialog(onDismiss = { actionFailed = false; entered = false })
        }
    }
}

/** The wait ends: Ready, or failed with Retry - at the attempt's own deadline even if the read never returns. */
@Composable
private fun rememberRecordingsView(loaded: Boolean, attempt: RecordingsLoadAttempt): RecordingsView {
    var now by remember(attempt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(loaded, attempt) {
        if (!loaded && !attempt.failed) {
            val wait = attempt.startedAtMs + RecordingsLoadPolicy.DEADLINE_MS - System.currentTimeMillis()
            if (wait > 0) delay(wait)
            now = System.currentTimeMillis()
        }
    }
    return RecordingsLoadPolicy.viewAt(loaded, attempt, now)
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CenteredMessage(
    title: String,
    actionLabel: String,
    actionFocus: FocusRequester,
    onAction: () -> Unit,
    body: String? = null,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            color = NuvioTheme.colors.TextPrimary,
            textAlign = TextAlign.Center,
        )
        if (body != null) {
            Spacer(Modifier.height(NuvioTheme.spacing.sm))
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(640.dp),
            )
        }
        Spacer(Modifier.height(NuvioTheme.spacing.lg))
        Button(onClick = onAction, modifier = Modifier.focusRequester(actionFocus)) { Text(actionLabel) }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SectionHeader(header: Entry.Header) {
    Text(
        text = stringResource(
            when (header.section) {
                RecordingSection.SCHEDULED -> R.string.rec_section_scheduled
                RecordingSection.RECORDING -> R.string.rec_section_recording
                RecordingSection.DONE -> R.string.rec_section_done
                RecordingSection.FAILED -> R.string.rec_section_failed
            },
        ) + "  ·  ${header.count}",
        style = MaterialTheme.typography.titleSmall,
        color = NuvioTheme.colors.TextSecondary,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = NuvioTheme.spacing.sm),
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RecordingRowItem(
    row: RecordingRow,
    nowMs: Long,
    requester: FocusRequester,
    onFocused: () -> Unit,
    onVertical: (down: Boolean) -> Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(NuvioTheme.radii.md)
    val primary = if (focused) NuvioTheme.colors.FocusContent else NuvioTheme.colors.TextPrimary
    val secondary = if (focused) NuvioTheme.colors.FocusContent else NuvioTheme.colors.TextSecondary
    val statusColor = when {
        focused -> secondary
        row.section == RecordingSection.FAILED || row.section == RecordingSection.RECORDING -> NuvioTheme.colors.Error
        else -> secondary
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (focused) NuvioTheme.colors.FocusBackground else NuvioTheme.colors.BackgroundElevated)
            .border(if (focused) 2.dp else 0.dp, if (focused) NuvioTheme.colors.BorderFocused else Color.Transparent, shape)
            .focusRequester(requester)
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocused() }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionDown -> onVertical(true)
                    Key.DirectionUp -> onVertical(false)
                    else -> false
                }
            }
            .clickable(onClick = onClick)
            .padding(horizontal = NuvioTheme.spacing.lg, vertical = NuvioTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = listOfNotNull(row.title, row.episode).joinToString("  "),
                style = MaterialTheme.typography.titleMedium,
                color = primary,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = rowMeta(row, nowMs),
                style = MaterialTheme.typography.bodySmall,
                color = secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // ROW-REASON-BEGIN
            if (RecordingRowTextPolicy.reasonOnOwnLine(row)) {
                row.problem?.let {
                    Text(
                        text = rowProblemText(row),
                        style = MaterialTheme.typography.bodySmall,
                        color = statusColor,
                        maxLines = RecordingRowTextPolicy.REASON_MAX_LINES,
                    )
                }
            }
            // ROW-REASON-END
        }
        Text(
            text = rowStatus(row, reasonOnOwnLine = RecordingRowTextPolicy.reasonOnOwnLine(row)),
            style = MaterialTheme.typography.labelLarge,
            color = statusColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(280.dp),
            textAlign = TextAlign.End,
        )
    }
}

private fun rowMeta(row: RecordingRow, nowMs: Long): String =
    "${row.channelName}  ·  ${guideDayLabel(row.programmeStartMs, nowMs)} ${guideHhMm(row.programmeStartMs)}–${guideHhMm(row.programmeEndMs)}"

@Composable
private fun rowStatus(row: RecordingRow, reasonOnOwnLine: Boolean = false): String {
    val size = RecordingRowFormat.size(row.sizeBytes)
    return when (row.status) {
        RecordingStatus.SCHEDULED ->
            stringResource(if (row.retryPending) R.string.rec_status_retry_pending else R.string.rec_status_scheduled)
        RecordingStatus.RECORDING ->
            if (size.isEmpty()) stringResource(R.string.rec_status_recording)
            else stringResource(R.string.rec_status_recording_size, size)
        RecordingStatus.DONE -> size.ifEmpty { stringResource(R.string.rec_status_done) }
        RecordingStatus.FAILED ->
            if (reasonOnOwnLine) stringResource(R.string.rec_status_failed)
            else row.problem?.let { problemText(it) } ?: stringResource(R.string.rec_status_failed)
        RecordingStatus.CANCELLED -> stringResource(R.string.rec_status_cancelled)
    }
}

/** The full plain-words reason of a row: the need/free numbers when the size was known, a note when a save was cut short. */
@Composable
private fun rowProblemText(row: RecordingRow): String = when (RecordingRowTextPolicy.problemTextKind(row)) {
    RecordingRowTextPolicy.ProblemTextKind.CUT_SHORT -> stringResource(R.string.rec_problem_no_space_cut_short)
    RecordingRowTextPolicy.ProblemTextKind.TIME_LIMIT_CUT_SHORT -> stringResource(R.string.rec_problem_time_limit_cut_short)
    RecordingRowTextPolicy.ProblemTextKind.NO_SPACE_KNOWN -> stringResource(
        R.string.rec_problem_no_space_known,
        RecordingRowFormat.amount(row.problemNeedBytes ?: 0L), RecordingRowFormat.amount(row.problemFreeBytes ?: 0L),
    )
    RecordingRowTextPolicy.ProblemTextKind.GENERIC -> row.problem?.let { problemText(it) }.orEmpty()
}

/** The problem in plain words; never an exception message or a provider host. */
@Composable
private fun problemText(problem: RecordingProblem): String = stringResource(
    when (problem) {
        RecordingProblem.NO_SPACE -> R.string.rec_problem_no_space
        RecordingProblem.NO_CATCH_UP -> R.string.rec_problem_no_catch_up
        RecordingProblem.PROVIDER_REFUSED -> R.string.rec_problem_provider_refused
        RecordingProblem.NETWORK -> R.string.rec_problem_network
        RecordingProblem.STALLED -> R.string.rec_problem_stalled
        RecordingProblem.MISSED -> R.string.rec_problem_missed
        RecordingProblem.CANCELLED_BY_USER -> R.string.rec_problem_cancelled_by_user
        RecordingProblem.UNSUPPORTED_FORMAT -> R.string.rec_problem_unsupported_format
        RecordingProblem.LIVE_CAPTURE_PENDING -> R.string.rec_problem_live_pending
        RecordingProblem.UNKNOWN -> R.string.rec_problem_unknown
        RecordingProblem.BACKGROUND_NOT_ALLOWED -> R.string.rec_problem_background_not_allowed
        RecordingProblem.TIME_LIMIT -> R.string.rec_problem_time_limit
    },
)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RecordingDetailsDialog(
    row: RecordingRow,
    fileAvailable: Boolean,
    nowMs: Long,
    onAction: (RecordingAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val actions = RecordingActionsPolicy.actionsFor(row, fileAvailable)
    var confirmDelete by remember { mutableStateOf(false) }
    val first = remember { FocusRequester() }
    val keep = remember { FocusRequester() }
    // Play for a saved recording, Close otherwise; Cancel recording / Delete / Try again never take the first OK.
    val defaultTarget = RecordingDetailsFocusPolicy.defaultFocus(row.status, actions)
    LaunchedEffect(confirmDelete) {
        GuideFocusRequestLoop.requestUntilLanded(minimumAsks = 2) { (if (confirmDelete) keep else first).requestFocusOrFalse() }
    }
    NuvioDialog(
        onDismiss = onDismiss,
        title = listOfNotNull(row.title, row.episode).joinToString("  "),
        subtitle = rowMeta(row, nowMs),
        width = 560.dp,
        scrollable = true,
    ) {
        Text(
            text = rowStatus(row, reasonOnOwnLine = true),
            style = MaterialTheme.typography.titleSmall,
            color = if (row.section == RecordingSection.FAILED) NuvioTheme.colors.Error else NuvioTheme.colors.TextPrimary,
            fontWeight = FontWeight.Bold,
        )
        // DETAIL-REASON-BEGIN
        row.problem?.takeIf { RecordingRowTextPolicy.reasonOnOwnLine(row) }?.let {
            Text(text = rowProblemText(row), style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextSecondary)
        }
        // DETAIL-REASON-END
        if (row.status == RecordingStatus.DONE && !fileAvailable) {
            Text(
                text = stringResource(R.string.rec_file_missing),
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextSecondary,
            )
        }
        if (row.ruleId != null && row.status == RecordingStatus.SCHEDULED) {
            Text(
                text = stringResource(R.string.rec_rule_from),
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.TextSecondary,
            )
        }
        row.description?.takeIf { it.isNotBlank() }?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextSecondary,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (confirmDelete) {
            Text(
                text = stringResource(R.string.rec_delete_confirm),
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextPrimary,
            )
            Button(onClick = { confirmDelete = false }, modifier = Modifier.fillMaxWidth().focusRequester(keep)) {
                Text(stringResource(R.string.rec_delete_keep))
            }
            Button(onClick = { onAction(RecordingAction.DELETE) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.rec_action_delete))
            }
        } else {
            actions.forEach { action ->
                Button(
                    onClick = { if (action == RecordingAction.DELETE) confirmDelete = true else onAction(action) },
                    modifier = Modifier.fillMaxWidth().then(
                        if (action == RecordingAction.PLAY && defaultTarget == RecordingDetailsFocusPolicy.Target.PLAY) Modifier.focusRequester(first) else Modifier,
                    ),
                ) {
                    Text(
                        stringResource(
                            when (action) {
                                RecordingAction.PLAY -> R.string.rec_action_play
                                RecordingAction.CANCEL ->
                                    if (row.status == RecordingStatus.RECORDING) R.string.rec_sheet_stop else R.string.rec_sheet_cancel
                                RecordingAction.RETRY -> R.string.rec_action_retry
                                RecordingAction.DELETE -> R.string.rec_action_delete
                                RecordingAction.SKIP -> R.string.rec_action_skip
                            },
                        ),
                    )
                }
            }
            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().then(
                    if (defaultTarget == RecordingDetailsFocusPolicy.Target.CLOSE) Modifier.focusRequester(first) else Modifier,
                ),
            ) { Text(stringResource(R.string.rec_sheet_close)) }
        }
    }
}

/** The viewer's way to allow exact times when they closed the confirmation without choosing. Highlights on focus. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ExactTimesOffer(requester: FocusRequester, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(NuvioTheme.radii.md)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (focused) NuvioTheme.colors.FocusBackground else NuvioTheme.colors.BackgroundElevated)
            .border(if (focused) 2.dp else 1.dp, if (focused) NuvioTheme.colors.BorderFocused else NuvioTheme.colors.Border, shape)
            .focusRequester(requester)
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick)
            .padding(horizontal = NuvioTheme.spacing.lg, vertical = NuvioTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg),
    ) {
        Text(
            text = stringResource(R.string.rec_hint_allow_exact),
            style = MaterialTheme.typography.bodyMedium,
            color = if (focused) NuvioTheme.colors.FocusContent else NuvioTheme.colors.TextPrimary,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = stringResource(R.string.rec_notice_allow_exact),
            style = MaterialTheme.typography.labelLarge,
            color = if (focused) NuvioTheme.colors.FocusContent else NuvioTheme.colors.TextPrimary,
            fontWeight = FontWeight.Bold,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ActionFailedDialog(onDismiss: () -> Unit) {
    val ok = remember { FocusRequester() }
    LaunchedEffect(Unit) { GuideFocusRequestLoop.requestUntilLanded(minimumAsks = 2) { ok.requestFocusOrFalse() } }
    NuvioDialog(onDismiss = onDismiss, title = stringResource(R.string.rec_action_failed), width = 480.dp) {
        Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth().focusRequester(ok)) { Text(stringResource(R.string.rec_ok)) }
    }
}

@Composable
private fun RulesHeader(count: Int) {
    Text(
        text = stringResource(R.string.rec_rules_title) + "  ·  $count",
        style = MaterialTheme.typography.titleSmall,
        color = NuvioTheme.colors.TextSecondary,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = NuvioTheme.spacing.md),
    )
}

/** One rule: what it records, where, and how its last look at the guide went (never "nothing" for a failed read). */
@Composable
private fun RuleRowItem(
    rule: RuleRow,
    requester: FocusRequester,
    onFocused: () -> Unit,
    onVertical: (down: Boolean) -> Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(NuvioTheme.radii.md)
    val primary = if (focused) NuvioTheme.colors.FocusContent else NuvioTheme.colors.TextPrimary
    val secondary = if (focused) NuvioTheme.colors.FocusContent else NuvioTheme.colors.TextSecondary
    val unreadable = rule.evaluation == RuleEvaluation.GuideUnreadable
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (focused) NuvioTheme.colors.FocusBackground else NuvioTheme.colors.BackgroundElevated)
            .border(if (focused) 2.dp else 0.dp, if (focused) NuvioTheme.colors.BorderFocused else Color.Transparent, shape)
            .focusRequester(requester)
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocused() }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionDown -> onVertical(true)
                    Key.DirectionUp -> onVertical(false)
                    else -> false
                }
            }
            .clickable(onClick = onClick)
            .padding(horizontal = NuvioTheme.spacing.lg, vertical = NuvioTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = ruleTitle(rule),
                style = MaterialTheme.typography.titleMedium,
                color = primary,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = listOf(ruleWhat(rule), ruleWhere(rule)).filter { it.isNotBlank() }.joinToString("  ·  "),
                style = MaterialTheme.typography.bodySmall,
                color = secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = ruleStatus(rule),
            style = MaterialTheme.typography.labelLarge,
            color = if (unreadable && !focused) NuvioTheme.colors.Error else secondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(280.dp),
            textAlign = TextAlign.End,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RuleDetailsDialog(rule: RuleRow, onRemove: () -> Unit, onDismiss: () -> Unit) {
    val close = remember { FocusRequester() }
    // Close takes the first OK: removing a rule cancels its waiting airings.
    LaunchedEffect(Unit) { GuideFocusRequestLoop.requestUntilLanded(minimumAsks = 2) { close.requestFocusOrFalse() } }
    NuvioDialog(
        onDismiss = onDismiss,
        title = ruleTitle(rule),
        subtitle = listOf(ruleWhat(rule), ruleWhere(rule)).filter { it.isNotBlank() }.joinToString("  ·  "),
        width = 560.dp,
    ) {
        Text(text = ruleStatus(rule), style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextPrimary)
        Button(onClick = onRemove, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.rec_rule_remove)) }
        Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth().focusRequester(close)) {
            Text(stringResource(R.string.rec_sheet_close))
        }
    }
}

@Composable
private fun ruleTitle(rule: RuleRow): String =
    if (rule.kind == RuleKind.KEYWORD) stringResource(R.string.rec_rule_keyword, rule.title) else rule.title

@Composable
private fun ruleWhat(rule: RuleRow): String = when (rule.kind) {
    RuleKind.SERIES -> stringResource(if (rule.onlyNew) R.string.rec_rule_new_only else R.string.rec_rule_series)
    RuleKind.KEYWORD -> if (rule.onlyNew) stringResource(R.string.rec_rule_new_only) else ""
    RuleKind.REPEATING -> {
        val time = rule.slotAtMs?.let { guideHhMm(it) }.orEmpty()
        when (rule.cadence) {
            RepeatCadence.WEEKDAYS -> stringResource(R.string.rec_rule_weekdays, time)
            RepeatCadence.WEEKLY -> stringResource(R.string.rec_rule_weekly, stringResource(RULE_WEEKDAY_LABELS[rule.weekday.coerceIn(0, 6)]), time)
            RepeatCadence.DAILY, null -> stringResource(R.string.rec_rule_daily, time)
        }
    }
}

@Composable
private fun ruleWhere(rule: RuleRow): String = when {
    rule.channelName == null -> stringResource(R.string.rec_rule_any_channel)
    rule.channelCount > 1 -> stringResource(R.string.rec_rule_channels_more, rule.channelName, rule.channelCount - 1)
    else -> rule.channelName
}

@Composable
private fun ruleStatus(rule: RuleRow): String = when {
    rule.evaluation == RuleEvaluation.GuideUnreadable -> stringResource(R.string.rec_rule_guide_unreadable)
    rule.upcoming > 0 -> pluralStringResource(R.plurals.rec_rule_upcoming, rule.upcoming, rule.upcoming)
    else -> stringResource(R.string.rec_rule_nothing_yet)
}

private val RULE_WEEKDAY_LABELS = listOf(
    R.string.rec_weekday_0, R.string.rec_weekday_1, R.string.rec_weekday_2, R.string.rec_weekday_3,
    R.string.rec_weekday_4, R.string.rec_weekday_5, R.string.rec_weekday_6,
)

/** Android 12+ gates exact alarms behind a user setting; earlier versions always allow them. */
private fun canScheduleExactNow(context: android.content.Context): Boolean =
    android.os.Build.VERSION.SDK_INT < 31 ||
        (context.getSystemService(android.content.Context.ALARM_SERVICE) as? android.app.AlarmManager)?.canScheduleExactAlarms() == true
