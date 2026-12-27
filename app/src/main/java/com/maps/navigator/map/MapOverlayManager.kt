package com.maps.navigator.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.maps.navigator.road.HazardSelection
import com.maps.navigator.road.RoadFeatureKind
import com.maps.navigator.road.RoadLayerSettings
import com.maps.navigator.road.RoadOverlayGeoJson
import com.maps.navigator.road.RoadOverlayPayload
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.maps.Style
import org.maplibre.geojson.Feature

/**
 * Owns the traffic, speed-camera, and traffic-signal sources and layers on a loaded [Style].
 *
 * - Sources and layers are created once per style and afterwards only their data or
 *   visibility is updated, so the map does not churn GPU resources on every refresh.
 * - Layers are added before the route layers, so the route always draws above all overlays.
 * - Camera and signal points are clustered at low zoom and shown individually at higher zoom.
 */
class MapOverlayManager(context: Context) {

    private val density = context.resources.displayMetrics.density.coerceAtLeast(1f)

    private var lastPayload: RoadOverlayPayload = RoadOverlayPayload.EMPTY
    private var lastLayers: RoadLayerSettings = RoadLayerSettings()

    fun ensureInitialized(style: Style) {
        if (style.getSourceAs<GeoJsonSource>(SOURCE_TRAFFIC) == null) {
            style.addSource(GeoJsonSource(SOURCE_TRAFFIC, RoadOverlayPayload.EMPTY_COLLECTION))
        }
        if (style.getSourceAs<GeoJsonSource>(SOURCE_POIS) == null) {
            val options = GeoJsonOptions()
                .withCluster(true)
                .withClusterMaxZoom(CLUSTER_MAX_ZOOM)
                .withClusterRadius(CLUSTER_RADIUS_PX)
            style.addSource(GeoJsonSource(SOURCE_POIS, RoadOverlayPayload.EMPTY_COLLECTION, options))
        }
        if (style.getImage(IMAGE_CAMERA) == null) {
            style.addImage(IMAGE_CAMERA, createCameraBitmap())
        }
        if (style.getImage(IMAGE_SIGNAL) == null) {
            style.addImage(IMAGE_SIGNAL, createSignalBitmap())
        }

        // Bottom-to-top: traffic, clusters, cameras, signals. Route layers are added later and sit above.
        if (style.getLayer(LAYER_TRAFFIC) == null) {
            style.addLayer(
                LineLayer(LAYER_TRAFFIC, SOURCE_TRAFFIC).withProperties(
                    PropertyFactory.lineColor(Expression.get(RoadOverlayGeoJson.PROP_COLOR)),
                    PropertyFactory.lineWidth(TRAFFIC_LINE_WIDTH),
                    PropertyFactory.lineOpacity(0.85f),
                    PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                )
            )
        }
        if (style.getLayer(LAYER_CLUSTERS) == null) {
            val clusters = CircleLayer(LAYER_CLUSTERS, SOURCE_POIS).withProperties(
                PropertyFactory.circleColor(Color.parseColor("#1565C0")),
                PropertyFactory.circleRadius(CLUSTER_RADIUS_DP * density),
                PropertyFactory.circleStrokeColor(Color.WHITE),
                PropertyFactory.circleStrokeWidth(2f)
            )
            clusters.setFilter(Expression.has(POINT_COUNT))
            style.addLayer(clusters)
        }
        if (style.getLayer(LAYER_CAMERAS) == null) {
            val cameras = SymbolLayer(LAYER_CAMERAS, SOURCE_POIS).withProperties(
                PropertyFactory.iconImage(IMAGE_CAMERA),
                PropertyFactory.iconAllowOverlap(false),
                PropertyFactory.iconIgnorePlacement(false)
            )
            cameras.setFilter(individualPoiFilter(RoadOverlayGeoJson.KIND_CAMERA))
            cameras.setMinZoom(CAMERA_MIN_ZOOM)
            style.addLayer(cameras)
        }
        if (style.getLayer(LAYER_SIGNALS) == null) {
            val signals = SymbolLayer(LAYER_SIGNALS, SOURCE_POIS).withProperties(
                PropertyFactory.iconImage(IMAGE_SIGNAL),
                PropertyFactory.iconAllowOverlap(false),
                PropertyFactory.iconIgnorePlacement(false)
            )
            signals.setFilter(individualPoiFilter(RoadOverlayGeoJson.KIND_SIGNAL))
            signals.setMinZoom(SIGNAL_MIN_ZOOM)
            style.addLayer(signals)
        }
        applyCurrent(style)
    }

    /** Stores the latest payload; it is applied immediately if a style is loaded and again after every style reload. */
    fun update(payload: RoadOverlayPayload, layers: RoadLayerSettings, style: Style?) {
        lastPayload = payload
        lastLayers = layers
        if (style != null && style.isFullyLoaded) applyCurrent(style)
    }

    /** Applies the stored payload and layer visibility to [style] (idempotent). */
    fun applyCurrent(style: Style) {
        val trafficSource = style.getSourceAs<GeoJsonSource>(SOURCE_TRAFFIC)
        val poiSource = style.getSourceAs<GeoJsonSource>(SOURCE_POIS)
        // Disabled layers receive an empty collection, which releases their geometry.
        trafficSource?.setGeoJson(if (lastLayers.trafficEnabled) lastPayload.trafficGeoJson else RoadOverlayPayload.EMPTY_COLLECTION)
        poiSource?.setGeoJson(if (lastLayers.poisEnabled) lastPayload.poiGeoJson else RoadOverlayPayload.EMPTY_COLLECTION)

        setVisible(style, LAYER_TRAFFIC, lastLayers.trafficEnabled)
        setVisible(style, LAYER_CLUSTERS, lastLayers.poisEnabled)
        setVisible(style, LAYER_CAMERAS, lastLayers.speedCamerasEnabled)
        setVisible(style, LAYER_SIGNALS, lastLayers.trafficLightsEnabled)
    }

    /** Builds a selection label from the features under the tap, or `null` when none is a camera or signal. */
    fun selectionFrom(features: List<Feature>): HazardSelection? {
        val feature = features.firstOrNull { it.hasProperty(RoadOverlayGeoJson.PROP_KIND) } ?: return null
        val kind = when (feature.getStringProperty(RoadOverlayGeoJson.PROP_KIND)) {
            RoadOverlayGeoJson.KIND_CAMERA -> RoadFeatureKind.SPEED_CAMERA
            RoadOverlayGeoJson.KIND_SIGNAL -> RoadFeatureKind.TRAFFIC_SIGNAL
            else -> return null
        }
        val name = if (feature.hasProperty(RoadOverlayGeoJson.PROP_NAME)) {
            feature.getStringProperty(RoadOverlayGeoJson.PROP_NAME)
        } else {
            null
        }
        val direction = if (feature.hasProperty(RoadOverlayGeoJson.PROP_DIRECTION)) {
            feature.getNumberProperty(RoadOverlayGeoJson.PROP_DIRECTION)?.toFloat()
        } else {
            null
        }
        return RoadOverlayGeoJson.describe(kind, name, direction)
    }

    private fun setVisible(style: Style, layerId: String, visible: Boolean) {
        style.getLayer(layerId)?.setProperties(
            PropertyFactory.visibility(if (visible) Property.VISIBLE else Property.NONE)
        )
    }

    private fun individualPoiFilter(kind: String): Expression = Expression.all(
        Expression.not(Expression.has(POINT_COUNT)),
        Expression.eq(Expression.get(RoadOverlayGeoJson.PROP_KIND), Expression.literal(kind))
    )

    private fun createCameraBitmap(): Bitmap {
        val size = (ICON_DP * density).toInt().coerceAtLeast(24)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val s = size.toFloat()
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#B71C1C") }
        canvas.drawRoundRect(RectF(s * 0.04f, s * 0.04f, s * 0.96f, s * 0.96f), s * 0.22f, s * 0.22f, bg)
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        // Camera body with a lens bump on top
        canvas.drawRoundRect(RectF(s * 0.20f, s * 0.36f, s * 0.80f, s * 0.72f), s * 0.06f, s * 0.06f, white)
        canvas.drawRect(RectF(s * 0.36f, s * 0.26f, s * 0.60f, s * 0.38f), white)
        val lens = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#B71C1C") }
        canvas.drawCircle(s * 0.50f, s * 0.54f, s * 0.11f, lens)
        return bitmap
    }

    private fun createSignalBitmap(): Bitmap {
        val size = (ICON_DP * density).toInt().coerceAtLeast(24)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val s = size.toFloat()
        val body = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#212121") }
        canvas.drawRoundRect(RectF(s * 0.28f, s * 0.04f, s * 0.72f, s * 0.96f), s * 0.12f, s * 0.12f, body)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.parseColor("#E53935")
        canvas.drawCircle(s * 0.50f, s * 0.20f, s * 0.09f, paint)
        paint.color = Color.parseColor("#FDD835")
        canvas.drawCircle(s * 0.50f, s * 0.50f, s * 0.09f, paint)
        paint.color = Color.parseColor("#43A047")
        canvas.drawCircle(s * 0.50f, s * 0.80f, s * 0.09f, paint)
        return bitmap
    }

    companion object {
        const val SOURCE_TRAFFIC = "road-source-traffic"
        const val SOURCE_POIS = "road-source-pois"
        const val LAYER_TRAFFIC = "road-layer-traffic"
        const val LAYER_CLUSTERS = "road-layer-poi-clusters"
        const val LAYER_CAMERAS = "road-layer-speed-cameras"
        const val LAYER_SIGNALS = "road-layer-traffic-signals"
        const val IMAGE_CAMERA = "road-icon-speed-camera"
        const val IMAGE_SIGNAL = "road-icon-traffic-signal"

        private const val POINT_COUNT = "point_count"
        private const val CLUSTER_MAX_ZOOM = 14
        private const val CLUSTER_RADIUS_PX = 42
        private const val CLUSTER_RADIUS_DP = 16f
        private const val ICON_DP = 30f
        private const val TRAFFIC_LINE_WIDTH = 5.5f
        private const val CAMERA_MIN_ZOOM = 11f
        private const val SIGNAL_MIN_ZOOM = 14f
    }
}
