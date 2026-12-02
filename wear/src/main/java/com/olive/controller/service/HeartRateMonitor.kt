package com.olive.controller.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.health.services.client.HealthServices
import androidx.health.services.client.MeasureCallback
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DeltaDataType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/**
 * One-shot heart rate reads via Health Services. The sensor is only powered for the few seconds a
 * read takes (register -> first sample -> unregister), and it is never used outside the foreground UI.
 */
class HeartRateMonitor(context: Context) {
    private val appContext = context.applicationContext
    private val client = HealthServices.getClient(appContext).measureClient

    fun hasPermission(): Boolean =
        appContext.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** Returns a bpm reading, or null on timeout / missing permission / no sensor. */
    suspend fun measureOnce(timeoutMs: Long = READ_TIMEOUT_MS): Int? {
        if (!hasPermission()) return null
        val result = CompletableDeferred<Int>()
        val callback = object : MeasureCallback {
            override fun onAvailabilityChanged(
                dataType: DeltaDataType<*, *>,
                availability: Availability
            ) = Unit

            override fun onDataReceived(data: DataPointContainer) {
                val bpm = data.getData(DataType.HEART_RATE_BPM).lastOrNull()?.value ?: return
                if (bpm > 0) result.complete(bpm.roundToInt())
            }
        }
        val registered =
            runCatching { client.registerMeasureCallback(DataType.HEART_RATE_BPM, callback) }
                .onFailure { Log.w(TAG, "register failed: $it") }
                .isSuccess
        if (!registered) return null
        return try {
            withTimeoutOrNull(timeoutMs) { result.await() }
        } finally {
            runCatching { client.unregisterMeasureCallbackAsync(DataType.HEART_RATE_BPM, callback) }
        }
    }

    companion object {
        private const val TAG = "HeartRateMonitor"
        const val READ_TIMEOUT_MS = 25_000L

        /** BODY_SENSORS up to API 35; granular health permission from API 36 (Wear OS 6). */
        val PERMISSION: String =
            if (Build.VERSION.SDK_INT >= 36) "android.permission.health.READ_HEART_RATE"
            else Manifest.permission.BODY_SENSORS
    }
}
