package com.maps.navigator.road

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.DispatcherProvider
import com.maps.navigator.location.LocationData
import com.maps.navigator.location.SpeedLimitInfo
import com.maps.navigator.navigation.NavigationState
import com.maps.navigator.navigation.RouteGeometry
import com.maps.navigator.navigation.SessionMode
import com.maps.navigator.routing.Route
import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

/**
 * Single integration point for road intelligence: speed limits, fixed speed cameras,
 * traffic signals, live traffic, and camera voice warnings.
 *
 * Design rules:
 *  - Consumes the existing GPS / navigation state; it never starts its own location source.
 *  - Heavy work (parsing, matching, GeoJSON) runs on the default dispatcher.
 *  - At most one traffic loop and one job per data kind exist at a time. Replaced jobs are
 *    cancelled, so obsolete responses cannot overwrite newer state.
 *  - Disabled layers stop their own work: no POI or traffic requests and no loop.
 *  - Failures are absorbed here, so navigation never depends on these services.
 */
class RoadIntelligenceCoordinator(
    private val scope: CoroutineScope,
    private val dispatchers: DispatcherProvider,
    private val configProvider: () -> AppConfig,
    private val settings: RoadIntelligenceSettings,
    private val repository: RoadDataRepository,
    private val traffic: TrafficManager,
    private val onCameraWarning: (String) -> Unit
) {
    private val speedLimitManager = SpeedLimitManager()
    private val cameraWarnings = SpeedCameraWarningEvaluator(configProvider)

    val speedLimit: StateFlow<SpeedLimitInfo> = speedLimitManager.info
    val layerSettings: StateFlow<RoadLayerSettings> = settings.layers
    val dataStatus: StateFlow<RoadDataStatus> = repository.status

    val trafficStatus: StateFlow<TrafficServiceStatus> = combine(settings.layers, traffic.status) { layers, status ->
        if (layers.trafficEnabled) status else TrafficServiceStatus.DISABLED
    }.stateIn(scope, SharingStarted.Eagerly, TrafficServiceStatus.DISABLED)

    private val _overlay = MutableStateFlow(RoadOverlayPayload.EMPTY)
    val overlay: StateFlow<RoadOverlayPayload> = _overlay

    // Route and viewport snapshots. Written on the main thread, read by background loops.
    @Volatile private var route: Route? = null
    @Volatile private var geometry: RouteGeometry? = null
    @Volatile private var progressAlongMeters = 0.0
    @Volatile private var segmentHint = 0
    @Volatile private var viewportBounds: GeoBounds? = null
    @Volatile private var viewportCenter: GeoPoint? = null
    @Volatile private var viewportZoom = 0.0
    @Volatile private var viewportCells: List<GridCell> = emptyList()
    private var viewportTrafficKey: String? = null
    @Volatile private var routeCells: List<GridCell> = emptyList()

    private var routePoiJob: Job? = null
    private var viewportPoiJob: Job? = null
    private var wayJob: Job? = null
    private var wayJobCells: Set<GridCell> = emptySet()
    private var trafficJob: Job? = null

    init {
        scope.launch {
            traffic.segments.collect { rebuildOverlay() }
        }
    }

    /** Called for every accepted GPS fix. Cheap when no navigation is active. */
    suspend fun onLocation(location: LocationData, navState: NavigationState) {
        val cfg = configProvider()
        val progress = navState.progress
        val geo = geometry
        if (navState.mode != SessionMode.NAVIGATING || progress == null || geo == null) {
            if (speedLimit.value != SpeedLimitInfo.UNAVAILABLE) speedLimitManager.reset()
            return
        }
        progressAlongMeters = progress.progressedDistanceMeters
        segmentHint = progress.currentSegmentIndex

        val point = location.point
        val cells = repository.waysGrid.neighborhood(point)
        if (cells.any { !repository.hasWays(it) }) requestWays(cells)

        val radius = max(cfg.speedLimitMatchRadiusMeters, min(location.accuracyMeters * 1.2, 40.0))
        val bearing = location.bearingDegrees.takeIf {
            location.hasReliableMovingBearing(cfg.minReliableHeadingSpeedKmh)
        }
        withContext(dispatchers.default) {
            val ways = repository.cachedWays(cells)
            speedLimitManager.update(point, bearing, ways, radius)
        }

        val layers = settings.layers.value
        if (layers.speedCamerasEnabled && layers.cameraVoiceWarningsEnabled && routeCells.isNotEmpty()) {
            val warning = withContext(dispatchers.default) {
                cameraWarnings.evaluate(
                    geometry = geo,
                    progressAlongMeters = progressAlongMeters,
                    segmentHint = segmentHint,
                    speedKmh = location.smoothedSpeedKmh,
                    pois = repository.cachedPois(routeCells),
                    nowMs = System.currentTimeMillis()
                )
            }
            warning?.let { onCameraWarning(SpeedCameraWarningEvaluator.speechFor(it.distanceMeters)) }
        }
    }

    /** Called whenever the active route changes (preview, navigation, reroute, or stop). */
    fun onRouteChanged(newRoute: Route?) {
        if (newRoute?.id == route?.id) return
        route = newRoute
        geometry = newRoute?.let { RouteGeometry(it.geometry) }
        progressAlongMeters = 0.0
        segmentHint = 0
        cameraWarnings.reset()
        if (newRoute == null) {
            speedLimitManager.reset()
            routeCells = emptyList()
            routePoiJob?.cancel()
        } else {
            routeCells = repository.poiGrid.cellsAlongPolyline(
                newRoute.geometry,
                configProvider().roadRouteMaxPoiCells
            )
            loadRoutePois()
        }
        restartTrafficLoop()
    }

    /** Called after the map becomes idle, with its visible bounds and zoom. */
    fun onViewportChanged(bounds: GeoBounds, zoom: Double, center: GeoPoint) {
        viewportBounds = bounds
        viewportCenter = center
        viewportZoom = zoom
        refreshViewportPois()

        val trafficKey = "${(center.latitude / 0.02).toInt()}:${(center.longitude / 0.02).toInt()}:${zoom >= TRAFFIC_MIN_ZOOM}"
        if (trafficKey != viewportTrafficKey) {
            viewportTrafficKey = trafficKey
            if (route == null) restartTrafficLoop()
        }
    }

    /** Applies a user change from the layers panel and stops or restarts only the affected work. */
    fun updateLayers(transform: (RoadLayerSettings) -> RoadLayerSettings) {
        settings.update(transform)
        val layers = settings.layers.value
        if (!layers.poisEnabled) {
            viewportPoiJob?.cancel()
            routePoiJob?.cancel()
            viewportCells = emptyList()
        } else {
            refreshViewportPois()
            if (route != null) loadRoutePois()
        }
        restartTrafficLoop()
        rebuildOverlayAsync()
    }

    private fun requestWays(cells: List<GridCell>) {
        val key = cells.toSet()
        if (key == wayJobCells && wayJob?.isActive == true) return
        wayJob?.cancel()
        wayJobCells = key
        wayJob = scope.launch(dispatchers.io) {
            repository.ensureWays(cells)
        }
    }

    private fun loadRoutePois() {
        routePoiJob?.cancel()
        if (!settings.layers.value.poisEnabled || routeCells.isEmpty()) return
        val cells = routeCells
        routePoiJob = scope.launch(dispatchers.io) {
            repository.ensurePois(cells)
        }
    }

    private fun refreshViewportPois() {
        val bounds = viewportBounds ?: return
        val center = viewportCenter ?: return
        val cfg = configProvider()
        val enabled = settings.layers.value.poisEnabled && viewportZoom >= cfg.roadMinZoomForPois
        val cells = if (enabled) {
            repository.poiGrid.cellsCovering(bounds, center, cfg.roadViewportMaxCells)
        } else {
            emptyList()
        }
        if (cells == viewportCells) {
            rebuildOverlayAsync()
            return
        }
        viewportCells = cells
        viewportPoiJob?.cancel()
        if (cells.isEmpty()) {
            rebuildOverlayAsync()
            return
        }
        viewportPoiJob = scope.launch(dispatchers.io) {
            repository.ensurePois(cells)
            rebuildOverlay()
        }
    }

    private fun restartTrafficLoop() {
        trafficJob?.cancel()
        trafficJob = null
        if (!settings.layers.value.trafficEnabled) {
            traffic.clearSegments()
            return
        }
        if (!traffic.isConfigured) {
            // Surfaces NOT_CONFIGURED without any network activity.
            scope.launch(dispatchers.io) { traffic.refresh(emptyList()) }
            return
        }
        trafficJob = scope.launch(dispatchers.io) {
            while (isActive) {
                val samples = trafficSamples()
                val interval = if (samples.isEmpty()) {
                    IDLE_TRAFFIC_RECHECK_MS
                } else {
                    traffic.refresh(samples)
                    configProvider().trafficRefreshIntervalMs
                }
                delay(interval)
            }
        }
    }

    /** Route-ahead samples during navigation or preview; viewport grid when no route is active. */
    private fun trafficSamples(): List<GeoPoint> {
        val cfg = configProvider()
        val geo = geometry
        if (geo != null) {
            val total = geo.totalLengthMeters
            val start = progressAlongMeters
            return (0 until cfg.trafficRouteSampleCount).map { i ->
                geo.pointAtDistanceMeters(min(total, start + i * cfg.trafficRouteSampleSpacingMeters))
            }
        }
        val bounds = viewportBounds ?: return emptyList()
        if (viewportZoom < TRAFFIC_MIN_ZOOM) return emptyList()
        val n = cfg.trafficViewportSampleGrid.coerceIn(1, 5)
        val latSpan = bounds.maxLat - bounds.minLat
        val lonSpan = bounds.maxLon - bounds.minLon
        val points = ArrayList<GeoPoint>(n * n)
        for (i in 0 until n) {
            for (j in 0 until n) {
                points += GeoPoint(
                    bounds.minLat + latSpan * (i + 0.5) / n,
                    bounds.minLon + lonSpan * (j + 0.5) / n
                )
            }
        }
        return points
    }

    private fun rebuildOverlayAsync() {
        scope.launch(dispatchers.default) { rebuildOverlay() }
    }

    private suspend fun rebuildOverlay() {
        val layers = settings.layers.value
        val segments = if (layers.trafficEnabled) traffic.segments.value else emptyList()
        val bounds = viewportBounds
        val pois = if (layers.poisEnabled && bounds != null) {
            repository.cachedPois(viewportCells).filter { poi ->
                GeoGrid.containsPoint(bounds, poi.point) && when (poi.kind) {
                    RoadFeatureKind.SPEED_CAMERA -> layers.speedCamerasEnabled
                    RoadFeatureKind.TRAFFIC_SIGNAL -> layers.trafficLightsEnabled
                }
            }
        } else {
            emptyList()
        }
        _overlay.value = withContext(dispatchers.default) {
            RoadOverlayPayload(
                trafficGeoJson = RoadOverlayGeoJson.traffic(segments),
                poiGeoJson = RoadOverlayGeoJson.pois(pois),
                trafficSegmentCount = segments.size,
                poiCount = pois.size
            )
        }
    }

    companion object {
        /** Live traffic is shown only at street-level zooms to avoid a city-wide request burst. */
        const val TRAFFIC_MIN_ZOOM = 12.0
        private const val IDLE_TRAFFIC_RECHECK_MS = 2_000L
    }
}
