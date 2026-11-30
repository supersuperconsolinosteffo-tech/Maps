package com.maps.navigator.navigation

import com.maps.navigator.core.AppConfig
import com.maps.navigator.routing.Route
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.GeoUtils
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Immutable snapshot of vehicle progress along the active [Route].
 */
data class RouteProgressSnapshot(
    val currentSegmentIndex: Int,
    val currentStepIndex: Int,
    val upcomingInstruction: NavigationInstruction,
    val secondaryInstruction: NavigationInstruction?,
    val secondaryInstructionDistanceMeters: Double?,
    val distanceToNextManeuverMeters: Double,
    val progressedDistanceMeters: Double,
    val remainingDistanceMeters: Double,
    val remainingDurationSeconds: Double,
    val currentRoadName: String,
    val currentStepMaxSpeedKmh: Int?,
    val snappedPosition: GeoPoint,
    val distanceFromRouteMeters: Double,
    val hasArrived: Boolean,
    val snappedSegmentBearingDegrees: Float = 0f,
    val routeHeadingDiscrepancyDegrees: Float? = null
)

/**
 * Monotonic route-progress tracker.
 *
 * Maps live GPS coordinates onto [RouteGeometry], identifies the active driving leg
 * segment and upcoming maneuver (`step[i + 1]`), anticipates closely-spaced micro-turns
 * (`step[i + 2]`), surfaces a genuine U-turn instruction when a newly selected route
 * requires reversing direction on an undivided road, and guarantees that GPS jitter
 * never causes progress to regress to an already completed maneuver.
 */
class RouteProgressTracker(
    val route: Route,
    private val config: AppConfig = AppConfig()
) {
    val geometry: RouteGeometry = RouteGeometry(route.geometry)
    val instructions: List<NavigationInstruction> = ManeuverInterpreter.interpretRouteSteps(route)

    private val stepStartMeters: DoubleArray = DoubleArray(route.steps.size) { idx ->
        geometry.cumulativeMetersAtVertex(route.steps[idx].geometryStartIndex)
    }

    private val initialDepartureBearingDegrees: Float = run {
        val step0EndIdx = route.steps.firstOrNull()?.geometryEndIndex ?: geometry.points.lastIndex
        val step0Span = geometry.cumulativeMetersAtVertex(step0EndIdx)
        val lookahead = if (step0Span >= 10.0) {
            step0Span.coerceIn(10.0, 45.0)
        } else {
            min(35.0, geometry.totalLengthMeters)
        }
        geometry.initialBearingOverMeters(lookahead)
    }

    private var monotonicSegmentIndex: Int = 0
    private var monotonicStepIndex: Int = 0
    private var maxProgressedMeters: Double = 0.0

    fun initialSnapshot(): RouteProgressSnapshot {
        val origin = route.geometry.first()
        return buildSnapshot(
            segmentIndex = 0,
            stepIndex = 0,
            progressedMeters = 0.0,
            snappedPoint = origin,
            distanceFromRoute = 0.0,
            snappedSegmentBearing = geometry.segmentBearingAt(0),
            vehicleBearingDegrees = null
        )
    }

    /**
     * Updates route progress from a new GPS position.
     *
     * Progress only advances monotonically when the vehicle is reasonably close to the
     * route; noisy off-route points still report their exact [RouteProgressSnapshot.distanceFromRouteMeters]
     * for [RouteDeviationDetector] without corrupting completed maneuver indices.
     */
    fun update(
        point: GeoPoint,
        bearingDegrees: Float? = null
    ): RouteProgressSnapshot {
        val snap = geometry.snap(
            point = point,
            hintSegmentIndex = monotonicSegmentIndex,
            vehicleBearingDegrees = bearingDegrees
        ) ?: return buildSnapshot(
            segmentIndex = monotonicSegmentIndex,
            stepIndex = monotonicStepIndex,
            progressedMeters = maxProgressedMeters,
            snappedPoint = point,
            distanceFromRoute = Double.POSITIVE_INFINITY,
            snappedSegmentBearing = geometry.segmentBearingAt(monotonicSegmentIndex),
            vehicleBearingDegrees = bearingDegrees
        )

        val trueMinDist = geometry.minimumDistanceMeters(point, snap.segmentIndex)

        // Check whether the vehicle is currently travelling opposite to the initial segment
        // (e.g. before completing a genuinely necessary U-turn on an undivided street).
        // Do not falsely advance along-route progress while moving opposite to the segment.
        val snapHeadingDiff = if (bearingDegrees != null && bearingDegrees.isFinite()) {
            abs(GeoUtils.shortestAngleDeltaDegrees(bearingDegrees, snap.segmentBearingDegrees))
        } else {
            0f
        }

        // Only advance monotonic progress if within 60 m of the route and not moving opposite
        if (snap.distanceFromRouteMeters <= MAX_SNAP_LOCK_DISTANCE_METERS && snapHeadingDiff < 135f) {
            if (snap.segmentIndex > monotonicSegmentIndex) {
                monotonicSegmentIndex = snap.segmentIndex
            }
            if (snap.distanceAlongRouteMeters > maxProgressedMeters) {
                maxProgressedMeters = snap.distanceAlongRouteMeters
            }
            val resolvedStep = resolveDrivingStepIndex(maxProgressedMeters)
            if (resolvedStep > monotonicStepIndex) {
                monotonicStepIndex = resolvedStep
            }
        }

        return buildSnapshot(
            segmentIndex = monotonicSegmentIndex,
            stepIndex = monotonicStepIndex,
            progressedMeters = maxProgressedMeters,
            snappedPoint = snap.projectedPoint,
            distanceFromRoute = trueMinDist,
            snappedSegmentBearing = snap.segmentBearingDegrees,
            vehicleBearingDegrees = bearingDegrees
        )
    }

    /**
     * Determines which step the vehicle is currently travelling along (`0..steps.lastIndex`).
     * A step `i` spans `[stepStartMeters[i], stepStartMeters[i + 1])`.
     */
    private fun resolveDrivingStepIndex(progressedMeters: Double): Int {
        if (route.steps.size <= 1) return 0
        var active = monotonicStepIndex
        for (idx in monotonicStepIndex until route.steps.lastIndex) {
            val nextManeuverAt = stepStartMeters[idx + 1]
            val stepSpan = (nextManeuverAt - stepStartMeters[idx]).coerceAtLeast(0.0)
            // Scale completion tolerance on very short initial steps after rerouting so
            // an immediate upcoming turn 10 m ahead is never skipped at progressedMeters = 0.
            val tolerance = min(MANEUVER_COMPLETION_TOLERANCE_METERS, stepSpan * 0.35)
            if (progressedMeters >= nextManeuverAt - tolerance) {
                active = idx + 1
            } else {
                break
            }
        }
        return active.coerceIn(0, route.steps.lastIndex)
    }

    private fun buildSnapshot(
        segmentIndex: Int,
        stepIndex: Int,
        progressedMeters: Double,
        snappedPoint: GeoPoint,
        distanceFromRoute: Double,
        snappedSegmentBearing: Float,
        vehicleBearingDegrees: Float?
    ): RouteProgressSnapshot {
        val totalPolyMeters = geometry.totalLengthMeters.coerceAtLeast(1.0)
        val scaleFactor = if (route.totalDistanceMeters > 0.0) {
            route.totalDistanceMeters / totalPolyMeters
        } else {
            1.0
        }

        val scaledProgressed = (progressedMeters * scaleFactor)
            .coerceIn(0.0, route.totalDistanceMeters)
        val remainingMeters = (route.totalDistanceMeters - scaledProgressed)
            .coerceAtLeast(0.0)

        val steps = route.steps
        val clampedStepIdx = stepIndex.coerceIn(0, (steps.size - 1).coerceAtLeast(0))

        // In OSRM semantics: while driving along step[i], the upcoming maneuver is step[i + 1]
        // (located at stepStartMeters[i + 1]). When already at the final arrive step, use it directly.
        val upcomingIdx = if (clampedStepIdx + 1 < instructions.size) {
            clampedStepIdx + 1
        } else {
            clampedStepIdx
        }
        val nominalUpcomingInstruction = instructions.getOrElse(upcomingIdx) {
            NavigationInstruction(
                maneuverId = "${route.id}_arrive",
                stepIndex = 0,
                type = ManeuverType.ARRIVE,
                primaryText = "Arrivo a destinazione",
                secondaryShortText = "Poi arrivo",
                streetName = ""
            )
        }

        val maneuverPolyMeters = if (upcomingIdx < stepStartMeters.size) {
            stepStartMeters[upcomingIdx]
        } else {
            geometry.totalLengthMeters
        }
        val nominalDistToNext = max(0.0, (maneuverPolyMeters - progressedMeters) * scaleFactor)

        val currentStep = steps.getOrNull(clampedStepIdx)
        val currentRoadLabel = currentStep?.displayRoadLabel.orEmpty()
        val hasArrived = remainingMeters <= config.arrivalThresholdMeters &&
            (nominalUpcomingInstruction.type == ManeuverType.ARRIVE ||
                nominalUpcomingInstruction.type == ManeuverType.ARRIVE_LEFT ||
                nominalUpcomingInstruction.type == ManeuverType.ARRIVE_RIGHT) &&
            progressedMeters >= (geometry.totalLengthMeters - config.arrivalThresholdMeters * 1.5).coerceAtLeast(0.0)

        val headingDiscrepancy = computeCornerAwareHeadingDiscrepancy(
            vehicleBearing = vehicleBearingDegrees,
            segmentIndex = segmentIndex,
            snappedSegmentBearing = snappedSegmentBearing,
            progressedMeters = progressedMeters
        )

        // When a newly installed route genuinely departs opposite to the vehicle's current
        // direction of travel on an undivided street (where OSRM emits `depart` in reverse
        // rather than an explicit `uturn` step), surface an immediate U-turn instruction
        // until the vehicle aligns with the route's departure bearing.
        val requiresImmediateReversalInstruction = !hasArrived &&
            clampedStepIdx == 0 &&
            progressedMeters < INITIAL_REVERSAL_WINDOW_METERS &&
            distanceFromRoute <= MAX_SNAP_LOCK_DISTANCE_METERS &&
            vehicleBearingDegrees != null &&
            vehicleBearingDegrees.isFinite() &&
            geometry.totalLengthMeters >= 20.0 &&
            nominalUpcomingInstruction.type != ManeuverType.U_TURN_LEFT &&
            nominalUpcomingInstruction.type != ManeuverType.U_TURN_RIGHT &&
            abs(GeoUtils.shortestAngleDeltaDegrees(vehicleBearingDegrees, initialDepartureBearingDegrees)) >= 135f

        val effectiveUpcomingInstruction: NavigationInstruction
        val effectiveDistanceToManeuver: Double
        val secondaryInstr: NavigationInstruction?
        val secondaryGap: Double?

        if (requiresImmediateReversalInstruction) {
            effectiveUpcomingInstruction = NavigationInstruction(
                maneuverId = "${route.id}_step_0_reversal_uturn",
                stepIndex = 0,
                type = ManeuverType.U_TURN_LEFT,
                primaryText = "Inversione a U",
                secondaryShortText = "Poi inversione a U",
                streetName = currentRoadLabel,
                stepDistanceMeters = currentStep?.distanceMeters ?: 0.0
            )
            effectiveDistanceToManeuver = 0.0
            if (!nominalUpcomingInstruction.isTrivialContinuation &&
                nominalDistToNext <= config.secondaryManeuverMaxStepMeters
            ) {
                secondaryInstr = nominalUpcomingInstruction
                secondaryGap = nominalDistToNext
            } else {
                secondaryInstr = null
                secondaryGap = null
            }
        } else {
            effectiveUpcomingInstruction = nominalUpcomingInstruction
            effectiveDistanceToManeuver = nominalDistToNext
            val resolvedSecondary = resolveSecondaryManeuver(
                upcomingIdx = upcomingIdx,
                distanceToPrimaryMeters = nominalDistToNext
            )
            secondaryInstr = resolvedSecondary.first
            secondaryGap = resolvedSecondary.second
        }

        val remainingDuration = computeRemainingDurationSeconds(
            drivingStepIndex = clampedStepIdx,
            progressedPolyMeters = progressedMeters
        )

        return RouteProgressSnapshot(
            currentSegmentIndex = segmentIndex,
            currentStepIndex = clampedStepIdx,
            upcomingInstruction = effectiveUpcomingInstruction,
            secondaryInstruction = secondaryInstr,
            secondaryInstructionDistanceMeters = secondaryGap,
            distanceToNextManeuverMeters = if (hasArrived) 0.0 else effectiveDistanceToManeuver,
            progressedDistanceMeters = scaledProgressed,
            remainingDistanceMeters = if (hasArrived) 0.0 else remainingMeters,
            remainingDurationSeconds = if (hasArrived) 0.0 else remainingDuration,
            currentRoadName = currentRoadLabel,
            currentStepMaxSpeedKmh = currentStep?.maxSpeedKmh,
            snappedPosition = snappedPoint,
            distanceFromRouteMeters = distanceFromRoute,
            hasArrived = hasArrived,
            snappedSegmentBearingDegrees = snappedSegmentBearing,
            routeHeadingDiscrepancyDegrees = headingDiscrepancy
        )
    }

    private fun computeCornerAwareHeadingDiscrepancy(
        vehicleBearing: Float?,
        segmentIndex: Int,
        snappedSegmentBearing: Float,
        progressedMeters: Double
    ): Float? {
        if (vehicleBearing == null || !vehicleBearing.isFinite() || geometry.segmentCount == 0) {
            return null
        }
        var minDelta = abs(GeoUtils.shortestAngleDeltaDegrees(vehicleBearing, snappedSegmentBearing))

        // Near segment transition vertices (planned turns), allow smooth transition between
        // incoming and outgoing segment bearings so legal turns never look like wrong-way travel.
        val nextVertexMeters = geometry.cumulativeMetersAtVertex(
            (segmentIndex + 1).coerceAtMost(geometry.points.lastIndex)
        )
        if (segmentIndex + 1 < geometry.segmentCount &&
            abs(nextVertexMeters - progressedMeters) <= CORNER_HEADING_BUFFER_METERS
        ) {
            val nextBearing = geometry.segmentBearingAt(segmentIndex + 1)
            minDelta = min(minDelta, abs(GeoUtils.shortestAngleDeltaDegrees(vehicleBearing, nextBearing)))
        }

        val prevVertexMeters = geometry.cumulativeMetersAtVertex(segmentIndex)
        if (segmentIndex > 0 &&
            abs(progressedMeters - prevVertexMeters) <= CORNER_HEADING_BUFFER_METERS
        ) {
            val prevBearing = geometry.segmentBearingAt(segmentIndex - 1)
            minDelta = min(minDelta, abs(GeoUtils.shortestAngleDeltaDegrees(vehicleBearing, prevBearing)))
        }
        return minDelta
    }

    private fun resolveSecondaryManeuver(
        upcomingIdx: Int,
        distanceToPrimaryMeters: Double
    ): Pair<NavigationInstruction?, Double?> {
        if (distanceToPrimaryMeters > config.secondaryManeuverApproachWindowMeters) {
            return null to null
        }
        val primaryStep = route.steps.getOrNull(upcomingIdx) ?: return null to null

        var candidateIdx = upcomingIdx + 1
        var gapMeters = primaryStep.distanceMeters

        val immediateNextRaw = route.steps.getOrNull(candidateIdx)?.maneuver?.type.orEmpty()
        if ((primaryStep.maneuver.type.equals("roundabout", ignoreCase = true) ||
                primaryStep.maneuver.type.equals("rotary", ignoreCase = true)) &&
            (immediateNextRaw.equals("exit roundabout", ignoreCase = true) ||
                immediateNextRaw.equals("exit rotary", ignoreCase = true))
        ) {
            val exitStep = route.steps[candidateIdx]
            gapMeters += exitStep.distanceMeters
            candidateIdx += 1
        }

        if (gapMeters > config.secondaryManeuverMaxStepMeters) {
            return null to null
        }

        val candidate = instructions.getOrNull(candidateIdx) ?: return null to null
        if (candidate.isTrivialContinuation) {
            return null to null
        }
        return candidate to gapMeters
    }

    private fun computeRemainingDurationSeconds(
        drivingStepIndex: Int,
        progressedPolyMeters: Double
    ): Double {
        val steps = route.steps
        if (steps.isEmpty()) return 0.0

        var remDuration = 0.0
        val currentStep = steps[drivingStepIndex]
        val stepStart = stepStartMeters[drivingStepIndex]
        val stepEnd = if (drivingStepIndex + 1 < stepStartMeters.size) {
            stepStartMeters[drivingStepIndex + 1]
        } else {
            geometry.totalLengthMeters
        }
        val stepSpan = (stepEnd - stepStart).coerceAtLeast(0.0)
        if (stepSpan > 0.5) {
            val remainingFraction = ((stepEnd - progressedPolyMeters) / stepSpan).coerceIn(0.0, 1.0)
            remDuration += currentStep.durationSeconds * remainingFraction
        }

        for (i in (drivingStepIndex + 1) until steps.size) {
            remDuration += steps[i].durationSeconds
        }
        return remDuration.coerceAtLeast(0.0)
    }

    companion object {
        private const val MANEUVER_COMPLETION_TOLERANCE_METERS = 8.0
        private const val MAX_SNAP_LOCK_DISTANCE_METERS = 60.0
        private const val INITIAL_REVERSAL_WINDOW_METERS = 45.0
        private const val CORNER_HEADING_BUFFER_METERS = 28.0
    }
}
