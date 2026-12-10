package com.lightstick.device

import android.Manifest
import android.os.Parcelable
import androidx.annotation.MainThread
import androidx.annotation.RequiresPermission
import com.lightstick.MainThreadCallbacks
import com.lightstick.device.DeviceInfo
import com.lightstick.control.ControlCmd
import com.lightstick.game.GameCmd
import com.lightstick.game.GameMode
import com.lightstick.game.GameResult
import com.lightstick.internal.api.Facade
import com.lightstick.ota.OtaManager
import com.lightstick.ota.OtaType
import com.lightstick.types.Color
import com.lightstick.types.Colors
import com.lightstick.types.EffectType
import com.lightstick.types.Group
import com.lightstick.types.GroupPalette
import com.lightstick.types.LSEffectPayload
import com.lightstick.types.MsgType
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.parcelize.Parcelize

/**
 * Public representation of a LightStick BLE device.
 *
 * This parcelable DTO represents both scanned and bonded devices and exposes
 * high-level, device-scoped operations such as connecting, reading device info,
 * controlling LEDs, OTA, and registering event rules.
 *
 * API principles:
 *  - Methods return `Boolean` meaning **"request was submitted to the BLE stack"**, NOT
 *    "the operation succeeded on the device". A `true` return only guarantees the command
 *    was enqueued; actual BLE write success is not confirmed at this layer.
 *  - Success/failure data is delivered via `Result<T>` callback when applicable.
 *  - No `onError` side-channel: failures are surfaced through `Result.failure(...)`
 *    (or simply by `false` when the request could not be submitted, e.g. device not connected).
 *
 * @property mac  Bluetooth MAC address of the device.
 * @property name Device name (nullable, may vary per scan).
 * @property rssi Last known signal strength (RSSI), nullable for bonded entries.
 *
 * @since 1.0.0
 */
@Parcelize
data class Device(
    val mac: String,
    val name: String? = null,
    val rssi: Int? = null
) : Parcelable {

    // ------------------------------------------------------------------------
    // Connect / Disconnect
    // ------------------------------------------------------------------------

    /**
     * Connects to this device.
     *
     * After a successful connection, you can use all Device methods like
     * [sendColor], [sendEffect], [playTimeline], [updatePlaybackPosition], etc.
     *
     * @param onConnected Invoked on successful connection.
     * @param onFailed    Invoked with the encountered [Throwable] on failure.
     * @param onDeviceInfo Optional callback for device information (name, model, firmware, battery, etc.).
     *                     If provided, device info will be fetched automatically after connection.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     *
     * @sample
     * ```kotlin
     * // Basic connection with animation
     * device.connect(
     *     onConnected = {
     *         device.sendEffect(LSEffectPayload.Effects.blink(color = Colors.GREEN, period = 3))
     *     },
     *     onFailed = { error ->
     *         Log.e(TAG, "Connect failed: ${error.message}")
     *     }
     * )
     *
     * // Connection with device info
     * device.connect(
     *     onConnected = {
     *         device.sendColor(Colors.GREEN, transition = 10)
     *     },
     *     onDeviceInfo = { info ->
     *         // DeviceInfo 활용
     *         Log.d(TAG, "Connected to ${info.modelName}")
     *         Log.d(TAG, "Battery: ${info.batteryLevel}%")
     *     }
     * )
     * ```
     */
    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun connect(
        onConnected: () -> Unit = {},
        onFailed: (Throwable) -> Unit = {},
        onDeviceInfo: ((DeviceInfo) -> Unit)? = null
    ) {
        Facade.connect(
            mac = mac,
            onConnected = MainThreadCallbacks.wrap {
                onConnected()

                // Facade는 DIS 읽기 성공/실패/타임아웃 여부와 관계없이
                // onConnected() 호출 직전에 updateDeviceInfo를 완료함.
                // 따라서 onDeviceInfo 콜백은 항상 발동이 보장됨.
                if (onDeviceInfo != null) {
                    val cached = Facade.getInternalDeviceInfo(mac)
                    if (cached != null) {
                        onDeviceInfo(TypeMappers.toPublic(cached))
                    }
                }
            },
            onFailed = MainThreadCallbacks.wrap { t: Throwable ->
                onFailed(if (t is Facade.BondMismatchFailure) BondMismatchException(mac, t.cause) else t)
            },
            // Connecting by MAC without a scan (e.g. auto-connect at app start): let the SDK's
            // name filter use this Device's name when the scan/BT cache has none (since 2.200.3).
            nameHint = name
        )
    }

    /**
     * Disconnects from this device.
     *
     * @return `true` if the disconnect request was submitted to the stack; `false` if an
     *         unexpected error prevented submission (e.g., internal state corruption).
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun disconnect(): Boolean {
        return try {
            Facade.disconnect(mac)
            true
        } catch (_: Throwable) {
            false
        }
    }

    // ------------------------------------------------------------------------
    // Bonding (system pairing)
    // ------------------------------------------------------------------------

    /**
     * Initiates system bonding (pairing) for THIS device.
     *
     * @param onDone   Invoked when the system reports bonded (or was already bonded).
     * @param onFailed Invoked with the encountered [Throwable] if bonding fails.
     *                 If `null`, bond failures are silently ignored.
     * @return `true` if the bond request was submitted to the system; `false` otherwise.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun bond(
        onDone: (() -> Unit)? = null,
        onFailed: ((Throwable) -> Unit)? = null
    ): Boolean {
        return try {
            Facade.ensureBond(
                mac = mac,
                onDone = MainThreadCallbacks.wrap { onDone?.invoke() },
                onFailed = MainThreadCallbacks.wrap { t: Throwable -> onFailed?.invoke(t) }
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Requests system unbond (remove pairing) for THIS device.
     *
     * @param onDone Invoked on success (when system confirms removal).
     * @return `true` if the unbond request was submitted; `false` otherwise.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun unbond(
        onDone: (() -> Unit)? = null
    ): Boolean {
        return try {
            Facade.removeBond(
                mac = mac,
                onResult = MainThreadCallbacks.wrap { result: Result<Unit> ->
                    result.onSuccess { onDone?.invoke() }
                }
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    // ------------------------------------------------------------------------
    // Connection / Bond state
    // ------------------------------------------------------------------------

    /**
     * Checks if this device currently has an active connection.
     *
     * @return `true` if connected; otherwise `false`.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun isConnected(): Boolean = Facade.isConnected(mac)

    /**
     * Checks if this device is system-bonded (paired).
     *
     * @return `true` if bonded; otherwise `false`.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun isBonded(): Boolean = Facade.isBonded(mac)

    // ------------------------------------------------------------------------
    // LED Control
    // ------------------------------------------------------------------------

    /**
     * Sends a 4-byte color packet [R, G, B, transition] to THIS device.
     *
     * @param color      Logical color (0..255 per channel).
     * @param transition Transition parameter, clamped to [0, 255].
     * @return `true` if the packet was enqueued to the BLE write queue; `false` if the
     *         device is not connected or an error prevented enqueuing. Does **not** indicate
     *         that the device received or applied the color.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendColor(
        color: Color,
        transition: Int
    ): Boolean {
        return try {
            if (!isConnected()) return false
            val t = transition.coerceIn(0, 255).toByte()
            Facade.sendColorTo(
                mac = mac,
                packet4 = byteArrayOf(color.r.toByte(), color.g.toByte(), color.b.toByte(), t)
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Sends a 20-byte effect payload to THIS device — including group-targeted control.
     * There is no separate group-control method: a group (or "everyone") target is just
     * [LSEffectPayload.groupMask] on an ordinary payload — see [Group] for the
     * `GRP1`..`GRP32` / `ALL_SINGLE` / `ALL_GROUPS` mask constants.
     *
     * Preempts whatever else is currently driving the LED: an in-progress [playEffects]
     * sequence is cancelled outright (call [playEffects] again to restart it), and an active
     * [playTimeline] is paused — its loaded data is kept, but [resumeTimeline] must be called
     * to resume dispatch. This pause happens on **every** call, even if the timeline was just
     * resumed a moment ago — so if you call this one or more times during playback,
     * [resumeTimeline] must be your last call afterward, or the timeline stays paused for good.
     * Calling this while no timeline is loaded has no effect on timeline state. Use
     * [isTimelineLoaded] beforehand if you need to know which case you're in.
     *
     * **effectIndex is NOT managed here** (the app's responsibility). Relays, BLE masters and
     * slave wands drop a frame whose 20 bytes are identical to the previous one, so to send the
     * same effect again — including re-lighting it after its `duration` expired — change
     * [LSEffectPayload.effectIndex] (0..255, wrapping) on every send. This SDK sends the payload
     * exactly as given and does not auto-increment it — timeline playback ([playTimeline]) does
     * not either: put a different effectIndex in consecutive identical frames. The same rule applies to group-targeted effects (`groupMask != 0`): with a
     * changed effectIndex the wand treats identical content as a new command.
     *
     * **duration** is also sent as given: a non-zero value turns the wand's LED off after
     * `duration x 10 ms` (use 10 or more; 1..9 expire imprecisely, and the firmware does not
     * correct them), and it applies to group-targeted effects too. A Control `PAUSE` (see
     * [sendControl]) stops that timer and `RESUME` restarts it from the full duration. Timeline
     * playback also sends each frame's duration as given (use 0 to hold until the next frame).
     *
     * If the wand is frozen by a Control `PAUSE`, a new effect sent here releases the pause and
     * plays immediately (last command wins).
     *
     * @param payload 20-byte structured effect payload.
     * @return `true` if the payload was enqueued to the BLE write queue; `false` if the
     *         device is not connected or an error prevented enqueuing.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     *
     * @sample
     * ```kotlin
     * // Group 1 + group 3 together, in one simultaneous packet.
     * device.sendEffect(
     *     LSEffectPayload(Group.GRP1 or Group.GRP3, EffectType.ON, Colors.WHITE)
     * )
     *
     * // "Wave" (파도타기): sequencing groups 1..N is the app's responsibility — send once
     * // per group, spaced by your own visual-pacing interval (recommended 200-1000ms).
     * for (groupId in 1..groupCount) {
     *     device.sendEffect(LSEffectPayload(1L shl (groupId - 1), EffectType.BLINK, Colors.WHITE))
     *     delay(waveIntervalMs)
     * }
     *
     * // Every connected lightstick, regardless of group assignment (groupMask omitted -> ALL_SINGLE).
     * device.sendEffect(LSEffectPayload(effectType = EffectType.OFF, color = Colors.WHITE))
     * ```
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendEffect(payload: LSEffectPayload): Boolean {
        return try {
            if (!isConnected()) return false
            Facade.sendEffectTo(mac = mac, bytes20 = payload.toByteArray())
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Plays a canned sequence of timestamped frames on THIS device, on the SDK's own clock —
     * no external position sync needed (contrast [playTimeline], which tracks an external music
     * position via [updatePlaybackPosition]). Runs once through and stops; call [stopEffects]
     * to cancel it mid-sequence.
     *
     * Each frame is (timestampMs, 20B payload).
     *
     * @param frames Ordered list of frames to play.
     * @return `true` if the stream was submitted; `false` otherwise.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun playEffects(frames: List<Pair<Long, ByteArray>>): Boolean {
        return try {
            if (!isConnected()) return false
            Facade.playEffects(mac = mac, frames = frames)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Cancels a [playEffects] sequence currently in progress. Has no effect on a timeline
     * started via [playTimeline] — use [stopTimeline] for that.
     *
     * @return `true` if the cancel was submitted; `false` otherwise.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun stopEffects(): Boolean {
        return try {
            if (!isConnected()) return false
            Facade.stopEffects(mac)
            true
        } catch (_: Throwable) {
            false
        }
    }

    // ------------------------------------------------------------------------
    // Timeline Playback (Music Sync)
    // ------------------------------------------------------------------------

    /**
     * Starts an EFX timeline on THIS device, optionally synced to an external music position
     * via [updatePlaybackPosition]. If [updatePlaybackPosition] is never called, the timeline
     * free-runs on the SDK's own clock from the moment this is called — contrast [playEffects],
     * which has no external sync, pause, or effectIndex-based resync, but sends with
     * nanosecond-precision per-frame timing and no dedup index.
     *
     * The SDK automatically:
     * - Pins every frame's msgType to EFFECT, so a frame accidentally built as Game/Group
     *   never collides with those message types during playback
     * - Sends each frame's effectIndex and duration exactly as given (the app manages them)
     * - Manages timeline state internally
     *
     * @param frames Timeline entries [(timestampMs, 20B payload), ...]
     * @return true if the request was submitted; false otherwise.
     * @throws SecurityException If BLUETOOTH_CONNECT permission is missing.
     *
     * @sample
     * ```kotlin
     * val efx = Efx.read(musicFile)
     * device.playTimeline(efx.body.toFrames())
     * ```
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun playTimeline(frames: List<Pair<Long, ByteArray>>): Boolean {
        return try {
            if (!isConnected()) return false
            Facade.playTimeline(mac, frames)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Updates the current music playback position.
     *
     * Call this periodically (recommended: every 100ms) with the current music position.
     * The SDK internally sends each effect at the precise timing.
     *
     * @param currentPositionMs Current position in milliseconds
     * @return true if the request was submitted; false otherwise.
     * @throws SecurityException If BLUETOOTH_CONNECT permission is missing.
     *
     * @sample
     * ```kotlin
     * // In your music player loop (every 100ms)
     * device.updatePlaybackPosition(player.currentPosition)
     * ```
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun updatePlaybackPosition(currentPositionMs: Long): Boolean {
        return try {
            if (!isConnected()) return false
            Facade.updatePlaybackPosition(mac, currentPositionMs)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Pauses effect transmission for the timeline started via [playTimeline]. Has no effect on
     * a [playEffects] sequence — see [stopEffects] for that.
     *
     * BLE transmission stops and the timeline's playback position is frozen at this instant —
     * it does not keep advancing with wall-clock time while paused, no matter how long the
     * pause lasts. [resumeTimeline] picks up from exactly that frozen position.
     *
     * **Control interlock (v2.2):** if the connected device exposes FF0A ([supportsControl]),
     * this also broadcasts a Control `PAUSE` (`groupMask = 0`, i.e. every wand), so the wand(s)
     * freeze on the current color instead of just continuing to show the last frame. The target
     * is fixed to *all* wands reachable through the relay/master — not only this device, and
     * not selectable by group (use [pauseShow] for that) — and a Control frame is not
     * acknowledged. Do not call this for transient notification effects: [sendEffect] already
     * suspends the timeline on the SDK side without any Control broadcast. If FF0A is missing
     * the Control write fails (logged) and only the SDK-side pause happens.
     *
     * Do not send timeline frames or other effects while paused: any new Effect on the wand
     * releases the Control pause (last command wins).
     *
     * @return true if the request was submitted; false otherwise.
     * @throws SecurityException If BLUETOOTH_CONNECT permission is missing.
     *
     * @sample
     * ```kotlin
     * // User toggles effects OFF
     * device.pauseTimeline()
     * ```
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun pauseTimeline(): Boolean {
        return try {
            if (!isConnected()) return false
            Facade.pauseTimeline(mac)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Resumes effect transmission for the timeline started via [playTimeline], after
     * [pauseTimeline] — or after [sendEffect] paused it, in which case call this once more
     * to resume (see [sendEffect]'s doc). Idempotent: a no-op if transmission is already on.
     *
     * Resumes exactly from the position [pauseTimeline] froze — no jump or skipped frames from time
     * spent paused. If the LED was left showing a one-shot [sendEffect] payload from during
     * the pause, this also immediately resends the current timeline frame so the device
     * doesn't wait for the next frame boundary to show the right thing again.
     *
     * **Control interlock (v2.2):** on a device that exposes FF0A ([supportsControl]), a Control
     * `RESUME` (`groupMask = 0`) is **always** sent first — even when there is no frame to resend
     * (timeline empty, or before the first frame). The wand restarts its last effect **from the
     * beginning** (not from where it froze). The `RESUME` is sent **once**: there is no ACK and no
     * automatic resend (the app may resend with [resumeShow], which is idempotent). Its animation
     * phase can differ from the timeline position; a wand that is not paused ignores `RESUME`, e.g. when a `sendEffect`
     * during the pause already released it. The optional frame resend described above follows
     * the `RESUME`.
     *
     * @return true if the request was submitted; false otherwise.
     * @throws SecurityException If BLUETOOTH_CONNECT permission is missing.
     *
     * @sample
     * ```kotlin
     * // User toggles effects ON
     * device.resumeTimeline()
     * ```
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun resumeTimeline(): Boolean {
        return try {
            if (!isConnected()) return false
            Facade.resumeTimeline(mac)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Stops the timeline started via [playTimeline]: halts playback and clears the loaded
     * data. Has no effect on a [playEffects] sequence — see [stopEffects] for that.
     *
     * To restart, call [playTimeline] again.
     *
     * @return true if the request was submitted; false otherwise.
     * @throws SecurityException If BLUETOOTH_CONNECT permission is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun stopTimeline(): Boolean {
        return try {
            if (!isConnected()) return false
            Facade.stopTimeline(mac)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Checks if timeline is loaded and effects are currently being transmitted.
     *
     * @return true if playing, false otherwise.
     * @throws SecurityException If BLUETOOTH_CONNECT permission is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun isTimelinePlaying(): Boolean {
        return try {
            if (!isConnected()) return false
            Facade.isTimelinePlaying(mac)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Checks if a timeline is loaded, regardless of whether transmission is currently
     * paused or active. Unlike [isTimelinePlaying], this stays `true` while paused — including
     * a pause caused by calling [sendEffect] during playback — so it can tell you whether
     * [resumeTimeline] is the right call.
     *
     * @return true if a timeline is loaded, false otherwise.
     * @throws SecurityException If BLUETOOTH_CONNECT permission is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun isTimelineLoaded(): Boolean {
        return try {
            if (!isConnected()) return false
            Facade.isTimelineLoaded(mac)
        } catch (_: Throwable) {
            false
        }
    }

    // ------------------------------------------------------------------------
    // MTU Negotiation
    // ------------------------------------------------------------------------

    /**
     * Requests MTU negotiation with THIS device.
     *
     * The request goes through the device's GATT command queue, so it never collides with a read
     * or write in flight.
     *
     * @param preferred Preferred MTU value.
     * @param onResult Optional: the negotiated MTU, or a failure (rejected, disconnected, or no
     *        answer within the command timeout). Called on the main thread.
     * @return `true` if the request was submitted; `false` otherwise.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    @JvmOverloads
    fun requestMtu(preferred: Int, onResult: ((Result<Int>) -> Unit)? = null): Boolean {
        return try {
            if (!isConnected()) return false
            Facade.requestMtu(mac, preferred, MainThreadCallbacks.wrap { result: Result<Int> -> onResult?.invoke(result) })
            true
        } catch (_: Throwable) {
            false
        }
    }

    // ------------------------------------------------------------------------
    // Device Information
    // ------------------------------------------------------------------------

    /**
     * Reads DIS 2A00: Device Name from THIS device.
     *
     * @param onResult Called with `Result.success(name)` or `Result.failure(cause)`.
     * @return `true` if the read request was submitted; `false` otherwise.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readDeviceName(onResult: (Result<String>) -> Unit): Boolean =
        submitReadWithResult({ cb -> Facade.readDeviceName(mac, cb) }, onResult)

    /**
     * Reads DIS 2A24: Model Number from THIS device.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readModelNumber(onResult: (Result<String>) -> Unit): Boolean =
        submitReadWithResult({ cb -> Facade.readModelNumber(mac, cb) }, onResult)

    /**
     * Reads DIS 2A26: Firmware Revision from THIS device.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readFirmwareRevision(onResult: (Result<String>) -> Unit): Boolean =
        submitReadWithResult({ cb -> Facade.readFirmwareRevision(mac, cb) }, onResult)

    /**
     * Reads DIS 2A29: Manufacturer Name from THIS device.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readManufacturer(onResult: (Result<String>) -> Unit): Boolean =
        submitReadWithResult({ cb -> Facade.readManufacturer(mac, cb) }, onResult)

    /**
     * Reads custom MAC Address characteristic from THIS device.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readMacAddress(onResult: (Result<String>) -> Unit): Boolean =
        submitReadWithResult({ cb -> Facade.readMacAddress(mac, cb) }, onResult)

    /**
     * Returns `true` if this device exposes the BAS Battery Level characteristic (0x2A19).
     *
     * Must be called after a successful [connect] (service discovery complete).
     * Returns `false` if the device is not connected or the characteristic is absent.
     * Use this to guard [readBattery] calls and battery monitoring UI.
     *
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun supportsBattery(): Boolean = Facade.supportsBattery(mac)

    /**
     * Reads BAS 2A19: Battery Level (0..100) from THIS device.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readBattery(onResult: (Result<Int>) -> Unit): Boolean =
        submitReadWithResult({ cb -> Facade.readBattery(mac, cb) }, onResult)

    /**
     * Returns `true` if this device's firmware exposes the FF06 Device Mode characteristic
     * under LCS_SERVICE (spec v2.8 §2.1).
     *
     * Must be called after a successful [connect] (service discovery complete).
     * Returns `false` if the device is not connected or the characteristic is absent.
     * Use this to guard [readDeviceMode] calls.
     *
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun supportsDeviceMode(): Boolean = Facade.supportsDeviceMode(mac)

    /**
     * Reads FF06: this device's current operating mode from THIS device.
     *
     * Per spec, apps should read this once right after connecting and disable group-control
     * and [com.lightstick.game.GameMode.TEAM_SIMULTANEOUS] (Mode 4) menus when the result is
     * [DeviceMode.BLE].
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readDeviceMode(onResult: (Result<DeviceMode>) -> Unit): Boolean =
        submitReadWithResult(
            { cb -> Facade.readDeviceMode(mac, cb) },
            { result -> onResult(result.mapCatching { DeviceMode.fromValue(it) ?: error("Unknown device mode value: $it") }) }
        )

    /**
     * Returns `true` if this device exposes the FF09 Broadcasting characteristic
     * (BLE protocol v2.1 §2.5). Only BLE-mode wands ([DeviceMode.BLE]) have it; relays do not,
     * so call this (or check [readDeviceMode]) before [readBroadcasting] / [setBroadcasting].
     *
     * Wands bonded with older firmware may need a GATT cache refresh to expose FF09 — the SDK
     * refreshes the cache automatically when connecting to a bonded device.
     *
     * @since 2.1.0
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun supportsBroadcasting(): Boolean = Facade.supportsBroadcasting(mac)

    /**
     * Reads FF09: whether a BLE-mode master wand relays Effect/GroupSetup frames to nearby wands
     * (`true`, the default) or only reacts itself (`false`).
     *
     * @since 2.1.0
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readBroadcasting(onResult: (Result<Boolean>) -> Unit): Boolean =
        submitReadWithResult({ cb -> Facade.readBroadcasting(mac, cb) }, onResult)

    /**
     * Writes FF09 (Write With Response): `true` = relay effects to nearby wands (default),
     * `false` = only the connected wand reacts.
     *
     * The wand resets this to `true` on every new connection, so call it again after each
     * connect if you need `false`. Applies to FF02 (Effect/GroupSetup) only — game commands
     * (FF03) are always relayed. Only use on BLE-mode wands; returns `false` if the device is
     * not connected or has no FF09 (e.g. a relay).
     *
     * @since 2.1.0
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun setBroadcasting(enabled: Boolean): Boolean =
        try { isConnected() && Facade.setBroadcasting(mac, enabled) } catch (_: Throwable) { false }

    // ------------------------------------------------------------------------
    // Control (FF0A, BLE protocol v2.2 §2.6)
    // ------------------------------------------------------------------------

    /**
     * Returns `true` if this device exposes the FF0A Control characteristic (relay or BLE-mode
     * master wand; all relays and wands are expected to run firmware >= 2.200).
     *
     * @since 2.200.0
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun supportsControl(): Boolean = Facade.supportsControl(mac)

    /**
     * Sends a show-control command (FF0A, Write With Response). With a relay connected it is
     * broadcast over 802.15.4; with a BLE-mode master it is also advertised to nearby wands
     * regardless of the FF09 setting. There is no ACK in protocol v2.2.
     *
     * The frame's effectIndex is advanced automatically on every call, so resending the same
     * command is not discarded as a duplicate; commands are idempotent on the wand side.
     *
     * **Prerequisite.** Every relay and wand must run firmware >= 2.200 (older wands would read
     * the frame as an Effect). The SDK only checks the connection and that FF0A exists, not
     * firmware versions.
     *
     * @param cmd Control command. **[ControlCmd.SYSTEM_OFF] cannot be undone remotely — the app
     *        must obtain user confirmation (UI) before calling; the SDK does not ask.**
     * @param groupMask Target: [Group.ALL_SINGLE] (0, default) = every wand, [Group.ALL_GROUPS] =
     *        every wand that has a group, or `GRPn` bits OR'd together. Ungrouped wands ignore
     *        a non-zero mask. SHOW_EXIT should use 0.
     * @return `true` if enqueued; `false` if not connected or FF0A is absent.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     * @since 2.200.0
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendControl(cmd: ControlCmd, groupMask: Long = Group.ALL_SINGLE): Boolean {
        require(groupMask in 0L..0xFFFFFFFFL) { "groupMask must be within 0..0xFFFFFFFF" }
        return try {
            isConnected() && Facade.sendControl(mac, cmd.cmdIndex, groupMask)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * [ControlCmd.SHOW_ENTER] shortcut. **Unused since protocol v2.3** (wands ignore it; buttons
     * lock automatically when a payload is applied). @since 2.200.0
     */
    @Deprecated("Protocol v2.3 wands ignore SHOW_ENTER; buttons lock automatically when a payload is applied.")
    @Suppress("DEPRECATION")
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun showEnter(): Boolean = sendControl(ControlCmd.SHOW_ENTER)

    /** [ControlCmd.SHOW_EXIT] shortcut — unlock (v2.3: LOCKED → IDLE). @since 2.200.0 */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun showExit(): Boolean = sendControl(ControlCmd.SHOW_EXIT)

    /** [ControlCmd.PAUSE] shortcut. @since 2.200.0 */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun pauseShow(groupMask: Long = Group.ALL_SINGLE): Boolean = sendControl(ControlCmd.PAUSE, groupMask)

    /** [ControlCmd.RESUME] shortcut (restarts the last effect from the beginning). @since 2.200.0 */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun resumeShow(groupMask: Long = Group.ALL_SINGLE): Boolean = sendControl(ControlCmd.RESUME, groupMask)

    /**
     * [ControlCmd.SYSTEM_OFF] shortcut. **Irreversible remotely** — confirm with the user first.
     * @since 2.200.0
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun systemOff(groupMask: Long = Group.ALL_SINGLE): Boolean = sendControl(ControlCmd.SYSTEM_OFF, groupMask)

    // ============================================================================================
    // RF channel / PAN (protocol v2.3 §2.7, §2.9)
    // ============================================================================================

    /**
     * Device kind from the name suffix (§2.8.1): "… RL" relay, "… RP" repeater, "…GL"/"…LS" wand.
     * Uses this object's [name], or the name the SDK last saw for [mac].
     * @since 2.300.3
     */
    val kind: DeviceKind
        get() = DeviceKind.fromName(name ?: runCatching { Facade.getCachedDeviceName(mac) }.getOrNull())

    /**
     * True if this device exposes FF05 RF Config (relay, repeater, or a v2.3 wand in BLE mode).
     * @since 2.300.2
     */
    fun isRfConfigSupported(): Boolean = runCatching { Facade.isRfConfigSupported(mac) }.getOrDefault(false)

    /**
     * True if FF05 can be written: [isRfConfigSupported] and, for a wand, firmware 2.3.0 or later
     * (older wands expose FF05 read-only, §2.9). An unknown firmware version is allowed.
     * @since 2.300.3
     */
    fun canWriteRfConfig(): Boolean = isRfConfigSupported() && !isWandBeforeV23()

    private fun isWandBeforeV23(): Boolean {
        if (kind != DeviceKind.WAND) return false
        val fw = runCatching { Facade.getInternalDeviceInfo(mac)?.firmwareRevision }.getOrNull()
        val v = FirmwareVersion.parse(fw) ?: return false
        return v < FirmwareVersion.PROTOCOL_2_3
    }

    /**
     * Reads this device's RF channel / PAN from FF05. FF05 needs a bonded link (§2.9.2): if the
     * device refuses, the SDK pairs (the system pairing dialog may appear) and retries once.
     * Failures are [RfConfigException] — [RfConfigError.PAIRING_FAILED] or
     * [RfConfigError.BOND_MISMATCH] when pairing did not work.
     * @since 2.300.2
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readRfConfig(onResult: (Result<RfConfig>) -> Unit) {
        val cb = MainThreadCallbacks.wrap(onResult)
        try {
            Facade.readRfConfig(mac) { r -> cb(r.toRfConfigResult()) }
        } catch (t: Throwable) {
            cb(Result.failure(RfConfigException(RfConfigError.OTHER, t.message ?: "readRfConfig failed", t)))
        }
    }

    /**
     * Writes [config] to FF05 and reads it back; succeeds only when the read-back matches.
     * Relay / repeater apply it at once (their BLE link stays up); a wand stores it and applies it
     * at its next RF-mode boot. Refused while an RF broadcast runs through this device, and on a
     * wand older than 2.3.0 ([RfConfigError.FIRMWARE_TOO_OLD]). Pairs and retries like [readRfConfig].
     * @since 2.300.2
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun writeRfConfig(config: RfConfig, onResult: (Result<RfConfig>) -> Unit) {
        val cb = MainThreadCallbacks.wrap(onResult)
        if (isWandBeforeV23()) {
            cb(Result.failure(RfConfigException(RfConfigError.FIRMWARE_TOO_OLD, "Wand firmware older than 2.3.0: FF05 is read-only")))
            return
        }
        try {
            Facade.writeRfConfig(mac, config.channel, config.panId) { r -> cb(r.toRfConfigResult()) }
        } catch (t: Throwable) {
            cb(Result.failure(RfConfigException(RfConfigError.OTHER, t.message ?: "writeRfConfig failed", t)))
        }
    }

    /**
     * Starts the RF_CONFIG_ANNOUNCE broadcast (FF0A cmdIndex 6) through this **relay**: wands on
     * the relay's current channel blink and move to [config] when their button is pressed
     * (§2.7). The SDK resends every [periodMs] with one sessionId and a new effectIndex each time.
     *
     * While it runs, every other payload / control / game write to this device is refused and a
     * running timeline or effect sequence is stopped (any other payload would release the waiting
     * wands). Keep the app in the foreground: the broadcast is sent by the phone.
     *
     * End it with [finishRfConfigBroadcast] or [cancelRfConfigBroadcast]; it also ends by itself
     * after [windowMs] (TIMED_OUT). Either way only ANNOUNCE stops: the relay keeps its channel.
     * The app then asks the operator whether to continue (§2.7.7 steps 6-8) and, if so, moves
     * this relay with [writeRfConfig] and sends [sendRfConfigConfirmEffect]. CANCEL is sent only
     * on [cancelRfConfigBroadcast]. Repeaters are not changed — set them with [writeRfConfig].
     *
     * @return false if it could not start (not connected, no FF0A / FF05, a repeater, or already
     *         broadcasting).
     * @since 2.300.2
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun startRfConfigBroadcast(
        config: RfConfig,
        windowMs: Long = RF_BROADCAST_WINDOW_MS,
        periodMs: Long = RF_BROADCAST_PERIOD_MS,
        onUpdate: (RfBroadcastStatus) -> Unit
    ): Boolean {
        val cb = MainThreadCallbacks.wrap(onUpdate)
        return try {
            Facade.startRfConfigBroadcast(mac, config.channel, config.panId, windowMs, periodMs) { state, session, remaining, sent, err ->
                cb(RfBroadcastStatus(
                    state = RfBroadcastStatus.State.values()[state],
                    sessionId = session,
                    remainingMs = remaining,
                    sentCount = sent,
                    error = if (err >= 0) rfErrorOf(err) else null,
                    target = config
                ))
            } != 0
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Ends the broadcast normally: ANNOUNCE stops (no CANCEL — wands that were not pressed release
     * by themselves 5 s later) and other payloads are allowed again. The relay is not changed:
     * call [writeRfConfig] after the operator agrees. The end arrives through `onUpdate`.
     * @since 2.300.2
     */
    fun finishRfConfigBroadcast(): Boolean = runCatching { Facade.finishRfConfigBroadcast(mac) }.getOrDefault(false)

    /**
     * Sends the reach-check effect after a channel change (§2.7.7 step 8): white blink for 1 s
     * ([RF_CONFIRM_EFFECT]). Wands that moved with the relay blink; the app should ask the
     * operator before sending it. Refused while a broadcast is still running.
     * @since 2.300.3
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendRfConfigConfirmEffect(): Boolean {
        if (isRfConfigBroadcasting()) return false
        val payload = RF_CONFIRM_EFFECT.copy(effectIndex = rfConfirmEffectIndex.updateAndGet { (it + 1) and 0xFF })
        return sendEffect(payload)
    }

    /**
     * Aborts the broadcast: sends RF_CONFIG_CANCEL 3 times so waiting wands stop at once without
     * moving. @since 2.300.2
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun cancelRfConfigBroadcast(): Boolean = runCatching { Facade.cancelRfConfigBroadcast(mac) }.getOrDefault(false)

    /** True while an RF broadcast runs through this device. @since 2.300.2 */
    fun isRfConfigBroadcasting(): Boolean = runCatching { Facade.isRfConfigBroadcasting(mac) }.getOrDefault(false)

    // ------------------------------------------------------------------------
    // GATT command queue diagnostics
    // ------------------------------------------------------------------------

    /**
     * Returns the counters of THIS device's GATT command queue — how many commands wait, the peak,
     * and how many were **dropped** on overflow — so the values set with
     * `LSBluetooth.setCommandIntervalMs` / `setCommandQueueSize` can be tuned against real
     * traffic. A non-zero [CommandQueueStats.dropped] means commands were lost (see its doc).
     *
     * The numbers are cheap to read and safe from any thread, but only approximately consistent
     * with each other (the queue keeps running while they are read). Meant for debug UI / logs.
     *
     * @return the counters, or `null` if the device is not connected.
     * @since 2.200.0
     */
    fun getCommandQueueStats(): CommandQueueStats? =
        try {
            if (!isConnected()) null
            else Facade.commandQueueStats(mac)?.let {
                CommandQueueStats(it.pending, it.peakPending, it.dropped, it.replaced, it.executed, it.timedOut)
            }
        } catch (_: Throwable) {
            null
        }

    /**
     * Zeroes the counters returned by [getCommandQueueStats] (the pending commands themselves are
     * not touched; [CommandQueueStats.peakPending] restarts from the current pending count).
     *
     * @return `false` if the device is not connected.
     * @since 2.200.0
     */
    fun resetCommandQueueStats(): Boolean =
        try { isConnected() && Facade.resetCommandQueueStats(mac) } catch (_: Throwable) { false }

    /**
     * Reads multiple device info fields in parallel and returns aggregated DeviceInfo.
     *
     * @param onResult Callback invoked once all reads have completed.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun fetchDeviceInfo(onResult: (DeviceInfo) -> Unit): Boolean {
        if (!isConnected()) return false

        var name: String? = null
        var model: String? = null
        var fw: String? = null
        var mfr: String? = null

        val total = 4
        val done = AtomicInteger(0)
        fun completeOne() {
            if (done.incrementAndGet() == total) {
                fun String?.realOrNull() = takeUnless { it.isNullOrBlank() || it == "Unknown" }
                val advName = this.name.realOrNull()
                    ?: Facade.getCachedDeviceName(mac).realOrNull()
                onResult(
                    DeviceInfo(
                        modelName = name.realOrNull(),
                        deviceName = advName,
                        modelNumber = model,
                        firmwareRevision = fw,
                        manufacturer = mfr,
                        macAddress = mac,
                        isConnected = true,
                        lastUpdated = System.currentTimeMillis()
                    )
                )
            }
        }

        readDeviceName { r ->
            r.onSuccess { name = it }
            completeOne()
        }
        readModelNumber { r ->
            r.onSuccess { model = it }
            completeOne()
        }
        readFirmwareRevision { r ->
            r.onSuccess { fw = it }
            completeOne()
        }
        readManufacturer { r ->
            r.onSuccess { mfr = it }
            completeOne()
        }

        return true
    }

    // ------------------------------------------------------------------------
    // OTA
    // ------------------------------------------------------------------------

    /**
     * Starts OTA on THIS device with the provided firmware image. See
     * [OtaManager.startOta] for the relay / repeater (SMP) flow — the SDK disconnects from this
     * device during an SMP update.
     *
     * @param firmware   Raw firmware bytes (wand: Telink .bin, relay/repeater: zephyr.signed.bin).
     * @param onProgress Optional progress callback (0..100).
     * @param onResult   Optional completion callback.
     * @return `true` if the OTA session was submitted; `false` otherwise.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun startOta(
        firmware: ByteArray,
        onProgress: ((Int) -> Unit)? = null,
        onResult: ((Result<Unit>) -> Unit)? = null
    ): Boolean = startOta(firmware, OtaType.AUTO, onProgress, onResult)

    /**
     * [startOta] with an explicit [otaType] ([OtaType.AUTO] picks from the device's GATT
     * services, which is what the overload without it does).
     *
     * @since 2.300.0
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun startOta(
        firmware: ByteArray,
        otaType: OtaType,
        onProgress: ((Int) -> Unit)? = null,
        onResult: ((Result<Unit>) -> Unit)? = null
    ): Boolean {
        return try {
            if (!isConnected()) return false
            OtaManager.startOta(
                device = this,
                firmwareBytes = firmware,
                otaType = otaType,
                onProgress = { p -> onProgress?.invoke(p.percent) },
                onResult = { r ->
                    if (onResult == null) return@startOta
                    if (r.ok) onResult(Result.success(Unit))
                    else onResult(Result.failure(IllegalStateException(r.message ?: "OTA failed")))
                }
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Aborts an ongoing OTA session on THIS device.
     *
     * @return `true` if the abort request was submitted; `false` otherwise.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun abortOta(): Boolean {
        return try {
            // An SMP (relay/repeater) update runs while the SDK itself is disconnected.
            if (!isConnected() && !OtaManager.isSmpUpdateInProgress(this)) return false
            OtaManager.abortOta(this)
            true
        } catch (_: Throwable) {
            false
        }
    }

    // ------------------------------------------------------------------------
    // Event API (device-scoped)
    // ------------------------------------------------------------------------

    // ------------------------------------------------------------------------
    // Game Mode
    // ------------------------------------------------------------------------

    /**
     * Returns `true` if this device's firmware exposes the game command (FF03) and
     * result notify (FF04) characteristics under LCS_SERVICE.
     *
     * Must be called after a successful [connect] (service discovery complete).
     * Returns `false` if the device is not connected or game characteristics are absent.
     *
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun supportsGameMode(): Boolean = Facade.supportsGameMode(mac)



    /**
     * Enables FF04 game result Notify. Sends no command by itself — pair with
     * [sendGameCmd]`(GameCmd.START, ...)` to actually start a game, or with
     * [sendGameCmd]`(GameCmd.TEAM_ASSIGN_END, ...)` to receive that command's aggregated
     * confirmation (Mode 4). [onResult] fires once per Notify; check [GameResult.cmdIndex] to
     * tell a real result ([GameResult.CMD_RESULT]) apart from a Mode 4 team-assignment
     * confirmation ([GameResult.CMD_TEAM_CONFIRM]).
     *
     * @param onResult Called for each [GameResult] Notify received from the relay.
     * @return `true` if the CCCD write was submitted; `false` if not connected.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun setNotifyGameResults(onResult: (GameResult) -> Unit): Boolean {
        return try {
            if (!isConnected()) return false
            Facade.subscribeGameResults(mac) { subIndex, cmdIndex, redScore, blueScore, totalCount, wandId ->
                val gameMode = GameMode.fromSubIndex(subIndex) ?: return@subscribeGameResults
                val result = GameResult(
                    mode       = gameMode,
                    cmdIndex   = cmdIndex,
                    redScore   = redScore,
                    blueScore  = blueScore,
                    totalCount = totalCount,
                    wandId     = wandId
                )
                MainThreadCallbacks.run { onResult(result) }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Sends a game command to FF03. Single entry point for every game command — which
     * parameters matter depends on [cmd]:
     * - [GameCmd.START]: [mode] + [level] (difficulty, or Mode 4 round count 1~3) + [option]
     *   (use [GAME_OPTION_RANDOM_TEAM] for Mode 3 random team, or Mode 4's per-round measure
     *   time in ms).
     * - [GameCmd.WINNER]: [mode] (Mode 1/2 only — [GameMode.TEAM_BATTLE] returns `false`) +
     *   [wandId].
     * - [GameCmd.TEAM_ASSIGN] / [GameCmd.TEAM_ASSIGN_END]: [level] as the team id (0=RED/1=BLUE);
     *   `mode` is ignored (always Mode 4).
     * - [GameCmd.STOP] / [GameCmd.CLEAR]: no extra params.
     *
     * Pass [onResult] to (re-)enable FF04 Notify before sending, exactly like the old
     * `startGame` did — harmless to pass on more than one call (e.g. every Mode 4 step), since
     * it just re-registers the same listener. Omit it on calls where the subscription from an
     * earlier [sendGameCmd] call (or a standalone [setNotifyGameResults]) is already active.
     *
     * Typical usage — single call, just like `startGame` before:
     * ```kotlin
     * device.sendGameCmd(GameCmd.START, mode = GameMode.SPEED_REACTION, level = GameLevel.NORMAL.value) { result ->
     *     if (result.cmdIndex == GameResult.CMD_RESULT && result.isWandIdValid && result.redScore == 5) {
     *         // wand result.wandId finished first
     *     }
     * }
     * ```
     * Mode 4 team assignment — subscribe once on the first call, reuse it after:
     * ```kotlin
     * device.sendGameCmd(GameCmd.TEAM_ASSIGN, level = 0) { result -> ... }  // RED starts, subscribes
     * // ... wands lock in as their buttons are pressed ...
     * device.sendGameCmd(GameCmd.TEAM_ASSIGN_END, level = 0)   // RED ends -> aggregated Notify
     * device.sendGameCmd(GameCmd.TEAM_ASSIGN, level = 1)       // BLUE starts
     * device.sendGameCmd(GameCmd.TEAM_ASSIGN_END, level = 1)   // BLUE ends -> aggregated Notify
     * device.sendGameCmd(GameCmd.START, mode = GameMode.TEAM_SIMULTANEOUS, level = 3, option = 5000)
     * ```
     *
     * @param cmd      Command to send.
     * @param mode     Game mode; required for [GameCmd.START] / [GameCmd.WINNER], ignored otherwise.
     * @param level    Meaning depends on [cmd] — see above. Default 0.
     * @param option   Meaning depends on [cmd] — see above. Default 0.
     * @param wandId   Winner's wand id; only used by [GameCmd.WINNER]. Default 0.
     * @param onResult If non-null, calls [setNotifyGameResults] with it before sending [cmd].
     * @return `true` if the command was enqueued; `false` if not connected, the Notify
     *         (re-)subscription failed, [GameCmd.WINNER] was requested for an unsupported mode,
     *         or an error prevented submission.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendGameCmd(
        cmd: GameCmd,
        mode: GameMode? = null,
        level: Int = 0,
        option: Int = 0,
        wandId: Int = 0,
        onResult: ((GameResult) -> Unit)? = null
    ): Boolean {
        if (cmd == GameCmd.WINNER && mode == GameMode.TEAM_BATTLE) return false
        return try {
            if (!isConnected()) return false
            if (onResult != null && !setNotifyGameResults(onResult)) return false
            when (cmd) {
                GameCmd.START -> Facade.sendGameReady(mac, mode?.subIndex ?: 0, level, option)
                GameCmd.STOP -> Facade.sendGameStop(mac)
                GameCmd.CLEAR -> Facade.sendGameClear(mac)
                GameCmd.WINNER -> Facade.sendGameWinner(mac, mode?.subIndex ?: 0, wandId)
                GameCmd.TEAM_ASSIGN -> Facade.sendGameTeamAssign(mac, level)
                GameCmd.TEAM_ASSIGN_END -> Facade.sendGameTeamAssignEnd(mac, level)
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Disables FF04 game result Notify without sending any command to the device.
     *
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun clearNotifyGameResults() {
        try {
            Facade.unsubscribeGameResults(mac)
        } catch (_: Throwable) { }
    }

    // ------------------------------------------------------------------------
    // Group Setting (Glowsync group mapping spec v2.0)
    // ------------------------------------------------------------------------

    /**
     * Broadcasts the **GroupSetup** ([MsgType.GROUP_SETUP]) "join group [groupId]" beacon while
     * the organizer holds the group screen open.
     *
     * This bypasses [sendEffect]'s timeline-stop / msgType-forcing behavior — required because
     * a GroupSetup frame's msgType must survive unmodified, which [sendEffect] would otherwise
     * stamp back to [MsgType.EFFECT]. Group *control* has no such requirement (it's an ordinary
     * [MsgType.EFFECT] frame with `groupMask` set) so it needs no separate method — just call
     * [sendEffect] like any other effect.
     *
     * Unassigned lightsticks blink [GroupPalette.colorFor] while this is being broadcast;
     * pressing the lightstick's button locks it to this group. There is no explicit "stop"
     * message — call this again with the next [groupId] when the organizer moves on.
     *
     * **Delivery (since 2.200.2):** each call writes the same frame 3 times, 150ms apart (the
     * first immediately), because GroupSetup is a no-response broadcast with no ACK from the
     * wands and a single frame can be lost. Calling this again — with the same or another
     * [groupId] — cancels the previous call's remaining repeats. There is no periodic resend
     * beyond that burst: call this every time the organizer taps a group (including the
     * group that is already selected) so a missed assignment can be recovered by tapping again.
     *
     * @param groupId Group to advertise (1..20 — see [GroupPalette] for the palette's current
     *        range).
     * @return `true` if the payload was enqueued to the BLE write queue; `false` if the
     *         device is not connected.
     * @throws IllegalArgumentException If [groupId] is outside 1..20.
     * @throws SecurityException If [Manifest.permission.BLUETOOTH_CONNECT] is missing.
     *
     * @sample
     * ```kotlin
     * // Organizer holds "join group N" open; app advances to the next group when ready.
     * for (groupId in 1..groupCount) {
     *     device.sendGroupSetting(groupId)
     *     delay(setupWindowMs)
     * }
     * ```
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendGroupSetting(groupId: Int): Boolean {
        require(groupId in GroupPalette.MIN_GROUP_ID..GroupPalette.MAX_GROUP_ID) {
            "groupId must be within ${GroupPalette.MIN_GROUP_ID}..${GroupPalette.MAX_GROUP_ID} for GroupSetup"
        }
        val payload = LSEffectPayload(
            groupMask = 1L shl (groupId - 1),
            effectType = EffectType.BLINK,
            color = GroupPalette.colorFor(groupId),
            backgroundColor = Colors.BLACK,
            msgType = MsgType.GROUP_SETUP,
            period = 6,
            spf = 100,
            randomColor = 0,
            randomDelay = 0,
            fade = 0
        )
        return try {
            if (!isConnected()) return false
            Facade.sendGroupSettingTo(mac, payload.toByteArray())
        } catch (_: Throwable) {
            false
        }
    }

    // ------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------

    companion object {
        /**
         * Pass as the `option` argument of [sendGameCmd]`(GameCmd.START, ...)` for
         * [GameMode.TEAM_BATTLE] to let the relay assign Red / Blue teams randomly
         * (spec §5, option = 0xFF).
         */
        const val GAME_OPTION_RANDOM_TEAM: Int = 0xFF
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private inline fun <T> submitReadWithResult(
        crossinline submit: (onResult: (Result<T>) -> Unit) -> Unit,
        crossinline onResult: (Result<T>) -> Unit
    ): Boolean {
        return try {
            if (!isConnected()) {
                val failure = Result.failure<T>(IllegalStateException("Device($mac) not connected"))
                MainThreadCallbacks.run { onResult(failure) }
                return false
            }
            submit { result -> MainThreadCallbacks.run { onResult(result) } }
            true
        } catch (t: Throwable) {
            MainThreadCallbacks.run { onResult(Result.failure(t)) }
            false
        }
    }
}

/**
 * Reach-check effect after a channel change: white blink (200 ms period) for 1 s, then off.
 * @since 2.300.3
 */
@JvmField
val RF_CONFIRM_EFFECT: LSEffectPayload =
    LSEffectPayload.Effects.blink(period = 20, color = Colors.WHITE, duration = 100)

private val rfConfirmEffectIndex = AtomicInteger(kotlin.random.Random.nextInt(256))

/** Default broadcast window (§2.7.3-3). @since 2.300.2 */
const val RF_BROADCAST_WINDOW_MS: Long = 60_000L

/** Default ANNOUNCE resend period (§2.7.3-3). @since 2.300.2 */
const val RF_BROADCAST_PERIOD_MS: Long = 500L

private fun Result<Pair<Int, Int>>.toRfConfigResult(): Result<RfConfig> = fold(
    onSuccess = { (ch, pan) ->
        runCatching { RfConfig(ch, pan) }.recoverCatching {
            throw RfConfigException(RfConfigError.OTHER, "Device reported an invalid value: ch=$ch pan=$pan")
        }
    },
    onFailure = { t ->
        val err = rfErrorOf((t as? Facade.RfConfigFailure)?.code ?: Facade.RF_ERR_OTHER)
        Result.failure(RfConfigException(err, t.message ?: err.name, t))
    }
)

private fun rfErrorOf(code: Int): RfConfigError = when (code) {
    Facade.RF_ERR_NOT_SUPPORTED -> RfConfigError.NOT_SUPPORTED
    Facade.RF_ERR_PAIRING_REQUIRED -> RfConfigError.PAIRING_REQUIRED
    Facade.RF_ERR_INVALID_VALUE -> RfConfigError.INVALID_VALUE
    Facade.RF_ERR_VERIFY_MISMATCH -> RfConfigError.VERIFY_MISMATCH
    Facade.RF_ERR_NOT_CONNECTED -> RfConfigError.NOT_CONNECTED
    Facade.RF_ERR_BROADCASTING -> RfConfigError.BROADCASTING
    Facade.RF_ERR_PAIRING_FAILED -> RfConfigError.PAIRING_FAILED
    Facade.RF_ERR_BOND_MISMATCH -> RfConfigError.BOND_MISMATCH
    else -> RfConfigError.OTHER
}
