package com.maps.navigator.navigation

import com.maps.navigator.core.AppConfig
import com.maps.navigator.location.LocationData
import com.maps.navigator.routing.RouteAlternative
import com.maps.navigator.search.SearchResult
import com.maps.navigator.util.GeoPoint
import com.maps.navigator.util.TimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure Kotlin Turn-by-Turn Navigation Engine.
 *
 * Independent of Jetpack Compose, Android Views, and HTTP clients:
 * - Manages route preview selection without issuing new network calls.
 * - Tracks monotonic progress along the selected route.
 * - Evaluates mathematical off-route deviation and emits [EngineEvent.RerouteRequested]
 *   with a monotonic sequence token so stale responses never overwrite newer routes.
 */
class NavigationEngine(
    private val configProvider: () -> AppConfig = { AppConfig() }
) {
    sealed class EngineEvent {
        data object None : EngineEvent()
        data class RerouteRequested(
            val sequenceId: Long,
            val origin: GeoPoint,
            val destination: SearchResult
        ) : EngineEvent()
        data class Arrived(val destination: SearchResult) : EngineEvent()
    }

    private val _state = MutableStateFlow(NavigationState())
    val state: StateFlow<NavigationState> = _state.asStateFlow()

    private val deviationDetector = RouteDeviationDetector(configProvider)
    private var progressTracker: RouteProgressTracker? = null
    private var rerouteSequenceGenerator: Long = 0L
    private var activeRerouteSequenceId: Long = 0L

    @Synchronized
    fun setRoutePreview(
        destination: SearchResult,
        alternatives: List<RouteAlternative>,
        initialOrigin: GeoPoint? = null
    ) {
        if (alternatives.isEmpty()) return
        rerouteSequenceGenerator++
        activeRerouteSequenceId = 0L
        deviationDetector.fullReset()

        val decorated = recalculateRelativeLabels(alternatives, selectedIndex = 0)
        val primaryRoute = decorated.first().route
        val tracker = RouteProgressTracker(primaryRoute, configProvider())
        val initialSnap = if (initialOrigin != null && initialOrigin.isValid) {
            tracker.update(initialOrigin)
        } else {
            tracker.initialSnapshot()
        }
        progressTracker = tracker

        _state.value = NavigationState(
            mode = SessionMode.ROUTE_PREVIEW,
            destination = destination,
            routes = decorated,
            selectedRouteIndex = 0,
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

        val updatedAlternatives = recalculateRelativeLabels(current.routes, selectedIndex = index)
        val chosenRoute = updatedAlternatives[index].route
        val tracker = RouteProgressTracker(chosenRoute, configProvider())
        val snap = if (currentLocation != null) {
            tracker.update(
                point = currentLocation.point,
                bearingDegrees = currentLocation.bearingDegrees.takeIf { currentLocation.hasReliableBearing }
            )
        } else {
            tracker.initialSnapshot()
        }
        progressTracker = tracker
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
        val tracker = RouteProgressTracker(activeRoute, configProvider())
        val snap = if (currentLocation != null) {
            tracker.update(
                point = currentLocation.point,
                bearingDegrees = currentLocation.bearingDegrees.takeIf { currentLocation.hasReliableBearing }
            )
        } else {
            tracker.initialSnapshot()
        }
        progressTracker = tracker
        deviationDetector.fullReset()

        // During active navigation, retain only the active route or alternatives if in preview;
        // keeping alternatives selectable until first progress or keeping memory lean:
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
        activeRerouteSequenceId = 0L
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

        val snapshot = tracker.update(
            point = location.point,
            bearingDegrees = location.bearingDegrees.takeIf { location.hasReliableBearing }
        )

        if (snapshot.hasArrived) {
            _state.value = current.copy(
                mode = SessionMode.ARRIVED,
                progress = snapshot,
                isRerouting = false,
                rerouteErrorMessage = null
            )
            return EngineEvent.Arrived(destination)
        }

        // Evaluate mathematical point-to-segment deviation
        val decision = deviationDetector.evaluate(
            distanceFromRouteMeters = snapshot.distanceFromRouteMeters,
            accuracyMeters = location.accuracyMeters,
            timestampMillis = location.elapsedRealtimeMillis
        )

        return when (decision) {
            is DeviationDecision.TriggerReroute -> {
                if (!current.isRerouting) {
                    val seqId = ++rerouteSequenceGenerator
                    activeRerouteSequenceId = seqId
                    _state.value = current.copy(
                        progress = snapshot,
                        isRerouting = true,
                        rerouteErrorMessage = null
                    )
                    EngineEvent.RerouteRequested(
                        sequenceId = seqId,
                        origin = location.point,
                        destination = destination
                    )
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

            else -> {
                _state.value = current.copy(progress = snapshot)
                EngineEvent.None
            }
        }
    }

    /**
     * Applies a newly calculated route from automatic rerouting ONLY if [sequenceId]
     * matches the latest pending request, preventing obsolete network responses from
     * overwriting newer navigation state.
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
        if (current.mode != SessionMode.NAVIGATING || newAlternatives.isEmpty()) {
            return false
        }

        activeRerouteSequenceId = 0L
        val decorated = recalculateRelativeLabels(newAlternatives, selectedIndex = 0)
        val newPrimary = decorated.first().route
        val tracker = RouteProgressTracker(newPrimary, configProvider())
        val snap = if (latestLocation != null) {
            tracker.update(
                point = latestLocation.point,
                bearingDegrees = latestLocation.bearingDegrees.takeIf { latestLocation.hasReliableBearing }
            )
        } else {
            tracker.initialSnapshot()
        }
        progressTracker = tracker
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
        activeRerouteSequenceId = 0L
        val current = _state.value
        if (current.mode == SessionMode.NAVIGATING) {
            _state.value = current.copy(
                isRerouting = false,
                rerouteErrorMessage = userMessage
            )
        }
    }

    private fun recalculateRelativeLabels(
        alternatives: List<RouteAlternative>,
        selectedIndex: Int
    ): List<RouteAlternative> {
        val selectedDuration = alternatives[selectedIndex].route.totalDurationSeconds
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
                durationDeltaLabel = label
            )
        }
    }
}
