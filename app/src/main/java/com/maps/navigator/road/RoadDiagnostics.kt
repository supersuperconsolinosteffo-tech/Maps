package com.maps.navigator.road

import com.maps.navigator.location.LocationData
import kotlin.math.roundToLong

enum class OverpassOutcome { CACHE_HIT, OK, HTTP_ERROR, MALFORMED_OR_SERVER_ERROR, SKIPPED_BACKOFF }

/** Receives diagnostic lines. Production installs an Android logger only in debug builds. */
fun interface RoadLogSink {
    fun log(tag: String, message: String)
}

/**
 * Structured diagnostics for the road-intelligence pipeline.
 *
 * Privacy: coordinates are rounded to 4 decimals (about 11 m) and are only written through a sink
 * that the app installs in debug builds. Lines are emitted on outcome change, not on every fix.
 * API keys are never included: request URLs are not logged.
 */
object RoadDiagnostics {
    private const val TAG = "RoadIntel"

    @Volatile
    var sink: RoadLogSink? = null

    fun overpass(kind: OverpassQueryKind, outcome: OverpassOutcome, httpCode: Int? = null, itemCount: Int? = null) {
        sink?.log(TAG, "overpass kind=$kind outcome=$outcome http=${httpCode ?: "-"} items=${itemCount ?: "-"}")
    }

    fun speedLimitDecision(
        location: LocationData,
        resolution: SpeedLimitResolution,
        cachedWays: Int,
        radiusMeters: Double
    ) {
        val s = sink ?: return
        val fix = "fix=${round4(location.latitude)},${round4(location.longitude)} " +
            "accuracyM=${location.accuracyMeters.roundToLong()} radiusM=${radiusMeters.roundToLong()} " +
            "cachedWays=$cachedWays"
        val line = when (resolution) {
            is SpeedLimitResolution.Matched -> {
                val limit = resolution.info.limitKmh?.toString() ?: "none"
                "speedLimit MATCHED $fix wayId=${resolution.wayId} highway=${resolution.highway} " +
                    "name=${resolution.wayName ?: "-"} candidates=${resolution.candidateCount} " +
                    "distanceM=${resolution.distanceMeters.roundToLong()} " +
                    "forward=${resolution.forwardTravel ?: "unknown"} " +
                    "limitKmh=$limit source=${resolution.info.source} " +
                    "reason=${resolution.reason ?: "-"}"
            }
            is SpeedLimitResolution.Rejected -> "speedLimit REJECTED $fix reason=${resolution.reason}"
        }
        s.log(TAG, line)
    }

    private fun round4(value: Double): String = String.format(java.util.Locale.US, "%.4f", value)
}
