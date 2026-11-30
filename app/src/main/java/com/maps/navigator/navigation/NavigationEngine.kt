package com.maps.navigator.navigation

import com.maps.navigator.core.AppConfig
import com.maps.navigator.location.LocationData
import com.maps.navigator.routing.RouteAlternative
import com.maps.navigator.search.SearchResult
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.GeoUtils
import com.maps.navigator.util.TimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Pure Kotlin Turn-by-Turn Navigation Engine with adaptive route selection.
 *
 * Independent of Jetpack Compose, Android Views, and HTTP clients:
 * - Manages route preview selection without issuing new network calls.
 * - Tracks monotonic progress along the active route.
 * - Evaluates heading-aware off-route and wrong-way deviations with noise hysteresis.
 * - Ranks reroute candidates via [AdaptiveRouteSelector] so navigation naturally adapts
 *   to the road and direction the user is actually travelling on rather than reflexively
 *   demanding unnecessary U-turns.
 * - Guards overlapping async reroute responses via monotonic sequence tokens.
 */
class NavigationEngine(
    private val configProvider: () -> AppConfig = { AppConfig() },
    private val routeSelector: AdaptiveRouteSelector = AdaptiveRouteSelector()
) {
    sealed class EngineEvent {
        data object None : EngineEvent()
        data class RerouteRequested(
            val sequenceId: Long,
            val origin: GeoPoint,
            val destination: SearchResult,
            val originBearingDegrees: Float? = null,
            val speedKmh: Double = 0.0,
            val expectedRemainingDistanceMeters: Double? = null,
            val expectedRemainingDurationSeconds: Double? = null
        ) : EngineEvent()
        data class Arrived(val destination: SearchResult) : EngineEvent()
    }

    private val _state = MutableStateFlow(NavigationState())
    val state: StateFlow<NavigationState> = _state.asStateFlow()

    private val deviationDetector = RouteDeviationDetector(configProvider)
    private var progressTracker: RouteProgressTracker? = null
    private var rerouteSequenceGenerator: Long = 0L
    private var activeRerouteSequenceId: Long = 0L

    private var pendingRerouteOrigin: GeoPoint? = null
    private var pendingRerouteBearing: Float? = null
    private var pendingRerouteSpeedKmh: Double = 0.0
    private var pendingRerouteRequestedAtMs: Long = Long.MIN_VALUE
    private var abandonedContextAtReroute: AbandonedRouteContext? = null
    private val recentAbandonedSignatures = ArrayDeque<String>(MAX_RECENT_SIGNATURES)

    @Synchronized
    fun setRoutePreview(
        destination: SearchResult,
        alternatives: List<RouteAlternative>,
        initialOrigin: GeoPoint? = null,
        initialLocation: LocationData? = null
    ) {
        if (alternatives.isEmpty()) return
        val cfg = configProvider()
        rerouteSequenceGenerator++
        clearPendingRerouteTracking()
        recentAbandonedSignatures.clear()
        deviationDetector.fullReset()

        val initialBearing = initialLocation?.bearingDegrees?.takeIf {
            initialLocation.hasReliableMovingBearing(cfg.minReliableHeadingSpeedKmh)
        }

        val initialSelectedIdx = if (initialBearing != null && alternatives.size > 1) {
            val originPt = initialLocation.point
            val selection = routeSelector.selectBestRoute(
                candidates = alternatives,
                context = RouteSelectionContext(
                    currentPosition = originPt,
                    destination = destination.point,
                    vehicleBearingDegrees = initialBearing,
                    speedKmh = initialLocation.effectiveSpeedKmh,
                    config = cfg
                ),
                filterUnnaturalSecondaryAlternatives = false
            )
            val bestId = selection?.selectedCandidate?.alternative?.route?.id
            alternatives.indexOfFirst { it.route.id == bestId }.takeIf { it >= 0 } ?: 0
        } else {
            0
        }

        val decorated = recalculateRelativeLabels(alternatives, selectedIndex = initialSelectedIdx)
        val chosenRoute = decorated[initialSelectedIdx].route
        val tracker = RouteProgressTracker(chosenRoute, cfg)
        val snapOrigin = initialLocation?.point ?: initialOrigin
        val initialSnap = if (snapOrigin != null && snapOrigin.isValid) {
            tracker.update(snapOrigin, initialBearing)
        } else {
            tracker.initialSnapshot()
        }
        progressTracker = tracker

        _state.value = NavigationState(
            mode = SessionMode.ROUTE_PREVIEW,
            destination = destination,
            routes = decorated,
            selectedRouteIndex = initialSelectedIdx,
            progress = initialSnap,
            isRerouting = false,
            rerouteErrorMessage = null
        )
    }

    /**
     * Immediately switches the selected route among already-fetched alternatives
     * without issuing any additional network request.
     */
    @Synchronized
    fun selectRouteAlternative(index: Int, currentLocation: LocationData? = null): Boolean {
        val current = _state.value
        if (index !in current.routes.indices) return false
        if (index == current.selectedRouteIndex && progressTracker != null) return true

        val cfg = configProvider()
        val updatedAlternatives = recalculateRelativeLabels(current.routes, selectedIndex = index)
        val chosenRoute = updatedAlternatives[index].route
        val tracker = RouteProgressTracker(chosenRoute, cfg)
        val snap = if (currentLocation != null) {
            val movingBearing = currentLocation.bearingDegrees.takeIf {
                currentLocation.hasReliableMovingBearing(cfg.minReliableHeadingSpeedKmh)
            }
            tracker.update(
                point = currentLocation.point,
                bearingDegrees = movingBearing
            )
        } else {
            tracker.initialSnapshot()
        }
        progressTracker = tracker
        clearPendingRerouteTracking()
        deviationDetector.fullReset()

        _state.value = current.copy(
            routes = updatedAlternatives,
            selectedRouteIndex = index,
            progress = snap,
            isRerouting = false,
            rerouteErrorMessage = null
        )
        return true
    }

    @Synchronized
    fun selectRouteById(routeId: String, currentLocation: LocationData? = null): Boolean {
        val idx = _state.value.routes.indexOfFirst { it.route.id == routeId }
        if (idx < 0) return false
        return selectRouteAlternative(idx, currentLocation)
    }

    @Synchronized
    fun startNavigation(currentLocation: LocationData? = null): Boolean {
        val current = _state.value
        val activeRoute = current.activeRoute ?: return false
        val cfg = configProvider()
        val tracker = RouteProgressTracker(activeRoute, cfg)
        val snap = if (currentLocation != null) {
            val movingBearing = currentLocation.bearingDegrees.takeIf {
                currentLocation.hasReliableMovingBearing(cfg.minReliableHeadingSpeedKmh)
            }
            tracker.update(
                point = currentLocation.point,
                bearingDegrees = movingBearing
            )
        } else {
            tracker.initialSnapshot()
        }
        progressTracker = tracker
        clearPendingRerouteTracking()
        recentAbandonedSignatures.clear()
        deviationDetector.fullReset()

        _state.value = current.copy(
            mode = SessionMode.NAVIGATING,
            progress = snap,
            isRerouting = false,
            rerouteErrorMessage = null
        )
        return true
    }

    @Synchronized
    fun pauseNavigation() {
        val current = _state.value
        if (current.mode == SessionMode.NAVIGATING) {
            _state.value = current.copy(mode = SessionMode.PAUSED)
        }
    }

    @Synchronized
    fun resumeNavigation() {
        val current = _state.value
        if (current.mode == SessionMode.PAUSED) {
            _state.value = current.copy(mode = SessionMode.NAVIGATING)
        }
    }

    @Synchronized
    fun stopNavigation() {
        progressTracker = null
        deviationDetector.fullReset()
        rerouteSequenceGenerator++
        clearPendingRerouteTracking()
        recentAbandonedSignatures.clear()
        _state.value = NavigationState(mode = SessionMode.IDLE)
    }

    /**
     * Processes a live GPS update during active navigation.
     */
    @Synchronized
    fun onLocationUpdated(location: LocationData): EngineEvent {
        val current = _state.value
        if (current.mode != SessionMode.NAVIGATING) {
            return EngineEvent.None
        }
        val tracker = progressTracker ?: return EngineEvent.None
        val destination = current.destination ?: return EngineEvent.None
        val cfg = configProvider()

        val reliableMovingBearing = location.bearingDegrees.takeIf {
            location.hasReliableMovingBearing(cfg.minReliableHeadingSpeedKmh)
        }

        val snapshot = tracker.update(
            point = location.point,
            bearingDegrees = reliableMovingBearing
        )

        if (snapshot.hasArrived) {
            clearPendingRerouteTracking()
            _state.value = current.copy(
                mode = SessionMode.ARRIVED,
                progress = snapshot,
                isRerouting = false,
                rerouteErrorMessage = null
            )
            return EngineEvent.Arrived(destination)
        }

        val upcomingIsUTurn = snapshot.upcomingInstruction.type == ManeuverType.U_TURN_LEFT ||
            snapshot.upcomingInstruction.type == ManeuverType.U_TURN_RIGHT

        // Evaluate spatial and heading-aware deviation against the CURRENT active route
        val decision = deviationDetector.evaluate(
            distanceFromRouteMeters = snapshot.distanceFromRouteMeters,
            accuracyMeters = location.accuracyMeters,
            timestampMillis = location.elapsedRealtimeMillis,
            speedKmh = location.effectiveSpeedKmh,
            hasReliableBearing = reliableMovingBearing != null,
            routeHeadingDiscrepancyDegrees = snapshot.routeHeadingDiscrepancyDegrees,
            isUpcomingManeuverUTurn = upcomingIsUTurn
        )

        return when (decision) {
            is DeviationDecision.TriggerReroute -> {
                if (!current.isRerouting) {
                    emitNewRerouteRequest(current, snapshot, location, reliableMovingBearing, destination)
                } else if (shouldSupersedeInFlightReroute(location, reliableMovingBearing, cfg)) {
                    emitNewRerouteRequest(current, snapshot, location, reliableMovingBearing, destination)
                } else {
                    _state.value = current.copy(progress = snapshot)
                    EngineEvent.None
                }
            }

            is DeviationDecision.CooldownActive,
            is DeviationDecision.OffRouteAccumulating -> {
                // If an earlier reroute has stalled in flight while the driver significantly
                // changed road again, supersede it cleanly without waiting for timeout.
                if (current.isRerouting && shouldSupersedeInFlightReroute(location, reliableMovingBearing, cfg)) {
                    emitNewRerouteRequest(current, snapshot, location, reliableMovingBearing, destination)
                } else {
                    _state.value = current.copy(progress = snapshot)
                    EngineEvent.None
                }
            }

            is DeviationDecision.OnRoute -> {
                _state.value = current.copy(
                    progress = snapshot,
                    rerouteErrorMessage = null
                )
                EngineEvent.None
            }

            is DeviationDecision.IgnoredLowAccuracy -> {
                _state.value = current.copy(progress = snapshot)
                EngineEvent.None
            }
        }
    }

    private fun emitNewRerouteRequest(
        current: NavigationState,
        snapshot: RouteProgressSnapshot,
        location: LocationData,
        reliableMovingBearing: Float?,
        destination: SearchResult
    ): EngineEvent.RerouteRequested {
        val seqId = ++rerouteSequenceGenerator
        activeRerouteSequenceId = seqId
        pendingRerouteOrigin = location.point
        pendingRerouteBearing = reliableMovingBearing
        pendingRerouteSpeedKmh = location.effectiveSpeedKmh
        pendingRerouteRequestedAtMs = location.elapsedRealtimeMillis

        current.activeRoute?.let { active ->
            abandonedContextAtReroute = AbandonedRouteContext(
                route = active,
                progressedDistanceMeters = snapshot.progressedDistanceMeters,
                lastRoadName = snapshot.currentRoadName
            )
            recordAbandonedSignature(AdaptiveRouteSelector.computeRouteSignature(active))
        }

        _state.value = current.copy(
            progress = snapshot,
            isRerouting = true,
            rerouteErrorMessage = null
        )

        return EngineEvent.RerouteRequested(
            sequenceId = seqId,
            origin = location.point,
            destination = destination,
            originBearingDegrees = reliableMovingBearing,
            speedKmh = location.effectiveSpeedKmh,
            expectedRemainingDistanceMeters = snapshot.remainingDistanceMeters,
            expectedRemainingDurationSeconds = snapshot.remainingDurationSeconds
        )
    }

    private fun shouldSupersedeInFlightReroute(
        location: LocationData,
        reliableMovingBearing: Float?,
        cfg: AppConfig
    ): Boolean {
        val prevOrigin = pendingRerouteOrigin ?: return false
        if (pendingRerouteRequestedAtMs == Long.MIN_VALUE) return false
        val elapsedMs = location.elapsedRealtimeMillis - pendingRerouteRequestedAtMs
        if (elapsedMs < cfg.rerouteInFlightSupersedeMs) return false

        val movedMeters = GeoUtils.haversineDistanceMeters(prevOrigin, location.point)
        if (movedMeters.isFinite() && movedMeters >= cfg.rerouteSupersedeDistanceMeters) {
            return true
        }
        val prevBearing = pendingRerouteBearing
        if (prevBearing != null && reliableMovingBearing != null) {
            val turnDelta = abs(GeoUtils.shortestAngleDeltaDegrees(prevBearing, reliableMovingBearing))
            if (turnDelta >= 55f && movedMeters >= 25.0) {
                return true
            }
        }
        return false
    }

    /**
     * Evaluates and applies a newly calculated route batch from automatic rerouting ONLY
     * if [sequenceId] matches the latest active request, selecting the most natural forward
     * route via [AdaptiveRouteSelector] and immediately updating maneuver instructions,
     * road name, distance, remaining duration, and ETA.
     */
    @Synchronized
    fun onRerouteSucceeded(
        sequenceId: Long,
        newAlternatives: List<RouteAlternative>,
        latestLocation: LocationData?
    ): Boolean {
        if (sequenceId != activeRerouteSequenceId) {
            return false
        }
        val current = _state.value
        val destination = current.destination
        if (current.mode != SessionMode.NAVIGATING || destination == null || newAlternatives.isEmpty()) {
            return false
        }

        val cfg = configProvider()
        val evalPosition = latestLocation?.point
            ?.takeIf { it.isValid }
            ?: pendingRerouteOrigin
            ?: newAlternatives.first().route.geometry.first()

        val evalBearing = if (latestLocation != null) {
            latestLocation.bearingDegrees.takeIf {
                latestLocation.hasReliableMovingBearing(cfg.minReliableHeadingSpeedKmh)
            } ?: pendingRerouteBearing
        } else {
            pendingRerouteBearing
        }

        val evalSpeed = latestLocation?.effectiveSpeedKmh
            ?.takeIf { it > 0.0 }
            ?: pendingRerouteSpeedKmh.takeIf { it > 0.0 }
            ?: 36.0

        val selectionContext = RouteSelectionContext(
            currentPosition = evalPosition,
            destination = destination.point,
            vehicleBearingDegrees = evalBearing,
            speedKmh = evalSpeed,
            currentRoadName = current.progress?.currentRoadName.orEmpty(),
            abandonedRoute = abandonedContextAtReroute,
            recentRejectedSignatures = recentAbandonedSignatures.toSet(),
            config = cfg
        )

        val outcome = routeSelector.selectBestRoute(
            candidates = newAlternatives,
            context = selectionContext,
            filterUnnaturalSecondaryAlternatives = true
        ) ?: return false

        val decorated = outcome.decoratedAlternatives
        val newPrimary = decorated.first().route
        val tracker = RouteProgressTracker(newPrimary, cfg)
        val snap = if (latestLocation != null && latestLocation.point.isValid) {
            tracker.update(
                point = latestLocation.point,
                bearingDegrees = evalBearing
            )
        } else if (evalPosition.isValid) {
            tracker.update(
                point = evalPosition,
                bearingDegrees = evalBearing
            )
        } else {
            tracker.initialSnapshot()
        }

        progressTracker = tracker
        clearPendingRerouteTracking()
        deviationDetector.resetAfterReroute(latestLocation?.elapsedRealtimeMillis)

        _state.value = current.copy(
            routes = decorated,
            selectedRouteIndex = 0,
            progress = snap,
            isRerouting = false,
            rerouteErrorMessage = null
        )
        return true
    }

    /**
     * Preserves the previous valid route in memory when automatic rerouting fails,
     * exposes a discreet status message, and allows subsequent retries after cooldown.
     */
    @Synchronized
    fun onRerouteFailed(sequenceId: Long, userMessage: String) {
        if (sequenceId != activeRerouteSequenceId) return
        clearPendingRerouteTracking()
        val current = _state.value
        if (current.mode == SessionMode.NAVIGATING) {
            _state.value = current.copy(
                isRerouting = false,
                rerouteErrorMessage = userMessage
            )
        }
    }

    private fun clearPendingRerouteTracking() {
        activeRerouteSequenceId = 0L
        pendingRerouteOrigin = null
        pendingRerouteBearing = null
        pendingRerouteSpeedKmh = 0.0
        pendingRerouteRequestedAtMs = Long.MIN_VALUE
        abandonedContextAtReroute = null
    }

    private fun recordAbandonedSignature(signature: String) {
        if (signature.isEmpty()) return
        recentAbandonedSignatures.remove(signature)
        recentAbandonedSignatures.addLast(signature)
        while (recentAbandonedSignatures.size > MAX_RECENT_SIGNATURES) {
            recentAbandonedSignatures.removeFirst()
        }
    }

    private fun recalculateRelativeLabels(
        alternatives: List<RouteAlternative>,
        selectedIndex: Int
    ): List<RouteAlternative> {
        val selectedDuration = alternatives[selectedIndex].route.totalDurationSeconds
        val cfg = configProvider()
        val maxComparable = selectedDuration + kotlin.math.max(
            cfg.alternativeMaxExtraSecondsFloor,
            selectedDuration * cfg.alternativeMaxExtraRatio
        )
        return alternatives.mapIndexed { idx, alt ->
            val isSelected = idx == selectedIndex
            val delta = alt.route.totalDurationSeconds - selectedDuration
            val label = if (isSelected) {
                TimeFormatter.formatDuration(alt.route.totalDurationSeconds)
            } else {
                TimeFormatter.formatAlternativeDelta(alt.route.totalDurationSeconds, selectedDuration)
            }
            alt.copy(
                isPrimary = isSelected,
                durationDeltaSeconds = delta,
                durationDeltaLabel = label,
                isComparableDuration = isSelected || alt.route.totalDurationSeconds <= maxComparable
            )
        }
    }

    companion object {
        private const val MAX_RECENT_SIGNATURES = 3
    }
}
