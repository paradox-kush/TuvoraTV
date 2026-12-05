@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.CardDepthSurface
import com.nuvio.tv.ui.theme.NuvioTheme

/**
 * A live channel as a Home card (catalog H3): the channel logo on the card surface, the channel name and what is on
 * now. Fork-owned, so it is built from upstream's landscape Continue Watching card and nothing of its own: the same
 * [LightweightCard] with the theme focus ring, the same width, artwork height and corner radius, the same card depth
 * ([nuvioCardDepth] on the Continue Watching surface, so the user's depth setting reaches it), the same title style with
 * upstream's [FocusMarqueeText] and the same `textSecondary` second line. One focus target (DR-12).
 *
 * A channel with no guide says so ("No information", the guide's own words, in the muted text colour) instead of a
 * blank line, as the catalog's no-guide state asks.
 */
@Composable
fun LiveChannelCard(
    name: String,
    nowTitle: String?,
    logo: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    cardWidth: Dp = 288.dp,
    imageHeight: Dp = 162.dp,
    cornerRadius: Dp = NuvioTheme.radii.md
) {
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    val clipShape = remember(cornerRadius) { RoundedCornerShape(topStart = cornerRadius, topEnd = cornerRadius) }
    val cardDepthStyle = LocalCardDepthStyle.current
    var focused by remember { mutableStateOf(false) }
    LightweightCard(
        onClick = onClick,
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            .width(cardWidth),
        shape = shape,
        containerColor = Color.Transparent,
        focusedBorder = Border(
            border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs),
            shape = shape
        )
    ) {
        Column(
            modifier = Modifier.nuvioCardDepth(
                shape = shape,
                surface = CardDepthSurface.CONTINUE_WATCHING,
                style = cardDepthStyle
            )
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(imageHeight)
                    .clip(clipShape)
                    .background(NuvioTheme.colors.BackgroundCard),
                contentAlignment = Alignment.Center
            ) {
                if (logo.isNullOrBlank()) {
                    MonochromePosterPlaceholder()
                } else {
                    // A logo is never stretched or cropped: Fit, inset from the card edge.
                    AsyncImage(
                        model = logo,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = NuvioTheme.spacing.xxl, vertical = NuvioTheme.spacing.xl)
                    )
                }
            }
            Column(
                modifier = Modifier.padding(
                    top = NuvioTheme.spacing.xxs,
                    start = NuvioTheme.spacing.xs,
                    end = NuvioTheme.spacing.xs
                )
            ) {
                FocusMarqueeText(
                    text = name,
                    focused = focused,
                    style = MaterialTheme.typography.titleSmall,
                    color = NuvioTheme.colors.TextPrimary
                )
                Text(
                    text = nowTitle?.takeIf { it.isNotBlank() } ?: stringResource(R.string.iptv_guide_no_information),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (nowTitle.isNullOrBlank()) NuvioTheme.colors.TextTertiary else NuvioTheme.extendedColors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
