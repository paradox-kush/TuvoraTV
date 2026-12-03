package com.nuvio.tv.ui.screens.iptv

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioTheme

/**
 * F61 / S3a: a live channel's learned quality (`FHD 50`) as a small outlined pill beside its name — outlined so it
 * never competes with the filled LIVE / REC badges or the focus fill. Same look as the phone's StreamQualityBadge.
 */
@Composable
internal fun StreamQualityPill(label: String, color: Color, modifier: Modifier = Modifier) {
    val description = stringResource(R.string.stream_quality_badge_cd, label)
    Text(
        text = label,
        color = color,
        fontWeight = FontWeight.Bold,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 12.sp),
        maxLines = 1,
        modifier = modifier
            .semantics { contentDescription = description }
            .border(1.dp, color.copy(alpha = 0.7f), RoundedCornerShape(NuvioTheme.radii.xs))
            .padding(horizontal = 4.dp),
    )
}
