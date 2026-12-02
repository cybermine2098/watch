package com.olive.controller.hub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.olive.controller.data.SettingsStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** Starts the hub after a reboot when "Start on boot" is enabled. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        // A single small DataStore read; fine inside onReceive's time budget.
        val enabled = runBlocking { SettingsStore(context).autoStart.first() }
        if (enabled) HubService.start(context)
    }
}
