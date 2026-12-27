package com.maps.navigator.road

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.DispatcherProvider
import com.maps.navigator.location.LocationData
import com.maps.navigator.location.OsmMaxSpeedParser
import com.maps.navigator.location.SpeedLimitInfo
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.GeoUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Why no limit was shown for a fix. Used by diagnostics and tests; never shown to the user as data. */
enum class SpeedLimitRejection {
    INVALID_FIX,
    NO_CACHED_WAYS,
    NO_WAY_IN_RADIUS,
    ALL_REJECTED_BY_HEADING,
    AMBIGUOUS_NEARBY_ROADS,
    NO_MAXSPEED_TAG,
    DIRECTIONAL_TAG_WITHOUT_DIRECTION,
    UNPARSEABLE_MAXSPEED
}

/** Outcome of matching the vehicle to a road way. */
sealed interface SpeedLimitResolution {
    val info: SpeedLimitInfo

    /**
     * A road was matched. [info] is UNAVAILABLE when the matched road carries no usable limit;
     * [reason] then explains why.
     */
    data class Matched(
        val wayId: Long,
        val highway: String,
        val wayName: String?,
        val forwardTravel: Boolean?,
        val distanceMeters: Double,
        val candidateCount: Int,
        val reason: SpeedLimitRejection?,
        override val info: SpeedLimitInfo
    ) : SpeedLimitResolution

    /** No road could be matched, so no limit is shown. */
    data class Rejected(val reason: SpeedLimitRejection) : SpeedLimitResolution {
        override val info: SpeedLimitInfo = SpeedLimitInfo.UNAVAILABLE
    }
}

/**
 * Matches the vehicle position and travel bearing to the most plausible drivable OSM way, then
 * resolves the limit for the travel direction.
 *
 * Rules:
 *  - Only drivable ways (see [OverpassParser.DRIVEABLE_HIGHWAY_VALUES]) are candidates.
 *  - Only segments within the match radius of the GPS fix are candidates. The radius is never
 *    widened beyond the caller's value.
 *  - Heading (when reliable) penalises segments that run across the travel direction, so parallel
 *    and perpendicular streets lose to the road actually driven.
 *  - One-way ways are only eligible in their own direction, which separates opposite carriageways.
 *  - Without a reliable heading, two-way ways have an unknown direction, so direction-specific
 *    limits are never guessed.
 *  - Close candidates with different limits are reported as ambiguous instead of guessed.
 *  - A small hysteresis keeps the previous way when it is almost as good, which prevents flicker.
 */
object SpeedLimitResolver {

    private const val HEADING_PENALTY_METERS = 12.0
    private const val MAX_TRAVEL_DEVIATION_DEGREES = 100.0
    private const val AMBIGUITY_MARGIN_METERS = 6.0
    private const val HYSTERESIS_METERS = 4.0

    /** Bounding-box prefilter padding. Larger than the largest allowed radius (40 m ≈ 0.00036°). */
    private const val BBOX_PADDING_DEGREES = 0.0006

    private class Candidate(
        val way: OsmWay,
        val distanceMeters: Double,
        val score: Double,
        val forwardTravel: Boolean?
    )

    private class WayProbe(
        val candidate: Candidate?,
        val inRadius: Boolean,
        val headingRejected: Boolean
    )

    fun resolve(
        point: GeoPoint,
        travelBearingDegrees: Float?,
        ways: Collection<OsmWay>,
        radiusMeters: Double,
        previousWayId: Long? = null
    ): SpeedLimitResolution {
        if (!point.isValid || !radiusMeters.isFinite() || radiusMeters <= 0.0) {
            return SpeedLimitResolution.Rejected(SpeedLimitRejection.INVALID_FIX)
        }
        if (ways.isEmpty()) return SpeedLimitResolution.Rejected(SpeedLimitRejection.NO_CACHED_WAYS)
        val heading = travelBearingDegrees?.takeIf { it.isFinite() }

        val candidates = ArrayList<Candidate>()
        var inRadiusWays = 0
        var headingRejectedWays = 0
        for (way in ways) {
            if (way.highway !in OverpassParser.DRIVEABLE_HIGHWAY_VALUES) continue
            val b = way.bounds
            if (point.latitude < b.minLat - BBOX_PADDING_DEGREES || point.latitude > b.maxLat + BBOX_PADDING_DEGREES ||
                point.longitude < b.minLon - BBOX_PADDING_DEGREES || point.longitude > b.maxLon + BBOX_PADDING_DEGREES
            ) continue
            val probe = probeWay(point, heading, way, radiusMeters)
            if (probe.inRadius) inRadiusWays++
            if (probe.headingRejected) headingRejectedWays++
            probe.candidate?.let { candidates += it }
        }
        if (candidates.isEmpty()) {
            return SpeedLimitResolution.Rejected(
                when {
                    inRadiusWays == 0 -> SpeedLimitRejection.NO_WAY_IN_RADIUS
                    headingRejectedWays > 0 -> SpeedLimitRejection.ALL_REJECTED_BY_HEADING
                    else -> SpeedLimitRejection.NO_WAY_IN_RADIUS
                }
            )
        }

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
                return SpeedLimitResolution.Rejected(SpeedLimitRejection.AMBIGUOUS_NEARBY_ROADS)
            }
        }

        val info = limitFor(best.way, best.forwardTravel)
        return SpeedLimitResolution.Matched(
            wayId = best.way.id,
            highway = best.way.highway,
            wayName = best.way.name,
            forwardTravel = best.forwardTravel,
            distanceMeters = best.distanceMeters,
            candidateCount = candidates.size,
            reason = if (info.limitKmh == null) reasonWithoutLimit(best.way, best.forwardTravel) else null,
            info = info
        )
    }

    private fun probeWay(point: GeoPoint, heading: Float?, way: OsmWay, radiusMeters: Double): WayProbe {
        val pts = way.geometry
        var bestScore = Double.POSITIVE_INFINITY
        var bestDistance = 0.0
        var bestForward: Boolean? = null
        var inRadius = false
        var headingRejected = false
        for (i in 0 until pts.size - 1) {
            val a = pts[i]
            val b = pts[i + 1]
            val distance = GeoUtils.distancePointToSegment(point, a, b)
            // NaN-safe: a NaN distance must never pass as "within radius".
            if (!(distance <= radiusMeters)) continue
            inRadius = true

            var forward: Boolean? = null
            var penalty = 0.0
            if (heading != null) {
                val segmentBearing = GeoUtils.initialBearingDegrees(a, b)
                val forwardDeviation = abs(GeoUtils.shortestAngleDeltaDegrees(heading, segmentBearing).toDouble())
                val deviation: Double = when (way.oneway) {
                    OneWayDirection.FORWARD -> {
                        forward = true
                        forwardDeviation
                    }
                    OneWayDirection.REVERSED -> {
                        forward = false
                        180.0 - forwardDeviation
                    }
                    OneWayDirection.NONE -> {
                        forward = forwardDeviation <= 90.0
                        if (forward) forwardDeviation else 180.0 - forwardDeviation
                    }
                }
                if (deviation > MAX_TRAVEL_DEVIATION_DEGREES) {
                    headingRejected = true
                    continue
                }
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
        val candidate = if (bestScore.isInfinite()) {
            null
        } else {
            Candidate(way, bestDistance, bestScore, bestForward)
        }
        return WayProbe(candidate, inRadius, headingRejected)
    }

    /**
     * Direction-aware limit. Directional tags are used only when the travel direction is known.
     * When it is unknown, a direction-specific tag makes the limit ambiguous, so only a symmetric
     * `maxspeed` is accepted.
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

    private fun reasonWithoutLimit(way: OsmWay, forwardTravel: Boolean?): SpeedLimitRejection {
        if (forwardTravel == null && (way.maxspeedForwardRaw != null || way.maxspeedBackwardRaw != null)) {
            return SpeedLimitRejection.DIRECTIONAL_TAG_WITHOUT_DIRECTION
        }
        val raw = when (forwardTravel) {
            true -> way.maxspeedForwardRaw ?: way.maxspeedRaw
            false -> way.maxspeedBackwardRaw ?: way.maxspeedRaw
            null -> way.maxspeedRaw
        }
        return if (raw == null) SpeedLimitRejection.NO_MAXSPEED_TAG else SpeedLimitRejection.UNPARSEABLE_MAXSPEED
    }
}

/**
 * Holds the speed-limit state for the navigation session. Each GPS fix re-resolves the road, so a
 * road change is reflected immediately without a separate polling loop.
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

/**
 * The complete GPS-to-speed-limit path: picks the grid cells around the fix, requests any missing
 * ways (non-blocking, through [requestWays]), resolves against cached ways only, and publishes the
 * result through [SpeedLimitManager]. Never blocks on the network.
 */
class SpeedLimitPipeline(
    private val repository: RoadDataRepository,
    private val manager: SpeedLimitManager,
    private val dispatchers: DispatcherProvider,
    private val configProvider: () -> AppConfig
) {
    private var lastLogKey: String? = null

    val info: StateFlow<SpeedLimitInfo> = manager.info

    suspend fun onFix(location: LocationData, requestWays: (List<GridCell>) -> Unit): SpeedLimitResolution {
        val cfg = configProvider()
        val point = location.point
        val cells = repository.waysGrid.cellsAround(point, MATCH_PADDING_DEGREES)
        if (cells.any { !repository.hasWays(it) }) requestWays(cells)

        val radius = max(cfg.speedLimitMatchRadiusMeters, min(location.accuracyMeters * 1.2, MAX_ACCURACY_RADIUS_METERS))
        val bearing = location.bearingDegrees.takeIf { location.hasReliableMovingBearing(cfg.minReliableHeadingSpeedKmh) }

        val ways = repository.cachedWays(cells)
        val resolution = withContext(dispatchers.default) {
            manager.update(point, bearing, ways, radius)
        }
        logIfChanged(location, resolution, ways.size, radius)
        return resolution
    }

    fun reset() {
        lastLogKey = null
        manager.reset()
    }

    /** Logs only when the outcome changes, so per-fix logging does not flood the log. */
    private fun logIfChanged(location: LocationData, resolution: SpeedLimitResolution, cachedWays: Int, radius: Double) {
        val key = when (resolution) {
            is SpeedLimitResolution.Matched -> "m:${resolution.wayId}:${resolution.info.limitKmh}:${resolution.info.source}:${resolution.reason}"
            is SpeedLimitResolution.Rejected -> "r:${resolution.reason}"
        }
        if (key == lastLogKey) return
        lastLogKey = key
        RoadDiagnostics.speedLimitDecision(
            location = location,
            resolution = resolution,
            cachedWays = cachedWays,
            radiusMeters = radius
        )
    }

    companion object {
        private const val MAX_ACCURACY_RADIUS_METERS = 40.0

        /** Covers the largest match radius (40 m) plus margin, so every candidate way is in a fetched cell. */
        private const val MATCH_PADDING_DEGREES = 0.0006
    }
}
