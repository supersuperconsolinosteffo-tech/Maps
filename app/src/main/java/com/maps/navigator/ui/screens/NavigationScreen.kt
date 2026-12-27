package com.maps.navigator.ui.screens

import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.maps.navigator.map.MapLibreController
import com.maps.navigator.road.RoadLayerSettings
import com.maps.navigator.navigation.SessionMode
import com.maps.navigator.search.SearchResult
import com.maps.navigator.ui.NavigationUiState
import com.maps.navigator.ui.components.HazardInfoCard
import com.maps.navigator.ui.components.ManeuverBanner
import com.maps.navigator.ui.components.MapControls
import com.maps.navigator.ui.components.NextManeuverBanner
import com.maps.navigator.ui.components.OsmAttributionBadge
import com.maps.navigator.ui.components.RoadLayersDialog
import com.maps.navigator.ui.components.RouteSummaryPanel
import com.maps.navigator.ui.components.Speedometer
import com.maps.navigator.voice.VoiceEngineAvailability
import org.maplibre.android.maps.MapView

/**
 * Root navigation screen hosting the single persistent [MapView] via `AndroidView`
 * and switching cleanly between Idle/RoutePreview mode and Active Turn-by-Turn HUD.
 *
 * The [persistentMapView] instance is never recreated on Compose recompositions.
 */
@Composable
fun NavigationScreen(
    persistentMapView: MapView,
    mapController: MapLibreController,
    uiState: NavigationUiState,
    isPermanentlyDeniedLocation: Boolean,
    onQueryChanged: (String) -> Unit,
    onSubmitSearch: () -> Unit,
    onClearSearch: () -> Unit,
    onSelectDestination: (SearchResult) -> Unit,
    onSelectRouteIndex: (Int) -> Unit,
    onStartNavigation: () -> Unit,
    onCancelPreview: () -> Unit,
    onEndNavigation: () -> Unit,
    onToggleMute: () -> Unit,
    onRecenter: () -> Unit,
    onToggle3d: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onRequestLocationPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onDismissBanner: () -> Unit,
    onOpenSettings: () -> Unit,
    onCloseSettings: () -> Unit,
    onSaveSettings: (String, String, String, String, Boolean) -> Unit,
    onOpenLayers: () -> Unit,
    onCloseLayers: () -> Unit,
    onUpdateRoadLayers: ((RoadLayerSettings) -> RoadLayerSettings) -> Unit,
    onDismissHazard: () -> Unit
) {
    val isDark = isSystemInDarkTheme()

    // Road overlays (traffic, cameras, signals) are pushed as data updates; the map layers persist.
    LaunchedEffect(uiState.roadOverlay, uiState.roadLayers) {
        mapController.renderRoadOverlay(uiState.roadOverlay, uiState.roadLayers)
    }

    // Synchronize theme changes with MapLibre style without recreating MapView
    LaunchedEffect(isDark) {
        mapController.ensureStyleMatchesTheme(isDark)
    }

    // Push route & location updates into MapLibre sources only when underlying values change
    LaunchedEffect(
        uiState.navigation.mode,
        uiState.navigation.routes,
        uiState.navigation.selectedRouteIndex,
        uiState.navigation.destination,
        uiState.location
    ) {
        mapController.renderState(
            mode = uiState.navigation.mode,
            routes = uiState.navigation.routes,
            selectedRouteIndex = uiState.navigation.selectedRouteIndex,
            destination = uiState.navigation.destination?.point,
            location = uiState.location
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Center section: full-screen hardware-accelerated persistent MapLibre MapView
        AndroidView(
            factory = {
                mapController.attachMapView(persistentMapView, isDark)
                persistentMapView
            },
            modifier = Modifier.fillMaxSize()
        )

        val mode = uiState.navigation.mode
        val isActiveNav = mode == SessionMode.NAVIGATING || mode == SessionMode.ARRIVED

        if (isActiveNav) {
            ActiveNavigationHud(
                uiState = uiState,
                onToggleMute = onToggleMute,
                onEndNavigation = onEndNavigation,
                onRecenter = onRecenter,
                onToggle3d = onToggle3d,
                onZoomIn = onZoomIn,
                onZoomOut = onZoomOut,
                onOpenLayers = onOpenLayers
            )
        } else {
            RoutePreviewScreen(
                uiState = uiState,
                isPermanentlyDeniedLocation = isPermanentlyDeniedLocation,
                onQueryChanged = onQueryChanged,
                onSubmitSearch = onSubmitSearch,
                onClearSearch = onClearSearch,
                onSelectDestination = onSelectDestination,
                onSelectRouteIndex = onSelectRouteIndex,
                onStartNavigation = onStartNavigation,
                onCancelPreview = onCancelPreview,
                onRequestLocationPermissions = onRequestLocationPermissions,
                onOpenAppSettings = onOpenAppSettings,
                onOpenLocationSettings = onOpenLocationSettings,
                onRecenter = onRecenter,
                onToggle3d = onToggle3d,
                onZoomIn = onZoomIn,
                onZoomOut = onZoomOut,
                onDismissBanner = onDismissBanner,
                onOpenSettings = onOpenSettings,
                onCloseSettings = onCloseSettings,
                onSaveSettings = { light, dark, osrm, photon ->
                    onSaveSettings(light, dark, osrm, photon, isDark)
                },
                onOpenLayers = onOpenLayers
            )
        }

        uiState.hazardSelection?.let { selection ->
            HazardInfoCard(
                selection = selection,
                onDismiss = onDismissHazard,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 14.dp)
            )
        }
    }

    if (uiState.isLayersDialogOpen) {
        RoadLayersDialog(
            layers = uiState.roadLayers,
            trafficStatus = uiState.trafficStatus,
            dataStatus = uiState.roadDataStatus,
            onChange = onUpdateRoadLayers,
            onDismiss = onCloseLayers
        )
    }
}

@Composable
private fun ActiveNavigationHud(
    uiState: NavigationUiState,
    onToggleMute: () -> Unit,
    onEndNavigation: () -> Unit,
    onRecenter: () -> Unit,
    onToggle3d: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onOpenLayers: () -> Unit
) {
    val nav = uiState.navigation
    val progress = nav.progress
    val hasArrived = nav.mode == SessionMode.ARRIVED || (progress?.hasArrived == true)

    Box(modifier = Modifier.fillMaxSize()) {
        // 10.1 Top section: Main maneuver banner + optional secondary micro-turn banner
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .fillMaxWidth()
        ) {
            if (progress != null) {
                val secondary = progress.secondaryInstruction
                ManeuverBanner(
                    instruction = progress.upcomingInstruction,
                    distanceMeters = progress.distanceToNextManeuverMeters,
                    isRerouting = nav.isRerouting,
                    hasSecondaryBelow = secondary != null
                )

                if (secondary != null) {
                    Spacer(modifier = Modifier.height(2.dp))
                    NextManeuverBanner(
                        secondaryInstruction = secondary,
                        gapDistanceMeters = progress.secondaryInstructionDistanceMeters
                    )
                }
            }

            // Discreet status or offline-TTS notice when relevant
            val statusNotice = uiState.statusBannerMessage ?: when (uiState.voiceAvailability) {
                VoiceEngineAvailability.LANGUAGE_UNSUPPORTED ->
                    "Sintesi vocale italiana non installata sul dispositivo."
                else -> null
            }
            if (!statusNotice.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                    shadowElevation = 3.dp
                ) {
                    Text(
                        text = statusNotice,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                    )
                }
            }
        }

        // Bottom stack: Speedometer (lower-left), Quick Controls (lower-right), and Summary Panel
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .fillMaxWidth()
        ) {
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                // 10.3 Lower-left speedometer + OSM attribution
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Speedometer(
                        speedKmh = uiState.location?.smoothedSpeedKmh ?: 0.0,
                        gpsStatus = uiState.gpsStatus,
                        speedLimit = uiState.speedLimitInfo
                    )

                    OsmAttributionBadge(
                        attributionText = uiState.config.mapAttribution
                    )
                }

                // 10.4 Quick controls (Re-center, Audio Mute/Unmute, 3D/2D, Zoom)
                MapControls(
                    isFollowingCamera = uiState.isFollowingCamera,
                    is3dCamera = uiState.is3dCamera,
                    isNavigating = true,
                    isVoiceMuted = uiState.isVoiceMuted,
                    onRecenter = onRecenter,
                    onToggle3d = onToggle3d,
                    onToggleMute = onToggleMute,
                    onZoomIn = onZoomIn,
                    onZoomOut = onZoomOut,
                    onOpenLayers = onOpenLayers
                )
            }

            // 10.5 Bottom navigation summary panel
            RouteSummaryPanel(
                remainingSeconds = progress?.remainingDurationSeconds
                    ?: nav.activeRoute?.totalDurationSeconds
                    ?: 0.0,
                remainingMeters = progress?.remainingDistanceMeters
                    ?: nav.activeRoute?.totalDistanceMeters
                    ?: 0.0,
                destinationTitle = nav.destination?.title.orEmpty(),
                isVoiceMuted = uiState.isVoiceMuted,
                hasArrived = hasArrived,
                onToggleMute = onToggleMute,
                onEndNavigation = onEndNavigation
            )
        }
    }
}
