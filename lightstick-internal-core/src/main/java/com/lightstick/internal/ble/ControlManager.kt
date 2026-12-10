package com.lightstick.internal.ble

import android.Manifest
import android.bluetooth.BluetoothGattCharacteristic
import androidx.annotation.RequiresPermission
import com.lightstick.internal.util.Log

/**
 * Sends Control frames (BLE protocol v2.2 §2.6, msgType=3, layout C) to FF0A.
 *
 * Layout C (20 bytes):
 *   Offset 0     msgType     (u8)      – always 3 (CONTROL)
 *   Offset 1-4   groupMask   (u32 LE)  – 0 = every wand, 0xFFFFFFFF = every grouped wand, bit(N-1) = group N
 *   Offset 5     cmdIndex    (u8)      – SHOW_ENTER(1, unused since v2.3) / SHOW_EXIT(2) / PAUSE(3) / RESUME(4) / SYSTEM_OFF(5)
 *   Offset 6-16  reserved    (0)
 *   Offset 17    effectIndex (u8)      – dedup sequence; must change for every new command (resends included)
 *   Offset 18-19 reserved    (0)
 *
 * Written with Write With Response (spec §5). Because an identical 20-byte frame is dropped as a
 * duplicate by relays / masters / slaves, [effectIndex] is advanced on every [send] (0..255 cyclic,
 * random start per connection — v2.3 §2.7.2).
 */
internal class ControlManager(private val gattClient: GattClient) {

    companion object {
        private fun ByteArray.toHex() = joinToString(" ") { "%02X".format(it) }
    }

    /** Last value sent; the first [send] uses the value after this random start. */
    @Volatile private var effectIndex: Int = ControlFrame.randomEffectIndex()

    /** True if the connected device exposes FF0A under LCS_SERVICE. Call after service discovery. */
    fun isControlSupported(): Boolean =
        gattClient.hasCharacteristic(UuidConstants.LCS_SERVICE, UuidConstants.LCS_CONTROL)

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun send(cmdIndex: Int, groupMask: Long): Boolean =
        sendFrame { ei -> ControlFrame.build(cmdIndex, groupMask, ei) }

    /** RF_CONFIG_ANNOUNCE (v2.3 §2.7.2). Passes the RF-broadcast write block. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendRfAnnounce(channel: Int, panId: Int, sessionId: Int): Boolean =
        sendFrame(bypassLcsBlock = true) { ei -> ControlFrame.announce(channel, panId, sessionId, ei) }

    /** RF_CONFIG_CANCEL (v2.3 §2.7.2). Passes the RF-broadcast write block. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendRfCancel(sessionId: Int): Boolean =
        sendFrame(bypassLcsBlock = true) { ei -> ControlFrame.cancel(sessionId, ei) }

    @Synchronized
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun sendFrame(bypassLcsBlock: Boolean = false, build: (effectIndex: Int) -> ByteArray): Boolean {
        val next = ControlFrame.nextEffectIndex(effectIndex)
        val frame = build(next)
        val ok = gattClient.writeCharacteristic(
            serviceUuid = UuidConstants.LCS_SERVICE,
            charUuid = UuidConstants.LCS_CONTROL,
            data = frame,
            writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            bypassLcsBlock = bypassLcsBlock
        )
        // Only a frame that was actually queued consumes an index (a blocked one does not).
        if (ok) effectIndex = next
        Log.d { "[ControlManager] FF0A TX ok=$ok cmdIndex=${frame[5].toInt() and 0xFF} effectIndex=$next raw : ${frame.toHex()}" }
        return ok
    }
}
