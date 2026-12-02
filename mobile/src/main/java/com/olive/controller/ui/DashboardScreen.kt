package com.olive.controller.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.olive.controller.hub.Hub
import com.olive.controller.hub.HubState
import com.olive.controller.photon.AxisStatus
import com.olive.controller.photon.BlePhase
import com.olive.controller.shared.HubMode
import java.util.Locale

@Composable
fun DashboardScreen(s: HubState) {
    Section("Status") {
        StatusRow(
            "Photon",
            s.photon.connected,
            when (s.photon.phase) {
                BlePhase.READY -> "Connected" + (s.photon.detail?.let { " · $it" } ?: "")
                BlePhase.SCANNING -> s.photon.detail ?: "Searching…"
                BlePhase.CONNECTING -> "Connecting…"
                BlePhase.BLUETOOTH_OFF -> "Bluetooth is off"
                BlePhase.IDLE -> s.photon.detail ?: "Idle"
            },
        )
        StatusRow("Watch", s.watchReachable, if (s.watchReachable) "Reachable" else "Not reachable")
        StatusRow("Mode", s.mode != HubMode.IDLE, modeLabel(s.mode))
        StatusRow("Heart rate", s.heartRate != null, s.heartRate?.let { "$it bpm" } ?: "No reading yet")
    }

    Section("Tilt") {
        val out = s.tiltOut
        Text(
            if (out == null) "Not streaming: tap the watch to start."
            else String.format(Locale.US, "x %+.1f°   y %+.1f°", out.first, out.second),
            style = MaterialTheme.typography.bodyLarge,
        )
        TiltPad(out, s.tilt.maxDeg)
    }

    s.photonStatus?.let { st ->
        Section("Motors") {
            AxisBar("Left / right", st.leftRight)
            AxisBar("Up / down", st.upDown)
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
        Button(
            onClick = Hub::emergencyStop,
            modifier = Modifier
                .weight(1f)
                .height(56.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
        ) { Text("Stop") }
        OutlinedButton(
            onClick = Hub::reset,
            enabled = s.photon.connected && !s.ambient,
            modifier = Modifier
                .weight(1f)
                .height(56.dp),
        ) { Text("Reset to center") }
    }
}

fun modeLabel(m: HubMode) = when (m) {
    HubMode.IDLE -> "Idle"
    HubMode.STREAMING -> "Streaming"
    HubMode.CALIBRATING -> "Calibrating"
    HubMode.AMBIENT -> "Ambient"
}

@Composable
private fun StatusRow(label: String, ok: Boolean, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(if (ok) Color(0xFF2E7D32) else MaterialTheme.colorScheme.outline)
        )
        Text(label, Modifier.width(96.dp), style = MaterialTheme.typography.labelLarge)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Square pad with the mapped tilt as a dot; the edge is ±[maxDeg]. */
@Composable
private fun TiltPad(tilt: Pair<Float, Float>?, maxDeg: Float) {
    val grid = MaterialTheme.colorScheme.outlineVariant
    val dot = MaterialTheme.colorScheme.primary
    Canvas(
        Modifier
            .fillMaxWidth(0.7f)
            .aspectRatio(1f)
    ) {
        drawRect(grid, style = Stroke(2.dp.toPx()))
        drawLine(grid, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height))
        drawLine(grid, Offset(0f, size.height / 2), Offset(size.width, size.height / 2))
        if (tilt != null) {
            val nx = (tilt.first / maxDeg).coerceIn(-1f, 1f)
            val ny = (tilt.second / maxDeg).coerceIn(-1f, 1f)
            // +y (tilt forward/up) is up on screen.
            drawCircle(dot, 10.dp.toPx(), Offset(size.width / 2 * (1 + nx), size.height / 2 * (1 - ny)))
        }
    }
}

/** Calibrated range as a track; target as a tick, position as a dot. */
@Composable
private fun AxisBar(label: String, a: AxisStatus) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    val tgt = MaterialTheme.colorScheme.tertiary
    val pos = MaterialTheme.colorScheme.primary
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("$label   pos ${a.pos} · target ${a.target} · range [${a.min}, ${a.max}]",
            style = MaterialTheme.typography.bodySmall)
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(20.dp)
        ) {
            val span = (a.max - a.min).coerceAtLeast(1).toFloat()
            fun xOf(v: Long) = ((v - a.min) / span).coerceIn(0f, 1f) * size.width
            val mid = size.height / 2
            drawRoundRect(track, Offset(0f, mid - 3.dp.toPx()), Size(size.width, 6.dp.toPx()))
            drawLine(tgt, Offset(xOf(a.target), 0f), Offset(xOf(a.target), size.height), 3.dp.toPx())
            drawCircle(pos, 6.dp.toPx(), Offset(xOf(a.pos), mid))
            drawLine(track, Offset(xOf(0), mid - 8.dp.toPx()), Offset(xOf(0), mid + 8.dp.toPx()), 1.dp.toPx())
        }
    }
}
