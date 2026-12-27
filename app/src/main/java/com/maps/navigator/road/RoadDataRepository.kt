package com.maps.navigator.road

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.BoundedTtlCache
import com.maps.navigator.core.DispatcherProvider
import com.maps.navigator.core.HttpTransport
import com.maps.navigator.util.GeoBounds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class RoadDataStatus { IDLE, LOADING, READY, UNAVAILABLE }

/**
 * Single access point for OpenStreetMap road data (speed-limit ways, speed cameras,
 * traffic signals). Responsibilities:
 *  - caches each grid cell with a TTL and bounded LRU size;
 *  - serialises Overpass requests (one at a time, minimum spacing) so that concurrent
 *    callers never overload the public endpoint and duplicate cells are fetched once;
 *  - backs off after rate-limit, gateway-timeout, or network failures;
 *  - parses responses off the main thread and never throws into navigation code.
 */
class RoadDataRepository(
    httpTransport: HttpTransport,
    private val configProvider: () -> AppConfig,
    private val dispatchers: DispatcherProvider,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val client = OverpassClient(httpTransport, configProvider)
    val waysGrid = GeoGrid(GeoGrid.WAY_CELL_DEGREES)
    val poiGrid = GeoGrid(GeoGrid.POI_CELL_DEGREES)

    private val wayCache = BoundedTtlCache<GridCell, List<OsmWay>>(
        maxEntries = configProvider().roadWayCacheMaxCells,
        ttlMs = { configProvider().roadDataTtlMs },
        clock = clock
    )
    private val poiCache = BoundedTtlCache<GridCell, List<RoadPoi>>(
        maxEntries = configProvider().roadPoiCacheMaxCells,
        ttlMs = { configProvider().roadDataTtlMs },
        clock = clock
    )

    private val requestGate = Mutex()
    private var lastRequestAtMs = 0L
    private var blockedUntilMs = 0L

    private val _status = MutableStateFlow(RoadDataStatus.IDLE)
    val status: StateFlow<RoadDataStatus> = _status.asStateFlow()

    /** Cached ways for [cells], de-duplicated by id. Never triggers network access. */
    fun cachedWays(cells: Collection<GridCell>): List<OsmWay> {
        val byId = LinkedHashMap<Long, OsmWay>()
        for (cell in cells) {
            wayCache.get(cell)?.forEach { byId.putIfAbsent(it.id, it) }
        }
        return byId.values.toList()
    }

    /** Cached POIs for [cells], de-duplicated by id. Never triggers network access. */
    fun cachedPois(cells: Collection<GridCell>): List<RoadPoi> {
        val byId = LinkedHashMap<Long, RoadPoi>()
        for (cell in cells) {
            poiCache.get(cell)?.forEach { byId.putIfAbsent(it.id, it) }
        }
        return byId.values.toList()
    }

    fun hasWays(cell: GridCell): Boolean = wayCache.contains(cell)
    fun hasPois(cell: GridCell): Boolean = poiCache.contains(cell)

    /** Loads any uncached [cells] of the given kind. Returns the number of cells that are now cached. */
    suspend fun ensureWays(cells: List<GridCell>): Int {
        var loaded = 0
        for (cell in cells) {
            if (wayCache.contains(cell)) {
                RoadDiagnostics.overpass(OverpassQueryKind.WAYS, OverpassOutcome.CACHE_HIT)
                loaded++
                continue
            }
            val bounds = waysGrid.boundsOf(cell)
            val ok = fetchCell(OverpassQueryKind.WAYS, bounds) { raw ->
                OverpassParser.parseWays(raw)
            }?.let { wayCache.put(cell, it); true } ?: false
            if (ok) loaded++
        }
        return loaded
    }

    suspend fun ensurePois(cells: List<GridCell>): Int {
        var loaded = 0
        for (cell in cells) {
            if (poiCache.contains(cell)) {
                RoadDiagnostics.overpass(OverpassQueryKind.POIS, OverpassOutcome.CACHE_HIT)
                loaded++
                continue
            }
            val bounds = poiGrid.boundsOf(cell)
            val ok = fetchCell(OverpassQueryKind.POIS, bounds) { raw ->
                OverpassParser.parsePois(raw)
            }?.let { poiCache.put(cell, it); true } ?: false
            if (ok) loaded++
        }
        return loaded
    }

    /**
     * Performs one gated request. Returns the parsed payload, or `null` when the request
     * was skipped (backoff active), failed, or the response was malformed. Cancellation
     * is always re-thrown so obsolete work stops immediately.
     */
    private suspend fun <T> fetchCell(
        kind: OverpassQueryKind,
        bounds: GeoBounds,
        parse: (String) -> T?
    ): T? = requestGate.withLock {
        val now = clock()
        if (now < blockedUntilMs) {
            _status.value = RoadDataStatus.UNAVAILABLE
            RoadDiagnostics.overpass(kind, OverpassOutcome.SKIPPED_BACKOFF)
            return@withLock null
        }
        val cfg = configProvider()
        val wait = cfg.overpassMinIntervalMs - (now - lastRequestAtMs)
        if (wait > 0) delay(wait)

        _status.value = RoadDataStatus.LOADING
        lastRequestAtMs = clock()
        try {
            when (val result = client.fetchRaw(bounds, kind)) {
                is AppResult.Error -> {
                    blockedUntilMs = clock() + cfg.overpassBackoffMs
                    _status.value = RoadDataStatus.UNAVAILABLE
                    RoadDiagnostics.overpass(kind, OverpassOutcome.HTTP_ERROR, httpCode = result.httpCode)
                    null
                }
                is AppResult.Success -> {
                    val parsed = withContext(dispatchers.default) { parse(result.data) }
                    if (parsed == null) {
                        // A malformed or server-side-failed response must back off like a network
                        // error; otherwise every GPS fix would issue another Overpass request.
                        blockedUntilMs = clock() + cfg.overpassBackoffMs
                        _status.value = RoadDataStatus.UNAVAILABLE
                        RoadDiagnostics.overpass(kind, OverpassOutcome.MALFORMED_OR_SERVER_ERROR)
                    } else {
                        _status.value = RoadDataStatus.READY
                        RoadDiagnostics.overpass(kind, OverpassOutcome.OK, itemCount = (parsed as? List<*>)?.size)
                    }
                    parsed
                }
            }
        } catch (ce: CancellationException) {
            _status.value = RoadDataStatus.IDLE
            throw ce
        } catch (_: Throwable) {
            blockedUntilMs = clock() + cfg.overpassBackoffMs
            _status.value = RoadDataStatus.UNAVAILABLE
            null
        }
    }

    /** Exposed for diagnostics and tests. */
    fun isBlocked(): Boolean = clock() < blockedUntilMs
}
