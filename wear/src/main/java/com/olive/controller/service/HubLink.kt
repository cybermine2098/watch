package com.olive.controller.service

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.olive.controller.shared.HubPaths
import com.olive.controller.shared.WatchState
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await

/**
 * Data Layer link to the phone hub (the node advertising [HubPaths.CAPABILITY_HUB]). Replaces the old direct
 * BLE link to the Photon: the watch now only streams tilt, reports heart rate and relays crown/tap input.
 */
object HubLink {
    private const val TAG = "HubLink"

    @Volatile
    private var hubNode: String? = null

    private val _phoneReachable = MutableStateFlow(false)
    val phoneReachable: StateFlow<Boolean> = _phoneReachable.asStateFlow()

    /** Last /state from the phone; null until the phone has spoken since the app started. */
    private val _phoneState = MutableStateFlow<WatchState?>(null)
    val phoneState: StateFlow<WatchState?> = _phoneState.asStateFlow()

    private val _stops = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Phone-side emergency stop (or a rejected stream start). */
    val stops: SharedFlow<Unit> = _stops

    private val listener = MessageClient.OnMessageReceivedListener { e: MessageEvent ->
        when (e.path) {
            HubPaths.STATE -> WatchState.decode(e.data)?.let {
                hubNode = e.sourceNodeId
                _phoneReachable.value = true
                _phoneState.value = it
            }

            HubPaths.STOP -> _stops.tryEmit(Unit)
        }
    }

    /** Listen for phone messages while the UI is started. */
    fun startListening(context: Context) {
        Wearable.getMessageClient(context).addListener(listener)
    }

    fun stopListening(context: Context) {
        Wearable.getMessageClient(context).removeListener(listener)
    }

    /** Looks up the phone node. Cheap enough to call every few seconds. */
    suspend fun refresh(context: Context): Boolean {
        val node = runCatching {
            val nodes = Wearable.getCapabilityClient(context)
                .getCapability(HubPaths.CAPABILITY_HUB, CapabilityClient.FILTER_REACHABLE).await().nodes
            (nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull())?.id
        }.onFailure { Log.w(TAG, "capability lookup failed: $it") }.getOrNull()
        hubNode = node
        _phoneReachable.value = node != null
        if (node == null) _phoneState.value = null
        return node != null
    }

    /** Fire-and-forget. Returns false when no phone node is known (caller shows "phone not reachable"). */
    fun send(context: Context, path: String, data: ByteArray = ByteArray(0)): Boolean {
        val node = hubNode ?: return false
        Wearable.getMessageClient(context).sendMessage(node, path, data)
            .addOnFailureListener { Log.w(TAG, "send $path failed: $it") }
        return true
    }

    /** For contexts without a UI (passive HR service): resolves the node first if needed. */
    suspend fun sendResolving(context: Context, path: String, data: ByteArray): Boolean {
        if (hubNode == null) refresh(context)
        return send(context, path, data)
    }
}
