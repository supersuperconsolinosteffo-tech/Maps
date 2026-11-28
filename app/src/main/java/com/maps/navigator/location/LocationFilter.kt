package com.maps.navigator.location

import com.maps.navigator.core.AppConfig
import com.maps.navigator.util.GeoUtils

/**
 * Validates incoming GPS fixes, rejects stale or physically implausible multipath spikes,
 * smooths speed in km/h with a low-latency exponential moving average, and stabilizes
 * vehicle heading across stationary periods and 359°/1° wraparound boundaries.
 */
class LocationFilter(
    private val config: AppConfig = AppConfig()
) {
    sealed class FilterOutcome {
        data class Accepted(val location: LocationData) : FilterOutcome()
        data class Rejected(val reason: RejectionReason) : FilterOutcome()
    }

    enum class RejectionReason {
        INVALID_COORDINATES,
        MISSING_OR_EXTREME_ACCURACY,
        STALE_FIX,
        ABNORMAL_GPS_JUMP
    }

    private var lastAccepted: LocationData? = null
    private var pendingJumpCandidate: RawLocationSample? = null

    fun reset() {
        lastAccepted = null
        pendingJumpCandidate = null
    }

    fun process(
        sample: RawLocationSample,
        nowElapsedRealtimeMillis: Long = sample.elapsedRealtimeMillis
    ): FilterOutcome {
        if (!GeoUtils.isValidCoordinate(sample.latitude, sample.longitude)) {
            return FilterOutcome.Rejected(RejectionReason.INVALID_COORDINATES)
        }

        if (!sample.hasAccuracy || !sample.accuracyMeters.isFinite() ||
            sample.accuracyMeters <= 0f || sample.accuracyMeters > MAX_ACCEPTABLE_ACCURACY_METERS
        ) {
            return FilterOutcome.Rejected(RejectionReason.MISSING_OR_EXTREME_ACCURACY)
        }

        val fixAgeMs = nowElapsedRealtimeMillis - sample.elapsedRealtimeMillis
        if (fixAgeMs > config.gpsMaxFixAgeMs) {
            return FilterOutcome.Rejected(RejectionReason.STALE_FIX)
        }

        val previous = lastAccepted
        if (previous != null && sample.elapsedRealtimeMillis < previous.elapsedRealtimeMillis) {
            return FilterOutcome.Rejected(RejectionReason.STALE_FIX)
        }

        // Abnormal GPS jump check with tunnel-exit recovery:
        // Rejects single-fix teleportation spikes while allowing recovery if consecutive
        // fixes consistently confirm the new position (e.g., emerging from a tunnel).
        if (previous != null) {
            val dtSeconds = (sample.elapsedRealtimeMillis - previous.elapsedRealtimeMillis) / 1000.0
            if (dtSeconds in 0.05..15.0) {
                val distMeters = GeoUtils.haversineDistanceMeters(
                    previous.latitude,
                    previous.longitude,
                    sample.latitude,
                    sample.longitude
                )
                val accuracyAllowance = (previous.accuracyMeters + sample.accuracyMeters).toDouble()
                val effectiveDistance = (distMeters - accuracyAllowance).coerceAtLeast(0.0)
                val impliedSpeedMps = effectiveDistance / dtSeconds

                if (impliedSpeedMps > config.gpsMaxPlausibleSpeedMps) {
                    val candidate = pendingJumpCandidate
                    if (candidate == null) {
                        pendingJumpCandidate = sample
                        return FilterOutcome.Rejected(RejectionReason.ABNORMAL_GPS_JUMP)
                    } else {
                        val candidateDist = GeoUtils.haversineDistanceMeters(
                            candidate.latitude,
                            candidate.longitude,
                            sample.latitude,
                            sample.longitude
                        )
                        val candidateDt = ((sample.elapsedRealtimeMillis - candidate.elapsedRealtimeMillis) / 1000.0)
                            .coerceAtLeast(0.5)
                        if (candidateDist / candidateDt > config.gpsMaxPlausibleSpeedMps) {
                            pendingJumpCandidate = sample
                            return FilterOutcome.Rejected(RejectionReason.ABNORMAL_GPS_JUMP)
                        }
                        // Two consecutive fixes agree on the new location -> accept recovery
                        pendingJumpCandidate = null
                    }
                } else {
                    pendingJumpCandidate = null
                }
            }
        }

        val rawSpeedMps = resolveSpeedMps(sample, previous)
        val rawSpeedKmh = (rawSpeedMps * 3.6).coerceAtLeast(0.0)
        val smoothedSpeedKmh = smoothSpeedKmh(rawSpeedKmh, previous?.smoothedSpeedKmh)

        val (bearingDeg, reliableBearing) = resolveBearing(
            sample = sample,
            rawSpeedKmh = rawSpeedKmh,
            smoothedSpeedKmh = smoothedSpeedKmh,
            previous = previous
        )

        val suitableForDeviation = sample.accuracyMeters <= config.deviationMaxAccuracyMeters

        val accepted = LocationData(
            latitude = sample.latitude,
            longitude = sample.longitude,
            accuracyMeters = sample.accuracyMeters,
            rawSpeedKmh = rawSpeedKmh,
            smoothedSpeedKmh = smoothedSpeedKmh,
            bearingDegrees = bearingDeg,
            hasReliableBearing = reliableBearing,
            altitudeMeters = sample.altitudeMeters,
            timestampMillis = sample.timestampMillis,
            elapsedRealtimeMillis = sample.elapsedRealtimeMillis,
            provider = sample.provider,
            isSuitableForDeviationCheck = suitableForDeviation
        )
        lastAccepted = accepted
        return FilterOutcome.Accepted(accepted)
    }

    private fun resolveSpeedMps(sample: RawLocationSample, previous: LocationData?): Double {
        if (sample.hasSpeed && sample.speedMps.isFinite() && sample.speedMps >= 0f) {
            return sample.speedMps.toDouble()
        }
        if (previous != null && sample.accuracyMeters <= 20f && previous.accuracyMeters <= 20f) {
            val dtSec = (sample.elapsedRealtimeMillis - previous.elapsedRealtimeMillis) / 1000.0
            if (dtSec in 0.5..5.0) {
                val dist = GeoUtils.haversineDistanceMeters(
                    previous.latitude,
                    previous.longitude,
                    sample.latitude,
                    sample.longitude
                )
                // Ignore stationary GPS drift smaller than combined accuracy radius
                if (dist < (sample.accuracyMeters * 0.6)) {
                    return 0.0
                }
                return (dist / dtSec).coerceAtMost(config.gpsMaxPlausibleSpeedMps)
            }
        }
        return 0.0
    }

    private fun smoothSpeedKmh(rawSpeedKmh: Double, previousSmoothedKmh: Double?): Double {
        if (rawSpeedKmh < config.speedometerSnapZeroKmh) {
            if (previousSmoothedKmh == null || previousSmoothedKmh < 3.0) {
                return 0.0
            }
        }
        if (previousSmoothedKmh == null) {
            return if (rawSpeedKmh < config.speedometerSnapZeroKmh) 0.0 else rawSpeedKmh
        }
        // Fast-response EMA: low latency (alpha = 0.55 decelerating, 0.48 accelerating)
        val alpha = if (rawSpeedKmh < previousSmoothedKmh) 0.55 else 0.48
        val blended = previousSmoothedKmh + alpha * (rawSpeedKmh - previousSmoothedKmh)
        return if (blended < config.speedometerSnapZeroKmh) 0.0 else blended
    }

    private fun resolveBearing(
        sample: RawLocationSample,
        rawSpeedKmh: Double,
        smoothedSpeedKmh: Double,
        previous: LocationData?
    ): Pair<Float, Boolean> {
        // GNSS Doppler bearing becomes unreliable immediately when instantaneous speed drops low,
        // even while EMA-smoothed speedometer value is still decaying after braking.
        val isMoving = rawSpeedKmh >= config.stationaryBearingFreezeKmh &&
            smoothedSpeedKmh >= config.stationaryBearingFreezeKmh

        if (isMoving && sample.hasBearing && sample.bearingDegrees.isFinite()) {
            val target = GeoUtils.normalizeAngleDegrees(sample.bearingDegrees)
            val interpolated = if (previous != null && previous.hasReliableBearing) {
                GeoUtils.interpolateBearingDegrees(previous.bearingDegrees, target, 0.65f)
            } else {
                target
            }
            return interpolated to true
        }

        // Derive heading from displacement if moving and provider omitted bearing
        if (isMoving && previous != null) {
            val movedMeters = GeoUtils.haversineDistanceMeters(
                previous.latitude,
                previous.longitude,
                sample.latitude,
                sample.longitude
            )
            if (movedMeters >= 4.0) {
                val derived = GeoUtils.initialBearingDegrees(
                    previous.latitude,
                    previous.longitude,
                    sample.latitude,
                    sample.longitude
                )
                val interpolated = if (previous.hasReliableBearing) {
                    GeoUtils.interpolateBearingDegrees(previous.bearingDegrees, derived, 0.55f)
                } else {
                    derived
                }
                return interpolated to true
            }
        }

        // Stationary or slow movement: preserve previous heading to prevent random camera spins
        if (previous != null) {
            return previous.bearingDegrees to previous.hasReliableBearing
        }

        return 0f to false
    }

    companion object {
        private const val MAX_ACCEPTABLE_ACCURACY_METERS = 250f
    }
}
