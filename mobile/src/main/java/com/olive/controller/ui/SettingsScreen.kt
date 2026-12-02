package com.olive.controller.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.olive.controller.hub.Hub
import com.olive.controller.hub.HubState
import com.olive.controller.photon.ConfigKey
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SettingsScreen(s: HubState) {
    val t = s.tilt
    Section("Tilt (phone side)") {
        LabeledSlider("Sensitivity", t.sensitivity, 0.25f..4f, "%.2f×") { Hub.setTilt(t.copy(sensitivity = it)) }
        LabeledSlider("Deadzone", t.deadzoneDeg, 0f..10f, "%.1f°") { Hub.setTilt(t.copy(deadzoneDeg = it)) }
        LabeledSlider("Max tilt", t.maxDeg, 5f..90f, "%.0f°") { Hub.setTilt(t.copy(maxDeg = it)) }
        SwitchRow("Invert left / right", t.invertX) { Hub.setTilt(t.copy(invertX = it)) }
        SwitchRow("Invert up / down", t.invertY) { Hub.setTilt(t.copy(invertY = it)) }
    }

    Section("Motors (stored on the Photon)") {
        if (!s.photon.connected) {
            Text("Connect the Photon to read and change these.", color = MaterialTheme.colorScheme.error)
        }
        ConfigKey.entries.filter { it != ConfigKey.AMB_RAD_PER_BPM && it != ConfigKey.MAX_SPEED_AMB && it != ConfigKey.ACCEL_AMB }
            .forEach { ConfigSlider(s, it) }
        Text("Changes apply immediately but are lost on restart until you save.", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = Hub::saveConfig, enabled = s.photon.connected) { Text("Save to Photon") }
            OutlinedButton(onClick = Hub::reloadConfig, enabled = s.photon.connected) { Text("Reload") }
        }
        if (s.configSavedAtMs > 0) {
            Text(
                "Saved at " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(s.configSavedAtMs)),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }

    Section("Connection") {
        SwitchRow("Start hub on boot", s.autoStart, Hub::setAutoStart)
        OutlinedButton(onClick = Hub::forgetPhoton) { Text("Forget saved Photon") }
    }
}

/**
 * Slider for one firmware config key. Shows the Photon's reported value; sends on release, and the Photon echoes
 * the whole config back, so the slider snaps to what actually stuck.
 */
@Composable
fun ConfigSlider(s: HubState, key: ConfigKey) {
    val device = s.photonConfig[key.key]
    val fmt = if (key.max <= 1f) "%.4f" else "%.0f"
    if (device == null) {
        Text("${key.label}: ${if (s.photon.connected) "reading…" else "--"}", style = MaterialTheme.typography.bodyMedium)
        return
    }
    LabeledSlider(key.label, device, key.min..key.max, fmt) { Hub.setConfig(key, it) }
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    format: String,
    onCommit: (Float) -> Unit,
) {
    // Local while dragging; committed on release so we don't spam DataStore / BLE.
    var local by remember(value) { mutableFloatStateOf(value.coerceIn(range)) }
    Column {
        Text("$label: ${String.format(Locale.US, format, local)}", style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = local,
            onValueChange = { local = it },
            onValueChangeFinished = { onCommit(local) },
            valueRange = range,
        )
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
