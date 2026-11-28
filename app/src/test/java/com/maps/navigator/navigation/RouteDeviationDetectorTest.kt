package com.maps.navigator.navigation

import com.maps.navigator.core.AppConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RouteDeviationDetectorTest {

    private lateinit var config: AppConfig
    private lateinit var detector: RouteDeviationDetector

    @Before
    fun setUp() {
        config = AppConfig(
            deviationThresholdMeters = 35.0,
            deviationMaxAccuracyMeters = 25.0f,
            deviationConsecutiveCount = 3,
            rerouteCooldownMs = 9_000L
        )
        detector = RouteDeviationDetector { config }
    }

    @Test
    fun vehicleOnRouteAndSlightlyOffRoute_doesNotTriggerReroute() {
        assertEquals(DeviationDecision.OnRoute, detector.evaluate(4.0, 8f, 1_000L))
        assertEquals(DeviationDecision.OnRoute, detector.evaluate(28.5, 10f, 2_000L))
        assertEquals(DeviationDecision.OnRoute, detector.evaluate(35.0, 12f, 3_000L))
        assertEquals(0, detector.consecutiveOffRouteCount)
    }

    @Test
    fun inaccurateGpsPosition_isIgnoredEvenWhenDistanceExceedsThreshold() {
        val d1 = detector.evaluate(distanceFromRouteMeters = 80.0, accuracyMeters = 40f, timestampMillis = 1_000L)
        val d2 = detector.evaluate(distanceFromRouteMeters = 90.0, accuracyMeters = 30f, timestampMillis = 2_000L)
        val d3 = detector.evaluate(distanceFromRouteMeters = 95.0, accuracyMeters = 50f, timestampMillis = 3_000L)

        assertEquals(DeviationDecision.IgnoredLowAccuracy, d1)
        assertEquals(DeviationDecision.IgnoredLowAccuracy, d2)
        assertEquals(DeviationDecision.IgnoredLowAccuracy, d3)
        assertEquals(0, detector.consecutiveOffRouteCount)
    }

    @Test
    fun threeConsecutiveDeviations_triggersRerouteAndEnforcesCooldown() {
        val step1 = detector.evaluate(42.0, 10f, 1_000L)
        assertTrue(step1 is DeviationDecision.OffRouteAccumulating)
        assertEquals(1, detector.consecutiveOffRouteCount)

        val step2 = detector.evaluate(48.0, 10f, 2_000L)
        assertTrue(step2 is DeviationDecision.OffRouteAccumulating)
        assertEquals(2, detector.consecutiveOffRouteCount)

        val step3 = detector.evaluate(55.0, 10f, 3_000L)
        assertTrue("Expected TriggerReroute on 3rd consecutive deviation", step3 is DeviationDecision.TriggerReroute)

        // Still within 9000 ms cooldown -> must NOT re-trigger immediately
        val duringCooldown = detector.evaluate(60.0, 10f, 7_000L)
        assertTrue("Expected CooldownActive, got $duringCooldown", duringCooldown is DeviationDecision.CooldownActive)

        // Once 9000 ms cooldown expires -> allowed to trigger retry
        val afterCooldown = detector.evaluate(65.0, 10f, 12_500L)
        assertTrue("Expected TriggerReroute after cooldown", afterCooldown is DeviationDecision.TriggerReroute)
    }

    @Test
    fun resetAfterRerouting_clearsAccumulatedCounterAndPreservesCooldown() {
        detector.evaluate(50.0, 8f, 1_000L)
        detector.evaluate(52.0, 8f, 2_000L)
        val triggered = detector.evaluate(55.0, 8f, 3_000L)
        assertTrue(triggered is DeviationDecision.TriggerReroute)

        detector.resetAfterReroute(installedAtMillis = 4_000L)
        assertEquals(0, detector.consecutiveOffRouteCount)

        // Single spike on new route does not trigger immediately
        val firstSpike = detector.evaluate(45.0, 8f, 5_000L)
        assertTrue(firstSpike is DeviationDecision.OffRouteAccumulating)
        assertEquals(1, detector.consecutiveOffRouteCount)

        // Returning to route clears counter back to 0
        assertEquals(DeviationDecision.OnRoute, detector.evaluate(6.0, 8f, 6_000L))
        assertEquals(0, detector.consecutiveOffRouteCount)
    }
}
