package com.maps.navigator.road

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.ErrorKind
import com.maps.navigator.core.HttpResponse
import com.maps.navigator.core.HttpTransport
import com.maps.navigator.util.GeoPoint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeFlowTransport(
    private val responder: (String) -> AppResult<HttpResponse>
) : HttpTransport {
    val requestedUrls = mutableListOf<String>()

    override suspend fun get(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): AppResult<HttpResponse> {
        requestedUrls += url
        return responder(url)
    }
}

private class MapKeyValueStore : KeyValueStore {
    private val values = HashMap<String, Long>()
    override fun getLong(key: String, default: Long): Long = values[key] ?: default
    override fun putLong(key: String, value: Long) {
        values[key] = value
    }
}

private fun flowJson(
    current: Double,
    freeFlow: Double,
    lat: Double = 44.5,
    lon: Double = 11.3,
    confidence: Double = 0.9,
    closure: Boolean = false
): String =
    """{"flowSegmentData":{"frc":"FRC2","currentSpeed":$current,"freeFlowSpeed":$freeFlow,""" +
        """"confidence":$confidence,"roadClosure":$closure,""" +
        """"coordinates":{"coordinate":[{"latitude":$lat,"longitude":$lon},{"latitude":${lat + 0.001},"longitude":$lon}]}}}"""

/** Extracts the requested point so every sampled segment gets distinct coordinates, as in production. */
private fun okFlowFor(url: String, current: Double = 20.0, freeFlow: Double = 50.0): AppResult<HttpResponse> {
    val match = Regex("point=([-0-9.]+),([-0-9.]+)").find(url)!!
    val lat = match.groupValues[1].toDouble()
    val lon = match.groupValues[2].toDouble()
    return AppResult.Success(HttpResponse(200, flowJson(current, freeFlow, lat, lon)))
}

class TrafficSeverityClassifierTest {

    @Test
    fun classifiesFiveLevelsByLiveToFreeFlowRatio() {
        assertEquals(TrafficSeverity.FREE, TrafficSeverityClassifier.classify(55.0, 60.0))
        assertEquals(TrafficSeverity.SLOW, TrafficSeverityClassifier.classify(45.0, 60.0))
        assertEquals(TrafficSeverity.HEAVY, TrafficSeverityClassifier.classify(30.0, 60.0))
        assertEquals(TrafficSeverity.SEVERE, TrafficSeverityClassifier.classify(15.0, 60.0))
        assertEquals(TrafficSeverity.EXTREME, TrafficSeverityClassifier.classify(6.0, 60.0))
    }

    @Test
    fun nearlyStationaryTrafficIsExtremeEvenOnSlowRoads() {
        assertEquals(TrafficSeverity.EXTREME, TrafficSeverityClassifier.classify(3.0, 30.0))
    }

    @Test
    fun unsupportedInputsProduceNoClassification() {
        assertNull(TrafficSeverityClassifier.classify(40.0, 0.0))
        assertNull(TrafficSeverityClassifier.classify(Double.NaN, 50.0))
        assertNull(TrafficSeverityClassifier.classify(-1.0, 50.0))
    }

    @Test
    fun severityColorsAreFixedAndDistinct() {
        val colors = TrafficSeverity.entries.map { it.colorHex }
        assertEquals(TrafficSeverity.entries.size, colors.toSet().size)
        assertEquals("#2E7D32", TrafficSeverity.FREE.colorHex)
        assertEquals("#7F0000", TrafficSeverity.EXTREME.colorHex)
    }
}

class TrafficFlowParserTest {

    @Test
    fun parsesSegmentGeometryAndSeverity() {
        val segment = TrafficFlowParser.parse(flowJson(20.0, 50.0), minConfidence = 0.4)
        assertEquals(TrafficSeverity.HEAVY, segment?.severity)
        assertEquals(2, segment?.coordinates?.size)
        assertEquals(44.501, segment!!.coordinates[1].latitude, 1e-9)
    }

    @Test
    fun closedRoadsAreNotRendered() {
        assertNull(TrafficFlowParser.parse(flowJson(0.0, 50.0, closure = true), 0.4))
    }

    @Test
    fun lowConfidenceEstimatesAreRejected() {
        assertNull(TrafficFlowParser.parse(flowJson(20.0, 50.0, confidence = 0.1), 0.4))
    }

    @Test
    fun malformedPayloadsAreIgnored() {
        assertNull(TrafficFlowParser.parse("not json", 0.4))
        assertNull(TrafficFlowParser.parse("""{"flowSegmentData":{}}""", 0.4))
    }
}

class TrafficRequestBudgetTest {

    @Test
    fun enforcesDailyLimitAndResetsOnNewUtcDay() {
        var now = 0L
        val budget = TrafficRequestBudget(MapKeyValueStore(), dailyLimit = { 2 }, clock = { now })
        assertTrue(budget.tryConsume())
        assertTrue(budget.tryConsume())
        assertTrue(!budget.tryConsume())
        now += 86_400_000L
        assertTrue(budget.tryConsume())
        assertEquals(1L, budget.usedToday())
    }
}

class TrafficManagerTest {

    private val samples = listOf(GeoPoint(44.5, 11.3), GeoPoint(44.6, 11.4), GeoPoint(44.7, 11.5))

    private fun config(apiKey: String = "test-key", ttlMs: Long = 180_000L) = AppConfig(
        tomTomApiKey = apiKey,
        trafficCacheTtlMs = ttlMs,
        trafficBackoffRateLimitedMs = 900_000L,
        trafficBackoffOfflineMs = 60_000L
    )

    private fun manager(
        transport: HttpTransport,
        cfg: AppConfig,
        clock: () -> Long,
        dailyLimit: Int = 600
    ) = TrafficManager(
        httpTransport = transport,
        configProvider = { cfg },
        budget = TrafficRequestBudget(MapKeyValueStore(), dailyLimit = { dailyLimit }, clock = clock),
        clock = clock
    )

    @Test
    fun withoutApiKeyNoRequestIsMadeAndStatusIsNotConfigured() = runBlocking {
        val transport = FakeFlowTransport { okFlowFor(it) }
        val tm = manager(transport, config(apiKey = ""), clock = { 0L })
        assertEquals(TrafficServiceStatus.NOT_CONFIGURED, tm.status.value)
        assertEquals(0, tm.refresh(samples))
        assertTrue(transport.requestedUrls.isEmpty())
        assertTrue(tm.segments.value.isEmpty())
    }

    @Test
    fun publishesSegmentsAndServesRepeatedRefreshesFromCache() = runBlocking {
        val transport = FakeFlowTransport { okFlowFor(it) }
        val tm = manager(transport, config(), clock = { 0L })
        assertEquals(3, tm.refresh(samples))
        assertEquals(TrafficServiceStatus.READY, tm.status.value)
        assertEquals(3, tm.segments.value.size)
        assertTrue(transport.requestedUrls.all { it.contains("key=test-key") && it.contains("unit=KMPH") })

        assertEquals(0, tm.refresh(samples))
        assertEquals(3, transport.requestedUrls.size)
    }

    @Test
    fun expiredResponsesAreFetchedAgainInsteadOfBeingReused() = runBlocking {
        var now = 0L
        val transport = FakeFlowTransport { okFlowFor(it) }
        val tm = manager(transport, config(ttlMs = 1_000L), clock = { now })
        tm.refresh(listOf(samples[0]))
        now = 5_000L
        assertEquals(1, tm.refresh(listOf(samples[0])))
        assertEquals(2, transport.requestedUrls.size)
    }

    @Test
    fun invalidKeyStopsAllFurtherRequests() = runBlocking {
        val transport = FakeFlowTransport {
            AppResult.Success(HttpResponse(403, """{"error":"forbidden"}"""))
        }
        val tm = manager(transport, config(), clock = { 0L })
        tm.refresh(samples)
        assertEquals(TrafficServiceStatus.INVALID_KEY, tm.status.value)
        assertEquals(1, transport.requestedUrls.size)

        tm.refresh(samples)
        assertEquals(1, transport.requestedUrls.size)
        assertTrue(tm.segments.value.isEmpty())
    }

    @Test
    fun rateLimitingBlocksRequestsUntilBackoffExpires() = runBlocking {
        var now = 0L
        var throttle = true
        val transport = FakeFlowTransport {
            if (throttle) AppResult.Success(HttpResponse(429, "")) else okFlowFor(it)
        }
        val tm = manager(transport, config(), clock = { now })
        tm.refresh(samples)
        assertEquals(TrafficServiceStatus.RATE_LIMITED, tm.status.value)
        assertEquals(1, transport.requestedUrls.size)

        now = 100_000L
        assertEquals(0, tm.refresh(samples))
        assertEquals(1, transport.requestedUrls.size)

        now = 1_000_000L
        throttle = false
        assertEquals(3, tm.refresh(samples))
        assertEquals(TrafficServiceStatus.READY, tm.status.value)
    }

    @Test
    fun networkFailureMarksServiceOfflineAndStopsTheBatch() = runBlocking {
        val transport = FakeFlowTransport {
            AppResult.Error(kind = ErrorKind.NO_NETWORK, userMessage = "offline")
        }
        val tm = manager(transport, config(), clock = { 0L })
        tm.refresh(samples)
        assertEquals(TrafficServiceStatus.OFFLINE, tm.status.value)
        assertEquals(1, transport.requestedUrls.size)
        assertTrue(tm.segments.value.isEmpty())
    }

    @Test
    fun dailyBudgetPreventsRequestsBeyondTheLimit() = runBlocking {
        val transport = FakeFlowTransport { okFlowFor(it) }
        val tm = manager(transport, config(), clock = { 0L }, dailyLimit = 2)
        assertEquals(2, tm.refresh(samples))
        assertEquals(TrafficServiceStatus.BUDGET_EXHAUSTED, tm.status.value)
        assertEquals(2, transport.requestedUrls.size)
    }

    @Test
    fun malformedBodyIsCachedAsNoDataWithoutCrashing() = runBlocking {
        val transport = FakeFlowTransport { AppResult.Success(HttpResponse(200, "<html>")) }
        val tm = manager(transport, config(), clock = { 0L })
        assertEquals(3, tm.refresh(samples))
        assertTrue(tm.segments.value.isEmpty())
        assertEquals(TrafficServiceStatus.READY, tm.status.value)
    }

    @Test
    fun clearSegmentsStopsPublishingWithoutDroppingCache() = runBlocking {
        val transport = FakeFlowTransport { okFlowFor(it) }
        val tm = manager(transport, config(), clock = { 0L })
        tm.refresh(samples)
        tm.clearSegments()
        assertTrue(tm.segments.value.isEmpty())
        assertEquals(0, tm.refresh(samples))
    }
}
