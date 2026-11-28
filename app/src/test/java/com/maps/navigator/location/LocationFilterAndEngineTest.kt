package com.maps.navigator.location

import com.maps.navigator.core.AppConfig
import com.maps.navigator.navigation.NavigationEngine
import com.maps.navigator.navigation.SessionMode
import com.maps.navigator.routing.RawManeuver
import com.maps.navigator.routing.Route
import com.maps.navigator.routing.RouteAlternative
import com.maps.navigator.routing.RouteStep
import com.maps.navigator.search.SearchResult
import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationFilterAndEngineTest {

    @Test
    fun locationFilter_computesSpeedKmhPreservesStationaryBearingAndRejectsSpikes() {
        val filter = LocationFilter(AppConfig())

        val s1 = RawLocationSample(
            latitude = 44.4949,
            longitude = 11.3426,
            accuracyMeters = 6f,
            hasAccuracy = true,
            speedMps = 15f, // 54.0 km/h
            hasSpeed = true,
            bearingDegrees = 88f,
            hasBearing = true,
            timestampMillis = 1_000_000L,
            elapsedRealtimeMillis = 10_000L
        )
        val out1 = filter.process(s1) as LocationFilter.FilterOutcome.Accepted
        assertEquals(54.0, out1.location.rawSpeedKmh, 0.01)
        assertEquals(88f, out1.location.bearingDegrees, 0.01f)

        // Stationary update with random GPS bearing noise -> speed snaps toward 0, bearing preserved at 88°!
        val stationary = s1.copy(
            speedMps = 0f,
            bearingDegrees = 247f,
            timestampMillis = 1_001_000L,
            elapsedRealtimeMillis = 11_000L
        )
        filter.process(stationary)
        val outStopped = filter.process(
            stationary.copy(timestampMillis = 1_002_000L, elapsedRealtimeMillis = 12_000L)
        ) as LocationFilter.FilterOutcome.Accepted
        assertEquals(88f, outStopped.location.bearingDegrees, 0.01f)

        // Single-sample impossible teleportation jump (50 km in 1 second) -> rejected!
        val teleport = stationary.copy(
            latitude = 45.0000,
            longitude = 11.3426,
            timestampMillis = 1_003_000L,
            elapsedRealtimeMillis = 13_000L
        )
        val jumpOut = filter.process(teleport)
        assertTrue(jumpOut is LocationFilter.FilterOutcome.Rejected)
        assertEquals(
            LocationFilter.RejectionReason.ABNORMAL_GPS_JUMP,
            (jumpOut as LocationFilter.FilterOutcome.Rejected).reason
        )
    }

    @Test
    fun navigationEngine_switchesAlternativesImmediatelyAndIgnoresStaleRerouteResponses() {
        val p0 = GeoPoint(44.4900, 11.3400)
        val p1 = GeoPoint(44.5000, 11.3400)
        val baseStep = RouteStep(
            stepIndex = 0, legIndex = 0, distanceMeters = 1100.0, durationSeconds = 90.0,
            name = "Via A", ref = "", destinations = "", rotaryName = "", mode = "driving",
            geometryStartIndex = 0, geometryEndIndex = 1,
            maneuver = RawManeuver("depart", null, p0, 0, 0, null)
        )
        val arriveStep = baseStep.copy(
            stepIndex = 1, distanceMeters = 0.0, durationSeconds = 0.0,
            geometryStartIndex = 1, geometryEndIndex = 1,
            maneuver = RawManeuver("arrive", null, p1, 0, 0, null)
        )
        val r0 = Route("r0", listOf(p0, p1), listOf(baseStep, arriveStep), 1100.0, 90.0, "Via A", GeoBounds.fromPoints(listOf(p0, p1))!!)
        val r1 = r0.copy(id = "r1", totalDurationSeconds = 210.0, summary = "Via B")

        val alt0 = RouteAlternative(r0, true, 0.0, "2 min", true, p0)
        val alt1 = RouteAlternative(r1, false, 120.0, "+2 min", true, p1)
        val dest = SearchResult("d1", "Piazza Maggiore", "Bologna", "Bologna", null, null, null, "Italia", "Luogo", p1.latitude, p1.longitude)

        val engine = NavigationEngine()
        engine.setRoutePreview(dest, listOf(alt0, alt1), p0)
        assertEquals(SessionMode.ROUTE_PREVIEW, engine.state.value.mode)
        assertEquals("r0", engine.state.value.activeRoute?.id)

        // Immediate alternative selection without network call
        assertTrue(engine.selectRouteAlternative(1))
        assertEquals("r1", engine.state.value.activeRoute?.id)
        assertTrue(engine.state.value.routes[1].isPrimary)

        engine.startNavigation()
        assertEquals(SessionMode.NAVIGATING, engine.state.value.mode)

        // Stale reroute sequence ID must be rejected
        assertFalse(engine.onRerouteSucceeded(sequenceId = 999L, newAlternatives = listOf(alt0), latestLocation = null))
        assertEquals("r1", engine.state.value.activeRoute?.id)
    }
}
