package com.maps.navigator.road

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.ErrorKind
import com.maps.navigator.core.HttpTransport
import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

enum class OverpassQueryKind { POIS, WAYS }

object OverpassQueryBuilder {

    private const val DRIVEABLE_HIGHWAYS =
        "motorway|trunk|primary|secondary|tertiary|unclassified|residential|service|living_street|" +
            "motorway_link|trunk_link|primary_link|secondary_link|tertiary_link"

    fun build(bounds: GeoBounds, kind: OverpassQueryKind): String {
        val bbox = "${bounds.minLat},${bounds.minLon},${bounds.maxLat},${bounds.maxLon}"
        return when (kind) {
            OverpassQueryKind.POIS ->
                "[out:json][timeout:25];(" +
                    "node[\"highway\"=\"speed_camera\"]($bbox);" +
                    "node[\"highway\"=\"traffic_signals\"]($bbox);" +
                    ");out body;"
            OverpassQueryKind.WAYS ->
                "[out:json][timeout:25];way[\"highway\"~\"^($DRIVEABLE_HIGHWAYS)$\"]($bbox);out geom;"
        }
    }
}

/**
 * Pure, allocation-conscious parser for Overpass JSON. Malformed elements are skipped
 * individually; a structurally invalid document yields `null` so callers can distinguish
 * "no data here" from "bad response".
 */
object OverpassParser {

    /** Only drivable roads carry speed limits; footways, cycleways and paths are excluded. */
    internal val DRIVEABLE_HIGHWAY_VALUES = setOf(
        "motorway", "trunk", "primary", "secondary", "tertiary", "unclassified", "residential", "service",
        "living_street", "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link"
    )

    fun parsePois(json: String): List<RoadPoi>? {
        val elements = elementsOf(json) ?: return null
        val pois = ArrayList<RoadPoi>()
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            if (el.optString("type") != "node") continue
            val id = el.optLong("id", -1L)
            if (id < 0) continue
            val lat = el.optDouble("lat", Double.NaN)
            val lon = el.optDouble("lon", Double.NaN)
            val point = GeoPoint(lat, lon)
            if (!point.isValid) continue
            val tags = el.optJSONObject("tags") ?: continue
            val kind = when (tags.optString("highway")) {
                "speed_camera" -> RoadFeatureKind.SPEED_CAMERA
                "traffic_signals" -> RoadFeatureKind.TRAFFIC_SIGNAL
                else -> continue
            }
            pois += RoadPoi(
                id = id,
                kind = kind,
                point = point,
                name = tags.optString("name").takeIf { it.isNotBlank() },
                directionDegrees = parseDirectionDegrees(tags.optString("direction"))
            )
        }
        return pois
    }

    fun parseWays(json: String): List<OsmWay>? {
        val elements = elementsOf(json) ?: return null
        val ways = ArrayList<OsmWay>()
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            if (el.optString("type") != "way") continue
            val id = el.optLong("id", -1L)
            if (id < 0) continue
            val tags = el.optJSONObject("tags") ?: continue
            val highway = tags.optString("highway").takeIf { it in DRIVEABLE_HIGHWAY_VALUES } ?: continue
            val geometry = parseGeometry(el.optJSONArray("geometry")) ?: continue
            if (geometry.size < 2) continue
            ways += OsmWay(
                id = id,
                highway = highway,
                oneway = parseOneway(tags.optString("oneway"), highway),
                maxspeedRaw = tags.optString("maxspeed").takeIf { it.isNotBlank() },
                maxspeedForwardRaw = tags.optString("maxspeed:forward").takeIf { it.isNotBlank() },
                maxspeedBackwardRaw = tags.optString("maxspeed:backward").takeIf { it.isNotBlank() },
                geometry = geometry,
                name = tags.optString("name").takeIf { it.isNotBlank() }
            )
        }
        return ways
    }

    /** Motorways are implicitly one-way in OSM unless tagged otherwise. */
    internal fun parseOneway(raw: String, highway: String): OneWayDirection {
        return when (raw.trim().lowercase()) {
            "yes", "true", "1" -> OneWayDirection.FORWARD
            "-1", "reverse" -> OneWayDirection.REVERSED
            "no", "false", "0" -> OneWayDirection.NONE
            else -> if (highway == "motorway" || highway == "motorway_link") {
                OneWayDirection.FORWARD
            } else {
                OneWayDirection.NONE
            }
        }
    }

    internal fun parseDirectionDegrees(raw: String): Float? {
        val value = raw.trim().toFloatOrNull() ?: return null
        return if (value.isFinite() && value in 0f..360f) value else null
    }

    /**
     * Overpass answers HTTP 200 even when the query fails server-side (timeout, memory limit).
     * Such responses carry a `remark` such as "runtime error: Query timed out ..." and usually
     * an empty `elements` array. They are reported as failures, never as "no roads here",
     * so they are not cached as empty data.
     */
    internal fun isServerErrorRemark(remark: String?): Boolean {
        if (remark.isNullOrBlank()) return false
        val text = remark.lowercase()
        return "error" in text || "timed out" in text || "exceeded" in text || "runtime" in text
    }

    private fun elementsOf(json: String): JSONArray? {
        return try {
            val root = JSONObject(json)
            if (root.has("remark") && isServerErrorRemark(root.optString("remark"))) return null
            root.optJSONArray("elements")
        } catch (_: Exception) {
            null
        }
    }

    private fun parseGeometry(array: JSONArray?): List<GeoPoint>? {
        if (array == null) return null
        val points = ArrayList<GeoPoint>(array.length())
        for (i in 0 until array.length()) {
            val node = array.optJSONObject(i) ?: continue
            val p = GeoPoint(node.optDouble("lat", Double.NaN), node.optDouble("lon", Double.NaN))
            if (p.isValid) points += p
        }
        return points
    }
}

/** Overpass HTTP access (GET, one request per call). Non-2xx responses are reported with [AppResult.Error.httpCode]. */
class OverpassClient(
    private val httpTransport: HttpTransport,
    private val configProvider: () -> AppConfig
) {
    suspend fun fetchRaw(bounds: GeoBounds, kind: OverpassQueryKind): AppResult<String> {
        val cfg = configProvider()
        val query = OverpassQueryBuilder.build(bounds, kind)
        val url = cfg.overpassBaseUrl + "?data=" + URLEncoder.encode(query, "UTF-8")
        return when (val result = httpTransport.get(url, readTimeoutMs = 30_000)) {
            is AppResult.Error -> result
            is AppResult.Success -> {
                val response = result.data
                when {
                    response.statusCode in 200..299 -> AppResult.Success(response.body)
                    response.statusCode == 429 -> AppResult.Error(
                        kind = ErrorKind.RATE_LIMITED,
                        userMessage = "Servizio OSM temporaneamente limitato.",
                        httpCode = 429
                    )
                    response.statusCode == 504 -> AppResult.Error(
                        kind = ErrorKind.SERVER_ERROR,
                        userMessage = "Servizio OSM sovraccarico.",
                        httpCode = 504
                    )
                    else -> AppResult.Error(
                        kind = ErrorKind.SERVER_ERROR,
                        userMessage = "Dati OSM non disponibili.",
                        httpCode = response.statusCode
                    )
                }
            }
        }
    }
}
