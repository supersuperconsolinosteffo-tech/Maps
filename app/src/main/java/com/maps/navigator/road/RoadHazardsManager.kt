package com.maps.navigator.road

import com.maps.navigator.core.AppConfig
import com.maps.navigator.navigation.RouteGeometry
import com.maps.navigator.util.GeoUtils
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A speed camera the vehicle is about to pass on its active route. */
data class CameraWarning(val poiId: Long, val distanceMeters: Double)

/**
 * Detects mapped fixed speed cameras ahead on the active route.
 *
 * A camera qualifies only when it lies close to the route polyline (so cameras on parallel
 * streets are ignored), ahead of the vehicle, within a speed-dependent lead distance, and
 * facing the vehicle's direction when the camera carries a `direction` tag. Each camera is
 * announced once per pass; a camera is re-armed only after the vehicle has clearly passed it.
 */
class SpeedCameraWarningEvaluator(
    private val configProvider: () -> AppConfig
) {
    private val announced = HashSet<Long>()
    private var lastAnnouncedAtMs = -1L

    fun reset() {
        announced.clear()
        lastAnnouncedAtMs = -1L
    }

    fun isAnnounced(poiId: Long): Boolean = poiId in announced

    /**
     * Returns the nearest eligible camera or `null`. A returned warning is recorded as
     * announced, so repeated GPS fixes never re-trigger the same camera.
     */
    fun evaluate(
        geometry: RouteGeometry,
        progressAlongMeters: Double,
        segmentHint: Int,
        speedKmh: Double,
        pois: List<RoadPoi>,
        nowMs: Long
    ): CameraWarning? {
        val cfg = configProvider()
        val leadMeters = leadDistanceMeters(speedKmh, cfg.cameraWarningLeadSeconds)
        var best: CameraWarning? = null

        for (poi in pois) {
            if (poi.kind != RoadFeatureKind.SPEED_CAMERA) continue
            val snap = geometry.snap(poi.point, segmentHint, null) ?: continue
            if (snap.distanceFromRouteMeters > cfg.cameraWarningLateralToleranceMeters) continue

            val ahead = snap.distanceAlongRouteMeters - progressAlongMeters
            if (ahead < -PASSED_MARGIN_METERS) {
                announced.remove(poi.id)
                continue
            }
            if (poi.id in announced) continue
            if (!facesTravelDirection(poi.directionDegrees, snap.segmentBearingDegrees)) continue
            if (ahead < 0.0 || ahead > leadMeters) continue
            if (best == null || ahead < best.distanceMeters) {
                best = CameraWarning(poi.id, ahead)
            }
        }

        val warning = best ?: return null
        if (speedKmh < MIN_MOVING_SPEED_KMH) return null
        if (lastAnnouncedAtMs >= 0L && nowMs - lastAnnouncedAtMs < cfg.cameraWarningMinIntervalMs) return null

        announced += warning.poiId
        lastAnnouncedAtMs = nowMs
        return warning
    }

    companion object {
        private const val PASSED_MARGIN_METERS = 60.0
        private const val MIN_MOVING_SPEED_KMH = 5.0
        private const val DIRECTION_TOLERANCE_DEGREES = 60f
        private const val MIN_LEAD_METERS = 200.0
        private const val MAX_LEAD_METERS = 900.0

        /** Warning distance grows with speed so the driver always gets about the same lead time. */
        fun leadDistanceMeters(speedKmh: Double, leadSeconds: Double): Double {
            val speedMps = max(0.0, speedKmh) / 3.6
            return min(MAX_LEAD_METERS, max(MIN_LEAD_METERS, speedMps * leadSeconds))
        }

        fun facesTravelDirection(cameraDirectionDegrees: Float?, routeBearingDegrees: Float): Boolean {
            val cameraDirection = cameraDirectionDegrees ?: return true
            val delta = abs(GeoUtils.shortestAngleDeltaDegrees(cameraDirection, routeBearingDegrees))
            return delta <= DIRECTION_TOLERANCE_DEGREES
        }

        fun speechFor(distanceMeters: Double): String {
            val rounded = (distanceMeters / 50.0).toInt() * 50
            return if (rounded < 100) {
                "Attenzione, autovelox fisso in prossimità."
            } else {
                "Attenzione, autovelox fisso tra circa $rounded metri."
            }
        }
    }
}
