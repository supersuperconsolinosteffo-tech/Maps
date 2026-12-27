package com.maps.navigator.road

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.DispatcherProvider
import com.maps.navigator.core.HttpResponse
import com.maps.navigator.core.HttpTransport
import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private object UnconfinedDispatchers : DispatcherProvider {
    override val main: CoroutineDispatcher = Dispatchers.Unconfined
    override val io: CoroutineDispatcher = Dispatchers.Unconfined
    override val default: CoroutineDispatcher = Dispatchers.Unconfined
}

private const val POI_JSON = """
{"elements":[
 {"type":"node","id":1,"lat":44.5001,"lon":11.3001,"tags":{"highway":"speed_camera","direction":"180"}},
 {"type":"node","id":2,"lat":44.5002,"lon":11.3002,"tags":{"highway":"traffic_signals","name":"Semaforo centro"}},
 {"type":"node","id":3,"lat":44.5003,"lon":11.3003,"tags":{"highway":"stop"}},
 {"type":"node","id":4,"lat":91.0,"lon":11.3,"tags":{"highway":"speed_camera"}},
 {"type":"node","id":5,"lat":44.5004,"lon":11.3004,"tags":{"highway":"traffic_signals"}}
]}"""

private const val WAY_JSON = """
{"elements":[
 {"type":"way","id":10,"tags":{"highway":"primary","maxspeed":"50"},
  "geometry":[{"lat":44.50,"lon":11.30},{"lat":44.51,"lon":11.30}]},
 {"type":"way","id":11,"tags":{"highway":"motorway","maxspeed:forward":"130","maxspeed:backward":"110"},
  "geometry":[{"lat":44.50,"lon":11.31},{"lat":44.51,"lon":11.31}]},
 {"type":"way","id":12,"tags":{"highway":"footway"},
  "geometry":[{"lat":44.50,"lon":11.32},{"lat":44.51,"lon":11.32}]},
 {"type":"way","id":13,"tags":{"highway":"residential","oneway":"yes"},
  "geometry":[{"lat":44.50,"lon":11.33}]}
]}"""

class OverpassParserTest {

    @Test
    fun parsesCamerasAndSignalsOnlyAndRejectsInvalidCoordinates() {
        val pois = OverpassParser.parsePois(POI_JSON)!!
        assertEquals(listOf(1L, 2L, 5L), pois.map { it.id })
        assertEquals(RoadFeatureKind.SPEED_CAMERA, pois[0].kind)
        assertEquals(180f, pois[0].directionDegrees)
        assertEquals(RoadFeatureKind.TRAFFIC_SIGNAL, pois[1].kind)
        assertEquals("Semaforo centro", pois[1].name)
        assertNull(pois[2].name)
    }

    @Test
    fun parsesDriveableWaysAndSkipsGeometryLessElements() {
        val ways = OverpassParser.parseWays(WAY_JSON)!!
        assertEquals(listOf(10L, 11L), ways.map { it.id })
        assertEquals("50", ways[0].maxspeedRaw)
        assertEquals("130", ways[1].maxspeedForwardRaw)
        assertEquals("110", ways[1].maxspeedBackwardRaw)
        assertEquals(OneWayDirection.FORWARD, ways[1].oneway)
    }

    @Test
    fun invalidDocumentsReturnNullNotEmptyData() {
        assertNull(OverpassParser.parsePois("<html>rate limited</html>"))
        assertNull(OverpassParser.parseWays("{}"))
    }

    @Test
    fun onewayParsingHandlesImpliedMotorwayAndReversedWays() {
        assertEquals(OneWayDirection.FORWARD, OverpassParser.parseOneway("", "motorway"))
        assertEquals(OneWayDirection.NONE, OverpassParser.parseOneway("", "primary"))
        assertEquals(OneWayDirection.REVERSED, OverpassParser.parseOneway("-1", "primary"))
        assertEquals(OneWayDirection.NONE, OverpassParser.parseOneway("no", "motorway"))
    }

    @Test
    fun queryBuilderUsesBoundingBoxAndDriveableHighwayFilter() {
        val bounds = GeoBounds(44.5, 11.3, 44.55, 11.35)
        val poiQuery = OverpassQueryBuilder.build(bounds, OverpassQueryKind.POIS)
        assertTrue(poiQuery.contains("node[\"highway\"=\"speed_camera\"](44.5,11.3,44.55,11.35)"))
        assertTrue(poiQuery.contains("traffic_signals"))
        val wayQuery = OverpassQueryBuilder.build(bounds, OverpassQueryKind.WAYS)
        assertTrue(wayQuery.contains("primary"))
        assertFalse(wayQuery.contains("footway"))
        assertTrue(wayQuery.endsWith("out geom;"))
    }
}

class GeoGridTest {

    private val grid = GeoGrid(0.01)

    @Test
    fun mapsPointsToCellsAndBackToBounds() {
        val cell = grid.cellOf(GeoPoint(44.505, 11.305))
        val bounds = grid.boundsOf(cell)
        assertTrue(GeoGrid.containsPoint(bounds, GeoPoint(44.505, 11.305)))
        assertEquals(9, grid.neighborhood(GeoPoint(44.505, 11.305)).size)
    }

    @Test
    fun cappedCellCoverageKeepsCellsNearestTheCenter() {
        val bounds = GeoBounds(44.0, 11.0, 44.1, 11.1)
        val center = GeoPoint(44.05, 11.05)
        val cells = GeoGrid(0.01).cellsCovering(bounds, center, maxCells = 4)
        assertEquals(4, cells.size)
        val centerCell = GeoGrid(0.01).cellOf(center)
        assertTrue(cells.first().latIndex in (centerCell.latIndex - 1)..(centerCell.latIndex + 1))
    }

    @Test
    fun routeCellsAreDistinctInTravelOrderAndCapped() {
        val route = listOf(
            GeoPoint(44.500, 11.300), GeoPoint(44.501, 11.300),
            GeoPoint(44.520, 11.300), GeoPoint(44.540, 11.300)
        )
        val cells = GeoGrid(0.01).cellsAlongPolyline(route, maxCells = 2)
        assertEquals(2, cells.size)
        assertEquals(GeoGrid(0.01).cellOf(route[0]), cells[0])
    }
}

class RoadDataRepositoryTest {

    private val wayBody = """{"elements":[{"type":"way","id":7,"tags":{"highway":"primary"},
        "geometry":[{"lat":44.5,"lon":11.3},{"lat":44.51,"lon":11.3}]}]}"""

    private fun config(maxWayCells: Int = 12, ttlMs: Long = 86_400_000L) = AppConfig(
        overpassMinIntervalMs = 0L,
        overpassBackoffMs = 60_000L,
        roadWayCacheMaxCells = maxWayCells,
        roadDataTtlMs = ttlMs
    )

    private class CountingTransport(
        private val responder: (String) -> AppResult<HttpResponse>
    ) : HttpTransport {
        var calls = 0
        override suspend fun get(
            url: String,
            headers: Map<String, String>,
            connectTimeoutMs: Int,
            readTimeoutMs: Int
        ): AppResult<HttpResponse> {
            calls++
            return responder(url)
        }
    }

    private fun cellAt(lat: Double, lon: Double, repo: RoadDataRepository) = repo.waysGrid.cellOf(GeoPoint(lat, lon))

    @Test
    fun cachesCellsSoRepeatedLoadsDoNotHitTheNetwork() = runBlocking {
        val transport = CountingTransport { AppResult.Success(HttpResponse(200, wayBody)) }
        val cfg = config()
        val repo = RoadDataRepository(transport, { cfg }, UnconfinedDispatchers, clock = { 0L })
        val cell = cellAt(44.5, 11.3, repo)

        assertEquals(1, repo.ensureWays(listOf(cell)))
        assertEquals(1, transport.calls)
        assertEquals(1, repo.ensureWays(listOf(cell)))
        assertEquals(1, transport.calls)
        assertEquals(listOf(7L), repo.cachedWays(listOf(cell)).map { it.id })
        assertEquals(RoadDataStatus.READY, repo.status.value)
    }

    @Test
    fun rateLimitedResponseTriggersBackoffWithoutRetryLoops() = runBlocking {
        var now = 0L
        val transport = CountingTransport { AppResult.Success(HttpResponse(429, "")) }
        val cfg = config()
        val repo = RoadDataRepository(transport, { cfg }, UnconfinedDispatchers, clock = { now })
        val cell = cellAt(44.5, 11.3, repo)

        assertEquals(0, repo.ensureWays(listOf(cell)))
        assertEquals(RoadDataStatus.UNAVAILABLE, repo.status.value)
        assertEquals(1, transport.calls)

        now = 30_000L
        assertEquals(0, repo.ensureWays(listOf(cell)))
        assertEquals(1, transport.calls)

        now = 120_000L
        assertEquals(0, repo.ensureWays(listOf(cell)))
        assertEquals(2, transport.calls)
    }

    @Test
    fun malformedResponseIsTreatedAsUnavailableAndNotCached() = runBlocking {
        val transport = CountingTransport { AppResult.Success(HttpResponse(200, "<html>")) }
        val cfg = config()
        val repo = RoadDataRepository(transport, { cfg }, UnconfinedDispatchers, clock = { 0L })
        val cell = cellAt(44.5, 11.3, repo)
        assertEquals(0, repo.ensureWays(listOf(cell)))
        assertFalse(repo.hasWays(cell))
        assertEquals(RoadDataStatus.UNAVAILABLE, repo.status.value)
    }

    @Test
    fun boundedLruEvictsLeastRecentlyUsedCells() = runBlocking {
        val transport = CountingTransport { AppResult.Success(HttpResponse(200, wayBody)) }
        val cfg = config(maxWayCells = 2)
        val repo = RoadDataRepository(transport, { cfg }, UnconfinedDispatchers, clock = { 0L })
        val a = GridCell(4450, 1130)
        val b = GridCell(4451, 1130)
        val c = GridCell(4452, 1130)
        repo.ensureWays(listOf(a, b))
        repo.ensureWays(listOf(c))
        assertFalse(repo.hasWays(a))
        assertTrue(repo.hasWays(b))
        assertTrue(repo.hasWays(c))
    }

    @Test
    fun expiredCellsAreRefetched() = runBlocking {
        var now = 0L
        val transport = CountingTransport { AppResult.Success(HttpResponse(200, wayBody)) }
        val cfg = config(ttlMs = 1_000L)
        val repo = RoadDataRepository(transport, { cfg }, UnconfinedDispatchers, clock = { now })
        val cell = cellAt(44.5, 11.3, repo)
        repo.ensureWays(listOf(cell))
        now = 2_000L
        assertFalse(repo.hasWays(cell))
        repo.ensureWays(listOf(cell))
        assertEquals(2, transport.calls)
    }

    @Test
    fun cachedQueriesNeverTriggerNetworkAccess() {
        val transport = CountingTransport { AppResult.Success(HttpResponse(200, wayBody)) }
        val cfg = config()
        val repo = RoadDataRepository(transport, { cfg }, UnconfinedDispatchers, clock = { 0L })
        assertTrue(repo.cachedWays(listOf(GridCell(1, 1))).isEmpty())
        assertTrue(repo.cachedPois(listOf(GridCell(1, 1))).isEmpty())
        assertEquals(0, transport.calls)
    }
}

class OverpassRemarkAndFailureParsingTest {

    @Test
    fun serverSideErrorRemarksAreDetected() {
        assertTrue(OverpassParser.isServerErrorRemark("runtime error: Query timed out in \"query\" after 25 seconds"))
        assertTrue(OverpassParser.isServerErrorRemark("runtime error: Query run out of memory"))
        assertFalse(OverpassParser.isServerErrorRemark(null))
        assertFalse(OverpassParser.isServerErrorRemark(""))
    }

    @Test
    fun runtimeErrorDocumentIsAFailureNotEmptyData() {
        val body = """{"elements":[],"remark":"runtime error: Query timed out"}"""
        assertNull(OverpassParser.parseWays(body))
        assertNull(OverpassParser.parsePois(body))
    }

    @Test
    fun genuinelyEmptyResultIsValidEmptyData() {
        assertTrue(OverpassParser.parseWays("""{"elements":[]}""")!!.isEmpty())
    }

    @Test
    fun paddedLookupRequestsOnlyTheCellsTheRadiusTouches() {
        val grid = GeoGrid(0.01)
        // Well inside a cell: only one cell is needed.
        assertEquals(1, grid.cellsAround(GeoPoint(44.5050, 11.3050), 0.0006).size)
        // Near the eastern edge of a cell: the neighbour is needed too, centre first.
        val edge = grid.cellsAround(GeoPoint(44.5050, 11.3099), 0.0006)
        assertEquals(2, edge.size)
        assertEquals(grid.cellOf(GeoPoint(44.5050, 11.3099)), edge.first())
    }

    @Test
    fun gridNeighbourhoodPutsCentreCellFirst() {
        val grid = GeoGrid(0.01)
        val point = GeoPoint(44.505, 11.305)
        assertEquals(grid.cellOf(point), grid.neighborhood(point).first())
    }
}
