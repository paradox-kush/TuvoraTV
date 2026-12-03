package com.nuvio.tv.ui.screens.downloads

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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.downloads.api.DownloadAction
import com.nuvio.tv.core.downloads.api.DownloadActionsPolicy
import com.nuvio.tv.core.downloads.api.DownloadFormat
import com.nuvio.tv.core.downloads.api.DownloadItem
import com.nuvio.tv.core.downloads.api.DownloadProblem
import com.nuvio.tv.core.downloads.api.DownloadStatus
import com.nuvio.tv.core.downloads.api.DownloadsScreenPolicy
import com.nuvio.tv.core.downloads.api.DownloadsSnapshot
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.iptv.GuideFocusRequestLoop
import com.nuvio.tv.ui.screens.iptv.requestFocusOrFalse
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

private sealed interface Entry {
    data class Header(val section: DownloadsScreenPolicy.Section, val count: Int) : Entry
    data class Row(val item: DownloadItem) : Entry
}

/**
 * Downloads on TV: storage line, Save-to and Pause/Resume all, then Active and Downloaded. Every state
 * has a focus target: the first row (content), the Back / Retry button (empty, timed out), or a holder
 * while loading. OK on a row opens its sheet (Play, Pause, Resume, Try again, Cancel, Delete).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun DownloadsScreen(
    onBack: () -> Unit,
    onPlay: (item: DownloadItem, uri: String) -> Unit,
    viewModel: DownloadsViewModel = hiltViewModel(),
) {
    val snapshot by viewModel.snapshot.collectAsStateWithLifecycle()
    val startedAt by viewModel.attemptStartedAt.collectAsStateWithLifecycle()
    var now by remember(startedAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(startedAt, snapshot.loaded) {
        if (!snapshot.loaded) {
            delay((startedAt + DownloadsScreenPolicy.LOAD_DEADLINE_MS - System.currentTimeMillis()).coerceAtLeast(0))
            now = System.currentTimeMillis()
        }
    }
    val view = DownloadsScreenPolicy.view(snapshot.loaded, startedAt, now)

    // Back on screen (a USB drive may have been plugged in meanwhile): re-read drives, resume the queue.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) viewModel.onVisible() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val entries = remember(snapshot.items) {
        DownloadsScreenPolicy.sections(snapshot.items).flatMap { (section, items) ->
            listOf<Entry>(Entry.Header(section, items.size)) + items.map { Entry.Row(it) }
        }
    }
    val ids = remember(entries) { entries.filterIsInstance<Entry.Row>().map { it.item.id } }
    val byId = remember(entries) { entries.filterIsInstance<Entry.Row>().associate { it.item.id to it.item } }

    val listState = rememberLazyListState()
    val requesters = remember { mutableMapOf<String, FocusRequester>() }
    fun requesterFor(id: String) = requesters.getOrPut(id) { FocusRequester() }
    var lastId by rememberSaveable { mutableStateOf<String?>(null) }
    var entered by remember { mutableStateOf(false) }
    val holder = remember { FocusRequester() }
    val saveToFocus = remember { FocusRequester() }
    val messageFocus = remember { FocusRequester() }

    suspend fun focusRow(id: String): Boolean {
        val index = entries.indexOfFirst { it is Entry.Row && it.item.id == id }
        if (index < 0) return false
        listState.scrollToItem(index)
        return GuideFocusRequestLoop.requestUntilLanded { requesterFor(id).requestFocusOrFalse() }
    }

    var openId by remember { mutableStateOf<String?>(null) }
    var pickStorage by remember { mutableStateOf(false) }
    var removal by remember { mutableStateOf<Pair<String, List<String>>?>(null) }

    // Entry: the row the viewer was on (back from the player), else the first row; else the screen's button.
    LaunchedEffect(view, ids.isEmpty(), entered) {
        if (entered) return@LaunchedEffect
        val landed = when {
            view == DownloadsScreenPolicy.View.LOADING -> GuideFocusRequestLoop.requestUntilLanded { holder.requestFocusOrFalse() }.let { false }
            view == DownloadsScreenPolicy.View.READY && ids.isNotEmpty() -> focusRow(lastId?.takeIf { it in ids } ?: ids.first())
            else -> GuideFocusRequestLoop.requestUntilLanded { messageFocus.requestFocusOrFalse() }
        }
        if (landed) entered = true
    }
    // A delete took the row away: the row that took its place, else the one above, else Save to.
    LaunchedEffect(ids, removal) {
        val (removedId, before) = removal ?: return@LaunchedEffect
        if (removedId in ids) return@LaunchedEffect
        removal = null
        val target = DownloadsScreenPolicy.afterRemoval(before, removedId, ids)
        if (target != null) focusRow(target) else GuideFocusRequestLoop.requestUntilLanded {
            (if (ids.isEmpty()) messageFocus else saveToFocus).requestFocusOrFalse()
        }
    }

    Box(Modifier.fillMaxSize().background(NuvioTheme.colors.Background)) {
        Column(Modifier.fillMaxSize().padding(horizontal = NuvioTheme.spacing.xxl, vertical = NuvioTheme.spacing.xl)) {
            Text(
                text = stringResource(R.string.downloads_title),
                style = MaterialTheme.typography.headlineMedium,
                color = NuvioTheme.colors.TextPrimary,
                fontWeight = FontWeight.Bold,
            )
            if (view == DownloadsScreenPolicy.View.READY) {
                Spacer(Modifier.height(NuvioTheme.spacing.xs))
                StorageHeader(
                    snapshot = snapshot,
                    saveToFocus = saveToFocus,
                    onSaveTo = { pickStorage = true },
                    onPauseAll = viewModel::pauseAll,
                    onResumeAll = viewModel::resumeAll,
                )
            }
            Spacer(Modifier.height(NuvioTheme.spacing.lg))
            when (view) {
                DownloadsScreenPolicy.View.LOADING -> Box(
                    Modifier.fillMaxSize().focusRequester(holder).clickable { },
                    contentAlignment = Alignment.Center,
                ) { LoadingIndicator() }
                DownloadsScreenPolicy.View.TIMED_OUT -> CenteredMessage(
                    title = stringResource(R.string.downloads_load_timed_out),
                    body = null,
                    actionLabel = stringResource(R.string.downloads_retry),
                    focus = messageFocus,
                    onAction = { entered = false; viewModel.reload() },
                )
                DownloadsScreenPolicy.View.READY -> if (ids.isEmpty()) {
                    CenteredMessage(
                        title = stringResource(R.string.downloads_empty_title),
                        body = stringResource(R.string.downloads_empty_message),
                        actionLabel = stringResource(R.string.downloads_empty_action),
                        focus = messageFocus,
                        onAction = onBack,
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
                        contentPadding = PaddingValues(bottom = NuvioTheme.spacing.xxl),
                    ) {
                        items(entries, key = { e -> when (e) { is Entry.Header -> "h:${e.section}"; is Entry.Row -> e.item.id } }) { entry ->
                            when (entry) {
                                is Entry.Header -> SectionHeader(entry)
                                is Entry.Row -> DownloadRow(
                                    item = entry.item,
                                    reachable = entry.item.status != DownloadStatus.COMPLETED || entry.item.id in snapshot.available,
                                    requester = requesterFor(entry.item.id),
                                    onFocused = { lastId = entry.item.id; entered = true },
                                    onClick = { lastId = entry.item.id; openId = entry.item.id },
                                )
                            }
                        }
                    }
                }
            }
        }

        openId?.let { byId[it] }?.let { item ->
            DownloadSheet(
                item = item,
                reachable = item.id in snapshot.available,
                onAction = { action ->
                    openId = null
                    when (action) {
                        DownloadAction.PLAY -> viewModel.playableUri(item)?.let { onPlay(item, it) }
                        DownloadAction.PAUSE -> viewModel.pause(item)
                        DownloadAction.RESUME -> viewModel.resume(item)
                        DownloadAction.RETRY -> viewModel.retry(item)
                        DownloadAction.CANCEL, DownloadAction.DELETE -> {
                            removal = item.id to ids
                            viewModel.delete(item)
                        }
                    }
                },
                onDismiss = { openId = null; entered = false },
            )
        }
        // The row's sheet closes when the row is gone (deleted elsewhere).
        LaunchedEffect(openId, byId) { if (openId != null && openId !in byId) openId = null }

        if (pickStorage) {
            StoragePicker(
                snapshot = snapshot,
                onPick = { id -> viewModel.selectVolume(id); pickStorage = false },
                onDismiss = { pickStorage = false },
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun StorageHeader(
    snapshot: DownloadsSnapshot,
    saveToFocus: FocusRequester,
    onSaveTo: () -> Unit,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
) {
    val selected = snapshot.volumes.firstOrNull { it.id == snapshot.selectedVolumeId } ?: snapshot.volumes.firstOrNull()
    Text(
        text = stringResource(
            R.string.downloads_storage_summary,
            DownloadFormat.size(snapshot.usedBytes),
            DownloadFormat.size(selected?.freeBytes ?: 0L),
            selected?.label ?: stringResource(R.string.downloads_storage_internal),
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = NuvioTheme.colors.TextSecondary,
    )
    if (snapshot.preferredVolumeMissing) {
        Text(stringResource(R.string.downloads_storage_fell_back), style = MaterialTheme.typography.bodySmall, color = NuvioTheme.colors.Warning)
    }
    Spacer(Modifier.height(NuvioTheme.spacing.sm))
    Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
        // Only offered when there is a choice: a TV with no USB drive has one place to save.
        if (snapshot.volumes.size > 1) {
            Button(onClick = onSaveTo, modifier = Modifier.focusRequester(saveToFocus)) {
                Text(stringResource(R.string.downloads_save_to, selected?.label.orEmpty()))
            }
        }
        when (DownloadsScreenPolicy.bulkAction(snapshot.items)) {
            DownloadAction.PAUSE -> Button(
                onClick = onPauseAll,
                modifier = if (snapshot.volumes.size > 1) Modifier else Modifier.focusRequester(saveToFocus),
            ) { Text(stringResource(R.string.downloads_pause_all)) }
            DownloadAction.RESUME -> Button(
                onClick = onResumeAll,
                modifier = if (snapshot.volumes.size > 1) Modifier else Modifier.focusRequester(saveToFocus),
            ) { Text(stringResource(R.string.downloads_resume_all)) }
            else -> Unit
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CenteredMessage(title: String, body: String?, actionLabel: String, focus: FocusRequester, onAction: () -> Unit) {
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(title, style = MaterialTheme.typography.headlineSmall, color = NuvioTheme.colors.TextPrimary, textAlign = TextAlign.Center)
        if (body != null) {
            Spacer(Modifier.height(NuvioTheme.spacing.sm))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextSecondary, textAlign = TextAlign.Center, modifier = Modifier.width(640.dp))
        }
        Spacer(Modifier.height(NuvioTheme.spacing.lg))
        Button(onClick = onAction, modifier = Modifier.focusRequester(focus)) { Text(actionLabel) }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SectionHeader(header: Entry.Header) {
    Text(
        text = stringResource(
            when (header.section) {
                DownloadsScreenPolicy.Section.ACTIVE -> R.string.downloads_section_active
                DownloadsScreenPolicy.Section.DOWNLOADED -> R.string.downloads_section_downloaded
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
private fun DownloadRow(
    item: DownloadItem,
    reachable: Boolean,
    requester: FocusRequester,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(NuvioTheme.radii.md)
    val primary = if (focused) NuvioTheme.colors.FocusContent else NuvioTheme.colors.TextPrimary
    val secondary = if (focused) NuvioTheme.colors.FocusContent else NuvioTheme.colors.TextSecondary
    val statusColor = if (!focused && item.status == DownloadStatus.FAILED) NuvioTheme.colors.Error else secondary
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (focused) NuvioTheme.colors.FocusBackground else NuvioTheme.colors.BackgroundElevated)
            .border(if (focused) 2.dp else 0.dp, if (focused) NuvioTheme.colors.BorderFocused else Color.Transparent, shape)
            .focusRequester(requester)
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocused() }
            .clickable(onClick = onClick)
            .padding(horizontal = NuvioTheme.spacing.lg, vertical = NuvioTheme.spacing.md),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg)) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = listOfNotNull(item.title, DownloadFormat.episodeLine(item)).joinToString("  "),
                    style = MaterialTheme.typography.titleMedium,
                    color = primary,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${item.providerName}  ·  ${item.streamName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.status == DownloadStatus.FAILED) {
                    Text(text = problemText(item), style = MaterialTheme.typography.bodySmall, color = statusColor, maxLines = 2)
                }
            }
            Text(
                text = statusText(item, reachable),
                style = MaterialTheme.typography.labelLarge,
                color = statusColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.width(300.dp),
                textAlign = TextAlign.End,
            )
        }
        if (item.status != DownloadStatus.COMPLETED && item.status != DownloadStatus.FAILED && (item.totalBytes ?: 0L) > 0L) {
            Spacer(Modifier.height(NuvioTheme.spacing.sm))
            ProgressBar(item.progressFraction, focused)
        }
    }
}

@Composable
private fun ProgressBar(fraction: Float, focused: Boolean) {
    val track = RoundedCornerShape(2.dp)
    Box(Modifier.fillMaxWidth().height(4.dp).clip(track).background(NuvioTheme.colors.Border)) {
        Box(
            Modifier.fillMaxWidth(fraction).height(4.dp).clip(track)
                .background(if (focused) NuvioTheme.colors.FocusContent else NuvioTheme.colors.Secondary),
        )
    }
}

@Composable
private fun statusText(item: DownloadItem, reachable: Boolean): String {
    val bytes = DownloadFormat.size(item.downloadedBytes)
    return when (item.status) {
        DownloadStatus.DOWNLOADING -> item.totalBytes?.takeIf { it > 0 }
            ?.let { stringResource(R.string.downloads_status_downloading_total, bytes, DownloadFormat.size(it)) }
            ?: stringResource(R.string.downloads_status_downloading, bytes)
        DownloadStatus.QUEUED -> stringResource(if (item.retryCount > 0) R.string.downloads_status_retrying else R.string.downloads_status_queued)
        DownloadStatus.PAUSED -> stringResource(R.string.downloads_status_paused, bytes)
        DownloadStatus.FAILED -> stringResource(R.string.downloads_status_failed)
        DownloadStatus.COMPLETED -> if (reachable) bytes else stringResource(R.string.downloads_status_unplugged)
    }
}

/** The reason in plain words; never an exception message or a provider host. */
@Composable
private fun problemText(item: DownloadItem): String = when (item.problem) {
    DownloadProblem.NO_SPACE -> if (item.problemNeedBytes != null && item.problemFreeBytes != null) {
        stringResource(R.string.downloads_problem_no_space_known, DownloadFormat.size(item.problemNeedBytes), DownloadFormat.size(item.problemFreeBytes))
    } else stringResource(R.string.downloads_problem_no_space)
    DownloadProblem.LINK_EXPIRED -> stringResource(R.string.downloads_problem_link_expired)
    DownloadProblem.SINGLE_USE_LINK -> stringResource(R.string.downloads_problem_single_use)
    DownloadProblem.UNSUPPORTED_FORMAT -> stringResource(R.string.downloads_problem_unsupported)
    DownloadProblem.NOT_A_VIDEO -> stringResource(R.string.downloads_problem_not_video)
    DownloadProblem.DRIVE_MISSING -> stringResource(R.string.downloads_problem_drive_missing)
    DownloadProblem.PROVIDER_REFUSED -> stringResource(R.string.downloads_problem_refused)
    DownloadProblem.NETWORK -> stringResource(R.string.downloads_problem_network)
    DownloadProblem.UNKNOWN, null -> stringResource(R.string.downloads_problem_unknown)
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun DownloadSheet(item: DownloadItem, reachable: Boolean, onAction: (DownloadAction) -> Unit, onDismiss: () -> Unit) {
    val actions = DownloadActionsPolicy.actionsFor(item.status, reachable)
    val firstAction = DownloadActionsPolicy.focusFirst(actions)
    var confirm by remember { mutableStateOf<DownloadAction?>(null) }
    val first = remember { FocusRequester() }
    val keep = remember { FocusRequester() }
    LaunchedEffect(confirm) {
        GuideFocusRequestLoop.requestUntilLanded(minimumAsks = 2) { (if (confirm != null) keep else first).requestFocusOrFalse() }
    }
    NuvioDialog(
        onDismiss = onDismiss,
        title = listOfNotNull(item.title, DownloadFormat.episodeLine(item)).joinToString("  "),
        subtitle = "${item.providerName}  ·  ${item.streamName}",
        width = 560.dp,
        scrollable = true,
    ) {
        Text(
            text = statusText(item, reachable),
            style = MaterialTheme.typography.titleSmall,
            color = if (item.status == DownloadStatus.FAILED) NuvioTheme.colors.Error else NuvioTheme.colors.TextPrimary,
            fontWeight = FontWeight.Bold,
        )
        if (item.status == DownloadStatus.FAILED) {
            Text(problemText(item), style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextSecondary)
        }
        if (item.status == DownloadStatus.COMPLETED && !reachable) {
            Text(stringResource(R.string.downloads_drive_missing_note), style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextSecondary)
        }
        val pending = confirm
        if (pending != null) {
            Text(
                text = stringResource(R.string.downloads_delete_message, DownloadFormat.size(item.downloadedBytes)),
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextPrimary,
            )
            Button(onClick = { confirm = null }, modifier = Modifier.fillMaxWidth().focusRequester(keep)) {
                Text(stringResource(R.string.downloads_action_keep))
            }
            Button(onClick = { onAction(pending) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (pending == DownloadAction.CANCEL) R.string.downloads_action_cancel else R.string.downloads_action_delete))
            }
        } else {
            actions.forEach { action ->
                Button(
                    onClick = { if (action == DownloadAction.DELETE || action == DownloadAction.CANCEL) confirm = action else onAction(action) },
                    modifier = Modifier.fillMaxWidth().then(if (action == firstAction) Modifier.focusRequester(first) else Modifier),
                ) { Text(actionLabel(action)) }
            }
            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().then(if (firstAction == null) Modifier.focusRequester(first) else Modifier),
            ) { Text(stringResource(R.string.downloads_action_close)) }
        }
    }
}

@Composable
private fun actionLabel(action: DownloadAction): String = stringResource(
    when (action) {
        DownloadAction.PLAY -> R.string.downloads_action_play
        DownloadAction.PAUSE -> R.string.downloads_action_pause
        DownloadAction.RESUME -> R.string.downloads_action_resume
        DownloadAction.RETRY -> R.string.downloads_action_retry
        DownloadAction.CANCEL -> R.string.downloads_action_cancel
        DownloadAction.DELETE -> R.string.downloads_action_delete
    },
)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun StoragePicker(snapshot: DownloadsSnapshot, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val current = remember { FocusRequester() }
    LaunchedEffect(Unit) { GuideFocusRequestLoop.requestUntilLanded(minimumAsks = 2) { current.requestFocusOrFalse() } }
    NuvioDialog(onDismiss = onDismiss, title = stringResource(R.string.downloads_save_to_title), width = 560.dp, scrollable = true) {
        snapshot.volumes.forEach { volume ->
            val selected = volume.id == snapshot.selectedVolumeId
            Button(
                onClick = { onPick(volume.id) },
                modifier = Modifier.fillMaxWidth().then(if (selected) Modifier.focusRequester(current) else Modifier),
            ) {
                Text((if (selected) "✓  " else "") + volume.label + "  ·  " + stringResource(R.string.downloads_storage_free, DownloadFormat.size(volume.freeBytes)))
            }
        }
        if (snapshot.preferredVolumeMissing) {
            Text(stringResource(R.string.downloads_storage_fell_back), style = MaterialTheme.typography.bodySmall, color = NuvioTheme.colors.TextSecondary)
        }
        Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.downloads_action_close)) }
    }
}

