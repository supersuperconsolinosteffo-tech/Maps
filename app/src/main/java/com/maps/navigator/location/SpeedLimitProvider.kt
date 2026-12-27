package com.maps.navigator.location

import kotlin.math.roundToInt

/** Origin of a displayed speed limit. Inferred legal defaults are never presented as explicit map data. */
enum class SpeedLimitSource {
    /** No reliable limit is known for the current road segment. */
    NONE,

    /** Explicit numeric `maxspeed` (or directional variant) on the matched OSM way. */
    EXPLICIT_MAP_DATA,

    /** Country-level legal default referenced by an OSM tag such as `IT:urban`. */
    GENERAL_LEGAL_DEFAULT
}

/**
 * Speed limit for the road segment currently occupied by the vehicle.
 * [limitKmh] is `null` whenever data is missing or ambiguous; limits are never invented.
 */
data class SpeedLimitInfo(
    val limitKmh: Int?,
    val source: SpeedLimitSource
) {
    val isFromMapData: Boolean
        get() = source == SpeedLimitSource.EXPLICIT_MAP_DATA

    companion object {
        val UNAVAILABLE = SpeedLimitInfo(limitKmh = null, source = SpeedLimitSource.NONE)
    }
}

/**
 * Parses OpenStreetMap `maxspeed` values. Supports plain km/h, explicit km/h, mph,
 * and the OSM country presets for Italy. Conditional, variable, or unknown values yield no limit.
 */
object OsmMaxSpeedParser {

    private val numericRegex = Regex("""^\s*(\d{1,3})\s*(km/h|kmh|kph|mph)?\s*$""", RegexOption.IGNORE_CASE)

    /** Legacy numeric-only view: returns the km/h value for any recognised format. */
    fun parseKmh(rawTag: String?): Int? = parse(rawTag).limitKmh

    fun parse(rawTag: String?): SpeedLimitInfo {
        val tag = rawTag?.trim()?.takeIf { it.isNotEmpty() } ?: return SpeedLimitInfo.UNAVAILABLE
        val normalized = tag.lowercase()
        if (normalized in NON_LIMIT_VALUES) return SpeedLimitInfo.UNAVAILABLE

        // OSM country presets (Italy). These are legal defaults, not per-road signage data.
        when (normalized) {
            "it:urban" -> return general(50)
            "it:rural" -> return general(90)
            "it:trunk" -> return general(110)
            "it:motorway" -> return general(130)
            "walk", "it:walk" -> return general(10)
        }

        val match = numericRegex.matchEntire(tag) ?: return SpeedLimitInfo.UNAVAILABLE
        val value = match.groupValues[1].toIntOrNull() ?: return SpeedLimitInfo.UNAVAILABLE
        val unit = match.groupValues[2].lowercase()
        val kmh = if (unit == "mph") (value * 1.60934).roundToInt() else value
        if (kmh !in 5..250) return SpeedLimitInfo.UNAVAILABLE
        return SpeedLimitInfo(limitKmh = kmh, source = SpeedLimitSource.EXPLICIT_MAP_DATA)
    }

    private fun general(kmh: Int) = SpeedLimitInfo(limitKmh = kmh, source = SpeedLimitSource.GENERAL_LEGAL_DEFAULT)

    private val NON_LIMIT_VALUES = setOf("none", "signals", "variable", "unknown", "implicit", "default")
}
