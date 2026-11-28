package com.maps.navigator.routing

import com.maps.navigator.core.AppResult
import com.maps.navigator.util.GeoPoint

/**
 * Pluggable routing engine contract.
 *
 * Initial implementation: [OsrmRoutingClient].
 * Future providers (Valhalla, GraphHopper) can implement this interface without
 * modifying the navigation engine, ViewModel, or Compose UI.
 */
interface RoutingProvider {
    suspend fun calculateRoutes(
        origin: GeoPoint,
        destination: GeoPoint,
        maxAlternatives: Int = 3
    ): AppResult<List<RouteAlternative>>
}
