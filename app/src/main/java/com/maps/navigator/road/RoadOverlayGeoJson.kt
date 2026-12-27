package com.maps.navigator.road

import com.maps.navigator.util.GeoPoint
import org.json.JSONArray
import org.json.JSONObject

/** GeoJSON payloads for the map's road-intelligence sources. Built off the main thread. */
data class RoadOverlayPayload(
    val trafficGeoJson: String,
    val poiGeoJson: String,
    val trafficSegmentCount: Int,
    val poiCount: Int
) {
    companion object {
        val EMPTY = RoadOverlayPayload(EMPTY_COLLECTION, EMPTY_COLLECTION, 0, 0)
        const val EMPTY_COLLECTION = """{"type":"FeatureCollection","features":[]}"""
    }
}

/** Text shown when a camera or signal is selected on the map. */
data class HazardSelection(
    val kind: RoadFeatureKind,
    val title: String,
    val subtitle: String
)

object RoadOverlayGeoJson {

    const val PROP_KIND = "kind"
    const val PROP_NAME = "name"
    const val PROP_DIRECTION = "direction"
    const val PROP_COLOR = "color"
    const val PROP_SEVERITY = "severity"
    const val KIND_CAMERA = "camera"
    const val KIND_SIGNAL = "signal"

    /** Traffic segments as LineStrings following the actual road geometry. */
    fun traffic(segments: List<TrafficSegment>): String {
        if (segments.isEmpty()) return RoadOverlayPayload.EMPTY_COLLECTION
        val features = JSONArray()
        for (segment in segments) {
            features.put(
                JSONObject()
                    .put("type", "Feature")
                    .put(
                        "geometry",
                        JSONObject()
                            .put("type", "LineString")
                            .put("coordinates", coordinatesOf(segment.coordinates))
                    )
                    .put(
                        "properties",
                        JSONObject()
                            .put(PROP_COLOR, segment.severity.colorHex)
                            .put(PROP_SEVERITY, segment.severity.name)
                    )
            )
        }
        return collection(features)
    }

    /** Camera and signal points. Duplicate ids are removed so markers are never drawn twice. */
    fun pois(pois: List<RoadPoi>): String {
        if (pois.isEmpty()) return RoadOverlayPayload.EMPTY_COLLECTION
        val features = JSONArray()
        val seen = HashSet<Long>()
        for (poi in pois) {
            if (!seen.add(poi.id)) continue
            val props = JSONObject()
                .put("id", poi.id)
                .put(PROP_KIND, if (poi.kind == RoadFeatureKind.SPEED_CAMERA) KIND_CAMERA else KIND_SIGNAL)
            poi.name?.let { props.put(PROP_NAME, it) }
            poi.directionDegrees?.let { props.put(PROP_DIRECTION, it.toDouble()) }
            features.put(
                JSONObject()
                    .put("type", "Feature")
                    .put(
                        "geometry",
                        JSONObject()
                            .put("type", "Point")
                            .put("coordinates", JSONArray().put(poi.point.longitude).put(poi.point.latitude))
                    )
                    .put("properties", props)
            )
        }
        return collection(features)
    }

    fun describe(kind: RoadFeatureKind, name: String?, directionDegrees: Float?): HazardSelection {
        val title = when (kind) {
            RoadFeatureKind.SPEED_CAMERA -> "Autovelox fisso"
            RoadFeatureKind.TRAFFIC_SIGNAL -> "Semaforo"
        }
        val details = buildList {
            name?.let { add(it) }
            directionDegrees?.let { add("direzione ${it.toInt()}°") }
            add("Dato OpenStreetMap, può essere incompleto")
        }
        return HazardSelection(kind, title, details.joinToString(" · "))
    }

    private fun coordinatesOf(points: List<GeoPoint>): JSONArray {
        val array = JSONArray()
        for (p in points) {
            array.put(JSONArray().put(p.longitude).put(p.latitude))
        }
        return array
    }

    private fun collection(features: JSONArray): String =
        JSONObject().put("type", "FeatureCollection").put("features", features).toString()
}
