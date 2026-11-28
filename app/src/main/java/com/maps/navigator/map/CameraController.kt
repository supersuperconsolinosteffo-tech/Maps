package com.maps.navigator.map

import android.os.SystemClock
import com.maps.navigator.core.AppConfig
import com.maps.navigator.location.LocationData
import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.GeoUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import kotlin.math.abs

/**
 * Dedicated 3D / 2D camera controller for MapLibre.
 *
 * Responsibilities:
 * - Smooth perspective camera following during active navigation (`tilt ~55°`,
 *   speed-adaptive zoom, gradual circular bearing interpolation).
 * - Prevents overlapping camera animations from stacking across 1 Hz GPS callbacks.
 * - Immediately yields control when the user manually drags/rotates the map
 *   (`REASON_GESTURE`) and exposes [isFollowingUser] so the UI surfaces Re-center.
 */
class CameraController(
    private val configProvider: () -> AppConfig = { AppConfig() }
) {
    private val _isFollowingUser = MutableStateFlow(true)
    val isFollowingUser: StateFlow<Boolean> = _isFollowingUser.asStateFlow()

    private val _is3dPerspectiveEnabled = MutableStateFlow(true)
    val is3dPerspectiveEnabled: StateFlow<Boolean> = _is3dPerspectiveEnabled.asStateFlow()

    private var isCameraAnimationRunning = false
    private var lastCameraUpdateElapsedMs = 0L
    private var lastTargetPoint: GeoPoint? = null
    private var lastAppliedBearing: Float = 0f

    fun attachGestureListener(map: MapLibreMap) {
        map.addOnCameraMoveStartedListener { reason ->
            if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                isCameraAnimationRunning = false
                if (_isFollowingUser.value) {
                    _isFollowingUser.value = false
                }
            }
        }
    }

    fun setFollowingUser(following: Boolean) {
        _isFollowingUser.value = following
    }

    fun togglePerspectiveMode(map: MapLibreMap?, currentLocation: LocationData?) {
        val next = !_is3dPerspectiveEnabled.value
        _is3dPerspectiveEnabled.value = next
        if (map != null && currentLocation != null && _isFollowingUser.value) {
            forceRecenterNavigationCamera(map, currentLocation)
        }
    }

    /**
     * Smoothly updates the 3D navigation camera when [isFollowingUser] is active,
     * skipping redundant or overlapping animations.
     */
    fun updateNavigationCamera(
        map: MapLibreMap,
        location: LocationData,
        viewportHeightPx: Int
    ) {
        if (!_isFollowingUser.value || !location.point.isValid) {
            return
        }

        val cfg = configProvider()
        val nowElapsed = SystemClock.elapsedRealtime()
        if (isCameraAnimationRunning &&
            (nowElapsed - lastCameraUpdateElapsedMs) < cfg.navCameraMinUpdateIntervalMs
        ) {
            return
        }

        val prevPt = lastTargetPoint
        val movedMeters = if (prevPt != null) {
            GeoUtils.haversineDistanceMeters(prevPt, location.point)
        } else {
            Double.POSITIVE_INFINITY
        }

        val targetBearing = if (location.hasReliableBearing) {
            GeoUtils.interpolateBearingDegrees(lastAppliedBearing, location.bearingDegrees, 0.7f)
        } else {
            lastAppliedBearing
        }
        val bearingDelta = abs(GeoUtils.shortestAngleDeltaDegrees(lastAppliedBearing, targetBearing))

        // Avoid redundant GPU animations when stationary at traffic lights
        if (movedMeters < 1.8 && bearingDelta < 2.5f) {
            return
        }

        val zoom = computeAdaptiveZoom(location.smoothedSpeedKmh)
        val tilt = if (_is3dPerspectiveEnabled.value) cfg.navCameraTiltDegrees else 0.0
        val topPaddingPx = if (_is3dPerspectiveEnabled.value && viewportHeightPx > 0) {
            (viewportHeightPx * 0.28).coerceAtMost(420.0)
        } else {
            0.0
        }

        val position = CameraPosition.Builder()
            .target(LatLng(location.latitude, location.longitude))
            .zoom(zoom)
            .tilt(tilt)
            .bearing(if (_is3dPerspectiveEnabled.value) targetBearing.toDouble() else 0.0)
            .padding(0.0, topPaddingPx, 0.0, 0.0)
            .build()

        lastTargetPoint = location.point
        lastAppliedBearing = targetBearing
        lastCameraUpdateElapsedMs = nowElapsed
        isCameraAnimationRunning = true

        map.easeCamera(
            CameraUpdateFactory.newCameraPosition(position),
            CAMERA_EASE_DURATION_MS,
            false,
            object : MapLibreMap.CancelableCallback {
                override fun onCancel() {
                    isCameraAnimationRunning = false
                }

                override fun onFinish() {
                    isCameraAnimationRunning = false
                }
            }
        )
    }

    /**
     * Triggered when the user presses Re-center or starts active navigation.
     */
    fun forceRecenterNavigationCamera(
        map: MapLibreMap,
        location: LocationData?,
        isNavigating: Boolean = true,
        viewportHeightPx: Int = 0
    ) {
        _isFollowingUser.value = true
        isCameraAnimationRunning = false
        if (location == null || !location.point.isValid) return

        val cfg = configProvider()
        val zoom = if (isNavigating) computeAdaptiveZoom(location.smoothedSpeedKmh) else 15.5
        val tilt = if (isNavigating && _is3dPerspectiveEnabled.value) cfg.navCameraTiltDegrees else 0.0
        val bearing = if (isNavigating && _is3dPerspectiveEnabled.value && location.hasReliableBearing) {
            location.bearingDegrees.toDouble()
        } else {
            0.0
        }
        val topPadding = if (isNavigating && _is3dPerspectiveEnabled.value && viewportHeightPx > 0) {
            (viewportHeightPx * 0.28).coerceAtMost(420.0)
        } else {
            0.0
        }

        lastTargetPoint = location.point
        lastAppliedBearing = bearing.toFloat()
        lastCameraUpdateElapsedMs = SystemClock.elapsedRealtime()

        val pos = CameraPosition.Builder()
            .target(LatLng(location.latitude, location.longitude))
            .zoom(zoom)
            .tilt(tilt)
            .bearing(bearing)
            .padding(0.0, topPadding, 0.0, 0.0)
            .build()

        map.animateCamera(CameraUpdateFactory.newCameraPosition(pos), 600)
    }

    /**
     * Frames an entire route preview (primary + alternatives) inside the visible map area.
     */
    fun fitBounds(
        map: MapLibreMap,
        bounds: GeoBounds,
        paddingHorizontalPx: Int,
        paddingTopPx: Int,
        paddingBottomPx: Int
    ) {
        isCameraAnimationRunning = false
        val latSpan = abs(bounds.maxLat - bounds.minLat)
        val lonSpan = abs(bounds.maxLon - bounds.minLon)

        if (latSpan < 1e-4 && lonSpan < 1e-4) {
            map.animateCamera(
                CameraUpdateFactory.newLatLngZoom(LatLng(bounds.minLat, bounds.minLon), 15.5),
                500
            )
            return
        }

        val mlBounds = LatLngBounds.Builder()
            .include(LatLng(bounds.minLat, bounds.minLon))
            .include(LatLng(bounds.maxLat, bounds.maxLon))
            .build()

        map.animateCamera(
            CameraUpdateFactory.newLatLngBounds(
                mlBounds,
                0.0,
                0.0,
                paddingHorizontalPx,
                paddingTopPx,
                paddingHorizontalPx,
                paddingBottomPx
            ),
            650
        )
    }

    fun zoomIn(map: MapLibreMap) {
        map.animateCamera(CameraUpdateFactory.zoomIn(), 250)
    }

    fun zoomOut(map: MapLibreMap) {
        map.animateCamera(CameraUpdateFactory.zoomOut(), 250)
    }

    private fun computeAdaptiveZoom(speedKmh: Double): Double {
        return when {
            speedKmh < 35.0 -> 17.2
            speedKmh < 65.0 -> 16.4
            speedKmh < 95.0 -> 15.7
            else -> 15.1
        }
    }

    companion object {
        private const val CAMERA_EASE_DURATION_MS = 820
    }
}
