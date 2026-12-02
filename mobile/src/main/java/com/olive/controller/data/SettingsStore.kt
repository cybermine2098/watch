package com.olive.controller.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.olive.controller.hub.TiltSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "hub_settings")

/** Phone-side settings. Motor tunables live on the Photon (Config), not here. */
class SettingsStore(context: Context) {
    private val store = context.applicationContext.dataStore

    val tilt: Flow<TiltSettings> = store.data.map { p ->
        val d = TiltSettings()
        TiltSettings(
            sensitivity = p[SENSITIVITY] ?: d.sensitivity,
            deadzoneDeg = p[DEADZONE] ?: d.deadzoneDeg,
            maxDeg = p[MAX_DEG] ?: d.maxDeg,
            invertX = p[INVERT_X] ?: d.invertX,
            invertY = p[INVERT_Y] ?: d.invertY,
        )
    }

    /** Ambient is a device-side mode the Photon forgets on reboot; the hub re-sends it when this is on. */
    val ambientWanted: Flow<Boolean> = store.data.map { it[AMBIENT] ?: false }
    val autoStart: Flow<Boolean> = store.data.map { it[AUTO_START] ?: false }

    suspend fun setTilt(t: TiltSettings) = store.edit {
        it[SENSITIVITY] = t.sensitivity
        it[DEADZONE] = t.deadzoneDeg
        it[MAX_DEG] = t.maxDeg
        it[INVERT_X] = t.invertX
        it[INVERT_Y] = t.invertY
    }

    suspend fun setAmbientWanted(v: Boolean) = set(AMBIENT, v)
    suspend fun setAutoStart(v: Boolean) = set(AUTO_START, v)

    private suspend fun <T> set(key: Preferences.Key<T>, v: T) = store.edit { it[key] = v }

    private companion object {
        val SENSITIVITY = floatPreferencesKey("sensitivity")
        val DEADZONE = floatPreferencesKey("deadzone")
        val MAX_DEG = floatPreferencesKey("max_deg")
        val INVERT_X = booleanPreferencesKey("invert_x")
        val INVERT_Y = booleanPreferencesKey("invert_y")
        val AMBIENT = booleanPreferencesKey("ambient_wanted")
        val AUTO_START = booleanPreferencesKey("auto_start")
    }
}
