package com.maps.navigator.navigation

import com.maps.navigator.core.AppConfig
import com.maps.navigator.routing.Route
import com.maps.navigator.routing.RouteAlternative
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.GeoUtils
import com.maps.navigator.util.TimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Snapshot of the route the driver just deviated from, enabling [AdaptiveRouteSelector]
 * to recognize and avoid unnecessary backtracking to a missed turn or immediately
 * abandoned road segment.
 */
data class AbandonedRouteContext(
    val route: Route,
    val progressedDistanceMeters: Double,
    val lastRoadName: String = ""
)

/**
 * Live vehicle and session inputs used to evaluate candidate routes.
 */
data class RouteSelectionContext(
    val currentPosition: GeoPoint,
    val destination: GeoPoint,
    val vehicleBearingDegrees: Float? = null,
    val speedKmh: Double = 36.0,
    val currentRoadName: String = "",
    val abandonedRoute: AbandonedRouteContext? = null,
    val recentRejectedSignatures: Set<String> = emptySet(),
    val config: AppConfig = AppConfig()
)

/**
 * Transparent multi-factor cost breakdown expressed in effective travel-time seconds
 * (lower [totalCostSeconds] = better, more natural route).
 */
data class RouteScoreBreakdown(
    val baseDurationCost: Double,
    val distanceCost: Double,
    val originOffsetCost: Double,
    val headingAlignmentCost: Double,
    val roadContinuationBonus: Double,
    val uTurnAndReversalCost: Double,
    val forwardProgressCost: Double,
    val abandonedRoadReturnCost: Double,
    val loopAndBacktrackCost: Double,
    val turnComplexityCost: Double,
    val antiOscillationCost: Double,
    val requiresImmediateUTurn: Boolean,
    val continuesForwardNaturally: Boolean,
    val initialBearingDeltaDegrees: Float?
) {
    val totalCostSeconds: Double
        get() = baseDurationCost +
            distanceCost +
            originOffsetCost +
            headingAlignmentCost +
            roadContinuationBonus +
            uTurnAndReversalCost +
            forwardProgressCost +
            abandonedRoadReturnCost +
            loopAndBacktrackCost +
            turnComplexityCost +
            antiOscillationCost
}

data class ScoredRouteCandidate(
    val alternative: RouteAlternative,
    val score: RouteScoreBreakdown,
    val signature: String
)

data class RouteSelectionOutcome(
    val selectedCandidate: ScoredRouteCandidate,
    val rankedCandidates: List<ScoredRouteCandidate>,
    val decoratedAlternatives: List<RouteAlternative>
)

/**
 * Multi-factor adaptive route evaluator.
 *
 * Ranks candidate routes by weighing travel time, distance, origin alignment, vehicle
 * heading continuity, natural continuation along the current road, U-turns (explicit,
 * departure-reversal, and disguised block-loops), forward progress towards the destination,
 * backtracking onto recently abandoned road segments, self-loops, maneuver complexity,
 * and route-oscillation hysteresis.
 */
class AdaptiveRouteSelector {

    fun selectBestRoute(
        candidates: List<RouteAlternative>,
        context: RouteSelectionContext,
        filterUnnaturalSecondaryAlternatives: Boolean = true
    ): RouteSelectionOutcome? {
        if (candidates.isEmpty()) return null

        val abandonedCorridor = context.abandonedRoute?.let { extractAbandonedCorridors(it, context.destination) }

        val scored = candidates.map { candidate ->
            val signature = computeRouteSignature(candidate.route)
            val breakdown = scoreRoute(
                route = candidate.route,
                context = context,
                abandonedCorridors = abandonedCorridor,
                signature = signature
            )
            ScoredRouteCandidate(
                alternative = candidate,
                score = breakdown,
                signature = signature
            )
        }

        val ranked = scored.sortedWith(
            compareBy<ScoredRouteCandidate> { it.score.totalCostSeconds }
                .thenBy { it.alternative.route.totalDurationSeconds }
                .thenBy { it.alternative.route.totalDistanceMeters }
        )

        val winner = ranked.first()
        val keptForDisplay = if (filterUnnaturalSecondaryAlternatives && winner.score.continuesForwardNaturally) {
            ranked.filterIndexed { index, candidate ->
                index == 0 || (
                    !candidate.score.requiresImmediateUTurn &&
                        candidate.score.loopAndBacktrackCost < 120.0
                    )
            }
        } else {
            ranked
        }

        val decorated = buildDecoratedAlternatives(
            ordered = keptForDisplay.map { it.alternative },
            config = context.config
        )

        return RouteSelectionOutcome(
            selectedCandidate = winner,
            rankedCandidates = ranked,
            decoratedAlternatives = decorated
        )
    }

    fun scoreRoute(
        route: Route,
        context: RouteSelectionContext,
        signature: String = computeRouteSignature(route)
    ): RouteScoreBreakdown {
        val abandonedCorridors = context.abandonedRoute?.let {
            extractAbandonedCorridors(it, context.destination)
        }
        return scoreRoute(route, context, abandonedCorridors, signature)
    }

    private fun scoreRoute(
        route: Route,
        context: RouteSelectionContext,
        abandonedCorridors: AbandonedCorridorSamples?,
        signature: String
    ): RouteScoreBreakdown {
        val geometry = RouteGeometry(route.geometry)
        val instructions = ManeuverInterpreter.interpretRouteSteps(route)

        // 1. Travel time & 2. Distance (12 effective seconds per kilometer)
        val baseDurationCost = route.totalDurationSeconds.coerceAtLeast(0.0)
        val distanceCost = route.totalDistanceMeters.coerceAtLeast(0.0) * DISTANCE_COST_SECONDS_PER_METER

        // 3. Origin position snap fidelity
        val originSnapMeters = if (context.currentPosition.isValid && route.geometry.isNotEmpty()) {
            GeoUtils.haversineDistanceMeters(context.currentPosition, route.geometry.first())
                .let { if (it.isFinite()) it else 0.0 }
        } else {
            0.0
        }
        val originOffsetCost = max(0.0, originSnapMeters - 20.0) * 1.4

        // 4. Heading alignment & 5/6. Reversal / U-turn evaluation
        val reliableBearing = context.vehicleBearingDegrees?.takeIf {
            it.isFinite() && context.speedKmh >= context.config.minReliableHeadingSpeedKmh
        }

        val initialRouteBearing = computeInitialDepartureBearing(route, geometry)
        val initialBearingDelta: Float? = reliableBearing?.let {
            abs(GeoUtils.shortestAngleDeltaDegrees(it, initialRouteBearing))
        }

        val immediateDepartureReversal = initialBearingDelta != null && initialBearingDelta >= 135f

        val headingAlignmentCost = when {
            initialBearingDelta == null -> 0.0
            initialBearingDelta <= 30f -> -28.0
            initialBearingDelta <= 95f -> (initialBearingDelta - 30f) * 0.35
            initialBearingDelta < 135f -> 25.0 + (initialBearingDelta - 95f) * 2.1
            else -> 0.0 // Accounted for in uTurnAndReversalCost
        }

        val uTurnStats = analyzeUTurnsAndBlockReversals(
            route = route,
            geometry = geometry,
            instructions = instructions,
            reliableBearing = reliableBearing,
            currentPosition = context.currentPosition,
            immediateDepartureReversal = immediateDepartureReversal
        )

        val earlyReversalPenalty = when {
            immediateDepartureReversal && uTurnStats.earlyExplicitUTurns > 0 -> 300.0
            immediateDepartureReversal -> 265.0 + ((initialBearingDelta ?: 135f) - 135f) * 0.8
            uTurnStats.earlyExplicitUTurns > 0 -> 245.0 + (uTurnStats.earlyExplicitUTurns - 1) * 90.0
            uTurnStats.hasDisguisedBlockReversal -> 215.0
            else -> 0.0
        }
        val uTurnAndReversalCost = earlyReversalPenalty + uTurnStats.laterExplicitUTurns * 75.0

        val requiresImmediateUTurn = immediateDepartureReversal ||
            uTurnStats.earlyExplicitUTurns > 0 ||
            uTurnStats.hasDisguisedBlockReversal

        val continuesForwardNaturally = !requiresImmediateUTurn &&
            originSnapMeters <= 45.0 &&
            (initialBearingDelta == null || initialBearingDelta <= 65f)

        // 5. Natural continuation along the current road
        val roadContinuationBonus = computeRoadContinuationBonus(
            route = route,
            instructions = instructions,
            continuesForwardNaturally = continuesForwardNaturally,
            currentRoadName = context.currentRoadName
        )

        // 7. Forward progress towards destination & circuitous detour check
        val forwardProgressCost = computeForwardProgressAndDetourCost(
            route = route,
            geometry = geometry,
            currentPosition = context.currentPosition,
            destination = context.destination
        )

        // 8. Backtracking / immediate return to the abandoned route corridor
        val abandonedRoadReturnCost = if (abandonedCorridors != null) {
            computeAbandonedCorridorReturnCost(
                candidateGeometry = geometry,
                destination = context.destination,
                corridors = abandonedCorridors
            )
        } else {
            0.0
        }

        // 9. Pointless self-loops & repeated opposite-direction road segments
        val loopAndBacktrackCost = computeSelfLoopAndRepeatedSegmentCost(route, geometry)

        // 10. Turn complexity
        val turnComplexityCost = computeTurnComplexityCost(route, instructions)

        // 11. Anti-oscillation hysteresis against recently abandoned route signatures
        val antiOscillationCost = if (signature.isNotEmpty() &&
            context.recentRejectedSignatures.contains(signature)
        ) {
            context.config.routeSwitchHysteresisSeconds * 2.5
        } else {
            0.0
        }

        return RouteScoreBreakdown(
            baseDurationCost = baseDurationCost,
            distanceCost = distanceCost,
            originOffsetCost = originOffsetCost,
            headingAlignmentCost = headingAlignmentCost,
            roadContinuationBonus = roadContinuationBonus,
            uTurnAndReversalCost = uTurnAndReversalCost,
            forwardProgressCost = forwardProgressCost,
            abandonedRoadReturnCost = abandonedRoadReturnCost,
            loopAndBacktrackCost = loopAndBacktrackCost,
            turnComplexityCost = turnComplexityCost,
            antiOscillationCost = antiOscillationCost,
            requiresImmediateUTurn = requiresImmediateUTurn,
            continuesForwardNaturally = continuesForwardNaturally,
            initialBearingDeltaDegrees = initialBearingDelta
        )
    }

    private fun computeInitialDepartureBearing(route: Route, geometry: RouteGeometry): Float {
        if (geometry.points.size < 2) {
            return route.steps.firstOrNull()?.maneuver?.bearingAfter?.toFloat() ?: 0f
        }
        val step0EndIdx = route.steps.firstOrNull()?.geometryEndIndex ?: geometry.points.lastIndex
        val step0Span = geometry.cumulativeMetersAtVertex(step0EndIdx)
        val lookahead = if (step0Span >= 10.0) {
            step0Span.coerceIn(10.0, 45.0)
        } else {
            min(35.0, geometry.totalLengthMeters)
        }
        return geometry.initialBearingOverMeters(lookahead)
    }

    private data class UTurnAnalysis(
        val earlyExplicitUTurns: Int,
        val laterExplicitUTurns: Int,
        val hasDisguisedBlockReversal: Boolean
    )

    private fun analyzeUTurnsAndBlockReversals(
        route: Route,
        geometry: RouteGeometry,
        instructions: List<NavigationInstruction>,
        reliableBearing: Float?,
        currentPosition: GeoPoint,
        immediateDepartureReversal: Boolean
    ): UTurnAnalysis {
        var earlyUTurns = 0
        var laterUTurns = 0

        for (i in 1 until route.steps.size) {
            val step = route.steps[i]
            val instr = instructions.getOrNull(i)
            val isExplicitUTurn = instr?.type == ManeuverType.U_TURN_LEFT ||
                instr?.type == ManeuverType.U_TURN_RIGHT ||
                step.maneuver.modifier?.contains("uturn", ignoreCase = true) == true

            val stepMeters = geometry.cumulativeMetersAtVertex(step.geometryStartIndex)

            val isGeometricSharpReversal = !isExplicitUTurn &&
                instr?.type != ManeuverType.ROUNDABOUT &&
                instr?.type != ManeuverType.ROTARY &&
                instr?.type != ManeuverType.ARRIVE &&
                instr?.type != ManeuverType.ARRIVE_LEFT &&
                instr?.type != ManeuverType.ARRIVE_RIGHT &&
                isPolylineSharpTurnaroundAt(geometry, stepMeters)

            if (isExplicitUTurn || isGeometricSharpReversal) {
                if (stepMeters <= EARLY_UTURN_WINDOW_METERS) {
                    earlyUTurns++
                } else {
                    laterUTurns++
                }
            }
        }

        // Detect disguised around-the-block P-turn / Q-turn (e.g. 3 right turns in 200 m
        // returning near the start while travelling opposite to the vehicle's heading)
        var disguisedBlockReversal = false
        if (!immediateDepartureReversal &&
            earlyUTurns == 0 &&
            reliableBearing != null &&
            geometry.totalLengthMeters >= 140.0 &&
            currentPosition.isValid
        ) {
            val maxScan = min(460.0, geometry.totalLengthMeters)
            var d = 110.0
            while (d <= maxScan) {
                val pt = geometry.pointAtDistanceMeters(d)
                val segBearing = geometry.bearingAtDistanceMeters(d)
                val bearingDiff = abs(GeoUtils.shortestAngleDeltaDegrees(reliableBearing, segBearing))
                if (bearingDiff >= 135f) {
                    val distFromOrigin = GeoUtils.haversineDistanceMeters(currentPosition, pt)
                    val bearingFromOrigin = GeoUtils.initialBearingDegrees(currentPosition, pt)
                    val isBehindOrigin = abs(
                        GeoUtils.shortestAngleDeltaDegrees(reliableBearing, bearingFromOrigin)
                    ) >= 110f
                    if (distFromOrigin <= 65.0 || (distFromOrigin <= 180.0 && isBehindOrigin)) {
                        disguisedBlockReversal = true
                        break
                    }
                }
                d += 30.0
            }
        }

        return UTurnAnalysis(
            earlyExplicitUTurns = earlyUTurns,
            laterExplicitUTurns = laterUTurns,
            hasDisguisedBlockReversal = disguisedBlockReversal
        )
    }

    private fun isPolylineSharpTurnaroundAt(
        geometry: RouteGeometry,
        vertexMeters: Double
    ): Boolean {
        if (vertexMeters < 12.0 || geometry.totalLengthMeters - vertexMeters < 12.0) {
            return false
        }
        val beforePt = geometry.pointAtDistanceMeters((vertexMeters - 18.0).coerceAtLeast(0.0))
        val pivotPt = geometry.pointAtDistanceMeters(vertexMeters)
        val afterPt = geometry.pointAtDistanceMeters(
            (vertexMeters + 18.0).coerceAtMost(geometry.totalLengthMeters)
        )
        if (GeoUtils.haversineDistanceMeters(beforePt, pivotPt) < 5.0 ||
            GeoUtils.haversineDistanceMeters(pivotPt, afterPt) < 5.0
        ) {
            return false
        }
        val inBearing = GeoUtils.initialBearingDegrees(beforePt, pivotPt)
        val outBearing = GeoUtils.initialBearingDegrees(pivotPt, afterPt)
        return abs(GeoUtils.shortestAngleDeltaDegrees(inBearing, outBearing)) >= 162f
    }

    private fun computeRoadContinuationBonus(
        route: Route,
        instructions: List<NavigationInstruction>,
        continuesForwardNaturally: Boolean,
        currentRoadName: String
    ): Double {
        if (!continuesForwardNaturally || route.steps.isEmpty()) return 0.0

        var continuousMeters = route.steps.first().distanceMeters
        for (i in 1 until instructions.size) {
            val instr = instructions[i]
            if (instr.isTrivialContinuation ||
                instr.type == ManeuverType.CONTINUE ||
                instr.type == ManeuverType.STRAIGHT
            ) {
                continuousMeters += route.steps[i].distanceMeters
            } else {
                break
            }
        }

        var bonus = when {
            continuousMeters >= 150.0 || continuousMeters >= route.totalDistanceMeters * 0.5 -> -18.0
            continuousMeters >= 60.0 -> -10.0
            else -> 0.0
        }

        val departRoad = route.steps.first().displayRoadLabel
        if (currentRoadName.isNotBlank() &&
            departRoad.isNotBlank() &&
            departRoad.equals(currentRoadName, ignoreCase = true)
        ) {
            bonus -= 12.0
        }
        return bonus
    }

    private fun computeForwardProgressAndDetourCost(
        route: Route,
        geometry: RouteGeometry,
        currentPosition: GeoPoint,
        destination: GeoPoint
    ): Double {
        if (!currentPosition.isValid || !destination.isValid) return 0.0
        val directDist = GeoUtils.haversineDistanceMeters(currentPosition, destination)
        if (!directDist.isFinite() || directDist < 80.0 || geometry.totalLengthMeters < 30.0) {
            return 0.0
        }

        val checkDist = min(300.0, max(60.0, geometry.totalLengthMeters * 0.4))
        val checkPt = geometry.pointAtDistanceMeters(checkDist)
        val afterDist = GeoUtils.haversineDistanceMeters(checkPt, destination)

        val progressRatio = ((directDist - afterDist) / checkDist).coerceIn(-1.0, 1.0)
        val earlyProgressTerm = when {
            progressRatio >= 0.25 -> -(progressRatio - 0.25) * 24.0
            progressRatio < -0.20 -> (-progressRatio - 0.20) * 85.0
            else -> 0.0
        }

        val detourRatio = route.totalDistanceMeters / max(directDist, 120.0)
        val excessDetourTerm = if (detourRatio > 3.0) {
            min(360.0, (detourRatio - 3.0) * 45.0)
        } else {
            0.0
        }

        return earlyProgressTerm + excessDetourTerm
    }

    private data class AbandonedCorridorSamples(
        val missedTurnCorridor: List<GeoPoint>,
        val immediatelySkippedBranch: List<GeoPoint>
    )

    private fun extractAbandonedCorridors(
        abandoned: AbandonedRouteContext,
        destination: GeoPoint
    ): AbandonedCorridorSamples {
        val geom = RouteGeometry(abandoned.route.geometry)
        if (geom.totalLengthMeters < 20.0) {
            return AbandonedCorridorSamples(emptyList(), emptyList())
        }

        val progressed = abandoned.progressedDistanceMeters.coerceIn(0.0, geom.totalLengthMeters)
        val missedPoints = ArrayList<GeoPoint>()
        val skippedBranchPoints = ArrayList<GeoPoint>()

        var d = max(0.0, progressed - 220.0)
        val missedEnd = min(geom.totalLengthMeters, progressed + 25.0)
        while (d <= missedEnd) {
            val pt = geom.pointAtDistanceMeters(d)
            if (GeoUtils.haversineDistanceMeters(pt, destination) > 65.0) {
                missedPoints.add(pt)
            }
            d += 20.0
        }

        var b = min(geom.totalLengthMeters, progressed + 30.0)
        val branchEnd = min(geom.totalLengthMeters, progressed + 280.0)
        while (b <= branchEnd) {
            val pt = geom.pointAtDistanceMeters(b)
            if (GeoUtils.haversineDistanceMeters(pt, destination) > 65.0) {
                skippedBranchPoints.add(pt)
            }
            b += 22.0
        }

        return AbandonedCorridorSamples(
            missedTurnCorridor = missedPoints,
            immediatelySkippedBranch = skippedBranchPoints
        )
    }

    private fun computeAbandonedCorridorReturnCost(
        candidateGeometry: RouteGeometry,
        destination: GeoPoint,
        corridors: AbandonedCorridorSamples
    ): Double {
        if (candidateGeometry.totalLengthMeters < 50.0) return 0.0
        if (corridors.missedTurnCorridor.isEmpty() && corridors.immediatelySkippedBranch.isEmpty()) {
            return 0.0
        }

        var revisitsMissedTurn = false
        var rejoinsSkippedBranchImmediately = false

        val maxScan = min(480.0, candidateGeometry.totalLengthMeters)
        var d = 45.0
        while (d <= maxScan) {
            val pt = candidateGeometry.pointAtDistanceMeters(d)
            if (GeoUtils.haversineDistanceMeters(pt, destination) > 65.0) {
                if (!revisitsMissedTurn && isNearAny(pt, corridors.missedTurnCorridor, 18.0)) {
                    revisitsMissedTurn = true
                }
                if (!rejoinsSkippedBranchImmediately &&
                    d <= 380.0 &&
                    isNearAny(pt, corridors.immediatelySkippedBranch, 18.0)
                ) {
                    rejoinsSkippedBranchImmediately = true
                }
            }
            if (revisitsMissedTurn) break
            d += 22.0
        }

        return when {
            revisitsMissedTurn -> 135.0
            rejoinsSkippedBranchImmediately -> 65.0
            else -> 0.0
        }
    }

    private fun computeSelfLoopAndRepeatedSegmentCost(
        route: Route,
        geometry: RouteGeometry
    ): Double {
        var loopCount = 0
        val scanLimit = min(geometry.totalLengthMeters, 5_000.0)
        if (scanLimit >= 160.0) {
            val stepMeters = 25.0
            val count = (scanLimit / stepMeters).toInt() + 1
            val sampledPts = Array(count) { idx -> geometry.pointAtDistanceMeters(idx * stepMeters) }

            var i = 0
            while (i < count) {
                // Require >= 130 m along-route separation (~6 samples) to constitute a loop
                var j = i + 6
                var foundFromI = false
                while (j < count) {
                    if (GeoUtils.haversineDistanceMeters(sampledPts[i], sampledPts[j]) <= 18.0) {
                        loopCount++
                        foundFromI = true
                        // Advance past this loop region so a single loop is counted once
                        i = j
                        break
                    }
                    j++
                }
                if (!foundFromI) {
                    i++
                }
                if (loopCount >= 2) break
            }
        }

        if (loopCount > 0) {
            return loopCount * 165.0
        }

        // Secondary check: repeated named road traversed in opposite directions within 700 m
        for (a in route.steps.indices) {
            val stepA = route.steps[a]
            val nameA = stepA.name.trim()
            if (nameA.length < 4 || nameA.contains("rotonda", ignoreCase = true)) continue
            val metersA = geometry.cumulativeMetersAtVertex(stepA.geometryStartIndex)
            val bearingA = geometry.bearingAtDistanceMeters(metersA + min(15.0, stepA.distanceMeters * 0.5))

            for (b in (a + 2) until route.steps.size) {
                val stepB = route.steps[b]
                if (!stepB.name.trim().equals(nameA, ignoreCase = true)) continue
                val metersB = geometry.cumulativeMetersAtVertex(stepB.geometryStartIndex)
                if (metersB - metersA > 700.0) break
                val bearingB = geometry.bearingAtDistanceMeters(metersB + min(15.0, stepB.distanceMeters * 0.5))
                if (abs(GeoUtils.shortestAngleDeltaDegrees(bearingA, bearingB)) >= 145f) {
                    return 120.0
                }
            }
        }

        return 0.0
    }

    private fun computeTurnComplexityCost(
        route: Route,
        instructions: List<NavigationInstruction>
    ): Double {
        var cost = 0.0
        for (i in 1 until instructions.size) {
            val instr = instructions[i]
            if (instr.isTrivialContinuation) continue
            when (instr.type) {
                ManeuverType.SHARP_LEFT, ManeuverType.SHARP_RIGHT -> cost += 8.5
                ManeuverType.TURN_LEFT, ManeuverType.TURN_RIGHT,
                ManeuverType.FORK_LEFT, ManeuverType.FORK_RIGHT,
                ManeuverType.ON_RAMP, ManeuverType.ON_RAMP_LEFT, ManeuverType.ON_RAMP_RIGHT,
                ManeuverType.OFF_RAMP, ManeuverType.OFF_RAMP_LEFT, ManeuverType.OFF_RAMP_RIGHT,
                ManeuverType.ROUNDABOUT, ManeuverType.ROTARY -> cost += 4.0
                else -> Unit
            }

            val stepDist = route.steps.getOrNull(i)?.distanceMeters ?: 0.0
            val nextInstr = instructions.getOrNull(i + 1)
            if (stepDist in 1.0..55.0 &&
                nextInstr != null &&
                !nextInstr.isTrivialContinuation &&
                nextInstr.type != ManeuverType.ARRIVE &&
                nextInstr.type != ManeuverType.ARRIVE_LEFT &&
                nextInstr.type != ManeuverType.ARRIVE_RIGHT
            ) {
                cost += 6.0
            }
        }
        return cost
    }

    private fun buildDecoratedAlternatives(
        ordered: List<RouteAlternative>,
        config: AppConfig
    ): List<RouteAlternative> {
        if (ordered.isEmpty()) return emptyList()
        val selectedDuration = ordered.first().route.totalDurationSeconds
        val maxComparable = selectedDuration + max(
            config.alternativeMaxExtraSecondsFloor,
            selectedDuration * config.alternativeMaxExtraRatio
        )

        return ordered.mapIndexed { idx, alt ->
            val isPrimary = idx == 0
            val delta = alt.route.totalDurationSeconds - selectedDuration
            val label = if (isPrimary) {
                TimeFormatter.formatDuration(alt.route.totalDurationSeconds)
            } else {
                TimeFormatter.formatAlternativeDelta(alt.route.totalDurationSeconds, selectedDuration)
            }
            alt.copy(
                isPrimary = isPrimary,
                durationDeltaSeconds = delta,
                durationDeltaLabel = label,
                isComparableDuration = isPrimary || alt.route.totalDurationSeconds <= maxComparable
            )
        }
    }

    private fun isNearAny(point: GeoPoint, targets: List<GeoPoint>, thresholdMeters: Double): Boolean {
        for (t in targets) {
            if (GeoUtils.haversineDistanceMeters(point, t) <= thresholdMeters) {
                return true
            }
        }
        return false
    }

    companion object {
        private const val DISTANCE_COST_SECONDS_PER_METER = 0.012 // 12 effective seconds per km
        private const val EARLY_UTURN_WINDOW_METERS = 400.0

        /**
         * Computes a compact corridor signature from interior geometry sample points so
         * route-oscillation hysteresis works across separate routing responses.
         */
        fun computeRouteSignature(route: Route): String {
            if (route.geometry.isEmpty()) return ""
            val geom = RouteGeometry(route.geometry)
            if (geom.totalLengthMeters < 10.0) {
                val p = route.geometry.first()
                return String.format(Locale.US, "%.3f,%.3f", p.latitude, p.longitude)
            }
            val fractions = doubleArrayOf(0.20, 0.40, 0.60, 0.80)
            return fractions.joinToString("|") { f ->
                val pt = geom.pointAtDistanceMeters(geom.totalLengthMeters * f)
                String.format(Locale.US, "%.3f,%.3f", pt.latitude, pt.longitude)
            }
        }
    }
}
