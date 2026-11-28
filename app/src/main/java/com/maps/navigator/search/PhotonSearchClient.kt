package com.maps.navigator.search

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.ErrorKind
import com.maps.navigator.core.HttpTransport
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.GeoUtils
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Photon (Komoot OpenStreetMap geocoder) client for responsive address, street + house number,
 * city, and POI autocomplete.
 *
 * Respects Photon's public server language support (`default`, `en`, `de`, `fr`) so Italian
 * queries return local Italian OSM names without triggering HTTP 400 on `photon.komoot.io`,
 * while also handling custom self-hosted Photon servers that support `lang=it`.
 */
class PhotonSearchClient(
    private val httpTransport: HttpTransport,
    private val configProvider: () -> AppConfig
) : GeocodingProvider {

    override val supportsAutocomplete: Boolean = true

    override suspend fun search(
        query: String,
        biasLocation: GeoPoint?,
        limit: Int,
        languageCode: String
    ): AppResult<List<SearchResult>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return AppResult.Success(emptyList())
        }

        val cfg = configProvider()
        val clampedLimit = limit.coerceIn(1, 10)
        val resolvedLang = resolvePhotonLangParam(cfg.photonBaseUrl, languageCode)
        val url = buildUrl(
            baseUrl = cfg.photonBaseUrl,
            query = trimmed,
            biasLocation = biasLocation,
            limit = clampedLimit,
            photonLang = resolvedLang
        )

        val headers = mapOf("Accept-Language" to "it-IT,it;q=0.9,en;q=0.6")
        val responseResult = httpTransport.get(
            url = url,
            headers = headers,
            connectTimeoutMs = cfg.httpConnectTimeoutMs,
            readTimeoutMs = cfg.httpReadTimeoutMs
        )

        return when (responseResult) {
            is AppResult.Error -> responseResult
            is AppResult.Success -> {
                val res = responseResult.data
                // Automatic fallback if a custom server rejects a language parameter with HTTP 400
                if (res.statusCode == 400 && resolvedLang != null &&
                    res.body.contains("language", ignoreCase = true)
                ) {
                    val fallbackUrl = buildUrl(
                        baseUrl = cfg.photonBaseUrl,
                        query = trimmed,
                        biasLocation = biasLocation,
                        limit = clampedLimit,
                        photonLang = null
                    )
                    when (val retry = httpTransport.get(fallbackUrl, headers, cfg.httpConnectTimeoutMs, cfg.httpReadTimeoutMs)) {
                        is AppResult.Error -> retry
                        is AppResult.Success -> handleHttpPayload(retry.data.statusCode, retry.data.body, biasLocation, clampedLimit)
                    }
                } else {
                    handleHttpPayload(res.statusCode, res.body, biasLocation, clampedLimit)
                }
            }
        }
    }

    private fun handleHttpPayload(
        statusCode: Int,
        body: String,
        biasLocation: GeoPoint?,
        limit: Int
    ): AppResult<List<SearchResult>> {
        if (statusCode == 429) {
            return AppResult.Error(
                kind = ErrorKind.RATE_LIMITED,
                userMessage = "Troppe ricerche ravvicinate. Riprova tra qualche istante.",
                httpCode = statusCode
            )
        }
        if (statusCode !in 200..299) {
            return AppResult.Error(
                kind = ErrorKind.SERVER_ERROR,
                userMessage = "Servizio di ricerca indirizzi temporaneamente non disponibile.",
                httpCode = statusCode
            )
        }
        return parseGeoJsonResponse(body, biasLocation, limit)
    }

    internal fun parseGeoJsonResponse(
        rawJson: String,
        biasLocation: GeoPoint? = null,
        limit: Int = 6
    ): AppResult<List<SearchResult>> {
        if (rawJson.isBlank()) {
            return AppResult.Error(
                kind = ErrorKind.INVALID_RESPONSE,
                userMessage = "Risposta vuota dal servizio di ricerca."
            )
        }

        return try {
            val root = JSONObject(rawJson)
            val features = root.optJSONArray("features")
                ?: return AppResult.Success(emptyList())

            val results = ArrayList<SearchResult>(minOf(features.length(), limit))
            val seenKeys = HashSet<String>()

            for (i in 0 until features.length()) {
                if (results.size >= limit) break
                val feature = features.optJSONObject(i) ?: continue
                val geometry = feature.optJSONObject("geometry") ?: continue
                val coords = geometry.optJSONArray("coordinates") ?: continue
                if (coords.length() < 2) continue

                val lon = coords.optDouble(0, Double.NaN)
                val lat = coords.optDouble(1, Double.NaN)
                if (!GeoUtils.isValidCoordinate(lat, lon)) continue

                val props = feature.optJSONObject("properties") ?: JSONObject()
                val name = props.optCleanString("name")
                val street = props.optCleanString("street")
                val houseNumber = props.optCleanString("housenumber")
                val postcode = props.optCleanString("postcode")
                val city = props.optCleanString("city")
                    ?: props.optCleanString("town")
                    ?: props.optCleanString("village")
                    ?: props.optCleanString("municipality")
                    ?: props.optCleanString("locality")
                val county = props.optCleanString("county")
                val state = props.optCleanString("state")
                val country = props.optCleanString("country")
                val osmKey = props.optCleanString("osm_key")
                val osmValue = props.optCleanString("osm_value")
                val osmId = props.opt("osm_id")?.toString().orEmpty()

                val streetWithNumber = buildStreetLine(street, houseNumber)
                val title = when {
                    !name.isNullOrBlank() && !streetWithNumber.isNullOrBlank() &&
                        name.equals(street, ignoreCase = true) -> streetWithNumber
                    !name.isNullOrBlank() -> name
                    !streetWithNumber.isNullOrBlank() -> streetWithNumber
                    !city.isNullOrBlank() -> city
                    else -> continue
                }

                val subtitleParts = ArrayList<String>(4)
                if (!streetWithNumber.isNullOrBlank() &&
                    !title.equals(streetWithNumber, ignoreCase = true)
                ) {
                    subtitleParts.add(streetWithNumber)
                }
                if (!city.isNullOrBlank() && !title.equals(city, ignoreCase = true)) {
                    val cityWithZip = if (!postcode.isNullOrBlank()) "$postcode $city" else city
                    subtitleParts.add(cityWithZip)
                } else if (!county.isNullOrBlank() && !title.equals(county, ignoreCase = true)) {
                    subtitleParts.add(county)
                }
                if (!state.isNullOrBlank() && subtitleParts.size < 2 && !title.equals(state, ignoreCase = true)) {
                    subtitleParts.add(state)
                }
                if (!country.isNullOrBlank() && !country.equals("Italia", ignoreCase = true) &&
                    !country.equals("Italy", ignoreCase = true)
                ) {
                    subtitleParts.add(country)
                } else if (!country.isNullOrBlank() && subtitleParts.isEmpty()) {
                    subtitleParts.add("Italia")
                }

                val subtitle = subtitleParts.joinToString(", ")
                val dedupKey = "${title.lowercase(Locale.ROOT)}|${subtitle.lowercase(Locale.ROOT)}|" +
                    "${(lat * 1000).toInt()}|${(lon * 1000).toInt()}"
                if (!seenKeys.add(dedupKey)) continue

                val distFromUser = if (biasLocation != null && biasLocation.isValid) {
                    GeoUtils.haversineDistanceMeters(
                        biasLocation.latitude,
                        biasLocation.longitude,
                        lat,
                        lon
                    ).takeIf { it.isFinite() }
                } else {
                    null
                }

                val id = if (osmId.isNotEmpty()) {
                    "photon_${osmKey.orEmpty()}_${osmId}_$i"
                } else {
                    "photon_${i}_${lat}_$lon"
                }

                results.add(
                    SearchResult(
                        id = id,
                        title = title,
                        subtitle = subtitle,
                        city = city,
                        street = street,
                        houseNumber = houseNumber,
                        postcode = postcode,
                        country = if (country.equals("Italy", ignoreCase = true)) "Italia" else country,
                        categoryLabel = translateOsmCategoryToItalian(osmKey, osmValue),
                        latitude = lat,
                        longitude = lon,
                        distanceFromUserMeters = distFromUser
                    )
                )
            }

            AppResult.Success(results)
        } catch (je: JSONException) {
            AppResult.Error(
                kind = ErrorKind.INVALID_RESPONSE,
                userMessage = "Impossibile interpretare i risultati della ricerca.",
                cause = je
            )
        }
    }

    private fun resolvePhotonLangParam(baseUrl: String, requestedLang: String): String? {
        val normalized = requestedLang.lowercase(Locale.ROOT).trim()
        val isPublicKomoot = baseUrl.contains("photon.komoot.io", ignoreCase = true)
        return when {
            normalized in PUBLIC_PHOTON_SUPPORTED_LANGS -> normalized
            isPublicKomoot -> "default"
            normalized.isNotEmpty() -> normalized
            else -> null
        }
    }

    private fun buildUrl(
        baseUrl: String,
        query: String,
        biasLocation: GeoPoint?,
        limit: Int,
        photonLang: String?
    ): String {
        val cleanBase = if (baseUrl.endsWith("?") || baseUrl.endsWith("&")) {
            baseUrl
        } else if (baseUrl.contains("?")) {
            "$baseUrl&"
        } else if (baseUrl.endsWith("/")) {
            "$baseUrl?"
        } else {
            "$baseUrl/?"
        }
        val encodedQuery = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        val sb = StringBuilder(cleanBase)
        sb.append("q=").append(encodedQuery)
        sb.append("&limit=").append(limit)
        if (!photonLang.isNullOrBlank()) {
            sb.append("&lang=").append(URLEncoder.encode(photonLang, StandardCharsets.UTF_8.name()))
        }
        if (biasLocation != null && biasLocation.isValid) {
            sb.append("&lat=").append(String.format(Locale.US, "%.5f", biasLocation.latitude))
            sb.append("&lon=").append(String.format(Locale.US, "%.5f", biasLocation.longitude))
        }
        return sb.toString()
    }

    private fun buildStreetLine(street: String?, houseNumber: String?): String? {
        if (street.isNullOrBlank()) return null
        return if (houseNumber.isNullOrBlank()) street else "$street $houseNumber"
    }

    private fun translateOsmCategoryToItalian(osmKey: String?, osmValue: String?): String? {
        return when (osmValue?.lowercase(Locale.ROOT)) {
            "city", "town" -> "Città"
            "village", "hamlet" -> "Località"
            "house", "residential", "apartments" -> "Indirizzo"
            "restaurant" -> "Ristorante"
            "cafe", "bar" -> "Bar / Caffè"
            "pharmacy" -> "Farmacia"
            "hospital", "clinic" -> "Ospedale"
            "fuel", "charging_station" -> "Stazione di servizio"
            "parking" -> "Parcheggio"
            "station", "halt", "subway_entrance" -> "Stazione"
            "aerodrome", "airport" -> "Aeroporto"
            "hotel", "guest_house" -> "Hotel"
            "supermarket", "convenience" -> "Supermercato"
            "school", "university" -> "Istruzione"
            "museum", "attraction" -> "Punto di interesse"
            else -> when (osmKey?.lowercase(Locale.ROOT)) {
                "highway" -> "Strada"
                "place" -> "Luogo"
                "amenity", "shop", "tourism" -> "Punto di interesse"
                else -> null
            }
        }
    }

    private fun JSONObject.optCleanString(key: String): String? {
        if (isNull(key)) return null
        val raw = optString(key, "").trim()
        return raw.takeIf { it.isNotEmpty() && it != "null" }
    }

    companion object {
        private val PUBLIC_PHOTON_SUPPORTED_LANGS = setOf("default", "en", "de", "fr")
    }
}
