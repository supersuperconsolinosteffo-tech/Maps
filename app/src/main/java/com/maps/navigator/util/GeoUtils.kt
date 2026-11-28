package com.maps.navigator.util

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lightweight immutable WGS84 geographic coordinate.
 */
data class GeoPoint(
    val latitude: Double,
    val longitude: Double
) {
    val isValid: Boolean
        get() = GeoUtils.isValidCoordinate(latitude, longitude)
}

/**
 * Axis-aligned geographic bounding box.
 */
data class GeoBounds(
    val minLat: Double,
    val minLon: Double,
    val maxLat: Double,
    val maxLon: Double
) {
    companion object {
        fun fromPoints(points: List<GeoPoint>): GeoBounds? {
            if (points.isEmpty()) return null
            var minLat = Double.POSITIVE_INFINITY
            var minLon = Double.POSITIVE_INFINITY
            var maxLat = Double.NEGATIVE_INFINITY
            var maxLon = Double.NEGATIVE_INFINITY
            var validCount = 0
            for (p in points) {
                if (!p.isValid) continue
                validCount++
                if (p.latitude < minLat) minLat = p.latitude
                if (p.latitude > maxLat) maxLat = p.latitude
                if (p.longitude < minLon) minLon = p.longitude
                if (p.longitude > maxLon) maxLon = p.longitude
            }
            if (validCount == 0) return null
            return GeoBounds(minLat, minLon, maxLat, maxLon)
        }
    }
}

/**
 * Result of projecting a geographic coordinate onto a directed geodesic line segment A -> B.
 *
 * @property distanceMeters Minimum geodesic distance in meters from the query point to segment AB.
 * @property parameterT Clamped projection parameter in [0.0, 1.0] (0.0 = point A, 1.0 = point B).
 * @property projectedPoint Nearest point on segment AB.
 * @property distanceAlongSegmentMeters Distance from A to [projectedPoint] in meters.
 * @property segmentLengthMeters Total length of segment AB in meters.
 */
data class SegmentProjection(
    val distanceMeters: Double,
    val parameterT: Double,
    val projectedPoint: GeoPoint,
    val distanceAlongSegmentMeters: Double,
    val segmentLengthMeters: Double
)

/**
 * Pure, Android-independent geographic math engine.
 */
object GeoUtils {

    /** Mean spherical Earth radius in meters (IUGG WGS84 mean radius). */
    const val EARTH_RADIUS_METERS = 6_371_008.8

    private const val DEG_TO_RAD = PI / 180.0
    private const val RAD_TO_DEG = 180.0 / PI

    fun isValidCoordinate(latitude: Double, longitude: Double): Boolean {
        return latitude.isFinite() &&
            longitude.isFinite() &&
            latitude >= -90.0 &&
            latitude <= 90.0 &&
            longitude >= -180.0 &&
            longitude <= 180.0
    }

    /**
     * Wraps longitude into [-180.0, 180.0].
     */
    fun normalizeLongitude(longitude: Double): Double {
        if (!longitude.isFinite()) return Double.NaN
        var wrapped = (longitude + 180.0) % 360.0
        if (wrapped < 0.0) wrapped += 360.0
        return wrapped - 180.0
    }

    /**
     * Signed shortest longitude difference (lon2 - lon1) in degrees within [-180.0, 180.0].
     */
    fun deltaLongitudeDegrees(lon1: Double, lon2: Double): Double {
        var diff = (lon2 - lon1) % 360.0
        if (diff > 180.0) diff -= 360.0
        if (diff < -180.0) diff += 360.0
        return diff
    }

    /**
     * Great-circle Haversine distance in meters between two WGS84 coordinates.
     * Returns [Double.NaN] if either coordinate is invalid.
     */
    fun haversineDistanceMeters(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double
    ): Double {
        if (!isValidCoordinate(lat1, lon1) || !isValidCoordinate(lat2, lon2)) {
            return Double.NaN
        }
        if (lat1 == lat2 && lon1 == lon2) return 0.0

        val dLat = (lat2 - lat1) * DEG_TO_RAD
        val dLon = deltaLongitudeDegrees(lon1, lon2) * DEG_TO_RAD
        val radLat1 = lat1 * DEG_TO_RAD
        val radLat2 = lat2 * DEG_TO_RAD

        val sinHalfDLat = sin(dLat * 0.5)
        val sinHalfDLon = sin(dLon * 0.5)
        val a = sinHalfDLat * sinHalfDLat +
            cos(radLat1) * cos(radLat2) * sinHalfDLon * sinHalfDLon
        val clampedA = min(1.0, max(0.0, a))
        val c = 2.0 * atan2(sqrt(clampedA), sqrt(1.0 - clampedA))
        return EARTH_RADIUS_METERS * c
    }

    fun haversineDistanceMeters(a: GeoPoint, b: GeoPoint): Double =
        haversineDistanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)

    /**
     * Initial forward azimuth in degrees [0, 360) from point 1 to point 2.
     */
    fun initialBearingDegrees(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double
    ): Float {
        if (!isValidCoordinate(lat1, lon1) || !isValidCoordinate(lat2, lon2)) {
            return 0f
        }
        if (lat1 == lat2 && lon1 == lon2) return 0f

        val phi1 = lat1 * DEG_TO_RAD
        val phi2 = lat2 * DEG_TO_RAD
        val dLambda = deltaLongitudeDegrees(lon1, lon2) * DEG_TO_RAD

        val y = sin(dLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
        val thetaDeg = atan2(y, x) * RAD_TO_DEG
        return normalizeAngleDegrees(thetaDeg.toFloat())
    }

    fun initialBearingDegrees(from: GeoPoint, to: GeoPoint): Float =
        initialBearingDegrees(from.latitude, from.longitude, to.latitude, to.longitude)

    /**
     * Normalizes an angle in degrees into [0, 360).
     */
    fun normalizeAngleDegrees(angle: Float): Float {
        if (!angle.isFinite()) return 0f
        var normalized = angle % 360f
        if (normalized < 0f) normalized += 360f
        return if (normalized >= 360f) 0f else normalized
    }

    /**
     * Shortest signed angular delta (to - from) in degrees within (-180, +180].
     * Prevents discontinuities across the 359° -> 1° wraparound boundary.
     */
    fun shortestAngleDeltaDegrees(fromDegrees: Float, toDegrees: Float): Float {
        if (!fromDegrees.isFinite() || !toDegrees.isFinite()) return 0f
        val from = normalizeAngleDegrees(fromDegrees)
        val to = normalizeAngleDegrees(toDegrees)
        var diff = to - from
        if (diff > 180f) diff -= 360f
        if (diff <= -180f) diff += 360f
        return diff
    }

    /**
     * Smoothly interpolates between two compass bearings across 0°/360°.
     */
    fun interpolateBearingDegrees(fromDegrees: Float, toDegrees: Float, fraction: Float): Float {
        val t = fraction.coerceIn(0f, 1f)
        val delta = shortestAngleDeltaDegrees(fromDegrees, toDegrees)
        return normalizeAngleDegrees(fromDegrees + delta * t)
    }

    /**
     * Minimum distance in meters from [point] to line segment [segA] -> [segB],
     * using a local equirectangular tangent-plane projection with parameter t clamped to [0, 1].
     *
     * Returns [Double.NaN] if any input coordinate is invalid.
     */
    fun distancePointToSegment(
        point: GeoPoint,
        segA: GeoPoint,
        segB: GeoPoint
    ): Double {
        return projectPointToSegment(
            pointLat = point.latitude,
            pointLon = point.longitude,
            segALat = segA.latitude,
            segALon = segA.longitude,
            segBLat = segB.latitude,
            segBLon = segB.longitude
        )?.distanceMeters ?: Double.NaN
    }

    fun distancePointToSegment(
        pointLat: Double,
        pointLon: Double,
        segALat: Double,
        segALon: Double,
        segBLat: Double,
        segBLon: Double
    ): Double {
        return projectPointToSegment(
            pointLat = pointLat,
            pointLon = pointLon,
            segALat = segALat,
            segALon = segALon,
            segBLat = segBLat,
            segBLon = segBLon
        )?.distanceMeters ?: Double.NaN
    }

    /**
     * Projects a geographic point onto segment A -> B in local metric space (East, North)
     * centered at segment origin A, clamping projection parameter t to [0.0, 1.0].
     *
     * Handles degenerate segments (A == B), sub-millimeter segments, antimeridian crossings,
     * and invalid coordinates safely.
     */
    fun projectPointToSegment(
        pointLat: Double,
        pointLon: Double,
        segALat: Double,
        segALon: Double,
        segBLat: Double,
        segBLon: Double
    ): SegmentProjection? {
        if (!isValidCoordinate(pointLat, pointLon) ||
            !isValidCoordinate(segALat, segALon) ||
            !isValidCoordinate(segBLat, segBLon)
        ) {
            return null
        }

        val meanLatRad = ((segALat + segBLat) * 0.5) * DEG_TO_RAD
        val cosLat = max(1e-6, cos(meanLatRad))

        val dLonAB = deltaLongitudeDegrees(segALon, segBLon)
        val dLatAB = segBLat - segALat
        val bx = dLonAB * DEG_TO_RAD * EARTH_RADIUS_METERS * cosLat
        val by = dLatAB * DEG_TO_RAD * EARTH_RADIUS_METERS

        val dLonAP = deltaLongitudeDegrees(segALon, pointLon)
        val dLatAP = pointLat - segALat
        val px = dLonAP * DEG_TO_RAD * EARTH_RADIUS_METERS * cosLat
        val py = dLatAP * DEG_TO_RAD * EARTH_RADIUS_METERS

        val segLenSq = bx * bx + by * by
        // Degenerate or near-zero-length segment (< 1 millimeter)
        if (segLenSq < 1e-6) {
            val dist = haversineDistanceMeters(pointLat, pointLon, segALat, segALon)
            return SegmentProjection(
                distanceMeters = dist,
                parameterT = 0.0,
                projectedPoint = GeoPoint(segALat, segALon),
                distanceAlongSegmentMeters = 0.0,
                segmentLengthMeters = 0.0
            )
        }

        val segLength = hypot(bx, by)
        val rawT = (px * bx + py * by) / segLenSq
        val clampedT = rawT.coerceIn(0.0, 1.0)

        val projLat = segALat + clampedT * dLatAB
        val projLon = normalizeLongitude(segALon + clampedT * dLonAB)
        val distanceMeters = haversineDistanceMeters(pointLat, pointLon, projLat, projLon)

        return SegmentProjection(
            distanceMeters = distanceMeters,
            parameterT = clampedT,
            projectedPoint = GeoPoint(projLat, projLon),
            distanceAlongSegmentMeters = clampedT * segLength,
            segmentLengthMeters = segLength
        )
    }

    fun projectPointToSegment(
        point: GeoPoint,
        segA: GeoPoint,
        segB: GeoPoint
    ): SegmentProjection? = projectPointToSegment(
        pointLat = point.latitude,
        pointLon = point.longitude,
        segALat = segA.latitude,
        segALon = segA.longitude,
        segBLat = segB.latitude,
        segBLon = segB.longitude
    )
}
