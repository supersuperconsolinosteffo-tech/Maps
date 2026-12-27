package com.maps.navigator.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.maps.navigator.location.GpsSignalStatus
import com.maps.navigator.location.SpeedLimitInfo
import com.maps.navigator.ui.theme.AlertRed
import com.maps.navigator.ui.theme.SignalGoodGreen
import com.maps.navigator.ui.theme.WarningAmber
import kotlin.math.roundToInt

/**
 * Glanceable speedometer widget displaying live GPS speed in km/h, GPS fix status,
 * and optional OSM `maxspeed` limit (`--` when unavailable, never fabricated).
 */
@Composable
fun Speedometer(
    speedKmh: Double,
    gpsStatus: GpsSignalStatus,
    speedLimit: SpeedLimitInfo,
    modifier: Modifier = Modifier
) {
    val displaySpeed = if (speedKmh.isFinite() && speedKmh >= 0.0) {
        speedKmh.roundToInt()
    } else {
        0
    }

    val knownLimit = speedLimit.limitKmh
    val isOverLimit = knownLimit != null && displaySpeed > knownLimit + 2

    val signalColor = when (gpsStatus) {
        GpsSignalStatus.LOCKED -> SignalGoodGreen
        GpsSignalStatus.ACQUIRING, GpsSignalStatus.WEAK_SIGNAL -> WarningAmber
        GpsSignalStatus.DISABLED, GpsSignalStatus.PERMISSION_REQUIRED -> AlertRed
        GpsSignalStatus.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val signalLabel = when (gpsStatus) {
        GpsSignalStatus.LOCKED -> "GPS attivo"
        GpsSignalStatus.ACQUIRING -> "Ricerca GPS"
        GpsSignalStatus.WEAK_SIGNAL -> "GPS debole"
        GpsSignalStatus.DISABLED -> "GPS spento"
        GpsSignalStatus.PERMISSION_REQUIRED -> "No permesso"
        GpsSignalStatus.IDLE -> "In attesa"
    }

    Surface(
        modifier = modifier.widthIn(min = 96.dp),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
        border = if (isOverLimit) BorderStroke(2.5.dp, AlertRed) else null,
        shadowElevation = 5.dp
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Text(
                text = displaySpeed.toString(),
                style = MaterialTheme.typography.headlineLarge,
                color = if (isOverLimit) AlertRed else MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.ExtraBold
            )

            Text(
                text = "km/h",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold
            )

            Spacer(modifier = Modifier.height(6.dp))

            // Speed limit indicator: explicit OSM maxspeed or a confidently-established legal default; `--` otherwise
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(28.dp)
                        .background(Color.White, CircleShape)
                        .padding(2.dp)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = Color.White,
                        border = BorderStroke(2.5.dp, AlertRed),
                        modifier = Modifier.size(26.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = knownLimit?.toString() ?: "--",
                                style = MaterialTheme.typography.labelMedium,
                                color = Color.Black,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            if (knownLimit != null) {
                Text(
                    text = if (speedLimit.isFromMapData) "Dato mappa" else "Limite generale",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .background(signalColor, CircleShape)
                )
                Text(
                    text = signalLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
