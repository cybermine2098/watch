package com.olive.controller.hub

import android.os.Handler
import android.os.Looper
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService

/**
 * Receives every watch message, even with the phone app closed (Play Services binds this service on demand).
 * Hands them to [Hub] on the main thread and makes sure the foreground service is up so the hub outlives the bind.
 */
class WatchListenerService : WearableListenerService() {
    private val main = Handler(Looper.getMainLooper())

    override fun onMessageReceived(event: MessageEvent) {
        val path = event.path
        val data = event.data
        val node = event.sourceNodeId
        main.post {
            if (!Hub.running) {
                Hub.ensureStarted(applicationContext)
                // May be refused from the background on Android 12+; the hub still works while this service is bound.
                HubService.start(applicationContext)
            }
            Hub.onWatchMessage(path, data, node)
        }
    }
}
