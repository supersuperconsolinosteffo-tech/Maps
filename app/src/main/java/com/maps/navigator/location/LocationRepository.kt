package com.maps.navigator.location

import android.os.SystemClock
import com.maps.navigator.core.AppConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates adaptive GPS lifecycle states so Activity and Foreground Service
 * share a single underlying listener and never drain battery when idle.
 */
interface LocationRepository {
    val currentLocation: StateFlow<LocationData?>
    val signalStatus: StateFlow<GpsSignalStatus>
    val trackingMode: StateFlow<LocationTrackingMode>

    fun refreshPermissionsAndStatus()
    fun seedFromLastKnownLocation(): LocationData?
    fun setTrackingMode(mode: LocationTrackingMode)
    fun stopAll()
}

class AndroidLocationRepository(
    private val provider: LocationManagerProvider,
    private val filter: LocationFilter,
    private val config: AppConfig
) : LocationRepository {

    private val _currentLocation = MutableStateFlow<LocationData?>(null)
    override val currentLocation: StateFlow<LocationData?> = _currentLocation.asStateFlow()

    private val _signalStatus = MutableStateFlow(GpsSignalStatus.IDLE)
    override val signalStatus: StateFlow<GpsSignalStatus> = _signalStatus.asStateFlow()

    private val _trackingMode = MutableStateFlow(LocationTrackingMode.IDLE)
    override val trackingMode: StateFlow<LocationTrackingMode> = _trackingMode.asStateFlow()

    @Synchronized
    override fun refreshPermissionsAndStatus() {
        if (!provider.hasAnyLocationPermission()) {
            provider.stopUpdates()
            _trackingMode.value = LocationTrackingMode.IDLE
            _signalStatus.value = GpsSignalStatus.PERMISSION_REQUIRED
            return
        }
        if (!provider.isAnyProviderEnabled()) {
            _signalStatus.value = GpsSignalStatus.DISABLED
            return
        }
        if (_trackingMode.value == LocationTrackingMode.IDLE) {
            _signalStatus.value = GpsSignalStatus.IDLE
        }
    }

    @Synchronized
    override fun seedFromLastKnownLocation(): LocationData? {
        if (!provider.hasAnyLocationPermission()) {
            _signalStatus.value = GpsSignalStatus.PERMISSION_REQUIRED
            return null
        }
        if (!provider.isAnyProviderEnabled()) {
            _signalStatus.value = GpsSignalStatus.DISABLED
        }
        val raw = provider.getBestLastKnownSample() ?: return _currentLocation.value
        // Accept recent last-known fix as a seed for search geographic bias / route preview
        val seeded = LocationData(
            latitude = raw.latitude,
            longitude = raw.longitude,
            accuracyMeters = if (raw.hasAccuracy && raw.accuracyMeters > 0f) raw.accuracyMeters else 50f,
            rawSpeedKmh = 0.0,
            smoothedSpeedKmh = 0.0,
            bearingDegrees = if (raw.hasBearing) raw.bearingDegrees else 0f,
            hasReliableBearing = false,
            altitudeMeters = raw.altitudeMeters,
            timestampMillis = raw.timestampMillis,
            elapsedRealtimeMillis = raw.elapsedRealtimeMillis,
            provider = raw.provider,
            isSuitableForDeviationCheck = false
        )
        if (_currentLocation.value == null) {
            _currentLocation.value = seeded
        }
        return _currentLocation.value
    }

    @Synchronized
    override fun setTrackingMode(mode: LocationTrackingMode) {
        if (_trackingMode.value == mode && mode != LocationTrackingMode.SINGLE_FIX) {
            return
        }

        if (!provider.hasAnyLocationPermission()) {
            provider.stopUpdates()
            _trackingMode.value = LocationTrackingMode.IDLE
            _signalStatus.value = GpsSignalStatus.PERMISSION_REQUIRED
            return
        }

        when (mode) {
            LocationTrackingMode.IDLE -> {
                provider.stopUpdates()
                _trackingMode.value = LocationTrackingMode.IDLE
                _signalStatus.value = if (provider.isAnyProviderEnabled()) {
                    GpsSignalStatus.IDLE
                } else {
                    GpsSignalStatus.DISABLED
                }
            }

            LocationTrackingMode.SINGLE_FIX -> {
                val existing = _currentLocation.value
                val nowElapsed = SystemClock.elapsedRealtime()
                if (existing != null && (nowElapsed - existing.elapsedRealtimeMillis) < 30_000L) {
                    return
                }
                seedFromLastKnownLocation()
                if (!provider.isAnyProviderEnabled()) {
                    _signalStatus.value = GpsSignalStatus.DISABLED
                    return
                }
                _trackingMode.value = LocationTrackingMode.SINGLE_FIX
                _signalStatus.value = GpsSignalStatus.ACQUIRING
                val started = provider.startUpdates(
                    minTimeMs = 1_000L,
                    minDistanceMeters = 0f,
                    onSample = { sample, now ->
                        handleSample(sample, now)
                        // Immediately stop continuous listener once single fix is acquired
                        provider.stopUpdates()
                        _trackingMode.value = LocationTrackingMode.IDLE
                        _signalStatus.value = GpsSignalStatus.IDLE
                    },
                    onProviderStateChanged = { enabled ->
                        if (!enabled) _signalStatus.value = GpsSignalStatus.DISABLED
                    }
                )
                if (!started) {
                    _trackingMode.value = LocationTrackingMode.IDLE
                    _signalStatus.value = GpsSignalStatus.DISABLED
                }
            }

            LocationTrackingMode.ACTIVE_NAVIGATION -> {
                filter.reset()
                _trackingMode.value = LocationTrackingMode.ACTIVE_NAVIGATION
                _signalStatus.value = if (provider.isGpsProviderEnabled()) {
                    GpsSignalStatus.ACQUIRING
                } else {
                    GpsSignalStatus.DISABLED
                }
                val started = provider.startUpdates(
                    minTimeMs = config.gpsActiveIntervalMs,
                    minDistanceMeters = 0f,
                    onSample = ::handleSample,
                    onProviderStateChanged = { enabled ->
                        _signalStatus.value = if (enabled) GpsSignalStatus.ACQUIRING else GpsSignalStatus.DISABLED
                    }
                )
                if (!started) {
                    _signalStatus.value = GpsSignalStatus.DISABLED
                }
            }

            LocationTrackingMode.PAUSED -> {
                _trackingMode.value = LocationTrackingMode.PAUSED
                provider.startUpdates(
                    minTimeMs = config.gpsPausedIntervalMs,
                    minDistanceMeters = 15f,
                    onSample = ::handleSample,
                    onProviderStateChanged = { enabled ->
                        if (!enabled) _signalStatus.value = GpsSignalStatus.DISABLED
                    }
                )
            }
        }
    }

    @Synchronized
    override fun stopAll() {
        provider.stopUpdates()
        filter.reset()
        _trackingMode.value = LocationTrackingMode.IDLE
        _signalStatus.value = if (provider.hasAnyLocationPermission()) {
            GpsSignalStatus.IDLE
        } else {
            GpsSignalStatus.PERMISSION_REQUIRED
        }
    }

    private fun handleSample(sample: RawLocationSample, nowElapsedMillis: Long) {
        when (val outcome = filter.process(sample, nowElapsedMillis)) {
            is LocationFilter.FilterOutcome.Accepted -> {
                val loc = outcome.location
                _currentLocation.value = loc
                _signalStatus.value = if (loc.accuracyMeters <= config.deviationMaxAccuracyMeters) {
                    GpsSignalStatus.LOCKED
                } else {
                    GpsSignalStatus.WEAK_SIGNAL
                }
            }
            is LocationFilter.FilterOutcome.Rejected -> {
                if (outcome.reason == LocationFilter.RejectionReason.MISSING_OR_EXTREME_ACCURACY) {
                    _signalStatus.value = GpsSignalStatus.WEAK_SIGNAL
                }
            }
        }
    }
}
