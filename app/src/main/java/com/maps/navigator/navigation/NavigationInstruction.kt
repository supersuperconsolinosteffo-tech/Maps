package com.maps.navigator.navigation

/**
 * Complete catalog of road navigation maneuvers interpreted from OSRM step data.
 */
enum class ManeuverType {
    DEPART,
    STRAIGHT,
    CONTINUE,
    SLIGHT_LEFT,
    TURN_LEFT,
    SHARP_LEFT,
    SLIGHT_RIGHT,
    TURN_RIGHT,
    SHARP_RIGHT,
    U_TURN_LEFT,
    U_TURN_RIGHT,
    FORK_LEFT,
    FORK_RIGHT,
    MERGE,
    MERGE_LEFT,
    MERGE_RIGHT,
    ON_RAMP,
    ON_RAMP_LEFT,
    ON_RAMP_RIGHT,
    OFF_RAMP,
    OFF_RAMP_LEFT,
    OFF_RAMP_RIGHT,
    ROUNDABOUT,
    ROTARY,
    ARRIVE,
    ARRIVE_LEFT,
    ARRIVE_RIGHT
}

/**
 * UI-ready and TTS-ready maneuver instruction associated with a specific route step.
 *
 * @property maneuverId Unique identifier scoped to `routeId + stepIndex` so voice
 * announcements are strictly deduplicated per maneuver.
 */
data class NavigationInstruction(
    val maneuverId: String,
    val stepIndex: Int,
    val type: ManeuverType,
    val primaryText: String,
    val secondaryShortText: String,
    val streetName: String,
    val exitNumber: Int? = null,
    val stepDistanceMeters: Double = 0.0,
    val isTrivialContinuation: Boolean = false
)
