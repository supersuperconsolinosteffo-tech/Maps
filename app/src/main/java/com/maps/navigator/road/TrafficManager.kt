package com.maps.navigator.road

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.BoundedTtlCache
import com.maps.navigator.core.ErrorKind
import com.maps.navigator.core.HttpTransport
import com.maps.navigator.util.GeoPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.Locale

/** Five-level congestion scale rendered on the map. Colours are fixed in code. */
enum class TrafficSeverity(val colorHex: String) {
    FREE("#2E7D32"),
    SLOW("#FDD835"),
    HEAVY("#FB8C00"),
    SEVERE("#E53935"),
    EXTREME("#7F0000")
}

object TrafficSeverityClassifier {

    private const val STATIONARY_SPEED_KMH = 5.0

    /**
     * Classifies a segment by the ratio of live to free-flow speed. Returns `null` when
     * the inputs cannot support a classification, so nothing is drawn for unknown data.
     */
    fun classify(currentSpeedKmh: Double, freeFlowSpeedKmh: Double): TrafficSeverity? {
        if (!currentSpeedKmh.isFinite() || !freeFlowSpeedKmh.isFinite()) return null
        if (currentSpeedKmh < 0.0 || freeFlowSpeedKmh <= 0.0) return null
        val ratio = (currentSpeedKmh / freeFlowSpeedKmh).coerceIn(0.0, 1.0)
        return when {
            currentSpeedKmh <= STATIONARY_SPEED_KMH || ratio <= 0.2 -> TrafficSeverity.EXTREME
            ratio < 0.4 -> TrafficSeverity.SEVERE
            ratio < 0.6 -> TrafficSeverity.HEAVY
            ratio < 0.8 -> TrafficSeverity.SLOW
            else -> TrafficSeverity.FREE
        }
    }
}

/** One road segment returned by the traffic service, ready for rendering. */
data class TrafficSegment(
    val severity: TrafficSeverity,
    val coordinates: List<GeoPoint>,
    val currentSpeedKmh: Double,
    val freeFlowSpeedKmh: Double
)

/**
 * Parses TomTom Traffic Flow Segment Data (JSON). Returns `null` for closed roads, low-confidence
 * estimates, or malformed payloads, so only trustworthy live data reaches the map.
 */
object TrafficFlowParser {

    fun parse(json: String, minConfidence: Double): TrafficSegment? {
        val root = try {
            JSONObject(json)
        } catch (_: Exception) {
            return null
        }
        val flow = root.optJSONObject("flowSegmentData") ?: return null
        if (flow.optBoolean("roadClosure", false)) return null

        val confidence = flow.optDouble("confidence", Double.NaN)
        if (confidence.isFinite() && confidence < minConfidence) return null

        val current = flow.optDouble("currentSpeed", Double.NaN)
        val freeFlow = flow.optDouble("freeFlowSpeed", Double.NaN)
        val severity = TrafficSeverityClassifier.classify(current, freeFlow) ?: return null

        val coords = flow.optJSONObject("coordinates")?.optJSONArray("coordinate") ?: return null
        val points = ArrayList<GeoPoint>(coords.length())
        for (i in 0 until coords.length()) {
            val c = coords.optJSONObject(i) ?: continue
            val p = GeoPoint(c.optDouble("latitude", Double.NaN), c.optDouble("longitude", Double.NaN))
            if (p.isValid) points += p
        }
        if (points.size < 2) return null
        return TrafficSegment(severity, points, current, freeFlow)
    }
}

/** Persistent key/value access used by the daily request budget (SharedPreferences in production). */
interface KeyValueStore {
    fun getLong(key: String, default: Long): Long
    fun putLong(key: String, value: Long)
}

/**
 * Caps paid-API usage per UTC day, so the free monthly allowance is not exhausted by
 * accident. Attempts count even when they fail, which is the conservative choice.
 */
class TrafficRequestBudget(
    private val store: KeyValueStore,
    private val dailyLimit: () -> Int,
    private val clock: () -> Long = System::currentTimeMillis
) {
    fun tryConsume(): Boolean {
        val today = clock() / DAY_MS
        if (store.getLong(KEY_DAY, -1L) != today) {
            store.putLong(KEY_DAY, today)
            store.putLong(KEY_COUNT, 0L)
        }
        val used = store.getLong(KEY_COUNT, 0L)
        if (used >= dailyLimit()) return false
        store.putLong(KEY_COUNT, used + 1)
        return true
    }

    fun usedToday(): Long {
        val today = clock() / DAY_MS
        return if (store.getLong(KEY_DAY, -1L) == today) store.getLong(KEY_COUNT, 0L) else 0L
    }

    companion object {
        private const val DAY_MS = 86_400_000L
        private const val KEY_DAY = "traffic_budget_day"
        private const val KEY_COUNT = "traffic_budget_count"
    }
}

enum class TrafficServiceStatus {
    DISABLED,
    NOT_CONFIGURED,
    READY,
    OFFLINE,
    RATE_LIMITED,
    INVALID_KEY,
    BUDGET_EXHAUSTED
}

/**
 * Samples live traffic for points on the route ahead or across the viewport.
 *
 * - Results are cached per sample point and expire after [AppConfig.trafficCacheTtlMs];
 *   expired responses are never displayed.
 * - Invalid key (403), rate limiting (429) and network failures stop requests for a
 *   backoff window instead of retrying in a loop.
 * - Each [refresh] replaces the published segment set, so stale segments disappear.
 */
class TrafficManager(
    private val httpTransport: HttpTransport,
    private val configProvider: () -> AppConfig,
    private val budget: TrafficRequestBudget,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private class Entry(val segment: TrafficSegment?)

    private val cache = BoundedTtlCache<String, Entry>(
        maxEntries = MAX_CACHE_ENTRIES,
        ttlMs = { configProvider().trafficCacheTtlMs },
        clock = clock
    )

    private var blockedUntilMs = 0L
    private var blockedStatus = TrafficServiceStatus.OFFLINE

    private val _status = MutableStateFlow(
        if (configProvider().tomTomApiKey.isBlank()) {
            TrafficServiceStatus.NOT_CONFIGURED
        } else {
            TrafficServiceStatus.READY
        }
    )
    val status: StateFlow<TrafficServiceStatus> = _status.asStateFlow()

    private val _segments = MutableStateFlow<List<TrafficSegment>>(emptyList())
    val segments: StateFlow<List<TrafficSegment>> = _segments.asStateFlow()

    val isConfigured: Boolean
        get() = configProvider().tomTomApiKey.isNotBlank()

    /**
     * Ensures the [samples] have fresh data where possible and publishes the resulting
     * segments. Returns the number of network requests that were actually performed.
     */
    suspend fun refresh(samples: List<GeoPoint>): Int {
        val cfg = configProvider()
        if (cfg.tomTomApiKey.isBlank()) {
            _status.value = TrafficServiceStatus.NOT_CONFIGURED
            _segments.value = emptyList()
            return 0
        }
        val keys = samples.filter { it.isValid }.map { sampleKey(it) to it }.distinctBy { it.first }

        var requests = 0
        var stopped = false
        for ((key, point) in keys) {
            if (cache.contains(key)) continue
            if (clock() < blockedUntilMs) {
                _status.value = blockedStatus
                stopped = true
                break
            }
            if (!budget.tryConsume()) {
                _status.value = TrafficServiceStatus.BUDGET_EXHAUSTED
                stopped = true
                break
            }
            requests++
            when (val result = fetchFlow(point, cfg)) {
                is AppResult.Success -> {
                    cache.put(key, Entry(TrafficFlowParser.parse(result.data, cfg.trafficMinConfidence)))
                    _status.value = TrafficServiceStatus.READY
                }
                is AppResult.Error -> {
                    when (result.httpCode) {
                        403, 401 -> block(TrafficServiceStatus.INVALID_KEY, Long.MAX_VALUE)
                        429 -> block(TrafficServiceStatus.RATE_LIMITED, cfg.trafficBackoffRateLimitedMs)
                        else -> block(TrafficServiceStatus.OFFLINE, cfg.trafficBackoffOfflineMs)
                    }
                    stopped = true
                    break
                }
            }
        }

        if (!stopped) _status.value = TrafficServiceStatus.READY
        _segments.value = keys.mapNotNull { (key, _) -> cache.get(key)?.segment }
            .distinctBy { segmentIdentity(it) }
        return requests
    }

    /** Stops publishing segments (used when the layer is disabled). Cached data is retained until it expires. */
    fun clearSegments() {
        _segments.value = emptyList()
    }

    /** Clears expired and cached data and the backoff window (used when the key changes). */
    fun reset() {
        cache.clear()
        blockedUntilMs = 0L
        _segments.value = emptyList()
        _status.value = if (isConfigured) TrafficServiceStatus.READY else TrafficServiceStatus.NOT_CONFIGURED
    }

    private fun block(status: TrafficServiceStatus, durationMs: Long) {
        blockedStatus = status
        blockedUntilMs = if (durationMs == Long.MAX_VALUE) Long.MAX_VALUE else clock() + durationMs
        _status.value = status
    }

    private suspend fun fetchFlow(point: GeoPoint, cfg: AppConfig): AppResult<String> {
        val url = String.format(
            Locale.US,
            "%s/%d/json?point=%.5f,%.5f&unit=KMPH&key=%s",
            cfg.tomTomFlowBaseUrl,
            FLOW_ZOOM,
            point.latitude,
            point.longitude,
            cfg.tomTomApiKey
        )
        return when (val result = httpTransport.get(url)) {
            is AppResult.Error -> result
            is AppResult.Success -> when (result.data.statusCode) {
                in 200..299 -> AppResult.Success(result.data.body)
                401, 403 -> AppResult.Error(
                    kind = ErrorKind.PERMISSION_DENIED,
                    userMessage = "Chiave traffico non valida.",
                    httpCode = result.data.statusCode
                )
                429 -> AppResult.Error(
                    kind = ErrorKind.RATE_LIMITED,
                    userMessage = "Limite richieste traffico raggiunto.",
                    httpCode = 429
                )
                else -> AppResult.Error(
                    kind = ErrorKind.SERVER_ERROR,
                    userMessage = "Servizio traffico non disponibile.",
                    httpCode = result.data.statusCode
                )
            }
        }
    }

    companion object {
        private const val FLOW_ZOOM = 10
        private const val MAX_CACHE_ENTRIES = 300

        /** Points closer than ~110 m share a cache entry, so repeated refreshes reuse data. */
        fun sampleKey(point: GeoPoint): String =
            String.format(Locale.US, "%.3f,%.3f", point.latitude, point.longitude)

        /** Adjacent samples can return the same road segment; identify it by its first vertex. */
        fun segmentIdentity(segment: TrafficSegment): String {
            val first = segment.coordinates.first()
            return String.format(Locale.US, "%.5f,%.5f", first.latitude, first.longitude)
        }
    }
}
