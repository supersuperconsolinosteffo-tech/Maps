package com.maps.navigator.navigation

import com.maps.navigator.core.AppConfig
import kotlin.math.min

enum class DeviationReason {
    OFF_ROUTE_DISTANCE,
    OPPOSITE_DIRECTION
}

/**
 * Outcome of evaluating a single GPS position and heading against the active route corridor.
 */
sealed class DeviationDecision {
    data object OnRoute : DeviationDecision()
    data object IgnoredLowAccuracy : DeviationDecision()
    data class OffRouteAccumulating(
        val consecutiveCount: Int,
        val distanceMeters: Double
    ) : DeviationDecision()
    data class CooldownActive(
        val remainingCooldownMs: Long,
        val distanceMeters: Double
    ) : DeviationDecision()
    data class TriggerReroute(
        val distanceMeters: Double,
        val consecutiveCount: Int,
        val reason: DeviationReason = DeviationReason.OFF_ROUTE_DISTANCE
    ) : DeviationDecision()
}

/**
 * Stateful mathematical and heading-aware route-deviation detector.
 *
 * Prevents false rerouting on temporary GPS drift while detecting both lateral road
 * departures and sustained opposite-direction travel:
 * 1. Rejects inaccurate fixes (`accuracyMeters > deviationMaxAccuracyMeters`).
 * 2. Scales lateral corridor tolerance dynamically for moderate GPS noise and stationary drift.
 * 3. Uses vehicle heading ONLY when moving fast enough (`>= minReliableHeadingSpeedKmh`)
 *    with a reliable bearing.
 * 4. Requires multiple consecutive confirmed samples plus cooldown hysteresis, with
 *    accelerated adaptation when the driver makes a decisive subsequent road change.
 */
class RouteDeviationDetector(
    private val configProvider: () -> AppConfig = { AppConfig() }
) {
    var consecutiveOffRouteCount: Int = 0
        private set

    var consecutiveWrongWayCount: Int = 0
        private set

    private var lastRerouteTriggeredAtMs: Long = Long.MIN_VALUE
    private var rerouteInstalledSinceLastTrigger: Boolean = false

    fun evaluate(
        distanceFromRouteMeters: Double,
        accuracyMeters: Float,
        timestampMillis: Long,
        speedKmh: Double? = null,
        hasReliableBearing: Boolean = false,
        routeHeadingDiscrepancyDegrees: Float? = null,
        isUpcomingManeuverUTurn: Boolean = false
    ): DeviationDecision {
        val cfg = configProvider()

        if (!accuracyMeters.isFinite() || accuracyMeters <= 0f ||
            accuracyMeters > cfg.deviationMaxAccuracyMeters
        ) {
            return DeviationDecision.IgnoredLowAccuracy
        }

        if (!distanceFromRouteMeters.isFinite()) {
            return DeviationDecision.IgnoredLowAccuracy
        }

        val isStationaryOrCreeping = speedKmh != null && speedKmh < cfg.minReliableHeadingSpeedKmh
        val accuracyAllowance = if (accuracyMeters > 14f) {
            (accuracyMeters - 14f) * 0.65
        } else {
            0.0
        }
        val baseCorridorMeters = cfg.deviationThresholdMeters + accuracyAllowance
        val effectiveCorridorMeters = if (isStationaryOrCreeping) {
            baseCorridorMeters * 1.35
        } else {
            baseCorridorMeters
        }

        // 1. Lateral spatial off-route check
        if (distanceFromRouteMeters > effectiveCorridorMeters) {
            consecutiveWrongWayCount = 0
            consecutiveOffRouteCount += 1

            val requiredCount = if (isStationaryOrCreeping) {
                cfg.deviationConsecutiveCount + 1
            } else {
                cfg.deviationConsecutiveCount
            }

            if (consecutiveOffRouteCount < requiredCount) {
                return DeviationDecision.OffRouteAccumulating(
                    consecutiveCount = consecutiveOffRouteCount,
                    distanceMeters = distanceFromRouteMeters
                )
            }

            // Allow snappier adaptation if the user already received a new route and immediately
            // turned onto another distinct street (> 2.6x threshold away from the new route).
            val effectiveCooldownMs = if (
                rerouteInstalledSinceLastTrigger &&
                distanceFromRouteMeters >= cfg.deviationThresholdMeters * 2.6
            ) {
                min(cfg.rerouteCooldownMs, MAJOR_ROAD_CHANGE_COOLDOWN_MS)
            } else {
                cfg.rerouteCooldownMs
            }

            val cooldownBlock = checkCooldown(timestampMillis, effectiveCooldownMs, distanceFromRouteMeters)
            if (cooldownBlock != null) return cooldownBlock

            lastRerouteTriggeredAtMs = timestampMillis
            rerouteInstalledSinceLastTrigger = false
            return DeviationDecision.TriggerReroute(
                distanceMeters = distanceFromRouteMeters,
                consecutiveCount = consecutiveOffRouteCount,
                reason = DeviationReason.OFF_ROUTE_DISTANCE
            )
        }

        // Inside spatial corridor -> reset lateral off-route counter
        consecutiveOffRouteCount = 0

        // 2. Sustained opposite-direction travel check along the active road
        // Never rely on heading when stationary/creeping or when an immediate U-turn is already active.
        val isMovingReliably = hasReliableBearing && !isStationaryOrCreeping
        if (isMovingReliably &&
            !isUpcomingManeuverUTurn &&
            routeHeadingDiscrepancyDegrees != null &&
            routeHeadingDiscrepancyDegrees.isFinite() &&
            routeHeadingDiscrepancyDegrees >= cfg.wrongWayAngleThresholdDegrees
        ) {
            consecutiveWrongWayCount += 1
            if (consecutiveWrongWayCount < cfg.wrongWayConsecutiveCount) {
                return DeviationDecision.OffRouteAccumulating(
                    consecutiveCount = consecutiveWrongWayCount,
                    distanceMeters = distanceFromRouteMeters
                )
            }

            val cooldownBlock = checkCooldown(timestampMillis, cfg.rerouteCooldownMs, distanceFromRouteMeters)
            if (cooldownBlock != null) return cooldownBlock

            lastRerouteTriggeredAtMs = timestampMillis
            rerouteInstalledSinceLastTrigger = false
            return DeviationDecision.TriggerReroute(
                distanceMeters = distanceFromRouteMeters,
                consecutiveCount = consecutiveWrongWayCount,
                reason = DeviationReason.OPPOSITE_DIRECTION
            )
        }

        consecutiveWrongWayCount = 0
        return DeviationDecision.OnRoute
    }

    private fun checkCooldown(
        timestampMillis: Long,
        cooldownWindowMs: Long,
        distanceMeters: Double
    ): DeviationDecision.CooldownActive? {
        if (lastRerouteTriggeredAtMs != Long.MIN_VALUE) {
            val elapsedSinceLast = timestampMillis - lastRerouteTriggeredAtMs
            if (elapsedSinceLast in 0 until cooldownWindowMs) {
                return DeviationDecision.CooldownActive(
                    remainingCooldownMs = cooldownWindowMs - elapsedSinceLast,
                    distanceMeters = distanceMeters
                )
            }
        }
        return null
    }

    /**
     * Resets accumulated deviation counters once a newly calculated route is installed,
     * while preserving cooldown protection against immediate back-to-back thrashing.
     */
    fun resetAfterReroute(installedAtMillis: Long? = null) {
        consecutiveOffRouteCount = 0
        consecutiveWrongWayCount = 0
        rerouteInstalledSinceLastTrigger = true
        if (installedAtMillis != null) {
            lastRerouteTriggeredAtMs = installedAtMillis
        }
    }

    fun fullReset() {
        consecutiveOffRouteCount = 0
        consecutiveWrongWayCount = 0
        lastRerouteTriggeredAtMs = Long.MIN_VALUE
        rerouteInstalledSinceLastTrigger = false
    }

    companion object {
        private const val MAJOR_ROAD_CHANGE_COOLDOWN_MS = 3_500L
    }
}
