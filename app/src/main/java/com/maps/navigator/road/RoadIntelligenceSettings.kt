package com.maps.navigator.road

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** User-facing layer switches. Defaults favour useful information without audible clutter. */
data class RoadLayerSettings(
    val trafficEnabled: Boolean = true,
    val speedCamerasEnabled: Boolean = true,
    val trafficLightsEnabled: Boolean = true,
    val cameraVoiceWarningsEnabled: Boolean = true
) {
    val poisEnabled: Boolean
        get() = speedCamerasEnabled || trafficLightsEnabled
}

/**
 * Lightweight preference store for road-intelligence switches. It also serves as the
 * key/value backend for the daily traffic request budget.
 */
class RoadIntelligenceSettings(context: Context) : KeyValueStore {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _layers = MutableStateFlow(readLayers())
    val layers: StateFlow<RoadLayerSettings> = _layers.asStateFlow()

    fun update(transform: (RoadLayerSettings) -> RoadLayerSettings) {
        val next = transform(_layers.value)
        prefs.edit()
            .putBoolean(KEY_TRAFFIC, next.trafficEnabled)
            .putBoolean(KEY_CAMERAS, next.speedCamerasEnabled)
            .putBoolean(KEY_SIGNALS, next.trafficLightsEnabled)
            .putBoolean(KEY_CAMERA_VOICE, next.cameraVoiceWarningsEnabled)
            .apply()
        _layers.value = next
    }

    override fun getLong(key: String, default: Long): Long = prefs.getLong(key, default)

    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    private fun readLayers(): RoadLayerSettings {
        val defaults = RoadLayerSettings()
        return RoadLayerSettings(
            trafficEnabled = prefs.getBoolean(KEY_TRAFFIC, defaults.trafficEnabled),
            speedCamerasEnabled = prefs.getBoolean(KEY_CAMERAS, defaults.speedCamerasEnabled),
            trafficLightsEnabled = prefs.getBoolean(KEY_SIGNALS, defaults.trafficLightsEnabled),
            cameraVoiceWarningsEnabled = prefs.getBoolean(KEY_CAMERA_VOICE, defaults.cameraVoiceWarningsEnabled)
        )
    }

    companion object {
        private const val PREFS_NAME = "road_intelligence"
        private const val KEY_TRAFFIC = "layer_traffic"
        private const val KEY_CAMERAS = "layer_speed_cameras"
        private const val KEY_SIGNALS = "layer_traffic_lights"
        private const val KEY_CAMERA_VOICE = "voice_speed_cameras"
    }
}
