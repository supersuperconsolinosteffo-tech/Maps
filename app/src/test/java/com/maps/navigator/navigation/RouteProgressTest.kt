package com.maps.navigator.navigation

import com.maps.navigator.core.AppConfig
import com.maps.navigator.routing.RawManeuver
import com.maps.navigator.routing.Route
import com.maps.navigator.routing.RouteStep
import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.GeoUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteProgressTest {

    /**
     * Builds an L-shaped urban route with a closely spaced Z-turn:
     * - Vertex 0 -> 1: Northbound along Via Mazzini (~445 m)
     * - Vertex 1 -> 2: Eastbound turn onto Via Roma (~120 m, closely spaced!)
     * - Vertex 2 -> 3: Northbound turn onto Viale Europa (~445 m)
     * - Vertex 3: Arrive
     */
    private fun createUrbanRoute(): Route {
        val p0 = GeoPoint(44.4900, 11.3400)
        val p1 = GeoPoint(44.4940, 11.3400) // ~444.8 m north
        val p2 = GeoPoint(44.4940, 11.3415) // ~119.1 m east
        val p3 = GeoPoint(44.4980, 11.3415) // ~444.8 m north

        val pts = listOf(p0, p1, p2, p3)
        val d01 = GeoUtils.haversineDistanceMeters(p0, p1)
        val d12 = GeoUtils.haversineDistanceMeters(p1, p2)
        val d23 = GeoUtils.haversineDistanceMeters(p2, p3)
        val totalDist = d01 + d12 + d23

        val steps = listOf(
            RouteStep(
                stepIndex = 0,
                legIndex = 0,
                distanceMeters = d01,
                durationSeconds = 45.0,
                name = "Via Mazzini",
                ref = "",
                destinations = "",
                rotaryName = "",
                mode = "driving",
                geometryStartIndex = 0,
                geometryEndIndex = 1,
                maneuver = RawManeuver("depart", null, p0, 0, 0, null)
            ),
            RouteStep(
                stepIndex = 1,
                legIndex = 0,
                distanceMeters = d12,
                durationSeconds = 15.0,
                name = "Via Roma",
                ref = "",
                destinations = "",
                rotaryName = "",
                mode = "driving",
                geometryStartIndex = 1,
                geometryEndIndex = 2,
                maneuver = RawManeuver("turn", "right", p1, 0, 90, null)
            ),
            RouteStep(
                stepIndex = 2,
                legIndex = 0,
                distanceMeters = d23,
                durationSeconds = 40.0,
                name = "Viale Europa",
                ref = "",
                destinations = "",
                rotaryName = "",
                mode = "driving",
                geometryStartIndex = 2,
                geometryEndIndex = 3,
                maneuver = RawManeuver("turn", "left", p2, 90, 0, null)
            ),
            RouteStep(
                stepIndex = 3,
                legIndex = 0,
                distanceMeters = 0.0,
                durationSeconds = 0.0,
                name = "Viale Europa",
                ref = "",
                destinations = "",
                rotaryName = "",
                mode = "driving",
                geometryStartIndex = 3,
                geometryEndIndex = 3,
                maneuver = RawManeuver("arrive", null, p3, 0, 0, null)
            )
        )

        return Route(
            id = "urban_1",
            geometry = pts,
            steps = steps,
            totalDistanceMeters = totalDist,
            totalDurationSeconds = 100.0,
            summary = "Via Mazzini, Viale Europa",
            bounds = GeoBounds.fromPoints(pts)!!
        )
    }

    @Test
    fun normalProgress_decreasesRemainingDistanceAndAnticipatesCloselySpacedManeuver() {
        val route = createUrbanRoute()
        val tracker = RouteProgressTracker(
            route = route,
            config = AppConfig(secondaryManeuverMaxStepMeters = 200.0, secondaryManeuverApproachWindowMeters = 350.0)
        )

        // Start near p0: upcoming maneuver is Step 1 (Turn right onto Via Roma) ~445 m away
        val snapStart = tracker.update(GeoPoint(44.4901, 11.3400), bearingDegrees = 0f)
        assertEquals(ManeuverType.TURN_RIGHT, snapStart.upcomingInstruction.type)
        assertEquals("Via Roma", snapStart.upcomingInstruction.streetName)
        // Farther than 350m window -> secondary banner still hidden
        assertNull(snapStart.secondaryInstruction)

        // Approach p1 (~200 m before turn onto Via Roma): secondary maneuver (Turn left onto Viale Europa, 119m later) MUST appear!
        val snapApproach = tracker.update(GeoPoint(44.4922, 11.3400), bearingDegrees = 0f)
        assertTrue(snapApproach.remainingDistanceMeters < snapStart.remainingDistanceMeters)
        assertEquals(ManeuverType.TURN_RIGHT, snapApproach.upcomingInstruction.type)
        assertNotNull("Expected secondary micro-turn banner", snapApproach.secondaryInstruction)
        assertEquals(ManeuverType.TURN_LEFT, snapApproach.secondaryInstruction!!.type)

        // Turn onto Via Roma (midway between p1 and p2): active step advances to 1, upcoming maneuver becomes Step 2 (Turn left onto Viale Europa)
        val snapOnViaRoma = tracker.update(GeoPoint(44.4940, 11.3408), bearingDegrees = 90f)
        assertEquals(1, snapOnViaRoma.currentStepIndex)
        assertEquals(ManeuverType.TURN_LEFT, snapOnViaRoma.upcomingInstruction.type)
        assertEquals("Viale Europa", snapOnViaRoma.upcomingInstruction.streetName)
        assertFalse(snapOnViaRoma.hasArrived)

        // Reach destination p3 -> hasArrived = true
        val snapArrive = tracker.update(GeoPoint(44.4980, 11.3415), bearingDegrees = 0f)
        assertTrue(snapArrive.hasArrived)
        assertEquals(0.0, snapArrive.remainingDistanceMeters, 0.1)
    }

    @Test
    fun noisyGpsLocation_neverRegressesToAlreadyCompletedManeuver() {
        val route = createUrbanRoute()
        val tracker = RouteProgressTracker(route)

        // Advance onto Step 1 (Via Roma)
        val onViaRoma = tracker.update(GeoPoint(44.4940, 11.3409), bearingDegrees = 90f)
        assertEquals(1, onViaRoma.currentStepIndex)
        assertEquals(ManeuverType.TURN_LEFT, onViaRoma.upcomingInstruction.type)
        val remAtViaRoma = onViaRoma.remainingDistanceMeters

        // Simulate noisy GPS fix jumping backwards onto already-completed Step 0 (Via Mazzini)
        val noisyBackward = tracker.update(GeoPoint(44.4934, 11.34001), bearingDegrees = 90f)
        assertEquals("Progress must not regress to step 0", 1, noisyBackward.currentStepIndex)
        assertEquals(ManeuverType.TURN_LEFT, noisyBackward.upcomingInstruction.type)
        assertEquals(
            "Remaining distance must remain monotonic under backward jitter",
            remAtViaRoma,
            noisyBackward.remainingDistanceMeters,
            0.01
        )
    }
}
