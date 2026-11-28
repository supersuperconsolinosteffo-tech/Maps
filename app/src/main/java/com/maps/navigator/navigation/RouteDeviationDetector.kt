package com.maps.navigator.navigation

import com.maps.navigator.core.AppConfig

/**
 * Outcome of evaluating a single GPS position against the active route corridor.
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
        val consecutiveCount: Int
    ) : DeviationDecision()
}

/**
 * Stateful mathematical route-deviation detector.
 *
 * Prevents false rerouting on isolated GPS spikes by requiring:
 * 1. Acceptable horizontal GPS accuracy (`<= 25 m` by default).
 * 2. Minimum point-to-segment polyline distance strictly exceeding `35 m`.
 * 3. At least `3` consecutive confirmed off-route updates.
 * 4. A cooldown window (`~9 s`) between rerouting attempts.
 */
class RouteDeviationDetector(
    private val configProvider: () -> AppConfig = { AppConfig() }
) {
    var consecutiveOffRouteCount: Int = 0
        private set

    private var lastRerouteTriggeredAtMs: Long = Long.MIN_VALUE

    fun evaluate(
        distanceFromRouteMeters: Double,
        accuracyMeters: Float,
        timestampMillis: Long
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

        if (distanceFromRouteMeters <= cfg.deviationThresholdMeters) {
            consecutiveOffRouteCount = 0
            return DeviationDecision.OnRoute
        }

        consecutiveOffRouteCount += 1

        if (consecutiveOffRouteCount < cfg.deviationConsecutiveCount) {
            return DeviationDecision.OffRouteAccumulating(
                consecutiveCount = consecutiveOffRouteCount,
                distanceMeters = distanceFromRouteMeters
            )
        }

        if (lastRerouteTriggeredAtMs != Long.MIN_VALUE) {
            val elapsedSinceLast = timestampMillis - lastRerouteTriggeredAtMs
            if (elapsedSinceLast in 0 until cfg.rerouteCooldownMs) {
                return DeviationDecision.CooldownActive(
                    remainingCooldownMs = cfg.rerouteCooldownMs - elapsedSinceLast,
                    distanceMeters = distanceFromRouteMeters
                )
            }
        }

        lastRerouteTriggeredAtMs = timestampMillis
        return DeviationDecision.TriggerReroute(
            distanceMeters = distanceFromRouteMeters,
            consecutiveCount = consecutiveOffRouteCount
        )
    }

    /**
     * Resets consecutive deviation count once a newly calculated route is installed,
     * while preserving cooldown protection against immediate back-to-back thrashing.
     */
    fun resetAfterReroute(installedAtMillis: Long? = null) {
        consecutiveOffRouteCount = 0
        if (installedAtMillis != null) {
            lastRerouteTriggeredAtMs = installedAtMillis
        }
    }

    fun fullReset() {
        consecutiveOffRouteCount = 0
        lastRerouteTriggeredAtMs = Long.MIN_VALUE
    }
}
