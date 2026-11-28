package com.maps.navigator.ui.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maps.navigator.navigation.NavigationInstruction
import com.maps.navigator.ui.theme.ManeuverBannerGreenDark
import com.maps.navigator.util.DistanceFormatter

/**
 * Compact secondary upcoming maneuver banner displayed immediately beneath [ManeuverBanner]
 * only when a subsequent turn follows closely after the primary maneuver.
 */
@Composable
fun NextManeuverBanner(
    secondaryInstruction: NavigationInstruction,
    gapDistanceMeters: Double?,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(
            topStart = 4.dp,
            topEnd = 4.dp,
            bottomStart = 16.dp,
            bottomEnd = 16.dp
        ),
        color = ManeuverBannerGreenDark,
        shadowElevation = 4.dp
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp)
        ) {
            ManeuverIcon(
                type = secondaryInstruction.type,
                exitNumber = secondaryInstruction.exitNumber,
                tint = Color.White,
                size = 24.dp
            )

            Spacer(modifier = Modifier.width(10.dp))

            val gapSuffix = if (gapDistanceMeters != null && gapDistanceMeters > 0.0) {
                " · ${DistanceFormatter.format(gapDistanceMeters)}"
            } else {
                ""
            }

            Text(
                text = "${secondaryInstruction.secondaryShortText}$gapSuffix",
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
