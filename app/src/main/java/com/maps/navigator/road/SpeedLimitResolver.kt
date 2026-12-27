package com.maps.navigator.road

import com.maps.navigator.location.OsmMaxSpeedParser
import com.maps.navigator.location.SpeedLimitInfo
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.GeoUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/** Outcome of matching the vehicle to a road way. */
sealed interface SpeedLimitResolution {
    val info: SpeedLimitInfo

    /** Vehicle matched to one way. [forwardTravel] is `null` when the travel direction is unknown. */
    data class Matched(
        val wayId: Long,
        val forwardTravel: Boolean?,
        val distanceMeters: Double,
        override val info: SpeedLimitInfo
    ) : SpeedLimitResolution

    /** Two plausible roads with different limits fit the GPS fix; no limit is shown. */
    data class Ambiguous(override val info: SpeedLimitInfo = SpeedLimitInfo.UNAVAILABLE) : SpeedLimitResolution

    /** No driveable OSM way lies within the match radius. */
    data object NoRoad : SpeedLimitResolution {
        override val info: SpeedLimitInfo = SpeedLimitInfo.UNAVAILABLE
    }
}

/**
 * Matches the vehicle position and travel bearing to the most plausible OSM way, then
 * resolves the limit for the travel direction.
 *
 * Rules:
 *  - Only segments within [radiusMeters] of the GPS fix are candidates.
 *  - Heading (when reliable) adds a penalty for segments that run across the travel
 *    direction, so parallel and perpendicular streets lose to the road actually driven.
 *  - One-way ways (including implied motorway one-ways) are only eligible in their own
 *    direction, which separates opposite carriageways.
 *  - Without a reliable heading, two-way ways have an unknown direction, so
 *    direction-specific limits are never guessed.
 *  - Close candidates with different limits are reported as ambiguous instead of guessed.
 *  - A small hysteresis keeps the previous way when it is almost as good, which prevents flicker.
 */
object SpeedLimitResolver {

    private const val HEADING_PENALTY_METERS = 12.0
    private const val MAX_TRAVEL_DEVIATION_DEGREES = 100.0
    private const val AMBIGUITY_MARGIN_METERS = 6.0
    private const val HYSTERESIS_METERS = 4.0
    private const val BBOX_PADDING_DEGREES = 0.0005

    private class Candidate(
        val way: OsmWay,
        val distanceMeters: Double,
        val score: Double,
        val forwardTravel: Boolean?
    )

    fun resolve(
        point: GeoPoint,
        travelBearingDegrees: Float?,
        ways: Collection<OsmWay>,
        radiusMeters: Double,
        previousWayId: Long? = null
    ): SpeedLimitResolution {
        if (!point.isValid || ways.isEmpty()) return SpeedLimitResolution.NoRoad
        val heading = travelBearingDegrees?.takeIf { it.isFinite() }

        val candidates = ArrayList<Candidate>()
        for (way in ways) {
            val b = way.bounds
            if (point.latitude < b.minLat - BBOX_PADDING_DEGREES || point.latitude > b.maxLat + BBOX_PADDING_DEGREES ||
                point.longitude < b.minLon - BBOX_PADDING_DEGREES || point.longitude > b.maxLon + BBOX_PADDING_DEGREES
            ) continue
            bestCandidateOf(point, heading, way, radiusMeters)?.let { candidates += it }
        }
        if (candidates.isEmpty()) return SpeedLimitResolution.NoRoad

        candidates.sortBy { it.score }
        var best = candidates[0]
        if (previousWayId != null && previousWayId != best.way.id) {
            val previous = candidates.firstOrNull { it.way.id == previousWayId }
            if (previous != null && previous.score <= best.score + HYSTERESIS_METERS) {
                best = previous
            }
        }

        val rival = candidates.firstOrNull { it.way.id != best.way.id }
        if (rival != null && rival.score - best.score < AMBIGUITY_MARGIN_METERS) {
            val bestLimit = limitFor(best.way, best.forwardTravel)
            val rivalLimit = limitFor(rival.way, rival.forwardTravel)
            if (bestLimit.limitKmh != rivalLimit.limitKmh) {
                return SpeedLimitResolution.Ambiguous()
            }
        }

        return SpeedLimitResolution.Matched(
            wayId = best.way.id,
            forwardTravel = best.forwardTravel,
            distanceMeters = best.distanceMeters,
            info = limitFor(best.way, best.forwardTravel)
        )
    }

    private fun bestCandidateOf(
        point: GeoPoint,
        heading: Float?,
        way: OsmWay,
        radiusMeters: Double
    ): Candidate? {
        val pts = way.geometry
        var bestScore = Double.POSITIVE_INFINITY
        var bestDistance = 0.0
        var bestForward: Boolean? = null
        for (i in 0 until pts.size - 1) {
            val a = pts[i]
            val b = pts[i + 1]
            val distance = GeoUtils.distancePointToSegment(point, a, b)
            if (distance > radiusMeters) continue

            var forward: Boolean? = null
            var penalty = 0.0
            if (heading != null) {
                val segmentBearing = GeoUtils.initialBearingDegrees(a, b)
                val forwardDeviation = abs(GeoUtils.shortestAngleDeltaDegrees(heading, segmentBearing).toDouble())
                val deviation: Double
                when (way.oneway) {
                    OneWayDirection.FORWARD -> {
                        forward = true
                        deviation = forwardDeviation
                    }
                    OneWayDirection.REVERSED -> {
                        forward = false
                        deviation = 180.0 - forwardDeviation
                    }
                    OneWayDirection.NONE -> {
                        forward = forwardDeviation <= 90.0
                        deviation = if (forward) forwardDeviation else 180.0 - forwardDeviation
                    }
                }
                if (deviation > MAX_TRAVEL_DEVIATION_DEGREES) continue
                penalty = deviation / 90.0 * HEADING_PENALTY_METERS
            } else if (way.oneway != OneWayDirection.NONE) {
                forward = way.oneway == OneWayDirection.FORWARD
            }

            val score = distance + penalty
            if (score < bestScore) {
                bestScore = score
                bestDistance = distance
                bestForward = forward
            }
        }
        if (bestScore.isInfinite()) return null
        return Candidate(way, bestDistance, bestScore, bestForward)
    }

    /**
     * Direction-aware limit. Directional tags are used only when the travel direction is
     * known. When it is unknown, a direction-specific tag makes the limit ambiguous, so
     * only a symmetric `maxspeed` is accepted.
     */
    internal fun limitFor(way: OsmWay, forwardTravel: Boolean?): SpeedLimitInfo {
        if (forwardTravel == null) {
            if (way.maxspeedForwardRaw != null || way.maxspeedBackwardRaw != null) {
                return SpeedLimitInfo.UNAVAILABLE
            }
            return OsmMaxSpeedParser.parse(way.maxspeedRaw)
        }
        val directional = if (forwardTravel) way.maxspeedForwardRaw else way.maxspeedBackwardRaw
        return OsmMaxSpeedParser.parse(directional ?: way.maxspeedRaw)
    }
}

/**
 * Holds the speed-limit state for the navigation session. Each GPS fix re-resolves the
 * segment, so a road change is reflected immediately without a separate polling loop.
 */
class SpeedLimitManager {

    private var lastWayId: Long? = null
    private val _info = MutableStateFlow(SpeedLimitInfo.UNAVAILABLE)
    val info: StateFlow<SpeedLimitInfo> = _info

    fun update(
        point: GeoPoint,
        travelBearingDegrees: Float?,
        ways: Collection<OsmWay>,
        radiusMeters: Double
    ): SpeedLimitResolution {
        val resolution = SpeedLimitResolver.resolve(point, travelBearingDegrees, ways, radiusMeters, lastWayId)
        lastWayId = (resolution as? SpeedLimitResolution.Matched)?.wayId
        _info.value = resolution.info
        return resolution
    }

    fun reset() {
        lastWayId = null
        _info.value = SpeedLimitInfo.UNAVAILABLE
    }
}
