package com.maps.navigator.navigation

import com.maps.navigator.routing.RawManeuver
import com.maps.navigator.routing.RouteStep
import com.maps.navigator.util.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManeuverInterpreterTest {

    private fun makeStep(
        index: Int,
        type: String,
        modifier: String? = null,
        name: String = "Via Roma",
        ref: String = "",
        exit: Int? = null,
        distance: Double = 300.0
    ): RouteStep = RouteStep(
        stepIndex = index,
        legIndex = 0,
        distanceMeters = distance,
        durationSeconds = 30.0,
        name = name,
        ref = ref,
        destinations = "",
        rotaryName = "",
        mode = "driving",
        geometryStartIndex = index,
        geometryEndIndex = index + 1,
        maneuver = RawManeuver(
            type = type,
            modifier = modifier,
            location = GeoPoint(44.4949, 11.3426),
            bearingBefore = 0,
            bearingAfter = 90,
            exit = exit
        )
    )

    @Test
    fun leftRightRoundaboutUturnRampsAndArrival_interpretedAccurately() {
        val left = ManeuverInterpreter.interpretStep("r1", makeStep(1, "turn", "left", "Via Roma"))
        assertEquals(ManeuverType.TURN_LEFT, left.type)
        assertEquals("Svolta a sinistra", left.primaryText)
        assertEquals("Via Roma", left.streetName)

        val right = ManeuverInterpreter.interpretStep("r1", makeStep(2, "turn", "right", "Corso Italia"))
        assertEquals(ManeuverType.TURN_RIGHT, right.type)
        assertEquals("Svolta a destra", right.primaryText)

        val roundabout = ManeuverInterpreter.interpretStep("r1", makeStep(3, "roundabout", "right", "Via Garibaldi", exit = 2))
        assertEquals(ManeuverType.ROUNDABOUT, roundabout.type)
        assertEquals(2, roundabout.exitNumber)
        assertEquals("Alla rotonda, 2ª uscita", roundabout.primaryText)

        val uturn = ManeuverInterpreter.interpretStep("r1", makeStep(4, "turn", "uturn", "Viale Cavour"))
        assertEquals(ManeuverType.U_TURN_LEFT, uturn.type)
        assertEquals("Inversione a U", uturn.primaryText)

        val onRamp = ManeuverInterpreter.interpretStep("r1", makeStep(5, "on ramp", "right", "Autostrada Adriatica", ref = "A14"))
        assertEquals(ManeuverType.ON_RAMP_RIGHT, onRamp.type)
        assertEquals("Prendi lo svincolo a destra", onRamp.primaryText)

        val offRamp = ManeuverInterpreter.interpretStep("r1", makeStep(6, "off ramp", "right", "Bologna Fiera", ref = "Uscita 7"))
        assertEquals(ManeuverType.OFF_RAMP_RIGHT, offRamp.type)
        assertEquals("Prendi l'uscita a destra", offRamp.primaryText)

        val arrive = ManeuverInterpreter.interpretStep("r1", makeStep(7, "arrive", null, "Piazza Maggiore", distance = 0.0))
        assertEquals(ManeuverType.ARRIVE, arrive.type)
        assertEquals("Arrivo a destinazione", arrive.primaryText)
    }

    @Test
    fun italianVoiceInstructionGeneration_producesNaturalLocalizedPrompts() {
        val leftViaRoma = ManeuverInterpreter.interpretStep("r1", makeStep(1, "turn", "left", "Via Roma"))
        val midPrompt = ManeuverInterpreter.buildItalianVoiceInstruction(
            instruction = leftViaRoma,
            distanceMeters = 200.0,
            stage = VoiceAnnouncementStage.MID
        )
        assertEquals("Tra 200 metri, svolta a sinistra in Via Roma.", midPrompt)

        val rightTurn = ManeuverInterpreter.interpretStep("r1", makeStep(2, "turn", "right", ""))
        val farPrompt = ManeuverInterpreter.buildItalianVoiceInstruction(
            instruction = rightTurn,
            distanceMeters = 500.0,
            stage = VoiceAnnouncementStage.FAR
        )
        assertEquals("Tra 500 metri, svolta a destra.", farPrompt)

        val roundabout2 = ManeuverInterpreter.interpretStep("r1", makeStep(3, "roundabout", "right", "", exit = 2))
        val nearRoundabout = ManeuverInterpreter.buildItalianVoiceInstruction(
            instruction = roundabout2,
            distanceMeters = 45.0,
            stage = VoiceAnnouncementStage.NEAR
        )
        assertEquals("Alla rotonda, prendi la seconda uscita.", nearRoundabout)

        val arrive = ManeuverInterpreter.interpretStep("r1", makeStep(4, "arrive", null, "", distance = 0.0))
        val arrivePrompt = ManeuverInterpreter.buildItalianVoiceInstruction(
            instruction = arrive,
            distanceMeters = 5.0,
            stage = VoiceAnnouncementStage.IMMINENT
        )
        assertEquals("Sei arrivato a destinazione.", arrivePrompt)
    }
}
