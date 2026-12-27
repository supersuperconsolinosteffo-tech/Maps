package com.maps.navigator.map

import android.content.Context
import android.graphics.PointF
import android.graphics.RectF
import com.maps.navigator.core.AppConfig
import com.maps.navigator.location.LocationData
import com.maps.navigator.navigation.SessionMode
import com.maps.navigator.road.HazardSelection
import com.maps.navigator.road.RoadLayerSettings
import com.maps.navigator.road.RoadOverlayPayload
import com.maps.navigator.routing.RouteAlternative
import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style

/**
 * Coordinates the persistent [MapView], [MapLibreMap], configurable vector style loading,
 * route/location layers, [CameraController], alternative route tap selection, and
 * optional road `maxspeed` feature inspection.
 */
class MapLibreController(
    context: Context,
    private val configProvider: () -> AppConfig
) {
    private val appContext = context.applicationContext
    private val density = appContext.resources.displayMetrics.density.coerceAtLeast(1f)

    val cameraController = CameraController(configProvider)
    private val overlayManager = MapOverlayManager(appContext)
    private val routeLayerManager = RouteLayerManager(appContext)
    private val locationMarkerManager = LocationMarkerManager(appContext)
    private var hazardSelectionActive = false

    private var mapViewRef: MapView? = null
    private var mapRef: MapLibreMap? = null
    private var loadedStyleUrl: String? = null
    private var isInitialCameraPositioned = false

    private var cachedRoutes: List<RouteAlternative> = emptyList()
    private var cachedSelectedRouteIdx: Int = 0
    private var cachedDestination: GeoPoint? = null
    private var cachedLocation: LocationData? = null
    private var cachedSessionMode: SessionMode = SessionMode.IDLE

    var onAlternativeRouteTapped: ((String) -> Unit)? = null

    /** Fired when the map settles; bounds, zoom, and centre drive POI and traffic sampling. */
    var onViewportIdle: ((GeoBounds, Double, GeoPoint) -> Unit)? = null

    /** Fired when a speed camera or traffic signal is tapped, and with `null` when the selection is cleared. */
    var onHazardSelected: ((HazardSelection?) -> Unit)? = null

    private val _mapErrorMessage = MutableStateFlow<String?>(null)
    val mapErrorMessage: StateFlow<String?> = _mapErrorMessage.asStateFlow()

    fun attachMapView(mapView: MapView, isDarkTheme: Boolean) {
        if (mapViewRef === mapView && mapRef != null) {
            ensureStyleMatchesTheme(isDarkTheme)
            return
        }
        mapViewRef = mapView

        mapView.addOnDidFailLoadingMapListener { _ ->
            _mapErrorMessage.value = "Servizio mappa temporaneamente non disponibile."
        }

        mapView.getMapAsync { map ->
            mapRef = map
            configureUiSettings(map)
            cameraController.attachGestureListener(map)
            attachRouteClickListener(map)
            map.addOnCameraIdleListener {
                val region = map.projection.visibleRegion.latLngBounds
                val pos = map.cameraPosition
                val target = pos.target ?: return@addOnCameraIdleListener
                onViewportIdle?.invoke(
                    GeoBounds(region.latitudeSouth, region.longitudeWest, region.latitudeNorth, region.longitudeEast),
                    pos.zoom,
                    GeoPoint(target.latitude, target.longitude)
                )
            }

            if (!isInitialCameraPositioned) {
                isInitialCameraPositioned = true
                // Default overview centered on Italy until first user GPS fix arrives
                val initialTarget = cachedLocation?.let { LatLng(it.latitude, it.longitude) }
                    ?: LatLng(DEFAULT_ITALY_LAT, DEFAULT_ITALY_LON)
                val initialZoom = if (cachedLocation != null) 14.5 else 6.0
                map.cameraPosition = CameraPosition.Builder()
                    .target(initialTarget)
                    .zoom(initialZoom)
                    .build()
            }

            loadStyleInternal(map, MapStyleConfig.resolveStyleUrl(configProvider(), isDarkTheme))
        }
    }

    fun ensureStyleMatchesTheme(isDarkTheme: Boolean) {
        val map = mapRef ?: return
        val desiredUrl = MapStyleConfig.resolveStyleUrl(configProvider(), isDarkTheme)
        if (desiredUrl != loadedStyleUrl) {
            loadStyleInternal(map, desiredUrl)
        }
    }

    fun reloadCustomStyle(styleUrl: String) {
        val map = mapRef ?: return
        if (styleUrl.isNotBlank()) {
            loadStyleInternal(map, styleUrl)
        }
    }

    private fun loadStyleInternal(map: MapLibreMap, styleUrl: String) {
        loadedStyleUrl = styleUrl
        routeLayerManager.onStyleReloaded()
        map.setStyle(Style.Builder().fromUri(styleUrl)) { style ->
            _mapErrorMessage.value = null
            // Overlays are added first so every route layer sits above traffic and markers.
            overlayManager.ensureInitialized(style)
            routeLayerManager.ensureInitialized(style)
            locationMarkerManager.ensureInitialized(style)
            // Re-apply current state onto freshly loaded style
            routeLayerManager.updateRoutes(
                style = style,
                alternatives = cachedRoutes,
                selectedIndex = cachedSelectedRouteIdx,
                destinationPoint = cachedDestination
            )
            locationMarkerManager.updateLocation(style, cachedLocation)
        }
    }

    private fun configureUiSettings(map: MapLibreMap) {
        map.uiSettings.apply {
            setZoomGesturesEnabled(true)
            setScrollGesturesEnabled(true)
            setRotateGesturesEnabled(true)
            setTiltGesturesEnabled(true)
            setCompassEnabled(true)
            // Attribution is displayed cleanly in our always-visible OSM badge + MapLibre dialog
            setLogoEnabled(false)
            setAttributionEnabled(true)
            val marginPx = (12 * density).toInt()
            val bottomMarginPx = (140 * density).toInt()
            setAttributionMargins(marginPx, marginPx, marginPx, bottomMarginPx)
        }
    }

    /**
     * Pushes road-intelligence GeoJSON and layer visibility to the map. Only data and
     * visibility are updated; the sources and layers are never recreated.
     */
    fun renderRoadOverlay(payload: RoadOverlayPayload, layers: RoadLayerSettings) {
        val style = mapRef?.style
        overlayManager.update(payload, layers, style)
    }

    private fun attachRouteClickListener(map: MapLibreMap) {
        map.addOnMapClickListener { clickedLatLng ->
            val screenPt: PointF = map.projection.toScreenLocation(clickedLatLng)

            // Camera and signal markers take precedence over route selection.
            val markerSlop = 18f * density
            val markerFeatures = map.queryRenderedFeatures(
                RectF(
                    screenPt.x - markerSlop,
                    screenPt.y - markerSlop,
                    screenPt.x + markerSlop,
                    screenPt.y + markerSlop
                ),
                MapOverlayManager.LAYER_CAMERAS,
                MapOverlayManager.LAYER_SIGNALS
            )
            val selection = overlayManager.selectionFrom(markerFeatures)
            if (selection != null) {
                hazardSelectionActive = true
                onHazardSelected?.invoke(selection)
                return@addOnMapClickListener true
            }
            if (hazardSelectionActive) {
                hazardSelectionActive = false
                onHazardSelected?.invoke(null)
            }

            if (cachedRoutes.size <= 1) return@addOnMapClickListener false
            val slop = 22f * density
            val hitBox = RectF(
                screenPt.x - slop,
                screenPt.y - slop,
                screenPt.x + slop,
                screenPt.y + slop
            )

            // Check floating duration badge first, then alternative route line
            val features = map.queryRenderedFeatures(
                hitBox,
                MapStyleConfig.LAYER_ALT_ROUTE_LABELS,
                MapStyleConfig.LAYER_ALT_ROUTE_INNER,
                MapStyleConfig.LAYER_ALT_ROUTE_CASING
            )
            val tappedRouteId = features.firstOrNull { it.hasProperty("routeId") }
                ?.getStringProperty("routeId")
            if (!tappedRouteId.isNullOrBlank()) {
                onAlternativeRouteTapped?.invoke(tappedRouteId)
                true
            } else {
                false
            }
        }
    }

    fun renderState(
        mode: SessionMode,
        routes: List<RouteAlternative>,
        selectedRouteIndex: Int,
        destination: GeoPoint?,
        location: LocationData?
    ) {
        val prevMode = cachedSessionMode
        val prevRoutes = cachedRoutes
        cachedSessionMode = mode
        cachedRoutes = routes
        cachedSelectedRouteIdx = selectedRouteIndex
        cachedDestination = destination
        cachedLocation = location

        val map = mapRef ?: return
        val style = map.style
        if (style != null && style.isFullyLoaded) {
            routeLayerManager.updateRoutes(style, routes, selectedRouteIndex, destination)
            locationMarkerManager.updateLocation(style, location)
        }

        val viewportHeight = mapViewRef?.height ?: 0

        when (mode) {
            SessionMode.ROUTE_PREVIEW -> {
                if (routes.isNotEmpty() && routes !== prevRoutes) {
                    val combinedBounds = computeCombinedBounds(routes)
                    if (combinedBounds != null) {
                        cameraController.fitBounds(
                            map = map,
                            bounds = combinedBounds,
                            paddingHorizontalPx = (48 * density).toInt(),
                            paddingTopPx = (140 * density).toInt(),
                            paddingBottomPx = (240 * density).toInt()
                        )
                    }
                }
            }

            SessionMode.NAVIGATING -> {
                if (prevMode != SessionMode.NAVIGATING && location != null) {
                    cameraController.forceRecenterNavigationCamera(
                        map = map,
                        location = location,
                        isNavigating = true,
                        viewportHeightPx = viewportHeight
                    )
                } else if (location != null) {
                    cameraController.updateNavigationCamera(
                        map = map,
                        location = location,
                        viewportHeightPx = viewportHeight
                    )
                }
            }

            SessionMode.IDLE -> {
                if (prevMode != SessionMode.IDLE && location != null) {
                    cameraController.forceRecenterNavigationCamera(
                        map = map,
                        location = location,
                        isNavigating = false,
                        viewportHeightPx = viewportHeight
                    )
                }
            }

            SessionMode.PAUSED, SessionMode.ARRIVED -> Unit
        }
    }

    fun recenter() {
        val map = mapRef ?: return
        val isNav = cachedSessionMode == SessionMode.NAVIGATING
        cameraController.forceRecenterNavigationCamera(
            map = map,
            location = cachedLocation,
            isNavigating = isNav,
            viewportHeightPx = mapViewRef?.height ?: 0
        )
    }

    fun toggle3dPerspective() {
        cameraController.togglePerspectiveMode(mapRef, cachedLocation)
    }

    fun zoomIn() {
        mapRef?.let { cameraController.zoomIn(it) }
    }

    fun zoomOut() {
        mapRef?.let { cameraController.zoomOut(it) }
    }

    fun detach() {
        mapRef = null
        mapViewRef = null
    }

    private fun computeCombinedBounds(alternatives: List<RouteAlternative>): GeoBounds? {
        if (alternatives.isEmpty()) return null
        var minLat = Double.POSITIVE_INFINITY
        var minLon = Double.POSITIVE_INFINITY
        var maxLat = Double.NEGATIVE_INFINITY
        var maxLon = Double.NEGATIVE_INFINITY
        for (alt in alternatives) {
            val b = alt.route.bounds
            if (b.minLat < minLat) minLat = b.minLat
            if (b.maxLat > maxLat) maxLat = b.maxLat
            if (b.minLon < minLon) minLon = b.minLon
            if (b.maxLon > maxLon) maxLon = b.maxLon
        }
        return GeoBounds(minLat, minLon, maxLat, maxLon)
    }

    companion object {
        private const val DEFAULT_ITALY_LAT = 43.77
        private const val DEFAULT_ITALY_LON = 11.25
    }
}
