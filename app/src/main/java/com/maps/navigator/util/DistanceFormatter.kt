package com.maps.navigator.util

import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Formats distances for turn-by-turn banners and route summaries:
 * - Below 1000 m: meters (rounded cleanly for rapid visual scanning while driving).
 * - 1000 m and above: kilometers (1 decimal below 100 km, integer at 100 km+).
 */
object DistanceFormatter {

    fun format(distanceMeters: Double): String {
        if (!distanceMeters.isFinite() || distanceMeters <= 0.0) {
            return "0 m"
        }

        if (distanceMeters < 1000.0) {
            val roundedMeters = when {
                distanceMeters < 20.0 -> max(5, ((distanceMeters / 5.0).roundToInt() * 5))
                distanceMeters < 100.0 -> ((distanceMeters / 5.0).roundToInt() * 5).coerceAtMost(95)
                else -> ((distanceMeters / 10.0).roundToInt() * 10).coerceAtMost(990)
            }
            return "$roundedMeters m"
        }

        val km = distanceMeters / 1000.0
        return if (km < 100.0) {
            val tenths = (km * 10.0).roundToInt() / 10.0
            if (tenths >= 100.0) {
                "${tenths.roundToInt()} km"
            } else {
                String.format(Locale.US, "%.1f km", tenths)
            }
        } else {
            "${km.roundToInt()} km"
        }
    }

    /**
     * Generates spoken Italian distance phrasing (e.g., "500 metri", "1 chilometro e mezzo").
     */
    fun formatSpokenItalian(distanceMeters: Double): String {
        if (!distanceMeters.isFinite() || distanceMeters <= 0.0) return "pochi metri"
        if (distanceMeters < 1000.0) {
            val rounded = when {
                distanceMeters < 40.0 -> ((distanceMeters / 10.0).roundToInt() * 10).coerceAtLeast(10)
                distanceMeters < 150.0 -> ((distanceMeters / 10.0).roundToInt() * 10)
                else -> ((distanceMeters / 50.0).roundToInt() * 50)
            }
            return "$rounded metri"
        }
        val km = (distanceMeters / 100.0).roundToInt() / 10.0
        return if (km == 1.0) {
            "1 chilometro"
        } else if (km % 1.0 == 0.0) {
            "${km.roundToInt()} chilometri"
        } else {
            val whole = km.toInt()
            val tenths = ((km - whole) * 10).roundToInt()
            "$whole virgola $tenths chilometri"
        }
    }
}
