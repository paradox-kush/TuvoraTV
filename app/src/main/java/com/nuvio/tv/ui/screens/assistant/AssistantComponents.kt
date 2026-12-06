@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.assistant

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Text as CoreText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.IconButtonDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.collection.NuvioButton
import com.nuvio.tv.ui.screens.settings.SettingsActionRow
import com.nuvio.tv.ui.screens.settings.SettingsChoiceChip
import com.nuvio.tv.ui.screens.settings.SettingsDialogActionButton
import com.nuvio.tv.ui.theme.NuvioTheme

/*
 * Ask's pieces on Android TV, each one of upstream's components (DR-29, component catalog K3). Nothing here draws a
 * button, chip, card, field or focus look of its own: the names below only fix which upstream component a K3 item is,
 * so the panel's files read in K3's words.
 *
 *  - B1 primary          → [NuvioButton]                 (`ui/screens/collection/CollectionEditorControls.kt`)
 *  - B2 secondary        → [SettingsDialogActionButton]  (`ui/screens/settings/SettingsDesignSystem.kt`)
 *  - B4 icon button      → tv-material `IconButton` with the vocabulary of upstream's `ActionIconButton`
 *                          (`ui/screens/detail/HeroSection.kt`), which is private to that file
 *  - C5 chip             → [SettingsChoiceChip]
 *  - D1 surface card     → surface tokens only (`BackgroundCard`, `radii.lg`): the catalog has no card component on TV
 *  - rows (More, recent) → [SettingsActionRow]
 *  - E2 confirm dialog   → [NuvioDialog] + two [SettingsDialogActionButton]s, Cancel first and focused
 */

/** TV safe margins: 5 % of a 960 x 540 dp screen (style guide 14.1, rule 1). */
internal val AssistantSafeHorizontal = 48.dp
internal val AssistantSafeVertical = 27.dp

/**
 * B1 or B2. [primary] is the one action a card or screen is for (Apply, Retry, Continue with ChatGPT): upstream's
 * [NuvioButton]. Every other action is upstream's dialog button. [busy] keeps the button where it is, so focus has
 * somewhere to stay while the work runs, and ignores the press; its label says what is happening ("Saving…").
 */
@Composable
internal fun PanelButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    busy: Boolean = false,
) {
    val click = { if (!busy) onClick() }
    if (primary) {
        NuvioButton(onClick = click, modifier = modifier) {
            Text(text = label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
        }
    } else {
        SettingsDialogActionButton(text = label, onClick = click, modifier = modifier)
    }
}

/**
 * B4: a round icon stop of the composer (mic, Stop, Send, More). tv-material's `IconButton` with the colours, ring and
 * shape upstream's `ActionIconButton` uses on the details screen; the icon takes the button's content colour.
 */
@Composable
internal fun PanelIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    IconButton(
        onClick = onClick,
        modifier = modifier.size(NuvioTheme.spacing.xxxl),
        colors = IconButtonDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundCard,
            focusedContainerColor = NuvioTheme.colors.Secondary,
            contentColor = NuvioTheme.colors.TextPrimary,
            focusedContentColor = NuvioTheme.colors.OnSecondary,
        ),
        border = IconButtonDefaults.border(
            focusedBorder = Border(border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs), shape = CircleShape),
        ),
        shape = IconButtonDefaults.shape(shape = CircleShape),
    ) {
        Icon(imageVector = icon, contentDescription = contentDescription)
    }
}

/** C5: a suggestion or refine chip. A suggestion is an action, never a selection, so it is never drawn selected. */
@Composable
internal fun PanelChip(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    SettingsChoiceChip(label = label, selected = false, onClick = onClick, modifier = modifier)
}

/** One pressable line: a More entry, a recent chat, a question's choice, a source. Upstream's settings row. */
@Composable
internal fun PanelRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    checked: Boolean = false,
) {
    if (checked) {
        SettingsActionRow(title = title, subtitle = subtitle, onClick = onClick, modifier = modifier, trailingIcon = Icons.Default.Check)
    } else {
        SettingsActionRow(title = title, subtitle = subtitle, onClick = onClick, modifier = modifier)
    }
}

/**
 * E2: upstream's dialog for a confirm (style guide 12.2): the title is the question, the body says what is lost and
 * what stays, Cancel comes first and takes focus (Android TV), the verb second. Back and a dismiss are Cancel.
 */
@Composable
internal fun AssistantConfirmDialog(
    title: String,
    body: String,
    verb: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { cancelFocus.landFocus() }
    NuvioDialog(onDismiss = onCancel, title = title, subtitle = body) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
            SettingsDialogActionButton(
                text = AssistantCopy.CANCEL,
                onClick = onCancel,
                modifier = Modifier.weight(1f).focusRequester(cancelFocus),
            )
            SettingsDialogActionButton(text = verb, onClick = onConfirm, modifier = Modifier.weight(1f))
        }
    }
}

/** `**bold**` in spec copy marks the fact a sentence turns on; it is drawn in the primary text colour. */
internal fun assistantMarkup(text: String, emphasis: Color): AnnotatedString = buildAnnotatedString {
    text.split("**").forEachIndexed { index, part ->
        if (index % 2 == 1) {
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = emphasis)) { append(part) }
        } else {
            append(part)
        }
    }
}

/** Read-only body copy with `**bold**` support. Never focusable. */
@Composable
internal fun AssistantBodyText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = NuvioTheme.colors.TextSecondary,
    textAlign: TextAlign = TextAlign.Start,
) {
    CoreText(
        text = assistantMarkup(text, emphasis = NuvioTheme.colors.TextPrimary),
        modifier = modifier,
        style = style,
        color = color,
        textAlign = textAlign,
    )
}

/**
 * Asks for focus once per frame until it lands, up to [frames]. A screen that has just replaced the
 * focused control can miss for a few frames; a single request would leave the screen with no cursor.
 */
internal suspend fun FocusRequester.landFocus(frames: Int = 45): Boolean {
    repeat(frames) {
        if (runCatching { requestFocus() }.getOrDefault(false)) return true
        withFrameNanos { }
    }
    return false
}

/**
 * Back on the remote, read before Compose's own handling of it. Compose treats Back as "leave this
 * focus group": with a focusable ancestor it moves focus there and consumes the key, so the press
 * never reaches a `BackHandler` and the screen looks dead. This takes the key first. The handler runs
 * on key-up, and only when this screen also saw the key-down, so the Back that opened a screen never
 * closes it.
 */
@Composable
internal fun Modifier.assistantBackKey(onBack: () -> Unit): Modifier {
    val latest by rememberUpdatedState(onBack)
    var down by remember { mutableStateOf(false) }
    return onPreviewKeyEvent { event ->
        if (event.key != Key.Back && event.key != Key.Escape) return@onPreviewKeyEvent false
        when (event.type) {
            KeyEventType.KeyDown -> down = true
            KeyEventType.KeyUp -> if (down) {
                down = false
                latest()
            }
        }
        true
    }
}

/**
 * K3 "user message": a read-only block on the card surface, at the end of the line. Never a focus stop (K3: messages
 * never take focus). D1 tokens only.
 */
@Composable
internal fun UserBubble(text: String, modifier: Modifier = Modifier) {
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = NuvioTheme.colors.TextPrimary,
            modifier = Modifier
                .widthIn(max = 280.dp)
                .background(NuvioTheme.colors.BackgroundCard, RoundedCornerShape(NuvioTheme.radii.md))
                .padding(horizontal = NuvioTheme.spacing.md, vertical = NuvioTheme.spacing.sm),
        )
    }
}

/** K3 "reply": body text, no bubble, never focusable. */
@Composable
internal fun ReplyText(text: String, modifier: Modifier = Modifier, color: Color = NuvioTheme.colors.TextPrimary) {
    AssistantBodyText(
        text = text,
        modifier = modifier.fillMaxWidth(),
        style = MaterialTheme.typography.bodyMedium,
        color = color,
    )
}

/**
 * D1: a card in the thread, on the card surface with the large radius. It is never a focus stop: only the buttons,
 * chips and rows inside it take focus. [quiet] (a replaced or settled preview) sits on the elevated surface instead.
 */
@Composable
internal fun PanelCard(
    modifier: Modifier = Modifier,
    quiet: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(
                if (quiet) NuvioTheme.colors.BackgroundElevated else NuvioTheme.colors.BackgroundCard,
                RoundedCornerShape(NuvioTheme.radii.lg),
            )
            .padding(NuvioTheme.spacing.md),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
        content = content,
    )
}

/** Small print inside the panel. */
@Composable
internal fun PanelNote(text: String, modifier: Modifier = Modifier, color: Color = NuvioTheme.colors.TextTertiary) {
    AssistantBodyText(
        text = text,
        modifier = modifier,
        style = MaterialTheme.typography.bodySmall,
        color = color,
    )
}

@Composable
internal fun PanelCardTitle(text: String, modifier: Modifier = Modifier, color: Color = NuvioTheme.colors.TextPrimary) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = color,
        modifier = modifier,
    )
}
