package com.maps.navigator.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import com.maps.navigator.MapsApplication
import com.maps.navigator.R
import com.maps.navigator.location.LocationTrackingMode
import com.maps.navigator.navigation.SessionMode
import com.maps.navigator.util.DistanceFormatter
import com.maps.navigator.util.TimeFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Lightweight Foreground Location Service started strictly during active turn-by-turn
 * navigation so GPS updates continue reliably when the screen locks or another app
 * briefly takes focus.
 *
 * Uses the shared [com.maps.navigator.location.LocationRepository] singleton to avoid
 * duplicate GPS listeners and terminates immediately when navigation ends.
 */
class NavigationLocationService : Service() {

    private var serviceScope: CoroutineScope? = null
    private var stateObserverJob: Job? = null
    private var lastNotificationSignature: String = ""

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_NAVIGATION -> {
                val app = application as? MapsApplication
                app?.container?.let { container ->
                    container.navigationEngine.stopNavigation()
                    container.locationRepository.setTrackingMode(LocationTrackingMode.IDLE)
                    container.voiceGuidanceManager.stopSpeaking()
                }
                stopForegroundCleanly()
                return START_NOT_STICKY
            }

            ACTION_START_NAVIGATION, null -> {
                val app = application as? MapsApplication ?: run {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!app.container.locationManagerProvider.hasAnyLocationPermission()) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                val initialNotification = buildNotification(
                    title = getString(R.string.notification_title_default),
                    body = "Calcolo posizione GPS in corso…"
                )
                val promoted = promoteToForegroundSafely(initialNotification)
                if (!promoted) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                app.container.locationRepository.setTrackingMode(LocationTrackingMode.ACTIVE_NAVIGATION)
                observeNavigationProgress(app)
                return START_NOT_STICKY
            }

            else -> return START_NOT_STICKY
        }
    }

    private fun observeNavigationProgress(app: MapsApplication) {
        if (stateObserverJob?.isActive == true) return
        val container = app.container

        stateObserverJob = serviceScope?.launch {
            container.navigationEngine.state.collectLatest { navState ->
                when (navState.mode) {
                    SessionMode.NAVIGATING -> {
                        val prog = navState.progress
                        val title = if (prog != null) {
                            val dist = DistanceFormatter.format(prog.distanceToNextManeuverMeters)
                            "$dist · ${prog.upcomingInstruction.primaryText}"
                        } else {
                            getString(R.string.notification_title_default)
                        }
                        val body = if (prog != null) {
                            val remDist = DistanceFormatter.format(prog.remainingDistanceMeters)
                            val remTime = TimeFormatter.formatRemainingMinutesCompact(prog.remainingDurationSeconds)
                            val street = prog.upcomingInstruction.streetName
                            if (street.isNotBlank()) "$street · $remTime ($remDist)" else "$remTime · $remDist rimanenti"
                        } else {
                            navState.destination?.title ?: ""
                        }

                        // Throttle notification updates to meaningful text changes
                        val sig = "$title|$body"
                        if (sig != lastNotificationSignature) {
                            lastNotificationSignature = sig
                            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                            nm?.notify(NOTIFICATION_ID, buildNotification(title, body))
                        }
                    }

                    SessionMode.IDLE, SessionMode.ROUTE_PREVIEW, SessionMode.ARRIVED -> {
                        stopForegroundCleanly()
                    }

                    SessionMode.PAUSED -> Unit
                }
            }
        }
    }

    private fun promoteToForegroundSafely(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun stopForegroundCleanly() {
        stateObserverJob?.cancel()
        stateObserverJob = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        stateObserverJob?.cancel()
        serviceScope?.cancel()
        serviceScope = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, body: String): Notification {
        val openAppIntent = (packageManager.getLaunchIntentForPackage(packageName) ?: Intent()).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            100,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, NavigationLocationService::class.java).apply {
            action = ACTION_STOP_NAVIGATION
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_navigation_notification),
            getString(R.string.notification_stop_action),
            stopPendingIntent
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_navigation_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_NAVIGATION)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(contentPendingIntent)
            .addAction(stopAction)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "maps_active_navigation_channel"
        private const val NOTIFICATION_ID = 4201
        const val ACTION_START_NAVIGATION = "com.maps.navigator.action.START_NAVIGATION"
        const val ACTION_STOP_NAVIGATION = "com.maps.navigator.action.STOP_NAVIGATION"

        fun start(context: Context) {
            val intent = Intent(context, NavigationLocationService::class.java).apply {
                action = ACTION_START_NAVIGATION
            }
            runCatching {
                context.startForegroundService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, NavigationLocationService::class.java)
            runCatching {
                context.stopService(intent)
            }
        }
    }
}
