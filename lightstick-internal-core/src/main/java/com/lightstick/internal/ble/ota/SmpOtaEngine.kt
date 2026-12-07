package com.lightstick.internal.ble.ota

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.annotation.RequiresPermission
import com.lightstick.internal.util.Log
import io.runtime.mcumgr.ble.McuMgrBleTransport
import io.runtime.mcumgr.dfu.FirmwareUpgradeCallback
import io.runtime.mcumgr.dfu.FirmwareUpgradeController
import io.runtime.mcumgr.dfu.mcuboot.FirmwareUpgradeManager
import io.runtime.mcumgr.exception.McuMgrException
import io.runtime.mcumgr.image.McuMgrImage
import io.runtime.mcumgr.managers.ImageManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * True if `mcumgr-ble` is on the app's classpath. Top-level (not in [SmpOtaEngine]) so checking
 * never loads a class that references the library.
 */
internal fun isSmpLibraryAvailable(): Boolean = runCatching {
    Class.forName("io.runtime.mcumgr.ble.McuMgrBleTransport")
    Class.forName("io.runtime.mcumgr.dfu.mcuboot.FirmwareUpgradeManager")
}.isSuccess

/**
 * Relay (RL) / repeater (RP) firmware update over MCUboot + SMP (BLE protocol v2.3 §4.9), using
 * Nordic's `mcumgr-ble` library.
 *
 * **The app must add `no.nordicsemi.android:mcumgr-ble:2.2.1` itself** (the SDK only compiles
 * against it, see [isSmpLibraryAvailable]). This class is the only one that references the
 * library; create it only after [isSmpLibraryAvailable] returned true.
 *
 * Flow (§4.9.4, §4.9.5):
 *  1. The caller has already closed the SDK's own GATT connection — the device accepts one
 *     BLE connection at a time and the library opens its own.
 *  2. Upload the signed image in **TEST_ONLY** mode (never the library default CONFIRM_ONLY,
 *     which has no rollback). The library ends after asking the device to reboot.
 *  3. Completion check, done here because "library success" does not mean the new image is
 *     running: reconnect (retry up to [RECONNECT_TIMEOUT_MS]) → slot 0 must be the new image
 *     (hash, or version if the hash is unavailable); the old image means the device rolled back →
 *     slot 0 must become `confirmed` (the firmware confirms itself ~30 s after boot); still not
 *     confirmed [CONFIRM_TIMEOUT_MS] after reconnecting → failure.
 */
internal class SmpOtaEngine(
    private val context: Context,
    private val mac: String
) {
    companion object {
        private const val TAG = "SmpOta"
        private const val UPLOAD_PROGRESS_MAX = 95
        private const val REBOOT_GRACE_MS = 3_000L
        const val RECONNECT_TIMEOUT_MS = 60_000L
        const val CONFIRM_TIMEOUT_MS = 90_000L
        private const val RETRY_INTERVAL_MS = 2_000L
        private const val POLL_INTERVAL_MS = 5_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(OtaState.IDLE)
    val state: StateFlow<OtaState> get() = _state

    @Volatile private var transport: McuMgrBleTransport? = null
    @Volatile private var dfu: FirmwareUpgradeManager? = null
    @Volatile private var verifyJob: Job? = null
    @Volatile private var resultCallback: ((Result<Unit>) -> Unit)? = null
    private val finished = AtomicBoolean(false)

    val isRunning: Boolean get() = !finished.get() && resultCallback != null

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun start(
        firmware: ByteArray,
        onProgress: (Int) -> Unit,
        onFinished: (Result<Unit>) -> Unit
    ) {
        resultCallback = onFinished
        _state.value = OtaState.PREPARE

        val expected = try {
            SmpImage.version(firmware)
        } catch (e: IllegalArgumentException) {
            finish(Result.failure(e)); return
        }
        val newHash: ByteArray? = runCatching { McuMgrImage.fromBytes(firmware).hash }.getOrNull()

        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        val device = runCatching { adapter?.getRemoteDevice(mac) }.getOrNull()
            ?: run { finish(Result.failure(IllegalStateException("Bluetooth unavailable for $mac"))); return }

        val t = McuMgrBleTransport(context, device)
        transport = t
        val manager = FirmwareUpgradeManager(t)
        dfu = manager
        manager.setCallbackOnUiThread(false)
        manager.setMode(FirmwareUpgradeManager.Mode.TEST_ONLY)
        manager.setFirmwareUpgradeCallback(object : FirmwareUpgradeCallback<FirmwareUpgradeManager.State> {
            override fun onUpgradeStarted(controller: FirmwareUpgradeController) {
                Log.i("[$TAG] [$mac] upload start, image $expected (${firmware.size} B), mode TEST_ONLY")
            }

            override fun onStateChanged(prevState: FirmwareUpgradeManager.State, newState: FirmwareUpgradeManager.State) {
                Log.d { "[$TAG] [$mac] $prevState -> $newState" }
                if (newState == FirmwareUpgradeManager.State.UPLOAD) _state.value = OtaState.TRANSFER
            }

            override fun onUploadProgressChanged(bytesSent: Int, imageSize: Int, timestamp: Long) {
                if (imageSize > 0) onProgress((bytesSent.toLong() * UPLOAD_PROGRESS_MAX / imageSize).toInt())
            }

            override fun onUpgradeCompleted() {
                Log.i("[$TAG] [$mac] upload done, device rebooting into test image — verifying")
                onProgress(UPLOAD_PROGRESS_MAX)
                verifyJob = scope.launch { verify(expected, newHash, onProgress) }
            }

            override fun onUpgradeFailed(state: FirmwareUpgradeManager.State, error: McuMgrException) {
                finish(Result.failure(IllegalStateException("SMP update failed during $state: ${error.message}", error)))
            }

            override fun onUpgradeCanceled(state: FirmwareUpgradeManager.State) {
                finish(Result.failure(IllegalStateException("SMP update aborted during $state")), aborted = true)
            }
        })
        try {
            manager.start(firmware, FirmwareUpgradeManager.Settings.Builder().build())
        } catch (e: McuMgrException) {
            finish(Result.failure(IllegalArgumentException("Invalid MCUboot image: ${e.message}", e)))
        }
    }

    /** Step 3 of the class doc. Runs on [scope]; blocking SMP calls are fine on Dispatchers.IO. */
    private suspend fun verify(expected: SmpImage.Version, newHash: ByteArray?, onProgress: (Int) -> Unit) {
        _state.value = OtaState.VERIFY
        val t = transport ?: return
        val images = ImageManager(t)
        val started = System.currentTimeMillis()
        var backAt: Long? = null
        delay(REBOOT_GRACE_MS)
        while (scope.isActive && !finished.get()) {
            val now = System.currentTimeMillis()
            val slot0 = try {
                images.list().images?.firstOrNull { it.image == 0 && it.slot == 0 }
            } catch (e: McuMgrException) {
                Log.d { "[$TAG] [$mac] image list failed (${e.message}), retrying" }
                null
            }
            if (slot0 == null) {
                if (backAt == null && now - started > RECONNECT_TIMEOUT_MS) {
                    finish(Result.failure(IllegalStateException("Device did not come back within ${RECONNECT_TIMEOUT_MS / 1000} s after reboot")))
                    return
                }
                if (backAt != null && now - backAt > CONFIRM_TIMEOUT_MS) {
                    finish(Result.failure(IllegalStateException("Lost the device while waiting for image confirmation")))
                    return
                }
                delay(RETRY_INTERVAL_MS); continue
            }
            if (backAt == null) backAt = now

            val isNew = if (newHash != null && slot0.hash != null) slot0.hash.contentEquals(newHash)
                        else SmpImage.parseSlotVersion(slot0.version) == expected
            if (!isNew) {
                finish(Result.failure(IllegalStateException(
                    "Device rolled back: slot 0 runs ${slot0.version}, expected $expected")))
                return
            }
            if (slot0.confirmed) {
                Log.i("[$TAG] [$mac] new image $expected running and confirmed")
                onProgress(100)
                finish(Result.success(Unit))
                return
            }
            if (now - backAt > CONFIRM_TIMEOUT_MS) {
                finish(Result.failure(IllegalStateException(
                    "New image $expected was not confirmed within ${CONFIRM_TIMEOUT_MS / 1000} s (it will roll back on next reset)")))
                return
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    fun abort() {
        if (finished.get()) return
        val m = dfu
        if (m != null && m.isInProgress) {
            runCatching { m.cancel() }   // -> onUpgradeCanceled -> finish
        } else {
            verifyJob?.cancel()
            finish(Result.failure(IllegalStateException("SMP update aborted")), aborted = true)
        }
    }

    private fun finish(result: Result<Unit>, aborted: Boolean = false) {
        if (!finished.compareAndSet(false, true)) return
        _state.value = when {
            result.isSuccess -> OtaState.COMPLETE
            aborted -> OtaState.ABORTED
            else -> OtaState.ERROR
        }
        result.exceptionOrNull()?.let { Log.e("[$TAG] [$mac] ${it.message}") }
        runCatching { transport?.release() }
        transport = null
        dfu = null
        val cb = resultCallback
        resultCallback = null
        scope.cancel()
        cb?.invoke(result)
    }
}
