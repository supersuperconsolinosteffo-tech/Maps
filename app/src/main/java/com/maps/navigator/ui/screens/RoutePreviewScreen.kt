package com.maps.navigator.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maps.navigator.core.AppConfig
import com.maps.navigator.location.GpsSignalStatus
import com.maps.navigator.navigation.SessionMode
import com.maps.navigator.search.SearchResult
import com.maps.navigator.ui.NavigationUiState
import com.maps.navigator.ui.components.MapControls
import com.maps.navigator.ui.components.OsmAttributionBadge
import com.maps.navigator.ui.components.RouteAlternativeLabel
import com.maps.navigator.ui.components.SearchBar
import com.maps.navigator.util.DistanceFormatter
import com.maps.navigator.util.TimeFormatter

/**
 * Overlay screen for Idle map exploration, Photon destination search, permission/GPS
 * status guidance, and multi-route OSRM preview selection.
 */
@Composable
fun RoutePreviewScreen(
    uiState: NavigationUiState,
    isPermanentlyDeniedLocation: Boolean,
    onQueryChanged: (String) -> Unit,
    onSubmitSearch: () -> Unit,
    onClearSearch: () -> Unit,
    onSelectDestination: (SearchResult) -> Unit,
    onSelectRouteIndex: (Int) -> Unit,
    onStartNavigation: () -> Unit,
    onCancelPreview: () -> Unit,
    onRequestLocationPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onRecenter: () -> Unit,
    onToggle3d: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onDismissBanner: () -> Unit,
    onOpenSettings: () -> Unit,
    onCloseSettings: () -> Unit,
    onSaveSettings: (String, String, String, String) -> Unit,
    onOpenLayers: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier.fillMaxSize()) {
        // Top search bar + status/permission cards
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .fillMaxWidth()
        ) {
            SearchBar(
                query = uiState.searchQuery,
                isLoading = uiState.isSearchLoading,
                suggestions = uiState.searchSuggestions,
                recentSearches = uiState.recentSearches,
                onQueryChanged = onQueryChanged,
                onSubmitSearch = onSubmitSearch,
                onClearQuery = onClearSearch,
                onSelectResult = onSelectDestination,
                onOpenSettings = onOpenSettings
            )

            // Permission / GPS status guidance
            if (!uiState.hasFineLocationPermission && !uiState.hasCoarseLocationPermission) {
                Spacer(modifier = Modifier.height(8.dp))
                PermissionOrGpsCard(
                    message = if (isPermanentlyDeniedLocation) {
                        "Il permesso di posizione è disattivato. Aprilo nelle Impostazioni Android per usare il navigatore GPS."
                    } else {
                        "Il permesso di posizione serve per mostrare il veicolo sulla mappa e calcolare il percorso."
                    },
                    actionLabel = if (isPermanentlyDeniedLocation) "Impostazioni" else "Concedi GPS",
                    onAction = if (isPermanentlyDeniedLocation) onOpenAppSettings else onRequestLocationPermissions
                )
            } else if (!uiState.hasFineLocationPermission && uiState.hasCoarseLocationPermission) {
                Spacer(modifier = Modifier.height(8.dp))
                PermissionOrGpsCard(
                    message = "È attiva solo la posizione approssimativa. Concedi la posizione precisa per la guida turn-by-turn.",
                    actionLabel = "Posizione precisa",
                    onAction = if (isPermanentlyDeniedLocation) onOpenAppSettings else onRequestLocationPermissions
                )
            } else if (uiState.gpsStatus == GpsSignalStatus.DISABLED) {
                Spacer(modifier = Modifier.height(8.dp))
                PermissionOrGpsCard(
                    message = "Il GPS del dispositivo è disattivato. Attivalo per il posizionamento satellitare.",
                    actionLabel = "Attiva GPS",
                    onAction = onOpenLocationSettings
                )
            }

            // Network / routing status message
            if (!uiState.statusBannerMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 4.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = uiState.statusBannerMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onDismissBanner) {
                            Text("OK")
                        }
                    }
                }
            }
        }

        // Right-side map quick controls
        MapControls(
            isFollowingCamera = uiState.isFollowingCamera,
            is3dCamera = uiState.is3dCamera,
            isNavigating = false,
            isVoiceMuted = uiState.isVoiceMuted,
            onRecenter = onRecenter,
            onToggle3d = onToggle3d,
            onToggleMute = {},
            onZoomIn = onZoomIn,
            onZoomOut = onZoomOut,
            onOpenLayers = onOpenLayers,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 14.dp)
        )

        // Bottom section: OSM attribution + route preview card or loading state
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .fillMaxWidth()
        ) {
            OsmAttributionBadge(
                attributionText = uiState.config.mapAttribution,
                modifier = Modifier
                    .align(Alignment.Start)
                    .padding(start = 12.dp, bottom = 6.dp)
            )

            if (uiState.isCalculatingRoute) {
                Surface(
                    shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 8.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier.padding(24.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                        Spacer(modifier = Modifier.width(14.dp))
                        Text(
                            text = "Calcolo percorso stradale…",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                }
            } else if (uiState.navigation.mode == SessionMode.ROUTE_PREVIEW &&
                uiState.navigation.routes.isNotEmpty()
            ) {
                RoutePreviewBottomPanel(
                    uiState = uiState,
                    onSelectRouteIndex = onSelectRouteIndex,
                    onStartNavigation = onStartNavigation,
                    onCancelPreview = onCancelPreview
                )
            }
        }
    }

    if (uiState.isSettingsDialogOpen) {
        ProviderConfigurationDialog(
            config = uiState.config,
            onDismiss = onCloseSettings,
            onSave = onSaveSettings
        )
    }
}

@Composable
private fun RoutePreviewBottomPanel(
    uiState: NavigationUiState,
    onSelectRouteIndex: (Int) -> Unit,
    onStartNavigation: () -> Unit,
    onCancelPreview: () -> Unit
) {
    val nav = uiState.navigation
    val selectedAlt = nav.activeRouteAlternative ?: return

    Surface(
        shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 10.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp)
        ) {
            Text(
                text = nav.destination?.title ?: "Destinazione",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            val subtitle = nav.destination?.subtitle.orEmpty()
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Primary summary row
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = TimeFormatter.formatDuration(selectedAlt.route.totalDurationSeconds),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.ExtraBold
                )
                Text(
                    text = DistanceFormatter.format(selectedAlt.route.totalDistanceMeters),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Arrivo ${TimeFormatter.formatEta(selectedAlt.route.totalDurationSeconds)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Alternative routes selector strip (immediate switch without extra network call)
            if (nav.routes.size > 1) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                ) {
                    nav.routes.forEachIndexed { idx, alt ->
                        RouteAlternativeLabel(
                            alternative = alt,
                            isSelected = idx == nav.selectedRouteIndex,
                            index = idx,
                            onSelect = { onSelectRouteIndex(idx) }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedButton(
                    onClick = onCancelPreview,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                ) {
                    Text("Annulla", fontWeight = FontWeight.SemiBold)
                }

                Button(
                    onClick = onStartNavigation,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1.6f)
                        .height(50.dp)
                ) {
                    Text("▲ Avvia navigazione", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun PermissionOrGpsCard(
    message: String,
    actionLabel: String,
    onAction: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 4.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Button(
                onClick = onAction,
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
private fun ProviderConfigurationDialog(
    config: AppConfig,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String) -> Unit
) {
    var lightStyle by remember(config) { mutableStateOf(config.mapStyleLightUrl) }
    var darkStyle by remember(config) { mutableStateOf(config.mapStyleDarkUrl) }
    var osrmUrl by remember(config) { mutableStateOf(config.osrmBaseUrl) }
    var photonUrl by remember(config) { mutableStateOf(config.photonBaseUrl) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Configurazione Servizi") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = lightStyle,
                    onValueChange = { lightStyle = it },
                    label = { Text("Stile mappa chiaro (Vector JSON)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = darkStyle,
                    onValueChange = { darkStyle = it },
                    label = { Text("Stile mappa scuro (Vector JSON)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = osrmUrl,
                    onValueChange = { osrmUrl = it },
                    label = { Text("Server routing OSRM") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = photonUrl,
                    onValueChange = { photonUrl = it },
                    label = { Text("Server ricerca Photon") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSave(lightStyle, darkStyle, osrmUrl, photonUrl) }) {
                Text("Salva")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Annulla")
            }
        }
    )
}
