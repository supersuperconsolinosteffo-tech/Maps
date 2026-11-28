package com.maps.navigator.map

import com.maps.navigator.core.AppConfig

/**
 * Configurable MapLibre style definitions and constant source/layer identifiers.
 *
 * The cartography provider can be swapped at runtime by changing [AppConfig.mapStyleLightUrl]
 * or [AppConfig.mapStyleDarkUrl] without modifying UI or controller classes.
 */
object MapStyleConfig {

    fun resolveStyleUrl(config: AppConfig, isDarkTheme: Boolean): String {
        return if (isDarkTheme && config.mapStyleDarkUrl.isNotBlank()) {
            config.mapStyleDarkUrl
        } else {
            config.mapStyleLightUrl
        }
    }

    // GeoJSON source IDs (created once per loaded Style)
    const val SOURCE_ALT_ROUTES = "nav-source-alt-routes"
    const val SOURCE_PRIMARY_ROUTE = "nav-source-primary-route"
    const val SOURCE_ALT_LABELS = "nav-source-alt-labels"
    const val SOURCE_DESTINATION = "nav-source-destination"
    const val SOURCE_USER_LOCATION = "nav-source-user-location"

    // Style layer IDs in strict bottom-to-top z-order:
    // 1. Base map -> 2. Alternative routes -> 3. Primary route -> 4. Markers/Labels -> 5. User location
    const val LAYER_ALT_ROUTE_CASING = "nav-layer-alt-route-casing"
    const val LAYER_ALT_ROUTE_INNER = "nav-layer-alt-route-inner"
    const val LAYER_PRIMARY_ROUTE_BORDER = "nav-layer-primary-route-border"
    const val LAYER_PRIMARY_ROUTE_INNER = "nav-layer-primary-route-inner"
    const val LAYER_ALT_ROUTE_LABELS = "nav-layer-alt-route-labels"
    const val LAYER_DESTINATION_MARKER = "nav-layer-destination-marker"
    const val LAYER_USER_ACCURACY = "nav-layer-user-accuracy"
    const val LAYER_USER_PUCK = "nav-layer-user-puck"

    // Registered bitmap icon IDs
    const val IMAGE_DESTINATION_PIN = "nav-icon-destination-pin"
    const val IMAGE_USER_CHEVRON = "nav-icon-user-chevron"
    const val IMAGE_ALT_BADGE_PREFIX = "nav-icon-alt-badge-"
}
