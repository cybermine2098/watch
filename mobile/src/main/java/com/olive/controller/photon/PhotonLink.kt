package com.olive.controller.photon

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class BlePhase { IDLE, BLUETOOTH_OFF, SCANNING, CONNECTING, READY }

data class BleState(val phase: BlePhase = BlePhase.IDLE, val detail: String? = null) {
    val connected: Boolean get() = phase == BlePhase.READY
}

/**
 * BLE GATT link to the Photon 2, ported from the watch's old BleClient: owner-counted acquire/release,
 * one-at-a-time write queue with "latest wins" coalescing, backoff reconnect, direct connect to the saved address.
 * New here: TX notifications (status / config readback, parsed into [messages]) and a larger MTU.
 * Everything that touches GATT runs on the main thread.
 */
@SuppressLint("MissingPermission") // callers check [hasPermissions] before acquire()
object PhotonLink {
    private const val TAG = "PhotonLink"

    val SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    val RX_UUID: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
    val TX_UUID: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
    private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private const val REQUESTED_MTU = 247
    private const val RECONNECT_MIN_MS = 1_000L
    private const val RECONNECT_MAX_MS = 20_000L
    private const val CONNECT_TIMEOUT_MS = 10_000L
    private const val SCAN_WINDOW_MS = 8_000L
    private const val DIRECT_ATTEMPTS_BEFORE_SCAN = 2
    private const val DIRECT_TIMEOUT_MS = 5_000L
    private const val WRITE_STALL_MS = 300L   // free the write slot if onCharacteristicWrite never arrives
    private const val WRITE_RETRY_MS = 10L
    private const val ERROR_GATT_WRITE_REQUEST_BUSY = 201
    private const val PREFS = "photon_link"
    private const val PREF_ADDRESS = "last_address"

    private val _state = MutableStateFlow(BleState())
    val state: StateFlow<BleState> = _state.asStateFlow()

    private val _messages = MutableSharedFlow<PhotonMessage>(
        extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val messages: SharedFlow<PhotonMessage> = _messages

    private val main = Handler(Looper.getMainLooper())
    private val owners = mutableSetOf<String>()
    private val pendingReleases = mutableMapOf<String, Runnable>()
    private var appContext: Context? = null
    private var gatt: BluetoothGatt? = null
    private var scanning = false
    private var attempts = 0
    private var directFailures = 0

    @Volatile
    private var rx: BluetoothGattCharacteristic? = null

    @Volatile
    private var mtu = 23

    fun hasPermissions(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** Keep the connection alive on behalf of [owner]. Idempotent. */
    fun acquire(context: Context, owner: String) = main.post {
        pendingReleases.remove(owner)?.let { main.removeCallbacks(it) }
        appContext = context.applicationContext
        val wasEmpty = owners.isEmpty()
        owners += owner
        if (wasEmpty) connectCycle()
    }

    /** Drop [owner]; the link is torn down when no owners remain. [delayMs] lets queued writes flush first. */
    fun release(owner: String, delayMs: Long = 0) = main.post {
        pendingReleases.remove(owner)?.let { main.removeCallbacks(it) }
        val r = Runnable {
            pendingReleases.remove(owner)
            if (owners.remove(owner) && owners.isEmpty()) shutdown()
        }
        if (delayMs <= 0) r.run()
        else {
            pendingReleases[owner] = r
            main.postDelayed(r, delayMs)
        }
    }

    /** Forget the remembered Photon so the next connect cycle scans again. */
    fun forgetDevice(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(PREF_ADDRESS).apply()
        main.post {
            directFailures = 0
            if (owners.isNotEmpty()) {
                teardownGatt()
                connectCycle()
            }
        }
    }

    // ---- typed commands ----

    fun sendPos(x: Float, y: Float) = write(PhotonProtocol.pos(x, y), "pos")
    fun sendGoto(x: Float, y: Float) = write(PhotonProtocol.goto(x, y), "goto")
    fun sendCalibrate(dir: Int, point: String) = write(PhotonProtocol.calibrate(dir, point))
    fun sendCenter() = write(PhotonProtocol.CENTER)
    fun sendReset() = write(PhotonProtocol.RESET)
    fun sendAmbient(enabled: Boolean) = write(PhotonProtocol.ambient(enabled))
    fun sendHealth(bpm: Int) = write(PhotonProtocol.health(bpm), "health")
    fun sendConfig(key: String, value: Float) = write(PhotonProtocol.config(key, value))
    fun requestConfig() = write(PhotonProtocol.GET)
    fun saveConfig() = write(PhotonProtocol.SAVE)

    // ---- write queue ----
    // Android allows ONE outstanding GATT operation: until onCharacteristicWrite fires, the next write fails with
    // status 201 (busy) and the packet is lost. Every write goes through this queue (main thread only).

    private class Pending(val key: String?, val bytes: ByteArray)

    private val writeQueue = ArrayDeque<Pending>()
    private var writeInFlight = false

    /**
     * Queue one complete JSON object. Success means queued, not delivered. A [coalesceKey] marks a
     * "latest value wins" command: if the newest queued item has the same key it is replaced. Only the tail is
     * replaced, so a command is never reordered past one queued after it.
     */
    private fun write(json: String, coalesceKey: String? = null): Result<Unit> {
        if (gatt == null || rx == null || !_state.value.connected) {
            return Result.failure(IllegalStateException("Photon not connected"))
        }
        val bytes = json.toByteArray(Charsets.UTF_8)
        if (bytes.size > mtu - 3) {
            return Result.failure(IllegalStateException("Payload ${bytes.size}B > MTU ${mtu - 3}B"))
        }
        main.post {
            val last = writeQueue.lastOrNull()
            if (coalesceKey != null && last?.key == coalesceKey) writeQueue.removeLast()
            writeQueue.addLast(Pending(coalesceKey, bytes))
            pumpWrites()
        }
        return Result.success(Unit)
    }

    private fun pumpWrites() {
        if (writeInFlight) return
        val next = writeQueue.firstOrNull() ?: return
        val g = gatt
        val c = rx
        if (g == null || c == null) {
            writeQueue.clear()
            return
        }
        when (val status = g.writeCharacteristic(c, next.bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)) {
            BluetoothStatusCodes.SUCCESS -> {
                writeQueue.removeFirst()
                writeInFlight = true
                main.postDelayed(writeStalled, WRITE_STALL_MS)
            }

            ERROR_GATT_WRITE_REQUEST_BUSY -> schedulePumpRetry()
            else -> {
                Log.w(TAG, "write dropped ($status)")
                writeQueue.removeFirst()
                schedulePumpRetry()
            }
        }
    }

    private val pumpRetry = Runnable { pumpWrites() }

    private fun schedulePumpRetry() {
        main.removeCallbacks(pumpRetry)
        main.postDelayed(pumpRetry, WRITE_RETRY_MS)
    }

    private val writeStalled = Runnable {
        writeInFlight = false
        pumpWrites()
    }

    private fun resetWrites() {
        writeQueue.clear()
        writeInFlight = false
        main.removeCallbacks(writeStalled)
        main.removeCallbacks(pumpRetry)
    }

    // ---- connection lifecycle (main thread) ----

    private fun setState(phase: BlePhase, detail: String? = null) {
        _state.value = BleState(phase, detail)
    }

    private fun adapter(): BluetoothAdapter? =
        appContext?.getSystemService(BluetoothManager::class.java)?.adapter

    private val timeout = Runnable {
        if (!_state.value.connected && owners.isNotEmpty()) {
            Log.w(TAG, "connect timeout, restarting")
            teardownGatt()
            scheduleReconnect()
        }
    }

    private val reconnect = Runnable { if (owners.isNotEmpty()) connectCycle() }

    private fun scheduleReconnect() {
        main.removeCallbacks(reconnect)
        val delay = (RECONNECT_MIN_MS shl attempts.coerceAtMost(5)).coerceAtMost(RECONNECT_MAX_MS)
        attempts++
        main.postDelayed(reconnect, delay)
    }

    private val scanWindowEnd = Runnable {
        if (scanning && owners.isNotEmpty()) {
            stopScan()
            setState(BlePhase.SCANNING, "Waiting")
            scheduleReconnect()
        }
    }

    private fun savedAddress(): String? =
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString(PREF_ADDRESS, null)

    private fun saveAddress(address: String) {
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putString(PREF_ADDRESS, address)?.apply()
    }

    private fun connectCycle() {
        val adapter = adapter()
        if (adapter == null || !adapter.isEnabled) {
            setState(BlePhase.BLUETOOTH_OFF, "Bluetooth is off")
            scheduleReconnect()
            return
        }
        if (!hasPermissions(appContext!!)) {
            setState(BlePhase.IDLE, "Permission needed")
            return
        }
        teardownGatt()
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            scheduleReconnect()
            return
        }
        val saved = savedAddress()
        if (saved != null && directFailures < DIRECT_ATTEMPTS_BEFORE_SCAN) {
            runCatching { adapter.getRemoteDevice(saved) }.getOrNull()?.let {
                directFailures++
                connect(it, DIRECT_TIMEOUT_MS)
                return
            }
        }
        directFailures = 0
        setState(BlePhase.SCANNING)
        scanning = true
        scanner.startScan(
            listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(),
            scanCallback,
        )
        main.removeCallbacks(timeout)
        main.removeCallbacks(scanWindowEnd)
        main.postDelayed(scanWindowEnd, SCAN_WINDOW_MS)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        main.removeCallbacks(scanWindowEnd)
        runCatching { adapter()?.bluetoothLeScanner?.stopScan(scanCallback) }
    }

    private fun teardownGatt() {
        stopScan()
        main.removeCallbacks(timeout)
        resetWrites()
        rx = null
        gatt?.let { runCatching { it.disconnect() }; runCatching { it.close() } }
        gatt = null
    }

    private fun shutdown() {
        attempts = 0
        directFailures = 0
        main.removeCallbacks(reconnect)
        teardownGatt()
        setState(BlePhase.IDLE)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            main.post {
                if (!scanning || owners.isEmpty()) return@post
                stopScan()
                saveAddress(result.device.address)
                directFailures = 0
                connect(result.device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post {
                Log.w(TAG, "scan failed: $errorCode")
                scanning = false
                setState(BlePhase.SCANNING, "Scan failed ($errorCode)")
                scheduleReconnect()
            }
        }
    }

    private fun connect(device: BluetoothDevice, timeoutMs: Long = CONNECT_TIMEOUT_MS) {
        setState(BlePhase.CONNECTING, device.name)
        mtu = 23
        gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        main.postDelayed(timeout, timeoutMs)
    }

    private fun onLost(g: BluetoothGatt) {
        if (g !== gatt) {
            runCatching { g.close() }; return
        }
        teardownGatt()
        if (owners.isEmpty()) {
            setState(BlePhase.IDLE)
        } else {
            setState(BlePhase.SCANNING, "Disconnected")
            scheduleReconnect()
        }
    }

    /** Ready once notifications are on, so the first status after connect is never missed. */
    private fun markReady(g: BluetoothGatt) {
        attempts = 0
        directFailures = 0
        saveAddress(g.device.address)
        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        main.removeCallbacks(timeout)
        setState(BlePhase.READY, g.device.name)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g !== gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!g.requestMtu(REQUESTED_MTU)) g.discoverServices()
                } else {
                    onLost(g)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            main.post {
                if (g !== gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
                g.discoverServices()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post {
                if (g !== gatt) return@post
                writeInFlight = false
                main.removeCallbacks(writeStalled)
                pumpWrites()
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid != TX_UUID) return
            PhotonProtocol.parse(value.toString(Charsets.UTF_8))?.let { _messages.tryEmit(it) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post {
                if (g !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "notify enable failed: $status")
                markReady(g)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g !== gatt) return@post
                val service = g.getService(SERVICE_UUID)
                val c = service?.getCharacteristic(RX_UUID)
                if (status != BluetoothGatt.GATT_SUCCESS || c == null) {
                    Log.w(TAG, "service discovery failed: $status")
                    onLost(g)
                    return@post
                }
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                rx = c
                // Old firmware has no TX characteristic: still usable, just without readback.
                val tx = service.getCharacteristic(TX_UUID)
                val cccd = tx?.getDescriptor(CCCD_UUID)
                if (tx == null || cccd == null || !g.setCharacteristicNotification(tx, true) ||
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) != BluetoothStatusCodes.SUCCESS
                ) {
                    Log.w(TAG, "no TX notifications (old firmware?)")
                    markReady(g)
                }
            }
        }
    }
}
