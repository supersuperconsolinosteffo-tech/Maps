package com.maps.navigator.navigation

import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.GeoUtils
import kotlin.math.max
import kotlin.math.min

/**
 * Result of snapping a live GPS coordinate onto a route polyline.
 */
data class PolylineSnap(
    val segmentIndex: Int,
    val parameterT: Double,
    val projectedPoint: GeoPoint,
    val distanceFromRouteMeters: Double,
    val distanceAlongRouteMeters: Double,
    val segmentBearingDegrees: Float
)

/**
 * Precomputes cumulative metric distances along a route polyline once per route
 * selection and executes O(1) windowed local snapping on 1 Hz GPS callbacks,
 * falling back to full-polyline search only when outside the local corridor.
 */
class RouteGeometry(
    val points: List<GeoPoint>
) {
    val segmentCount: Int = (points.size - 1).coerceAtLeast(0)

    /** Cumulative distance in meters at each vertex `0..points.lastIndex`. */
    private val cumulativeVertexMeters: DoubleArray = DoubleArray(points.size)
    private val segmentBearings: FloatArray = FloatArray(segmentCount)

    val totalLengthMeters: Double

    init {
        var acc = 0.0
        for (i in 0 until segmentCount) {
            val a = points[i]
            val b = points[i + 1]
            val segLen = GeoUtils.haversineDistanceMeters(a, b).let {
                if (it.isFinite() && it >= 0.0) it else 0.0
            }
            segmentBearings[i] = GeoUtils.initialBearingDegrees(a, b)
            acc += segLen
            cumulativeVertexMeters[i + 1] = acc
        }
        totalLengthMeters = acc
    }

    fun cumulativeMetersAtVertex(vertexIndex: Int): Double {
        if (points.isEmpty()) return 0.0
        val idx = vertexIndex.coerceIn(0, points.lastIndex)
        return cumulativeVertexMeters[idx]
    }

    /**
     * Finds the best projection of [point] near [hintSegmentIndex] for monotonic
     * route progress while also computing the true minimum distance to the entire
     * polyline when outside the immediate corridor (for accurate deviation checks).
     */
    fun snap(
        point: GeoPoint,
        hintSegmentIndex: Int,
        vehicleBearingDegrees: Float? = null
    ): PolylineSnap? {
        if (!point.isValid || segmentCount == 0) return null

        val clampedHint = hintSegmentIndex.coerceIn(0, segmentCount - 1)
        val localStart = max(0, clampedHint - LOCAL_BACKTRACK_SEGMENTS)
        val localEnd = min(segmentCount - 1, clampedHint + LOCAL_LOOKAHEAD_SEGMENTS)

        val localBest = searchRange(point, localStart, localEnd, vehicleBearingDegrees)

        // Fast path: vehicle is clearly on the expected corridor (< 30 m)
        if (localBest != null && localBest.distanceFromRouteMeters <= CORRIDOR_FAST_PATH_METERS) {
            return localBest
        }

        // Full scan to find true nearest segment anywhere on the route (e.g. rejoined ahead)
        val globalBest = searchRange(point, 0, segmentCount - 1, vehicleBearingDegrees)
        return globalBest ?: localBest
    }

    /**
     * Exact minimum Euclidean/geodesic distance in meters from [point] to any segment
     * of the polyline (without heading penalty), used for route deviation detection.
     */
    fun minimumDistanceMeters(point: GeoPoint, hintSegmentIndex: Int = 0): Double {
        if (!point.isValid || segmentCount == 0) return Double.NaN

        val clampedHint = hintSegmentIndex.coerceIn(0, segmentCount - 1)
        val localStart = max(0, clampedHint - 4)
        val localEnd = min(segmentCount - 1, clampedHint + 40)

        var minDist = Double.POSITIVE_INFINITY
        for (i in localStart..localEnd) {
            val d = GeoUtils.distancePointToSegment(point, points[i], points[i + 1])
            if (d.isFinite() && d < minDist) {
                minDist = d
                if (minDist < 5.0) return minDist
            }
        }
        if (minDist <= 25.0) {
            return minDist
        }

        for (i in 0 until localStart) {
            val d = GeoUtils.distancePointToSegment(point, points[i], points[i + 1])
            if (d.isFinite() && d < minDist) minDist = d
        }
        for (i in (localEnd + 1) until segmentCount) {
            val d = GeoUtils.distancePointToSegment(point, points[i], points[i + 1])
            if (d.isFinite() && d < minDist) minDist = d
        }
        return minDist
    }

    private fun searchRange(
        point: GeoPoint,
        startSeg: Int,
        endSeg: Int,
        vehicleBearingDegrees: Float?
    ): PolylineSnap? {
        var bestSnap: PolylineSnap? = null
        var bestScore = Double.POSITIVE_INFINITY

        for (segIdx in startSeg..endSeg) {
            val proj = GeoUtils.projectPointToSegment(
                point = point,
                segA = points[segIdx],
                segB = points[segIdx + 1]
            ) ?: continue

            val segBearing = segmentBearings[segIdx]
            // Mild heading tie-breaker at intersections when two segments cross
            val headingPenalty = if (vehicleBearingDegrees != null && proj.segmentLengthMeters > 2.0) {
                val angleDiff = kotlin.math.abs(
                    GeoUtils.shortestAngleDeltaDegrees(vehicleBearingDegrees, segBearing)
                )
                if (angleDiff > 120f) 14.0 else (angleDiff / 180.0) * 4.0
            } else {
                0.0
            }

            val score = proj.distanceMeters + headingPenalty
            if (score < bestScore) {
                bestScore = score
                val alongMeters = cumulativeVertexMeters[segIdx] + proj.distanceAlongSegmentMeters
                bestSnap = PolylineSnap(
                    segmentIndex = segIdx,
                    parameterT = proj.parameterT,
                    projectedPoint = proj.projectedPoint,
                    distanceFromRouteMeters = proj.distanceMeters,
                    distanceAlongRouteMeters = alongMeters.coerceIn(0.0, totalLengthMeters),
                    segmentBearingDegrees = segBearing
                )
            }
        }
        return bestSnap
    }

    companion object {
        private const val LOCAL_BACKTRACK_SEGMENTS = 2
        private const val LOCAL_LOOKAHEAD_SEGMENTS = 35
        private const val CORRIDOR_FAST_PATH_METERS = 30.0
    }
}
