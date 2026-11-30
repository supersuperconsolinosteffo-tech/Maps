package com.maps.navigator.location

import com.maps.navigator.util.GeoPoint

/**
 * Adaptive GPS power states matching battery optimization requirements:
 * - IDLE: GPS listener unregistered (idle, destination search, navigation ended)
 * - SINGLE_FIX: Uses cached fix or acquires one fix for route preview, then stops
 * - ACTIVE_NAVIGATION: Nominal 1 Hz (1000 ms) continuous GPS updates
 * - PAUSED: Reduced update rate while navigation is paused
 */
enum class LocationTrackingMode {
    IDLE,
    SINGLE_FIX,
    ACTIVE_NAVIGATION,
    PAUSED
}

enum class GpsSignalStatus {
    PERMISSION_REQUIRED,
    DISABLED,
    IDLE,
    ACQUIRING,
    WEAK_SIGNAL,
    LOCKED
}

/**
 * Raw provider sample decoupled from [android.location.Location] for deterministic unit tests.
 */
data class RawLocationSample(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val hasAccuracy: Boolean,
    val speedMps: Float,
    val hasSpeed: Boolean,
    val bearingDegrees: Float,
    val hasBearing: Boolean,
    val altitudeMeters: Double = 0.0,
    val timestampMillis: Long,
    val elapsedRealtimeMillis: Long,
    val provider: String = "gps"
)

/**
 * Validated, smoothed navigation location state emitted to the navigation engine and UI.
 */
data class LocationData(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val rawSpeedKmh: Double,
    val smoothedSpeedKmh: Double,
    val bearingDegrees: Float,
    val hasReliableBearing: Boolean,
    val altitudeMeters: Double,
    val timestampMillis: Long,
    val elapsedRealtimeMillis: Long,
    val provider: String,
    val isSuitableForDeviationCheck: Boolean
) {
    val point: GeoPoint
        get() = GeoPoint(latitude, longitude)

    val effectiveSpeedKmh: Double
        get() = maxOf(smoothedSpeedKmh, rawSpeedKmh)

    /**
     * Returns `true` only when the GPS sample carries a valid bearing AND the vehicle
     * is moving fast enough for GNSS / displacement heading to be physically reliable.
     */
    fun hasReliableMovingBearing(minSpeedKmh: Double): Boolean {
        return hasReliableBearing &&
            bearingDegrees.isFinite() &&
            effectiveSpeedKmh >= minSpeedKmh
    }
}
