package com.maps.navigator.routing

import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint

/**
 * Raw OSRM maneuver descriptor preserved for rich interpretation by `ManeuverInterpreter`.
 */
data class RawManeuver(
    val type: String,
    val modifier: String?,
    val location: GeoPoint,
    val bearingBefore: Int,
    val bearingAfter: Int,
    val exit: Int?
)

/**
 * Individual turn-by-turn road segment along a route leg.
 *
 * Instead of duplicating polyline vertex lists for every step, [geometryStartIndex]
 * and [geometryEndIndex] index directly into [Route.geometry] to minimize RAM footprint.
 */
data class RouteStep(
    val stepIndex: Int,
    val legIndex: Int,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val name: String,
    val ref: String,
    val destinations: String,
    val rotaryName: String,
    val mode: String,
    val geometryStartIndex: Int,
    val geometryEndIndex: Int,
    val maneuver: RawManeuver,
    val maxSpeedKmh: Int? = null
) {
    /**
     * Combined human-readable street / highway label (e.g., "Via Roma", "A14 · Bologna", "SS9").
     */
    val displayRoadLabel: String
        get() {
            val baseName = rotaryName.ifBlank { name }
            return when {
                baseName.isNotBlank() && ref.isNotBlank() && !baseName.contains(ref, ignoreCase = true) ->
                    "$ref · $baseName"
                baseName.isNotBlank() -> baseName
                ref.isNotBlank() && destinations.isNotBlank() ->
                    "$ref → ${destinations.split(",").first().trim()}"
                ref.isNotBlank() -> ref
                destinations.isNotBlank() -> destinations.split(",").first().trim()
                else -> ""
            }
        }
}

/**
 * Complete parsed road route between origin and destination.
 */
data class Route(
    val id: String,
    val geometry: List<GeoPoint>,
    val steps: List<RouteStep>,
    val totalDistanceMeters: Double,
    val totalDurationSeconds: Double,
    val summary: String,
    val bounds: GeoBounds
)
