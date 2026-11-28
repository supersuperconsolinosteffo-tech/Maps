package com.maps.navigator.util

import java.util.Locale

/**
 * Lightweight, low-allocation GeoJSON string builder for MapLibre GeoJsonSources.
 * Avoids allocating thousands of transient wrapper objects when updating polylines.
 */
object GeoJsonBuilder {

    const val EMPTY_FEATURE_COLLECTION = """{"type":"FeatureCollection","features":[]}"""

    data class PolylineFeature(
        val id: String,
        val points: List<GeoPoint>,
        val properties: Map<String, Any> = emptyMap()
    )

    data class PointFeature(
        val point: GeoPoint,
        val properties: Map<String, Any> = emptyMap()
    )

    fun buildLineFeatureCollection(features: List<PolylineFeature>): String {
        val valid = features.filter { it.points.size >= 2 }
        if (valid.isEmpty()) return EMPTY_FEATURE_COLLECTION

        val totalPoints = valid.sumOf { it.points.size }
        val sb = StringBuilder(64 + totalPoints * 28)
        sb.append("""{"type":"FeatureCollection","features":[""")
        valid.forEachIndexed { fIdx, feature ->
            if (fIdx > 0) sb.append(',')
            sb.append("""{"type":"Feature","properties":{""")
            sb.append(""""routeId":"""").append(escapeJson(feature.id)).append('"')
            for ((k, v) in feature.properties) {
                sb.append(',').append('"').append(escapeJson(k)).append("\":")
                appendJsonValue(sb, v)
            }
            sb.append("""},"geometry":{"type":"LineString","coordinates":[""")
            feature.points.forEachIndexed { pIdx, pt ->
                if (pIdx > 0) sb.append(',')
                sb.append('[')
                    .append(formatCoord(pt.longitude))
                    .append(',')
                    .append(formatCoord(pt.latitude))
                    .append(']')
            }
            sb.append("]}}")
        }
        sb.append("]}")
        return sb.toString()
    }

    fun buildPointFeatureCollection(features: List<PointFeature>): String {
        val valid = features.filter { it.point.isValid }
        if (valid.isEmpty()) return EMPTY_FEATURE_COLLECTION

        val sb = StringBuilder(64 + valid.size * 96)
        sb.append("""{"type":"FeatureCollection","features":[""")
        valid.forEachIndexed { idx, feature ->
            if (idx > 0) sb.append(',')
            sb.append("""{"type":"Feature","properties":{""")
            var first = true
            for ((k, v) in feature.properties) {
                if (!first) sb.append(',')
                first = false
                sb.append('"').append(escapeJson(k)).append("\":")
                appendJsonValue(sb, v)
            }
            sb.append("""},"geometry":{"type":"Point","coordinates":[""")
                .append(formatCoord(feature.point.longitude))
                .append(',')
                .append(formatCoord(feature.point.latitude))
                .append("]}}")
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun formatCoord(value: Double): String =
        String.format(Locale.US, "%.6f", value)

    private fun appendJsonValue(sb: StringBuilder, value: Any) {
        when (value) {
            is Number -> sb.append(value)
            is Boolean -> sb.append(value)
            else -> sb.append('"').append(escapeJson(value.toString())).append('"')
        }
    }

    private fun escapeJson(text: String): String {
        val sb = StringBuilder(text.length + 4)
        for (ch in text) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}
