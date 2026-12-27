package com.maps.navigator.ui

import androidx.compose.runtime.Composable
import com.maps.navigator.ui.screens.NavigationScreen
import org.maplibre.android.maps.MapView

/**
 * Thin stateless binding layer connecting [NavigationViewModel] callbacks to [NavigationScreen].
 */
@Composable
fun NavigationScreenHost(
    persistentMapView: MapView,
    viewModel: NavigationViewModel,
    uiState: NavigationUiState,
    isPermanentlyDeniedLocation: Boolean,
    onRequestLocationPermissions: () -> Unit,
    onStartNavigationRequested: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenLocationSettings: () -> Unit
) {
    NavigationScreen(
        persistentMapView = persistentMapView,
        mapController = viewModel.mapController,
        uiState = uiState,
        isPermanentlyDeniedLocation = isPermanentlyDeniedLocation,
        onQueryChanged = viewModel::onSearchQueryChanged,
        onSubmitSearch = viewModel::onSubmitExplicitSearch,
        onClearSearch = viewModel::onClearSearch,
        onSelectDestination = viewModel::onDestinationSelected,
        onSelectRouteIndex = viewModel::onSelectAlternativeIndex,
        onStartNavigation = onStartNavigationRequested,
        onCancelPreview = viewModel::onCancelRoutePreview,
        onEndNavigation = viewModel::onEndNavigation,
        onToggleMute = viewModel::onToggleVoiceMute,
        onRecenter = viewModel::onRecenterCamera,
        onToggle3d = viewModel::onToggle3dPerspective,
        onZoomIn = viewModel::onZoomIn,
        onZoomOut = viewModel::onZoomOut,
        onRequestLocationPermissions = onRequestLocationPermissions,
        onOpenAppSettings = onOpenAppSettings,
        onOpenLocationSettings = onOpenLocationSettings,
        onDismissBanner = viewModel::onDismissBanner,
        onOpenSettings = viewModel::onOpenSettings,
        onCloseSettings = viewModel::onCloseSettings,
        onSaveSettings = viewModel::onSaveEndpointSettings,
        onOpenLayers = viewModel::onOpenLayersDialog,
        onCloseLayers = viewModel::onCloseLayersDialog,
        onUpdateRoadLayers = viewModel::onUpdateRoadLayers,
        onDismissHazard = viewModel::onDismissHazardSelection
    )
}
