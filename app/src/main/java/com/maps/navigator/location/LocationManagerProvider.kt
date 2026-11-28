package com.maps.navigator.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.HandlerThread
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * Native Android [LocationManager] adapter without any Google Play Services dependency.
 *
 * Uses a dedicated lightweight [HandlerThread] looper so GPS fix callbacks and filtering
 * never execute expensive work on the Main Thread.
 */
class LocationManagerProvider(
    private val appContext: Context
) {
    private val locationManager: LocationManager? =
        appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    private var callbackThread: HandlerThread? = null
    private var activeListener: LocationListener? = null

    fun hasFinePermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    fun hasCoarsePermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    fun hasAnyLocationPermission(): Boolean = hasFinePermission() || hasCoarsePermission()

    fun isGpsProviderEnabled(): Boolean {
        val lm = locationManager ?: return false
        return try {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
        } catch (_: Throwable) {
            false
        }
    }

    fun isAnyProviderEnabled(): Boolean {
        val lm = locationManager ?: return false
        return try {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun getBestLastKnownSample(): RawLocationSample? {
        if (!hasAnyLocationPermission()) return null
        val lm = locationManager ?: return null

        val gpsLoc = if (hasFinePermission()) {
            runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
        } else {
            null
        }
        val netLoc = runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()

        val chosen = when {
            gpsLoc != null && netLoc != null -> {
                if (gpsLoc.time >= netLoc.time - 60_000L) gpsLoc else netLoc
            }
            gpsLoc != null -> gpsLoc
            else -> netLoc
        } ?: return null

        return chosen.toRawSample()
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun startUpdates(
        minTimeMs: Long,
        minDistanceMeters: Float,
        onSample: (RawLocationSample, Long) -> Unit,
        onProviderStateChanged: (Boolean) -> Unit
    ): Boolean {
        stopUpdates()
        if (!hasAnyLocationPermission()) return false
        val lm = locationManager ?: return false

        val preferredProvider = when {
            hasFinePermission() && runCatching { lm.allProviders.contains(LocationManager.GPS_PROVIDER) }.getOrDefault(false) ->
                LocationManager.GPS_PROVIDER
            runCatching { lm.allProviders.contains(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false) ->
                LocationManager.NETWORK_PROVIDER
            else -> return false
        }

        val thread = HandlerThread("NavGpsCallbackThread").apply { start() }
        callbackThread = thread

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val nowElapsed = SystemClock.elapsedRealtime()
                onSample(location.toRawSample(), nowElapsed)
            }

            override fun onProviderEnabled(provider: String) {
                onProviderStateChanged(isAnyProviderEnabled())
            }

            override fun onProviderDisabled(provider: String) {
                onProviderStateChanged(isAnyProviderEnabled())
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }

        return try {
            lm.requestLocationUpdates(
                preferredProvider,
                minTimeMs,
                minDistanceMeters,
                listener,
                thread.looper
            )
            activeListener = listener
            true
        } catch (_: Throwable) {
            thread.quitSafely()
            callbackThread = null
            false
        }
    }

    @Synchronized
    fun stopUpdates() {
        val lm = locationManager
        val listener = activeListener
        if (lm != null && listener != null) {
            runCatching { lm.removeUpdates(listener) }
        }
        activeListener = null
        callbackThread?.quitSafely()
        callbackThread = null
    }

    private fun Location.toRawSample(): RawLocationSample {
        val elapsedMillis = elapsedRealtimeNanos / 1_000_000L
        return RawLocationSample(
            latitude = latitude,
            longitude = longitude,
            accuracyMeters = accuracy,
            hasAccuracy = hasAccuracy(),
            speedMps = speed,
            hasSpeed = hasSpeed(),
            bearingDegrees = bearing,
            hasBearing = hasBearing(),
            altitudeMeters = if (hasAltitude()) altitude else 0.0,
            timestampMillis = time,
            elapsedRealtimeMillis = elapsedMillis,
            provider = provider ?: LocationManager.GPS_PROVIDER
        )
    }
}
