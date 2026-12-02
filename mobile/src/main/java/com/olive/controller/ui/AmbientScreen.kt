package com.olive.controller.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.olive.controller.hub.HrSample
import com.olive.controller.hub.Hub
import com.olive.controller.hub.HubState
import com.olive.controller.photon.ConfigKey
import com.olive.controller.shared.HubMode

@Composable
fun AmbientScreen(s: HubState) {
    Section("Ambient mode") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (s.ambient) "On: motors sweep at a speed set by your heart rate" else "Off",
                Modifier.weight(1f),
            )
            Switch(
                checked = s.ambient,
                onCheckedChange = Hub::setAmbient,
                enabled = s.ambient || s.mode == HubMode.IDLE,
            )
        }
        if (!s.photon.connected) {
            Text("Photon offline: the setting is applied when it reconnects.", style = MaterialTheme.typography.bodySmall)
        }
    }

    Section("Heart rate") {
        Text(s.heartRate?.let { "$it bpm" } ?: "--", style = MaterialTheme.typography.displaySmall)
        if (s.heartRateAtMs > 0) {
            val mins = ((System.currentTimeMillis() - s.heartRateAtMs) / 60_000).coerceAtLeast(0)
            Text(if (mins == 0L) "Just now" else "$mins min ago", style = MaterialTheme.typography.bodySmall)
        }
        HrChart(s.hrHistory)
        Text("Last 30 minutes. Not stored.", style = MaterialTheme.typography.bodySmall)
    }

    Section("Sweep") {
        ConfigSlider(s, ConfigKey.AMB_RAD_PER_BPM)
        ConfigSlider(s, ConfigKey.MAX_SPEED_AMB)
        ConfigSlider(s, ConfigKey.ACCEL_AMB)
    }
}

@Composable
private fun HrChart(samples: List<HrSample>) {
    val line = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(140.dp)
    ) {
        drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height))
        if (samples.size < 2) return@Canvas
        val end = System.currentTimeMillis()
        val start = end - 30 * 60_000L
        val lo = (samples.minOf { it.bpm } - 5).toFloat()
        val hi = (samples.maxOf { it.bpm } + 5).toFloat()
        val path = Path()
        samples.forEachIndexed { i, smp ->
            val x = ((smp.timeMs - start).toFloat() / (end - start)).coerceIn(0f, 1f) * size.width
            val y = size.height * (1 - (smp.bpm - lo) / (hi - lo))
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, line, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
    }
}
