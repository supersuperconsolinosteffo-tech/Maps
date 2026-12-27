package com.maps.navigator.core

/**
 * Centralized runtime configuration for map rendering, geocoding, routing,
 * GPS adaptive power management, deviation detection, and voice announcements.
 *
 * Default endpoints use public OpenFreeMap, Photon, and OSRM instances, and every
 * endpoint can be overridden at runtime without modifying UI or engine components.
 */
data class AppConfig(
    val mapStyleLightUrl: String = DEFAULT_LIGHT_STYLE_URL,
    val mapStyleDarkUrl: String = DEFAULT_DARK_STYLE_URL,
    val mapAttribution: String = DEFAULT_OSM_ATTRIBUTION,
    val photonBaseUrl: String = DEFAULT_PHOTON_BASE_URL,
    val nominatimSearchUrl: String = DEFAULT_NOMINATIM_SEARCH_URL,
    val osrmBaseUrl: String = DEFAULT_OSRM_BASE_URL,
    val httpUserAgent: String = "MapsNavigatorAndroid/1.0 (Native Kotlin; OSM Navigation)",

    // Network timeouts
    val httpConnectTimeoutMs: Int = 8_000,
    val httpReadTimeoutMs: Int = 12_000,

    // Search & autocomplete
    val searchMinQueryLength: Int = 3,
    val searchDebounceMs: Long = 400L,
    val searchMaxResults: Int = 6,
    val searchCacheMaxEntries: Int = 32,

    // GPS & filtering
    val gpsActiveIntervalMs: Long = 1_000L,
    val gpsPausedIntervalMs: Long = 10_000L,
    val gpsMaxFixAgeMs: Long = 10_000L,
    val gpsMaxPlausibleSpeedMps: Double = 75.0,
    val speedometerSnapZeroKmh: Double = 1.2,
    val stationaryBearingFreezeKmh: Double = 3.0,

    // Routing & alternatives
    val maxAlternativesRequested: Int = 3,
    val alternativeMaxExtraSecondsFloor: Double = 120.0,
    val alternativeMaxExtraRatio: Double = 0.15,

    // Turn-by-turn & secondary banner anticipation
    val secondaryManeuverMaxStepMeters: Double = 200.0,
    val secondaryManeuverApproachWindowMeters: Double = 350.0,
    val arrivalThresholdMeters: Double = 18.0,

    // Route deviation & adaptive rerouting
    val deviationThresholdMeters: Double = 35.0,
    val deviationMaxAccuracyMeters: Float = 25.0f,
    val deviationConsecutiveCount: Int = 3,
    val rerouteCooldownMs: Long = 6_000L,
    val minReliableHeadingSpeedKmh: Double = 5.0,
    val wrongWayAngleThresholdDegrees: Float = 135.0f,
    val wrongWayConsecutiveCount: Int = 3,
    val rerouteMaxAlternatives: Int = 3,
    val rerouteBearingToleranceDegrees: Int = 75,
    val rerouteInFlightSupersedeMs: Long = 4_000L,
    val rerouteSupersedeDistanceMeters: Double = 80.0,
    val routeSwitchHysteresisSeconds: Double = 18.0,

    // Voice guidance nominal thresholds (meters)
    val voiceFarThresholdMeters: Double = 500.0,
    val voiceMidThresholdMeters: Double = 200.0,
    val voiceNearThresholdMeters: Double = 50.0,
    val voiceImminentThresholdMeters: Double = 18.0,

    // 3D Navigation camera
    val navCameraTiltDegrees: Double = 55.0,
    val navCameraMinUpdateIntervalMs: Long = 750L,

    // Road intelligence: traffic (TomTom Traffic Flow Segment Data), OSM speed limits,
    // fixed speed cameras and traffic signals (Overpass API). Credentials are injected
    // from local Gradle properties at build time and never committed.
    val overpassBaseUrl: String = DEFAULT_OVERPASS_BASE_URL,
    val tomTomApiKey: String = "",
    val tomTomFlowBaseUrl: String = DEFAULT_TOMTOM_FLOW_BASE_URL,
    val trafficCacheTtlMs: Long = 180_000L,
    val trafficRefreshIntervalMs: Long = 180_000L,
    val trafficViewportRefreshIntervalMs: Long = 300_000L,
    val trafficRouteSampleSpacingMeters: Double = 1_000.0,
    val trafficRouteSampleCount: Int = 10,
    val trafficViewportSampleGrid: Int = 3,
    val trafficMinConfidence: Double = 0.4,
    val trafficDailyRequestBudget: Int = 600,
    val trafficBackoffRateLimitedMs: Long = 900_000L,
    val trafficBackoffOfflineMs: Long = 60_000L,
    val roadDataTtlMs: Long = 86_400_000L,
    val roadWayCacheMaxCells: Int = 12,
    val roadPoiCacheMaxCells: Int = 64,
    val roadViewportMaxCells: Int = 16,
    val roadRouteMaxPoiCells: Int = 24,
    val roadMinZoomForPois: Double = 11.0,
    val overpassMinIntervalMs: Long = 1_500L,
    val overpassBackoffMs: Long = 60_000L,
    val speedLimitMatchRadiusMeters: Double = 25.0,
    val cameraWarningLateralToleranceMeters: Double = 20.0,
    val cameraWarningMinIntervalMs: Long = 15_000L,
    val cameraWarningLeadSeconds: Double = 25.0
) {
    companion object {
        const val DEFAULT_LIGHT_STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"
        const val DEFAULT_DARK_STYLE_URL = "https://tiles.openfreemap.org/styles/dark"
        const val DEFAULT_OSM_ATTRIBUTION = "© OpenStreetMap contributors"
        const val DEFAULT_PHOTON_BASE_URL = "https://photon.komoot.io/api/"
        const val DEFAULT_NOMINATIM_SEARCH_URL = "https://nominatim.openstreetmap.org/search"
        const val DEFAULT_OSRM_BASE_URL = "https://router.project-osrm.org"
        const val DEFAULT_OVERPASS_BASE_URL = "https://overpass.private.coffee/api/interpreter"
        const val DEFAULT_TOMTOM_FLOW_BASE_URL = "https://api.tomtom.com/traffic/services/4/flowSegmentData/absolute"
    }
}
