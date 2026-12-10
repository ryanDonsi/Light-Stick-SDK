package com.lightstick.internal.api

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothProfile
import android.content.Context
import androidx.annotation.MainThread
import androidx.annotation.RequiresPermission
import androidx.annotation.RestrictTo
import com.lightstick.internal.ble.*
import com.lightstick.internal.ble.queue.CommandInterval
import com.lightstick.internal.ble.queue.CommandQueueSnapshot
import com.lightstick.internal.ble.ota.OtaManager
import com.lightstick.internal.ble.ota.OtaState
import com.lightstick.internal.ble.ota.SmpImage
import com.lightstick.internal.ble.ota.SmpImageCheck
import com.lightstick.internal.ble.ota.SmpOtaEngine
import com.lightstick.internal.ble.ota.isSmpLibraryAvailable
import com.lightstick.internal.ble.state.InternalConnectionState
import com.lightstick.internal.ble.state.InternalDeviceInfo
import com.lightstick.internal.ble.state.InternalDeviceState
import com.lightstick.internal.ble.state.InternalDisconnectReason
import com.lightstick.internal.efx.EfxBinary
import com.lightstick.internal.efx.MusicIdProvider
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap
import android.util.Log
import com.lightstick.internal.ble.DeviceFilter
import android.bluetooth.BluetoothManager
import com.lightstick.internal.ble.state.InternalDeviceStateEvent
import kotlinx.coroutines.flow.SharedFlow
import kotlin.coroutines.resume

/**
 * 내부 Facade.
 *
 * Note: This object is public (no 'internal' modifier) because it must be
 * accessible from the public module (lightstick) which depends on this
 * internal-core module.
 */
@SuppressLint("StaticFieldLeak")
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
object Facade {

    // ============================================================================================
    // 초기화 / 컨텍스트
    // ============================================================================================

    private lateinit var appContext: Context
    // The handler keeps an unexpected exception in a background job from crashing the host app.
    private val scope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() +
            CoroutineExceptionHandler { _, t -> Log.e("Facade", "Uncaught error in SDK job: ${t.message}", t) }
    )

    private lateinit var deviceStateManager: DeviceStateManager

    private lateinit var globalDeviceFilter: DeviceFilter
    private var allowUnknownDevices: Boolean = false
    private fun requireInit() {
        check(::appContext.isInitialized) { "Facade.initialize(context) must be called first." }
    }

    /** Toggles debug logging (packet TX/RX, connection/OTA diagnostics) across the BLE layer. */
    @Volatile private var commandIntervalMs: Long = CommandInterval.DEFAULT_MS

    /**
     * Sets the minimum interval between completed GATT commands per device (default
     * [CommandInterval.DEFAULT_MS], 0 = none). The value is read by each device's command queue on
     * every command, so it also applies to devices that are already connected or connecting.
     * May be called any time, even before initialize.
     *
     * @throws IllegalArgumentException if outside `0..CommandInterval.MAX_MS`.
     */
    fun setCommandIntervalMs(intervalMs: Long) {
        commandIntervalMs = CommandInterval.validate(intervalMs)
    }

    /** Current minimum interval between GATT commands in milliseconds. */
    fun commandIntervalMs(): Long = commandIntervalMs

    @Volatile private var commandQueueSize: Int = CommandInterval.DEFAULT_QUEUE_SIZE

    /**
     * Sets the maximum number of pending GATT commands per device (default
     * [CommandInterval.DEFAULT_QUEUE_SIZE]). Read on every enqueue, so it also applies to devices
     * that are already connected; when the queue exceeds it the oldest pending commands are
     * dropped (never executed, no completion callback). Lowering it trims on the next enqueue.
     *
     * @throws IllegalArgumentException if outside `1..CommandInterval.MAX_QUEUE_SIZE`.
     */
    fun setCommandQueueSize(size: Int) {
        commandQueueSize = CommandInterval.validateQueueSize(size)
    }

    /** Current maximum number of pending GATT commands per device. */
    fun commandQueueSize(): Int = commandQueueSize

    /** Command-queue counters of the connected device [mac], or `null` if it is not connected. */
    fun commandQueueStats(mac: String): CommandQueueSnapshot? {
        requireInit()
        return sessions[mac]?.gatt?.queueStats(mac)
    }

    /** Zeroes the command-queue counters of [mac]. @return `false` if it is not connected. */
    fun resetCommandQueueStats(mac: String): Boolean {
        requireInit()
        val gatt = sessions[mac]?.gatt ?: return false
        gatt.resetQueueStats(mac)
        return true
    }

    fun setDebugLoggingEnabled(enabled: Boolean) {
        com.lightstick.internal.util.Log.enabled = enabled
    }

    @MainThread
    fun initialize(
        context: Context,
        filter: DeviceFilter? = null,
        allowUnknownDevices: Boolean = false
    ) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        scan = ScanManager()
        bond = BondManager()

        globalDeviceFilter = filter ?: DeviceFilter.acceptAll()
        this.allowUnknownDevices = allowUnknownDevices


        val deviceFilter: (String, String?, Int?) -> Boolean = { mac, name, rssi ->
            isDeviceAllowed(mac, name, rssi)
        }

        deviceStateManager = DeviceStateManager(
            context = appContext,
            deviceFilter = deviceFilter
        )

    }

    /**
     * Checks if a device is allowed by the global filter.
     *
     * @param mac Device MAC address.
     * @param name Device name (nullable).
     * @param rssi Device RSSI (nullable).
     * @return `true` if the device passes the filter; `false` otherwise.
     */
    fun isDeviceAllowed(mac: String, name: String?, rssi: Int? = null): Boolean {
        return if (::globalDeviceFilter.isInitialized) {
            if (name == null && !allowUnknownDevices) {
                false
            } else {
                globalDeviceFilter.matches(mac, name, rssi)
            }
        } else {
            true
        }
    }

    // ============================================================================================
    // 매니저 (stateless)
    // ============================================================================================

    private lateinit var scan: ScanManager
    private lateinit var bond: BondManager

    // ============================================================================================
    // 세션 (멀티 디바이스 관리)
    // ============================================================================================

    private data class Session(
        val gatt: GattClient,
        val led: LedControlManager,
        val deviceInfo: DeviceInfoManager,
        val ota: OtaManager?,
        val game: GameManager,
        val group: GroupControlManager,
        val control: ControlManager
    ) {
        fun cleanup() {
            runCatching { ota?.abort() }
            runCatching { game.unsubscribeResults() }
            runCatching { group.close() }
            runCatching { led.close() }
            runCatching { gatt.close() }
        }
    }

    private val sessions: MutableMap<String, Session> = ConcurrentHashMap()

    // DIS 읽기 완료 신호. connect() 호출 시 생성, DIS 완료 시 complete(), 세션 제거 시 삭제.
    private val disReadyMap = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    private val lastSeenName = ConcurrentHashMap<String, String>()
    private val lastSeenRssi = ConcurrentHashMap<String, Int>()

    /**
     * A connection that has been started but is not ready yet (GATT connect, service discovery and
     * the DIS read are still running). Further connect() calls for the same device join [waiters]
     * instead of opening a second GATT client.
     */
    private class PendingConnection(val gatt: GattClient) {
        val waiters = java.util.concurrent.CopyOnWriteArrayList<Pair<() -> Unit, (Throwable) -> Unit>>()
    }

    private val connecting = ConcurrentHashMap<String, PendingConnection>()

    /** Relay/repeater SMP updates in progress. The SDK's own GATT session is closed meanwhile. */
    private val smpUpdates = ConcurrentHashMap<String, SmpOtaEngine>()

    private fun requireSession(mac: String): Session =
        sessions[mac] ?: error("No active session for $mac")

    /**
     * Runs [block] on the SDK scope with [mac]'s session and hands its result to [onResult].
     * If the device disconnected in the meantime, or [block] throws, [onResult] gets a failure
     * instead of the exception escaping the coroutine.
     */
    private fun <T> launchWithSession(
        mac: String,
        onResult: (Result<T>) -> Unit,
        block: suspend (Session) -> Result<T>
    ) {
        scope.launch {
            val session = sessions[mac]
            val result = if (session == null) {
                Result.failure(IllegalStateException("No active session for $mac"))
            } else {
                try {
                    block(session)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }
            onResult(result)
        }
    }

    private fun removeSession(mac: String) {
        sessions.remove(mac)?.let { session ->
            session.cleanup()
        }
        disReadyMap.remove(mac)?.completeExceptionally(IllegalStateException("Disconnected: $mac"))
        deviceStateManager.removeDevice(mac)
    }

    // ============================================================================================
    // 스캔
    // ============================================================================================

    @MainThread
    @RequiresPermission(
        anyOf = [
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ]
    )
    fun startScan(
        scanTimeSeconds: Int = 3,
        onFound: (mac: String, name: String?, rssi: Int?) -> Unit
    ) {
        requireInit()

        val validScanTime = scanTimeSeconds.coerceIn(1, 300)
        if (scanTimeSeconds != validScanTime) {
            Log.w("Facade", "Scan time adjusted: $scanTimeSeconds → $validScanTime seconds")
        }

        scan.start(appContext) { mac, name, rssi ->
            if (mac.isNotBlank()) {
                if (!isDeviceAllowed(mac, name, rssi)) {
                    return@start
                }

                if (name != null) {
                    lastSeenName[mac] = name
                } else {
                    lastSeenName[mac] = "Unknown"
                }

                if (rssi != null) {
                    lastSeenRssi[mac] = rssi
                } else {
                    lastSeenRssi[mac] = -100
                }

                deviceStateManager.updateDeviceName(mac, name)
                deviceStateManager.updateDeviceRssi(mac, rssi)

                onFound(mac, name, rssi)
            }
        }

        // Replace (not add to) the auto-stop timer: a timer left over from an earlier scan would
        // otherwise stop this new scan early (e.g. stopScan() + startScan() to refresh the list).
        scanStopJob?.cancel()
        scanStopJob = scope.launch {
            kotlinx.coroutines.delay(validScanTime * 1000L)
            kotlinx.coroutines.withContext(Dispatchers.Main) { stopScan() }
        }
    }

    @Volatile private var scanStopJob: kotlinx.coroutines.Job? = null

    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    fun stopScan() {
        requireInit()
        scanStopJob?.cancel()
        scanStopJob = null
        scan.stop(appContext)
    }

    // ============================================================================================
    // 연결 / 해제
    // ============================================================================================

    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    /**
     * @param nameHint Name the app already knows for [mac] (e.g. saved with an auto-connect entry).
     *        Used for the name filter only when neither this session's scan nor the system BT
     *        cache has a name — so connecting by MAC right after app start (no scan yet, unbonded
     *        wand, cache cleared by a reboot) is not rejected as "Device not allowed by filter: null".
     */
    fun connect(
        mac: String,
        onConnected: () -> Unit,
        onFailed: (Throwable) -> Unit,
        nameHint: String? = null
    ) {
        connectInternal(mac, onConnected, onFailed, skipNameFilter = false, nameHint = nameHint)
    }

    // skipNameFilter: restoreSystemConnectedDevices 복원 경로에서 사용.
    // 이미 연결된 기기는 BT 캐시에 이름이 없을 수 있으므로 이름 사전 필터를 건너뛰고
    // DIS 읽기 후 modelName 기반 필터에 위임한다.
    private fun connectInternal(
        mac: String,
        onConnected: () -> Unit,
        onFailed: (Throwable) -> Unit,
        skipNameFilter: Boolean,
        nameHint: String? = null
    ) {
        requireInit()

        // An SMP update holds the device's only BLE connection (§4.9.3): refuse until it ends.
        if (smpUpdates.containsKey(mac)) {
            onFailed(IllegalStateException("Firmware update (SMP) in progress on $mac"))
            return
        }

        // A connection to this device is already in progress (connect / discovery / DIS read):
        // join it instead of opening a second GATT client to the same device.
        connecting[mac]?.let {
            it.waiters += onConnected to onFailed
            return
        }

        sessions[mac]?.let {
            val deferred = disReadyMap[mac]
            if (deferred == null || deferred.isCompleted) {
                onConnected()
            } else {
                scope.launch {
                    val ready = runCatching { deferred.await() }
                    if (ready.isSuccess) onConnected()
                    else onFailed(ready.exceptionOrNull() ?: IllegalStateException("Disconnected: $mac"))
                }
            }
            return
        }

        // lastSeenName은 현재 세션 스캔 결과만 보유한다.
        // 기기가 advertising에 이름을 싣지 않으면 스캔 시 "Unknown"으로 저장되고,
        // 앱 재시작 후 연결하면 키 자체가 없다.
        // 두 경우 모두 Android BT 스택 캐시(본딩/이전 스캔 결과)를 fallback으로 조회한다.
        val currentCachedName = lastSeenName[mac]
        if (currentCachedName.isNullOrBlank() || currentCachedName == "Unknown") {
            val btAdapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE)
                    as? android.bluetooth.BluetoothManager)?.adapter
            val cachedName = try { btAdapter?.getRemoteDevice(mac)?.name } catch (_: Throwable) { null }
            if (!cachedName.isNullOrBlank()) {
                lastSeenName[mac] = cachedName
                deviceStateManager.updateDeviceName(mac, cachedName)
            } else if (!nameHint.isNullOrBlank() && nameHint != "Unknown") {
                // 스캔도 BT 캐시도 이름을 모르면 앱이 알려 준 이름(자동 연결 저장값 등)을 쓴다.
                lastSeenName[mac] = nameHint
                deviceStateManager.updateDeviceName(mac, nameHint)
            }
        }

        val deviceName = lastSeenName[mac]
        val deviceRssi = lastSeenRssi[mac]

        if (!skipNameFilter && !isDeviceAllowed(mac, deviceName, deviceRssi)) {
            onFailed(IllegalArgumentException("Device not allowed by filter: $deviceName"))
            return
        }

        deviceStateManager.updateConnectionState(mac, InternalConnectionState.Connecting())


        val gatt = GattClient(appContext, { commandIntervalMs }, { commandQueueSize })
        // §2.8.3: repeaters ignore FF01~FF03/FF0A; the SDK does not send them there.
        gatt.repeaterLink = isRepeaterName(lastSeenName[mac])
        bondedAtConnect[mac] = bondState(mac) == android.bluetooth.BluetoothDevice.BOND_BONDED
        val pending = PendingConnection(gatt).also { it.waiters += onConnected to onFailed }
        connecting[mac] = pending

        gatt.setConnectionStateListener { address, newState, gattStatus ->
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    // Connected is emitted in gatt.connect(onConnected) after session creation.
                    // Emitting here would fire before sessions[mac] exists, causing
                    // connectedDevices() to return null RSSI in the app's first callback.
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val reason = if (looksLikeBondMismatch(address, gattStatus)) InternalDisconnectReason.BOND_MISMATCH
                        else parseDisconnectReason(gattStatus)
                    deviceStateManager.updateConnectionState(
                        address,
                        InternalConnectionState.Disconnected(reason)
                    )
                    removeSession(address)
                }
                BluetoothProfile.STATE_CONNECTING -> {
                    deviceStateManager.updateConnectionState(
                        address,
                        InternalConnectionState.Connecting()
                    )
                }
                BluetoothProfile.STATE_DISCONNECTING -> {
                    deviceStateManager.updateConnectionState(
                        address,
                        InternalConnectionState.Disconnecting()
                    )
                }
            }
        }

        gatt.connect(
            address = mac,
            onConnected = {
                if (connecting[mac] !== pending) {
                    // disconnect() cancelled this attempt while discovery was finishing.
                    runCatching { gatt.disconnect() }
                    return@connect
                }
                val control = ControlManager(gatt)
                val led = LedControlManager(gatt, control)
                val deviceInfo = DeviceInfoManager(gatt)
                val game = GameManager(gatt)
                val group = GroupControlManager(gatt)
                sessions[mac] = Session(gatt, led, deviceInfo, null, game, group, control)
                disReadyMap[mac] = CompletableDeferred()

                deviceStateManager.updateConnectionState(
                    mac,
                    InternalConnectionState.Connected()
                )

                scope.launch {
                    val info = try {
                        withTimeoutOrNull(DEVICE_INFO_TIMEOUT_MS) {
                            deviceInfo.readAllInfo()
                        } ?: run {
                            Log.w("Facade", "DeviceInfo read timeout: $mac — delivering partial info")
                            InternalDeviceInfo(macAddress = mac, isConnected = true)
                        }
                    } catch (e: Exception) {
                        Log.w("Facade", "DeviceInfo read failed: $mac — ${e.message}")
                        InternalDeviceInfo(macAddress = mac, isConnected = true)
                    }

                    // disconnect() during the DIS read already removed this pending connection and
                    // failed its waiters; nothing left to report.
                    if (!connecting.remove(mac, pending)) return@launch

                    if (sessions[mac]?.gatt !== gatt) {
                        // The link dropped while DIS was being read: report failure, not success.
                        val error = IllegalStateException("Disconnected while reading device info: $mac")
                        pending.waiters.forEach { (_, fail) -> fail(error) }
                        return@launch
                    }

                    deviceStateManager.updateDeviceInfo(mac, info)
                    Log.d("Facade", "DeviceInfo stored: $mac " +
                        "fw=${info.firmwareRevision} model=${info.modelNumber} mfr=${info.manufacturer}")

                    disReadyMap[mac]?.complete(Unit)
                    pending.waiters.forEach { (ok, _) -> ok() }
                }
            },
            onFailed = { t ->
                runCatching { gatt.disconnect() }

                // Already cancelled by disconnect(): its waiters were failed there.
                if (connecting.remove(mac, pending)) {
                    val mismatch = looksLikeBondMismatch(mac, -1)
                    deviceStateManager.updateConnectionState(
                        mac,
                        InternalConnectionState.Disconnected(
                            if (mismatch) InternalDisconnectReason.BOND_MISMATCH else InternalDisconnectReason.GATT_ERROR
                        )
                    )
                    val error = if (mismatch) BondMismatchFailure(mac, t) else t
                    pending.waiters.forEach { (_, fail) -> fail(error) }
                }
            }
        )
    }

    /** Device kind by name suffix (§2.8.1): a repeater's name ends with "RP". */
    @JvmStatic
    fun isRepeaterName(name: String?): Boolean = name?.trim()?.uppercase()?.endsWith("RP") == true

    private fun parseDisconnectReason(gattStatus: Int): InternalDisconnectReason {
        return when (gattStatus) {
            0 -> InternalDisconnectReason.USER_REQUESTED
            8 -> InternalDisconnectReason.DEVICE_POWERED_OFF
            19 -> InternalDisconnectReason.DEVICE_POWERED_OFF
            22 -> InternalDisconnectReason.TIMEOUT
            62 -> InternalDisconnectReason.OUT_OF_RANGE
            133 -> InternalDisconnectReason.GATT_ERROR
            else -> InternalDisconnectReason.UNKNOWN
        }
    }

    @SuppressLint("MissingPermission")
    fun restoreSystemConnectedDevices() {
        requireInit()

        val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE)
                as? BluetoothManager ?: return

        val systemConnectedDevices = try {
            bluetoothManager.getConnectedDevices(BluetoothProfile.GATT)
        } catch (e: SecurityException) {
            Log.w("Facade", "Permission denied: ${e.message}")
            return
        } catch (e: Exception) {
            Log.e("Facade", "Error: ${e.message}")
            return
        }

        if (systemConnectedDevices.isEmpty()) return

        systemConnectedDevices.forEach { bluetoothDevice ->
            val mac  = bluetoothDevice.address
            val name = runCatching { bluetoothDevice.name }.getOrNull()

            if (sessions.containsKey(mac)) return@forEach

            if (name != null) lastSeenName[mac] = name

            // 이름이 없어도 복원 시도: 재설치 후 BT 캐시에 이름이 없을 수 있음.
            // DIS 읽기 후 modelName 기반으로 상태 필터가 적용됨.
            connectInternal(
                mac            = mac,
                onConnected    = {},
                onFailed       = { e -> Log.w("Facade", "Restore failed: $mac - ${e.message}") },
                skipNameFilter = true
            )
        }
    }

    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun disconnect(mac: String) {
        requireInit()
        // Cancel a connection that is still in progress: close its GATT client (there may be no
        // session yet) and fail everyone waiting on it.
        connecting.remove(mac)?.let { pending ->
            runCatching { pending.gatt.disconnect() }
            val error = IllegalStateException("Connection to $mac cancelled by disconnect()")
            pending.waiters.forEach { (_, fail) -> runCatching { fail(error) } }
        }
        // Disconnected 를 먼저 알린다: removeSession 이 기기 이름/DIS 를 지운 뒤에 알리면 이름 필터에 걸려
        // observeConnectionStates 에 끊김이 나타나지 않는다(기기가 목록에서 그냥 사라짐). 원격 끊김과 같은 순서.
        deviceStateManager.updateConnectionState(
            mac,
            InternalConnectionState.Disconnected(InternalDisconnectReason.USER_REQUESTED)
        )
        removeSession(mac)
    }

    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun disconnectAll() {
        requireInit()
        (sessions.keys + connecting.keys).toSet().forEach { disconnect(it) }
    }

    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun shutdown() {
        requireInit()
        disconnectAll()
        deviceStateManager.clearAll()
        scope.cancel()
    }

    // ============================================================================================
    // Device State
    // ============================================================================================

    fun getDeviceStateEvents(): SharedFlow<InternalDeviceStateEvent> {
        requireInit()
        return deviceStateManager.internalDeviceStateEvents
    }

    /**
     * Returns filtered device states flow.
     */
    fun getInternalDeviceStates(): Flow<Map<String, InternalDeviceState>> {
        requireInit()
        return deviceStateManager.deviceStates.map { states ->
            states.filter { (mac, state) ->
                val name = state.deviceInfo?.deviceName ?: state.deviceInfo?.modelName
                val rssi = state.deviceInfo?.rssi
                isDeviceAllowed(mac, name, rssi)
            }
        }
    }

    /**
     * Returns the current snapshot of filtered device states (no Flow, synchronous).
     * Used as initialValue for stateIn to avoid the race where a new StateFlow starts
     * with emptyMap() even though DIS data is already available.
     */
    fun getInternalDeviceStatesSnapshot(): Map<String, InternalDeviceState> {
        requireInit()
        return deviceStateManager.deviceStates.value.filter { (mac, state) ->
            val name = state.deviceInfo?.deviceName ?: state.deviceInfo?.modelName
            val rssi = state.deviceInfo?.rssi
            isDeviceAllowed(mac, name, rssi)
        }
    }

    /**
     * Returns filtered connection states flow.
     */
    fun getInternalConnectionStates(): Flow<Map<String, InternalConnectionState>> {
        requireInit()
        return deviceStateManager.connectionStates.map { states ->
            states.filter { (mac, _) ->
                val deviceState = deviceStateManager.deviceStates.value[mac]
                val name = deviceState?.deviceInfo?.deviceName ?: deviceState?.deviceInfo?.modelName
                val rssi = deviceState?.deviceInfo?.rssi
                isDeviceAllowed(mac, name, rssi)
            }
        }
    }

    /**
     * Returns the current snapshot of filtered connection states (no Flow, synchronous).
     */
    fun getInternalConnectionStatesSnapshot(): Map<String, InternalConnectionState> {
        requireInit()
        return deviceStateManager.connectionStates.value.filter { (mac, _) ->
            val deviceState = deviceStateManager.deviceStates.value[mac]
            val name = deviceState?.deviceInfo?.deviceName ?: deviceState?.deviceInfo?.modelName
            val rssi = deviceState?.deviceInfo?.rssi
            isDeviceAllowed(mac, name, rssi)
        }
    }




    // ============================================================================================
    // 디바이스 정보 읽기
    // ============================================================================================

    /**
     * Returns cached device info for a specific device.
     */
    fun getInternalDeviceInfo(mac: String): InternalDeviceInfo? {
        requireInit()

        val deviceState = deviceStateManager.deviceStates.value[mac]
        val name = deviceState?.deviceInfo?.deviceName ?: deviceState?.deviceInfo?.modelName
        val rssi = deviceState?.deviceInfo?.rssi

        if (!isDeviceAllowed(mac, name, rssi)) {
            return null
        }

        return deviceState?.deviceInfo
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readDeviceName(mac: String, onResult: (Result<String>) -> Unit): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        launchWithSession(mac, onResult) { it.deviceInfo.readDeviceName() }
        return true
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readModelNumber(mac: String, onResult: (Result<String>) -> Unit): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        launchWithSession(mac, onResult) { it.deviceInfo.readModelNumber() }
        return true
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readFirmwareRevision(mac: String, onResult: (Result<String>) -> Unit): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        launchWithSession(mac, onResult) { it.deviceInfo.readFirmwareRevision() }
        return true
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readManufacturer(mac: String, onResult: (Result<String>) -> Unit): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        launchWithSession(mac, onResult) { it.deviceInfo.readManufacturerName() }
        return true
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readMacAddress(mac: String, onResult: (Result<String>) -> Unit): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        launchWithSession(mac, onResult) { it.deviceInfo.readMacAddress() }
        return true
    }

    /**
     * Returns true if [mac]'s firmware exposes the BAS Battery Level characteristic (0x2A19).
     * Must be called after the device is connected (service discovery complete).
     * Returns false if not connected or the characteristic is absent.
     */
    fun supportsBattery(mac: String): Boolean {
        requireInit()
        return sessions[mac]?.deviceInfo?.isBatterySupported() ?: false
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readBattery(mac: String, onResult: (Result<Int>) -> Unit): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        launchWithSession(mac, onResult) { session ->
            session.deviceInfo.readBatteryLevel().also { result ->
                result.getOrNull()?.let { newLevel ->
                    deviceStateManager.getDeviceInfo(mac)?.let { existing ->
                        deviceStateManager.updateDeviceInfo(mac, existing.copy(batteryLevel = newLevel))
                    }
                }
            }
        }
        return true
    }

    /**
     * Returns true if [mac]'s firmware exposes the FF06 Device Mode characteristic (spec v2.8 §2.1).
     * Must be called after the device is connected (service discovery complete).
     * Returns false if not connected or the characteristic is absent.
     */
    fun supportsDeviceMode(mac: String): Boolean {
        requireInit()
        return sessions[mac]?.deviceInfo?.isDeviceModeSupported() ?: false
    }

    /**
     * Reads FF06: current operating mode (0=relay/중계기, 1=BLE Only) from [mac].
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readDeviceMode(mac: String, onResult: (Result<Int>) -> Unit): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        launchWithSession(mac, onResult) { it.deviceInfo.readDeviceMode() }
        return true
    }

    /** Returns true if [mac] exposes FF09 Broadcasting (BLE-mode wands only). */
    fun supportsBroadcasting(mac: String): Boolean {
        requireInit()
        return sessions[mac]?.deviceInfo?.isBroadcastingSupported() ?: false
    }

    /** Reads FF09 Broadcasting from [mac]. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readBroadcasting(mac: String, onResult: (Result<Boolean>) -> Unit): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        launchWithSession(mac, onResult) { it.deviceInfo.readBroadcasting() }
        return true
    }

    /** Writes FF09 Broadcasting on [mac]. Returns false if not connected/supported. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun setBroadcasting(mac: String, enabled: Boolean): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        val info = requireSession(mac).deviceInfo
        if (!info.isBroadcastingSupported()) return false
        return info.writeBroadcasting(enabled)
    }

    // ============================================================================================
    // MTU
    // ============================================================================================

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun requestMtu(mac: String, mtu: Int, onResult: (Result<Int>) -> Unit): Boolean {
        requireInit()
        return requireSession(mac).gatt.requestMtu(mtu, onResult)
    }

    // ============================================================================================
    // LED / 이펙트 전송
    // ============================================================================================

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendColorTo(mac: String, packet4: ByteArray) {
        requireInit()
        require(packet4.size == 4) { "Color packet must be 4 bytes [R,G,B,transition]" }
        if (!isConnected(mac)) error("Not connected: $mac")
        requireSession(mac).led.sendColorPacket(packet4)
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendEffectTo(mac: String, bytes20: ByteArray) {
        requireInit()
        require(bytes20.size == 20) { "Effect payload must be 20 bytes" }
        if (!isConnected(mac)) error("Not connected: $mac")
        requireSession(mac).led.sendEffectPayload(bytes20)
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun playEffects(mac: String, frames: List<Pair<Long, ByteArray>>) {
        requireInit()
        if (!isConnected(mac)) error("Not connected: $mac")
        requireSession(mac).led.play(frames)
    }

    /** Cancels an in-progress [playEffects] sequence (playJob), if any. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun stopEffects(mac: String) {
        requireInit()
        if (!isConnected(mac)) return
        requireSession(mac).led.stop()
    }

    // ============================================================================================
    // 타임라인 재생 API (기존 Facade.kt에 추가)
    // ============================================================================================

    /**
     * 타임라인을 시작합니다.
     *
     * @param mac 대상 디바이스 MAC 주소
     * @param frames 타임라인 엔트리 [(timestampMs, 20B payload), ...]
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun playTimeline(mac: String, frames: List<Pair<Long, ByteArray>>) {
        requireInit()
        if (!isConnected(mac)) error("Not connected: $mac")
        requireSession(mac).led.playTimeline(frames)
    }

    /**
     * 현재 음악 재생 위치를 업데이트합니다.
     *
     * 주기적으로 호출되어야 하며 (권장: 100ms), SDK는 내부적으로
     * 각 이펙트를 정확한 타이밍에 전송합니다.
     *
     * @param mac 대상 디바이스 MAC 주소
     * @param currentPositionMs 현재 음악 재생 위치 (밀리초)
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun updatePlaybackPosition(mac: String, currentPositionMs: Long) {
        requireInit()
        if (!isConnected(mac)) return
        requireSession(mac).led.updatePlaybackPosition(currentPositionMs)
    }

    /**
     * playTimeline()으로 시작한 타임라인의 이펙트 전송을 일시정지합니다. Control PAUSE(groupMask=0)도
     * 함께 전송합니다(v2.2).
     *
     * @param mac 대상 디바이스 MAC 주소
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun pauseTimeline(mac: String) {
        requireInit()
        if (!isConnected(mac)) return
        requireSession(mac).led.pauseTimeline()
    }

    /**
     * playTimeline()으로 시작한 타임라인의 이펙트 전송을 재개합니다 (pauseTimeline() 또는
     * sendEffectTo()에 의한 일시정지 모두 대상 — sendEffectTo() 이후엔 반드시 마지막으로
     * 호출해야 함).
     *
     * 재전송할 프레임이 없어도 Control RESUME(groupMask=0)을 항상 먼저 보냅니다(v2.2, 1회 전송).
     * 내부적으로 effectIndex가 자동 증가하여 재동기화가 처리됩니다. 일시정지 중
     * sendEffectTo()가 호출되어 기기 LED 상태가 어긋난 경우, 다음 프레임 시점을 기다리지
     * 않고 현재 프레임을 즉시 재전송해 상태를 맞춥니다.
     *
     * @param mac 대상 디바이스 MAC 주소
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun resumeTimeline(mac: String) {
        requireInit()
        if (!isConnected(mac)) return
        requireSession(mac).led.resumeTimeline()
    }

    /**
     * playTimeline()으로 시작한 타임라인을 중단합니다 — 재생 중단 + timeline 데이터 자체를
     * 비웁니다. 재개하려면 playTimeline()을 다시 호출해야 합니다.
     *
     * @param mac 대상 디바이스 MAC 주소
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun stopTimeline(mac: String) {
        requireInit()
        if (!isConnected(mac)) return
        requireSession(mac).led.stopTimeline()
    }

    /**
     * 타임라인 재생 상태를 조회합니다.
     *
     * @param mac 대상 디바이스 MAC 주소
     * @return true if timeline is loaded and effects are enabled
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun isTimelinePlaying(mac: String): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        return requireSession(mac).led.isTimelinePlaying()
    }

    /**
     * 타임라인 데이터 적재 여부를 조회합니다 (전송 활성/비활성과 무관).
     *
     * @param mac 대상 디바이스 MAC 주소
     * @return true if a timeline is loaded, whether playing or paused
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun isTimelineLoaded(mac: String): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        return requireSession(mac).led.isTimelineLoaded()
    }

    // ============================================================================================
    // Game Mode
    // ============================================================================================

    /**
     * Returns true if [mac]'s firmware exposes FF03 + FF04 under LCS_SERVICE.
     * Must be called after the device is connected (service discovery complete).
     * Returns false if not connected or services not yet discovered.
     */
    fun supportsGameMode(mac: String): Boolean {
        requireInit()
        return sessions[mac]?.game?.isGameModeSupported() ?: false
    }

    /**
     * Subscribes to FF04 game result Notify on the given device.
     *
     * The callback parameters map directly to the 20-byte result packet
     * (`GameMode_Spec_v2_9.docx` §2.4, unified with FF03's msgType/effectIndex(u8@17) shape):
     * subIndex, cmdIndex (RESULT=5 or TEAM_CONFIRM=8 — see [GameManager] for how field meaning
     * depends on this), redScore, blueScore, totalCount, wandId.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun subscribeGameResults(
        mac: String,
        onResult: (subIndex: Int, cmdIndex: Int, redScore: Int, blueScore: Int, totalCount: Int, wandId: Int) -> Unit
    ): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        requireSession(mac).game.subscribeResults(onResult)
        return true
    }

    fun unsubscribeGameResults(mac: String) {
        requireInit()
        sessions[mac]?.game?.unsubscribeResults()
    }

    /** Sends a READY command (cmdIndex=1) to FF03 to start a game. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendGameReady(mac: String, subIndex: Int, level: Int, option: Int): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        return requireSession(mac).game.sendReady(subIndex, level, option)
    }

    /** Sends a STOP command (cmdIndex=3) to FF03 to abort a running game. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendGameStop(mac: String): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        return requireSession(mac).game.sendStop()
    }

    /** Sends a CLEAR command (cmdIndex=4) to FF03 to reset to idle. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendGameClear(mac: String): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        return requireSession(mac).game.sendClear()
    }

    /** Sends a WINNER command (cmdIndex=6) to FF03 to announce the winning wand. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendGameWinner(mac: String, subIndex: Int, winnerWandId: Int): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        return requireSession(mac).game.sendWinner(subIndex, winnerWandId)
    }

    /** Mode 4 only: sends TEAM_ASSIGN (cmdIndex=7) to FF03 to start assigning [teamId]. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendGameTeamAssign(mac: String, teamId: Int): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        return requireSession(mac).game.sendTeamAssign(teamId)
    }

    /**
     * Mode 4 only: sends TEAM_ASSIGN_END (cmdIndex=9) to FF03 to end assignment for [teamId].
     * Triggers an aggregated TEAM_CONFIRM(8) Notify on FF04 with that team's confirmed headcount.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendGameTeamAssignEnd(mac: String, teamId: Int): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        return requireSession(mac).game.sendTeamAssignEnd(teamId)
    }

    // ============================================================================================
    // Control (FF0A, BLE protocol v2.2 §2.6)
    // ============================================================================================

    /** Returns true if [mac] exposes FF0A Control (relay / BLE-mode master wand, firmware >= 2.200). */
    fun supportsControl(mac: String): Boolean {
        requireInit()
        return sessions[mac]?.control?.isControlSupported() ?: false
    }

    /**
     * Sends a Control frame (msgType=3) to FF0A. [cmdIndex] is the raw protocol code; effectIndex
     * is advanced automatically per call. Returns false if not connected or FF0A is absent.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendControl(mac: String, cmdIndex: Int, groupMask: Long): Boolean {
        requireInit()
        if (!isConnected(mac)) return false
        val control = requireSession(mac).control
        if (!control.isControlSupported()) return false
        return control.send(cmdIndex, groupMask)
    }

    // ============================================================================================
    // RF channel / PAN (v2.3 §2.7 broadcast, §2.9 FF05)
    // ============================================================================================

    const val RF_ERR_OTHER = 0
    const val RF_ERR_NOT_SUPPORTED = 1
    /** No longer returned since 2.300.3: the SDK pairs and retries itself (→ PAIRING_FAILED / BOND_MISMATCH). */
    const val RF_ERR_PAIRING_REQUIRED = 2
    const val RF_ERR_INVALID_VALUE = 3
    const val RF_ERR_VERIFY_MISMATCH = 4
    const val RF_ERR_NOT_CONNECTED = 5
    const val RF_ERR_BROADCASTING = 6
    /** Pairing was rejected, timed out, or FF05 was still refused after pairing. */
    const val RF_ERR_PAIRING_FAILED = 7
    /** The phone holds a bond the device no longer has (device erased its bonds, §2.9.6). */
    const val RF_ERR_BOND_MISMATCH = 8

    /** Failure of an FF05 read / write. [code] is one of the RF_ERR_* constants. */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    class RfConfigFailure(val code: Int, message: String, cause: Throwable? = null) : Exception(message, cause)

    // Broadcast states. Values are the ordinals of the public RfBroadcastStatus.State.
    const val RF_BCAST_RUNNING = 0
    /** Operator finished; the relay's FF05 was written and verified. */
    const val RF_BCAST_FINISHED = 1
    const val RF_BCAST_CANCELLED = 2
    /** Window elapsed; the relay's FF05 was written and verified. */
    const val RF_BCAST_TIMED_OUT = 3
    const val RF_BCAST_FAILED = 4
    /** ANNOUNCE stopped; writing the relay's FF05 (pairing first if needed). */
    const val RF_BCAST_APPLYING_RELAY = 5

    private const val RF_PREFS = "lightstick_sdk"
    private const val RF_PREF_SESSION = "rf_broadcast_session"
    private const val RF_CANCEL_REPEAT = 3
    private const val RF_CANCEL_INTERVAL_MS = 150L
    private const val BOND_WAIT_TIMEOUT_MS = 30_000L
    private const val BOND_POLL_MS = 300L
    /** Time for the link to become encrypted after bonding before FF05 is tried again. */
    private const val RF_RETRY_AFTER_BOND_MS = 1_000L

    /** (state, sessionId, remainingMs, sentCount, errorCode) — errorCode is an RF_ERR_* for FAILED, else -1. */
    private class RfBroadcast(
        val sessionId: Int,
        val channel: Int,
        val panId: Int,
        val onUpdate: (state: Int, sessionId: Int, remainingMs: Long, sentCount: Int, errorCode: Int) -> Unit
    ) {
        @Volatile var job: kotlinx.coroutines.Job? = null
        @Volatile var sent: Int = 0
        /** Set once ANNOUNCE has stopped (finish / timeout / cancel / failure). */
        val stopping = java.util.concurrent.atomic.AtomicBoolean(false)
        val ended = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    private val rfBroadcasts = ConcurrentHashMap<String, RfBroadcast>()

    /** True if [mac] exposes FF05 RF Config under LCS (relay, repeater, wand ≥ 2.3.0 in BLE mode). */
    fun isRfConfigSupported(mac: String): Boolean =
        sessions[mac]?.gatt?.hasCharacteristic(UuidConstants.LCS_SERVICE, UuidConstants.LCS_RF_CONFIG) == true

    /** True while an RF broadcast runs through [mac], including the relay FF05 step after it. */
    fun isRfConfigBroadcasting(mac: String): Boolean = rfBroadcasts.containsKey(mac)

    private fun rfFailure(t: Throwable): RfConfigFailure = when {
        t is RfConfigFailure -> t
        t is GattStatusException && t.status in RF_PAIRING_STATUSES ->
            RfConfigFailure(RF_ERR_PAIRING_FAILED, "FF05 needs an encrypted link: status ${t.status}", t)
        t is GattStatusException && t.status in RF_INVALID_STATUSES ->
            RfConfigFailure(RF_ERR_INVALID_VALUE, "Device rejected the value: status ${t.status}", t)
        else -> RfConfigFailure(RF_ERR_OTHER, t.message ?: t.javaClass.simpleName, t)
    }

    // ATT 0x05 Insufficient Authentication, 0x0F Insufficient Encryption, Android 0x89 GATT_AUTH_FAIL
    private val RF_PAIRING_STATUSES = setOf(0x05, 0x0F, 0x89)
    // ATT 0x0D Invalid Attribute Value Length, 0x13 Value Not Allowed
    private val RF_INVALID_STATUSES = setOf(0x0D, 0x13)

    private fun isPairingError(t: Throwable?): Boolean = t is GattStatusException && t.status in RF_PAIRING_STATUSES

    @SuppressLint("MissingPermission")
    private fun bondState(mac: String): Int =
        runCatching {
            (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                .getRemoteDevice(mac).bondState
        }.getOrDefault(android.bluetooth.BluetoothDevice.BOND_NONE)

    /**
     * Makes sure [mac] is bonded: creates the bond if none exists (the OS often has started pairing
     * by itself after ATT 0x05/0x0F) and waits up to [BOND_WAIT_TIMEOUT_MS] for BOND_BONDED.
     * Returns false when pairing was rejected / failed (BONDING → NONE) or timed out.
     */
    @SuppressLint("MissingPermission")
    private suspend fun awaitBonded(mac: String): Boolean {
        val device = runCatching {
            (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter.getRemoteDevice(mac)
        }.getOrNull() ?: return false
        if (device.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED) return true
        if (device.bondState == android.bluetooth.BluetoothDevice.BOND_NONE) runCatching { device.createBond() }
        var sawBonding = false
        val deadline = android.os.SystemClock.elapsedRealtime() + BOND_WAIT_TIMEOUT_MS
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            when (device.bondState) {
                android.bluetooth.BluetoothDevice.BOND_BONDED -> return true
                android.bluetooth.BluetoothDevice.BOND_BONDING -> sawBonding = true
                else -> if (sawBonding) return false
            }
            delay(BOND_POLL_MS)
        }
        return false
    }

    /**
     * Runs an FF05 access; on ATT 0x05/0x0F (or GATT_AUTH_FAIL) bonds and retries once (§2.9.2).
     * A device the phone was already bonded with that still refuses — or whose bond disappears
     * during pairing — is reported as BOND_MISMATCH (§2.9.6).
     */
    private suspend fun <T> withRfPairing(mac: String, op: suspend () -> Result<T>): Result<T> {
        val first = op()
        val e = first.exceptionOrNull() ?: return first
        if (!isPairingError(e)) return Result.failure(rfFailure(e))
        val wasBonded = bondState(mac) == android.bluetooth.BluetoothDevice.BOND_BONDED
        Log.w("Facade", "FF05 $mac needs pairing (${e.message}), bonded=$wasBonded — pairing and retrying")
        if (!awaitBonded(mac)) {
            val code = if (wasBonded) RF_ERR_BOND_MISMATCH else RF_ERR_PAIRING_FAILED
            return Result.failure(RfConfigFailure(code, "Pairing failed for FF05 on $mac", e))
        }
        delay(RF_RETRY_AFTER_BOND_MS)
        val second = op()
        val e2 = second.exceptionOrNull() ?: return second
        if (!isPairingError(e2)) return Result.failure(rfFailure(e2))
        val code = if (wasBonded) RF_ERR_BOND_MISMATCH else RF_ERR_PAIRING_FAILED
        return Result.failure(RfConfigFailure(code, "FF05 still refused after pairing on $mac: ${e2.message}", e2))
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun rfReadOnce(s: Session): Result<Pair<Int, Int>> =
        kotlinx.coroutines.suspendCancellableCoroutine { c ->
            s.gatt.readCharacteristic(UuidConstants.LCS_SERVICE, UuidConstants.LCS_RF_CONFIG) { r ->
                val mapped = r.fold(
                    onSuccess = { bytes ->
                        RfConfigCodec.decode(bytes)?.let { Result.success(it) }
                            ?: Result.failure(RfConfigFailure(RF_ERR_OTHER, "Unexpected FF05 length ${bytes.size}"))
                    },
                    onFailure = { Result.failure(it) }
                )
                if (c.isActive) c.resume(mapped)
            }
        }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun rfWriteOnce(s: Session, value: ByteArray): Result<Unit> =
        kotlinx.coroutines.suspendCancellableCoroutine { c ->
            s.gatt.writeCharacteristicAndWait(
                UuidConstants.LCS_SERVICE, UuidConstants.LCS_RF_CONFIG, value,
                android.bluetooth.BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) { r -> if (c.isActive) c.resume(r) }
        }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun rfRead(mac: String, s: Session): Result<Pair<Int, Int>> = withRfPairing(mac) { rfReadOnce(s) }

    /** FF05 write (pairing if needed) followed by a read-back — the read-back decides success (§2.9.2). */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun rfWriteVerified(mac: String, s: Session, channel: Int, panId: Int): Result<Pair<Int, Int>> {
        val value = RfConfigCodec.encode(channel, panId)
        Log.i("Facade", "FF05 write $mac ch=$channel pan=0x${"%04X".format(panId)}")
        withRfPairing(mac) { rfWriteOnce(s, value) }.onFailure { return Result.failure(it) }
        val got = rfRead(mac, s).getOrElse { return Result.failure(it) }
        return if (got == (channel to panId)) Result.success(got)
        else Result.failure(RfConfigFailure(RF_ERR_VERIFY_MISMATCH,
            "Read back ch=${got.first} pan=0x${"%04X".format(got.second)} differs from written value"))
    }

    private fun rfSessionOrFailure(mac: String): Result<Session> {
        val s = sessions[mac]
        if (s == null || !isConnected(mac)) return Result.failure(RfConfigFailure(RF_ERR_NOT_CONNECTED, "Not connected: $mac"))
        if (!isRfConfigSupported(mac)) return Result.failure(RfConfigFailure(RF_ERR_NOT_SUPPORTED, "FF05 RF Config not found on $mac"))
        return Result.success(s)
    }

    /**
     * Reads FF05 → (channel, panId). If the link must be encrypted the SDK pairs and retries
     * once. Failures are [RfConfigFailure].
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readRfConfig(mac: String, onResult: (Result<Pair<Int, Int>>) -> Unit) {
        requireInit()
        val s = rfSessionOrFailure(mac).getOrElse { onResult(Result.failure(it)); return }
        scope.launch { onResult(runCatching { rfRead(mac, s) }.getOrElse { Result.failure(rfFailure(it)) }) }
    }

    /**
     * Writes FF05 (Write With Response, pairing first if needed), then reads it back — the
     * read-back is the success test (§2.9.2). Result is the value read back. Refused while a
     * broadcast runs through [mac].
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun writeRfConfig(mac: String, channel: Int, panId: Int, onResult: (Result<Pair<Int, Int>>) -> Unit) {
        requireInit()
        if (!RfConfigCodec.isValid(channel, panId)) {
            onResult(Result.failure(RfConfigFailure(RF_ERR_INVALID_VALUE, "channel 11..26, panId 0..0xFFFE"))); return
        }
        val s = rfSessionOrFailure(mac).getOrElse { onResult(Result.failure(it)); return }
        if (isRfConfigBroadcasting(mac)) {
            onResult(Result.failure(RfConfigFailure(RF_ERR_BROADCASTING, "Finish the RF broadcast first"))); return
        }
        scope.launch {
            onResult(runCatching { rfWriteVerified(mac, s, channel, panId) }.getOrElse { Result.failure(rfFailure(it)) })
        }
    }

    /**
     * Starts an RF_CONFIG_ANNOUNCE broadcast through relay [mac] (v2.3 §2.7.3): one sessionId,
     * a new effectIndex every [periodMs], for [windowMs]. Meanwhile every other FF01/FF02/FF03/FF0A
     * write to [mac] is refused and a running timeline / effect sequence is stopped.
     *
     * The end is handled here (§2.7.7): on [finishRfConfigBroadcast] or when the window elapses
     * ANNOUNCE stops and the relay's own FF05 is written and verified (APPLYING_RELAY → FINISHED /
     * TIMED_OUT, or FAILED with an RF_ERR_* code). CANCEL is sent only by [cancelRfConfigBroadcast].
     * Returns the sessionId, or 0 if it could not start.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun startRfConfigBroadcast(
        mac: String,
        channel: Int,
        panId: Int,
        windowMs: Long,
        periodMs: Long,
        onUpdate: (state: Int, sessionId: Int, remainingMs: Long, sentCount: Int, errorCode: Int) -> Unit
    ): Int {
        requireInit()
        require(windowMs > 0 && periodMs > 0) { "windowMs and periodMs must be > 0" }
        RfConfigCodec.requireValid(channel, panId)
        val s = sessions[mac] ?: return 0
        if (!isConnected(mac) || !s.control.isControlSupported() || !isRfConfigSupported(mac) ||
            s.gatt.repeaterLink || rfBroadcasts.containsKey(mac)) return 0

        val prefs = appContext.getSharedPreferences(RF_PREFS, Context.MODE_PRIVATE)
        val sessionId = ControlFrame.nextSessionId(prefs.getInt(RF_PREF_SESSION, 0).takeIf { it in 1..255 })
        prefs.edit().putInt(RF_PREF_SESSION, sessionId).apply()

        val b = RfBroadcast(sessionId, channel, panId, onUpdate)
        rfBroadcasts[mac] = b
        // Stop anything that would release the waiting wands, then block further payloads.
        runCatching { s.led.stopTimeline() }
        runCatching { s.led.stop() }
        runCatching { s.group.cancelBurst() }
        s.gatt.blockLcsWrites = true
        Log.i("Facade", "RF broadcast start $mac ch=$channel pan=0x${"%04X".format(panId)} session=$sessionId window=${windowMs}ms")

        b.job = scope.launch {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            while (!b.stopping.get()) {
                val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                if (elapsed >= windowMs) {
                    if (b.stopping.compareAndSet(false, true)) applyRelayRfConfig(mac, b, RF_BCAST_TIMED_OUT)
                    return@launch
                }
                if (!isConnected(mac)) {
                    if (b.stopping.compareAndSet(false, true)) endRfBroadcast(mac, b, RF_BCAST_FAILED, RF_ERR_NOT_CONNECTED)
                    return@launch
                }
                if (s.control.sendRfAnnounce(channel, panId, sessionId)) b.sent++
                if (!b.stopping.get()) runCatching { onUpdate(RF_BCAST_RUNNING, sessionId, windowMs - elapsed, b.sent, -1) }
                delay(periodMs)
            }
        }
        return sessionId
    }

    /**
     * Normal end (§2.7.7 step 4-6): stops ANNOUNCE (no CANCEL — wands release by themselves 5 s
     * later), then writes and verifies the relay's FF05 with the broadcast's channel / PAN.
     */
    fun finishRfConfigBroadcast(mac: String): Boolean {
        val b = rfBroadcasts[mac] ?: return false
        if (!b.stopping.compareAndSet(false, true)) return false
        b.job?.cancel()
        scope.launch { applyRelayRfConfig(mac, b, RF_BCAST_FINISHED) }
        return true
    }

    @SuppressLint("MissingPermission")
    private suspend fun applyRelayRfConfig(mac: String, b: RfBroadcast, successState: Int) {
        runCatching { b.onUpdate(RF_BCAST_APPLYING_RELAY, b.sessionId, 0L, b.sent, -1) }
        val s = sessions[mac]
        if (s == null || !isConnected(mac)) { endRfBroadcast(mac, b, RF_BCAST_FAILED, RF_ERR_NOT_CONNECTED); return }
        val result = try {
            rfWriteVerified(mac, s, b.channel, b.panId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(rfFailure(t))
        }
        result.fold(
            onSuccess = {
                Log.i("Facade", "RF broadcast $mac: relay moved to ch=${b.channel} pan=0x${"%04X".format(b.panId)}")
                endRfBroadcast(mac, b, successState, -1)
            },
            onFailure = { t ->
                Log.w("Facade", "RF broadcast $mac: relay FF05 failed — ${t.message}")
                endRfBroadcast(mac, b, RF_BCAST_FAILED, (t as? RfConfigFailure)?.code ?: RF_ERR_OTHER)
            }
        )
    }

    /** Abort: stops ANNOUNCE and sends RF_CONFIG_CANCEL for this session 3 times, 150 ms apart. The relay keeps its channel. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun cancelRfConfigBroadcast(mac: String): Boolean {
        val b = rfBroadcasts[mac] ?: return false
        if (!b.stopping.compareAndSet(false, true)) return false
        b.job?.cancel()
        val control = sessions[mac]?.control
        scope.launch {
            if (control != null && isConnected(mac)) {
                repeat(RF_CANCEL_REPEAT) { i ->
                    runCatching { control.sendRfCancel(b.sessionId) }
                    if (i < RF_CANCEL_REPEAT - 1) delay(RF_CANCEL_INTERVAL_MS)
                }
            }
            endRfBroadcast(mac, b, RF_BCAST_CANCELLED, -1)
        }
        return true
    }

    private fun endRfBroadcast(mac: String, b: RfBroadcast, state: Int, errorCode: Int) {
        if (!b.ended.compareAndSet(false, true)) return
        rfBroadcasts.remove(mac, b)
        sessions[mac]?.gatt?.blockLcsWrites = false
        Log.i("Facade", "RF broadcast end $mac session=${b.sessionId} state=$state error=$errorCode sent=${b.sent}")
        runCatching { b.onUpdate(state, b.sessionId, 0L, b.sent, errorCode) }
    }

    // ============================================================================================
    // Bond mismatch (§2.9.6)
    // ============================================================================================

    /** Bond state of each device when its connection was started (to recognize a lost bond). */
    private val bondedAtConnect = ConcurrentHashMap<String, Boolean>()

    /**
     * True if a link to [mac] that ended with [gattStatus] looks like a bond mismatch: the phone
     * was bonded when connecting and the link failed authentication (HCI 0x05 Authentication
     * Failure / 0x06 PIN or Key Missing), or the phone's bond disappeared meanwhile.
     */
    private fun looksLikeBondMismatch(mac: String, gattStatus: Int): Boolean {
        if (bondedAtConnect[mac] != true) return false
        return gattStatus == 0x05 || gattStatus == 0x06 ||
            (gattStatus != 0 && bondState(mac) == android.bluetooth.BluetoothDevice.BOND_NONE)
    }

    /** Thrown to `connect`'s onFailed when [looksLikeBondMismatch]. Mapped to the public BondMismatchException. */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    class BondMismatchFailure(val mac: String, cause: Throwable?) :
        Exception("Bond mismatch with $mac: remove the device in the phone's Bluetooth settings and connect again", cause)

    // ============================================================================================
    // Group Setting (Glowsync group mapping spec v2.0)
    // ============================================================================================

    /**
     * Writes a raw 20-byte GroupSetup frame (LSEffectPayload.toByteArray(), msgType=GROUP_SETUP)
     * to FF02, bypassing [LedControlManager]'s msgType rewrite and coalescing. Group *control*
     * frames (msgType=EFFECT + groupMask) are ordinary effect payloads and go through
     * [sendEffectTo] instead — this method exists only for `Device.sendGroupSetting`.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendGroupSettingTo(mac: String, bytes20: ByteArray): Boolean {
        requireInit()
        require(bytes20.size == 20) { "Group payload must be 20 bytes" }
        if (!isConnected(mac)) return false
        return requireSession(mac).group.sendPayload(bytes20)
    }

    // ============================================================================================
    // OTA
    // ============================================================================================

    /** OTA type codes shared with the public `OtaType` enum (by value, not ordinal). */
    const val OTA_TYPE_AUTO = 0
    const val OTA_TYPE_TELINK = 1
    const val OTA_TYPE_SMP = 2

    /** Delay between closing the SDK's GATT session and the SMP library connecting. */
    private const val SMP_HANDOVER_DELAY_MS = 500L

    /**
     * OTA type of a connected device from its GATT services: [OTA_TYPE_TELINK] (wands, Telink
     * OTA service), [OTA_TYPE_SMP] (relay / repeater, SMP service), or [OTA_TYPE_AUTO] (= unknown:
     * not connected or neither service).
     */
    fun detectOtaType(mac: String): Int {
        val g = sessions[mac]?.gatt ?: return OTA_TYPE_AUTO
        // SMP first: relays/repeaters can also expose the Telink OTA service UUID without its
        // data characteristic (seen on a v2.3 relay, 12/7), so the service alone is not proof.
        return when {
            g.hasService(UuidConstants.SMP_SERVICE) -> OTA_TYPE_SMP
            g.hasCharacteristic(UuidConstants.OTA_SERVICE, UuidConstants.OTA_DATA) -> OTA_TYPE_TELINK
            else -> OTA_TYPE_AUTO
        }
    }

    /** (major, minor, revision) from an MCUboot image header, or null if not an MCUboot image. */
    fun readSmpImageVersion(firmware: ByteArray): Triple<Int, Int, Int>? =
        if (SmpImage.isMcuBootImage(firmware)) SmpImage.version(firmware).let { Triple(it.major, it.minor, it.revision) } else null

    /** True if the app ships `no.nordicsemi.android:mcumgr-ble` (needed for SMP updates). */
    fun isSmpOtaLibraryAvailable(): Boolean = isSmpLibraryAvailable()

    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun startOta(
        mac: String,
        firmware: ByteArray,
        preferredMtu: Int = 247,
        startOpcodes: ByteArray? = null,
        otaType: Int = OTA_TYPE_AUTO,
        onProgress: (Int) -> Unit,
        onResult: (Result<Unit>) -> Unit
    ) {
        requireInit()
        if (!isConnected(mac)) error("Not connected: $mac")
        val type = if (otaType == OTA_TYPE_AUTO) detectOtaType(mac) else otaType
        when (type) {
            OTA_TYPE_SMP -> { startSmpOta(mac, firmware, onProgress, onResult); return }
            OTA_TYPE_TELINK -> Unit
            else -> {
                val services = sessions[mac]?.gatt?.serviceSummary().orEmpty()
                Log.i("Facade", "No OTA path on $mac. GATT: $services")
                onResult(Result.failure(IllegalStateException("No OTA service (Telink data char or SMP) on $mac. GATT: $services")))
                return
            }
        }
        val s = requireSession(mac)
        val otaMgr = s.ota ?: OtaManager(s.gatt).also { mgr -> sessions[mac] = s.copy(ota = mgr) }
        otaMgr.start(
            serviceUuid = UuidConstants.OTA_SERVICE,
            dataCharUuid = UuidConstants.OTA_DATA,
            firmware = firmware,
            preferredMtu = preferredMtu,
            startOpcodes = startOpcodes,
            onProgress = onProgress,
            onResult = onResult
        )
    }

    /**
     * Relay / repeater update (v2.3 §4.9). Validates everything first, then closes the SDK's own
     * GATT session (the device allows one connection) and lets [SmpOtaEngine] connect, upload in
     * TEST_ONLY mode and verify the new image. [connect] is refused for [mac] until it finishes.
     */
    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun startSmpOta(
        mac: String,
        firmware: ByteArray,
        onProgress: (Int) -> Unit,
        onResult: (Result<Unit>) -> Unit
    ) {
        val problem = when {
            smpUpdates.containsKey(mac) -> "SMP update already in progress on $mac"
            !isSmpLibraryAvailable() ->
                "SMP update needs the Nordic library: add implementation(\"no.nordicsemi.android:mcumgr-ble:2.2.2\") to the app"
            sessions[mac]?.gatt?.hasService(UuidConstants.SMP_SERVICE) != true -> "Device $mac has no SMP service"
            !SmpImage.isMcuBootImage(firmware) -> "Not an MCUboot image (signed .bin expected)"
            else -> SmpImageCheck.problem(firmware)?.let { "Invalid MCUboot image: $it" }
        }
        if (problem != null) {
            onResult(Result.failure(IllegalStateException(problem)))
            return
        }
        val engine = SmpOtaEngine(appContext, mac)
        smpUpdates[mac] = engine
        Log.i("Facade", "SMP OTA $mac: closing SDK GATT session, image ${SmpImage.version(firmware)}")
        disconnect(mac)
        scope.launch {
            delay(SMP_HANDOVER_DELAY_MS)
            engine.start(firmware, onProgress) { result ->
                smpUpdates.remove(mac, engine)
                onResult(result)
            }
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun abortOta(mac: String) {
        requireInit()
        smpUpdates[mac]?.let { it.abort(); return }
        sessions[mac]?.ota?.abort()
    }

    /** True while a relay / repeater SMP update runs on [mac] (the SDK is not connected meanwhile). */
    fun isSmpOtaInProgress(mac: String): Boolean = smpUpdates.containsKey(mac)

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun otaState(mac: String): Flow<Int> {
        requireInit()
        smpUpdates[mac]?.let { engine -> return engine.state.map { it.ordinal } }
        val s = requireSession(mac)
        val stateFlow: StateFlow<OtaState> =
            s.ota?.state ?: error("OTA Manager not initialized for $mac")
        return stateFlow.map { it.ordinal }
    }

    // ============================================================================================
    // 연결 상태 조회 유틸
    // ============================================================================================

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun connectedList(): List<Triple<String, String?, Int?>> {
        requireInit()
        return sessions.keys
            .filter { mac ->
                val name = lastSeenName[mac]
                val rssi = lastSeenRssi[mac]
                isDeviceAllowed(mac, name, rssi)
            }
            .map { mac ->
                Triple(
                    mac,
                    lastSeenName[mac],
                    lastSeenRssi[mac]
                )
            }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun connectedCount(): Int {
        requireInit()
        return connectedList().size
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun bondedList(): List<Pair<String, String?>> {
        requireInit()
        // listBondedSync은 adapter.bondedDevices를 동기적으로 조회하므로 직접 반환
        return bond.listBondedSync(appContext)
            .filter { (mac, name) -> isDeviceAllowed(mac, name, null) }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun bondedCount(): Int {
        requireInit()
        return bondedList().size
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun isConnected(mac: String): Boolean {
        requireInit()
        val session = sessions[mac] ?: return false
        return runCatching { session.gatt.isConnected() }.getOrDefault(false)
    }

    /** Returns the device name from the in-session cache (scan advertising or BT stack). */
    fun getCachedDeviceName(mac: String): String? {
        requireInit()
        return lastSeenName[mac]
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun isBonded(mac: String): Boolean {
        requireInit()
        return bondedList().any { (addr, _) -> addr == mac }
    }

    // ============================================================================================
    // EFX
    // ============================================================================================

    @JvmStatic fun efxMagic(): String = EfxBinary.MAGIC
    @JvmStatic fun efxVersion(): Int = EfxBinary.VERSION
    @JvmStatic fun efxReserved(): ByteArray = EfxBinary.RESERVED3

    @JvmStatic
    fun efxEncode(musicId: Int, frames: List<Pair<Long, ByteArray>>): ByteArray {
        return EfxBinary.encode(
            magic = EfxBinary.MAGIC,
            version = EfxBinary.VERSION,
            reserved3 = EfxBinary.RESERVED3,
            musicId = musicId,
            frames = frames
        )
    }

    @JvmStatic
    fun efxInspect(bytes: ByteArray): Map<String, Long> {
        val p = EfxBinary.decode(bytes)
        return mapOf(
            "musicId" to (p.musicId.toLong() and 0xFFFF_FFFFL),
            "entryCount" to (p.entryCount.toLong() and 0xFFFF_FFFFL)
        )
    }

    @JvmStatic
    fun efxDecode(bytes: ByteArray): DecodedEfx {
        val p = EfxBinary.decode(bytes)
        return DecodedEfx(
            magic = p.magic,
            version = p.version,
            reserved3 = p.reserved3,
            musicId = p.musicId,
            entryCount = p.entryCount,
            frames = p.frames
        )
    }

    data class DecodedEfx(
        val magic: String,
        val version: Int,
        val reserved3: ByteArray,
        val musicId: Int,
        val entryCount: Int,
        val frames: List<Pair<Long, ByteArray>>
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DecodedEfx) return false
            return magic == other.magic &&
                    version == other.version &&
                    reserved3.contentEquals(other.reserved3) &&
                    musicId == other.musicId &&
                    entryCount == other.entryCount &&
                    frames == other.frames
        }

        override fun hashCode(): Int {
            var result = magic.hashCode()
            result = 31 * result + version
            result = 31 * result + reserved3.contentHashCode()
            result = 31 * result + musicId
            result = 31 * result + entryCount
            result = 31 * result + frames.hashCode()
            return result
        }

        override fun toString(): String {
            return "DecodedEfx(magic=$magic, version=$version, reserved3.size=${reserved3.size}, " +
                    "musicId=$musicId, entryCount=$entryCount, frames=${frames.size})"
        }
    }

    // ============================================================================================
    // MusicId
    // ============================================================================================

    @JvmStatic
    fun musicIdFromFile(file: java.io.File): Int =
        MusicIdProvider.fromFile(file)

    @JvmStatic
    fun musicIdFromStream(stream: java.io.InputStream, filenameHint: String? = null): Int =
        MusicIdProvider.fromStream(stream, filenameHint)

    @JvmStatic
    fun musicIdFromUri(context: Context, uri: android.net.Uri): Int =
        MusicIdProvider.fromUri(context, uri)

    // ============================================================================================
    // Bond
    // ============================================================================================

    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun ensureBond(mac: String, onDone: () -> Unit, onFailed: (Throwable) -> Unit) {
        requireInit()
        bond.ensureBond(appContext, mac, onDone, onFailed)
    }

    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun removeBond(mac: String, onResult: (Result<Unit>) -> Unit) {
        requireInit()
        bond.removeBond(appContext, mac, onResult)
    }

    /** onConnected fires only after DIS read completes or this timeout elapses. */
    private const val DEVICE_INFO_TIMEOUT_MS = 10_000L
}