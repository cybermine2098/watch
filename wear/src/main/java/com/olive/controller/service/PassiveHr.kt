package com.olive.controller.service

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.health.services.client.HealthServices
import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.PassiveListenerConfig
import com.olive.controller.shared.HrPacket
import com.olive.controller.shared.HubPaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * Background heart rate via Health Services passive monitoring: the system batches readings and wakes
 * [PassiveHrService] now and then, which forwards them to the phone. Keeps ambient fed while the app is closed,
 * for a fraction of the battery an active sensor session would cost.
 */
object PassiveHr {
    private const val TAG = "PassiveHr"

    /** Background health permission: granular from API 36, BODY_SENSORS_BACKGROUND before. */
    val BACKGROUND_PERMISSION: String =
        if (Build.VERSION.SDK_INT >= 36) "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
        else "android.permission.BODY_SENSORS_BACKGROUND"

    fun canRun(context: Context): Boolean =
        context.checkSelfPermission(HeartRateMonitor.PERMISSION) == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(BACKGROUND_PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** Idempotent: re-registering replaces the previous registration. */
    fun register(context: Context) {
        if (!canRun(context)) return
        val config = PassiveListenerConfig.builder().setDataTypes(setOf(DataType.HEART_RATE_BPM)).build()
        runCatching {
            HealthServices.getClient(context).passiveMonitoringClient
                .setPassiveListenerServiceAsync(PassiveHrService::class.java, config)
        }.onFailure { Log.w(TAG, "register failed: $it") }
    }
}

class PassiveHrService : PassiveListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onNewDataPointsReceived(dataPoints: DataPointContainer) {
        val latest = dataPoints.getData(DataType.HEART_RATE_BPM).maxByOrNull { it.timeDurationFromBoot } ?: return
        val bpm = latest.value.toInt()
        if (bpm <= 0) return
        val boot = Instant.ofEpochMilli(System.currentTimeMillis() - SystemClock.elapsedRealtime())
        val ts = latest.getTimeInstant(boot).toEpochMilli()
        scope.launch { HubLink.sendResolving(applicationContext, HubPaths.HR, HrPacket(bpm, ts).encode()) }
    }
}
