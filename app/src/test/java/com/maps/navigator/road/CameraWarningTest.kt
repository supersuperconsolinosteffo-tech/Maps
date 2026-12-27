package com.maps.navigator.road

import com.maps.navigator.core.AppConfig
import com.maps.navigator.navigation.RouteGeometry
import com.maps.navigator.util.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Route runs north along lon 11.3 from lat 44.500 to 44.520 (about 2.2 km). */
private val route = RouteGeometry(listOf(GeoPoint(44.500, 11.300), GeoPoint(44.520, 11.300)))

/** Camera about 200 m ahead of the start on the route. */
private fun camera(id: Long, lat: Double, lon: Double = 11.3000, direction: Float? = null) =
    RoadPoi(id, RoadFeatureKind.SPEED_CAMERA, GeoPoint(lat, lon), null, direction)

private fun evaluator(cfg: AppConfig = AppConfig()) = SpeedCameraWarningEvaluator { cfg }

class SpeedCameraWarningTest {

    @Test
    fun announcesCameraAheadOnceAndNeverRepeats() {
        val ev = evaluator()
        val pois = listOf(camera(1, 44.5018))
        val first = ev.evaluate(route, 0.0, 0, 50.0, pois, nowMs = 0L)
        assertEquals(1L, first?.poiId)
        // Later GPS fixes for the same camera must stay silent.
        assertNull(ev.evaluate(route, 50.0, 0, 50.0, pois, nowMs = 60_000L))
        assertTrue(ev.isAnnounced(1L))
    }

    @Test
    fun cameraOnParallelRoadOutsideLateralToleranceIsIgnored() {
        val ev = evaluator()
        val parallel = camera(2, 44.5018, lon = 11.3005) // about 39 m east
        assertNull(ev.evaluate(route, 0.0, 0, 50.0, listOf(parallel), 0L))
    }

    @Test
    fun cameraBehindTheVehicleIsIgnored() {
        val ev = evaluator()
        val behind = camera(3, 44.4995)
        assertNull(ev.evaluate(route, 500.0, 0, 50.0, listOf(behind), 0L))
    }

    @Test
    fun cameraBeyondSpeedDependentLeadDistanceIsNotAnnouncedYet() {
        val ev = evaluator()
        val far = camera(4, 44.5150) // about 1.6 km ahead; lead at 50 km/h is 347 m, capped at 900 m
        assertNull(ev.evaluate(route, 0.0, 0, 50.0, listOf(far), 0L))
    }

    @Test
    fun directionTagFiltersOppositeCarriageway() {
        val ev = evaluator()
        // Camera faces south (180°) while the vehicle travels north (0°): it watches the other carriageway.
        val opposite = camera(5, 44.5018, direction = 180f)
        assertNull(ev.evaluate(route, 0.0, 0, 50.0, listOf(opposite), 0L))
        val matching = camera(6, 44.5018, direction = 10f)
        assertEquals(6L, ev.evaluate(route, 0.0, 0, 50.0, listOf(matching), 0L)?.poiId)
    }

    @Test
    fun stationaryOrSlowVehicleDoesNotTriggerWarnings() {
        val ev = evaluator()
        assertNull(ev.evaluate(route, 0.0, 0, 2.0, listOf(camera(7, 44.5018)), 0L))
        assertFalse(ev.isAnnounced(7L))
    }

    @Test
    fun minimumIntervalBetweenAnnouncementsIsEnforced() {
        val ev = evaluator()
        assertEquals(10L, ev.evaluate(route, 0.0, 0, 50.0, listOf(camera(10, 44.5018)), 0L)?.poiId)
        // A second camera closely behind the first is held back for the minimum interval.
        assertNull(ev.evaluate(route, 0.0, 0, 50.0, listOf(camera(11, 44.5025)), 5_000L))
        assertEquals(11L, ev.evaluate(route, 0.0, 0, 50.0, listOf(camera(11, 44.5025)), 20_000L)?.poiId)
    }

    @Test
    fun trafficLightsAreNeverWarnedAsCameras() {
        val ev = evaluator()
        val signal = RoadPoi(8, RoadFeatureKind.TRAFFIC_SIGNAL, GeoPoint(44.5018, 11.3), null, null)
        assertNull(ev.evaluate(route, 0.0, 0, 50.0, listOf(signal), 0L))
    }

    @Test
    fun resetReArmsAnnouncedCameras() {
        val ev = evaluator()
        val pois = listOf(camera(12, 44.5018))
        ev.evaluate(route, 0.0, 0, 50.0, pois, 0L)
        ev.reset()
        assertEquals(12L, ev.evaluate(route, 0.0, 0, 50.0, pois, 0L)?.poiId)
    }

    @Test
    fun leadDistanceScalesWithSpeedAndIsClamped() {
        assertEquals(200.0, SpeedCameraWarningEvaluator.leadDistanceMeters(10.0, 25.0), 1e-9)
        assertEquals(900.0, SpeedCameraWarningEvaluator.leadDistanceMeters(200.0, 25.0), 1e-9)
        assertEquals(347.2, SpeedCameraWarningEvaluator.leadDistanceMeters(50.0, 25.0), 0.1)
    }

    @Test
    fun speechNeverClaimsExactDistanceAtShortRange() {
        assertEquals("Attenzione, autovelox fisso in prossimità.", SpeedCameraWarningEvaluator.speechFor(40.0))
        assertEquals("Attenzione, autovelox fisso tra circa 300 metri.", SpeedCameraWarningEvaluator.speechFor(310.0))
    }
}
