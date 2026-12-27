package com.maps.navigator.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Floating quick-access map controls:
 * - Re-center (highlighted whenever automatic camera follow was paused by manual pan)
 * - 3D / 2D camera perspective toggle
 * - Quick Mute / Unmute during active navigation
 * - Zoom + / -
 */
@Composable
fun MapControls(
    isFollowingCamera: Boolean,
    is3dCamera: Boolean,
    isNavigating: Boolean,
    isVoiceMuted: Boolean,
    onRecenter: () -> Unit,
    onToggle3d: () -> Unit,
    onToggleMute: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenLayers: (() -> Unit)? = null
) {
    Column(
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier
    ) {
        if (onOpenLayers != null) {
            Button(
                onClick = onOpenLayers,
                shape = RoundedCornerShape(24.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                modifier = Modifier.height(48.dp)
            ) {
                Text(
                    text = "Livelli",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        if (!isFollowingCamera) {
            Button(
                onClick = onRecenter,
                shape = RoundedCornerShape(24.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                modifier = Modifier.height(48.dp)
            ) {
                Text(
                    text = "◎ Ri-centra",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        if (isNavigating) {
            RoundControlButton(
                label = if (isVoiceMuted) "🔇" else "🔊",
                onClick = onToggleMute
            )
        }

        RoundControlButton(
            label = if (is3dCamera) "3D" else "2D",
            onClick = onToggle3d
        )

        RoundControlButton(
            label = "+",
            onClick = onZoomIn
        )

        RoundControlButton(
            label = "−",
            onClick = onZoomOut
        )
    }
}

@Composable
private fun RoundControlButton(
    label: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
        shadowElevation = 4.dp,
        modifier = Modifier.size(48.dp)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

/**
 * Mandatory OpenStreetMap attribution badge always visible above the bottom sheet.
 */
@Composable
fun OsmAttributionBadge(
    attributionText: String,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
        modifier = modifier
    ) {
        Text(
            text = attributionText,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}
