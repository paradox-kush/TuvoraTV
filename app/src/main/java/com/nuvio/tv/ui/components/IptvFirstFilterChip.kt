package com.nuvio.tv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.FilterChip
import androidx.tv.material3.FilterChipDefaults
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioTheme

/**
 * F100: the inline "IPTV first" switch above the source list, drawn as the same pill as the addon
 * filter chips (selected = on). Same setting as Settings → Playback.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun IptvFirstFilterChip(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    var isFocused by remember { mutableStateOf(false) }
    val textColor = if (isFocused || checked) NuvioTheme.colors.OnSecondary else NuvioTheme.colors.TextSecondary
    val shape = RoundedCornerShape(20.dp)
    FilterChip(
        selected = checked,
        onClick = { onCheckedChange(!checked) },
        modifier = modifier.onFocusChanged { isFocused = it.isFocused },
        colors = FilterChipDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundCard,
            focusedContainerColor = NuvioTheme.colors.Secondary,
            selectedContainerColor = NuvioTheme.colors.Secondary,
            focusedSelectedContainerColor = NuvioTheme.colors.Secondary,
            contentColor = textColor,
            focusedContentColor = textColor,
            selectedContentColor = textColor,
            focusedSelectedContentColor = textColor
        ),
        border = FilterChipDefaults.border(
            border = Border(BorderStroke(NuvioTheme.spacing.hairline, NuvioTheme.colors.Border), shape = shape),
            focusedBorder = Border(NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs), shape = shape),
            selectedBorder = Border(BorderStroke(NuvioTheme.spacing.hairline, NuvioTheme.colors.Primary), shape = shape),
            focusedSelectedBorder = Border(NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs), shape = shape)
        ),
        shape = FilterChipDefaults.shape(shape = shape)
    ) {
        Text(text = stringResource(R.string.stream_iptv_first), color = textColor)
    }
}
