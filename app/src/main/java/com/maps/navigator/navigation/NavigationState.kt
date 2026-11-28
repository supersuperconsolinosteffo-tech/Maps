package com.maps.navigator.navigation

import com.maps.navigator.routing.Route
import com.maps.navigator.routing.RouteAlternative
import com.maps.navigator.search.SearchResult

enum class SessionMode {
    IDLE,
    ROUTE_PREVIEW,
    NAVIGATING,
    PAUSED,
    ARRIVED
}

/**
 * Pure domain state emitted by [NavigationEngine], completely decoupled from Compose UI.
 */
data class NavigationState(
    val mode: SessionMode = SessionMode.IDLE,
    val destination: SearchResult? = null,
    val routes: List<RouteAlternative> = emptyList(),
    val selectedRouteIndex: Int = 0,
    val progress: RouteProgressSnapshot? = null,
    val isRerouting: Boolean = false,
    val rerouteErrorMessage: String? = null
) {
    val activeRouteAlternative: RouteAlternative?
        get() = routes.getOrNull(selectedRouteIndex)

    val activeRoute: Route?
        get() = activeRouteAlternative?.route
}
