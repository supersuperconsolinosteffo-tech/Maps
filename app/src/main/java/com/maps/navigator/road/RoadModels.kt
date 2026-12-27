package com.maps.navigator.road

import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint

/** Fixed road-side features mapped in OpenStreetMap. */
enum class RoadFeatureKind { SPEED_CAMERA, TRAFFIC_SIGNAL }

/** Direction constraint of a road way, derived from OSM `oneway` (and implied for motorways). */
enum class OneWayDirection { NONE, FORWARD, REVERSED }

/**
 * Driveable OSM way with its geometry in node order. [oneway] and the `maxspeed` family
 * are kept as raw tags so the speed-limit resolver can apply direction rules explicitly.
 */
class OsmWay(
    val id: Long,
    val highway: String,
    val oneway: OneWayDirection,
    val maxspeedRaw: String?,
    val maxspeedForwardRaw: String?,
    val maxspeedBackwardRaw: String?,
    val geometry: List<GeoPoint>,
    val name: String? = null
) {
    val bounds: GeoBounds = GeoBounds(
        minLat = geometry.minOf { it.latitude },
        minLon = geometry.minOf { it.longitude },
        maxLat = geometry.maxOf { it.latitude },
        maxLon = geometry.maxOf { it.longitude }
    )
}

/** Speed camera or traffic signal node. [directionDegrees] is set only when the OSM tag is numeric. */
data class RoadPoi(
    val id: Long,
    val kind: RoadFeatureKind,
    val point: GeoPoint,
    val name: String?,
    val directionDegrees: Float?
)

/** Grid cell index on a fixed-size degree grid. */
data class GridCell(val latIndex: Int, val lonIndex: Int)
