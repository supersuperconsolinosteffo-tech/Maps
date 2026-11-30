package com.maps.navigator.routing

import com.maps.navigator.core.AppResult
import com.maps.navigator.util.GeoPoint

/**
 * Contextual parameters for initial route calculation and adaptive rerouting.
 *
 * @property maxAlternatives Maximum number of alternative routes requested from the backend.
 * @property originBearingDegrees Reliable forward travel heading in degrees [0, 360), or `null`
 *   when stationary / heading is unreliable.
 * @property bearingToleranceDegrees Allowed angular deviation [15..180] around [originBearingDegrees]
 *   when snapping the origin to directed road segments.
 * @property allowUnconstrainedFallback When `true`, automatically queries unconstrained routes if
 *   a heading-constrained query yields no route or only an extreme detour, ensuring necessary
 *   U-turns remain possible.
 * @property expectedRemainingDistanceMeters Optional prior remaining distance used to detect
 *   whether all forward-constrained candidates are extreme detours.
 * @property expectedRemainingDurationSeconds Optional prior remaining duration used alongside
 *   [expectedRemainingDistanceMeters] to detect extreme detours.
 */
data class RoutingRequestOptions(
    val maxAlternatives: Int = 3,
    val originBearingDegrees: Float? = null,
    val bearingToleranceDegrees: Int = 75,
    val allowUnconstrainedFallback: Boolean = true,
    val expectedRemainingDistanceMeters: Double? = null,
    val expectedRemainingDurationSeconds: Double? = null
)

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

    suspend fun calculateRoutes(
        origin: GeoPoint,
        destination: GeoPoint,
        options: RoutingRequestOptions
    ): AppResult<List<RouteAlternative>> = calculateRoutes(
        origin = origin,
        destination = destination,
        maxAlternatives = options.maxAlternatives
    )
}
