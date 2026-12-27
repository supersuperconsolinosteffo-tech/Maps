package com.maps.navigator.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.maps.navigator.AppContainer
import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.DispatcherProvider
import com.maps.navigator.location.GpsSignalStatus
import com.maps.navigator.location.LocationData
import com.maps.navigator.location.LocationRepository
import com.maps.navigator.location.LocationTrackingMode
import com.maps.navigator.location.SpeedLimitInfo
import com.maps.navigator.road.HazardSelection
import com.maps.navigator.road.RoadIntelligenceCoordinator
import com.maps.navigator.road.RoadLayerSettings
import com.maps.navigator.road.RoadOverlayPayload
import com.maps.navigator.road.RoadDataStatus
import com.maps.navigator.road.TrafficServiceStatus
import com.maps.navigator.map.MapLibreController
import com.maps.navigator.navigation.NavigationEngine
import com.maps.navigator.navigation.NavigationState
import com.maps.navigator.navigation.SessionMode
import com.maps.navigator.routing.RoutingProvider
import com.maps.navigator.routing.RoutingRequestOptions
import com.maps.navigator.search.SearchRepository
import com.maps.navigator.search.SearchResult
import com.maps.navigator.service.NavigationLocationService
import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.voice.VoiceEngineAvailability
import com.maps.navigator.voice.VoiceGuidanceManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Consolidated, immutable UI state collected once per screen with lifecycle awareness.
 */
data class NavigationUiState(
    val navigation: NavigationState = NavigationState(),
    val location: LocationData? = null,
    val gpsStatus: GpsSignalStatus = GpsSignalStatus.IDLE,
    val hasFineLocationPermission: Boolean = false,
    val hasCoarseLocationPermission: Boolean = false,
    val searchQuery: String = "",
    val isSearchLoading: Boolean = false,
    val searchSuggestions: List<SearchResult> = emptyList(),
    val recentSearches: List<SearchResult> = emptyList(),
    val isCalculatingRoute: Boolean = false,
    val statusBannerMessage: String? = null,
    val isFollowingCamera: Boolean = true,
    val is3dCamera: Boolean = true,
    val isVoiceMuted: Boolean = false,
    val voiceAvailability: VoiceEngineAvailability = VoiceEngineAvailability.INITIALIZING,
    val speedLimitInfo: SpeedLimitInfo = SpeedLimitInfo.UNAVAILABLE,
    val isSettingsDialogOpen: Boolean = false,
    val config: AppConfig = AppConfig(),
    val roadLayers: RoadLayerSettings = RoadLayerSettings(),
    val roadOverlay: RoadOverlayPayload = RoadOverlayPayload.EMPTY,
    val trafficStatus: TrafficServiceStatus = TrafficServiceStatus.DISABLED,
    val roadDataStatus: RoadDataStatus = RoadDataStatus.IDLE,
    val hazardSelection: HazardSelection? = null,
    val isLayersDialogOpen: Boolean = false
)

private data class RoadUiSlice(
    val speedLimit: SpeedLimitInfo,
    val roadLayers: RoadLayerSettings,
    val overlay: RoadOverlayPayload,
    val trafficStatus: TrafficServiceStatus,
    val dataStatus: RoadDataStatus
)

private data class SearchAndStatusState(
    val query: String = "",
    val isSearching: Boolean = false,
    val suggestions: List<SearchResult> = emptyList(),
    val recents: List<SearchResult> = emptyList(),
    val isCalculatingRoute: Boolean = false,
    val bannerMessage: String? = null,
    val hasFinePermission: Boolean = false,
    val hasCoarsePermission: Boolean = false,
    val hazardSelection: HazardSelection? = null,
    val isSettingsOpen: Boolean = false,
    val isLayersOpen: Boolean = false
)

/**
 * Lightweight MVVM coordinator bridging location, Photon search, OSRM routing,
 * the pure [NavigationEngine], [VoiceGuidanceManager], and [MapLibreController].
 *
 * Ensures all network and geometric operations execute off the Main Thread and
 * cancels obsolete requests cleanly.
 */
class NavigationViewModel(
    private val appContext: Context,
    private val dispatchers: DispatcherProvider,
    private val locationRepository: LocationRepository,
    private val searchRepository: SearchRepository,
    private val routingProvider: RoutingProvider,
    private val navigationEngine: NavigationEngine,
    private val voiceGuidanceManager: VoiceGuidanceManager,
    val mapController: MapLibreController,
    private val roadIntelligence: RoadIntelligenceCoordinator,
    private val hasFinePermissionCheck: () -> Boolean,
    private val hasCoarsePermissionCheck: () -> Boolean,
    private val configState: StateFlow<AppConfig>,
    private val onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit
) : ViewModel() {

    private val localState = MutableStateFlow(
        SearchAndStatusState(
            recents = searchRepository.getRecentSelections(),
            hasFinePermission = hasFinePermissionCheck(),
            hasCoarsePermission = hasCoarsePermissionCheck()
        )
    )

    private var searchDebounceJob: Job? = null
    private var routeCalculationJob: Job? = null
    private var activeRerouteJob: Job? = null
    private var pendingDestinationAwaitingFix: SearchResult? = null
    private val routeRequestCounter = AtomicLong(0L)

    private val roadUiFlow = combine(
        roadIntelligence.speedLimit,
        roadIntelligence.layerSettings,
        roadIntelligence.overlay,
        roadIntelligence.trafficStatus,
        roadIntelligence.dataStatus
    ) { speedLimit, layers, overlay, traffic, data ->
        RoadUiSlice(speedLimit, layers, overlay, traffic, data)
    }

    val uiState: StateFlow<NavigationUiState> = combine(
        navigationEngine.state,
        locationRepository.currentLocation,
        locationRepository.signalStatus,
        localState,
        combine(
            mapController.cameraController.isFollowingUser,
            mapController.cameraController.is3dPerspectiveEnabled,
            voiceGuidanceManager.isMuted,
            voiceGuidanceManager.availability,
            combine(mapController.mapErrorMessage, configState, roadUiFlow) { mapErr, cfg, road ->
                Triple(mapErr, cfg, road)
            }
        ) { following, is3d, muted, voiceAvail, (mapErr, cfg, road) ->
             AuxUiSlice(following, is3d, muted, voiceAvail, mapErr, cfg, road)
        }
    ) { navState, loc, gpsStatus, local, aux ->
        val mergedBanner = local.bannerMessage
            ?: navState.rerouteErrorMessage
            ?: aux.mapError

        NavigationUiState(
            navigation = navState,
            location = loc,
            gpsStatus = gpsStatus,
            hasFineLocationPermission = local.hasFinePermission,
            hasCoarseLocationPermission = local.hasCoarsePermission,
            searchQuery = local.query,
            isSearchLoading = local.isSearching,
            searchSuggestions = local.suggestions,
            recentSearches = local.recents,
            isCalculatingRoute = local.isCalculatingRoute,
            statusBannerMessage = mergedBanner,
            isFollowingCamera = aux.following,
            is3dCamera = aux.is3d,
            isVoiceMuted = aux.muted,
            voiceAvailability = aux.voiceAvail,
            speedLimitInfo = aux.road.speedLimit,
            isSettingsDialogOpen = local.isSettingsOpen,
            config = aux.config,
            roadLayers = aux.road.roadLayers,
            roadOverlay = aux.road.overlay,
            trafficStatus = aux.road.trafficStatus,
            roadDataStatus = aux.road.dataStatus,
            hazardSelection = local.hazardSelection,
            isLayersDialogOpen = local.isLayersOpen
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = NavigationUiState(
            hasFineLocationPermission = hasFinePermissionCheck(),
            hasCoarseLocationPermission = hasCoarsePermissionCheck(),
            config = configState.value
        )
    )

    private data class AuxUiSlice(
        val following: Boolean,
        val is3d: Boolean,
        val muted: Boolean,
        val voiceAvail: VoiceEngineAvailability,
        val mapError: String?,
        val config: AppConfig,
        val road: RoadUiSlice
    )

    init {
        mapController.onAlternativeRouteTapped = { routeId ->
            onSelectAlternativeById(routeId)
        }
        mapController.onViewportIdle = { bounds, zoom, center ->
            roadIntelligence.onViewportChanged(bounds, zoom, center)
        }
        mapController.onHazardSelected = { selection ->
            localState.value = localState.value.copy(hazardSelection = selection)
        }
        viewModelScope.launch {
            navigationEngine.state
                .map { it.activeRoute }
                .distinctUntilChangedBy { it?.id }
                .collect { route -> roadIntelligence.onRouteChanged(route) }
        }

        locationRepository.refreshPermissionsAndStatus()
        if (hasFinePermissionCheck() || hasCoarsePermissionCheck()) {
            locationRepository.seedFromLastKnownLocation()
        }

        observeLiveLocationUpdates()
    }

    private fun observeLiveLocationUpdates() {
        viewModelScope.launch {
            locationRepository.currentLocation.collect { location ->
                if (location == null) return@collect

                // Complete any pending route preview calculation that was waiting for an initial GPS fix
                val awaitingDest = pendingDestinationAwaitingFix
                if (awaitingDest != null) {
                    pendingDestinationAwaitingFix = null
                    requestRoutesToDestination(location.point, awaitingDest)
                    return@collect
                }

                if (navigationEngine.state.value.mode == SessionMode.NAVIGATING) {
                    val event = withContext(dispatchers.default) {
                        navigationEngine.onLocationUpdated(location)
                    }
                    val updatedNav = navigationEngine.state.value
                    val progress = updatedNav.progress

                    if (progress != null) {
                        // Do not keep announcing instructions belonging to an abandoned route
                        // while off-route or while an adaptive reroute is in flight.
                        val isOnActiveCorridor = !updatedNav.isRerouting &&
                            progress.distanceFromRouteMeters <= configState.value.deviationThresholdMeters * 1.35
                        if (isOnActiveCorridor) {
                            voiceGuidanceManager.onProgressUpdated(progress, location.smoothedSpeedKmh)
                        }
                    }

                    when (event) {
                        is NavigationEngine.EngineEvent.RerouteRequested -> {
                            triggerAutomaticReroute(event)
                        }
                        is NavigationEngine.EngineEvent.Arrived -> {
                            NavigationLocationService.stop(appContext)
                            locationRepository.setTrackingMode(LocationTrackingMode.IDLE)
                        }
                        NavigationEngine.EngineEvent.None -> Unit
                    }
                }

                // Road intelligence (speed limit, cameras, traffic) consumes the same fix; it never blocks navigation.
                roadIntelligence.onLocation(location, navigationEngine.state.value)
            }
        }
    }

    fun onPermissionsUpdated() {
        val fine = hasFinePermissionCheck()
        val coarse = hasCoarsePermissionCheck()
        localState.value = localState.value.copy(
            hasFinePermission = fine,
            hasCoarsePermission = coarse
        )
        locationRepository.refreshPermissionsAndStatus()
        if (fine || coarse) {
            locationRepository.seedFromLastKnownLocation()
            if (locationRepository.currentLocation.value == null &&
                navigationEngine.state.value.mode == SessionMode.IDLE
            ) {
                locationRepository.setTrackingMode(LocationTrackingMode.SINGLE_FIX)
            }
        }
    }

    fun onSearchQueryChanged(newQuery: String) {
        searchDebounceJob?.cancel()
        localState.value = localState.value.copy(
            query = newQuery,
            bannerMessage = null
        )

        val trimmed = newQuery.trim()
        val cfg = configState.value
        if (trimmed.length < cfg.searchMinQueryLength) {
            localState.value = localState.value.copy(
                isSearching = false,
                suggestions = emptyList(),
                recents = searchRepository.getRecentSelections()
            )
            return
        }

        searchDebounceJob = viewModelScope.launch {
            delay(cfg.searchDebounceMs)
            localState.value = localState.value.copy(isSearching = true)
            val biasPoint = locationRepository.currentLocation.value?.point
            val result = withContext(dispatchers.io) {
                searchRepository.autocomplete(trimmed, biasPoint)
            }
            when (result) {
                is AppResult.Success -> {
                    val emptyMsg = if (result.data.isEmpty()) "Destinazione non trovata." else null
                    localState.value = localState.value.copy(
                        isSearching = false,
                        suggestions = result.data,
                        bannerMessage = emptyMsg
                    )
                }
                is AppResult.Error -> {
                    localState.value = localState.value.copy(
                        isSearching = false,
                        suggestions = emptyList(),
                        bannerMessage = result.userMessage
                    )
                }
            }
        }
    }

    fun onSubmitExplicitSearch() {
        val trimmed = localState.value.query.trim()
        if (trimmed.length < 3) return
        searchDebounceJob?.cancel()

        searchDebounceJob = viewModelScope.launch {
            localState.value = localState.value.copy(isSearching = true, bannerMessage = null)
            val biasPoint = locationRepository.currentLocation.value?.point
            val result = withContext(dispatchers.io) {
                searchRepository.explicitSearch(trimmed, biasPoint)
            }
            when (result) {
                is AppResult.Success -> {
                    localState.value = localState.value.copy(
                        isSearching = false,
                        suggestions = result.data,
                        bannerMessage = if (result.data.isEmpty()) "Destinazione non trovata." else null
                    )
                }
                is AppResult.Error -> {
                    localState.value = localState.value.copy(
                        isSearching = false,
                        bannerMessage = result.userMessage
                    )
                }
            }
        }
    }

    fun onClearSearch() {
        searchDebounceJob?.cancel()
        localState.value = localState.value.copy(
            query = "",
            isSearching = false,
            suggestions = emptyList(),
            recents = searchRepository.getRecentSelections(),
            bannerMessage = null
        )
    }

    fun onDestinationSelected(destination: SearchResult) {
        searchDebounceJob?.cancel()
        searchRepository.recordSelection(destination)

        localState.value = localState.value.copy(
            query = destination.title,
            isSearching = false,
            suggestions = emptyList(),
            recents = searchRepository.getRecentSelections(),
            bannerMessage = null
        )

        val originLoc = locationRepository.currentLocation.value
            ?: locationRepository.seedFromLastKnownLocation()

        if (originLoc == null) {
            if (!hasFinePermissionCheck() && !hasCoarsePermissionCheck()) {
                localState.value = localState.value.copy(
                    bannerMessage = "Concedi il permesso di posizione per calcolare il percorso dalla tua posizione."
                )
                return
            }
            pendingDestinationAwaitingFix = destination
            localState.value = localState.value.copy(
                isCalculatingRoute = true,
                bannerMessage = "Acquisizione posizione GPS attuale…"
            )
            locationRepository.setTrackingMode(LocationTrackingMode.SINGLE_FIX)
            return
        }

        requestRoutesToDestination(originLoc.point, destination)
    }

    private fun requestRoutesToDestination(origin: GeoPoint, destination: SearchResult) {
        routeCalculationJob?.cancel()
        val requestId = routeRequestCounter.incrementAndGet()

        localState.value = localState.value.copy(
            isCalculatingRoute = true,
            bannerMessage = null
        )

        routeCalculationJob = viewModelScope.launch {
            val cfg = configState.value
            val currentLoc = locationRepository.currentLocation.value
            val movingBearing = currentLoc?.bearingDegrees?.takeIf {
                currentLoc.hasReliableMovingBearing(cfg.minReliableHeadingSpeedKmh)
            }
            val options = RoutingRequestOptions(
                maxAlternatives = cfg.maxAlternativesRequested,
                originBearingDegrees = movingBearing,
                bearingToleranceDegrees = cfg.rerouteBearingToleranceDegrees,
                allowUnconstrainedFallback = true
            )

            val result = withContext(dispatchers.io) {
                routingProvider.calculateRoutes(
                    origin = origin,
                    destination = destination.point,
                    options = options
                )
            }
            if (requestId != routeRequestCounter.get()) return@launch

            when (result) {
                is AppResult.Success -> {
                    val latestLoc = locationRepository.currentLocation.value
                    navigationEngine.setRoutePreview(
                        destination = destination,
                        alternatives = result.data,
                        initialOrigin = origin,
                        initialLocation = latestLoc
                    )
                    localState.value = localState.value.copy(
                        isCalculatingRoute = false,
                        bannerMessage = null
                    )
                }
                is AppResult.Error -> {
                    localState.value = localState.value.copy(
                        isCalculatingRoute = false,
                        bannerMessage = result.userMessage
                    )
                }
            }
        }
    }

    fun onSelectAlternativeIndex(index: Int) {
        val currentLoc = locationRepository.currentLocation.value
        val changed = navigationEngine.selectRouteAlternative(index, currentLoc)
        if (changed) {
            voiceGuidanceManager.onRouteChanged()
        }
    }

    private fun onSelectAlternativeById(routeId: String) {
        val currentLoc = locationRepository.currentLocation.value
        val changed = navigationEngine.selectRouteById(routeId, currentLoc)
        if (changed) {
            voiceGuidanceManager.onRouteChanged()
        }
    }

    fun onStartNavigation() {
        if (!hasFinePermissionCheck() && !hasCoarsePermissionCheck()) {
            localState.value = localState.value.copy(
                bannerMessage = "Permesso GPS necessario per avviare la navigazione."
            )
            return
        }
        val currentLoc = locationRepository.currentLocation.value
        val started = navigationEngine.startNavigation(currentLoc)
        if (!started) return

        voiceGuidanceManager.ensureInitialized()
        voiceGuidanceManager.onRouteChanged()
        locationRepository.setTrackingMode(LocationTrackingMode.ACTIVE_NAVIGATION)
        NavigationLocationService.start(appContext)
        mapController.recenter()

        // Speak initial upcoming maneuver if available
        navigationEngine.state.value.progress?.let { prog ->
            voiceGuidanceManager.onProgressUpdated(prog, currentLoc?.smoothedSpeedKmh ?: 0.0)
        }
    }

    fun onCancelRoutePreview() {
        routeCalculationJob?.cancel()
        pendingDestinationAwaitingFix = null
        navigationEngine.stopNavigation()
        locationRepository.setTrackingMode(LocationTrackingMode.IDLE)
        localState.value = localState.value.copy(
            query = "",
            isCalculatingRoute = false,
            bannerMessage = null,
            hazardSelection = null
        )
    }

    fun onEndNavigation() {
        activeRerouteJob?.cancel()
        activeRerouteJob = null
        navigationEngine.stopNavigation()
        voiceGuidanceManager.stopSpeaking()
        NavigationLocationService.stop(appContext)
        locationRepository.setTrackingMode(LocationTrackingMode.IDLE)
        localState.value = localState.value.copy(
            query = "",
            bannerMessage = null,
            hazardSelection = null
        )
    }

    fun onAppBackgroundedWithoutService() {
        // Suspend updates if paused; active navigation continues via NavigationLocationService
        if (navigationEngine.state.value.mode != SessionMode.NAVIGATING) {
            locationRepository.setTrackingMode(LocationTrackingMode.IDLE)
        }
    }

    private fun triggerAutomaticReroute(
        event: NavigationEngine.EngineEvent.RerouteRequested
    ) {
        activeRerouteJob?.cancel()
        voiceGuidanceManager.onReroutingStarted()

        activeRerouteJob = viewModelScope.launch {
            val cfg = configState.value
            val freshLoc = locationRepository.currentLocation.value
                ?.takeIf { it.isSuitableForDeviationCheck && it.point.isValid }

            val requestOrigin = freshLoc?.point ?: event.origin
            val requestBearing = if (freshLoc != null) {
                freshLoc.bearingDegrees.takeIf {
                    freshLoc.hasReliableMovingBearing(cfg.minReliableHeadingSpeedKmh)
                } ?: event.originBearingDegrees
            } else {
                event.originBearingDegrees
            }

            val options = RoutingRequestOptions(
                maxAlternatives = cfg.rerouteMaxAlternatives,
                originBearingDegrees = requestBearing,
                bearingToleranceDegrees = cfg.rerouteBearingToleranceDegrees,
                allowUnconstrainedFallback = true,
                expectedRemainingDistanceMeters = event.expectedRemainingDistanceMeters,
                expectedRemainingDurationSeconds = event.expectedRemainingDurationSeconds
            )

            val result = withContext(dispatchers.io) {
                routingProvider.calculateRoutes(
                    origin = requestOrigin,
                    destination = event.destination.point,
                    options = options
                )
            }

            when (result) {
                is AppResult.Success -> {
                    val latestLoc = locationRepository.currentLocation.value ?: freshLoc
                    val applied = withContext(dispatchers.default) {
                        navigationEngine.onRerouteSucceeded(
                            sequenceId = event.sequenceId,
                            newAlternatives = result.data,
                            latestLocation = latestLoc
                        )
                    }
                    if (applied) {
                        voiceGuidanceManager.onRerouteCompleted()
                        navigationEngine.state.value.progress?.let { prog ->
                            voiceGuidanceManager.onProgressUpdated(
                                progress = prog,
                                speedKmh = latestLoc?.smoothedSpeedKmh ?: event.speedKmh
                            )
                        }
                        mapController.recenter()
                    }
                }
                is AppResult.Error -> {
                    navigationEngine.onRerouteFailed(
                        sequenceId = event.sequenceId,
                        userMessage = "Impossibile ricalcolare il percorso. Mantengo l'ultimo percorso valido."
                    )
                }
            }
        }
    }

    fun onToggleVoiceMute() {
        voiceGuidanceManager.toggleMute()
    }

    fun onRecenterCamera() {
        if (locationRepository.currentLocation.value == null &&
            (hasFinePermissionCheck() || hasCoarsePermissionCheck())
        ) {
            locationRepository.setTrackingMode(LocationTrackingMode.SINGLE_FIX)
        }
        mapController.recenter()
    }

    fun onToggle3dPerspective() {
        mapController.toggle3dPerspective()
    }

    fun onZoomIn() = mapController.zoomIn()

    fun onZoomOut() = mapController.zoomOut()

    fun onUpdateRoadLayers(transform: (RoadLayerSettings) -> RoadLayerSettings) {
        roadIntelligence.updateLayers(transform)
    }

    fun onOpenLayersDialog() {
        localState.value = localState.value.copy(isLayersOpen = true)
    }

    fun onCloseLayersDialog() {
        localState.value = localState.value.copy(isLayersOpen = false)
    }

    fun onDismissHazardSelection() {
        localState.value = localState.value.copy(hazardSelection = null)
    }

    fun onDismissBanner() {
        localState.value = localState.value.copy(bannerMessage = null)
    }

    fun onOpenSettings() {
        localState.value = localState.value.copy(isSettingsOpen = true)
    }

    fun onCloseSettings() {
        localState.value = localState.value.copy(isSettingsOpen = false)
    }

    fun onSaveEndpointSettings(
        lightStyleUrl: String,
        darkStyleUrl: String,
        osrmUrl: String,
        photonUrl: String,
        isDarkTheme: Boolean
    ) {
        val cleanLight = lightStyleUrl.trim().ifEmpty { AppConfig.DEFAULT_LIGHT_STYLE_URL }
        val cleanDark = darkStyleUrl.trim().ifEmpty { AppConfig.DEFAULT_DARK_STYLE_URL }
        val cleanOsrm = osrmUrl.trim().ifEmpty { AppConfig.DEFAULT_OSRM_BASE_URL }
        val cleanPhoton = photonUrl.trim().ifEmpty { AppConfig.DEFAULT_PHOTON_BASE_URL }

        onUpdateConfig { current ->
            current.copy(
                mapStyleLightUrl = cleanLight,
                mapStyleDarkUrl = cleanDark,
                osrmBaseUrl = cleanOsrm,
                photonBaseUrl = cleanPhoton
            )
        }
        searchRepository.clearCache()
        mapController.ensureStyleMatchesTheme(isDarkTheme)
        localState.value = localState.value.copy(isSettingsOpen = false)
    }

    override fun onCleared() {
        searchDebounceJob?.cancel()
        routeCalculationJob?.cancel()
        activeRerouteJob?.cancel()
        if (navigationEngine.state.value.mode != SessionMode.NAVIGATING) {
            locationRepository.stopAll()
            voiceGuidanceManager.shutdown()
        }
        super.onCleared()
    }

    companion object {
        fun factory(container: AppContainer, appContext: Context): ViewModelProvider.Factory {
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    val mapController = MapLibreController(
                        context = appContext,
                        configProvider = { container.currentConfig }
                    )
                    return NavigationViewModel(
                        appContext = appContext.applicationContext,
                        dispatchers = container.dispatchers,
                        locationRepository = container.locationRepository,
                        searchRepository = container.searchRepository,
                        routingProvider = container.routingProvider,
                        navigationEngine = container.navigationEngine,
                        voiceGuidanceManager = container.voiceGuidanceManager,
                        mapController = mapController,
                        roadIntelligence = container.roadIntelligence,
                        hasFinePermissionCheck = container.locationManagerProvider::hasFinePermission,
                        hasCoarsePermissionCheck = container.locationManagerProvider::hasCoarsePermission,
                        configState = container.configFlow,
                        onUpdateConfig = container::updateConfig
                    ) as T
                }
            }
        }
    }
}
