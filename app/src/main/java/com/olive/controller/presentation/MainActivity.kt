package com.olive.controller.presentation

import android.Manifest
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material3.Text
import com.olive.controller.service.BleClient
import com.olive.controller.service.BlePhase
import com.olive.controller.service.BleState
import com.olive.controller.service.HeartRateMonitor
import com.olive.controller.service.TiltSensor
import kotlinx.coroutines.launch

private val Amber = Color(0xFFFFB300)

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()
    private val tilt by lazy { TiltSensor(this) }
    private val heartRate by lazy { HeartRateMonitor(this) }
    private var btGranted by mutableStateOf(false)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            btGranted = BleClient.hasPermissions(this)
            if (btGranted) BleClient.acquire(this, UI_OWNER)
        }

    private fun requestPermissions() {
        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                HeartRateMonitor.PERMISSION,
            )
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        btGranted = BleClient.hasPermissions(this)
        if (!btGranted || !heartRate.hasPermission()) requestPermissions()

        // Every loop lives here, tied to the visible lifecycle: nothing runs once the app is not on screen.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.runConnectionWatch() }
                launch { vm.runStreaming(tilt) }
                launch { vm.runJogKeepalive() }
                launch { vm.runHeartRate(heartRate) }
            }
        }

        setContent {
            val ui by vm.state.collectAsState()
            val ble by BleClient.state.collectAsState()

            LaunchedEffect(ui.keepAwake) {
                val lp = window.attributes
                if (ui.keepAwake) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    // Glanceable status only; keep the panel dim to save power.
                    lp.screenBrightness = DIM_BRIGHTNESS
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
                window.attributes = lp
            }

            if (btGranted && ble.connected) {
                MainScreen(
                    ui = ui,
                    onSwitchTab = vm::switchTab,
                    onJog = vm::jog,
                    onTap = vm::onTap,
                    onLongPress = vm::onLongPress,
                    onFinishCalibration = vm::finishCalibration,
                    onClearReset = vm::clearResetSent,
                )
            } else {
                ConnectionScreen(ble = ble, permissionMissing = !btGranted) {
                    if (!btGranted) requestPermissions()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (BleClient.hasPermissions(this)) BleClient.acquire(this, UI_OWNER)
    }

    override fun onStop() {
        // Stop the motors first, then let that packet flush before the link is torn down.
        vm.onAppBackgrounded()
        BleClient.release(UI_OWNER, STOP_FLUSH_MS)
        super.onStop()
    }

    private companion object {
        const val UI_OWNER = "ui"
        const val DIM_BRIGHTNESS = 0.15f
        const val STOP_FLUSH_MS = 200L
    }
}

/** Opening screen: shown until the Photon 2 is connected. */
@Composable
fun ConnectionScreen(
    ble: BleState,
    permissionMissing: Boolean,
    onTap: () -> Unit,
) {
    val (title, hint) = when {
        permissionMissing -> "Bluetooth permission needed" to "Tap to grant"
        ble.phase == BlePhase.BLUETOOTH_OFF -> "Bluetooth is off" to "Turn it on to connect"
        ble.phase == BlePhase.CONNECTING -> "Connecting…" to ble.detail
        ble.phase == BlePhase.SCANNING ->
            (if (ble.detail == "Disconnected") "Disconnected" else "Searching…") to
                    "Looking for Photon 2"

        else -> "Starting…" to null
    }
    val color = when {
        permissionMissing || ble.phase == BlePhase.BLUETOOTH_OFF -> Amber
        else -> Color.White
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onTap,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(24.dp),
        ) {
            Text(
                text = title,
                color = color,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            if (hint != null) {
                Text(
                    text = hint,
                    color = Color.LightGray,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}
