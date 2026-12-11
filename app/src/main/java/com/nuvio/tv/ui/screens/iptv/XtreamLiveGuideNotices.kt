package com.nuvio.tv.ui.screens.iptv

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R
import com.nuvio.tv.ui.components.NuvioUndoToast
import com.nuvio.tv.ui.theme.NuvioTheme

/** How long the "quality rechecked" notice stays. */
internal const val QUALITY_NOTICE_MS = 5_000L

/**
 * The notices the guide raises over its picture and rows: a failed replay (Retry), the Recheck outcome, "Add to
 * Multiview", a favourite toggle (Undo) and a hide (Undo).
 *
 * Why this is its own composable: it used to be the tail of [LiveGuide], one ~2,000-line function. 1.30.0 shipped
 * with that function over the size where ART rejected the class on some devices (VerifyError opening the IPTV hub),
 * so the guide is kept as several composables ([GuideShapeTest] fails when [LiveGuide] grows back). Behaviour is
 * unchanged; the focus handoffs stay with the guide, which owns the requesters, and arrive as lambdas.
 *
 * @param restoreRowsFocus puts focus back on the aimed channel's row, else the channel list, else the groups.
 * @param restoreOverlayFocus like [restoreRowsFocus], but behind the video while full screen.
 * @param restoreAfterHide where focus goes when a hide notice is left without Undo.
 * @param undoHide where focus goes when Undo is pressed on a hide notice (the view model's undo follows).
 */
@Composable
internal fun BoxScope.GuideNotices(
    uiState: LiveGuideUiState,
    viewModel: XtreamLiveGuideViewModel,
    fullscreen: Boolean,
    onOpenMultiview: (String?) -> Unit,
    restoreRowsFocus: () -> Unit,
    restoreOverlayFocus: () -> Unit,
    restoreAfterHide: (GuideHideUndoPolicy.Target) -> Unit,
    undoHide: (GuideHideUndoPolicy.Target) -> Unit,
) {
    // A replay that failed to open (portal refusal, request failure) says why and offers Retry, which
    // mints a fresh link for the same programme. Retry takes focus; BACK or any arrow dismisses it
    // and puts focus back in the guide.
    uiState.replayRetry?.let { retry ->
        NuvioUndoToast(
            message = uiState.replayMessage?.let { replayMessageText(it) } ?: uiState.actionError.orEmpty(),
            actionLabel = stringResource(R.string.action_retry),
            onAction = { viewModel.retryReplay() },
            onDismiss = {
                restoreRowsFocus()
                viewModel.dismissError()
            },
            durationMillis = GuideReplayNoticePolicy.RETRY_NOTICE_MS,
            key = retry to uiState.actionError,
            modifier = noticeModifier(fullscreen),
        )
    }

    // F61: the Recheck outcome is PASSIVE like "Added to Multiview" — the row keeps focus, no button.
    uiState.qualityNotice?.let { message ->
        MultiviewPassiveNotice(
            message = message,
            onDismiss = viewModel::dismissQualityNotice,
            durationMillis = QUALITY_NOTICE_MS,
            modifier = noticeModifier(fullscreen),
        )
    }

    // "Add to Multiview": Added is PASSIVE (the row keeps focus); a duplicate or a full queue offers a focusable
    // "Open now". MultiviewQueueNotice decides from QueueResult.offersOpenNow; livePanelOpen counts only the latter.
    uiState.multiviewNotice?.let { result ->
        MultiviewQueueNotice(
            result = result,
            message = when (result) {
                is com.nuvio.tv.core.multiview.QueueResult.Added ->
                    stringResource(R.string.multiview_notice_added, result.count, com.nuvio.tv.core.multiview.MultiviewQueue.MAX)
                is com.nuvio.tv.core.multiview.QueueResult.AlreadyQueued -> stringResource(R.string.multiview_notice_already)
                com.nuvio.tv.core.multiview.QueueResult.Full -> stringResource(R.string.multiview_notice_full)
            },
            openLabel = stringResource(R.string.multiview_notice_open),
            onOpen = { onOpenMultiview(null) },
            onDismiss = { viewModel.dismissMultiviewNotice() },
            onRestoreFocus = restoreOverlayFocus,
            durationMillis = GuideHideUndoPolicy.UNDO_WINDOW_MS,
            modifier = noticeModifier(fullscreen),
        )
    }

    // F03 (owner 2026-10-04): a favourite toggle is confirmed with Undo, like a hide.
    uiState.favoriteNotice?.let { notice ->
        NuvioUndoToast(
            message = stringResource(
                if (notice.added) R.string.iptv_guide_favorite_added else R.string.iptv_guide_favorite_removed,
                notice.channel.name,
            ),
            actionLabel = stringResource(R.string.iptv_guide_hidden_undo),
            onAction = {
                restoreOverlayFocus()
                viewModel.undoFavorite()
            },
            onDismiss = {
                restoreOverlayFocus()
                viewModel.dismissFavoriteNotice(notice)
            },
            durationMillis = GuideHideUndoPolicy.UNDO_WINDOW_MS,
            key = notice,
            modifier = noticeModifier(fullscreen),
        )
    }

    // UX36/UX73: a hide is confirmed with where to unhide it, and Undo. Undo takes focus (the row
    // that had it just left the list); leaving the notice puts focus back in the guide.
    uiState.hideNotice?.let { notice ->
        NuvioUndoToast(
            message = when (notice.sentence) {
                GuideHideUndoPolicy.Sentence.WITH_PLAYLIST ->
                    stringResource(R.string.iptv_guide_hidden_notice, notice.name, notice.playlistName.orEmpty())
                GuideHideUndoPolicy.Sentence.GENERIC ->
                    stringResource(R.string.iptv_guide_hidden_notice_generic, notice.name)
            },
            actionLabel = stringResource(R.string.iptv_guide_hidden_undo),
            onAction = {
                undoHide(notice.target)
                viewModel.undoHide()
            },
            onDismiss = {
                restoreAfterHide(notice.target)
                viewModel.dismissHideNotice(notice)
            },
            durationMillis = GuideHideUndoPolicy.UNDO_WINDOW_MS,
            key = notice,
            // Fullscreen keeps the bottom for the channel/EPG overlay.
            modifier = noticeModifier(fullscreen),
        )
    }
}

/** Fullscreen keeps the bottom for the channel/EPG overlay, so its notices sit at the top. */
private fun BoxScope.noticeModifier(fullscreen: Boolean): Modifier = Modifier
    .align(if (fullscreen) Alignment.TopCenter else Alignment.BottomCenter)
    .padding(vertical = NuvioTheme.spacing.xl, horizontal = NuvioTheme.spacing.xl)
