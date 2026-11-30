package com.maps.navigator.routing

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.ErrorKind
import com.maps.navigator.core.HttpTransport
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.GeoUtils
import com.maps.navigator.util.TimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * OSRM (Open Source Routing Machine) REST client.
 *
 * Uses `/route/v1/driving/{lon1},{lat1};{lon2},{lat2}` with configurable base URL,
 * GeoJSON full overview geometry, turn-by-turn steps, up to 3 alternatives, and
 * optional origin heading (`bearings=`) constraints with automatic unconstrained fallback
 * when a U-turn or reverse-direction exit is genuinely required.
 */
class OsrmRoutingClient(
    private val httpTransport: HttpTransport,
    private val routeParser: RouteParser,
    private val configProvider: () -> AppConfig
) : RoutingProvider {

    private val routeBatchCounter = AtomicLong(1L)

    override suspend fun calculateRoutes(
        origin: GeoPoint,
        destination: GeoPoint,
        maxAlternatives: Int
    ): AppResult<List<RouteAlternative>> {
        return calculateRoutes(
            origin = origin,
            destination = destination,
            options = RoutingRequestOptions(
                maxAlternatives = maxAlternatives,
                originBearingDegrees = null,
                allowUnconstrainedFallback = false
            )
        )
    }

    override suspend fun calculateRoutes(
        origin: GeoPoint,
        destination: GeoPoint,
        options: RoutingRequestOptions
    ): AppResult<List<RouteAlternative>> {
        if (!origin.isValid || !destination.isValid) {
            return AppResult.Error(
                kind = ErrorKind.INVALID_RESPONSE,
                userMessage = "Posizione di partenza o destinazione non valida."
            )
        }

        val cfg = configProvider()
        val validBearing = options.originBearingDegrees?.takeIf { it.isFinite() }

        val primaryUrl = buildRouteUrl(
            baseUrl = cfg.osrmBaseUrl,
            origin = origin,
            destination = destination,
            maxAlternatives = options.maxAlternatives,
            originBearingDegrees = validBearing,
            bearingToleranceDegrees = options.bearingToleranceDegrees
        )

        val primaryResult = executeRouteRequest(primaryUrl, cfg)

        // When no bearing constraint was applied or fallback is disabled, return directly
        if (validBearing == null || !options.allowUnconstrainedFallback) {
            return primaryResult
        }

        return when (primaryResult) {
            is AppResult.Error -> {
                // If no road segment matched the forward cone (e.g. dead-end / cul-de-sac /
                // opposite one-way), seamlessly fall back to unconstrained routing so legal
                // U-turns and turnaround routes remain available.
                if (primaryResult.kind == ErrorKind.NO_ROUTE ||
                    primaryResult.kind == ErrorKind.INVALID_RESPONSE
                ) {
                    val fallbackUrl = buildRouteUrl(
                        baseUrl = cfg.osrmBaseUrl,
                        origin = origin,
                        destination = destination,
                        maxAlternatives = options.maxAlternatives,
                        originBearingDegrees = null
                    )
                    executeRouteRequest(fallbackUrl, cfg)
                } else {
                    primaryResult
                }
            }

            is AppResult.Success -> {
                val forwardAlternatives = primaryResult.data
                if (areAllCandidatesExtremeDetours(origin, destination, forwardAlternatives, options)) {
                    val fallbackUrl = buildRouteUrl(
                        baseUrl = cfg.osrmBaseUrl,
                        origin = origin,
                        destination = destination,
                        maxAlternatives = options.maxAlternatives,
                        originBearingDegrees = null
                    )
                    val fallbackResult = executeRouteRequest(fallbackUrl, cfg)
                    if (fallbackResult is AppResult.Success && fallbackResult.data.isNotEmpty()) {
                        AppResult.Success(
                            mergeDistinctAlternatives(forwardAlternatives, fallbackResult.data, cfg)
                        )
                    } else {
                        primaryResult
                    }
                } else {
                    primaryResult
                }
            }
        }
    }

    private suspend fun executeRouteRequest(
        url: String,
        cfg: AppConfig
    ): AppResult<List<RouteAlternative>> {
        val response = httpTransport.get(
            url = url,
            connectTimeoutMs = cfg.httpConnectTimeoutMs,
            readTimeoutMs = cfg.httpReadTimeoutMs
        )

        return when (response) {
            is AppResult.Error -> response
            is AppResult.Success -> {
                val status = response.data.statusCode
                val body = response.data.body
                // OSRM returns 400 JSON payloads for NoRoute / NoSegment — parse those first
                if (status == 400 && body.trimStart().startsWith("{")) {
                    return routeParser.parse(body, "route_${routeBatchCounter.getAndIncrement()}")
                }
                if (status == 429) {
                    return AppResult.Error(
                        kind = ErrorKind.RATE_LIMITED,
                        userMessage = "Servizio di calcolo percorsi occupato. Riprova tra pochi secondi.",
                        httpCode = status
                    )
                }
                if (status !in 200..299) {
                    return AppResult.Error(
                        kind = ErrorKind.SERVER_ERROR,
                        userMessage = "Servizio di calcolo percorsi non disponibile (HTTP $status).",
                        httpCode = status
                    )
                }
                val batchId = "route_${routeBatchCounter.getAndIncrement()}"
                routeParser.parse(body, batchId)
            }
        }
    }

    /**
     * Detects when every forward-constrained candidate is an extreme multi-kilometer loop
     * relative to the destination distance or prior remaining trip, prompting an unconstrained
     * query so `AdaptiveRouteSelector` can weigh the loop against a genuine U-turn.
     */
    internal fun areAllCandidatesExtremeDetours(
        origin: GeoPoint,
        destination: GeoPoint,
        candidates: List<RouteAlternative>,
        options: RoutingRequestOptions
    ): Boolean {
        if (candidates.isEmpty()) return true
        val straightLineMeters = GeoUtils.haversineDistanceMeters(origin, destination)
        if (!straightLineMeters.isFinite()) return false

        val refDistance = options.expectedRemainingDistanceMeters
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?: straightLineMeters
        val refDuration = options.expectedRemainingDurationSeconds
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?: (straightLineMeters / 11.0)

        val distanceCeiling = max(refDistance * 2.5, straightLineMeters * 3.5) + 1_200.0
        val durationCeiling = refDuration + 210.0

        return candidates.all { alt ->
            alt.route.totalDistanceMeters > distanceCeiling &&
                alt.route.totalDurationSeconds > durationCeiling
        }
    }

    private fun mergeDistinctAlternatives(
        firstGroup: List<RouteAlternative>,
        secondGroup: List<RouteAlternative>,
        cfg: AppConfig
    ): List<RouteAlternative> {
        val merged = ArrayList<RouteAlternative>(firstGroup.size + secondGroup.size)
        val seenFingerprints = HashSet<String>()

        for (alt in firstGroup + secondGroup) {
            val r = alt.route
            val midPt = r.geometry[r.geometry.size / 2]
            val fp = String.format(
                Locale.US,
                "%d_%d_%.4f_%.4f",
                (r.totalDistanceMeters / 25.0).roundToInt(),
                (r.totalDurationSeconds / 5.0).roundToInt(),
                midPt.latitude,
                midPt.longitude
            )
            if (seenFingerprints.add(fp)) {
                merged.add(alt)
            }
        }
        if (merged.isEmpty()) return firstGroup

        val primaryDuration = merged.first().route.totalDurationSeconds
        val maxComparable = primaryDuration + max(
            cfg.alternativeMaxExtraSecondsFloor,
            primaryDuration * cfg.alternativeMaxExtraRatio
        )
        return merged.mapIndexed { idx, alt ->
            val isPrimary = idx == 0
            val delta = alt.route.totalDurationSeconds - primaryDuration
            val label = if (isPrimary) {
                TimeFormatter.formatDuration(alt.route.totalDurationSeconds)
            } else {
                TimeFormatter.formatAlternativeDelta(alt.route.totalDurationSeconds, primaryDuration)
            }
            alt.copy(
                isPrimary = isPrimary,
                durationDeltaSeconds = delta,
                durationDeltaLabel = label,
                isComparableDuration = isPrimary || alt.route.totalDurationSeconds <= maxComparable
            )
        }
    }

    internal fun buildRouteUrl(
        baseUrl: String,
        origin: GeoPoint,
        destination: GeoPoint,
        maxAlternatives: Int,
        originBearingDegrees: Float? = null,
        bearingToleranceDegrees: Int = 75
    ): String {
        val cleanBase = baseUrl.trimEnd('/')
        val coords = String.format(
            Locale.US,
            "%.6f,%.6f;%.6f,%.6f",
            origin.longitude,
            origin.latitude,
            destination.longitude,
            destination.latitude
        )
        val altParam = if (maxAlternatives > 0) {
            maxAlternatives.coerceAtMost(3).toString()
        } else {
            "false"
        }
        val baseQuery = "$cleanBase/route/v1/driving/$coords?alternatives=$altParam&steps=true&geometries=geojson&overview=full"
        if (originBearingDegrees != null && originBearingDegrees.isFinite()) {
            val normalizedBearing = GeoUtils.normalizeAngleDegrees(originBearingDegrees).roundToInt() % 360
            val clampedTolerance = bearingToleranceDegrees.coerceIn(15, 180)
            return "$baseQuery&bearings=$normalizedBearing,$clampedTolerance;"
        }
        return baseQuery
    }
}
