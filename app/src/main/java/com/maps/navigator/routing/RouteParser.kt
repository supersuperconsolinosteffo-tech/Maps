package com.maps.navigator.routing

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.ErrorKind
import com.maps.navigator.location.OsmMaxSpeedParser
import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.GeoUtils
import com.maps.navigator.util.TimeFormatter
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import kotlin.math.max

/**
 * Pure Kotlin parser for OSRM v5 `/route/v1/driving` responses.
 *
 * Extracts primary and alternative routes, full GeoJSON polyline geometry,
 * turn-by-turn steps, maneuvers, street names, highway refs, rotary exits,
 * time differences, and non-overlapping label anchors.
 */
class RouteParser(
    private val configProvider: () -> AppConfig = { AppConfig() }
) {

    fun parse(
        rawJson: String,
        routeIdPrefix: String = "route"
    ): AppResult<List<RouteAlternative>> {
        if (rawJson.isBlank()) {
            return AppResult.Error(
                kind = ErrorKind.INVALID_RESPONSE,
                userMessage = "Risposta vuota dal server di calcolo percorso."
            )
        }

        val root = try {
            JSONObject(rawJson)
        } catch (e: JSONException) {
            return AppResult.Error(
                kind = ErrorKind.INVALID_RESPONSE,
                userMessage = "Risposta non valida dal servizio di navigazione.",
                cause = e
            )
        }

        val code = root.optString("code", "")
        if (!code.equals("Ok", ignoreCase = true)) {
            val serverMessage = root.optString("message", "")
            return when {
                code.equals("NoRoute", ignoreCase = true) ||
                    code.equals("NoSegment", ignoreCase = true) -> AppResult.Error(
                    kind = ErrorKind.NO_ROUTE,
                    userMessage = "Nessun percorso stradale trovato verso questa destinazione."
                )
                code.equals("InvalidQuery", ignoreCase = true) ||
                    code.equals("InvalidValue", ignoreCase = true) -> AppResult.Error(
                    kind = ErrorKind.INVALID_RESPONSE,
                    userMessage = "Coordinate non valide per il calcolo del percorso."
                )
                else -> AppResult.Error(
                    kind = ErrorKind.SERVER_ERROR,
                    userMessage = if (serverMessage.isNotBlank()) {
                        "Servizio percorsi: errore calcolo ($code)."
                    } else {
                        "Impossibile calcolare il percorso in questo momento."
                    }
                )
            }
        }

        val routesJson = root.optJSONArray("routes")
        if (routesJson == null || routesJson.length() == 0) {
            return AppResult.Error(
                kind = ErrorKind.NO_ROUTE,
                userMessage = "Nessun percorso trovato."
            )
        }

        val parsedRoutes = ArrayList<Route>(routesJson.length())
        for (rIdx in 0 until routesJson.length()) {
            val routeObj = routesJson.optJSONObject(rIdx) ?: continue
            val parsed = parseSingleRoute(routeObj, "${routeIdPrefix}_$rIdx") ?: continue
            parsedRoutes.add(parsed)
        }

        if (parsedRoutes.isEmpty()) {
            return AppResult.Error(
                kind = ErrorKind.INVALID_RESPONSE,
                userMessage = "Dati del percorso incompleti o non utilizzabili."
            )
        }

        val cfg = configProvider()
        val primary = parsedRoutes.first()
        val primaryDuration = primary.totalDurationSeconds
        val maxComparableDuration = primaryDuration + max(
            cfg.alternativeMaxExtraSecondsFloor,
            primaryDuration * cfg.alternativeMaxExtraRatio
        )

        val alternatives = parsedRoutes.mapIndexed { idx, route ->
            val isPrimary = idx == 0
            val deltaSeconds = route.totalDurationSeconds - primaryDuration
            val deltaLabel = if (isPrimary) {
                TimeFormatter.formatDuration(route.totalDurationSeconds)
            } else {
                TimeFormatter.formatAlternativeDelta(route.totalDurationSeconds, primaryDuration)
            }
            val isComparable = isPrimary || route.totalDurationSeconds <= maxComparableDuration
            val anchor = if (isPrimary) {
                route.geometry[route.geometry.size / 2]
            } else {
                findBestDivergentAnchor(route.geometry, primary.geometry)
            }
            RouteAlternative(
                route = route,
                isPrimary = isPrimary,
                durationDeltaSeconds = deltaSeconds,
                durationDeltaLabel = deltaLabel,
                isComparableDuration = isComparable,
                labelAnchor = anchor
            )
        }

        return AppResult.Success(alternatives)
    }

    private fun parseSingleRoute(routeObj: JSONObject, routeId: String): Route? {
        val totalDistance = routeObj.optDouble("distance", Double.NaN)
        val totalDuration = routeObj.optDouble("duration", Double.NaN)
        if (!totalDistance.isFinite() || totalDistance < 0.0 ||
            !totalDuration.isFinite() || totalDuration < 0.0
        ) {
            return null
        }

        val overviewPoints = parseGeoJsonLineCoordinates(routeObj.optJSONObject("geometry"))
        val legsArray = routeObj.optJSONArray("legs")

        val fallbackPoints = ArrayList<GeoPoint>()
        val rawStepEntries = ArrayList<TempStep>()
        val summaryNames = ArrayList<String>(2)

        if (legsArray != null) {
            var globalStepIndex = 0
            for (legIdx in 0 until legsArray.length()) {
                val legObj = legsArray.optJSONObject(legIdx) ?: continue
                val legSummary = legObj.optClean("summary")
                if (legSummary.isNotEmpty()) summaryNames.add(legSummary)

                val stepsArray = legObj.optJSONArray("steps") ?: continue
                for (sIdx in 0 until stepsArray.length()) {
                    val stepObj = stepsArray.optJSONObject(sIdx) ?: continue
                    val stepParsed = parseStep(stepObj, globalStepIndex, legIdx) ?: continue
                    rawStepEntries.add(stepParsed)
                    globalStepIndex++

                    if (overviewPoints.isEmpty()) {
                        for (pt in stepParsed.stepCoords) {
                            if (fallbackPoints.isEmpty() || fallbackPoints.last() != pt) {
                                fallbackPoints.add(pt)
                            }
                        }
                    }
                }
            }
        }

        val masterGeometry = if (overviewPoints.size >= 2) {
            overviewPoints
        } else {
            fallbackPoints
        }
        if (masterGeometry.size < 2) {
            return null
        }

        val alignedSteps = alignStepsToMasterGeometry(rawStepEntries, masterGeometry)
        val bounds = GeoBounds.fromPoints(masterGeometry) ?: return null
        val summary = summaryNames.joinToString(" / ").ifBlank {
            alignedSteps.asSequence()
                .map { it.displayRoadLabel }
                .filter { it.isNotBlank() }
                .distinct()
                .take(2)
                .joinToString(", ")
        }

        return Route(
            id = routeId,
            geometry = masterGeometry,
            steps = alignedSteps,
            totalDistanceMeters = totalDistance,
            totalDurationSeconds = totalDuration,
            summary = summary,
            bounds = bounds
        )
    }

    private data class TempStep(
        val stepIndex: Int,
        val legIndex: Int,
        val distanceMeters: Double,
        val durationSeconds: Double,
        val name: String,
        val ref: String,
        val destinations: String,
        val rotaryName: String,
        val mode: String,
        val maneuver: RawManeuver,
        val stepCoords: List<GeoPoint>,
        val maxSpeedKmh: Int?
    )

    private fun parseStep(stepObj: JSONObject, stepIndex: Int, legIndex: Int): TempStep? {
        val maneuverObj = stepObj.optJSONObject("maneuver") ?: return null
        val locArray = maneuverObj.optJSONArray("location") ?: return null
        if (locArray.length() < 2) return null

        val mLon = locArray.optDouble(0, Double.NaN)
        val mLat = locArray.optDouble(1, Double.NaN)
        if (!GeoUtils.isValidCoordinate(mLat, mLon)) return null

        val type = maneuverObj.optClean("type").ifEmpty { "continue" }
        val modifier = maneuverObj.optClean("modifier").ifEmpty { null }
        val bearingBefore = maneuverObj.optInt("bearing_before", 0)
        val bearingAfter = maneuverObj.optInt("bearing_after", 0)
        val exit = if (maneuverObj.has("exit") && !maneuverObj.isNull("exit")) {
            maneuverObj.optInt("exit", -1).takeIf { it > 0 }
        } else {
            null
        }

        val stepDistance = stepObj.optDouble("distance", 0.0).let { if (it.isFinite() && it >= 0.0) it else 0.0 }
        val stepDuration = stepObj.optDouble("duration", 0.0).let { if (it.isFinite() && it >= 0.0) it else 0.0 }
        val stepCoords = parseGeoJsonLineCoordinates(stepObj.optJSONObject("geometry"))

        // Extract optional OSM maxspeed metadata only if genuinely provided by server
        val maxSpeedKmh = extractOptionalStepMaxSpeed(stepObj)

        return TempStep(
            stepIndex = stepIndex,
            legIndex = legIndex,
            distanceMeters = stepDistance,
            durationSeconds = stepDuration,
            name = stepObj.optClean("name"),
            ref = stepObj.optClean("ref"),
            destinations = stepObj.optClean("destinations"),
            rotaryName = stepObj.optClean("rotary_name"),
            mode = stepObj.optClean("mode").ifEmpty { "driving" },
            maneuver = RawManeuver(
                type = type,
                modifier = modifier,
                location = GeoPoint(mLat, mLon),
                bearingBefore = bearingBefore,
                bearingAfter = bearingAfter,
                exit = exit
            ),
            stepCoords = stepCoords,
            maxSpeedKmh = maxSpeedKmh
        )
    }

    private fun extractOptionalStepMaxSpeed(stepObj: JSONObject): Int? {
        val direct = stepObj.optJSONObject("maxspeed")
        if (direct != null) {
            if (direct.optBoolean("none", false) || direct.optBoolean("unknown", false)) {
                return null
            }
            val speed = direct.optInt("speed", -1)
            if (speed > 0) {
                val unit = direct.optString("unit", "km/h")
                return OsmMaxSpeedParser.parseKmh("$speed $unit")
            }
        }
        val tagStr = stepObj.optClean("maxspeed_tag")
        return OsmMaxSpeedParser.parseKmh(tagStr)
    }

    /**
     * Maps each step monotonically onto vertex indices in [masterGeometry] so
     * `RouteProgress` computes exact along-route distances without duplicating coordinates.
     */
    private fun alignStepsToMasterGeometry(
        rawSteps: List<TempStep>,
        masterGeometry: List<GeoPoint>
    ): List<RouteStep> {
        if (rawSteps.isEmpty()) {
            val startPt = masterGeometry.first()
            val endPt = masterGeometry.last()
            val dist = GeoUtils.haversineDistanceMeters(startPt, endPt)
            return listOf(
                RouteStep(
                    stepIndex = 0,
                    legIndex = 0,
                    distanceMeters = dist,
                    durationSeconds = 0.0,
                    name = "",
                    ref = "",
                    destinations = "",
                    rotaryName = "",
                    mode = "driving",
                    geometryStartIndex = 0,
                    geometryEndIndex = masterGeometry.lastIndex,
                    maneuver = RawManeuver("depart", null, startPt, 0, 0, null)
                ),
                RouteStep(
                    stepIndex = 1,
                    legIndex = 0,
                    distanceMeters = 0.0,
                    durationSeconds = 0.0,
                    name = "",
                    ref = "",
                    destinations = "",
                    rotaryName = "",
                    mode = "driving",
                    geometryStartIndex = masterGeometry.lastIndex,
                    geometryEndIndex = masterGeometry.lastIndex,
                    maneuver = RawManeuver("arrive", null, endPt, 0, 0, null)
                )
            )
        }

        val startIndices = IntArray(rawSteps.size)
        var searchFloor = 0
        for (i in rawSteps.indices) {
            val target = rawSteps[i].stepCoords.firstOrNull() ?: rawSteps[i].maneuver.location
            val bestIdx = findNearestVertexFrom(masterGeometry, target, searchFloor)
            startIndices[i] = bestIdx
            searchFloor = bestIdx
        }

        return rawSteps.mapIndexed { i, raw ->
            val startIdx = startIndices[i]
            val endIdx = if (i + 1 < rawSteps.size) {
                max(startIdx, startIndices[i + 1])
            } else {
                masterGeometry.lastIndex
            }
            RouteStep(
                stepIndex = raw.stepIndex,
                legIndex = raw.legIndex,
                distanceMeters = raw.distanceMeters,
                durationSeconds = raw.durationSeconds,
                name = raw.name,
                ref = raw.ref,
                destinations = raw.destinations,
                rotaryName = raw.rotaryName,
                mode = raw.mode,
                geometryStartIndex = startIdx,
                geometryEndIndex = endIdx,
                maneuver = raw.maneuver,
                maxSpeedKmh = raw.maxSpeedKmh
            )
        }
    }

    private fun findNearestVertexFrom(
        geometry: List<GeoPoint>,
        target: GeoPoint,
        startIndex: Int
    ): Int {
        var bestIndex = startIndex.coerceIn(0, geometry.lastIndex)
        var bestDist = Double.POSITIVE_INFINITY
        for (idx in bestIndex..geometry.lastIndex) {
            val d = GeoUtils.haversineDistanceMeters(geometry[idx], target)
            if (d < bestDist) {
                bestDist = d
                bestIndex = idx
                if (d < 1.5) break
            } else if (bestDist < 15.0 && d > bestDist + 80.0) {
                // Stop scanning once clearly past the maneuver vertex
                break
            }
        }
        return bestIndex
    }

    /**
     * Picks a point along [altGeometry] with the greatest separation from [primaryGeometry]
     * so floating alternative duration labels never sit hidden underneath the primary route.
     */
    private fun findBestDivergentAnchor(
        altGeometry: List<GeoPoint>,
        primaryGeometry: List<GeoPoint>
    ): GeoPoint {
        if (altGeometry.isEmpty()) return primaryGeometry.first()
        if (altGeometry.size <= 2 || primaryGeometry.isEmpty()) {
            return altGeometry[altGeometry.size / 2]
        }

        val altStride = max(1, altGeometry.size / 24)
        val primStride = max(1, primaryGeometry.size / 36)

        var bestPoint = altGeometry[altGeometry.size / 2]
        var maxMinDistance = -1.0

        var i = altStride
        while (i < altGeometry.size - altStride) {
            val candidate = altGeometry[i]
            var nearestPrimaryDist = Double.POSITIVE_INFINITY
            var j = 0
            while (j < primaryGeometry.size) {
                val d = GeoUtils.haversineDistanceMeters(candidate, primaryGeometry[j])
                if (d < nearestPrimaryDist) nearestPrimaryDist = d
                j += primStride
            }
            if (nearestPrimaryDist > maxMinDistance) {
                maxMinDistance = nearestPrimaryDist
                bestPoint = candidate
            }
            i += altStride
        }
        return bestPoint
    }

    private fun parseGeoJsonLineCoordinates(geometryObj: JSONObject?): List<GeoPoint> {
        if (geometryObj == null) return emptyList()
        val coords: JSONArray = geometryObj.optJSONArray("coordinates") ?: return emptyList()
        val length = coords.length()
        if (length == 0) return emptyList()

        val points = ArrayList<GeoPoint>(length)
        for (i in 0 until length) {
            val pair = coords.optJSONArray(i) ?: continue
            if (pair.length() < 2) continue
            val lon = pair.optDouble(0, Double.NaN)
            val lat = pair.optDouble(1, Double.NaN)
            if (GeoUtils.isValidCoordinate(lat, lon)) {
                val pt = GeoPoint(lat, lon)
                if (points.isEmpty() || points.last() != pt) {
                    points.add(pt)
                }
            }
        }
        return points
    }

    private fun JSONObject.optClean(key: String): String {
        if (isNull(key)) return ""
        val v = optString(key, "").trim()
        return if (v == "null") "" else v
    }
}
