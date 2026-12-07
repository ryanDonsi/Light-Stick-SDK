package com.lightstick.internal.ble

import android.Manifest
import android.bluetooth.BluetoothGattCharacteristic
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.annotation.RequiresPermission
import com.lightstick.internal.util.Log

/**
 * Sends raw GroupSetup frames (Glowsync group mapping spec v2.0, msgType=GROUP_SETUP) to FF02.
 *
 * Unlike [LedControlManager], writes here bypass the msgType rewrite and coalescing: a
 * GroupSetup frame's msgType must survive unmodified — which [LedControlManager] would
 * otherwise stamp back to EFFECT — and must not be silently replaced by a later coalesced
 * write while the organizer moves quickly between groups.
 *
 * Group *control* (msgType=EFFECT + `groupMask`, see `Group` in the public
 * module) is just an ordinary effect payload and goes through [LedControlManager] like any
 * other `Device.sendEffect` call — this class is only ever reached via
 * `Device.sendGroupSetting`.
 *
 * ### Burst (loss protection)
 * GroupSetup is a WRITE_NO_RESPONSE broadcast and the wands send no ACK, so a single lost
 * frame used to leave some wands unassigned. Each [sendPayload] call therefore writes the
 * frame [BURST_COUNT] times, [BURST_INTERVAL_MS] apart (first one immediately). A new call
 * cancels the remaining repeats of the previous one, so a stale group is never sent after the
 * organizer taps a different group. There is no periodic resend beyond the burst — the app
 * resends by calling [sendPayload] again (e.g. every time the user taps a group).
 */
internal class GroupControlManager(
    private val gattClient: GattClient
) {

    private val handler = BleThread.handler

    /** Token for this manager's pending burst repeats (used with removeCallbacksAndMessages). */
    private val burstToken = Any()

    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendPayload(bytes20: ByteArray): Boolean {
        require(bytes20.size == 20) { "Group payload must be 20 bytes" }
        cancelBurst()
        val frame = bytes20.copyOf()
        val ok = write(frame, attempt = 1)
        if (ok) {
            for (attempt in 2..BURST_COUNT) {
                handler.postAtTime(
                    { runCatching { write(frame, attempt) } },
                    burstToken,
                    SystemClock.uptimeMillis() + BURST_INTERVAL_MS * (attempt - 1)
                )
            }
        }
        return ok
    }

    /** Drops any pending burst repeats (new group selected, or the session is closing). */
    fun cancelBurst() {
        handler.removeCallbacksAndMessages(burstToken)
    }

    /** Called from session cleanup. */
    fun close() {
        cancelBurst()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun write(frame: ByteArray, attempt: Int): Boolean {
        Log.d { "[GroupControlManager] FF02 TX GroupSetup raw ($attempt/$BURST_COUNT): ${frame.toHex()}" }
        return gattClient.writeCharacteristic(
            serviceUuid = UuidConstants.LCS_SERVICE,
            charUuid = UuidConstants.LCS_PAYLOAD,
            data = frame,
            writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
            replaceIfSameKey = false,
            coalesceKey = null
        )
    }

    private fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it) }

    internal companion object {
        /** Frames written per [sendPayload] call (1 immediate + repeats). */
        const val BURST_COUNT = 3

        /** Spacing between burst frames (recommended 100–200ms). */
        const val BURST_INTERVAL_MS = 150L
    }
}
