@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.assistant

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.AnswerPhase
import com.nuvio.tv.core.assistant.api.AssistantFailure
import com.nuvio.tv.core.assistant.api.CollectionTabPreview
import com.nuvio.tv.core.assistant.api.FailureAction
import com.nuvio.tv.core.assistant.api.PreviewNotice
import com.nuvio.tv.core.assistant.api.PreviewStatus
import com.nuvio.tv.core.assistant.api.Reply
import com.nuvio.tv.core.assistant.api.RetryRule
import com.nuvio.tv.core.assistant.api.StopReason
import com.nuvio.tv.core.assistant.api.TableCell
import com.nuvio.tv.core.assistant.api.ToolValue
import com.nuvio.tv.core.assistant.api.Turn
import com.nuvio.tv.core.assistant.internal.PreviewCardPolicy
import com.nuvio.tv.core.assistant.internal.chat.AssistantChatController
import com.nuvio.tv.core.assistant.internal.chat.AssistantPanelState
import com.nuvio.tv.core.assistant.internal.chat.PickTargets
import com.nuvio.tv.core.assistant.internal.chat.UndoLinePolicy
import com.nuvio.tv.core.assistant.internal.history.ToolValues
import com.nuvio.tv.ui.components.LightweightCard
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.PosterCardDefaults
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

/*
 * The thread's pieces (PATTERN §2.2, §3.0, §3.0.1, §6) for the TV panel. Hand-ported from NuvioDesktop
 * `internal/ui/AssistantThreadView.kt` + `AssistantCards.kt`, drawn with the prototype's panel pieces. They read
 * [AssistantPanelState] and call [AssistantChatController]; no I/O here.
 *
 * Focus (K3): messages and cards are read-only and never take focus; only buttons, chips, rows, the composer and a
 * pick that opens a details page ([PickTile]) do.
 * [main] is the reply's main control (Apply, Cancel on a removal, Retry, the first choice); the panel focuses it once
 * when the reply lands (§4.3 focus table). Every piece is one of upstream's components (AssistantComponents.kt).
 */

@Composable
internal fun TurnView(
    turn: Turn,
    newest: Boolean,
    state: AssistantPanelState,
    controller: AssistantChatController,
    main: FocusRequester?,
    nowMs: () -> Long,
) {
    Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
        turn.message?.let { UserBubble(it) }
        when (val reply = turn.reply) {
            is Reply.Working -> WorkingLine(state.statusLine, state.steps)
            is Reply.Answer -> AnswerView(turn.id, reply, state, controller)
            is Reply.Preview -> PreviewView(turn, reply, newest, state, controller, main, nowMs)
            is Reply.Question -> QuestionCard(reply, controller, main)
            Reply.NothingToDo -> ReplyText(AssistantCopy.NOTHING_TO_DO)
            is Reply.NoMatches -> PanelCard {
                PanelCardTitle(AssistantCopy.NO_MATCHES_TITLE)
                ReplyText(AssistantCopy.noMatchesBody(reply.criteria), color = NuvioTheme.colors.TextSecondary)
            }
            is Reply.Failed -> FailureCard(turn.id, reply.failure, newest, controller, main)
            is Reply.Stopped -> {
                ReplyText(
                    if (reply.reason == StopReason.USER) AssistantCopy.STOPPED else AssistantCopy.STOPPED_LEFT,
                    color = NuvioTheme.colors.TextSecondary,
                )
                if (newest) {
                    PanelButton(AssistantCopy.ASK_AGAIN, onClick = { controller.askAgain(turn.id) }, modifier = main.orNone())
                }
            }
        }
    }
}

internal fun FocusRequester?.orNone(): Modifier = if (this != null) Modifier.focusRequester(this) else Modifier

/** K3 status line (F2 spinner + one line): the step running now, and under it the steps already done this turn (fixed phrases, no user data). */
@Composable
internal fun WorkingLine(line: String?, steps: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xxs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LoadingIndicator(modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(NuvioTheme.spacing.sm))
            ReplyText(line.orEmpty(), color = NuvioTheme.colors.TextSecondary)
        }
        if (steps.isNotEmpty()) PanelNote(steps.joinToString(" · "), modifier = Modifier.padding(start = 26.dp))
    }
}

/** Answer = text blocks as plain replies (no marker, §3.0), the other blocks on one read-only card. */
@Composable
private fun AnswerView(turnId: String, reply: Reply.Answer, state: AssistantPanelState, controller: AssistantChatController) {
    val chips = reply.blocks.filterIsInstance<AnswerBlock.Chips>().flatMap { it.requests }
    val cardBlocks = reply.blocks.filterNot { it is AnswerBlock.Text || it is AnswerBlock.Chips }
    val firstCard = reply.blocks.indexOfFirst { it !is AnswerBlock.Text && it !is AnswerBlock.Chips }
    val texts = reply.blocks.filterIsInstance<AnswerBlock.Text>()
    val leading = if (firstCard < 0) texts else reply.blocks.take(firstCard).filterIsInstance<AnswerBlock.Text>()
    val trailing = texts - leading.toSet()
    Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
        leading.forEach { ReplyText(it.body) }
        if (cardBlocks.isNotEmpty()) {
            PanelCard { cardBlocks.forEach { AnswerBlockView(turnId, it, state, controller) } }
        }
        trailing.forEach { ReplyText(it.body) }
        when (reply.phase) {
            is AnswerPhase.Cut -> {
                PanelNote(AssistantCopy.CUT)
                PanelButton(AssistantCopy.RETRY, onClick = { controller.tryAgain(turnId) })
            }
            is AnswerPhase.Streaming -> WorkingLine(state.statusLine, state.steps)
            AnswerPhase.Complete -> Unit
        }
        if (chips.isNotEmpty()) ChipRow(chips, onChip = controller::chip)
    }
}

/** One settled, validated block. Labels and formatting are the device's (D32), never the model's. */
@Composable
private fun AnswerBlockView(turnId: String, block: AnswerBlock, state: AssistantPanelState, controller: AssistantChatController) {
    when (block) {
        is AnswerBlock.Text -> ReplyText(block.body)
        is AnswerBlock.Posters -> Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
            block.name?.let { PanelCardTitle(it) }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
                block.ids.forEach { id ->
                    val art = state.titles[id]
                    // Opens the title's details page; a pick with no known page stays a plain, unfocusable picture.
                    if (PickTargets.of(id, art) != null) {
                        PickTile(id, art?.name.orEmpty(), art?.posterUrl)
                    } else {
                        PosterTile(art?.name.orEmpty(), art?.posterUrl, modifier = Modifier.width(72.dp))
                    }
                }
            }
        }
        is AnswerBlock.Stats -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
            block.items.forEach { stat ->
                Column(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(NuvioTheme.radii.md))
                        .background(NuvioTheme.colors.BackgroundElevated)
                        .padding(NuvioTheme.spacing.sm),
                ) {
                    PanelCardTitle(ToolValues.display(stat.fact.value))
                    PanelNote(factLabel(stat.fact.ref), color = NuvioTheme.colors.TextSecondary)
                    stat.note?.let { PanelNote(it) }
                }
            }
        }
        is AnswerBlock.ListFromTool -> Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xxs)) {
            block.title?.let { PanelCardTitle(it) }
            block.rows.forEach { row ->
                val fields = (row as? ToolValue.Obj)?.fields.orEmpty()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        fields[block.show]?.let(ToolValues::display).orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = NuvioTheme.colors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    block.detail?.let { d -> fields[d]?.let { PanelNote(ToolValues.display(it)) } }
                }
            }
            if (block.moreCount > 0) PanelNote(AssistantCopy.andMore(block.moreCount))
        }
        is AnswerBlock.ListOfWords -> Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xxs)) {
            block.title?.let { PanelCardTitle(it) }
            block.items.forEach { ReplyText("•  $it") }
            PanelNote(AssistantCopy.IN_ASSISTANTS_WORDS)
        }
        is AnswerBlock.Table -> Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xxs)) {
            Row(Modifier.fillMaxWidth()) {
                block.columns.forEach { PanelNote(it, color = NuvioTheme.colors.TextSecondary, modifier = Modifier.weight(1f)) }
            }
            block.rows.forEach { row ->
                Row(Modifier.fillMaxWidth()) {
                    row.forEach { cell ->
                        val text = when (cell) {
                            is TableCell.Fact -> ToolValues.display(cell.fact.value)
                            is TableCell.Words -> cell.text
                        }
                        ReplyText(text, modifier = Modifier.weight(1f))
                    }
                }
            }
            if (block.hasModelWords) PanelNote(AssistantCopy.IN_ASSISTANTS_WORDS)
        }
        is AnswerBlock.Guide -> Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xs)) {
            // Channel, programme and times all come from the stored guide (guide_lookup); the model wrote only ids.
            block.slots.mapNotNull { state.programmes[it] }.forEach { slot ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    PanelNote("${slot.start}–${slot.end}", modifier = Modifier.width(84.dp))
                    Column(Modifier.weight(1f)) {
                        ReplyText(slot.title)
                        PanelNote(slot.channel, color = NuvioTheme.colors.TextSecondary)
                    }
                    if (slot.now) PanelNote(AssistantCopy.NOW, color = NuvioTheme.colors.Secondary)
                }
            }
        }
        is AnswerBlock.Progress -> {
            val p = state.progressOf[block.titleId]
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
                PosterTile(p?.name.orEmpty(), p?.posterUrl, modifier = Modifier.width(56.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xxs)) {
                    PanelCardTitle(p?.name ?: block.titleId)
                    if (p != null) {
                        PanelNote(AssistantCopy.progressLine(p), color = NuvioTheme.colors.TextSecondary)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(NuvioTheme.radii.full))
                                .background(NuvioTheme.colors.BackgroundElevated),
                        ) {
                            Box(Modifier.fillMaxWidth(p.percent / 100f).height(4.dp).background(NuvioTheme.colors.Secondary))
                        }
                        p.episodesLeft?.let { PanelNote(AssistantCopy.episodesLeft(it)) }
                    }
                }
            }
        }
        AnswerBlock.Sources -> Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xxs)) {
            val sources = state.sources[turnId].orEmpty()
            if (sources.isNotEmpty()) {
                PanelNote(AssistantCopy.SOURCES)
                // A TV has no browser for these: openSource hands the link over as a QR code (the host port).
                sources.forEach { s -> PanelRow(title = s.title, onClick = { controller.openSource(s.url) }) }
            }
        }
        is AnswerBlock.Chips -> Unit // drawn under the reply (D43)
        is AnswerBlock.SaveAsCollection -> PanelButton(
            AssistantCopy.SAVE_AS_COLLECTION,
            onClick = { controller.send(block.name?.let { "Save these as a collection called $it" } ?: "Save these as a collection") },
        )
    }
}

/** `r2.episodes_left` → "Episodes left": the label is the device's, from the fact's own key. */
internal fun factLabel(ref: String): String {
    val key = ref.split('.').lastOrNull {
        it.toIntOrNull() == null && !(it.length <= 3 && it.startsWith("r") && it.drop(1).toIntOrNull() != null)
    } ?: ref
    return key.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

/** Opens a pick's details page; provided by the panel host, which owns the shell's open-title callback. */
internal val LocalOpenPick = staticCompositionLocalOf<(String) -> Unit> { {} }

/**
 * A pick that opens its details page: upstream's poster card focus (focus-ring border + focused scale, as
 * `ContentCard`), so the D-pad cursor is unmistakable on it. OK opens the title; the panel closes first.
 */
@Composable
private fun PickTile(id: String, name: String, posterUrl: String?) {
    val openPick = LocalOpenPick.current
    val style = PosterCardDefaults.Style
    val shape = RoundedCornerShape(NuvioTheme.radii.sm)
    LightweightCard(
        onClick = { openPick(id) },
        modifier = Modifier.width(72.dp).semantics { contentDescription = AssistantCopy.openTitle(name) },
        shape = shape,
        containerColor = Color.Transparent,
        focusedBorder = Border(border = NuvioTheme.focusRing.border(style.focusedBorderWidth), shape = shape),
        focusedScale = style.focusedScale,
    ) {
        PosterTile(name, posterUrl, modifier = Modifier.fillMaxWidth())
    }
}

/** A cover tile: the real image when it resolves, else the title on the card surface (never a fake cover). */
@Composable
private fun PosterTile(title: String, imageUrl: String?, modifier: Modifier = Modifier, wide: Boolean = false) {
    Box(
        modifier
            .aspectRatio(if (wide) 16f / 9f else 2f / 3f)
            .clip(RoundedCornerShape(NuvioTheme.radii.sm))
            .background(NuvioTheme.colors.BackgroundElevated),
        contentAlignment = Alignment.BottomCenter,
    ) {
        if (imageUrl != null) {
            AsyncImage(model = imageUrl, contentDescription = title, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else if (title.isNotEmpty()) {
            Text(
                title,
                style = MaterialTheme.typography.labelSmall,
                color = NuvioTheme.colors.TextPrimary,
                textAlign = TextAlign.Center,
                maxLines = 3,
                modifier = Modifier.padding(NuvioTheme.spacing.xs),
            )
        }
    }
}

/** The sideways row of chips under the newest reply (§4.3). */
@Composable
internal fun ChipRow(chips: List<String>, onChip: (String) -> Unit, firstFocus: FocusRequester? = null) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = NuvioTheme.spacing.xxs),
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
    ) {
        chips.forEachIndexed { i, chip ->
            PanelChip(chip, onClick = { onChip(chip) }, modifier = if (i == 0) firstFocus.orNone() else Modifier)
        }
    }
}

// ------------------------------------------------------------------ preview (§3.0.1) and the Done line (D44)

@Composable
private fun PreviewView(
    turn: Turn,
    reply: Reply.Preview,
    newest: Boolean,
    state: AssistantPanelState,
    controller: AssistantChatController,
    main: FocusRequester?,
    nowMs: () -> Long,
) {
    val card = reply.card
    when (reply.status) {
        PreviewStatus.REPLACED -> SmallCard(card.caption, card.summary, Icons.Default.SwapHoriz, AssistantCopy.REPLACED)
        PreviewStatus.KEPT -> SmallCard(card.caption, null, Icons.Default.Check, AssistantCopy.KEPT)
        PreviewStatus.EXPIRED -> {
            SmallCard(card.caption, card.summary, Icons.Default.History, AssistantCopy.EXPIRED)
            PanelNote(AssistantCopy.EXPIRED_LINE)
            if (newest && turn.message != null) {
                PanelButton(AssistantCopy.ASK_AGAIN, onClick = { controller.askAgain(turn.id) }, modifier = main.orNone())
            }
        }
        PreviewStatus.APPLIED, PreviewStatus.UNDOING, PreviewStatus.UNDONE -> {
            if (reply.status == PreviewStatus.UNDONE) {
                SmallCard(card.caption, card.summary, Icons.Default.Undo, AssistantCopy.UNDONE)
            } else {
                SmallCard(card.caption, card.summary, Icons.Default.CheckCircle, AssistantCopy.APPLIED, tint = NuvioTheme.colors.Success)
            }
            DoneLine(turn, reply, state.previews[turn.id]?.undoOffered == true, controller, main, nowMs)
        }
        PreviewStatus.LIVE, PreviewStatus.APPLYING, PreviewStatus.APPLY_FAILED -> {
            if (reply.notice == PreviewNotice.REFRESHED_AFTER_STALE) {
                PanelCardTitle(AssistantCopy.STALE_TITLE)
                PanelNote(AssistantCopy.STALE_BODY, color = NuvioTheme.colors.TextSecondary)
            }
            LivePreviewCard(turn, reply, state, controller, main)
            reply.failure?.let { FailureCard(turn.id, it, newest = false, controller = controller, main = null, compact = true) }
        }
    }
}

@Composable
private fun LivePreviewCard(
    turn: Turn,
    reply: Reply.Preview,
    state: AssistantPanelState,
    controller: AssistantChatController,
    main: FocusRequester?,
) {
    val card = reply.card
    val extras = state.previews[turn.id]
    val applying = reply.status == PreviewStatus.APPLYING
    val busy = state.thread?.workingTurn != null || (state.thread?.applyingTurn != null && !applying)
    PanelCard {
        PanelCardTitle(card.caption)
        if (card.summary.isNotEmpty()) PanelNote(card.summary, color = NuvioTheme.colors.TextSecondary)
        // The real rendering: the collection's tabs as cover tiles (S1).
        extras?.collections?.firstOrNull()?.let { collection ->
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
                collection.tabs.forEach { TabTile(it) }
            }
            if (collection.isNew) IconLine(Icons.Default.Add, AssistantCopy.NEW, NuvioTheme.colors.Secondary)
        }
        extras?.details?.forEach { IconLine(Icons.Default.WarningAmber, it, NuvioTheme.colors.Warning, textColor = NuvioTheme.colors.TextSecondary) }
        when {
            // The reducer applies only a Live card: a fresh preview is one message away.
            reply.status == PreviewStatus.APPLY_FAILED -> if (turn.message != null && !busy) {
                PanelButton(AssistantCopy.RETRY, onClick = { controller.askAgain(turn.id) }, primary = true, modifier = Modifier.fillMaxWidth().then(main.orNone()))
            }
            card.destructive -> {
                // DR-48 and K3: a removal is still a preview; its Apply is the verb, Cancel comes first and is
                // focused, so a stray OK removes nothing. No typed word, no hold (DR-33). Android TV has no plain
                // destructive button (its B5 is the hold button), so both are upstream's dialog button: a gap in
                // the hand-over note.
                PanelNote(AssistantCopy.DESTRUCTIVE_FOOTNOTE, color = NuvioTheme.colors.TextSecondary)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
                    if (!applying) {
                        PanelButton(AssistantCopy.CANCEL, onClick = { controller.keep(turn.id) }, modifier = Modifier.weight(1f).then(main.orNone()))
                    }
                    if (!busy) {
                        PanelButton(
                            if (applying) AssistantCopy.APPLYING else AssistantCopy.DELETE,
                            onClick = { controller.apply(turn.id) },
                            busy = applying,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            applying -> PanelButton(AssistantCopy.APPLYING, onClick = {}, primary = true, busy = true, modifier = Modifier.fillMaxWidth().then(main.orNone()))
            card.apply != null && !busy -> {
                PanelButton(AssistantCopy.APPLY, onClick = { controller.apply(turn.id) }, primary = true, modifier = Modifier.fillMaxWidth().then(main.orNone()))
                PanelNote(AssistantCopy.FOOTNOTE, modifier = Modifier.fillMaxWidth())
            }
            else -> PanelNote(AssistantCopy.FOOTNOTE, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun TabTile(tab: CollectionTabPreview) {
    Column(Modifier.width(96.dp), verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xxs)) {
        val image = tab.coverImageUrl?.takeUnless { tab.coverRendersOnApply }
        PosterTile(if (image == null) tab.title else "", image, modifier = Modifier.fillMaxWidth(), wide = true)
        if (image != null) PanelNote(tab.title, color = NuvioTheme.colors.TextPrimary)
    }
}

@Composable
private fun IconLine(icon: ImageVector, text: String, tint: Color, textColor: Color = tint) {
    Row(verticalAlignment = Alignment.Top) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(NuvioTheme.spacing.xs))
        PanelNote(text, color = textColor)
    }
}

@Composable
private fun SmallCard(caption: String, summary: String?, icon: ImageVector, status: String, tint: Color = NuvioTheme.colors.TextSecondary) {
    PanelCard(quiet = true) {
        PanelNote(caption, color = NuvioTheme.colors.TextSecondary)
        summary?.takeIf { it.isNotEmpty() }?.let { PanelNote(it) }
        IconLine(icon, status, tint)
    }
}

/**
 * "Done. It's on all your devices." + Undo while it is offered. DR-50: when Undo's time is up the button turns into
 * the words "Undo is no longer available." ([UndoLinePolicy]); one wait to the deadline, no ticking clock.
 */
@Composable
private fun DoneLine(
    turn: Turn,
    reply: Reply.Preview,
    undoOffered: Boolean,
    controller: AssistantChatController,
    main: FocusRequester?,
    nowMs: () -> Long,
) {
    var now by remember(reply.undoUntilMs) { mutableLongStateOf(nowMs()) }
    LaunchedEffect(reply.undoUntilMs) {
        val until = reply.undoUntilMs ?: return@LaunchedEffect
        val left = until - nowMs()
        if (left > 0) delay(left)
        now = nowMs()
    }
    val done = if (reply.status == PreviewStatus.UNDONE) {
        AssistantCopy.UNDO_DONE
    } else {
        AssistantCopy.DONE + if (PreviewCardPolicy.syncsToOthers(reply.card.kind)) " " + AssistantCopy.DONE_SYNC else ""
    }
    Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xs)) {
        IconLine(Icons.Default.Check, done, NuvioTheme.colors.Success, textColor = NuvioTheme.colors.TextPrimary)
        when (val line = UndoLinePolicy.line(reply, undoOffered, now)) {
            is UndoLinePolicy.Line.ShowUndo ->
                PanelButton(AssistantCopy.UNDO, onClick = { controller.undo(turn.id) }, modifier = main.orNone())
            UndoLinePolicy.Line.PuttingBack -> Row(verticalAlignment = Alignment.CenterVertically) {
                LoadingIndicator(modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(NuvioTheme.spacing.sm))
                PanelNote(AssistantCopy.PUTTING_BACK, color = NuvioTheme.colors.TextSecondary)
            }
            is UndoLinePolicy.Line.Words -> PanelNote(line.text)
            UndoLinePolicy.Line.Nothing -> Unit
        }
        // A failed Undo (U1, or the server down) says why; the change stays as it was applied.
        if (reply.status == PreviewStatus.APPLIED) {
            reply.failure?.let { FailureCard(turn.id, it, newest = false, controller = controller, main = null, compact = true) }
        }
    }
}

// ------------------------------------------------------------------ question and error cards

@Composable
private fun QuestionCard(reply: Reply.Question, controller: AssistantChatController, main: FocusRequester?) {
    PanelCard(quiet = reply.quiet) {
        ReplyText(reply.text)
        if (reply.quiet) {
            reply.picked?.let { IconLine(Icons.Default.Check, it, NuvioTheme.colors.TextSecondary) }
        } else {
            reply.choices.forEachIndexed { i, choice ->
                PanelRow(title = choice, onClick = { controller.send(choice) }, modifier = if (i == 0) main.orNone() else Modifier)
            }
        }
    }
}

/** A row of PATTERN §6 as a card in the thread: what happened, then its actions with the main one first. */
@Composable
internal fun FailureCard(
    turnId: String,
    failure: AssistantFailure,
    newest: Boolean,
    controller: AssistantChatController,
    main: FocusRequester?,
    compact: Boolean = false,
) {
    val actions = if (compact) emptyList() else failure.actions.filter { newest || it != FailureAction.RETRY }
    PanelCard {
        IconLine(Icons.Default.Info, AssistantCopy.failureTitle(failure.copy), NuvioTheme.colors.Warning, textColor = NuvioTheme.colors.TextPrimary)
        ReplyText(AssistantCopy.failureBody(failure.copy, failure), color = NuvioTheme.colors.TextSecondary)
        actions.forEachIndexed { i, action ->
            PanelButton(
                AssistantCopy.action(action),
                onClick = { controller.failureAction(turnId, action) },
                primary = i == 0 && newest && (failure.retry != RetryRule.Never || action == FailureAction.SIGN_IN_TUVORA),
                modifier = Modifier.fillMaxWidth().then(if (i == 0) main.orNone() else Modifier),
            )
        }
    }
}
