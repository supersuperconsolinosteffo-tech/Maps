package com.maps.navigator.navigation

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.HttpResponseData
import com.maps.navigator.core.HttpTransport
import com.maps.navigator.location.LocationData
import com.maps.navigator.routing.OsrmRoutingClient
import com.maps.navigator.routing.RawManeuver
import com.maps.navigator.routing.Route
import com.maps.navigator.routing.RouteAlternative
import com.maps.navigator.routing.RouteParser
import com.maps.navigator.routing.RouteStep
import com.maps.navigator.routing.RoutingRequestOptions
import com.maps.navigator.search.SearchResult
import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.voice.VoiceAnnouncementScheduler
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Comprehensive deterministic test suite verifying Google Maps-like adaptive rerouting,
 * multi-factor route scoring, heading-aware deviation detection, GPS noise immunity,
 * overlapping async request safety, and post-reroute maneuver/voice updates.
 */
class AdaptiveReroutingTest {

    private val defaultDestination = SearchResult(
        id = "dest_1",
        title = "Destinazione Nord-Est",
        subtitle = "Centro",
        city = "Città",
        street = "Viale Arrivo",
        houseNumber = "10",
        postcode = "40100",
        country = "Italia",
        categoryLabel = "Indirizzo",
        latitude = 44.5040,
        longitude = 11.3520
    )

    private fun gpsSample(
        lat: Double,
        lon: Double,
        bearingDeg: Float,
        speedKmh: Double = 42.0,
        accuracyMeters: Float = 6f,
        hasReliableBearing: Boolean = true,
        elapsedMs: Long
    ): LocationData = LocationData(
        latitude = lat,
        longitude = lon,
        accuracyMeters = accuracyMeters,
        rawSpeedKmh = speedKmh,
        smoothedSpeedKmh = speedKmh,
        bearingDegrees = bearingDeg,
        hasReliableBearing = hasReliableBearing,
        altitudeMeters = 50.0,
        timestampMillis = 1_700_000_000_000L + elapsedMs,
        elapsedRealtimeMillis = elapsedMs,
        provider = "gps",
        isSuitableForDeviationCheck = accuracyMeters <= 25f
    )

    private data class StepSpec(
        val type: String,
        val modifier: String? = null,
        val roadName: String,
        val startVertex: Int,
        val endVertex: Int,
        val durationSec: Double
    )

    private fun buildRoute(
        id: String,
        points: List<GeoPoint>,
        stepSpecs: List<StepSpec>,
        overrideTotalDistanceMeters: Double? = null,
        overrideTotalDurationSeconds: Double? = null
    ): RouteAlternative {
        val geom = RouteGeometry(points)
        val steps = stepSpecs.mapIndexed { idx, spec ->
            val startPt = points[spec.startVertex]
            val segBearingBefore = if (spec.startVertex > 0) {
                geom.segmentBearingAt(spec.startVertex - 1).toInt()
            } else {
                0
            }
            val segBearingAfter = if (spec.startVertex < geom.segmentCount) {
                geom.segmentBearingAt(spec.startVertex).toInt()
            } else {
                segBearingBefore
            }
            val stepDist = (
                geom.cumulativeMetersAtVertex(spec.endVertex) -
                    geom.cumulativeMetersAtVertex(spec.startVertex)
                ).coerceAtLeast(0.0)

            RouteStep(
                stepIndex = idx,
                legIndex = 0,
                distanceMeters = stepDist,
                durationSeconds = spec.durationSec,
                name = spec.roadName,
                ref = "",
                destinations = "",
                rotaryName = "",
                mode = "driving",
                geometryStartIndex = spec.startVertex,
                geometryEndIndex = spec.endVertex,
                maneuver = RawManeuver(
                    type = spec.type,
                    modifier = spec.modifier,
                    location = startPt,
                    bearingBefore = segBearingBefore,
                    bearingAfter = segBearingAfter,
                    exit = null
                )
            )
        }

        val totalDist = overrideTotalDistanceMeters ?: geom.totalLengthMeters
        val totalDur = overrideTotalDurationSeconds ?: stepSpecs.sumOf { it.durationSec }
        val summary = stepSpecs.map { it.roadName }.filter { it.isNotBlank() }.distinct().take(2).joinToString(", ")

        val route = Route(
            id = id,
            geometry = points,
            steps = steps,
            totalDistanceMeters = totalDist,
            totalDurationSeconds = totalDur,
            summary = summary,
            bounds = GeoBounds.fromPoints(points)!!
        )
        return RouteAlternative(
            route = route,
            isPrimary = true,
            durationDeltaSeconds = 0.0,
            durationDeltaLabel = "3 min",
            isComparableDuration = true,
            labelAnchor = points[points.size / 2]
        )
    }

    /**
     * Scenario 1: The user misses a right turn and continues straight.
     * The application finds a forward alternative instead of immediately requesting a U-turn.
     */
    @Test
    fun scenario1_missedRightTurnAndContinuedStraight_selectsForwardAlternativeInsteadOfImmediateUTurn() {
        val start = GeoPoint(44.4900, 11.3400)
        val missedTurnIntersection = GeoPoint(44.4950, 11.3400)
        val viaEstCorner = GeoPoint(44.4950, 11.3520)
        val destPoint = defaultDestination.point // (44.5040, 11.3520)

        val originalRoute = buildRoute(
            id = "orig_route",
            points = listOf(start, missedTurnIntersection, viaEstCorner, destPoint),
            stepSpecs = listOf(
                StepSpec("depart", null, "Corso Nord", 0, 1, 45.0),
                StepSpec("turn", "right", "Via Est", 1, 2, 75.0),
                StepSpec("turn", "left", "Viale Arrivo", 2, 3, 80.0),
                StepSpec("arrive", null, "Viale Arrivo", 3, 3, 0.0)
            )
        )

        val engine = NavigationEngine()
        engine.setRoutePreview(defaultDestination, listOf(originalRoute), start)
        engine.startNavigation(gpsSample(44.4945, 11.3400, bearingDeg = 0f, elapsedMs = 1_000L))

        // Driver approaches intersection and continues STRAIGHT North past 44.4950 instead of turning right
        assertEquals(
            NavigationEngine.EngineEvent.None,
            engine.onLocationUpdated(gpsSample(44.4954, 11.3400, bearingDeg = 0f, elapsedMs = 2_000L))
        )
        assertEquals(
            NavigationEngine.EngineEvent.None,
            engine.onLocationUpdated(gpsSample(44.4956, 11.3400, bearingDeg = 0f, elapsedMs = 3_000L))
        )
        val rerouteEv = engine.onLocationUpdated(
            gpsSample(44.4959, 11.3400, bearingDeg = 0f, elapsedMs = 4_000L)
        )
        assertTrue("Expected RerouteRequested after missing right turn", rerouteEv is NavigationEngine.EngineEvent.RerouteRequested)
        val req = rerouteEv as NavigationEngine.EngineEvent.RerouteRequested

        // Must request from actual current GPS position (44.4959), NOT the missed waypoint (44.4950)
        assertEquals(44.4959, req.origin.latitude, 1e-5)
        assertEquals(0f, req.originBearingDegrees ?: -1f, 1f)

        val currentPos = GeoPoint(44.4959, 11.3400)
        val upperIntersection = GeoPoint(44.5040, 11.3400)

        // Candidate 0: Shorter/faster raw U-turn route reversing South back to the missed turn
        val rigidUTurnCandidate = buildRoute(
            id = "cand_uturn_back",
            points = listOf(currentPos, missedTurnIntersection, viaEstCorner, destPoint),
            stepSpecs = listOf(
                StepSpec("depart", null, "Corso Nord", 0, 1, 15.0),
                StepSpec("turn", "left", "Via Est", 1, 2, 75.0),
                StepSpec("turn", "left", "Viale Arrivo", 2, 3, 75.0),
                StepSpec("arrive", null, "Viale Arrivo", 3, 3, 0.0)
            ),
            overrideTotalDurationSeconds = 165.0
        )

        // Candidate 1: Natural forward continuation straight North on Corso Nord then right to destination
        val forwardContinuationCandidate = buildRoute(
            id = "cand_forward_natural",
            points = listOf(currentPos, upperIntersection, destPoint),
            stepSpecs = listOf(
                StepSpec("depart", null, "Corso Nord", 0, 1, 95.0),
                StepSpec("turn", "right", "Via Parallela Nord", 1, 2, 105.0),
                StepSpec("arrive", null, "Via Parallela Nord", 2, 2, 0.0)
            ),
            overrideTotalDurationSeconds = 200.0
        )

        val latestFix = gpsSample(44.4960, 11.3400, bearingDeg = 0f, elapsedMs = 4_500L)
        val applied = engine.onRerouteSucceeded(
            sequenceId = req.sequenceId,
            newAlternatives = listOf(rigidUTurnCandidate, forwardContinuationCandidate),
            latestLocation = latestFix
        )
        assertTrue(applied)

        val updatedState = engine.state.value
        assertEquals("cand_forward_natural", updatedState.activeRoute?.id)
        val progress = updatedState.progress!!
        assertNotEquals(ManeuverType.U_TURN_LEFT, progress.upcomingInstruction.type)
        assertNotEquals(ManeuverType.U_TURN_RIGHT, progress.upcomingInstruction.type)
        assertEquals(ManeuverType.TURN_RIGHT, progress.upcomingInstruction.type)
        assertEquals("Via Parallela Nord", progress.upcomingInstruction.streetName)
        assertEquals("Corso Nord", progress.currentRoadName)
    }

    /**
     * Scenario 2: The user takes a different street that eventually reaches the same destination.
     * The application adopts that route.
     */
    @Test
    fun scenario2_takesDifferentStreetReachingDestination_adoptsNewStreetRoute() {
        val origin = GeoPoint(44.4900, 11.3400)
        val fork = GeoPoint(44.4930, 11.3400)
        val origNorth = GeoPoint(44.5040, 11.3400)
        val destPoint = defaultDestination.point

        val originalRoute = buildRoute(
            id = "orig_north",
            points = listOf(origin, fork, origNorth, destPoint),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Centrale", 0, 1, 30.0),
                StepSpec("continue", "straight", "Via Centrale", 1, 2, 110.0),
                StepSpec("turn", "right", "Viale Arrivo", 2, 3, 95.0),
                StepSpec("arrive", null, "Viale Arrivo", 3, 3, 0.0)
            )
        )

        val engine = NavigationEngine()
        engine.setRoutePreview(defaultDestination, listOf(originalRoute), origin)
        engine.startNavigation(gpsSample(44.4928, 11.3400, bearingDeg = 0f, elapsedMs = 1_000L))

        // At fork, user turns East (90°) onto Viale Diagonale instead of continuing North
        engine.onLocationUpdated(gpsSample(44.4930, 11.3407, bearingDeg = 90f, elapsedMs = 2_000L))
        engine.onLocationUpdated(gpsSample(44.4930, 11.3412, bearingDeg = 90f, elapsedMs = 3_000L))
        val ev = engine.onLocationUpdated(gpsSample(44.4930, 11.3418, bearingDeg = 90f, elapsedMs = 4_000L))
        assertTrue(ev is NavigationEngine.EngineEvent.RerouteRequested)
        val req = ev as NavigationEngine.EngineEvent.RerouteRequested

        val driverPos = GeoPoint(44.4930, 11.3418)
        val eastCorner = GeoPoint(44.4930, 11.3520)

        val reverseBackToFork = buildRoute(
            id = "reverse_to_fork",
            points = listOf(driverPos, fork, origNorth, destPoint),
            stepSpecs = listOf(
                StepSpec("depart", null, "Viale Diagonale", 0, 1, 18.0),
                StepSpec("turn", "right", "Via Centrale", 1, 2, 105.0),
                StepSpec("turn", "right", "Viale Arrivo", 2, 3, 90.0),
                StepSpec("arrive", null, "Viale Arrivo", 3, 3, 0.0)
            )
        )

        val adoptNewStreet = buildRoute(
            id = "adopt_viale_diagonale",
            points = listOf(driverPos, eastCorner, destPoint),
            stepSpecs = listOf(
                StepSpec("depart", null, "Viale Diagonale", 0, 1, 80.0),
                StepSpec("turn", "left", "Viale Arrivo", 1, 2, 120.0),
                StepSpec("arrive", null, "Viale Arrivo", 2, 2, 0.0)
            )
        )

        assertTrue(
            engine.onRerouteSucceeded(
                sequenceId = req.sequenceId,
                newAlternatives = listOf(reverseBackToFork, adoptNewStreet),
                latestLocation = gpsSample(44.4930, 11.3420, bearingDeg = 90f, elapsedMs = 4_400L)
            )
        )
        assertEquals("adopt_viale_diagonale", engine.state.value.activeRoute?.id)
        assertEquals("Viale Diagonale", engine.state.value.progress?.currentRoadName)
        assertEquals(ManeuverType.TURN_LEFT, engine.state.value.progress?.upcomingInstruction?.type)
    }

    /**
     * Scenario 3: The user deliberately leaves the original route and continues towards
     * the destination on another valid parallel road (avoids cutting back onto abandoned road).
     */
    @Test
    fun scenario3_deliberatelyFollowsParallelValidRoad_prefersContinuingOverRejoiningAbandonedRoad() {
        val p0 = GeoPoint(44.4900, 11.3400)
        val p1 = GeoPoint(44.5040, 11.3400)
        val destPoint = defaultDestination.point

        val abandonedOriginal = buildRoute(
            id = "abandoned_via_vecchia",
            points = listOf(p0, p1, destPoint),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Vecchia", 0, 1, 140.0),
                StepSpec("turn", "right", "Viale Arrivo", 1, 2, 95.0),
                StepSpec("arrive", null, "Viale Arrivo", 2, 2, 0.0)
            )
        )

        // User deliberately moved onto parallel Viale Libertà (lon = 11.3435) heading North (0°)
        val currentOnParallel = GeoPoint(44.4935, 11.3435)

        // Candidate A: zig-zags West immediately back onto Via Vecchia (44.4945, 11.3400)
        val cutBackToAbandoned = buildRoute(
            id = "cut_back_to_abandoned",
            points = listOf(
                currentOnParallel,
                GeoPoint(44.4942, 11.3435),
                GeoPoint(44.4942, 11.3400),
                p1,
                destPoint
            ),
            stepSpecs = listOf(
                StepSpec("depart", null, "Viale Libertà", 0, 1, 10.0),
                StepSpec("turn", "left", "Vicolo Stretto", 1, 2, 32.0),
                StepSpec("turn", "right", "Via Vecchia", 2, 3, 95.0),
                StepSpec("turn", "right", "Viale Arrivo", 3, 4, 90.0),
                StepSpec("arrive", null, "Viale Arrivo", 4, 4, 0.0)
            ),
            overrideTotalDurationSeconds = 220.0
        )

        // Candidate B: continues naturally North along Viale Libertà then turns East to destination
        val continueOnParallel = buildRoute(
            id = "continue_viale_liberta",
            points = listOf(
                currentOnParallel,
                GeoPoint(44.5040, 11.3435),
                destPoint
            ),
            stepSpecs = listOf(
                StepSpec("depart", null, "Viale Libertà", 0, 1, 130.0),
                StepSpec("turn", "right", "Viale Arrivo", 1, 2, 98.0),
                StepSpec("arrive", null, "Viale Arrivo", 2, 2, 0.0)
            ),
            overrideTotalDurationSeconds = 228.0
        )

        val selector = AdaptiveRouteSelector()
        val outcome = selector.selectBestRoute(
            candidates = listOf(cutBackToAbandoned, continueOnParallel),
            context = RouteSelectionContext(
                currentPosition = currentOnParallel,
                destination = destPoint,
                vehicleBearingDegrees = 0f,
                speedKmh = 45.0,
                currentRoadName = "Viale Libertà",
                abandonedRoute = AbandonedRouteContext(
                    route = abandonedOriginal.route,
                    progressedDistanceMeters = 390.0,
                    lastRoadName = "Via Vecchia"
                )
            )
        )

        assertNotNull(outcome)
        assertEquals("continue_viale_liberta", outcome!!.selectedCandidate.alternative.route.id)
        assertTrue(outcome.selectedCandidate.score.continuesForwardNaturally)
    }

    /**
     * Scenario 4: The user travels in the opposite direction and a U-turn is genuinely necessary.
     * Verifies both wrong-way detection on the planned road AND selection/announcement of a
     * necessary U-turn when the destination is behind the user with no reasonable forward route.
     */
    @Test
    fun scenario4_travelsInOppositeDirectionWhereUTurnIsNecessary_detectsWrongWayAndAllowsUTurn() {
        val southDest = SearchResult(
            id = "dest_south",
            title = "Borgo Sud",
            subtitle = "Val di Savena",
            city = "Bologna",
            street = "Via Nazionale",
            houseNumber = "1",
            postcode = "40065",
            country = "Italia",
            categoryLabel = "Luogo",
            latitude = 44.4800,
            longitude = 11.3400
        )
        val origin = GeoPoint(44.4900, 11.3400)
        val southboundRoute = buildRoute(
            id = "south_direct",
            points = listOf(origin, southDest.point),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Nazionale", 0, 1, 95.0),
                StepSpec("arrive", null, "Via Nazionale", 1, 1, 0.0)
            )
        )

        val engine = NavigationEngine()
        engine.setRoutePreview(southDest, listOf(southboundRoute), origin)
        engine.startNavigation(gpsSample(44.4895, 11.3400, bearingDeg = 180f, elapsedMs = 1_000L))

        // Driver now travels NORTH (0°) at 48 km/h on the exact same road (distance ~0 m, 180° wrong way!)
        assertEquals(
            NavigationEngine.EngineEvent.None,
            engine.onLocationUpdated(gpsSample(44.4896, 11.3400, bearingDeg = 0f, speedKmh = 48.0, elapsedMs = 2_000L))
        )
        assertEquals(
            NavigationEngine.EngineEvent.None,
            engine.onLocationUpdated(gpsSample(44.4898, 11.3400, bearingDeg = 0f, speedKmh = 48.0, elapsedMs = 3_000L))
        )
        val wrongWayEv = engine.onLocationUpdated(
            gpsSample(44.4900, 11.3400, bearingDeg = 0f, speedKmh = 48.0, elapsedMs = 4_000L)
        )
        assertTrue(
            "Expected opposite-direction travel to trigger reroute",
            wrongWayEv is NavigationEngine.EngineEvent.RerouteRequested
        )
        val req = wrongWayEv as NavigationEngine.EngineEvent.RerouteRequested

        val currentPos = GeoPoint(44.4900, 11.3400)

        // Candidate A: Necessary U-turn route (95 seconds)
        val necessaryUTurnRoute = buildRoute(
            id = "necessary_uturn",
            points = listOf(currentPos, southDest.point),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Nazionale", 0, 1, 95.0),
                StepSpec("arrive", null, "Via Nazionale", 1, 1, 0.0)
            ),
            overrideTotalDurationSeconds = 95.0
        )

        // Candidate B: Absurd 18-kilometer mountain detour forward (1250 seconds = ~21 minutes)
        val absurdDetourRoute = buildRoute(
            id = "absurd_mountain_loop",
            points = listOf(
                currentPos,
                GeoPoint(44.5500, 11.3400),
                GeoPoint(44.5500, 11.4100),
                GeoPoint(44.4800, 11.4100),
                southDest.point
            ),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Nazionale", 0, 1, 400.0),
                StepSpec("turn", "right", "SP65", 1, 2, 300.0),
                StepSpec("turn", "right", "SP7", 2, 3, 350.0),
                StepSpec("turn", "right", "Via Valle", 3, 4, 200.0),
                StepSpec("arrive", null, "Via Nazionale", 4, 4, 0.0)
            ),
            overrideTotalDurationSeconds = 1250.0
        )

        val applied = engine.onRerouteSucceeded(
            sequenceId = req.sequenceId,
            newAlternatives = listOf(absurdDetourRoute, necessaryUTurnRoute),
            latestLocation = gpsSample(44.4900, 11.3400, bearingDeg = 0f, speedKmh = 45.0, elapsedMs = 4_500L)
        )
        assertTrue(applied)
        assertEquals("necessary_uturn", engine.state.value.activeRoute?.id)

        // Because the driver is still heading North (0°) while the selected route goes South (180°),
        // the tracker must surface an immediate U-turn instruction until the driver turns around!
        val progBeforeTurnaround = engine.state.value.progress!!
        assertEquals(ManeuverType.U_TURN_LEFT, progBeforeTurnaround.upcomingInstruction.type)
        assertEquals("Inversione a U", progBeforeTurnaround.upcomingInstruction.primaryText)

        // Once the driver completes the U-turn and heads South (180°), instruction transitions to Arrive!
        engine.onLocationUpdated(gpsSample(44.4890, 11.3400, bearingDeg = 180f, speedKmh = 40.0, elapsedMs = 8_000L))
        assertEquals(ManeuverType.ARRIVE, engine.state.value.progress?.upcomingInstruction?.type)
    }

    /**
     * Scenario 5: The user makes a wrong turn with no reasonable forward alternative (dead-end).
     * Verifies OsrmRoutingClient queries with `bearings=` first, gracefully falls back to
     * unconstrained routing on `NoRoute`, and installs the best available turnaround route.
     */
    @Test
    fun scenario5_wrongTurnIntoDeadEndWithNoForwardAlternative_fallsBackAndFindsBestExitRoute() = runBlocking {
        val recordedUrls = ArrayList<String>()
        val validFallbackJson = """
            {
              "code": "Ok",
              "routes": [
                {
                  "distance": 1450.0,
                  "duration": 140.0,
                  "geometry": {
                    "type": "LineString",
                    "coordinates": [
                      [11.3380, 44.4940],
                      [11.3400, 44.4940],
                      [11.3520, 44.5040]
                    ]
                  },
                  "legs": [
                    {
                      "summary": "Vicolo Cieco, Viale Arrivo",
                      "steps": [
                        {
                          "distance": 160.0,
                          "duration": 25.0,
                          "name": "Vicolo Cieco",
                          "mode": "driving",
                          "geometry": {
                            "type": "LineString",
                            "coordinates": [[11.3380, 44.4940], [11.3400, 44.4940]]
                          },
                          "maneuver": {
                            "type": "depart",
                            "location": [11.3380, 44.4940],
                            "bearing_before": 0,
                            "bearing_after": 90
                          }
                        },
                        {
                          "distance": 1290.0,
                          "duration": 115.0,
                          "name": "Viale Arrivo",
                          "mode": "driving",
                          "geometry": {
                            "type": "LineString",
                            "coordinates": [[11.3400, 44.4940], [11.3520, 44.5040]]
                          },
                          "maneuver": {
                            "type": "turn",
                            "modifier": "left",
                            "location": [11.3400, 44.4940],
                            "bearing_before": 90,
                            "bearing_after": 45
                          }
                        },
                        {
                          "distance": 0.0,
                          "duration": 0.0,
                          "name": "Viale Arrivo",
                          "mode": "driving",
                          "geometry": {
                            "type": "LineString",
                            "coordinates": [[11.3520, 44.5040]]
                          },
                          "maneuver": {
                            "type": "arrive",
                            "location": [11.3520, 44.5040],
                            "bearing_before": 45,
                            "bearing_after": 0
                          }
                        }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val fakeTransport = object : HttpTransport {
            override suspend fun get(
                url: String,
                connectTimeoutMs: Int,
                readTimeoutMs: Int,
                headers: Map<String, String>
            ): AppResult<HttpResponseData> {
                recordedUrls.add(url)
                return if (url.contains("bearings=")) {
                    // Forward Westbound cone into dead-end has no route
                    AppResult.Success(
                        HttpResponseData(
                            statusCode = 400,
                            body = """{"code":"NoRoute","message":"Impossible forward route from cul-de-sac"}"""
                        )
                    )
                } else {
                    AppResult.Success(HttpResponseData(statusCode = 200, body = validFallbackJson))
                }
            }
        }

        val client = OsrmRoutingClient(
            httpTransport = fakeTransport,
            routeParser = RouteParser { AppConfig() },
            configProvider = { AppConfig() }
        )

        val deadEndPos = GeoPoint(44.4940, 11.3380)
        val routingRes = client.calculateRoutes(
            origin = deadEndPos,
            destination = defaultDestination.point,
            options = RoutingRequestOptions(
                maxAlternatives = 3,
                originBearingDegrees = 270f,
                bearingToleranceDegrees = 75,
                allowUnconstrainedFallback = true
            )
        )

        assertEquals("Expected primary bearing-constrained call + unconstrained fallback", 2, recordedUrls.size)
        assertTrue(recordedUrls[0].contains("bearings=270,75;"))
        assertFalse(recordedUrls[1].contains("bearings="))
        assertTrue(routingRes is AppResult.Success)

        val candidates = (routingRes as AppResult.Success).data
        assertEquals(1, candidates.size)
        assertEquals(1450.0, candidates.first().route.totalDistanceMeters, 0.1)
    }

    /**
     * Scenario 6: GPS noise briefly places the user outside the route, or compass spins
     * while stationary. No unnecessary rerouting occurs.
     */
    @Test
    fun scenario6_gpsNoiseBrieflyOutsideRouteOrStationaryDrift_doesNotTriggerUnnecessaryReroute() {
        val p0 = GeoPoint(44.4900, 11.3400)
        val p1 = GeoPoint(44.5040, 11.3400)
        val route = buildRoute(
            id = "steady_route",
            points = listOf(p0, p1),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Dritta", 0, 1, 110.0),
                StepSpec("arrive", null, "Via Dritta", 1, 1, 0.0)
            )
        )

        val engine = NavigationEngine()
        engine.setRoutePreview(
            defaultDestination.copy(latitude = p1.latitude, longitude = p1.longitude),
            listOf(route),
            p0
        )
        engine.startNavigation(gpsSample(44.4910, 11.3400, bearingDeg = 0f, elapsedMs = 1_000L))

        // 6a: Two brief multipath spikes ~50m East, then back onto route on 3rd tick
        assertEquals(
            NavigationEngine.EngineEvent.None,
            engine.onLocationUpdated(gpsSample(44.4915, 11.34065, bearingDeg = 0f, elapsedMs = 2_000L))
        )
        assertEquals(
            NavigationEngine.EngineEvent.None,
            engine.onLocationUpdated(gpsSample(44.4920, 11.34065, bearingDeg = 0f, elapsedMs = 3_000L))
        )
        assertEquals(
            NavigationEngine.EngineEvent.None,
            engine.onLocationUpdated(gpsSample(44.4925, 11.34002, bearingDeg = 0f, elapsedMs = 4_000L))
        )
        assertFalse(engine.state.value.isRerouting)

        // 6b: Inaccurate fixes (accuracy = 38m) 90m off-route -> ignored
        for (t in 5..8) {
            val ev = engine.onLocationUpdated(
                gpsSample(44.4930, 11.3412, bearingDeg = 90f, accuracyMeters = 38f, elapsedMs = t * 1_000L)
            )
            assertEquals(NavigationEngine.EngineEvent.None, ev)
        }

        // 6c: Stationary vehicle at red light (speed = 0.8 km/h) with 180° compass spin & 42m drift for 3s
        for (t in 9..11) {
            val ev = engine.onLocationUpdated(
                gpsSample(
                    lat = 44.4935,
                    lon = 11.34053, // ~42 m lateral drift while stopped
                    bearingDeg = 180f,
                    speedKmh = 0.8,
                    accuracyMeters = 12f,
                    elapsedMs = t * 1_000L
                )
            )
            assertEquals("Stationary drift/heading noise must not reroute", NavigationEngine.EngineEvent.None, ev)
        }
        assertFalse(engine.state.value.isRerouting)
    }

    /**
     * Scenario 7: Multiple rerouting requests overlap. Only the newest valid response is applied.
     */
    @Test
    fun scenario7_multipleReroutingRequestsOverlap_onlyNewestValidResponseIsApplied() {
        val p0 = GeoPoint(44.4900, 11.3400)
        val p1 = GeoPoint(44.5040, 11.3400)
        val initialRoute = buildRoute(
            id = "initial_r",
            points = listOf(p0, p1),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Uno", 0, 1, 120.0),
                StepSpec("arrive", null, "Via Uno", 1, 1, 0.0)
            )
        )

        val engine = NavigationEngine()
        engine.setRoutePreview(defaultDestination, listOf(initialRoute), p0)
        engine.startNavigation(gpsSample(44.4910, 11.3400, bearingDeg = 0f, elapsedMs = 1_000L))

        // First deviation onto Road B triggers sequenceId #1
        engine.onLocationUpdated(gpsSample(44.4910, 11.3410, bearingDeg = 90f, elapsedMs = 2_000L))
        engine.onLocationUpdated(gpsSample(44.4910, 11.3415, bearingDeg = 90f, elapsedMs = 3_000L))
        val firstEv = engine.onLocationUpdated(gpsSample(44.4910, 11.3420, bearingDeg = 90f, elapsedMs = 4_000L))
        assertTrue(firstEv is NavigationEngine.EngineEvent.RerouteRequested)
        val seq1 = (firstEv as NavigationEngine.EngineEvent.RerouteRequested).sequenceId

        // Immediate tick 1s later does NOT emit a duplicate request
        val duplicateCheck = engine.onLocationUpdated(
            gpsSample(44.4910, 11.3422, bearingDeg = 90f, elapsedMs = 5_000L)
        )
        assertEquals(NavigationEngine.EngineEvent.None, duplicateCheck)

        // Request #1 is slow; 5 seconds later (>= 4000ms) driver moves >100m & turns North onto Road C -> supersedes with seq2!
        val secondEv = engine.onLocationUpdated(
            gpsSample(44.4922, 11.3435, bearingDeg = 0f, elapsedMs = 9_500L)
        )
        assertTrue("Expected superseding RerouteRequested", secondEv is NavigationEngine.EngineEvent.RerouteRequested)
        val seq2 = (secondEv as NavigationEngine.EngineEvent.RerouteRequested).sequenceId
        assertTrue(seq2 > seq1)

        val staleRouteFromSeq1 = buildRoute(
            id = "stale_seq1_route",
            points = listOf(GeoPoint(44.4910, 11.3420), defaultDestination.point),
            stepSpecs = listOf(
                StepSpec("depart", null, "Strada Vecchia", 0, 1, 130.0),
                StepSpec("arrive", null, "Viale Arrivo", 1, 1, 0.0)
            )
        )
        val freshRouteFromSeq2 = buildRoute(
            id = "fresh_seq2_route",
            points = listOf(GeoPoint(44.4922, 11.3435), GeoPoint(44.5040, 11.3435), defaultDestination.point),
            stepSpecs = listOf(
                StepSpec("depart", null, "Strada Nuova", 0, 1, 95.0),
                StepSpec("turn", "right", "Viale Arrivo", 1, 2, 55.0),
                StepSpec("arrive", null, "Viale Arrivo", 2, 2, 0.0)
            )
        )

        // Outdated response #1 arrives first -> MUST be ignored!
        assertFalse(
            engine.onRerouteSucceeded(
                sequenceId = seq1,
                newAlternatives = listOf(staleRouteFromSeq1),
                latestLocation = gpsSample(44.4924, 11.3435, bearingDeg = 0f, elapsedMs = 10_000L)
            )
        )
        assertEquals("initial_r", engine.state.value.activeRoute?.id)
        assertTrue(engine.state.value.isRerouting)

        // Newest response #2 arrives -> MUST be applied!
        assertTrue(
            engine.onRerouteSucceeded(
                sequenceId = seq2,
                newAlternatives = listOf(freshRouteFromSeq2),
                latestLocation = gpsSample(44.4925, 11.3435, bearingDeg = 0f, elapsedMs = 10_200L)
            )
        )
        assertEquals("fresh_seq2_route", engine.state.value.activeRoute?.id)
        assertFalse(engine.state.value.isRerouting)
    }

    /**
     * Scenario 8: The user deviates again after the first reroute.
     * The application correctly adapts to the latest active route (not permanently the original).
     */
    @Test
    fun scenario8_secondDeviationAfterFirstReroute_adaptsToLatestActiveRoute() {
        val origin = GeoPoint(44.4900, 11.3400)
        val destPoint = defaultDestination.point

        val route1 = buildRoute(
            id = "route_1",
            points = listOf(origin, GeoPoint(44.5040, 11.3400), destPoint),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Prima", 0, 1, 110.0),
                StepSpec("turn", "right", "Viale Arrivo", 1, 2, 80.0),
                StepSpec("arrive", null, "Viale Arrivo", 2, 2, 0.0)
            )
        )

        val engine = NavigationEngine()
        engine.setRoutePreview(defaultDestination, listOf(route1), origin)
        engine.startNavigation(gpsSample(44.4910, 11.3400, bearingDeg = 0f, elapsedMs = 1_000L))

        // Deviation #1 onto Via Seconda (lon = 11.3440)
        engine.onLocationUpdated(gpsSample(44.4920, 11.3420, bearingDeg = 90f, elapsedMs = 2_000L))
        engine.onLocationUpdated(gpsSample(44.4920, 11.3430, bearingDeg = 90f, elapsedMs = 3_000L))
        val ev1 = engine.onLocationUpdated(gpsSample(44.4920, 11.3440, bearingDeg = 0f, elapsedMs = 4_000L))
        assertTrue(ev1 is NavigationEngine.EngineEvent.RerouteRequested)
        val seq1 = (ev1 as NavigationEngine.EngineEvent.RerouteRequested).sequenceId

        val route2 = buildRoute(
            id = "route_2",
            points = listOf(GeoPoint(44.4920, 11.3440), GeoPoint(44.5040, 11.3440), destPoint),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Seconda", 0, 1, 100.0),
                StepSpec("turn", "right", "Viale Arrivo", 1, 2, 60.0),
                StepSpec("arrive", null, "Viale Arrivo", 2, 2, 0.0)
            )
        )
        assertTrue(
            engine.onRerouteSucceeded(
                seq1,
                listOf(route2),
                gpsSample(44.4922, 11.3440, bearingDeg = 0f, elapsedMs = 4_500L)
            )
        )
        assertEquals("route_2", engine.state.value.activeRoute?.id)

        // Driving along Route 2 (~320m away from original Route 1!) must be OnRoute with ZERO reroutes
        for (t in 6..9) {
            val evOnRoute2 = engine.onLocationUpdated(
                gpsSample(44.4930 + (t - 6) * 0.0008, 11.3440, bearingDeg = 0f, elapsedMs = t * 1_000L)
            )
            assertEquals(NavigationEngine.EngineEvent.None, evOnRoute2)
        }
        assertFalse(engine.state.value.isRerouting)

        // Deviation #2: user now leaves Route 2 onto Via Terza (lon = 11.3490)
        engine.onLocationUpdated(gpsSample(44.4960, 11.3460, bearingDeg = 90f, elapsedMs = 12_000L))
        engine.onLocationUpdated(gpsSample(44.4960, 11.3475, bearingDeg = 90f, elapsedMs = 13_000L))
        val ev2 = engine.onLocationUpdated(gpsSample(44.4960, 11.3490, bearingDeg = 0f, elapsedMs = 14_000L))
        assertTrue("Expected 2nd deviation evaluated against Route 2", ev2 is NavigationEngine.EngineEvent.RerouteRequested)
        val seq2 = (ev2 as NavigationEngine.EngineEvent.RerouteRequested).sequenceId

        val route3 = buildRoute(
            id = "route_3",
            points = listOf(GeoPoint(44.4960, 11.3490), GeoPoint(44.5040, 11.3490), destPoint),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Terza", 0, 1, 75.0),
                StepSpec("turn", "right", "Viale Arrivo", 1, 2, 25.0),
                StepSpec("arrive", null, "Viale Arrivo", 2, 2, 0.0)
            )
        )
        assertTrue(
            engine.onRerouteSucceeded(
                seq2,
                listOf(route3),
                gpsSample(44.4962, 11.3490, bearingDeg = 0f, elapsedMs = 14_500L)
            )
        )
        assertEquals("route_3", engine.state.value.activeRoute?.id)
        assertEquals("Via Terza", engine.state.value.progress?.currentRoadName)
    }

    /**
     * Scenario 9: The alternative route is longer in distance but significantly faster
     * and more natural. The weighted route-selection algorithm selects it over the shorter route.
     */
    @Test
    fun scenario9_longerDistanceButSignificantlyFasterAndMoreNaturalRoute_selectedOverShortestDistance() {
        val currentPos = GeoPoint(44.4900, 11.3400)
        val destPoint = GeoPoint(44.5150, 11.3650)

        // Shorter distance (3.4 km) slow rat-run (430 s = 7m 10s) with multiple sharp turns
        val shorterSlowRoute = buildRoute(
            id = "short_slow_alleys",
            points = listOf(
                currentPos,
                GeoPoint(44.4940, 11.3440),
                GeoPoint(44.4990, 11.3490),
                GeoPoint(44.5060, 11.3560),
                destPoint
            ),
            stepSpecs = listOf(
                StepSpec("depart", null, "Vicolo Interno", 0, 1, 120.0),
                StepSpec("turn", "sharp right", "Via Stretta", 1, 2, 110.0),
                StepSpec("turn", "sharp left", "Via Trafficata", 2, 3, 110.0),
                StepSpec("turn", "right", "Via Centro", 3, 4, 90.0),
                StepSpec("arrive", null, "Destinazione", 4, 4, 0.0)
            ),
            overrideTotalDistanceMeters = 3_400.0,
            overrideTotalDurationSeconds = 430.0
        )

        // Longer distance (4.9 km) fast arterial ring road (245 s = 4m 05s) aligned with heading 0°
        val longerFastArterial = buildRoute(
            id = "longer_fast_tangenziale",
            points = listOf(
                currentPos,
                GeoPoint(44.5150, 11.3400),
                destPoint
            ),
            stepSpecs = listOf(
                StepSpec("depart", null, "Viale Tangenziale", 0, 1, 155.0),
                StepSpec("turn", "right", "Asse Attrezzato", 1, 2, 90.0),
                StepSpec("arrive", null, "Destinazione", 2, 2, 0.0)
            ),
            overrideTotalDistanceMeters = 4_900.0,
            overrideTotalDurationSeconds = 245.0
        )

        val selector = AdaptiveRouteSelector()
        val outcome = selector.selectBestRoute(
            candidates = listOf(shorterSlowRoute, longerFastArterial),
            context = RouteSelectionContext(
                currentPosition = currentPos,
                destination = destPoint,
                vehicleBearingDegrees = 0f,
                speedKmh = 55.0,
                currentRoadName = "Viale Tangenziale"
            )
        )

        assertNotNull(outcome)
        assertEquals("longer_fast_tangenziale", outcome!!.selectedCandidate.alternative.route.id)
    }

    /**
     * Scenario 10: No valid alternative exists (single candidate available OR backend error).
     * The application gracefully falls back without crashing or losing navigation state.
     */
    @Test
    fun scenario10_noAlternativeExists_gracefullyFallsBackToBestAvailableOrPreservesLastRoute() {
        val origin = GeoPoint(44.4900, 11.3400)
        val destPoint = defaultDestination.point

        val initialRoute = buildRoute(
            id = "initial_only",
            points = listOf(origin, destPoint),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Unica", 0, 1, 180.0),
                StepSpec("arrive", null, "Viale Arrivo", 1, 1, 0.0)
            )
        )

        val engine = NavigationEngine()
        engine.setRoutePreview(defaultDestination, listOf(initialRoute), origin)
        engine.startNavigation(gpsSample(44.4905, 11.3405, bearingDeg = 45f, elapsedMs = 1_000L))

        // Trigger deviation
        engine.onLocationUpdated(gpsSample(44.4900, 11.3440, bearingDeg = 90f, elapsedMs = 2_000L))
        engine.onLocationUpdated(gpsSample(44.4900, 11.3450, bearingDeg = 90f, elapsedMs = 3_000L))
        val ev1 = engine.onLocationUpdated(gpsSample(44.4900, 11.3460, bearingDeg = 90f, elapsedMs = 4_000L))
        val seq1 = (ev1 as NavigationEngine.EngineEvent.RerouteRequested).sequenceId

        // 10a: Total backend failure (NoRoute / offline) -> preserves active route & surfaces discreet message
        engine.onRerouteFailed(seq1, "Nessun percorso alternativo disponibile.")
        assertFalse(engine.state.value.isRerouting)
        assertEquals("initial_only", engine.state.value.activeRoute?.id)
        assertEquals("Nessun percorso alternativo disponibile.", engine.state.value.rerouteErrorMessage)

        // 10b: During cooldown (7s - 4s = 3s < 6s), retry is held back; once cooldown expires (11s), retries cleanly
        assertEquals(
            NavigationEngine.EngineEvent.None,
            engine.onLocationUpdated(gpsSample(44.4900, 11.3470, bearingDeg = 90f, elapsedMs = 7_000L))
        )
        val ev2 = engine.onLocationUpdated(gpsSample(44.4900, 11.3480, bearingDeg = 90f, elapsedMs = 11_000L))
        assertTrue("Expected retry RerouteRequested once cooldown expires", ev2 is NavigationEngine.EngineEvent.RerouteRequested)
        val seq2 = (ev2 as NavigationEngine.EngineEvent.RerouteRequested).sequenceId

        val singleFallbackRoute = buildRoute(
            id = "single_available_fallback",
            points = listOf(GeoPoint(44.4900, 11.3480), GeoPoint(44.4900, 11.3450), destPoint),
            stepSpecs = listOf(
                StepSpec("depart", null, "Strada Provinciale", 0, 1, 25.0),
                StepSpec("turn", "right", "Via Raccordo", 1, 2, 160.0),
                StepSpec("arrive", null, "Viale Arrivo", 2, 2, 0.0)
            )
        )
        assertTrue(
            engine.onRerouteSucceeded(
                seq2,
                listOf(singleFallbackRoute),
                gpsSample(44.4900, 11.3480, bearingDeg = 90f, elapsedMs = 13_400L)
            )
        )
        assertEquals("single_available_fallback", engine.state.value.activeRoute?.id)
        assertNull(engine.state.value.rerouteErrorMessage)
    }

    /**
     * Verifies disguised around-the-block P-turn loops (3 right turns without an explicit
     * `uturn` modifier) are recognized and penalized in favor of a genuine forward route,
     * and voice guidance immediately announces the new forward route's maneuver.
     */
    @Test
    fun disguisedAroundTheBlockLoopAndVoiceScheduler_prefersForwardRouteAndSpeaksNewManeuver() {
        val currentPos = GeoPoint(44.4950, 11.3400) // Moving North (0°)
        val destPoint = GeoPoint(44.5040, 11.3500)

        // Disguised P-turn block loop: North 30m -> East 50m -> South 80m -> West 50m -> South
        val disguisedBlockLoop = buildRoute(
            id = "disguised_p_turn",
            points = listOf(
                currentPos,
                GeoPoint(44.4953, 11.3400),
                GeoPoint(44.4953, 11.3406),
                GeoPoint(44.4945, 11.3406),
                GeoPoint(44.4945, 11.3400),
                GeoPoint(44.4945, 11.3500),
                destPoint
            ),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Mazzini", 0, 1, 6.0),
                StepSpec("turn", "right", "Via Blocco Nord", 1, 2, 9.0),
                StepSpec("turn", "right", "Via Blocco Est", 2, 3, 14.0),
                StepSpec("turn", "right", "Via Blocco Sud", 3, 4, 9.0),
                StepSpec("turn", "left", "Via Vecchia", 4, 5, 70.0),
                StepSpec("turn", "left", "Viale Arrivo", 5, 6, 85.0),
                StepSpec("arrive", null, "Viale Arrivo", 6, 6, 0.0)
            ),
            overrideTotalDurationSeconds = 193.0
        )

        val cleanForwardRoute = buildRoute(
            id = "clean_forward",
            points = listOf(
                currentPos,
                GeoPoint(44.4967, 11.3400), // ~189 m ahead -> inside 200 m MID voice window!
                GeoPoint(44.4967, 11.3500),
                destPoint
            ),
            stepSpecs = listOf(
                StepSpec("depart", null, "Via Mazzini", 0, 1, 22.0),
                StepSpec("turn", "right", "Via Dante", 1, 2, 95.0),
                StepSpec("turn", "left", "Viale Arrivo", 2, 3, 88.0),
                StepSpec("arrive", null, "Viale Arrivo", 3, 3, 0.0)
            ),
            overrideTotalDurationSeconds = 205.0
        )

        val selector = AdaptiveRouteSelector()
        val outcome = selector.selectBestRoute(
            candidates = listOf(disguisedBlockLoop, cleanForwardRoute),
            context = RouteSelectionContext(
                currentPosition = currentPos,
                destination = destPoint,
                vehicleBearingDegrees = 0f,
                speedKmh = 40.0,
                currentRoadName = "Via Mazzini"
            )
        )!!
        assertEquals("clean_forward", outcome.selectedCandidate.alternative.route.id)

        val blockScore = outcome.rankedCandidates.first { it.alternative.route.id == "disguised_p_turn" }.score
        assertTrue("Expected disguised block loop to be flagged as immediate U-turn/reversal", blockScore.requiresImmediateUTurn)

        // Verify VoiceAnnouncementScheduler speaks the new route's forward turn ("Via Dante") and never a U-turn
        val tracker = RouteProgressTracker(cleanForwardRoute.route, AppConfig())
        val snap = tracker.update(currentPos, bearingDegrees = 0f)
        val voiceScheduler = VoiceAnnouncementScheduler { AppConfig() }
        val speech = voiceScheduler.evaluate(snap, speedKmh = 40.0, isMuted = false)
        assertNotNull(speech)
        assertTrue(
            "Expected spoken forward turn onto Via Dante, got: ${speech!!.text}",
            speech.text.contains("svolta a destra in Via Dante")
        )
        assertFalse(speech.text.contains("inversione", ignoreCase = true))
    }
}
