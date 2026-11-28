package com.maps.navigator

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.maps.navigator.navigation.SessionMode
import com.maps.navigator.ui.NavigationScreenHost
import com.maps.navigator.ui.NavigationViewModel
import com.maps.navigator.ui.theme.MapsNavigatorTheme
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.MapView

/**
 * Single-Activity entry point hosting the Jetpack Compose navigation UI and managing
 * the persistent [MapView] lifecycle (`onCreate`, `onStart`, `onResume`, `onPause`,
 * `onStop`, `onDestroy`, `onLowMemory`, `onSaveInstanceState`), runtime permissions,
 * and `FLAG_KEEP_SCREEN_ON` synchronization.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: NavigationViewModel by viewModels {
        val app = application as MapsApplication
        NavigationViewModel.factory(app.container, this)
    }

    private lateinit var persistentMapView: MapView
    private var hasRequestedLocationOnce by mutableStateOf(false)
    private var isPermanentlyDeniedLocation by mutableStateOf(false)
    private var startNavigationAfterPermission = false

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasRequestedLocationOnce = true
        val fineGranted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarseGranted = results[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
            hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)

        isPermanentlyDeniedLocation = !fineGranted && !coarseGranted &&
            !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION) &&
            !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION)

        viewModel.onPermissionsUpdated()

        if (startNavigationAfterPermission && (fineGranted || coarseGranted)) {
            startNavigationAfterPermission = false
            requestNotificationPermissionIfNeededThenStart()
        } else {
            startNavigationAfterPermission = false
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Proceed with navigation even if optional notification permission is declined
        viewModel.onStartNavigation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)
        enableEdgeToEdge()

        persistentMapView = MapView(this)
        persistentMapView.onCreate(savedInstanceState)

        // Request location permission politely on initial startup if not yet granted
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) &&
            !hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION) &&
            savedInstanceState == null
        ) {
            requestLocationPermissions(startNavOnGrant = false)
        } else {
            viewModel.onPermissionsUpdated()
        }

        setContent {
            MapsNavigatorTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()

                // Keep screen awake ONLY while active turn-by-turn navigation is running
                val keepAwake = uiState.navigation.mode == SessionMode.NAVIGATING
                LaunchedEffect(keepAwake) {
                    if (keepAwake) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                NavigationScreenHost(
                    persistentMapView = persistentMapView,
                    viewModel = viewModel,
                    uiState = uiState,
                    isPermanentlyDeniedLocation = isPermanentlyDeniedLocation,
                    onRequestLocationPermissions = { requestLocationPermissions(startNavOnGrant = false) },
                    onStartNavigationRequested = { handleStartNavigationRequested() },
                    onOpenAppSettings = { openApplicationDetailsSettings() },
                    onOpenLocationSettings = { openSystemLocationSettings() }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        persistentMapView.onStart()
    }

    override fun onResume() {
        super.onResume()
        persistentMapView.onResume()
        viewModel.onPermissionsUpdated()
        if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
            isPermanentlyDeniedLocation = false
        }
    }

    override fun onPause() {
        persistentMapView.onPause()
        super.onPause()
    }

    override fun onStop() {
        persistentMapView.onStop()
        viewModel.onAppBackgroundedWithoutService()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::persistentMapView.isInitialized) {
            persistentMapView.onSaveInstanceState(outState)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (::persistentMapView.isInitialized) {
            persistentMapView.onLowMemory()
        }
    }

    override fun onDestroy() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        viewModel.mapController.detach()
        if (::persistentMapView.isInitialized) {
            persistentMapView.onDestroy()
        }
        super.onDestroy()
    }

    private fun handleStartNavigationRequested() {
        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) &&
            !hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        ) {
            requestLocationPermissions(startNavOnGrant = true)
            return
        }
        requestNotificationPermissionIfNeededThenStart()
    }

    private fun requestNotificationPermissionIfNeededThenStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.onStartNavigation()
        }
    }

    private fun requestLocationPermissions(startNavOnGrant: Boolean) {
        startNavigationAfterPermission = startNavOnGrant
        locationPermissionLauncher.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        )
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun openApplicationDetailsSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
        }
        runCatching { startActivity(intent) }
    }

    private fun openSystemLocationSettings() {
        val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        runCatching { startActivity(intent) }
    }
}
