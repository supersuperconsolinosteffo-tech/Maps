package com.maps.navigator.road

import com.maps.navigator.util.GeoBounds
import com.maps.navigator.util.GeoPoint
import kotlin.math.abs
import kotlin.math.floor

/**
 * Fixed-size lat/lon grid used to key cached OSM data. Cell-based caching keeps the number
 * of Overpass requests bounded and lets nearby GPS fixes share the same cached data.
 */
class GeoGrid(val cellDegrees: Double) {

    init {
        require(cellDegrees > 0.0) { "cellDegrees must be positive" }
    }

    fun cellOf(point: GeoPoint): GridCell = GridCell(
        latIndex = floor(point.latitude / cellDegrees).toInt(),
        lonIndex = floor(point.longitude / cellDegrees).toInt()
    )

    fun boundsOf(cell: GridCell): GeoBounds = GeoBounds(
        minLat = cell.latIndex * cellDegrees,
        minLon = cell.lonIndex * cellDegrees,
        maxLat = (cell.latIndex + 1) * cellDegrees,
        maxLon = (cell.lonIndex + 1) * cellDegrees
    )

    /** The cell containing [point] plus all cells within [radius] steps (3x3 for radius 1). */
    fun neighborhood(point: GeoPoint, radius: Int = 1): List<GridCell> {
        val center = cellOf(point)
        val cells = ArrayList<GridCell>((2 * radius + 1) * (2 * radius + 1))
        for (dLat in -radius..radius) {
            for (dLon in -radius..radius) {
                cells += GridCell(center.latIndex + dLat, center.lonIndex + dLon)
            }
        }
        // Centre cell first, then outward: the cell under the vehicle is fetched before its neighbours.
        return cells.sortedBy { abs(it.latIndex - center.latIndex) + abs(it.lonIndex - center.lonIndex) }
    }

    /**
     * Only the cells touched by a square of [paddingDegrees] around [point], centre cell first.
     * Usually one cell: a 3x3 neighbourhood would cost nine Overpass queries on a cold start.
     */
    fun cellsAround(point: GeoPoint, paddingDegrees: Double): List<GridCell> {
        val minLat = floor((point.latitude - paddingDegrees) / cellDegrees).toInt()
        val maxLat = floor((point.latitude + paddingDegrees) / cellDegrees).toInt()
        val minLon = floor((point.longitude - paddingDegrees) / cellDegrees).toInt()
        val maxLon = floor((point.longitude + paddingDegrees) / cellDegrees).toInt()
        val center = cellOf(point)
        val cells = ArrayList<GridCell>(4)
        for (lat in minLat..maxLat) {
            for (lon in minLon..maxLon) {
                cells += GridCell(lat, lon)
            }
        }
        return cells.sortedBy { abs(it.latIndex - center.latIndex) + abs(it.lonIndex - center.lonIndex) }
    }

    /**
     * Cells intersecting [bounds], capped at [maxCells] and ordered nearest-first to [center]
     * so that a capped viewport still loads the area the user is looking at.
     */
    fun cellsCovering(bounds: GeoBounds, center: GeoPoint, maxCells: Int): List<GridCell> {
        val minCell = cellOf(GeoPoint(bounds.minLat, bounds.minLon))
        val maxCell = cellOf(GeoPoint(bounds.maxLat, bounds.maxLon))
        val all = ArrayList<GridCell>()
        for (lat in minCell.latIndex..maxCell.latIndex) {
            for (lon in minCell.lonIndex..maxCell.lonIndex) {
                all += GridCell(lat, lon)
            }
        }
        val centerCell = cellOf(center)
        return all.sortedBy { cell ->
            val dLat = (cell.latIndex - centerCell.latIndex).toLong()
            val dLon = (cell.lonIndex - centerCell.lonIndex).toLong()
            dLat * dLat + dLon * dLon
        }.take(maxCells.coerceAtLeast(0))
    }

    /** Distinct cells crossed by a polyline, in travel order, capped at [maxCells]. */
    fun cellsAlongPolyline(points: List<GeoPoint>, maxCells: Int): List<GridCell> {
        val seen = LinkedHashSet<GridCell>()
        for (p in points) {
            if (seen.size >= maxCells) break
            if (p.isValid) seen += cellOf(p)
        }
        return seen.toList()
    }

    companion object {
        /** Speed-limit ways are needed at street scale. */
        const val WAY_CELL_DEGREES = 0.01

        /** Cameras and signals are sparse, so larger cells keep the request count low. */
        const val POI_CELL_DEGREES = 0.05

        fun containsPoint(bounds: GeoBounds, point: GeoPoint): Boolean =
            point.latitude >= bounds.minLat && point.latitude <= bounds.maxLat &&
                point.longitude >= bounds.minLon && point.longitude <= bounds.maxLon
    }
}
