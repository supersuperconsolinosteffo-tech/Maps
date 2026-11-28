package com.maps.navigator.util

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.location.OsmMaxSpeedParser
import com.maps.navigator.search.GeocodingProvider
import com.maps.navigator.search.SearchRepository
import com.maps.navigator.search.SearchResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class SearchRepositoryAndFormattersTest {

    @Test
    fun distanceFormatter_formatsMetersBelow1000AndKilometersAbove1000() {
        assertEquals("0 m", DistanceFormatter.format(0.0))
        assertEquals("15 m", DistanceFormatter.format(14.2))
        assertEquals("250 m", DistanceFormatter.format(248.0))
        assertEquals("990 m", DistanceFormatter.format(994.0))
        assertEquals("1.0 km", DistanceFormatter.format(1000.0))
        assertEquals("8.4 km", DistanceFormatter.format(8420.0))
        assertEquals("125 km", DistanceFormatter.format(125_400.0))
    }

    @Test
    fun timeFormatter_formatsDurationsEtaAndAlternativeDeltas() {
        assertEquals("< 1 min", TimeFormatter.formatDuration(20.0))
        assertEquals("12 min", TimeFormatter.formatDuration(720.0))
        assertEquals("1 h 15 min", TimeFormatter.formatDuration(4500.0))

        assertEquals("Durata simile", TimeFormatter.formatAlternativeDelta(620.0, 600.0))
        assertEquals("+2 min", TimeFormatter.formatAlternativeDelta(720.0, 600.0))
        assertEquals("+4 min", TimeFormatter.formatAlternativeDelta(840.0, 600.0))

        // 2026-11-28T18:30:00Z + 12 minutes = 18:42 UTC
        val fixedEpoch = 1795890600_000L
        assertEquals("18:42", TimeFormatter.formatEta(720.0, fixedEpoch, ZoneId.of("UTC")))
    }

    @Test
    fun osmMaxSpeedParser_parsesExplicitTagsAndNeverInventsValues() {
        assertEquals(50, OsmMaxSpeedParser.parseKmh("50"))
        assertEquals(70, OsmMaxSpeedParser.parseKmh("70 km/h"))
        assertEquals(48, OsmMaxSpeedParser.parseKmh("30 mph"))
        assertEquals(50, OsmMaxSpeedParser.parseKmh("IT:urban"))
        assertEquals(90, OsmMaxSpeedParser.parseKmh("IT:rural"))
        assertEquals(130, OsmMaxSpeedParser.parseKmh("IT:motorway"))

        assertNull(OsmMaxSpeedParser.parseKmh(null))
        assertNull(OsmMaxSpeedParser.parseKmh(""))
        assertNull(OsmMaxSpeedParser.parseKmh("none"))
        assertNull(OsmMaxSpeedParser.parseKmh("signals"))
        assertNull(OsmMaxSpeedParser.parseKmh("primary"))
    }

    @Test
    fun searchRepository_cachesRepeatedQueriesAndEnforcesMinimumQueryLength() = runBlocking {
        var providerCalls = 0
        val fakePhoton = object : GeocodingProvider {
            override val supportsAutocomplete: Boolean = true
            override suspend fun search(
                query: String,
                biasLocation: GeoPoint?,
                limit: Int,
                languageCode: String
            ): AppResult<List<SearchResult>> {
                providerCalls++
                return AppResult.Success(
                    listOf(
                        SearchResult(
                            id = "1",
                            title = "Via Roma",
                            subtitle = "Bologna",
                            city = "Bologna",
                            street = "Via Roma",
                            houseNumber = null,
                            postcode = "40121",
                            country = "Italia",
                            categoryLabel = "Strada",
                            latitude = 44.4949,
                            longitude = 11.3426
                        )
                    )
                )
            }
        }

        val repo = SearchRepository(
            autocompleteProvider = fakePhoton,
            configProvider = { AppConfig(searchMinQueryLength = 3, searchCacheMaxEntries = 8) }
        )

        // Fewer than 3 chars -> 0 network calls
        val shortRes = repo.autocomplete("Vi", null)
        assertTrue((shortRes as AppResult.Success).data.isEmpty())
        assertEquals(0, providerCalls)

        // First valid query -> 1 network call
        val first = repo.autocomplete("Via Roma", GeoPoint(44.49, 11.34))
        assertEquals(1, (first as AppResult.Success).data.size)
        assertEquals(1, providerCalls)

        // Repeated identical query with minor GPS drift -> served from cache (still 1 network call!)
        val second = repo.autocomplete("  via   roma ", GeoPoint(44.4902, 11.3401))
        assertEquals(1, (second as AppResult.Success).data.size)
        assertEquals(1, providerCalls)
    }
}
