package com.maps.navigator.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import com.maps.navigator.location.LocationData
import com.maps.navigator.util.GeoJsonBuilder
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource

/**
 * Renders the live vehicle GPS puck (directional navigation chevron + subtle accuracy halo)
 * as the topmost map layer without requiring Google Play Services or continuous layer recreation.
 */
class LocationMarkerManager(
    context: Context
) {
    private val density: Float = context.resources.displayMetrics.density.coerceAtLeast(1f)

    fun ensureInitialized(style: Style) {
        if (style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_USER_LOCATION) == null) {
            style.addSource(
                GeoJsonSource(MapStyleConfig.SOURCE_USER_LOCATION, GeoJsonBuilder.EMPTY_FEATURE_COLLECTION)
            )
        }

        if (style.getImage(MapStyleConfig.IMAGE_USER_CHEVRON) == null) {
            style.addImage(MapStyleConfig.IMAGE_USER_CHEVRON, createNavigationPuckBitmap())
        }

        if (style.getLayer(MapStyleConfig.LAYER_USER_ACCURACY) == null) {
            val halo = CircleLayer(
                MapStyleConfig.LAYER_USER_ACCURACY,
                MapStyleConfig.SOURCE_USER_LOCATION
            ).withProperties(
                PropertyFactory.circleRadius(18f),
                PropertyFactory.circleColor(Color.parseColor("#1E88E5")),
                PropertyFactory.circleOpacity(0.16f),
                PropertyFactory.circleStrokeWidth(1f),
                PropertyFactory.circleStrokeColor(Color.parseColor("#42A5F5")),
                PropertyFactory.circleStrokeOpacity(0.35f)
            )
            style.addLayer(halo)
        }

        if (style.getLayer(MapStyleConfig.LAYER_USER_PUCK) == null) {
            val puck = SymbolLayer(
                MapStyleConfig.LAYER_USER_PUCK,
                MapStyleConfig.SOURCE_USER_LOCATION
            ).withProperties(
                PropertyFactory.iconImage(MapStyleConfig.IMAGE_USER_CHEVRON),
                PropertyFactory.iconRotate(Expression.get("bearing")),
                PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true)
            )
            style.addLayer(puck)
        }
    }

    fun updateLocation(style: Style, location: LocationData?) {
        ensureInitialized(style)
        val source = style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_USER_LOCATION) ?: return
        if (location == null || !location.point.isValid) {
            source.setGeoJson(GeoJsonBuilder.EMPTY_FEATURE_COLLECTION)
            return
        }

        val geoJson = GeoJsonBuilder.buildPointFeatureCollection(
            listOf(
                GeoJsonBuilder.PointFeature(
                    point = location.point,
                    properties = mapOf(
                        "bearing" to location.bearingDegrees,
                        "accuracy" to location.accuracyMeters
                    )
                )
            )
        )
        source.setGeoJson(geoJson)
    }

    private fun createNavigationPuckBitmap(): Bitmap {
        val size = (42f * density).toInt().coerceAtLeast(32)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val cx = size / 2f
        val cy = size / 2f
        val radius = size * 0.42f

        val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
            color = Color.parseColor("#0D47A1")
        }
        val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#1565C0")
        }

        canvas.drawCircle(cx, cy, radius, discPaint)
        canvas.drawCircle(cx, cy, radius, ringPaint)

        // North-pointing navigation chevron (rotated dynamically by MapLibre iconRotate)
        val arrowR = radius * 0.68f
        val arrow = Path().apply {
            moveTo(cx, cy - arrowR)
            lineTo(cx + arrowR * 0.72f, cy + arrowR * 0.72f)
            lineTo(cx, cy + arrowR * 0.28f)
            lineTo(cx - arrowR * 0.72f, cy + arrowR * 0.72f)
            close()
        }
        canvas.drawPath(arrow, chevronPaint)
        return bitmap
    }
}
