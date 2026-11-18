package com.olive.controller.presentation

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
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
import java.util.Locale
import kotlin.math.abs

val Tab.color: Color
    get() = when (this) {
        Tab.CALIBRATION -> Color(0xFF00E5FF) // cyan
        Tab.AMBIENT -> Color(0xFFCE93D8)     // light purple
        Tab.CONTROL -> Color(0xFF00C853)     // green
        Tab.RESET -> Color(0xFFFF5252)       // red
    }

private val Amber = Color(0xFFFFB300)
private const val FAILURES_BEFORE_WARNING = 3

// Crown pixels needed per action. Tune on the real watch.
private const val TAB_SWITCH_PX = 48f
private const val JOG_STEP_PX = 24f

// Ring geometry: one equal slot per tab, each pill leaves a gap so they read as separate pills.
private val SLOT_DEG = 360f / Tab.entries.size
private const val PILL_GAP_DEG = 24f

private enum class Haptic { TAB_SWITCH, TICK }

private fun View.haptic(kind: Haptic) {
    val c = when {
        Build.VERSION.SDK_INT >= 34 -> when (kind) {
            Haptic.TAB_SWITCH -> HapticFeedbackConstants.SEGMENT_TICK
            Haptic.TICK -> HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
        }

        else -> HapticFeedbackConstants.CLOCK_TICK
    }
    performHapticFeedback(c)
}

/**
 * The main screen: a coloured pill ring around the edge shows the current tab; the digital crown
 * rotates through the tabs (wrapping), except while a calibration owns the crown.
 */
@Composable
fun MainScreen(
    ui: AppUiState,
    onSwitchTab: (Int) -> Boolean,
    onJog: (Int) -> Unit,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    onFinishCalibration: () -> Unit,
    onClearReset: () -> Unit,
) {
    val view = LocalView.current
    val focus = remember { FocusRequester() }
    val latest = rememberUpdatedState(ui)
    val tapLatest = rememberUpdatedState(onTap)
    val longLatest = rememberUpdatedState(onLongPress)
    val accumulator = remember { floatArrayOf(0f) }

    // onRotaryScrollEvent only fires on the focused node: re-grab focus on first show and every resume.
    LifecycleResumeEffect(Unit) {
        runCatching { focus.requestFocus() }
        onPauseOrDispose { }
    }

    // Start a fresh crown accumulation whenever the crown's job changes.
    LaunchedEffect(ui.calStep) { accumulator[0] = 0f }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onRotaryScrollEvent { e ->
                val s = latest.value
                accumulator[0] += e.verticalScrollPixels
                when {
                    s.calibrating -> {
                        val steps = (accumulator[0] / JOG_STEP_PX).toInt()
                        if (steps != 0) {
                            accumulator[0] -= steps * JOG_STEP_PX
                            onJog(steps)
                            view.haptic(Haptic.TICK)
                        }
                    }

                    s.calStep == CalStep.IDLE -> {
                        if (abs(accumulator[0]) >= TAB_SWITCH_PX) {
                            val dir = if (accumulator[0] > 0) 1 else -1
                            accumulator[0] = 0f
                            if (onSwitchTab(dir)) view.haptic(Haptic.TAB_SWITCH)
                        }
                    }

                    else -> accumulator[0] = 0f
                }
                true
            }
            .focusRequester(focus)
            .focusable()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { tapLatest.value() },
                    onLongPress = { longLatest.value() },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        TabRing(selected = ui.tab)
        Crossfade(targetState = ui.tab, animationSpec = tween(200), label = "tab") { tab ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 34.dp, vertical = 30.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                when (tab) {
                    Tab.CALIBRATION -> CalibrationBody(ui, onFinishCalibration)
                    Tab.AMBIENT -> AmbientBody(ui)
                    Tab.CONTROL -> ControlBody(ui)
                    Tab.RESET -> ResetBody(ui, onClearReset)
                }
            }
        }
    }
}

/** One curved pill per tab hugging the screen edge; the selected tab's pill is bright and thick. */
@Composable
private fun TabRing(selected: Tab) {
    val emphasis = Tab.entries.map { t ->
        animateFloatAsState(if (t == selected) 1f else 0f, tween(250), label = "pill-$t")
    }
    Canvas(Modifier.fillMaxSize()) {
        val idleStroke = 5.dp.toPx()
        val selectedStroke = 10.dp.toPx()
        val inset = selectedStroke / 2f + 2.dp.toPx()
        val topLeft = Offset(inset, inset)
        val arcSize = Size(size.width - 2 * inset, size.height - 2 * inset)
        val sweep = SLOT_DEG - PILL_GAP_DEG
        Tab.entries.forEachIndexed { i, tab ->
            val e = emphasis[i].value
            val center = -90f + SLOT_DEG * i // CALIBRATION at the top, then clockwise
            drawArc(
                color = tab.color.copy(alpha = 0.25f + 0.75f * e),
                startAngle = center - sweep / 2f,
                sweepAngle = sweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(
                    width = idleStroke + (selectedStroke - idleStroke) * e,
                    cap = StrokeCap.Round
                ),
            )
        }
    }
}

@Composable
private fun Title(tab: Tab, text: String) {
    Text(text, color = tab.color, fontSize = 13.sp, fontWeight = FontWeight.Medium)
}

@Composable
private fun Hint(text: String, color: Color = Color.Gray) {
    Text(text, color = color, fontSize = 12.sp, textAlign = TextAlign.Center)
}

@Composable
private fun AmbientBlockedHint() {
    Hint("Ambient is on — motors ignore input", Amber)
}

@Composable
private fun CalibrationBody(ui: AppUiState, onFinish: () -> Unit) {
    val c = Tab.CALIBRATION.color
    when (ui.calStep) {
        CalStep.IDLE -> {
            Title(Tab.CALIBRATION, "Calibrate")
            if (ui.ambientEnabled) AmbientBlockedHint()
            else Text(
                "Tap to start",
                color = c,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
        }

        CalStep.JOG_X, CalStep.JOG_Y -> {
            Title(
                Tab.CALIBRATION,
                if (ui.calStep == CalStep.JOG_X) "1/2 · Left / Right" else "2/2 · Up / Down"
            )
            Text(
                text = String.format(Locale.US, "%+.1f°", ui.calValue),
                color = c, fontSize = 26.sp, fontWeight = FontWeight.Bold,
            )
            Hint("Crown moves · tap to set")
            Hint("Hold to cancel")
        }

        CalStep.DONE -> {
            LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(1_500)
                onFinish()
            }
            Text("Calibrated", color = c, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun AmbientBody(ui: AppUiState) {
    val c = Tab.AMBIENT.color
    Title(Tab.AMBIENT, "Ambient")
    Text(
        text = if (ui.ambientEnabled) "ON" else "OFF",
        color = if (ui.ambientEnabled) c else Color.Gray,
        fontSize = 26.sp, fontWeight = FontWeight.Bold,
    )
    Hint(if (ui.ambientEnabled) "Tap to disable" else "Tap to enable")
    Text(
        text = "♥ " + (ui.heartRate?.let { "$it bpm" } ?: "--"),
        color = c, fontSize = 13.sp,
    )
    if (ui.lastError != null && !ui.streaming) Hint(ui.lastError, Amber)
}

@Composable
private fun ResetBody(ui: AppUiState, onClearReset: () -> Unit) {
    val c = Tab.RESET.color
    Title(Tab.RESET, "Reset")
    if (ui.ambientEnabled) {
        AmbientBlockedHint()
    } else if (ui.resetSent) {
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(1_500)
            onClearReset()
        }
        Text("Reset sent", color = c, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    } else {
        Text(
            "Tap to reset",
            color = c,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
    }
    if (ui.lastError != null && !ui.resetSent) Hint(ui.lastError, Amber)
}

@Composable
private fun ControlBody(ui: AppUiState) {
    val failing = ui.streaming && ui.consecutiveFailures >= FAILURES_BEFORE_WARNING
    val fg = if (failing) Amber else Tab.CONTROL.color
    if (ui.streaming) {
        Text(
            String.format(Locale.US, "x %+.1f°", ui.x),
            color = fg,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            String.format(Locale.US, "y %+.1f°", ui.y),
            color = fg,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        if (failing && ui.lastError != null) {
            Text(ui.lastError, color = fg, fontSize = 13.sp, textAlign = TextAlign.Center)
        }
    } else {
        Title(Tab.CONTROL, "Control")
        if (ui.ambientEnabled) AmbientBlockedHint()
        else Text(
            "Tap to stream",
            color = fg,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
    }
}
