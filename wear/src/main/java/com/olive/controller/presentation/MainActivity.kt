package com.olive.controller.presentation

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.olive.controller.service.HeartRateMonitor
import com.olive.controller.service.HubLink
import com.olive.controller.service.PassiveHr
import com.olive.controller.service.TiltSensor
import com.olive.controller.shared.HubMode
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: WatchViewModel by viewModels()
    private val tilt by lazy { TiltSensor(this) }
    private val heartRate by lazy { HeartRateMonitor(this) }
    private var hrGranted by mutableStateOf(false)

    // Background health access can only be requested after the foreground one is granted, so it's a second step.
    private val backgroundLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { PassiveHr.register(this) }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            hrGranted = granted
            if (granted) requestBackgroundIfNeeded()
        }

    private fun requestBackgroundIfNeeded() {
        if (checkSelfPermission(PassiveHr.BACKGROUND_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
            PassiveHr.register(this)
        } else {
            backgroundLauncher.launch(PassiveHr.BACKGROUND_PERMISSION)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        hrGranted = heartRate.hasPermission()
        if (!hrGranted) permissionLauncher.launch(HeartRateMonitor.PERMISSION) else requestBackgroundIfNeeded()

        // Every loop lives here, tied to the visible lifecycle: nothing runs once the app is not on screen.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.runPhoneWatch() }
                launch { vm.runPhoneStops() }
                launch { vm.runStreaming(tilt) }
                launch { vm.runHeartRate(heartRate) }
            }
        }

        setContent {
            val ui by vm.ui.collectAsState()
            val phone by vm.phoneState.collectAsState()
            val reachable by vm.phoneReachable.collectAsState()
            val keepAwake = ui.streaming || phone?.mode == HubMode.CALIBRATING

            LaunchedEffect(keepAwake) {
                val lp = window.attributes
                if (keepAwake) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    // Glanceable status only; keep the panel dim to save power.
                    lp.screenBrightness = DIM_BRIGHTNESS
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
                window.attributes = lp
            }

            val p = phone
            if (p != null) {
                MainScreen(ui = ui, phone = p, onTap = vm::onTap, onLongPress = vm::onLongPress, onCrown = vm::onCrown)
            } else {
                PhoneScreen(reachable = reachable, permissionMissing = !hrGranted) {
                    if (!hrGranted) permissionLauncher.launch(HeartRateMonitor.PERMISSION)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        HubLink.startListening(this)
    }

    override fun onStop() {
        vm.onAppBackgrounded()
        HubLink.stopListening(this)
        super.onStop()
    }

    private companion object {
        const val DIM_BRIGHTNESS = 0.15f
    }
}
