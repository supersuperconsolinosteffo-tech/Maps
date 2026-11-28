package com.maps.navigator.navigation

import com.maps.navigator.core.AppConfig
import com.maps.navigator.routing.Route
import com.maps.navigator.util.GeoPoint
import kotlin.math.max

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
    val hasArrived: Boolean
)

/**
 * Monotonic route-progress tracker.
 *
 * Maps live GPS coordinates onto [RouteGeometry], identifies the active driving leg
 * segment and upcoming maneuver (`step[i + 1]`), anticipates closely-spaced micro-turns
 * (`step[i + 2]`), and guarantees that GPS jitter never causes progress to regress to
 * an already completed maneuver.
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
            distanceFromRoute = 0.0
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
            distanceFromRoute = Double.POSITIVE_INFINITY
        )

        val trueMinDist = geometry.minimumDistanceMeters(point, snap.segmentIndex)

        // Only advance monotonic progress if within 60 m of the route (prevents wild off-route
        // excursions from falsely marking later maneuvers as completed)
        if (snap.distanceFromRouteMeters <= MAX_SNAP_LOCK_DISTANCE_METERS) {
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
            distanceFromRoute = trueMinDist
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
            // Advance past maneuver once within 8 m past or beyond its vertex
            if (progressedMeters >= nextManeuverAt - MANEUVER_COMPLETION_TOLERANCE_METERS) {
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
        distanceFromRoute: Double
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
        val upcomingInstruction = instructions.getOrElse(upcomingIdx) {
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
        val distanceToNextManeuver = max(0.0, (maneuverPolyMeters - progressedMeters) * scaleFactor)

        // Secondary ("Then ...") maneuver anticipation when turns are closely spaced
        val (secondaryInstr, secondaryGap) = resolveSecondaryManeuver(
            upcomingIdx = upcomingIdx,
            distanceToPrimaryMeters = distanceToNextManeuver
        )

        val remainingDuration = computeRemainingDurationSeconds(
            drivingStepIndex = clampedStepIdx,
            progressedPolyMeters = progressedMeters
        )

        val currentStep = steps.getOrNull(clampedStepIdx)
        val hasArrived = remainingMeters <= config.arrivalThresholdMeters &&
            (upcomingInstruction.type == ManeuverType.ARRIVE ||
                upcomingInstruction.type == ManeuverType.ARRIVE_LEFT ||
                upcomingInstruction.type == ManeuverType.ARRIVE_RIGHT)

        return RouteProgressSnapshot(
            currentSegmentIndex = segmentIndex,
            currentStepIndex = clampedStepIdx,
            upcomingInstruction = upcomingInstruction,
            secondaryInstruction = secondaryInstr,
            secondaryInstructionDistanceMeters = secondaryGap,
            distanceToNextManeuverMeters = if (hasArrived) 0.0 else distanceToNextManeuver,
            progressedDistanceMeters = scaledProgressed,
            remainingDistanceMeters = if (hasArrived) 0.0 else remainingMeters,
            remainingDurationSeconds = if (hasArrived) 0.0 else remainingDuration,
            currentRoadName = currentStep?.displayRoadLabel.orEmpty(),
            currentStepMaxSpeedKmh = currentStep?.maxSpeedKmh,
            snappedPosition = snappedPoint,
            distanceFromRouteMeters = distanceFromRoute,
            hasArrived = hasArrived
        )
    }

    private fun resolveSecondaryManeuver(
        upcomingIdx: Int,
        distanceToPrimaryMeters: Double
    ): Pair<NavigationInstruction?, Double?> {
        if (distanceToPrimaryMeters > config.secondaryManeuverApproachWindowMeters) {
            return null to null
        }
        val primaryStep = route.steps.getOrNull(upcomingIdx) ?: return null to null

        // Handle OSRM roundabout pair: if upcomingIdx is `roundabout` and upcomingIdx+1 is
        // `exit roundabout`, look one step further for the actual subsequent turn, unless
        // another turn follows closely right after exiting the roundabout.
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
    }
}
