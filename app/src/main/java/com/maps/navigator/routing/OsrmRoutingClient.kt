package com.maps.navigator.routing

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.ErrorKind
import com.maps.navigator.core.HttpTransport
import com.maps.navigator.util.GeoPoint
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * OSRM (Open Source Routing Machine) REST client.
 *
 * Uses `/route/v1/driving/{lon1},{lat1};{lon2},{lat2}` with configurable base URL,
 * GeoJSON full overview geometry, turn-by-turn steps, and up to 3 alternatives.
 */
class OsrmRoutingClient(
    private val httpTransport: HttpTransport,
    private val routeParser: RouteParser,
    private val configProvider: () -> AppConfig
) : RoutingProvider {

    private val routeBatchCounter = AtomicLong(1L)

    override suspend fun calculateRoutes(
        origin: GeoPoint,
        destination: GeoPoint,
        maxAlternatives: Int
    ): AppResult<List<RouteAlternative>> {
        if (!origin.isValid || !destination.isValid) {
            return AppResult.Error(
                kind = ErrorKind.INVALID_RESPONSE,
                userMessage = "Posizione di partenza o destinazione non valida."
            )
        }

        val cfg = configProvider()
        val url = buildRouteUrl(
            baseUrl = cfg.osrmBaseUrl,
            origin = origin,
            destination = destination,
            maxAlternatives = maxAlternatives
        )

        val response = httpTransport.get(
            url = url,
            connectTimeoutMs = cfg.httpConnectTimeoutMs,
            readTimeoutMs = cfg.httpReadTimeoutMs
        )

        return when (response) {
            is AppResult.Error -> response
            is AppResult.Success -> {
                val status = response.data.statusCode
                val body = response.data.body
                // OSRM returns 400 JSON payloads for NoRoute / NoSegment — parse those first
                if (status == 400 && body.trimStart().startsWith("{")) {
                    return routeParser.parse(body, "route_${routeBatchCounter.getAndIncrement()}")
                }
                if (status == 429) {
                    return AppResult.Error(
                        kind = ErrorKind.RATE_LIMITED,
                        userMessage = "Servizio di calcolo percorsi occupato. Riprova tra pochi secondi.",
                        httpCode = status
                    )
                }
                if (status !in 200..299) {
                    return AppResult.Error(
                        kind = ErrorKind.SERVER_ERROR,
                        userMessage = "Servizio di calcolo percorsi non disponibile (HTTP $status).",
                        httpCode = status
                    )
                }
                val batchId = "route_${routeBatchCounter.getAndIncrement()}"
                routeParser.parse(body, batchId)
            }
        }
    }

    internal fun buildRouteUrl(
        baseUrl: String,
        origin: GeoPoint,
        destination: GeoPoint,
        maxAlternatives: Int
    ): String {
        val cleanBase = baseUrl.trimEnd('/')
        val coords = String.format(
            Locale.US,
            "%.6f,%.6f;%.6f,%.6f",
            origin.longitude,
            origin.latitude,
            destination.longitude,
            destination.latitude
        )
        val altParam = if (maxAlternatives > 0) {
            maxAlternatives.coerceAtMost(3).toString()
        } else {
            "false"
        }
        return "$cleanBase/route/v1/driving/$coords?alternatives=$altParam&steps=true&geometries=geojson&overview=full"
    }
}
