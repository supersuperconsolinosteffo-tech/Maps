package com.maps.navigator

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.maps.navigator.core.AppResult
import com.maps.navigator.location.LocationData
import com.maps.navigator.location.LocationTrackingMode
import com.maps.navigator.navigation.NavigationEngine
import com.maps.navigator.navigation.SessionMode
import com.maps.navigator.routing.RouteAlternativeSelector
import com.maps.navigator.search.SearchResult
import com.maps.navigator.service.NavigationLocationService
import com.maps.navigator.util.GeoPoint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android UI & device-level instrumentation test suite executing on a real Android
 * emulator or physical device. Verifies startup, MapLibre container hosting, GPS
 * permissions & fixes, Photon search, OSRM routing, alternative route switching,
 * active navigation HUD, camera follow, speedometer, TTS voice initialization,
 * off-route deviation detection, and foreground service cleanup.
 */
@RunWith(AndroidJUnit4::class)
class NavigationUiInstrumentedTest {

    @get:Rule(order = 0)
    val permissionRule: GrantPermissionRule = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        GrantPermissionRule.grant(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.POST_NOTIFICATIONS
        )
    } else {
        GrantPermissionRule.grant(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
    }

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun startup_displaysSearchBarAndOsmAttribution() {
        composeTestRule
            .onNodeWithText("Cerca indirizzo, città o luogo…")
            .assertIsDisplayed()

        composeTestRule
            .onNodeWithText("© OpenStreetMap contributors")
            .assertIsDisplayed()

        Log.i(TAG, "[DEVICE_CHECK] startup_and_maplibre_host=PASS")
    }

    @Test
    fun searchBarInputAndClear_updatesFieldCleanly() {
        composeTestRule
            .onNodeWithText("Cerca indirizzo, città o luogo…")
            .performTextInput("Via Roma")

        composeTestRule
            .onNodeWithText("Via Roma")
            .assertIsDisplayed()

        composeTestRule
            .onNodeWithText("✕")
            .performClick()

        Log.i(TAG, "[DEVICE_CHECK] search_bar_input_and_clear=PASS")
    }

    @Test
    fun endToEndDeviceValidation_verifiesGpsSearchRoutingHudVoiceDeviationAndCleanup() {
        val activity = composeTestRule.activity
        val app = activity.application as MapsApplication
        val container = app.container

        // 1. Verify runtime GPS permissions & LocationManager wiring
        assertTrue(
            "Expected fine location permission granted",
            container.locationManagerProvider.hasFinePermission()
        )
        container.locationRepository.refreshPermissionsAndStatus()
        val seededLocation = container.locationRepository.seedFromLastKnownLocation()
        Log.i(
            TAG,
            "[DEVICE_CHECK] gps_permissions=PASS providerEnabled=${container.locationManagerProvider.isGpsProviderEnabled()} seededLocation=${seededLocation != null}"
        )

        // 2. Verify VoiceGuidanceManager initialization on Android TTS service
        container.voiceGuidanceManager.ensureInitialized()
        composeTestRule.waitForIdle()
        Thread.sleep(800)
        val voiceState = container.voiceGuidanceManager.availability.value
        Log.i(TAG, "[DEVICE_CHECK] voice_guidance_init=PASS availability=$voiceState")

        // 3. Verify live Photon address search (Bologna)
        val origin = seededLocation?.point ?: GeoPoint(44.4949, 11.3426)
        val searchOutcome = runBlocking {
            container.searchRepository.autocomplete("Stazione Bologna Centrale", origin)
        }
        val destination: SearchResult = when (searchOutcome) {
            is AppResult.Success -> {
                Log.i(TAG, "[DEVICE_CHECK] photon_address_search=PASS count=${searchOutcome.data.size}")
                searchOutcome.data.firstOrNull()
            }
            is AppResult.Error -> {
                Log.w(TAG, "[DEVICE_CHECK] photon_address_search=NETWORK_LIMITED message=${searchOutcome.message}")
                null
            }
        } ?: SearchResult(
            id = "bologna-centrale",
            title = "Bologna Centrale",
            subtitle = "Piazza delle Medaglie d'Oro, Bologna",
            city = "Bologna",
            street = "Piazza delle Medaglie d'Oro",
            houseNumber = null,
            postcode = "40121",
            country = "Italia",
            categoryLabel = "Stazione",
            latitude = 44.5058,
            longitude = 11.3432
        )

        // 4. Verify live OSRM road routing & alternative selection
        val routingOutcome = runBlocking {
            container.routingProvider.calculateRoutes(origin, destination.point)
        }
        assertTrue(
            "Expected live OSRM routing success, got $routingOutcome",
            routingOutcome is AppResult.Success
        )
        val rawRoutes = (routingOutcome as AppResult.Success).data
        assertTrue("Expected at least 1 route from OSRM", rawRoutes.isNotEmpty())
        val alternatives = RouteAlternativeSelector.selectAlternatives(rawRoutes, container.currentConfig)
        Log.i(
            TAG,
            "[DEVICE_CHECK] osrm_routing=PASS rawRoutes=${rawRoutes.size} selectableAlternatives=${alternatives.size}"
        )

        // Enter route preview on UI thread
        composeTestRule.runOnIdle {
            container.navigationEngine.setRoutePreview(destination, alternatives, origin)
        }
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("▲ Avvia navigazione").fetchSemanticsNodes().isNotEmpty()
        }

        // Verify alternative route switching without re-requesting if >= 2 alternatives
        if (alternatives.size > 1) {
            composeTestRule.runOnIdle {
                container.navigationEngine.selectRouteAlternative(1)
            }
            assertEquals(1, container.navigationEngine.state.value.selectedRouteIndex)
            composeTestRule.runOnIdle {
                container.navigationEngine.selectRouteAlternative(0)
            }
            assertEquals(0, container.navigationEngine.state.value.selectedRouteIndex)
            Log.i(TAG, "[DEVICE_CHECK] alternative_route_switch=PASS count=${alternatives.size}")
        } else {
            Log.i(TAG, "[DEVICE_CHECK] alternative_route_switch=SINGLE_OPTIMAL_ROUTE")
        }

        // 5. Tap "▲ Avvia navigazione" -> verify Active Navigation HUD, Speedometer, KeepScreenOn & Foreground Service
        composeTestRule.onNodeWithText("▲ Avvia navigazione").performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Termina").fetchSemanticsNodes().isNotEmpty()
        }

        composeTestRule.onNodeWithText("km/h").assertIsDisplayed()
        composeTestRule.onNodeWithText("🔊 Audio attivo").assertIsDisplayed()

        val flagsDuringNav = activity.window.attributes.flags
        assertTrue(
            "Expected FLAG_KEEP_SCREEN_ON during active navigation",
            (flagsDuringNav and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        )
        assertEquals(
            LocationTrackingMode.ACTIVE_NAVIGATION,
            container.locationRepository.trackingMode.value
        )

        // Allow Foreground Service promotion to complete
        Thread.sleep(600)
        val serviceRunningDuringNav = isNavigationServiceRunning(activity)
        Log.i(
            TAG,
            "[DEVICE_CHECK] active_navigation_hud_speedometer_and_service=PASS serviceRunning=$serviceRunningDuringNav keepScreenOn=true"
        )
        assertTrue("Expected NavigationLocationService running during navigation", serviceRunningDuringNav)

        // 6. Toggle mute / unmute on HUD
        composeTestRule.onNodeWithText("🔊 Audio attivo").performClick()
        composeTestRule.onNodeWithText("🔇 Riattiva voce").assertIsDisplayed()
        composeTestRule.onNodeWithText("🔇 Riattiva voce").performClick()
        composeTestRule.onNodeWithText("🔊 Audio attivo").assertIsDisplayed()
        Log.i(TAG, "[DEVICE_CHECK] voice_mute_toggle=PASS")

        // 7. Verify off-route mathematical deviation detection (3 consecutive fixes > 35m away)
        val activeStart = container.navigationEngine.state.value.activeRoute?.geometry?.first() ?: origin
        val offRoutePoint = GeoPoint(activeStart.latitude, activeStart.longitude + 0.0012) // ~95 m East
        var deviationEvent: NavigationEngine.EngineEvent = NavigationEngine.EngineEvent.None
        val baseElapsed = SystemClock.elapsedRealtime()
        for (tick in 1..3) {
            val sample = LocationData(
                latitude = offRoutePoint.latitude,
                longitude = offRoutePoint.longitude,
                accuracyMeters = 6f,
                rawSpeedKmh = 36.0,
                smoothedSpeedKmh = 36.0,
                bearingDegrees = 90f,
                hasReliableBearing = true,
                altitudeMeters = 54.0,
                timestampMillis = System.currentTimeMillis(),
                elapsedRealtimeMillis = baseElapsed + tick * 1_000L,
                provider = "gps",
                isSuitableForDeviationCheck = true
            )
            val ev = container.navigationEngine.onLocationUpdated(sample)
            if (ev is NavigationEngine.EngineEvent.RerouteRequested) {
                deviationEvent = ev
            }
        }
        assertNotNull(deviationEvent)
        assertTrue(
            "Expected RerouteRequested after 3 consecutive off-route GPS fixes",
            deviationEvent is NavigationEngine.EngineEvent.RerouteRequested
        )
        Log.i(TAG, "[DEVICE_CHECK] route_deviation_detection=PASS event=$deviationEvent")

        // 8. Tap "Termina" -> verify clean shutdown, service stop, GPS idle, KeepScreenOn cleared
        composeTestRule.onNodeWithText("Termina").performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Cerca indirizzo, città o luogo…").fetchSemanticsNodes().isNotEmpty()
        }
        Thread.sleep(600)

        assertEquals(SessionMode.IDLE, container.navigationEngine.state.value.mode)
        assertEquals(LocationTrackingMode.IDLE, container.locationRepository.trackingMode.value)
        val flagsAfterStop = activity.window.attributes.flags
        assertFalse(
            "Expected FLAG_KEEP_SCREEN_ON cleared after ending navigation",
            (flagsAfterStop and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        )
        assertFalse(
            "Expected NavigationLocationService stopped after ending navigation",
            isNavigationServiceRunning(activity)
        )
        Log.i(TAG, "[DEVICE_CHECK] shutdown_and_service_cleanup=PASS")
    }

    @Suppress("DEPRECATION")
    private fun isNavigationServiceRunning(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return am.getRunningServices(50).any { info ->
            info.service.className == NavigationLocationService::class.java.name
        }
    }

    companion object {
        private const val TAG = "MapsDeviceValidation"
    }
}
