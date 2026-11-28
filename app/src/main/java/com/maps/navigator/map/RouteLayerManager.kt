package com.maps.navigator.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import com.maps.navigator.routing.RouteAlternative
import com.maps.navigator.util.GeoJsonBuilder
import com.maps.navigator.util.GeoPoint
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource

/**
 * Manages route polyline overlays, alternative route floating duration badges,
 * and the destination marker on a MapLibre [Style].
 *
 * Layers and sources are instantiated ONCE per loaded style; subsequent route updates
 * mutate only the underlying [GeoJsonSource] payloads to avoid GPU/RAM churn.
 */
class RouteLayerManager(
    context: Context
) {
    private val density: Float = context.resources.displayMetrics.density.coerceAtLeast(1f)
    private val registeredBadgeIds = LinkedHashSet<String>()

    fun ensureInitialized(style: Style) {
        if (style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_ALT_ROUTES) == null) {
            style.addSource(
                GeoJsonSource(MapStyleConfig.SOURCE_ALT_ROUTES, GeoJsonBuilder.EMPTY_FEATURE_COLLECTION)
            )
        }
        if (style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_PRIMARY_ROUTE) == null) {
            style.addSource(
                GeoJsonSource(MapStyleConfig.SOURCE_PRIMARY_ROUTE, GeoJsonBuilder.EMPTY_FEATURE_COLLECTION)
            )
        }
        if (style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_ALT_LABELS) == null) {
            style.addSource(
                GeoJsonSource(MapStyleConfig.SOURCE_ALT_LABELS, GeoJsonBuilder.EMPTY_FEATURE_COLLECTION)
            )
        }
        if (style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_DESTINATION) == null) {
            style.addSource(
                GeoJsonSource(MapStyleConfig.SOURCE_DESTINATION, GeoJsonBuilder.EMPTY_FEATURE_COLLECTION)
            )
        }

        // Register crisp vector-drawn destination pin bitmap once per style
        if (style.getImage(MapStyleConfig.IMAGE_DESTINATION_PIN) == null) {
            style.addImage(MapStyleConfig.IMAGE_DESTINATION_PIN, createDestinationPinBitmap())
        }

        // 2. Alternative routes (outer border + muted light blue-gray inner line)
        if (style.getLayer(MapStyleConfig.LAYER_ALT_ROUTE_CASING) == null) {
            val altCasing = LineLayer(
                MapStyleConfig.LAYER_ALT_ROUTE_CASING,
                MapStyleConfig.SOURCE_ALT_ROUTES
            ).withProperties(
                PropertyFactory.lineColor(Color.parseColor("#546E7A")),
                PropertyFactory.lineWidth(8.5f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                PropertyFactory.lineOpacity(0.82f)
            )
            style.addLayer(altCasing)
        }

        if (style.getLayer(MapStyleConfig.LAYER_ALT_ROUTE_INNER) == null) {
            val altInner = LineLayer(
                MapStyleConfig.LAYER_ALT_ROUTE_INNER,
                MapStyleConfig.SOURCE_ALT_ROUTES
            ).withProperties(
                PropertyFactory.lineColor(Color.parseColor("#90CAF9")),
                PropertyFactory.lineWidth(5.5f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                PropertyFactory.lineOpacity(0.88f)
            )
            style.addLayer(altInner)
        }

        // 3. Primary selected route (dark blue outer border + bright blue inner line)
        if (style.getLayer(MapStyleConfig.LAYER_PRIMARY_ROUTE_BORDER) == null) {
            val primaryBorder = LineLayer(
                MapStyleConfig.LAYER_PRIMARY_ROUTE_BORDER,
                MapStyleConfig.SOURCE_PRIMARY_ROUTE
            ).withProperties(
                PropertyFactory.lineColor(Color.parseColor("#0A3880")),
                PropertyFactory.lineWidth(10.5f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
            )
            style.addLayer(primaryBorder)
        }

        if (style.getLayer(MapStyleConfig.LAYER_PRIMARY_ROUTE_INNER) == null) {
            val primaryInner = LineLayer(
                MapStyleConfig.LAYER_PRIMARY_ROUTE_INNER,
                MapStyleConfig.SOURCE_PRIMARY_ROUTE
            ).withProperties(
                PropertyFactory.lineColor(Color.parseColor("#1E88E5")),
                PropertyFactory.lineWidth(6.5f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
            )
            style.addLayer(primaryInner)
        }

        // 4a. Floating duration badges on comparable alternative routes
        if (style.getLayer(MapStyleConfig.LAYER_ALT_ROUTE_LABELS) == null) {
            val altLabels = SymbolLayer(
                MapStyleConfig.LAYER_ALT_ROUTE_LABELS,
                MapStyleConfig.SOURCE_ALT_LABELS
            ).withProperties(
                PropertyFactory.iconImage(Expression.get("badgeImageId")),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true),
                PropertyFactory.iconAnchor(Property.TEXT_ANCHOR_BOTTOM)
            )
            style.addLayer(altLabels)
        }

        // 4b. Destination marker
        if (style.getLayer(MapStyleConfig.LAYER_DESTINATION_MARKER) == null) {
            val destLayer = SymbolLayer(
                MapStyleConfig.LAYER_DESTINATION_MARKER,
                MapStyleConfig.SOURCE_DESTINATION
            ).withProperties(
                PropertyFactory.iconImage(MapStyleConfig.IMAGE_DESTINATION_PIN),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true),
                PropertyFactory.iconAnchor(Property.TEXT_ANCHOR_BOTTOM)
            )
            style.addLayer(destLayer)
        }
    }

    fun updateRoutes(
        style: Style,
        alternatives: List<RouteAlternative>,
        selectedIndex: Int,
        destinationPoint: GeoPoint?
    ) {
        ensureInitialized(style)

        val primaryAlt = alternatives.getOrNull(selectedIndex)
        val otherAlts = alternatives.filterIndexed { index, _ -> index != selectedIndex }

        val primaryGeoJson = if (primaryAlt != null) {
            GeoJsonBuilder.buildLineFeatureCollection(
                listOf(
                    GeoJsonBuilder.PolylineFeature(
                        id = primaryAlt.route.id,
                        points = primaryAlt.route.geometry
                    )
                )
            )
        } else {
            GeoJsonBuilder.EMPTY_FEATURE_COLLECTION
        }

        val altGeoJson = if (otherAlts.isNotEmpty()) {
            GeoJsonBuilder.buildLineFeatureCollection(
                otherAlts.map { alt ->
                    GeoJsonBuilder.PolylineFeature(
                        id = alt.route.id,
                        points = alt.route.geometry,
                        properties = mapOf(
                            "comparable" to alt.isComparableDuration,
                            "deltaLabel" to alt.durationDeltaLabel
                        )
                    )
                }
            )
        } else {
            GeoJsonBuilder.EMPTY_FEATURE_COLLECTION
        }

        // Floating labels for alternatives (emphasizing comparable-duration alternatives)
        val labelPointFeatures = otherAlts.mapNotNull { alt ->
            if (alt.durationDeltaLabel.isBlank()) return@mapNotNull null
            val badgeId = ensureDurationBadgeImage(
                style = style,
                label = alt.durationDeltaLabel,
                emphasized = alt.isComparableDuration
            )
            GeoJsonBuilder.PointFeature(
                point = alt.labelAnchor,
                properties = mapOf(
                    "routeId" to alt.route.id,
                    "badgeImageId" to badgeId
                )
            )
        }
        val altLabelsGeoJson = GeoJsonBuilder.buildPointFeatureCollection(labelPointFeatures)

        val destGeoJson = if (destinationPoint != null && destinationPoint.isValid) {
            GeoJsonBuilder.buildPointFeatureCollection(
                listOf(GeoJsonBuilder.PointFeature(point = destinationPoint))
            )
        } else {
            GeoJsonBuilder.EMPTY_FEATURE_COLLECTION
        }

        style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_ALT_ROUTES)?.setGeoJson(altGeoJson)
        style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_PRIMARY_ROUTE)?.setGeoJson(primaryGeoJson)
        style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_ALT_LABELS)?.setGeoJson(altLabelsGeoJson)
        style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_DESTINATION)?.setGeoJson(destGeoJson)
    }

    fun clearAll(style: Style) {
        style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_ALT_ROUTES)
            ?.setGeoJson(GeoJsonBuilder.EMPTY_FEATURE_COLLECTION)
        style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_PRIMARY_ROUTE)
            ?.setGeoJson(GeoJsonBuilder.EMPTY_FEATURE_COLLECTION)
        style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_ALT_LABELS)
            ?.setGeoJson(GeoJsonBuilder.EMPTY_FEATURE_COLLECTION)
        style.getSourceAs<GeoJsonSource>(MapStyleConfig.SOURCE_DESTINATION)
            ?.setGeoJson(GeoJsonBuilder.EMPTY_FEATURE_COLLECTION)
    }

    fun onStyleReloaded() {
        registeredBadgeIds.clear()
    }

    private fun ensureDurationBadgeImage(
        style: Style,
        label: String,
        emphasized: Boolean
    ): String {
        val key = "${MapStyleConfig.IMAGE_ALT_BADGE_PREFIX}${if (emphasized) "emp" else "dim"}_${label.hashCode()}"
        if (registeredBadgeIds.contains(key) && style.getImage(key) != null) {
            return key
        }
        // Cap cached badge bitmaps to avoid unbounded native texture growth
        if (registeredBadgeIds.size >= 16) {
            val oldest = registeredBadgeIds.first()
            registeredBadgeIds.remove(oldest)
            runCatching { style.removeImage(oldest) }
        }
        val bmp = createDurationCalloutBitmap(label, emphasized)
        style.addImage(key, bmp)
        registeredBadgeIds.add(key)
        return key
    }

    private fun createDurationCalloutBitmap(label: String, emphasized: Boolean): Bitmap {
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 13f * density
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            color = if (emphasized) Color.parseColor("#0D47A1") else Color.parseColor("#455A64")
        }
        val textWidth = textPaint.measureText(label)
        val padH = 10f * density
        val padV = 6f * density
        val pointerH = 5f * density
        val width = (textWidth + padH * 2f).toInt().coerceAtLeast(1)
        val boxHeight = (textPaint.descent() - textPaint.ascent() + padV * 2f)
        val totalHeight = (boxHeight + pointerH + 2f * density).toInt().coerceAtLeast(1)

        val bitmap = Bitmap.createBitmap(width, totalHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val rect = RectF(1f * density, 1f * density, width - 1f * density, boxHeight)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (emphasized) Color.WHITE else Color.parseColor("#ECEFF1")
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * density
            color = if (emphasized) Color.parseColor("#1E88E5") else Color.parseColor("#90A4AE")
        }

        val radius = 8f * density
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        canvas.drawRoundRect(rect, radius, radius, strokePaint)

        // Small downward callout pointer
        val cx = width / 2f
        val pointer = Path().apply {
            moveTo(cx - 5f * density, boxHeight - 1f)
            lineTo(cx, boxHeight + pointerH)
            lineTo(cx + 5f * density, boxHeight - 1f)
            close()
        }
        canvas.drawPath(pointer, fillPaint)

        val baseline = rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, (width - textWidth) / 2f, baseline, textPaint)
        return bitmap
    }

    private fun createDestinationPinBitmap(): Bitmap {
        val w = (32f * density).toInt().coerceAtLeast(24)
        val h = (40f * density).toInt().coerceAtLeast(30)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val cx = w / 2f
        val r = w * 0.38f
        val cy = r + 2f * density

        val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#D32F2F")
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
            color = Color.WHITE
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }

        val path = Path().apply {
            moveTo(cx, h - 2f * density)
            lineTo(cx - r * 0.85f, cy + r * 0.45f)
            arcTo(RectF(cx - r, cy - r, cx + r, cy + r), 150f, 240f, false)
            close()
        }
        canvas.drawPath(path, pinPaint)
        canvas.drawPath(path, borderPaint)
        canvas.drawCircle(cx, cy, r * 0.38f, dotPaint)
        return bitmap
    }
}
