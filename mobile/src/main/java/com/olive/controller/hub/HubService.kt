package com.olive.controller.hub

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import com.olive.controller.R
import com.olive.controller.photon.PhotonLink
import com.olive.controller.shared.HubMode
import com.olive.controller.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps the hub process alive with the phone screen off (Photon link, ambient HR relay,
 * watch messages). The logic itself lives in [Hub]; this only owns the notification.
 */
class HubService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Hub.ensureStarted(this)
        ensureChannel(this)
        startForeground(NOTIFICATION_ID, build(Hub.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        scope.launch {
            Hub.state.map { Triple(it.photon.connected, it.mode, it.heartRate) }.distinctUntilChanged().collect {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(Hub.state.value))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_QUIT) {
            Hub.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun build(s: HubState): Notification {
        val photon = if (s.photon.connected) "Photon connected" else "Photon: ${s.photon.phase.name.lowercase()}"
        val mode = when (s.mode) {
            HubMode.IDLE -> "Idle"
            HubMode.STREAMING -> "Streaming tilt"
            HubMode.CALIBRATING -> "Calibrating"
            HubMode.AMBIENT -> "Ambient"
        }
        val hr = s.heartRate?.let { " · ♥ $it" } ?: ""
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val quit = PendingIntent.getService(
            this, 1, Intent(this, HubService::class.java).setAction(ACTION_QUIT), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_hub)
            .setContentTitle("$mode$hr")
            .setContentText(photon)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Quit", quit).build())
            .build()
    }

    companion object {
        private const val TAG = "HubService"
        private const val CHANNEL_ID = "hub"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_QUIT = "com.olive.controller.QUIT"

        /** Starts the service; returns false when Android refuses a background start (the hub still runs while the process lives). */
        fun start(context: Context): Boolean {
            // connectedDevice services need BLUETOOTH_CONNECT granted before startForeground (Android 14+).
            if (!PhotonLink.hasPermissions(context)) return false
            return try {
                context.startForegroundService(Intent(context, HubService::class.java))
                true
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "background start refused: $e")
                false
            } catch (e: SecurityException) {
                Log.w(TAG, "start refused: $e")
                false
            }
        }

        private fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Hub status", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }
}
