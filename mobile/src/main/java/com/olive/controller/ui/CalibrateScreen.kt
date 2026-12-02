package com.olive.controller.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.olive.controller.hub.CalStep
import com.olive.controller.hub.Hub
import com.olive.controller.hub.HubState
import com.olive.controller.shared.HubMode
import java.util.Locale

@Composable
fun CalibrateScreen(s: HubState) {
    when {
        s.calStep == CalStep.IDLE -> Section("Calibrate") {
            Text(
                "Six steps: for each axis, set the center, then jog to the negative edge and the positive edge. " +
                        "Turn the watch crown to move the motor; tap the watch or press Set to confirm a step. " +
                        "Long-press the watch or press Cancel to abort."
            )
            val blocker = when {
                !s.photon.connected -> "Photon not connected."
                s.mode == HubMode.AMBIENT -> "Ambient is on: the Photon ignores calibration. Turn it off first."
                s.mode == HubMode.STREAMING -> "Stop streaming on the watch first."
                else -> null
            }
            if (blocker != null) Text(blocker, color = MaterialTheme.colorScheme.error)
            Button(onClick = Hub::startCalibration, enabled = blocker == null) { Text("Start calibration") }
        }

        s.calStep.isJog -> Section(s.calStep.title) {
            LinearProgressIndicator(
                progress = { (s.calStep.ordinal - 1) / 6f },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                String.format(Locale.US, "%+.0f steps", s.calValue),
                style = MaterialTheme.typography.displaySmall,
            )
            Text(
                if (s.watchReachable) "Turn the watch crown to move. Tap the watch or press Set."
                else "Watch not reachable: nudge with the buttons below.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { Hub.calJog(-5) }) { Text("−25") }
                FilledTonalButton(onClick = { Hub.calJog(-1) }) { Text("−5") }
                FilledTonalButton(onClick = { Hub.calJog(1) }) { Text("+5") }
                FilledTonalButton(onClick = { Hub.calJog(5) }) { Text("+25") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = Hub::calSet) { Text("Set") }
                OutlinedButton(onClick = Hub::calCancel) { Text("Cancel") }
            }
        }

        else -> Section("Calibrated") {
            Text("All six points recorded. Returning to center.")
        }
    }

    s.photonStatus?.let { st ->
        Section("Current limits") {
            Text("Left / right: [${st.leftRight.min}, ${st.leftRight.max}] steps")
            Text("Up / down: [${st.upDown.min}, ${st.upDown.max}] steps")
            Text(
                "Limits are lost when the Photon restarts (it can't know where the motors are), so calibrate after power-up.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
