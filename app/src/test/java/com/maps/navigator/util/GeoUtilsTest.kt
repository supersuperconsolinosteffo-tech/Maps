package com.maps.navigator.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoUtilsTest {

    @Test
    fun haversineDistance_knownItalianLandmarks_isAccurate() {
        // Colosseum (41.8902, 12.4922) to Piazza Venezia (41.8956, 12.4823) ~ 1020 m
        val dist = GeoUtils.haversineDistanceMeters(41.8902, 12.4922, 41.8956, 12.4823)
        assertTrue("Expected ~1015m, got $dist", dist in 990.0..1050.0)
    }

    @Test
    fun haversineDistance_identicalCoordinates_returnsZero() {
        val d = GeoUtils.haversineDistanceMeters(44.4949, 11.3426, 44.4949, 11.3426)
        assertEquals(0.0, d, 1e-6)
    }

    @Test
    fun pointDirectlyOnSegment_returnsNearZeroDistanceAndMidpointParameter() {
        val segA = GeoPoint(44.5000, 11.3400)
        val segB = GeoPoint(44.5000, 11.3500)
        val mid = GeoPoint(44.5000, 11.3450)

        val projection = GeoUtils.projectPointToSegment(mid, segA, segB)
        assertNotNull(projection)
        assertEquals(0.0, projection!!.distanceMeters, 0.25)
        assertEquals(0.5, projection.parameterT, 0.01)
    }

    @Test
    fun pointFarFromSegment_orthogonalAndClampedEndpoints_calculatesMinimumSegmentDistance() {
        // East-west segment at lat 44.5000 (~794 m long)
        val segA = GeoPoint(44.5000, 11.3400)
        val segB = GeoPoint(44.5000, 11.3500)

        // ~111.2 m due north of midpoint (0.001 deg latitude)
        val northOfMid = GeoPoint(44.5010, 11.3450)
        val orthoProj = GeoUtils.projectPointToSegment(northOfMid, segA, segB)!!
        assertTrue("Expected ~111m orthogonal distance, got ${orthoProj.distanceMeters}",
            orthoProj.distanceMeters in 108.0..114.0)
        assertEquals(0.5, orthoProj.parameterT, 0.02)

        // Point west of A -> parameterT must clamp to 0.0 and measure distance to A
        val westOfA = GeoPoint(44.5000, 11.3380)
        val clampedStart = GeoUtils.projectPointToSegment(westOfA, segA, segB)!!
        assertEquals(0.0, clampedStart.parameterT, 1e-6)
        assertEquals(
            GeoUtils.haversineDistanceMeters(westOfA, segA),
            clampedStart.distanceMeters,
            0.5
        )

        // Point east of B -> parameterT must clamp to 1.0 and measure distance to B
        val eastOfB = GeoPoint(44.5000, 11.3530)
        val clampedEnd = GeoUtils.projectPointToSegment(eastOfB, segA, segB)!!
        assertEquals(1.0, clampedEnd.parameterT, 1e-6)
        assertEquals(
            GeoUtils.haversineDistanceMeters(eastOfB, segB),
            clampedEnd.distanceMeters,
            0.5
        )
    }

    @Test
    fun degenerateAndVeryShortSegments_handledSafely() {
        val samePoint = GeoPoint(44.4949, 11.3426)
        val query = GeoPoint(44.4959, 11.3426)

        val degenerate = GeoUtils.projectPointToSegment(query, samePoint, samePoint)
        assertNotNull(degenerate)
        assertEquals(0.0, degenerate!!.parameterT, 1e-6)
        assertEquals(
            GeoUtils.haversineDistanceMeters(query, samePoint),
            degenerate.distanceMeters,
            0.2
        )

        // All three identical
        assertEquals(0.0, GeoUtils.distancePointToSegment(samePoint, samePoint, samePoint), 1e-6)

        // Very short segment (~0.5 meters)
        val tinyB = GeoPoint(44.4949045, 11.3426)
        val shortProj = GeoUtils.projectPointToSegment(query, samePoint, tinyB)
        assertNotNull(shortProj)
        assertTrue(shortProj!!.distanceMeters.isFinite())
        assertEquals(1.0, shortProj.parameterT, 1e-4)
    }

    @Test
    fun invalidCoordinates_rejectedGracefully() {
        val valid = GeoPoint(44.5, 11.3)
        val nanPt = GeoPoint(Double.NaN, 11.3)
        val outOfRange = GeoPoint(95.0, 200.0)

        assertFalse(nanPt.isValid)
        assertFalse(outOfRange.isValid)
        assertNull(GeoUtils.projectPointToSegment(nanPt, valid, valid))
        assertTrue(GeoUtils.distancePointToSegment(outOfRange, valid, valid).isNaN())
    }

    @Test
    fun bearingInterpolation_handlesWraparoundBetween359And1Degrees() {
        val delta = GeoUtils.shortestAngleDeltaDegrees(359f, 1f)
        assertEquals(2f, delta, 0.001f)

        val midBearing = GeoUtils.interpolateBearingDegrees(359f, 1f, 0.5f)
        assertEquals(0f, midBearing, 0.01f)

        val reverseMid = GeoUtils.interpolateBearingDegrees(2f, 358f, 0.5f)
        assertEquals(0f, reverseMid, 0.01f)
    }
}
