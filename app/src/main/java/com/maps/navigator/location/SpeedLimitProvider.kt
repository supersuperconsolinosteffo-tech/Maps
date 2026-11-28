package com.maps.navigator.location

import com.maps.navigator.util.GeoPoint
import kotlin.math.roundToInt

/**
 * Optional speed-limit information derived strictly from real OSM `maxspeed` tags
 * when exposed by the active map vector tiles or explicit route metadata.
 *
 * Never invents speed limits from highway classification. Road signage always
 * remains the authoritative legal reference.
 */
data class SpeedLimitInfo(
    val limitKmh: Int?,
    val isFromMapData: Boolean = limitKmh != null
) {
    companion object {
        val UNAVAILABLE = SpeedLimitInfo(limitKmh = null, isFromMapData = false)
    }
}

interface SpeedLimitProvider {
    suspend fun getSpeedLimitForSegment(
        point: GeoPoint,
        roadName: String?,
        stepMaxSpeedKmh: Int?
    ): SpeedLimitInfo
}

/**
 * Queries vector-tile road feature tags via [MapRoadTagLookup] only when the
 * road segment changes, falling back to [SpeedLimitInfo.UNAVAILABLE] (`--`)
 * when no explicit `maxspeed` data exists.
 */
class MapFeatureSpeedLimitProvider(
    private val mapRoadTagLookup: (() -> String?)? = null
) : SpeedLimitProvider {

    private var cachedSegmentKey: String? = null
    private var cachedInfo: SpeedLimitInfo = SpeedLimitInfo.UNAVAILABLE

    override suspend fun getSpeedLimitForSegment(
        point: GeoPoint,
        roadName: String?,
        stepMaxSpeedKmh: Int?
    ): SpeedLimitInfo {
        if (stepMaxSpeedKmh != null && stepMaxSpeedKmh in 5..250) {
            return SpeedLimitInfo(limitKmh = stepMaxSpeedKmh, isFromMapData = true)
        }

        val key = "${roadName.orEmpty()}_${(point.latitude * 200).roundToInt()}_${(point.longitude * 200).roundToInt()}"
        if (key == cachedSegmentKey) {
            return cachedInfo
        }

        val rawTag = mapRoadTagLookup?.invoke()
        val parsed = OsmMaxSpeedParser.parseKmh(rawTag)
        val result = if (parsed != null) {
            SpeedLimitInfo(limitKmh = parsed, isFromMapData = true)
        } else {
            SpeedLimitInfo.UNAVAILABLE
        }
        cachedSegmentKey = key
        cachedInfo = result
        return result
    }
}

/**
 * Parses standard OpenStreetMap `maxspeed` tag values without inventing limits.
 */
object OsmMaxSpeedParser {

    private val numericRegex = Regex("""^\s*(\d{1,3})\s*(km/h|kmh|kph|mph)?\s*$""", RegexOption.IGNORE_CASE)

    fun parseKmh(rawTag: String?): Int? {
        val tag = rawTag?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = tag.lowercase()
        if (normalized == "none" || normalized == "signals" || normalized == "variable" || normalized == "unknown") {
            return null
        }
        // Standard OSM statutory zone tags when explicitly tagged in OSM data
        when (normalized) {
            "it:urban" -> return 50
            "it:rural" -> return 90
            "it:trunk" -> return 110
            "it:motorway" -> return 130
            "walk", "it:walk" -> return 10
        }

        val match = numericRegex.matchEntire(tag) ?: return null
        val value = match.groupValues[1].toIntOrNull() ?: return null
        val unit = match.groupValues[2].lowercase()
        val kmh = if (unit == "mph") {
            (value * 1.60934).roundToInt()
        } else {
            value
        }
        return kmh.takeIf { it in 5..250 }
    }
}
