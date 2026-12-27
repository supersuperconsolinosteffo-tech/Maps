package com.maps.navigator.road

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.DispatcherProvider
import com.maps.navigator.core.HttpResponse
import com.maps.navigator.core.HttpTransport
import com.maps.navigator.location.LocationData
import com.maps.navigator.location.SpeedLimitSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

private object TestDispatchers : DispatcherProvider {
    override val main: CoroutineDispatcher = Dispatchers.Unconfined
    override val io: CoroutineDispatcher = Dispatchers.Unconfined
    override val default: CoroutineDispatcher = Dispatchers.Unconfined
}

/** Builds an Overpass `way` element with inline geometry, as returned by `out geom`. */
private fun wayJson(id: Long, highway: String, tags: Map<String, String>, points: List<Pair<Double, Double>>): String {
    val allTags = (mapOf("highway" to highway) + tags).entries
        .joinToString(",") { "\"${it.key}\":\"${it.value}\"" }
    val geom = points.joinToString(",") { "{\"lat\":${it.first},\"lon\":${it.second}}" }
    return "{\"type\":\"way\",\"id\":$id,\"tags\":{$allTags},\"geometry\":[$geom]}"
}

private fun waysResponse(vararg ways: String) = """{"version":0.6,"elements":[${ways.joinToString(",")}]}"""

/**
 * Stands in for the public Overpass endpoint. Only way queries are answered; POI queries get an
 * empty valid response. Counts way requests so tests can prove cache hits and backoff.
 */
private class OverpassStub(
    var waysResponder: (call: Int) -> AppResult<HttpResponse>
) : HttpTransport {
    var waysCalls = 0
        private set

    override suspend fun get(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): AppResult<HttpResponse> {
        val decoded = URLDecoder.decode(url, "UTF-8")
        return if (decoded.contains("way[")) {
            waysCalls++
            waysResponder(waysCalls)
        } else {
            AppResult.Success(HttpResponse(200, """{"elements":[]}"""))
        }
    }
}

private fun okWays(body: String) = AppResult.Success(HttpResponse(200, body))

private fun fix(
    lat: Double,
    lon: Double,
    bearing: Float = 0f,
    accuracyMeters: Float = 8f,
    speedKmh: Double = 40.0
) = LocationData(
    latitude = lat,
    longitude = lon,
    accuracyMeters = accuracyMeters,
    rawSpeedKmh = speedKmh,
    smoothedSpeedKmh = speedKmh,
    bearingDegrees = bearing,
    hasReliableBearing = true,
    altitudeMeters = 0.0,
    timestampMillis = 0L,
    elapsedRealtimeMillis = 0L,
    provider = "gps",
    isSuitableForDeviationCheck = true
)

private class Harness(
    val stub: OverpassStub,
    val clockRef: LongArray = longArrayOf(0L),
    ttlMs: Long = 86_400_000L
) {
    private val cfg = AppConfig(overpassMinIntervalMs = 0L, overpassBackoffMs = 60_000L, roadDataTtlMs = ttlMs)
    val repository = RoadDataRepository(stub, { cfg }, TestDispatchers, clock = { clockRef[0] })
    val manager = SpeedLimitManager()
    val pipeline = SpeedLimitPipeline(repository, manager, TestDispatchers, { cfg })
    val requested = mutableListOf<List<GridCell>>()

    /** One GPS fix. The first fix in an uncached area requests ways in the background, as the app does. */
    suspend fun onFix(location: LocationData): SpeedLimitResolution =
        pipeline.onFix(location) { cells -> requested += cells }

    /** Simulates the background ways job completing for the last requested cells. */
    suspend fun completeRequests() {
        requested.lastOrNull()?.let { repository.ensureWays(it) }
    }
}

class SpeedLimitPipelineRegressionTest {

    private val urbanRoad = listOf(44.5000 to 11.3000, 44.5100 to 11.3000)

    @Test
    fun mappedUrbanRoadWithExplicitLimitPropagatesToSpeedometerState() = runBlocking {
        val h = Harness(OverpassStub { okWays(waysResponse(wayJson(1, "residential", mapOf("maxspeed" to "50", "name" to "Via Roma"), urbanRoad))) })
        val first = h.onFix(fix(44.5050, 11.3000))
        assertTrue(first is SpeedLimitResolution.Rejected)
        assertEquals(1, h.requested.size)

        h.completeRequests()
        val resolution = h.onFix(fix(44.5050, 11.3000))
        assertTrue(resolution is SpeedLimitResolution.Matched)
        val matched = resolution as SpeedLimitResolution.Matched
        assertEquals("Via Roma", matched.wayName)
        assertEquals("residential", matched.highway)

        // This is the flow the ViewModel maps into NavigationUiState.speedLimitInfo.
        val shown = h.pipeline.info.value
        assertEquals(50, shown.limitKmh)
        assertEquals(SpeedLimitSource.EXPLICIT_MAP_DATA, shown.source)
        assertTrue(shown.isFromMapData)
    }

    @Test
    fun ruralRoadUsesItsExplicitLimit() = runBlocking {
        val rural = listOf(44.5300 to 11.2000, 44.5300 to 11.4000)
        val h = Harness(OverpassStub { okWays(waysResponse(wayJson(2, "secondary", mapOf("maxspeed" to "90"), rural))) })
        h.onFix(fix(44.5300, 11.3000, bearing = 90f))
        h.completeRequests()
        h.onFix(fix(44.5300, 11.3000, bearing = 90f))
        assertEquals(90, h.pipeline.info.value.limitKmh)
    }

    @Test
    fun motorwayCarriagewayUsesItsOwnLimitAndItalianPresetIsLabelledAsGeneral() = runBlocking {
        val north = listOf(44.5000 to 11.3500, 44.5100 to 11.3500)
        val h = Harness(OverpassStub { okWays(waysResponse(wayJson(3, "motorway", mapOf("maxspeed" to "IT:motorway"), north))) })
        h.onFix(fix(44.5050, 11.3500))
        h.completeRequests()
        h.onFix(fix(44.5050, 11.3500))
        val info = h.pipeline.info.value
        assertEquals(130, info.limitKmh)
        assertEquals(SpeedLimitSource.GENERAL_LEGAL_DEFAULT, info.source)
        assertFalse(info.isFromMapData)
    }

    @Test
    fun roadWithoutExplicitLimitShowsNoLimitWithReason() = runBlocking {
        val road = listOf(44.5000 to 11.3200, 44.5100 to 11.3200)
        val h = Harness(OverpassStub { okWays(waysResponse(wayJson(4, "residential", emptyMap(), road))) })
        h.onFix(fix(44.5050, 11.3200))
        h.completeRequests()
        val resolution = h.onFix(fix(44.5050, 11.3200))
        assertNull(h.pipeline.info.value.limitKmh)
        assertEquals(SpeedLimitRejection.NO_MAXSPEED_TAG, (resolution as SpeedLimitResolution.Matched).reason)
    }

    @Test
    fun gpsFixDisplacedAboutFifteenMetresStillMatchesTheDrivenRoad() = runBlocking {
        // 0.00018° of longitude is about 14 m at this latitude.
        val h = Harness(OverpassStub { okWays(waysResponse(wayJson(1, "residential", mapOf("maxspeed" to "50"), urbanRoad))) })
        h.onFix(fix(44.5050, 11.30018, accuracyMeters = 12f))
        h.completeRequests()
        val resolution = h.onFix(fix(44.5050, 11.30018, accuracyMeters = 12f))
        assertTrue(resolution is SpeedLimitResolution.Matched)
        assertEquals(50, h.pipeline.info.value.limitKmh)
    }

    @Test
    fun parallelStreetOutsideTheDrivenLaneDoesNotSupplyTheLimit() = runBlocking {
        val parallel = listOf(44.5000 to 11.30025, 44.5100 to 11.30025)
        val h = Harness(
            OverpassStub {
                okWays(
                    waysResponse(
                        wayJson(1, "residential", mapOf("maxspeed" to "50"), urbanRoad),
                        wayJson(5, "residential", mapOf("maxspeed" to "30"), parallel)
                    )
                )
            }
        )
        h.onFix(fix(44.5050, 11.30008))
        h.completeRequests()
        val resolution = h.onFix(fix(44.5050, 11.30008))
        assertEquals(1L, (resolution as SpeedLimitResolution.Matched).wayId)
        assertEquals(50, h.pipeline.info.value.limitKmh)
    }

    @Test
    fun oppositeCarriagewayIsSelectedByTravelDirection() = runBlocking {
        val northbound = listOf(44.5000 to 11.3500, 44.5100 to 11.3500)
        val southbound = listOf(44.5100 to 11.3504, 44.5000 to 11.3504)
        val h = Harness(
            OverpassStub {
                okWays(
                    waysResponse(
                        wayJson(10, "motorway", mapOf("maxspeed" to "130"), northbound),
                        wayJson(11, "motorway", mapOf("maxspeed" to "110"), southbound)
                    )
                )
            }
        )
        h.onFix(fix(44.5050, 11.35015, bearing = 0f))
        h.completeRequests()
        h.onFix(fix(44.5050, 11.35015, bearing = 0f))
        assertEquals(130, h.pipeline.info.value.limitKmh)

        h.onFix(fix(44.5050, 11.35015, bearing = 180f))
        assertEquals(110, h.pipeline.info.value.limitKmh)
    }

    @Test
    fun footwayCloserThanTheRoadDoesNotSupplyTheLimit() = runBlocking {
        val footway = listOf(44.5000 to 11.30002, 44.5100 to 11.30002)
        val h = Harness(
            OverpassStub {
                okWays(
                    waysResponse(
                        wayJson(1, "residential", mapOf("maxspeed" to "50"), urbanRoad),
                        wayJson(6, "footway", mapOf("maxspeed" to "10"), footway)
                    )
                )
            }
        )
        h.onFix(fix(44.5050, 11.3000))
        h.completeRequests()
        h.onFix(fix(44.5050, 11.3000))
        assertEquals(50, h.pipeline.info.value.limitKmh)
    }

    @Test
    fun overpassRuntimeErrorWithHttp200IsNotCachedAsEmptyRoads() = runBlocking {
        val remark = """{"elements":[],"remark":"runtime error: Query timed out in \"query\" after 25 seconds."}"""
        val h = Harness(OverpassStub { okWays(remark) })
        h.onFix(fix(44.5050, 11.3000))
        h.completeRequests()
        assertFalse("a failed query must not be cached as empty", h.repository.hasWays(h.repository.waysGrid.cellOf(fix(44.5050, 11.3000).point)))
        assertEquals(1, h.stub.waysCalls)
    }

    @Test
    fun failedOverpassResponseBacksOffAndDoesNotHammerTheEndpoint() = runBlocking {
        val h = Harness(OverpassStub { AppResult.Success(HttpResponse(504, "")) })
        // Many fixes in the same second, as at 1 Hz GPS: must produce at most one request.
        repeat(10) {
            h.onFix(fix(44.5050, 11.3000))
            h.completeRequests()
        }
        assertEquals(1, h.stub.waysCalls)
        assertTrue(h.pipeline.info.value.limitKmh == null)
    }

    @Test
    fun malformedOverpassBodyBacksOffAndYieldsNoLimit() = runBlocking {
        val h = Harness(OverpassStub { okWays("<html>Service Unavailable</html>") })
        repeat(5) {
            h.onFix(fix(44.5050, 11.3000))
            h.completeRequests()
        }
        assertEquals(1, h.stub.waysCalls)
        assertNull(h.pipeline.info.value.limitKmh)
    }

    @Test
    fun cachedWaysAreReusedWithoutAnotherRequest() = runBlocking {
        val h = Harness(OverpassStub { okWays(waysResponse(wayJson(1, "residential", mapOf("maxspeed" to "50"), urbanRoad))) })
        h.onFix(fix(44.5050, 11.3000))
        h.completeRequests()
        val afterLoad = h.stub.waysCalls
        assertTrue(afterLoad >= 1)
        repeat(20) { h.onFix(fix(44.5050, 11.3000)) }
        assertEquals("cached cells must not trigger new Overpass queries", afterLoad, h.stub.waysCalls)
        assertEquals(50, h.pipeline.info.value.limitKmh)
    }

    @Test
    fun expiredCacheIsRefetchedAfterTtl() = runBlocking {
        val h = Harness(
            OverpassStub { okWays(waysResponse(wayJson(1, "residential", mapOf("maxspeed" to "50"), urbanRoad))) },
            ttlMs = 1_000L
        )
        h.onFix(fix(44.5050, 11.3000))
        h.completeRequests()
        val beforeExpiry = h.stub.waysCalls

        h.clockRef[0] = 5_000L
        val expired = h.onFix(fix(44.5050, 11.3000))
        assertTrue(expired is SpeedLimitResolution.Rejected)
        h.completeRequests()
        assertTrue("expired cells must be fetched again", h.stub.waysCalls > beforeExpiry)
    }

    @Test
    fun diagnosticsNeverContainTheApiKeyAndRoundCoordinates() = runBlocking {
        val lines = mutableListOf<String>()
        RoadDiagnostics.sink = RoadLogSink { _, message -> lines += message }
        try {
            val h = Harness(OverpassStub { okWays(waysResponse(wayJson(1, "residential", mapOf("maxspeed" to "50", "name" to "Via Roma"), urbanRoad))) })
            h.onFix(fix(44.505012, 11.300034))
            h.completeRequests()
            h.onFix(fix(44.505012, 11.300034))
        } finally {
            RoadDiagnostics.sink = null
        }
        val matched = lines.first { it.contains("MATCHED") }
        assertTrue(matched.contains("wayId=1"))
        assertTrue(matched.contains("limitKmh=50"))
        assertTrue(matched.contains("fix=44.5050,11.3000"))
        assertFalse(lines.any { it.contains("key=") || it.contains("?data=") })
    }
}
