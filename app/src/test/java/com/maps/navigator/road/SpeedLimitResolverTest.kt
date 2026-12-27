package com.maps.navigator.road

import com.maps.navigator.location.OsmMaxSpeedParser
import com.maps.navigator.location.SpeedLimitInfo
import com.maps.navigator.location.SpeedLimitSource
import com.maps.navigator.util.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private fun way(
    id: Long,
    coords: List<GeoPoint>,
    maxspeed: String? = null,
    forward: String? = null,
    backward: String? = null,
    oneway: OneWayDirection = OneWayDirection.NONE,
    highway: String = "primary"
) = OsmWay(
    id = id,
    highway = highway,
    oneway = oneway,
    maxspeedRaw = maxspeed,
    maxspeedForwardRaw = forward,
    maxspeedBackwardRaw = backward,
    geometry = coords
)

/** North-south road through lon 11.3, about 1 km long. */
private val northRoad = listOf(GeoPoint(44.500, 11.300), GeoPoint(44.510, 11.300))
private val onRoad = GeoPoint(44.505, 11.300)

class MaxSpeedParserTest {

    @Test
    fun parsesKmhMphAndItalianPresets() {
        assertEquals(SpeedLimitInfo(50, SpeedLimitSource.EXPLICIT_MAP_DATA), OsmMaxSpeedParser.parse("50"))
        assertEquals(SpeedLimitInfo(50, SpeedLimitSource.EXPLICIT_MAP_DATA), OsmMaxSpeedParser.parse("50 km/h"))
        assertEquals(SpeedLimitInfo(48, SpeedLimitSource.EXPLICIT_MAP_DATA), OsmMaxSpeedParser.parse("30 mph"))
        assertEquals(SpeedLimitInfo(50, SpeedLimitSource.GENERAL_LEGAL_DEFAULT), OsmMaxSpeedParser.parse("IT:urban"))
        assertEquals(SpeedLimitInfo(90, SpeedLimitSource.GENERAL_LEGAL_DEFAULT), OsmMaxSpeedParser.parse("IT:rural"))
        assertEquals(SpeedLimitInfo(130, SpeedLimitSource.GENERAL_LEGAL_DEFAULT), OsmMaxSpeedParser.parse("IT:motorway"))
    }

    @Test
    fun missingUnknownAndConditionalValuesNeverInventALimit() {
        assertEquals(SpeedLimitInfo.UNAVAILABLE, OsmMaxSpeedParser.parse(null))
        assertEquals(SpeedLimitInfo.UNAVAILABLE, OsmMaxSpeedParser.parse(""))
        assertEquals(SpeedLimitInfo.UNAVAILABLE, OsmMaxSpeedParser.parse("none"))
        assertEquals(SpeedLimitInfo.UNAVAILABLE, OsmMaxSpeedParser.parse("variable"))
        assertEquals(SpeedLimitInfo.UNAVAILABLE, OsmMaxSpeedParser.parse("50 @ (Mo-Fr 07:00-19:00)"))
        assertEquals(SpeedLimitInfo.UNAVAILABLE, OsmMaxSpeedParser.parse("999"))
        assertEquals(null, OsmMaxSpeedParser.parseKmh("IT:unknown"))
    }
}

class SpeedLimitResolverTest {

    @Test
    fun explicitSymmetricLimitIsUsedWithoutHeading() {
        val ways = listOf(way(1, northRoad, maxspeed = "50"))
        val result = SpeedLimitResolver.resolve(onRoad, null, ways, 25.0)
        assertTrue(result is SpeedLimitResolution.Matched)
        assertEquals(SpeedLimitInfo(50, SpeedLimitSource.EXPLICIT_MAP_DATA), result.info)
    }

    @Test
    fun pointFarFromAnyRoadReturnsNoRoadAndUnavailable() {
        val ways = listOf(way(1, northRoad, maxspeed = "50"))
        val result = SpeedLimitResolver.resolve(GeoPoint(44.6, 11.3), 0f, ways, 25.0)
        assertEquals(SpeedLimitResolution.Rejected(SpeedLimitRejection.NO_WAY_IN_RADIUS), result)
        assertEquals(SpeedLimitInfo.UNAVAILABLE, result.info)
    }

    @Test
    fun parallelRoadOutsideMatchRadiusIsIgnored() {
        // Roughly 60 m east of the driven road, so it is outside the 25 m radius.
        val parallel = listOf(GeoPoint(44.500, 11.3008), GeoPoint(44.510, 11.3008))
        val ways = listOf(way(1, northRoad, maxspeed = "50"), way(2, parallel, maxspeed = "30"))
        val result = SpeedLimitResolver.resolve(onRoad, 0f, ways, 25.0)
        assertEquals(1L, (result as SpeedLimitResolution.Matched).wayId)
        assertEquals(50, result.info.limitKmh)
    }

    @Test
    fun closerRoadWinsOverNearbyParallelRoadEvenWhenBothInRadius() {
        // Parallel street about 23 m east: inside the radius but farther than the driven road.
        val parallel = listOf(GeoPoint(44.500, 11.3003), GeoPoint(44.510, 11.3003))
        val ways = listOf(way(1, northRoad, maxspeed = "50"), way(2, parallel, maxspeed = "30"))
        val result = SpeedLimitResolver.resolve(onRoad, 0f, ways, 25.0)
        assertEquals(1L, (result as SpeedLimitResolution.Matched).wayId)
        assertEquals(50, result.info.limitKmh)
    }

    @Test
    fun oppositeCarriagewayIsSeparatedByHeadingForOneWayRoads() {
        val southbound = listOf(northRoad[1], northRoad[0])
        val ways = listOf(
            way(1, northRoad, maxspeed = "50", oneway = OneWayDirection.FORWARD),
            way(2, southbound, maxspeed = "70", oneway = OneWayDirection.FORWARD)
        )
        val north = SpeedLimitResolver.resolve(onRoad, 0f, ways, 25.0)
        assertEquals(50, north.info.limitKmh)
        val south = SpeedLimitResolver.resolve(onRoad, 180f, ways, 25.0)
        assertEquals(70, south.info.limitKmh)
    }

    @Test
    fun directionalLimitUsesTravelDirectionWhenHeadingIsReliable() {
        val ways = listOf(way(1, northRoad, forward = "90", backward = "70"))
        val forward = SpeedLimitResolver.resolve(onRoad, 0f, ways, 25.0)
        assertEquals(90, forward.info.limitKmh)
        val backward = SpeedLimitResolver.resolve(onRoad, 180f, ways, 25.0)
        assertEquals(70, backward.info.limitKmh)
    }

    @Test
    fun directionalLimitIsNotGuessedWhenDirectionIsUnknown() {
        val ways = listOf(way(1, northRoad, forward = "90", backward = "70"))
        val result = SpeedLimitResolver.resolve(onRoad, null, ways, 25.0)
        assertEquals(SpeedLimitInfo.UNAVAILABLE, result.info)
    }

    @Test
    fun crossingRoadsWithDifferentLimitsAreAmbiguousWithoutHeading() {
        val crossing = listOf(GeoPoint(44.505, 11.299), GeoPoint(44.505, 11.301))
        val ways = listOf(way(1, northRoad, maxspeed = "50"), way(2, crossing, maxspeed = "30"))
        val result = SpeedLimitResolver.resolve(GeoPoint(44.505, 11.300), null, ways, 25.0)
        assertEquals(SpeedLimitResolution.Rejected(SpeedLimitRejection.AMBIGUOUS_NEARBY_ROADS), result)
        assertEquals(SpeedLimitInfo.UNAVAILABLE, result.info)
    }

    @Test
    fun gpsNoiseWithinHeadingPenaltyDoesNotChangeTheMatchedRoad() {
        val crossing = listOf(GeoPoint(44.5049, 11.2995), GeoPoint(44.5049, 11.3005))
        val ways = listOf(way(1, northRoad, maxspeed = "50"), way(2, crossing, maxspeed = "30"))
        val result = SpeedLimitResolver.resolve(onRoad, 5f, ways, 25.0)
        assertEquals(1L, (result as SpeedLimitResolution.Matched).wayId)
        assertEquals(50, result.info.limitKmh)
    }

    @Test
    fun managerResetsToUnavailableAfterReset() {
        val manager = SpeedLimitManager()
        val ways = listOf(way(1, northRoad, maxspeed = "50"))
        manager.update(onRoad, 0f, ways, 25.0)
        assertEquals(50, manager.info.value.limitKmh)
        manager.reset()
        assertEquals(SpeedLimitInfo.UNAVAILABLE, manager.info.value)
    }

    @Test
    fun footwaysAreNotSpeedLimitCandidatesAfterParsing() {
        val json = """{"elements":[{"type":"way","id":9,"tags":{"highway":"footway","maxspeed":"10"},
            "geometry":[{"lat":44.5,"lon":11.3},{"lat":44.51,"lon":11.3}]}]}"""
        assertTrue(OverpassParser.parseWays(json)!!.isEmpty())
    }
}
