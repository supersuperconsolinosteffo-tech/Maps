package com.maps.navigator.routing

import com.maps.navigator.util.GeoPoint

/**
 * Decorated route option representing either the primary route or an alternative
 * returned by the routing engine, with server-derived duration comparison metadata.
 */
data class RouteAlternative(
    val route: Route,
    val isPrimary: Boolean,
    val durationDeltaSeconds: Double,
    val durationDeltaLabel: String,
    val isComparableDuration: Boolean,
    val labelAnchor: GeoPoint
)
