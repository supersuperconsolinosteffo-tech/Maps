package com.maps.navigator.search

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.ErrorKind
import com.maps.navigator.core.HttpTransport
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.GeoUtils
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Optional interchangeable Nominatim provider strictly for explicit single-shot
 * searches (e.g., pressing Search/Enter when the primary provider is unavailable).
 *
 * Enforces Nominatim's usage policy:
 * - [supportsAutocomplete] is FALSE (never invoked during keystroke autocomplete).
 * - Enforces >= 1100 ms minimum spacing between requests.
 * - Sends explicit application User-Agent and Italian language header.
 */
class NominatimSingleSearchClient(
    private val httpTransport: HttpTransport,
    private val configProvider: () -> AppConfig
) : GeocodingProvider {

    override val supportsAutocomplete: Boolean = false

    private val rateLimitMutex = Mutex()
    private var lastRequestTimestampMs: Long = 0L

    override suspend fun search(
        query: String,
        biasLocation: GeoPoint?,
        limit: Int,
        languageCode: String
    ): AppResult<List<SearchResult>> {
        val trimmed = query.trim()
        if (trimmed.length < 3) return AppResult.Success(emptyList())

        return rateLimitMutex.withLock {
            val now = System.currentTimeMillis()
            val elapsed = now - lastRequestTimestampMs
            if (elapsed in 0..MIN_INTERVAL_MS) {
                kotlinx.coroutines.delay(MIN_INTERVAL_MS - elapsed)
            }
            lastRequestTimestampMs = System.currentTimeMillis()

            val cfg = configProvider()
            val encoded = URLEncoder.encode(trimmed, StandardCharsets.UTF_8.name())
            val clampedLimit = limit.coerceIn(1, 6)
            val url = "${cfg.nominatimSearchUrl}?q=$encoded&format=jsonv2&addressdetails=1&limit=$clampedLimit&accept-language=$languageCode"
            val result = httpTransport.get(
                url = url,
                headers = mapOf("Accept-Language" to "it-IT,it;q=0.9"),
                connectTimeoutMs = cfg.httpConnectTimeoutMs,
                readTimeoutMs = cfg.httpReadTimeoutMs
            )

            when (result) {
                is AppResult.Error -> result
                is AppResult.Success -> {
                    if (result.data.statusCode !in 200..299) {
                        AppResult.Error(
                            kind = ErrorKind.SERVER_ERROR,
                            userMessage = "Servizio di ricerca non disponibile.",
                            httpCode = result.data.statusCode
                        )
                    } else {
                        parseNominatimJson(result.data.body, biasLocation)
                    }
                }
            }
        }
    }

    private fun parseNominatimJson(
        body: String,
        biasLocation: GeoPoint?
    ): AppResult<List<SearchResult>> {
        return try {
            val array = JSONArray(body)
            val list = ArrayList<SearchResult>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val lat = obj.optString("lat").toDoubleOrNull() ?: continue
                val lon = obj.optString("lon").toDoubleOrNull() ?: continue
                if (!GeoUtils.isValidCoordinate(lat, lon)) continue

                val displayName = obj.optString("display_name", "").trim()
                if (displayName.isEmpty()) continue
                val parts = displayName.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                val title = obj.optString("name", "").trim().ifEmpty { parts.firstOrNull().orEmpty() }
                val subtitle = parts.drop(1).take(3).joinToString(", ")
                val address = obj.optJSONObject("address")
                val city = address?.optString("city")?.ifEmpty {
                    address.optString("town").ifEmpty { address.optString("village") }
                }?.ifEmpty { null }

                val dist = if (biasLocation != null && biasLocation.isValid) {
                    GeoUtils.haversineDistanceMeters(biasLocation, GeoPoint(lat, lon))
                } else {
                    null
                }

                list.add(
                    SearchResult(
                        id = "nominatim_${obj.optLong("place_id", i.toLong())}",
                        title = title,
                        subtitle = subtitle,
                        city = city,
                        street = address?.optString("road")?.ifEmpty { null },
                        houseNumber = address?.optString("house_number")?.ifEmpty { null },
                        postcode = address?.optString("postcode")?.ifEmpty { null },
                        country = address?.optString("country")?.ifEmpty { null },
                        categoryLabel = obj.optString("type", "").ifEmpty { null },
                        latitude = lat,
                        longitude = lon,
                        distanceFromUserMeters = dist
                    )
                )
            }
            AppResult.Success(list)
        } catch (e: JSONException) {
            AppResult.Error(
                kind = ErrorKind.INVALID_RESPONSE,
                userMessage = "Risposta non valida dal servizio di geocodifica.",
                cause = e
            )
        }
    }

    companion object {
        private const val MIN_INTERVAL_MS = 1_100L
    }
}

/**
 * Coordinates autocomplete queries with bounded in-memory LRU caching and recent
 * destination history to minimize redundant network requests and RAM usage.
 */
class SearchRepository(
    private val autocompleteProvider: GeocodingProvider,
    private val explicitSearchFallbackProvider: GeocodingProvider? = null,
    private val configProvider: () -> AppConfig
) {
    private val cacheLock = Any()
    private val queryCache = object : LinkedHashMap<String, List<SearchResult>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SearchResult>>?): Boolean {
            return size > configProvider().searchCacheMaxEntries
        }
    }

    private val recentSelections = ArrayDeque<SearchResult>(MAX_RECENT_SELECTIONS)

    suspend fun autocomplete(
        rawQuery: String,
        userLocation: GeoPoint?
    ): AppResult<List<SearchResult>> {
        val cfg = configProvider()
        val normalized = rawQuery.trim().replace(WHITESPACE_REGEX, " ")
        if (normalized.length < cfg.searchMinQueryLength) {
            return AppResult.Success(emptyList())
        }

        val cacheKey = buildCacheKey(normalized, userLocation)
        synchronized(cacheLock) {
            queryCache[cacheKey]?.let { cached ->
                return AppResult.Success(cached)
            }
        }

        val result = autocompleteProvider.search(
            query = normalized,
            biasLocation = userLocation,
            limit = cfg.searchMaxResults,
            languageCode = "it"
        )

        if (result is AppResult.Success && result.data.isNotEmpty()) {
            synchronized(cacheLock) {
                queryCache[cacheKey] = result.data
            }
        }
        return result
    }

    /**
     * Explicit single-shot search initiated when user presses the keyboard Search action.
     * Uses Photon first and optionally falls back to Nominatim if Photon is unreachable.
     */
    suspend fun explicitSearch(
        rawQuery: String,
        userLocation: GeoPoint?
    ): AppResult<List<SearchResult>> {
        val primary = autocomplete(rawQuery, userLocation)
        if (primary is AppResult.Success && primary.data.isNotEmpty()) {
            return primary
        }
        val fallback = explicitSearchFallbackProvider ?: return primary
        if (rawQuery.trim().length < 3) return primary
        return fallback.search(
            query = rawQuery.trim(),
            biasLocation = userLocation,
            limit = configProvider().searchMaxResults,
            languageCode = "it"
        )
    }

    fun recordSelection(item: SearchResult) {
        synchronized(cacheLock) {
            recentSelections.removeAll { it.id == item.id || it.fullLabel == item.fullLabel }
            recentSelections.addFirst(item)
            while (recentSelections.size > MAX_RECENT_SELECTIONS) {
                recentSelections.removeLast()
            }
        }
    }

    fun getRecentSelections(): List<SearchResult> = synchronized(cacheLock) {
        recentSelections.toList()
    }

    fun clearCache() {
        synchronized(cacheLock) {
            queryCache.clear()
        }
    }

    private fun buildCacheKey(normalizedQuery: String, bias: GeoPoint?): String {
        val lowered = normalizedQuery.lowercase(Locale.ROOT)
        // Quantize bias to ~5 km grid (~0.05 deg) so minor GPS drift still hits cache
        return if (bias != null && bias.isValid) {
            val latBucket = (bias.latitude * 20.0).toInt()
            val lonBucket = (bias.longitude * 20.0).toInt()
            "$lowered@$latBucket:$lonBucket"
        } else {
            "$lowered@nobias"
        }
    }

    companion object {
        private const val MAX_RECENT_SELECTIONS = 8
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
