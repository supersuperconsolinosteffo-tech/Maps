package com.maps.navigator.util

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Formats durations, ETAs, and alternative route time deltas.
 */
object TimeFormatter {

    private val etaFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm", Locale.ITALY)

    fun formatDuration(durationSeconds: Double): String {
        if (!durationSeconds.isFinite() || durationSeconds <= 0.0) {
            return "< 1 min"
        }
        val totalMinutes = (durationSeconds / 60.0).roundToInt()
        if (totalMinutes < 1) {
            return "< 1 min"
        }
        if (totalMinutes < 60) {
            return "$totalMinutes min"
        }
        val hours = totalMinutes / 60
        val remMinutes = totalMinutes % 60
        return if (remMinutes == 0) {
            "$hours h"
        } else {
            "$hours h $remMinutes min"
        }
    }

    fun formatRemainingMinutesCompact(durationSeconds: Double): String {
        if (!durationSeconds.isFinite() || durationSeconds <= 0.0) {
            return "0 min"
        }
        val totalMinutes = max(1, (durationSeconds / 60.0).roundToInt())
        if (totalMinutes < 60) {
            return "$totalMinutes min"
        }
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return if (minutes == 0) "${hours}h" else "${hours}h ${minutes}m"
    }

    fun formatEta(
        remainingSeconds: Double,
        nowEpochMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String {
        val safeSeconds = if (remainingSeconds.isFinite() && remainingSeconds > 0.0) {
            remainingSeconds.roundToLong()
        } else {
            0L
        }
        val arrivalInstant = Instant.ofEpochMilli(nowEpochMillis).plusSeconds(safeSeconds)
        return etaFormatter.format(arrivalInstant.atZone(zoneId))
    }

    /**
     * Formats the duration difference between an alternative route and the primary route
     * strictly from real server-reported durations.
     */
    fun formatAlternativeDelta(
        alternativeDurationSeconds: Double,
        primaryDurationSeconds: Double
    ): String {
        if (!alternativeDurationSeconds.isFinite() || !primaryDurationSeconds.isFinite()) {
            return ""
        }
        val deltaSeconds = alternativeDurationSeconds - primaryDurationSeconds
        if (abs(deltaSeconds) < 45.0) {
            return "Durata simile"
        }
        val deltaMinutes = (deltaSeconds / 60.0).roundToInt()
        return when {
            deltaMinutes == 0 -> "Durata simile"
            deltaMinutes > 0 -> "+$deltaMinutes min"
            else -> "$deltaMinutes min"
        }
    }
}
