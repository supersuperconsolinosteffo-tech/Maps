package com.maps.navigator.voice

import com.maps.navigator.core.AppConfig
import com.maps.navigator.navigation.ManeuverType
import com.maps.navigator.navigation.NavigationInstruction
import com.maps.navigator.navigation.RouteProgressSnapshot
import com.maps.navigator.util.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceGuidanceManagerTest {

    private fun snapshotAtDistance(
        maneuverId: String,
        distanceMeters: Double,
        type: ManeuverType = ManeuverType.TURN_RIGHT,
        hasArrived: Boolean = false
    ): RouteProgressSnapshot {
        val instruction = NavigationInstruction(
            maneuverId = maneuverId,
            stepIndex = 1,
            type = type,
            primaryText = "Svolta a destra",
            secondaryShortText = "Poi svolta a destra",
            streetName = "Via Roma",
            stepDistanceMeters = 650.0
        )
        return RouteProgressSnapshot(
            currentSegmentIndex = 0,
            currentStepIndex = 0,
            upcomingInstruction = instruction,
            secondaryInstruction = null,
            secondaryInstructionDistanceMeters = null,
            distanceToNextManeuverMeters = distanceMeters,
            progressedDistanceMeters = 650.0 - distanceMeters,
            remainingDistanceMeters = distanceMeters,
            remainingDurationSeconds = distanceMeters / 12.0,
            currentRoadName = "Via Mazzini",
            currentStepMaxSpeedKmh = null,
            snappedPosition = GeoPoint(44.4949, 11.3426),
            distanceFromRouteMeters = 2.0,
            hasArrived = hasArrived
        )
    }

    @Test
    fun announcementThresholds_neverRepeatSameStageAcrossGpsTicks() {
        val scheduler = VoiceAnnouncementScheduler { AppConfig() }

        // 500m threshold stage
        val firstFar = scheduler.evaluate(snapshotAtDistance("r1_step_1", 490.0), speedKmh = 45.0, isMuted = false)
        assertNotNull(firstFar)
        assertTrue(firstFar!!.text.contains("svolta a destra"))

        // Subsequent GPS ticks in the same 500m zone MUST NOT repeat the announcement
        assertNull(scheduler.evaluate(snapshotAtDistance("r1_step_1", 475.0), speedKmh = 45.0, isMuted = false))
        assertNull(scheduler.evaluate(snapshotAtDistance("r1_step_1", 430.0), speedKmh = 45.0, isMuted = false))

        // 200m threshold stage -> announces once, then silent on subsequent ticks
        val firstMid = scheduler.evaluate(snapshotAtDistance("r1_step_1", 195.0), speedKmh = 45.0, isMuted = false)
        assertNotNull(firstMid)
        assertTrue(firstMid!!.text.contains("Via Roma"))
        assertNull(scheduler.evaluate(snapshotAtDistance("r1_step_1", 180.0), speedKmh = 45.0, isMuted = false))

        // 50m threshold stage -> announces once
        val firstNear = scheduler.evaluate(snapshotAtDistance("r1_step_1", 45.0), speedKmh = 40.0, isMuted = false)
        assertNotNull(firstNear)
        assertNull(scheduler.evaluate(snapshotAtDistance("r1_step_1", 35.0), speedKmh = 40.0, isMuted = false))

        // Different maneuver ID -> announces normally
        val nextManeuverMid = scheduler.evaluate(snapshotAtDistance("r1_step_2", 190.0), speedKmh = 40.0, isMuted = false)
        assertNotNull(nextManeuverMid)
    }

    @Test
    fun muteSuppressesSpeechAndUnmuteAllowsSubsequentStage() {
        val scheduler = VoiceAnnouncementScheduler { AppConfig() }

        // Muted at 200m -> returns null
        assertNull(scheduler.evaluate(snapshotAtDistance("r1_step_3", 190.0), speedKmh = 45.0, isMuted = true))

        // Unmuted at 45m -> plays NEAR stage cleanly
        val unmutedNear = scheduler.evaluate(snapshotAtDistance("r1_step_3", 45.0), speedKmh = 45.0, isMuted = false)
        assertNotNull(unmutedNear)
        assertEquals("Alla prossima strada, svolta a destra in Via Roma.", unmutedNear!!.text)
    }
}
