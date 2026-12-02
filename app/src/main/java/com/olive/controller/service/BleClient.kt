package com.olive.controller.service

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

enum class BlePhase { IDLE, BLUETOOTH_OFF, SCANNING, CONNECTING, READY }

data class BleState(val phase: BlePhase = BlePhase.IDLE, val detail: String? = null) {
    val connected: Boolean get() = phase == BlePhase.READY
}

/**
 * Direct BLE GATT link to the Photon 2. One process-wide connection that is shared by the UI
 * (to show connection status) and the streaming service. It stays up while at least one owner
 * has called [acquire]; it auto-reconnects (rescans) after any disconnect.
 */
@SuppressLint("MissingPermission") // callers check [hasPermissions] before acquire()
object BleClient {
    private const val TAG = "BleClient"

    val SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    val CHAR_UUID: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")

    private const val REQUESTED_MTU = 64
    private const val RECONNECT_MIN_MS = 1_000L
    private const val RECONNECT_MAX_MS = 20_000L
    private const val CONNECT_TIMEOUT_MS = 10_000L

    // A continuous LOW_LATENCY scan keeps the radio in near-100% duty and is the single biggest
    // drain on a watch. Scan in short LOW_POWER windows and back off between them instead.
    private const val SCAN_WINDOW_MS = 8_000L
    private const val DIRECT_ATTEMPTS_BEFORE_SCAN = 2
    private const val DIRECT_TIMEOUT_MS = 5_000L
    private const val WRITE_STALL_MS = 300L   // free the write slot if onCharacteristicWrite never arrives
    private const val WRITE_RETRY_MS = 10L
    private const val ERROR_GATT_WRITE_REQUEST_BUSY = 201
    private const val PREFS = "ble_client"
    private const val PREF_ADDRESS = "last_address"

    private val _state = MutableStateFlow(BleState())
    val state: StateFlow<BleState> = _state.asStateFlow()

    private val main = Handler(Looper.getMainLooper())
    private val owners = mutableSetOf<String>()
    private var appContext: Context? = null
    private var gatt: BluetoothGatt? = null
    private var scanning = false
    private var attempts = 0          // consecutive failed connect cycles, drives backoff
    private var directFailures = 0    // failed direct (no-scan) attempts to the remembered device

    @Volatile
    private var characteristic: BluetoothGattCharacteristic? = null

    @Volatile
    private var mtu = 23

    fun hasPermissions(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private val pendingReleases = mutableMapOf<String, Runnable>()

    /** Keep the connection alive on behalf of [owner]. Idempotent. */
    fun acquire(context: Context, owner: String) = main.post {
        pendingReleases.remove(owner)?.let { main.removeCallbacks(it) }
        appContext = context.applicationContext
        val wasEmpty = owners.isEmpty()
        owners += owner
        if (wasEmpty) connectCycle()
    }

    /**
     * Drop [owner]; the link is torn down when no owners remain. [delayMs] lets a just-queued
     * write go out before the link is torn down; a later [acquire] by the same owner cancels it.
     */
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

    // ---- typed commands understood by the Photon 2 firmware ----

    /** Tilt/jog input in degrees. x = left/right, y = up/down. */
    fun sendPos(x: Float, y: Float): Result<Unit> =
        write(String.format(Locale.US, "{\"type\":\"pos\",\"x\":%.2f,\"y\":%.2f}", x, y), "pos")

    /**
     * Fine-tuned jog target in degrees, used only during calibration. Same x/y shape as [sendPos],
     * but the firmware handles it differently (precise positioning rather than tilt velocity).
     */
    fun sendGoto(x: Float, y: Float): Result<Unit> =
        write(String.format(Locale.US, "{\"type\":\"goto\",\"x\":%.2f,\"y\":%.2f}", x, y), "goto")

    /**
     * Calibrate one axis ([CAL_LEFT_RIGHT] or [CAL_UP_DOWN]). [point] is "center" (zero the axis at its current
     * position) or "min" / "max" (record the current jog target as that edge of travel; min is the negative side).
     */
    fun sendCalibrate(dir: Int, point: String = "center"): Result<Unit> =
        write("{\"type\":\"calibrate\",\"dir\":$dir,\"point\":\"$point\"}")

    /** Return both axes to rest (also used as "stop"). */
    fun sendCenter(): Result<Unit> = write("{\"type\":\"center\"}")

    /** Ask the device to reset. */
    fun sendReset(): Result<Unit> = write("{\"type\":\"reset\"}")

    fun sendAmbient(enabled: Boolean): Result<Unit> =
        write("{\"type\":\"ambient\",\"enabled\":$enabled}")

    fun sendHealth(heartRate: Int): Result<Unit> =
        write("{\"type\":\"health\",\"heart_rate\":$heartRate}", "health")

    const val CAL_LEFT_RIGHT = 0
    const val CAL_UP_DOWN = 1

    // ---- write queue ----
    // Android allows ONE outstanding GATT write, even without response: until onCharacteristicWrite fires,
    // the next writeCharacteristic() fails with status 201 (busy) and the packet is lost. Crown scrolling and
    // calibrate-then-goto taps hit that, so every write goes through this queue (touched on the main thread only).

    private class Pending(val key: String?, val bytes: ByteArray)

    private val writeQueue = ArrayDeque<Pending>()
    private var writeInFlight = false

    /**
     * Queue one complete JSON object. Never splits a payload across writes. Success means queued, not delivered.
     * A [coalesceKey] marks a "latest value wins" command (pos/goto/health): if the newest queued item has the
     * same key it is replaced instead of piling up. Only the tail is replaced, so a command is never reordered
     * past a calibrate/center/ambient queued after it.
     */
    private fun write(json: String, coalesceKey: String? = null): Result<Unit> {
        if (gatt == null || characteristic == null || !_state.value.connected) {
            return Result.failure(IllegalStateException("Not connected"))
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
        val c = characteristic
        if (g == null || c == null) {
            writeQueue.clear()
            return
        }
        val status =
            g.writeCharacteristic(c, next.bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
        when (status) {
            BluetoothStatusCodes.SUCCESS -> {
                writeQueue.removeFirst()
                writeInFlight = true
                // onCharacteristicWrite normally frees the slot; this only covers a callback that never comes.
                main.postDelayed(writeStalled, WRITE_STALL_MS)
            }
            // Something else still holds the slot: keep the packet and try again shortly.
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

    // ---- connection lifecycle (all on the main thread) ----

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
        // Known device: connect straight to it, no scanning at all.
        val saved = savedAddress()
        if (saved != null && directFailures < DIRECT_ATTEMPTS_BEFORE_SCAN) {
            runCatching { adapter.getRemoteDevice(saved) }.getOrNull()?.let {
                directFailures++
                connect(it, DIRECT_TIMEOUT_MS)
                return
            }
        }
        directFailures = 0
        Log.i(TAG, "scan start (saved=$saved)")
        setState(BlePhase.SCANNING)
        scanning = true
        scanner.startScan(
            listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()),
            ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                .build(),
            scanCallback,
        )
        main.removeCallbacks(timeout)
        main.removeCallbacks(scanWindowEnd)
        main.postDelayed(scanWindowEnd, SCAN_WINDOW_MS)
        // The overall scan+connect attempt is bounded only once a device is found (see onScanResult);
        // scanning itself may legitimately run indefinitely while the device is off.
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
        characteristic = null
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
            Log.i(
                TAG,
                "scan result ${result.device.address} name=${result.scanRecord?.deviceName} rssi=${result.rssi}"
            )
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
        Log.i(TAG, "connect ${device.address}")
        setState(BlePhase.CONNECTING, device.name)
        mtu = 23
        gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        main.postDelayed(timeout, timeoutMs)
    }

    private fun onLost(g: BluetoothGatt) {
        if (g !== gatt) {
            runCatching { g.close() }; return
        }
        Log.i(TAG, "disconnected")
        teardownGatt()
        if (owners.isEmpty()) {
            setState(BlePhase.IDLE)
        } else {
            setState(BlePhase.SCANNING, "Disconnected")
            scheduleReconnect()
        }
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

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            main.post {
                if (g !== gatt) return@post
                writeInFlight = false
                main.removeCallbacks(writeStalled)
                pumpWrites()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g !== gatt) return@post
                val c = g.getService(SERVICE_UUID)?.getCharacteristic(CHAR_UUID)
                if (status != BluetoothGatt.GATT_SUCCESS || c == null) {
                    Log.w(TAG, "service discovery failed: $status")
                    onLost(g)
                    return@post
                }
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                characteristic = c
                attempts = 0
                directFailures = 0
                saveAddress(g.device.address)
                // BALANCED (30-50 ms interval, no slave latency). LOW_POWER (100-125 ms plus latency)
                // made the link deliver 4 Hz writes in bursts and risks the device's 500 ms failsafe.
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
                main.removeCallbacks(timeout)
                setState(BlePhase.READY, g.device.name)
            }
        }
    }
}
