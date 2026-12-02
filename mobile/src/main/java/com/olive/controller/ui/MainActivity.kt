package com.olive.controller.ui

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.olive.controller.hub.Hub
import com.olive.controller.hub.HubService
import com.olive.controller.photon.PhotonLink

class MainActivity : ComponentActivity() {
    private var permissionsOk by mutableStateOf(false)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permissionsOk = PhotonLink.hasPermissions(this)
            if (permissionsOk) {
                Hub.onPermissionsGranted()
                HubService.start(this)
            }
        }

    private fun requestPermissions() = permissionLauncher.launch(
        arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS,
        )
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Hub.ensureStarted(this)
        permissionsOk = PhotonLink.hasPermissions(this)
        if (permissionsOk) HubService.start(this) else requestPermissions()

        setContent {
            HubTheme {
                HubApp(permissionsOk = permissionsOk, onRequestPermissions = ::requestPermissions)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Quit from the notification stops the hub; opening the app brings it back.
        Hub.ensureStarted(this)
        if (PhotonLink.hasPermissions(this)) HubService.start(this)
    }
}
