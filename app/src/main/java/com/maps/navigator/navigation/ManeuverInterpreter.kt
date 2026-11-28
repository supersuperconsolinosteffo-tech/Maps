package com.maps.navigator.navigation

import com.maps.navigator.routing.Route
import com.maps.navigator.routing.RouteStep
import com.maps.navigator.util.DistanceFormatter
import java.util.Locale

/**
 * Interprets raw OSRM maneuver types, modifiers, roundabout exits, highway ramps,
 * and street names into structured [NavigationInstruction] models and natural
 * Italian spoken voice prompts.
 */
object ManeuverInterpreter {

    fun interpretRouteSteps(route: Route): List<NavigationInstruction> {
        val steps = route.steps
        return steps.mapIndexed { index, step ->
            val nextStep = steps.getOrNull(index + 1)
            interpretStep(
                routeId = route.id,
                step = step,
                followingStep = nextStep
            )
        }
    }

    fun interpretStep(
        routeId: String,
        step: RouteStep,
        followingStep: RouteStep? = null
    ): NavigationInstruction {
        val rawType = step.maneuver.type.lowercase(Locale.ROOT).trim()
        val rawMod = step.maneuver.modifier?.lowercase(Locale.ROOT)?.trim()
        val exit = step.maneuver.exit

        val maneuverType = resolveManeuverType(rawType, rawMod)

        // When entering a roundabout, OSRM often places the exit street name on the
        // immediately following `exit roundabout` / `exit rotary` step.
        val effectiveStreetName = when {
            (maneuverType == ManeuverType.ROUNDABOUT || maneuverType == ManeuverType.ROTARY) &&
                followingStep != null &&
                (followingStep.maneuver.type.equals("exit roundabout", ignoreCase = true) ||
                    followingStep.maneuver.type.equals("exit rotary", ignoreCase = true)) &&
                followingStep.displayRoadLabel.isNotBlank() -> {
                followingStep.displayRoadLabel
            }
            else -> step.displayRoadLabel
        }

        val primaryText = buildBannerPrimaryText(maneuverType, exit)
        val secondaryShortText = buildSecondaryShortText(maneuverType, exit)

        val isTrivial = (rawType == "new name" || rawType == "notification" || rawType == "continue") &&
            (maneuverType == ManeuverType.STRAIGHT || maneuverType == ManeuverType.CONTINUE)

        return NavigationInstruction(
            maneuverId = "${routeId}_step_${step.stepIndex}",
            stepIndex = step.stepIndex,
            type = maneuverType,
            primaryText = primaryText,
            secondaryShortText = secondaryShortText,
            streetName = effectiveStreetName,
            exitNumber = exit,
            stepDistanceMeters = step.distanceMeters,
            isTrivialContinuation = isTrivial
        )
    }

    fun resolveManeuverType(rawType: String, rawModifier: String?): ManeuverType {
        val type = rawType.lowercase(Locale.ROOT).trim()
        val mod = rawModifier?.lowercase(Locale.ROOT)?.trim()

        return when (type) {
            "depart" -> ManeuverType.DEPART

            "arrive" -> when (mod) {
                "left", "slight left", "sharp left" -> ManeuverType.ARRIVE_LEFT
                "right", "slight right", "sharp right" -> ManeuverType.ARRIVE_RIGHT
                else -> ManeuverType.ARRIVE
            }

            "roundabout", "roundabout turn", "exit roundabout" -> ManeuverType.ROUNDABOUT
            "rotary", "exit rotary" -> ManeuverType.ROTARY

            "fork" -> when {
                mod != null && mod.contains("left") -> ManeuverType.FORK_LEFT
                else -> ManeuverType.FORK_RIGHT
            }

            "merge" -> when {
                mod != null && mod.contains("left") -> ManeuverType.MERGE_LEFT
                mod != null && mod.contains("right") -> ManeuverType.MERGE_RIGHT
                else -> ManeuverType.MERGE
            }

            "on ramp" -> when {
                mod != null && mod.contains("left") -> ManeuverType.ON_RAMP_LEFT
                mod != null && mod.contains("right") -> ManeuverType.ON_RAMP_RIGHT
                else -> ManeuverType.ON_RAMP
            }

            "off ramp" -> when {
                mod != null && mod.contains("left") -> ManeuverType.OFF_RAMP_LEFT
                mod != null && mod.contains("right") -> ManeuverType.OFF_RAMP_RIGHT
                else -> ManeuverType.OFF_RAMP
            }

            "continue" -> when (mod) {
                "uturn" -> ManeuverType.U_TURN_LEFT
                "sharp left" -> ManeuverType.SHARP_LEFT
                "left" -> ManeuverType.TURN_LEFT
                "slight left" -> ManeuverType.SLIGHT_LEFT
                "sharp right" -> ManeuverType.SHARP_RIGHT
                "right" -> ManeuverType.TURN_RIGHT
                "slight right" -> ManeuverType.SLIGHT_RIGHT
                else -> ManeuverType.CONTINUE
            }

            "turn", "end of road", "new name", "use lane", "notification" -> mapModifierToTurn(mod, type)

            else -> mapModifierToTurn(mod, type)
        }
    }

    private fun mapModifierToTurn(mod: String?, rawType: String): ManeuverType {
        return when (mod) {
            "uturn" -> ManeuverType.U_TURN_LEFT
            "sharp left" -> ManeuverType.SHARP_LEFT
            "left" -> ManeuverType.TURN_LEFT
            "slight left" -> ManeuverType.SLIGHT_LEFT
            "sharp right" -> ManeuverType.SHARP_RIGHT
            "right" -> ManeuverType.TURN_RIGHT
            "slight right" -> ManeuverType.SLIGHT_RIGHT
            "straight", null, "" -> {
                if (rawType == "continue") ManeuverType.CONTINUE else ManeuverType.STRAIGHT
            }
            else -> ManeuverType.STRAIGHT
        }
    }

    private fun buildBannerPrimaryText(type: ManeuverType, exitNumber: Int?): String {
        return when (type) {
            ManeuverType.DEPART -> "Procedi sul percorso"
            ManeuverType.STRAIGHT -> "Prosegui dritto"
            ManeuverType.CONTINUE -> "Continua sulla strada"
            ManeuverType.SLIGHT_LEFT -> "Mantieni la sinistra"
            ManeuverType.TURN_LEFT -> "Svolta a sinistra"
            ManeuverType.SHARP_LEFT -> "Svolta stretto a sinistra"
            ManeuverType.SLIGHT_RIGHT -> "Mantieni la destra"
            ManeuverType.TURN_RIGHT -> "Svolta a destra"
            ManeuverType.SHARP_RIGHT -> "Svolta stretto a destra"
            ManeuverType.U_TURN_LEFT, ManeuverType.U_TURN_RIGHT -> "Inversione a U"
            ManeuverType.FORK_LEFT -> "Al bivio mantieni la sinistra"
            ManeuverType.FORK_RIGHT -> "Al bivio mantieni la destra"
            ManeuverType.MERGE -> "Immettiti nel traffico"
            ManeuverType.MERGE_LEFT -> "Immettiti a sinistra"
            ManeuverType.MERGE_RIGHT -> "Immettiti a destra"
            ManeuverType.ON_RAMP -> "Prendi lo svincolo d'ingresso"
            ManeuverType.ON_RAMP_LEFT -> "Prendi lo svincolo a sinistra"
            ManeuverType.ON_RAMP_RIGHT -> "Prendi lo svincolo a destra"
            ManeuverType.OFF_RAMP -> "Prendi l'uscita"
            ManeuverType.OFF_RAMP_LEFT -> "Prendi l'uscita a sinistra"
            ManeuverType.OFF_RAMP_RIGHT -> "Prendi l'uscita a destra"
            ManeuverType.ROUNDABOUT, ManeuverType.ROTARY -> {
                if (exitNumber != null && exitNumber > 0) {
                    "Alla rotonda, ${exitNumber}ª uscita"
                } else {
                    "Attraversa la rotonda"
                }
            }
            ManeuverType.ARRIVE -> "Arrivo a destinazione"
            ManeuverType.ARRIVE_LEFT -> "Destinazione sulla sinistra"
            ManeuverType.ARRIVE_RIGHT -> "Destinazione sulla destra"
        }
    }

    private fun buildSecondaryShortText(type: ManeuverType, exitNumber: Int?): String {
        return when (type) {
            ManeuverType.DEPART -> "Poi procedi"
            ManeuverType.STRAIGHT, ManeuverType.CONTINUE -> "Poi dritto"
            ManeuverType.SLIGHT_LEFT -> "Poi mantieni la sinistra"
            ManeuverType.TURN_LEFT -> "Poi svolta a sinistra"
            ManeuverType.SHARP_LEFT -> "Poi stretto a sinistra"
            ManeuverType.SLIGHT_RIGHT -> "Poi mantieni la destra"
            ManeuverType.TURN_RIGHT -> "Poi svolta a destra"
            ManeuverType.SHARP_RIGHT -> "Poi stretto a destra"
            ManeuverType.U_TURN_LEFT, ManeuverType.U_TURN_RIGHT -> "Poi inversione a U"
            ManeuverType.FORK_LEFT -> "Poi tieni la sinistra"
            ManeuverType.FORK_RIGHT -> "Poi tieni la destra"
            ManeuverType.MERGE, ManeuverType.MERGE_LEFT, ManeuverType.MERGE_RIGHT -> "Poi immettiti"
            ManeuverType.ON_RAMP, ManeuverType.ON_RAMP_LEFT, ManeuverType.ON_RAMP_RIGHT -> "Poi prendi lo svincolo"
            ManeuverType.OFF_RAMP, ManeuverType.OFF_RAMP_LEFT, ManeuverType.OFF_RAMP_RIGHT -> "Poi prendi l'uscita"
            ManeuverType.ROUNDABOUT, ManeuverType.ROTARY -> {
                if (exitNumber != null && exitNumber > 0) {
                    "Poi rotonda, ${exitNumber}ª uscita"
                } else {
                    "Poi alla rotonda"
                }
            }
            ManeuverType.ARRIVE, ManeuverType.ARRIVE_LEFT, ManeuverType.ARRIVE_RIGHT -> "Poi arrivo"
        }
    }

    /**
     * Generates natural Italian spoken voice guidance strictly from real maneuver data.
     */
    fun buildItalianVoiceInstruction(
        instruction: NavigationInstruction,
        distanceMeters: Double,
        stage: VoiceAnnouncementStage
    ): String {
        if (instruction.type == ManeuverType.ARRIVE ||
            instruction.type == ManeuverType.ARRIVE_LEFT ||
            instruction.type == ManeuverType.ARRIVE_RIGHT
        ) {
            return when (stage) {
                VoiceAnnouncementStage.IMMINENT -> when (instruction.type) {
                    ManeuverType.ARRIVE_LEFT -> "Sei arrivato a destinazione, sulla sinistra."
                    ManeuverType.ARRIVE_RIGHT -> "Sei arrivato a destinazione, sulla destra."
                    else -> "Sei arrivato a destinazione."
                }
                else -> "Tra ${DistanceFormatter.formatSpokenItalian(distanceMeters)}, arriverai a destinazione."
            }
        }

        val actionClause = buildSpokenActionClause(instruction)
        val cleanStreet = sanitizeStreetForSpeech(instruction.streetName)
        val streetSuffix = if (cleanStreet.isNotEmpty() && stage != VoiceAnnouncementStage.FAR) {
            when (instruction.type) {
                ManeuverType.ON_RAMP, ManeuverType.ON_RAMP_LEFT, ManeuverType.ON_RAMP_RIGHT,
                ManeuverType.OFF_RAMP, ManeuverType.OFF_RAMP_LEFT, ManeuverType.OFF_RAMP_RIGHT ->
                    " verso $cleanStreet"
                else -> " in $cleanStreet"
            }
        } else {
            ""
        }

        return when (stage) {
            VoiceAnnouncementStage.FAR,
            VoiceAnnouncementStage.MID -> {
                val distText = DistanceFormatter.formatSpokenItalian(distanceMeters)
                "Tra $distText, $actionClause$streetSuffix."
            }
            VoiceAnnouncementStage.NEAR -> {
                if (instruction.type == ManeuverType.ROUNDABOUT || instruction.type == ManeuverType.ROTARY) {
                    "${actionClause.replaceFirstChar { it.titlecase(Locale.ITALY) }}$streetSuffix."
                } else {
                    "Alla prossima strada, $actionClause$streetSuffix."
                }
            }
            VoiceAnnouncementStage.IMMINENT -> {
                "${actionClause.replaceFirstChar { it.titlecase(Locale.ITALY) }}$streetSuffix."
            }
        }
    }

    private fun buildSpokenActionClause(instruction: NavigationInstruction): String {
        return when (instruction.type) {
            ManeuverType.DEPART -> "procedi sul percorso"
            ManeuverType.STRAIGHT -> "prosegui dritto"
            ManeuverType.CONTINUE -> "continua sulla strada principale"
            ManeuverType.SLIGHT_LEFT -> "mantieni la sinistra"
            ManeuverType.TURN_LEFT -> "svolta a sinistra"
            ManeuverType.SHARP_LEFT -> "svolta stretto a sinistra"
            ManeuverType.SLIGHT_RIGHT -> "mantieni la destra"
            ManeuverType.TURN_RIGHT -> "svolta a destra"
            ManeuverType.SHARP_RIGHT -> "svolta stretto a destra"
            ManeuverType.U_TURN_LEFT, ManeuverType.U_TURN_RIGHT -> "effettua un'inversione a U"
            ManeuverType.FORK_LEFT -> "al bivio mantieni la sinistra"
            ManeuverType.FORK_RIGHT -> "al bivio mantieni la destra"
            ManeuverType.MERGE -> "immettiti nel flusso stradale"
            ManeuverType.MERGE_LEFT -> "immettiti a sinistra"
            ManeuverType.MERGE_RIGHT -> "immettiti a destra"
            ManeuverType.ON_RAMP -> "prendi lo svincolo autostradale"
            ManeuverType.ON_RAMP_LEFT -> "prendi lo svincolo a sinistra"
            ManeuverType.ON_RAMP_RIGHT -> "prendi lo svincolo a destra"
            ManeuverType.OFF_RAMP -> "prendi l'uscita"
            ManeuverType.OFF_RAMP_LEFT -> "prendi l'uscita a sinistra"
            ManeuverType.OFF_RAMP_RIGHT -> "prendi l'uscita a destra"
            ManeuverType.ROUNDABOUT, ManeuverType.ROTARY -> {
                val exit = instruction.exitNumber
                if (exit != null && exit > 0) {
                    "alla rotonda, prendi ${italianOrdinalFeminineWithArticle(exit)} uscita"
                } else {
                    "attraversa la rotonda"
                }
            }
            ManeuverType.ARRIVE, ManeuverType.ARRIVE_LEFT, ManeuverType.ARRIVE_RIGHT ->
                "sei arrivato a destinazione"
        }
    }

    private fun italianOrdinalFeminineWithArticle(n: Int): String {
        return when (n) {
            1 -> "la prima"
            2 -> "la seconda"
            3 -> "la terza"
            4 -> "la quarta"
            5 -> "la quinta"
            6 -> "la sesta"
            7 -> "la settima"
            8 -> "l'ottava"
            9 -> "la nona"
            10 -> "la decima"
            11 -> "l'undicesima"
            else -> "l'uscita numero $n"
        }
    }

    private fun sanitizeStreetForSpeech(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .replace(" · ", ", ")
            .replace(" → ", " direzione ")
            .trim()
    }
}

enum class VoiceAnnouncementStage {
    FAR,
    MID,
    NEAR,
    IMMINENT
}
