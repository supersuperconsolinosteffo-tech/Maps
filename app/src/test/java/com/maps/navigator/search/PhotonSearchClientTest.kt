package com.maps.navigator.search

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.ErrorKind
import com.maps.navigator.core.HttpResponse
import com.maps.navigator.core.HttpTransport
import com.maps.navigator.util.GeoPoint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotonSearchClientTest {

    private class FakeHttpTransport(
        private val responder: (String) -> AppResult<HttpResponse>
    ) : HttpTransport {
        val requestedUrls = mutableListOf<String>()

        override suspend fun get(
            url: String,
            headers: Map<String, String>,
            connectTimeoutMs: Int,
            readTimeoutMs: Int
        ): AppResult<HttpResponse> {
            requestedUrls.add(url)
            return responder(url)
        }
    }

    @Test
    fun validResponse_parsesItalianAddressHouseNumberCityPoiAndSkipsMissingCoordinates() = runBlocking {
        val payload = """
            {
              "type": "FeatureCollection",
              "features": [
                {
                  "type": "Feature",
                  "geometry": { "type": "Point", "coordinates": [11.3428, 44.4981] },
                  "properties": {
                    "osm_id": 1001,
                    "osm_key": "building",
                    "osm_value": "house",
                    "street": "Via dell'Indipendenza",
                    "housenumber": "24",
                    "postcode": "40121",
                    "city": "Bologna",
                    "country": "Italia"
                  }
                },
                {
                  "type": "Feature",
                  "geometry": { "type": "Point", "coordinates": [11.4048, 44.4712] },
                  "properties": {
                    "osm_id": 1002,
                    "osm_key": "amenity",
                    "osm_value": "pharmacy",
                    "name": "Farmacia Comunale San Lazzaro",
                    "street": "Via Emilia",
                    "housenumber": "98",
                    "city": "San Lazzaro di Savena",
                    "country": "Italy"
                  }
                },
                {
                  "type": "Feature",
                  "geometry": { "type": "Point", "coordinates": [] },
                  "properties": { "name": "Missing Coords Entry" }
                },
                {
                  "type": "Feature",
                  "geometry": { "type": "Point", "coordinates": [999.0, -999.0] },
                  "properties": { "name": "Invalid Coords Entry" }
                }
              ]
            }
        """.trimIndent()

        val transport = FakeHttpTransport {
            AppResult.Success(HttpResponse(200, payload))
        }
        val client = PhotonSearchClient(transport) { AppConfig() }
        val userBias = GeoPoint(44.4700, 11.4000)

        val result = client.search("Via Indipendenza", biasLocation = userBias, limit = 6, languageCode = "it")
        assertTrue(result is AppResult.Success)
        val items = (result as AppResult.Success).data
        assertEquals(2, items.size)

        // Verify public Photon URL safely uses lang=default and includes geographic bias
        assertEquals(1, transport.requestedUrls.size)
        val sentUrl = transport.requestedUrls.first()
        assertTrue(sentUrl.contains("lang=default"))
        assertTrue(sentUrl.contains("lat=44.47000"))
        assertTrue(sentUrl.contains("lon=11.40000"))

        assertEquals("Via dell'Indipendenza 24", items[0].title)
        assertTrue(items[0].subtitle.contains("40121 Bologna"))
        assertEquals("Indirizzo", items[0].categoryLabel)
        assertNotNull(items[0].distanceFromUserMeters)

        assertEquals("Farmacia Comunale San Lazzaro", items[1].title)
        assertEquals("Farmacia", items[1].categoryLabel)
        assertEquals("Italia", items[1].country)
    }

    @Test
    fun emptyQueryNoResultsInvalidJsonAndHttpErrors_handledCleanly() = runBlocking {
        // 1. Empty query does not issue HTTP call
        val emptyTransport = FakeHttpTransport {
            throw AssertionError("Should not invoke HTTP for blank query")
        }
        val emptyClient = PhotonSearchClient(emptyTransport) { AppConfig() }
        val blankRes = emptyClient.search("   ")
        assertTrue(blankRes is AppResult.Success)
        assertTrue((blankRes as AppResult.Success).data.isEmpty())

        // 2. Empty features array -> empty list
        val noResultClient = PhotonSearchClient(
            FakeHttpTransport { AppResult.Success(HttpResponse(200, """{"type":"FeatureCollection","features":[]}""")) }
        ) { AppConfig() }
        val noRes = noResultClient.search("XyzUnknownPlace")
        assertTrue(noRes is AppResult.Success)
        assertTrue((noRes as AppResult.Success).data.isEmpty())

        // 3. Invalid JSON -> ErrorKind.INVALID_RESPONSE
        val invalidJsonClient = PhotonSearchClient(
            FakeHttpTransport { AppResult.Success(HttpResponse(200, "{corrupted-json")) }
        ) { AppConfig() }
        val badJson = invalidJsonClient.search("Roma")
        assertTrue(badJson is AppResult.Error)
        assertEquals(ErrorKind.INVALID_RESPONSE, (badJson as AppResult.Error).kind)

        // 4. HTTP 503 -> ErrorKind.SERVER_ERROR
        val serverErrClient = PhotonSearchClient(
            FakeHttpTransport { AppResult.Success(HttpResponse(503, "Service Unavailable")) }
        ) { AppConfig() }
        val httpErr = serverErrClient.search("Milano")
        assertTrue(httpErr is AppResult.Error)
        assertEquals(ErrorKind.SERVER_ERROR, (httpErr as AppResult.Error).kind)
    }
}
