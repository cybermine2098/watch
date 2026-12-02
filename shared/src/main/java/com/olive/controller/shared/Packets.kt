package com.olive.controller.shared

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Binary payloads for the Data Layer messages in [HubPaths]. Big-endian (Data*Stream). Decoders return null on a
 * malformed payload instead of throwing, so a version mismatch between the two apps can't crash a listener.
 */

/** Tilt in degrees, already zeroed on the watch at stream start. [seq] wraps at 65536. */
data class TiltPacket(val seq: Int, val x: Float, val y: Float) {
    fun encode(): ByteArray = write { writeShort(seq); writeFloat(x); writeFloat(y) }

    companion object {
        fun decode(b: ByteArray): TiltPacket? = read(b) {
            TiltPacket(readUnsignedShort(), readFloat(), readFloat())
        }
    }
}

data class HrPacket(val bpm: Int, val timestampMs: Long) {
    fun encode(): ByteArray = write { writeShort(bpm); writeLong(timestampMs) }

    companion object {
        fun decode(b: ByteArray): HrPacket? = read(b) { HrPacket(readUnsignedShort(), readLong()) }
    }
}

object BoolPacket {
    fun encode(v: Boolean): ByteArray = byteArrayOf(if (v) 1 else 0)
    fun decode(b: ByteArray): Boolean? = if (b.size == 1) b[0] != 0.toByte() else null
}

/** Crown detents since the last packet (signed). */
object CrownPacket {
    fun encode(detents: Int): ByteArray = write { writeShort(detents.coerceIn(-32768, 32767)) }
    fun decode(b: ByteArray): Int? = read(b) { readShort().toInt() }
}

enum class CalAction { SET, CANCEL;

    fun encode(): ByteArray = byteArrayOf(ordinal.toByte())

    companion object {
        fun decode(b: ByteArray): CalAction? = b.singleOrNull()?.toInt()?.let { entries.getOrNull(it) }
    }
}

enum class HubMode { IDLE, STREAMING, CALIBRATING, AMBIENT }

/** Everything the watch screen needs to render, pushed by the phone on every change. */
data class WatchState(
    val mode: HubMode = HubMode.IDLE,
    val photonConnected: Boolean = false,
    val calTitle: String = "",
    val calValue: Float = 0f,
    val heartRate: Int = 0,
    val error: String = "",
) {
    fun encode(): ByteArray = write {
        writeByte(mode.ordinal)
        writeBoolean(photonConnected)
        writeUTF(calTitle)
        writeFloat(calValue)
        writeShort(heartRate)
        writeUTF(error)
    }

    companion object {
        fun decode(b: ByteArray): WatchState? = read(b) {
            WatchState(
                mode = HubMode.entries.getOrNull(readUnsignedByte()) ?: return@read null,
                photonConnected = readBoolean(),
                calTitle = readUTF(),
                calValue = readFloat(),
                heartRate = readUnsignedShort(),
                error = readUTF(),
            )
        }
    }
}

private inline fun write(block: DataOutputStream.() -> Unit): ByteArray =
    ByteArrayOutputStream().also { DataOutputStream(it).use(block) }.toByteArray()

private inline fun <T> read(b: ByteArray, block: DataInputStream.() -> T?): T? =
    runCatching {
        DataInputStream(ByteArrayInputStream(b)).use { s ->
            val v = s.block()
            if (s.available() != 0) null else v // trailing bytes = not the format we expect
        }
    }.getOrNull()
