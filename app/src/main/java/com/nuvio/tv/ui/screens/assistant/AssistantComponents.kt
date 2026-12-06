@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.assistant

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Text as CoreText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.theme.NuvioTheme

/** TV safe margins: 5% of a 960 x 540 dp screen. */
internal val AssistantSafeHorizontal = 48.dp
internal val AssistantSafeVertical = 27.dp

/**
 * The one action button of these screens. Same vocabulary as the Retry button of `ErrorState` and the
 * buttons of `CatalogOrderScreen`: card fill at rest; focus fill, focus ring and a slight lift when the
 * D-pad is on it. [primary] marks the one action a screen is for (Apply, Continue with ChatGPT): it is
 * filled with the accent at rest and under focus, and focus adds a white ring with a gap, because an
 * accent ring on an accent fill would not show (mockup 02c).
 *
 * [busy] turns the button into progress without taking it away, so focus has somewhere to stay.
 * [waiting] keeps it focusable but visibly not ready (a countdown), so the screen is never D-pad dead.
 */
@Composable
internal fun AssistantButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    busy: Boolean = false,
    waiting: Boolean = false,
) {
    val shape = RoundedCornerShape(NuvioTheme.radii.md)
    val muted = busy || waiting
    val filled = primary && !muted
    var focused by remember { mutableStateOf(false) }
    val ringColor = NuvioTheme.colors.FocusContent
    val ringGap = NuvioTheme.spacing.xs
    val ringWidth = NuvioTheme.spacing.xxs
    val ringRadius = NuvioTheme.radii.md + ringGap
    Button(
        onClick = { if (!muted) onClick() },
        enabled = enabled,
        // A disabled TV button still takes focus by default; one that cannot act must not hold the cursor.
        modifier = modifier
            .heightIn(min = 52.dp)
            .onFocusChanged { focused = it.hasFocus }
            .drawBehind {
                if (!filled || !focused) return@drawBehind
                // The ring sits outside the fill with a gap; the button does not grow, so the gap is exact.
                val out = (ringGap + ringWidth / 2).toPx()
                drawRoundRect(
                    color = ringColor,
                    topLeft = Offset(-out, -out),
                    size = Size(size.width + out * 2, size.height + out * 2),
                    cornerRadius = CornerRadius(ringRadius.toPx()),
                    style = Stroke(width = ringWidth.toPx()),
                )
            }
            .focusProperties { canFocus = enabled },
        colors = ButtonDefaults.colors(
            containerColor = if (filled) NuvioTheme.colors.Secondary else NuvioTheme.colors.BackgroundCard,
            contentColor = when {
                muted -> NuvioTheme.colors.TextSecondary
                filled -> NuvioTheme.colors.OnSecondary
                else -> NuvioTheme.colors.TextPrimary
            },
            focusedContainerColor = if (filled) NuvioTheme.colors.Secondary else NuvioTheme.colors.FocusBackground,
            focusedContentColor = when {
                muted -> NuvioTheme.colors.TextSecondary
                filled -> NuvioTheme.colors.OnSecondary
                else -> NuvioTheme.colors.FocusContent
            },
            disabledContainerColor = NuvioTheme.colors.BackgroundCard.copy(alpha = 0.5f),
            disabledContentColor = NuvioTheme.colors.TextDisabled,
        ),
        border = ButtonDefaults.border(
            border = Border(
                border = BorderStroke(
                    NuvioTheme.spacing.hairline,
                    if (primary) NuvioTheme.colors.Secondary else NuvioTheme.colors.Border,
                ),
                shape = shape,
            ),
            // The primary button draws its own ring, outside the fill.
            focusedBorder = if (filled) Border.None else Border(border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs), shape = shape),
        ),
        shape = ButtonDefaults.shape(shape),
        scale = ButtonDefaults.scale(focusedScale = if (filled) 1f else 1.04f),
        contentPadding = PaddingValues(horizontal = NuvioTheme.spacing.xl, vertical = NuvioTheme.spacing.md),
    ) {
        // Icon and Text take the button's content colour, which is set for every state above.
        if (busy) {
            LoadingIndicator(modifier = Modifier.size(NuvioTheme.spacing.xl))
            Spacer(modifier = Modifier.width(NuvioTheme.spacing.sm))
        } else if (icon != null) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(modifier = Modifier.width(NuvioTheme.spacing.sm))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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


/** A read-only fact line: icon + sentence. */
@Composable
internal fun AssistantFactRow(icon: ImageVector, text: String, modifier: Modifier = Modifier, tint: Color = NuvioTheme.colors.Secondary) {
    Row(modifier = modifier, verticalAlignment = Alignment.Top) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.padding(top = 2.dp).size(20.dp))
        Spacer(modifier = Modifier.width(NuvioTheme.spacing.md))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = NuvioTheme.colors.TextPrimary,
        )
    }
}

/** Dims a block that is on screen but out of play (the action bar's neighbours while a save runs). */
internal fun Modifier.assistantDimmed(dimmed: Boolean): Modifier = if (dimmed) alpha(0.45f) else this

// ---------------------------------------------------------------------------------------------
// The chat panel's own pieces (§4.3)
// ---------------------------------------------------------------------------------------------

/** Type sizes inside the 384 dp panel: the mockup's pixels halved, never below 12 sp. */
internal object PanelType {
    val body = 14.sp
    val small = 12.sp
    val chip = 13.sp
    val cardTitle = 15.sp
    val greeting = 22.sp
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
 * The panel's button. [primary] is the one action a card is for (Apply, Try the rest again, Check
 * again, Continue with ChatGPT): filled with the accent at rest and under focus, so it reads as the
 * main action before the D-pad reaches it. Focus adds a white ring with a gap, because an accent ring
 * on an accent fill would not show (mockup 02c). Labels wrap; nothing in the panel is cut off.
 */
@Composable
internal fun PanelButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    busy: Boolean = false,
    fill: Boolean = false,
    icon: ImageVector? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val outer = RoundedCornerShape(NuvioTheme.radii.md)
    val inner = RoundedCornerShape(NuvioTheme.radii.sm)
    val fillColor = when {
        // Saving: the same button, dimmed, so it is still the card's main action while it works.
        primary && busy -> NuvioTheme.colors.Secondary.copy(alpha = 0.35f)
        primary -> NuvioTheme.colors.Secondary
        focused -> NuvioTheme.colors.FocusBackground
        else -> NuvioTheme.colors.BackgroundElevated
    }
    val content = when {
        primary && busy -> NuvioTheme.colors.TextPrimary
        primary -> NuvioTheme.colors.OnSecondary
        busy -> NuvioTheme.colors.TextSecondary
        focused -> NuvioTheme.colors.FocusContent
        else -> NuvioTheme.colors.TextPrimary
    }
    Card(
        onClick = { if (!busy) onClick() },
        modifier = modifier.onFocusChanged { focused = it.isFocused },
        colors = CardDefaults.colors(containerColor = Color.Transparent, focusedContainerColor = Color.Transparent),
        border = CardDefaults.border(
            border = Border.None,
            focusedBorder = Border(
                border = if (primary) BorderStroke(NuvioTheme.spacing.xxs, Color.White) else NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs),
                shape = outer,
            ),
        ),
        shape = CardDefaults.shape(outer),
        scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f),
    ) {
        Row(
            modifier = (if (fill) Modifier.fillMaxWidth() else Modifier)
                .padding(NuvioTheme.spacing.xs)
                .clip(inner)
                .background(fillColor)
                .border(
                    NuvioTheme.spacing.hairline,
                    if (primary) NuvioTheme.colors.Secondary else NuvioTheme.colors.Border,
                    inner,
                )
                .heightIn(min = 36.dp)
                .padding(horizontal = NuvioTheme.spacing.md, vertical = NuvioTheme.spacing.sm),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (busy) {
                LoadingIndicator(modifier = Modifier.size(NuvioTheme.spacing.lg))
                Spacer(modifier = Modifier.width(NuvioTheme.spacing.sm))
            } else if (icon != null) {
                Icon(imageVector = icon, contentDescription = null, tint = content, modifier = Modifier.size(NuvioTheme.spacing.lg))
                Spacer(modifier = Modifier.width(NuvioTheme.spacing.sm))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = PanelType.body),
                color = content,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** A square icon stop of the composer row: mic, Stop, phone, More. */
@Composable
internal fun PanelIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(NuvioTheme.radii.md)
    val accent = NuvioTheme.colors.Secondary
    Card(
        onClick = onClick,
        modifier = modifier
            .size(44.dp)
            .onFocusChanged { focused = it.isFocused },
        colors = CardDefaults.colors(
            containerColor = if (active) accent.copy(alpha = 0.15f) else NuvioTheme.colors.BackgroundCard,
            focusedContainerColor = if (active) accent.copy(alpha = 0.25f) else NuvioTheme.colors.FocusBackground,
        ),
        border = CardDefaults.border(
            border = Border(
                border = BorderStroke(
                    if (active) NuvioTheme.spacing.xxs else NuvioTheme.spacing.hairline,
                    if (active) accent else NuvioTheme.colors.Border,
                ),
                shape = shape,
            ),
            focusedBorder = Border(border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs), shape = shape),
        ),
        shape = CardDefaults.shape(shape),
        scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f),
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (active) accent else if (focused) NuvioTheme.colors.TextPrimary else NuvioTheme.colors.TextSecondary,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

/**
 * The box of the composer. OK opens the keyboard (a stand-in here). What was heard or typed wraps
 * over as many lines as it needs.
 */
@Composable
internal fun PanelField(
    text: String,
    placeholder: String,
    listeningPrompt: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(NuvioTheme.radii.md)
    Card(
        onClick = onClick,
        modifier = modifier.onFocusChanged { focused = it.isFocused },
        colors = CardDefaults.colors(
            containerColor = NuvioTheme.colors.Field,
            focusedContainerColor = NuvioTheme.colors.FocusBackground,
        ),
        border = CardDefaults.border(
            border = Border(border = BorderStroke(NuvioTheme.spacing.hairline, NuvioTheme.colors.Border), shape = shape),
            focusedBorder = Border(border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs), shape = shape),
        ),
        shape = CardDefaults.shape(shape),
        scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .padding(horizontal = NuvioTheme.spacing.md, vertical = NuvioTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = listeningPrompt ?: text.ifBlank { placeholder },
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = PanelType.body),
                color = when {
                    listeningPrompt != null -> NuvioTheme.colors.Secondary
                    text.isBlank() -> NuvioTheme.colors.TextTertiary
                    else -> NuvioTheme.colors.TextPrimary
                },
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(NuvioTheme.spacing.sm))
            Icon(
                imageVector = Icons.Default.Keyboard,
                contentDescription = null,
                tint = if (focused) NuvioTheme.colors.TextPrimary else NuvioTheme.colors.TextTertiary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * A suggestion chip: one D-pad stop. [fill] is the column of the empty chat; without it the chip is
 * as wide as its words, for the sideways row under a reply. The mic marks a chip that opens voice.
 */
@Composable
internal fun PanelChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    opensVoice: Boolean = false,
    fill: Boolean = false,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(NuvioTheme.radii.full)
    Card(
        onClick = onClick,
        modifier = modifier.onFocusChanged { focused = it.isFocused },
        colors = CardDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundCard,
            focusedContainerColor = NuvioTheme.colors.FocusBackground,
        ),
        border = CardDefaults.border(
            border = Border(border = BorderStroke(NuvioTheme.spacing.hairline, NuvioTheme.colors.Border), shape = shape),
            focusedBorder = Border(border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs), shape = shape),
        ),
        shape = CardDefaults.shape(shape),
        scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f),
    ) {
        Row(
            modifier = (if (fill) Modifier.fillMaxWidth() else Modifier)
                .heightIn(min = 38.dp)
                .padding(horizontal = NuvioTheme.spacing.lg, vertical = NuvioTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = PanelType.chip),
                color = if (focused) NuvioTheme.colors.TextPrimary else NuvioTheme.colors.TextSecondary,
                modifier = if (fill) Modifier.weight(1f) else Modifier,
            )
            if (opensVoice) {
                Spacer(modifier = Modifier.width(NuvioTheme.spacing.sm))
                Icon(
                    imageVector = Icons.Default.Mic,
                    contentDescription = null,
                    tint = if (focused) NuvioTheme.colors.TextPrimary else NuvioTheme.colors.TextTertiary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/**
 * One pressable line inside a card or a panel list: a choice, an error's action, a recent chat. The
 * settings rows' vocabulary (card fill, focus fill, ring) at a height that fits four to a card in a
 * 384 dp panel; `SettingsActionRow` is 62 dp and cuts its title at one line.
 */
@Composable
internal fun PanelRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    value: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    checked: Boolean = false,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(NuvioTheme.radii.md)
    Card(
        onClick = { if (enabled) onClick() },
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .focusProperties { canFocus = enabled },
        colors = CardDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundElevated,
            focusedContainerColor = NuvioTheme.colors.FocusBackground,
        ),
        border = CardDefaults.border(
            border = Border(border = BorderStroke(NuvioTheme.spacing.hairline, NuvioTheme.colors.Border), shape = shape),
            focusedBorder = Border(border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs), shape = shape),
        ),
        shape = CardDefaults.shape(shape),
        scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .alpha(if (enabled) 1f else 0.55f)
                .padding(horizontal = NuvioTheme.spacing.md, vertical = NuvioTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = PanelType.body, fontWeight = FontWeight.Medium),
                    color = if (focused) NuvioTheme.colors.FocusContent else NuvioTheme.colors.TextPrimary,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = PanelType.small),
                        color = NuvioTheme.colors.TextTertiary,
                    )
                }
            }
            if (!value.isNullOrBlank()) {
                Spacer(modifier = Modifier.width(NuvioTheme.spacing.sm))
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = PanelType.small),
                    color = NuvioTheme.colors.TextSecondary,
                    textAlign = TextAlign.End,
                    modifier = Modifier.widthIn(max = 140.dp),
                )
            }
            val trailing = if (checked) Icons.Default.Check else icon
            if (trailing != null) {
                Spacer(modifier = Modifier.width(NuvioTheme.spacing.sm))
                Icon(
                    imageVector = trailing,
                    contentDescription = null,
                    tint = if (checked) NuvioTheme.colors.Secondary else NuvioTheme.colors.TextTertiary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/** The user's message: right-aligned, in the accent's tint. Read-only, never a focus stop. */
@Composable
internal fun UserBubble(text: String, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(
        topStart = NuvioTheme.radii.lg,
        topEnd = NuvioTheme.radii.lg,
        bottomStart = NuvioTheme.radii.lg,
        bottomEnd = NuvioTheme.spacing.xs,
    )
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = PanelType.body),
            color = NuvioTheme.colors.TextPrimary,
            modifier = Modifier
                .widthIn(max = 280.dp)
                .clip(shape)
                .background(NuvioTheme.colors.Secondary.copy(alpha = 0.18f))
                .border(NuvioTheme.spacing.hairline, NuvioTheme.colors.Secondary.copy(alpha = 0.35f), shape)
                .padding(horizontal = NuvioTheme.spacing.md, vertical = NuvioTheme.spacing.sm),
        )
    }
}

/** The reply's words: one or two lines, no bubble. */
@Composable
internal fun ReplyText(text: String, modifier: Modifier = Modifier, color: Color = NuvioTheme.colors.TextPrimary) {
    AssistantBodyText(
        text = text,
        modifier = modifier.fillMaxWidth(),
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = PanelType.body),
        color = color,
    )
}

/**
 * A card in the thread. With [readStop] the whole card is one read-only focus stop (a card with no button
 * of its own), so Up can walk back through history one card at a time and the ring shows where the cursor
 * is; the focused stop is brought into view by the scrolling column.
 */
@Composable
internal fun PanelCard(
    modifier: Modifier = Modifier,
    borderColor: Color = NuvioTheme.colors.Border,
    readStop: Boolean = false,
    quiet: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(NuvioTheme.radii.lg)
    val stopModifier = if (readStop) {
        Modifier
            .onFocusChanged { focused = it.isFocused }
            .focusable()
    } else {
        Modifier
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(stopModifier)
            .clip(shape)
            .background(if (quiet) NuvioTheme.colors.BackgroundCard.copy(alpha = 0.5f) else NuvioTheme.colors.BackgroundCard)
            .border(
                width = if (focused) NuvioTheme.spacing.xxs else NuvioTheme.spacing.hairline,
                color = if (focused) NuvioTheme.colors.FocusRing else borderColor,
                shape = shape,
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
        style = MaterialTheme.typography.bodySmall.copy(fontSize = PanelType.small),
        color = color,
    )
}

@Composable
internal fun PanelCardTitle(text: String, modifier: Modifier = Modifier, color: Color = NuvioTheme.colors.TextPrimary) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium.copy(fontSize = PanelType.cardTitle, fontWeight = FontWeight.SemiBold),
        color = color,
        modifier = modifier,
    )
}
