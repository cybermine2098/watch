package com.olive.controller.presentation

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.wear.compose.material3.Text
import com.olive.controller.shared.HubMode
import com.olive.controller.shared.WatchState
import java.util.Locale

val HubMode.color: Color
    get() = when (this) {
        HubMode.IDLE -> Color(0xFF00C853)        // green
        HubMode.STREAMING -> Color(0xFF00C853)
        HubMode.CALIBRATING -> Color(0xFF00E5FF) // cyan
        HubMode.AMBIENT -> Color(0xFFCE93D8)     // light purple
    }

val Amber = Color(0xFFFFB300)

// Crown pixels per jog detent. Tune on the real watch.
private const val JOG_STEP_PX = 24f

private fun View.tick() {
    performHapticFeedback(
        if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
        else HapticFeedbackConstants.CLOCK_TICK
    )
}

/**
 * One screen whose content follows the phone's mode. Tap = stream on/off (or Set while calibrating),
 * long-press = cancel calibration, crown = jog while calibrating.
 */
@Composable
fun MainScreen(
    ui: WatchUiState,
    phone: WatchState,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    onCrown: (Int) -> Boolean,
) {
    val view = LocalView.current
    val focus = remember { FocusRequester() }
    val tap by rememberUpdatedState(onTap)
    val long by rememberUpdatedState(onLongPress)
    val crown by rememberUpdatedState(onCrown)
    val accumulator = remember { floatArrayOf(0f) }
    val mode = if (ui.streaming && phone.mode == HubMode.IDLE) HubMode.STREAMING else phone.mode
    val ring by animateColorAsState(mode.color, tween(250), label = "ring")

    // onRotaryScrollEvent only fires on the focused node: re-grab focus on first show and every resume.
    LifecycleResumeEffect(Unit) {
        runCatching { focus.requestFocus() }
        onPauseOrDispose { }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onRotaryScrollEvent { e ->
                accumulator[0] += e.verticalScrollPixels
                val steps = (accumulator[0] / JOG_STEP_PX).toInt()
                if (steps != 0) {
                    accumulator[0] -= steps * JOG_STEP_PX
                    if (crown(steps)) view.tick() else accumulator[0] = 0f
                }
                true
            }
            .focusRequester(focus)
            .focusable()
            .pointerInput(Unit) { detectTapGestures(onTap = { tap() }, onLongPress = { long() }) },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = if (mode == HubMode.IDLE) 4.dp.toPx() else 8.dp.toPx()
            val inset = 8.dp.toPx() / 2f + 2.dp.toPx()
            drawArc(
                color = ring.copy(alpha = if (mode == HubMode.IDLE) 0.35f else 1f),
                startAngle = 0f, sweepAngle = 360f, useCenter = false,
                topLeft = Offset(inset, inset), size = Size(size.width - 2 * inset, size.height - 2 * inset),
                style = Stroke(stroke),
            )
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 30.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
        ) {
            when (mode) {
                HubMode.CALIBRATING -> {
                    Small(phone.calTitle, mode.color)
                    if (phone.calTitle != "Calibrated") {
                        Big(String.format(Locale.US, "%+.0f steps", phone.calValue), mode.color)
                        Small("Crown moves · tap to set", Color.Gray)
                        Small("Hold to cancel", Color.Gray)
                    }
                }

                HubMode.AMBIENT -> {
                    Small("Ambient", mode.color)
                    Big("ON", mode.color)
                    Small("Turn it off on the phone", Color.Gray)
                }

                HubMode.STREAMING -> {
                    val fg = if (ui.sendFailed) Amber else mode.color
                    Big(String.format(Locale.US, "x %+.1f°", ui.x), fg)
                    Big(String.format(Locale.US, "y %+.1f°", ui.y), fg)
                    if (ui.sendFailed) Small("Phone not reachable", Amber)
                }

                HubMode.IDLE -> {
                    Small("Control", mode.color)
                    Big("Tap to stream", mode.color)
                }
            }
            val hr = phone.heartRate.takeIf { it > 0 } ?: ui.localHeartRate
            Small("♥ " + (hr?.let { "$it" } ?: "--") + if (phone.photonConnected) "  ·  Photon ✓" else "  ·  Photon ✗",
                if (phone.photonConnected) Color.LightGray else Amber)
            if (phone.error.isNotEmpty()) Small(phone.error, Amber)
        }
    }
}

/** Shown until the phone hub has answered. */
@Composable
fun PhoneScreen(reachable: Boolean, permissionMissing: Boolean, onTap: () -> Unit) {
    val (title, hint) = when {
        permissionMissing -> "Sensor permission needed" to "Tap to grant"
        reachable -> "Connecting to phone…" to null
        else -> "Phone not reachable" to "Open Olive Hub on your phone"
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) { detectTapGestures(onTap = { onTap() }) },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(24.dp),
        ) {
            Text(title, color = if (permissionMissing) Amber else Color.White, fontSize = 18.sp,
                fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            if (hint != null) Small(hint, Color.LightGray)
        }
    }
}

@Composable
private fun Big(text: String, color: Color) =
    Text(text, color = color, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)

@Composable
private fun Small(text: String, color: Color) =
    Text(text, color = color, fontSize = 13.sp, textAlign = TextAlign.Center)
