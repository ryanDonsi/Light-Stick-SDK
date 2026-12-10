package com.lightstick.internal.ble

import android.Manifest
import android.bluetooth.*
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import com.lightstick.internal.ble.queue.CmdQueueConfig
import com.lightstick.internal.ble.queue.CommandInterval
import com.lightstick.internal.ble.queue.CommandQueueSnapshot
import com.lightstick.internal.ble.queue.CmdQueueManager
import com.lightstick.internal.ble.queue.OverflowPolicy
import com.lightstick.internal.util.Log
import com.lightstick.internal.util.Perms
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 단일 기기(MAC 1개)와의 GATT 세션을 관리하는 클라이언트.
 *
 * 핵심 포인트:
 * - 연결은 항상 하나만 유지. 새로 연결 시 기존 세션 정리.
 * - 쓰기/읽기는 내부 직렬 큐(CmdQueueManager)로 순차 처리하여 충돌 방지.
 * - **Coalesce 지원**: 같은 키(coalesceKey)를 가진 대기 작업을 최신 데이터로 치환해
 *   지연을 최소화할 수 있음(replaceIfSameKey=true).
 * - 퍼미션은 모든 퍼블릭 API에서 보강(ensureBtConnect).
 * - AutoCloseable 구현: 리소스를 안전하게 정리.
 *
 * 실패/즉시 false 반환 대표 사례:
 * - gatt == null (연결 전/해제 후)
 * - 서비스/캐릭터리스틱 미발견 (서비스 디스커버리 전/UUID 불일치)
 */
@Suppress("DEPRECATION")
internal class GattClient(
    private val context: Context,
    /** Minimum interval between completed GATT commands per device, read on every command. */
    commandIntervalMs: () -> Long = { CommandInterval.DEFAULT_MS },
    /** Maximum pending commands per device queue, read on every enqueue. */
    commandQueueSize: () -> Int = { CommandInterval.DEFAULT_QUEUE_SIZE }
) : AutoCloseable {

    // Connect / disconnect / cleanup and connection-state handling all run on the SDK's BLE thread,
    // the same thread that drives the command queue, so they never race each other.
    private val bleHandler = BleThread.handler

    private companion object {
        /** LCS characteristics that carry payloads to the wands (blocked during an RF broadcast). */
        val BLOCKABLE_LCS_CHARS = setOf(
            UuidConstants.LCS_COLOR, UuidConstants.LCS_PAYLOAD,
            UuidConstants.LCS_GAME_CMD, UuidConstants.LCS_CONTROL
        )
        /** API 32 이하에서 write*()가 false를 돌려준 경우(BluetoothStatusCodes에 없는 값). */
        const val LEGACY_START_FAILED = -1
        const val BUSY_RETRY_MAX = 3
        const val BUSY_RETRY_DELAY_MS = 10L

        /** 연결 수립 중 한 번 다시 시도할 만한 일시적 실패: 133(GATT_ERROR), 0x3E(CONN_FAILED_ESTABLISH). */
        val RETRYABLE_CONNECT_STATUS = setOf(0x85, 0x3E)
        const val CONNECT_RETRY_DELAY_MS = 500L
    }

    private val bluetoothManager: BluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter = bluetoothManager.adapter

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var currentAddress: String? = null

    private var connectionStateListener: ((address: String, newState: Int, gattStatus: Int) -> Unit)? = null

    private data class ConnectCallbacks(
        val onConnected: () -> Unit,
        val onFailed: (Throwable) -> Unit
    )

    private val pendingConnect = ConcurrentHashMap<String, ConnectCallbacks>()
    private val pendingMtu = ConcurrentHashMap<String, (Result<Int>) -> Unit>()
    private val pendingRead = ConcurrentHashMap<String, (Result<ByteArray>) -> Unit>()
    private val pendingEnableNotify = ConcurrentHashMap<String, (Result<Unit>) -> Unit>()
    private val pendingDescWrite = ConcurrentHashMap<String, (Result<Unit>) -> Unit>()
    private val pendingWriteAck = ConcurrentHashMap<String, (Result<Unit>) -> Unit>()

    /**
     * While true, FF01/FF02/FF03/FF0A writes are refused unless `bypassLcsBlock` is set.
     * Set during an RF channel/PAN broadcast (v2.3 §2.7.3-4): any other payload would release
     * the wands waiting for the button press.
     */
    @Volatile var blockLcsWrites: Boolean = false

    /** True for a repeater (name "… RP"): FF01/FF02/FF03/FF0A writes are always refused (§2.8.3). */
    @Volatile var repeaterLink: Boolean = false

    private val notificationListeners = ConcurrentHashMap<java.util.UUID, (ByteArray) -> Unit>()

    private val connectTimeouts = ConcurrentHashMap<String, Runnable>()

    /** 이번 연결 시도에서 GATT 캐시 갱신 + 재탐색을 이미 했는지 (BLE 스레드에서만 접근). */
    private var cacheRefreshTried = false

    /** 이번 연결 시도에서 일시적 실패(133/0x3E) 재시도를 이미 했는지 (BLE 스레드에서만 접근). */
    private var connectRetried = false

    private val queueManager = CmdQueueManager(
        CmdQueueConfig(
            minIntervalMs = CommandInterval.DEFAULT_MS,
            maxQueueSizePerAddress = CommandInterval.DEFAULT_QUEUE_SIZE,
            overflowPolicy = OverflowPolicy.DROP_OLDEST
        ),
        commandIntervalMs,
        commandQueueSize
    )

    // ============================================================================================
    // Public API
    // ============================================================================================

    /**
     * 현재 연결된 디바이스의 MAC 주소를 반환합니다.
     */
    fun getCurrentAddress(): String? = currentAddress

    /** Counters of the command queue for [address] (pending / peak / dropped / replaced / executed). */
    fun queueStats(address: String): CommandQueueSnapshot = queueManager.stats(address)

    /** Zeroes the command-queue counters for [address]. */
    fun resetQueueStats(address: String) = queueManager.resetStats(address)

    fun addNotificationListener(charUuid: java.util.UUID, listener: (ByteArray) -> Unit) {
        notificationListeners[charUuid] = listener
    }

    fun removeNotificationListener(charUuid: java.util.UUID) {
        notificationListeners.remove(charUuid)
    }

    /**
     * 연결 상태 변경 리스너를 설정합니다.
     */
    fun setConnectionStateListener(
        listener: ((address: String, newState: Int, gattStatus: Int) -> Unit)?
    ) {
        this.connectionStateListener = listener
    }

    /**
     * 지정 MAC 주소로 GATT 연결을 시작.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun connect(
        address: String,
        onConnected: () -> Unit,
        onFailed: (Throwable) -> Unit
    ) {
        Perms.ensureBtConnect(context)
        bleHandler.post {
            cleanup()

            val device = bluetoothAdapter.getRemoteDevice(address)
            cacheRefreshTried = false
            connectRetried = false
            val cb = ConnectCallbacks(onConnected, onFailed)
            pendingConnect[address] = cb

            val timeout = Runnable {
                val removed = pendingConnect.remove(address)
                if (removed != null) {
                    removed.onFailed(IllegalStateException("Connect timeout"))
                    cleanup()
                }
            }
            connectTimeouts[address] = timeout
            bleHandler.postDelayed(timeout, 10_000)

            try {
                gatt = device.connectGatt(
                    context,
                    false,
                    gattCallback,
                    BluetoothDevice.TRANSPORT_LE
                )
                currentAddress = address
            } catch (e: Throwable) {
                connectTimeouts.remove(address)?.let { bleHandler.removeCallbacks(it) }
                pendingConnect.remove(address)
                onFailed(e)
            }
        }
    }

    /**
     * 현재 GATT 연결 해제.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun disconnect() {
        Perms.ensureBtConnect(context)
        bleHandler.post { cleanup() }
    }

    /**
     * AutoCloseable 구현: 모든 리소스를 정리하고 종료합니다.
     */
    override fun close() {
        // May be called from a GATT binder callback (remote disconnect) or the main thread.
        BleThread.execute { cleanup() }
    }

    /**
     * 내부 정리 메서드
     */
    private fun cleanup() {
        val addr = currentAddress

        if (addr != null) {
            // Fails the in-flight and pending queued commands (reads, CCCD writes, OTA writes)
            // through their onAbort, so their callers do not wait forever.
            queueManager.clear(addr)
            connectTimeouts.remove(addr)?.let { bleHandler.removeCallbacks(it) }
            pendingConnect.remove(addr)
            pendingMtu.remove(addr)?.invoke(Result.failure(IllegalStateException("Disconnected")))
            pendingRead.remove(addr)
            pendingEnableNotify.remove(addr)
            pendingDescWrite.remove(addr)
            pendingWriteAck.remove(addr)
        }
        notificationListeners.clear()

        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: SecurityException) {
        } catch (_: Throwable) {
        }

        gatt = null
        currentAddress = null
    }

    /**
     * 현재 세션 연결 여부.
     */
    @Suppress("unused")
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun isConnected(): Boolean {
        Perms.ensureBtConnect(context)
        return gatt?.let {
            bluetoothManager.getConnectionState(it.device, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED
        } == true
    }

    /**
     * Returns true if the connected device exposes [serviceUuid].
     * Safe to call from any thread; returns false if not connected or services not discovered.
     */
    fun hasService(serviceUuid: java.util.UUID): Boolean = gatt?.getService(serviceUuid) != null

    /**
     * Returns true if the connected device exposes [charUuid] under [serviceUuid].
     * Safe to call from any thread; returns false if not connected or services not discovered.
     */
    fun hasCharacteristic(serviceUuid: java.util.UUID, charUuid: java.util.UUID): Boolean =
        gatt?.getService(serviceUuid)?.getCharacteristic(charUuid) != null

    /** Discovered services and their characteristics, for diagnostics ("svc[char,char] ..."). */
    fun serviceSummary(): String =
        gatt?.services?.joinToString(" ") { svc ->
            svc.uuid.toString() + svc.characteristics.joinToString(",", "[", "]") { it.uuid.toString() }
        } ?: "(not connected)"

    /**
     * MTU 변경 요청 (API 21+).
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun requestMtu(mtu: Int, onResult: (Result<Int>) -> Unit): Boolean {
        Perms.ensureBtConnect(context)
        val g = gatt ?: return false

        val address = g.device.address
        val cb = once(onResult)
        // MTU 교환도 GATT 작업이라 진행 중인 읽기/쓰기와 겹치면 스택이 거부(false/BUSY)한다.
        // 다른 명령과 같은 큐로 직렬화하고, 응답(onMtuChanged)을 받아야 끝나므로 간격은 적용하지 않는다.
        queueManager.enqueue(
            address, "mtu", bypassMinInterval = true,
            onAbort = { e -> pendingMtu.remove(address, cb); cb(Result.failure(e)) }
        ) {
            pendingMtu[address] = cb
            try {
                if (!g.requestMtu(mtu)) {
                    pendingMtu.remove(address, cb)
                    cb(Result.failure(IllegalStateException("requestMtu() returned false")))
                    queueManager.signalComplete(address)
                }
            } catch (e: Throwable) {
                pendingMtu.remove(address, cb)
                cb(Result.failure(e))
                queueManager.signalComplete(address)
            }
        }
        return true
    }

    // ============================================================================================
    // Read
    // ============================================================================================

    /**
     * ✅ 특성 읽기 (address 파라미터 제거)
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun readCharacteristic(
        serviceUuid: UUID,
        charUuid: UUID,
        onResult: (Result<ByteArray>) -> Unit
    ) {
        Perms.ensureBtConnect(context)
        val g = gatt ?: run {
            onResult(Result.failure(IllegalStateException("Not connected")))
            return
        }

        val address = g.device.address

        val chr = findCharacteristic(g, serviceUuid, charUuid) ?: run {
            onResult(Result.failure(IllegalStateException("Characteristic not found")))
            return
        }

        val cb = once(onResult)
        queueManager.enqueue(
            address = address,
            operation = "read",
            // 읽기는 응답(onCharacteristicRead)을 받아야 끝나므로 스스로 속도가 조절된다.
            // 이펙트 프레임용 최소 간격을 적용하면 연결 직후 DIS/BAS 읽기만 느려진다.
            bypassMinInterval = true,
            onAbort = { e -> pendingRead.remove(address, cb); cb(Result.failure(e)) }
        ) {
            pendingRead[address] = cb
            try {
                val success = g.readCharacteristic(chr)
                if (!success) {
                    pendingRead.remove(address, cb)
                    cb(Result.failure(IllegalStateException("readCharacteristic() returned false")))
                    queueManager.signalComplete(address)
                }
            } catch (e: Throwable) {
                pendingRead.remove(address, cb)
                cb(Result.failure(e))
                queueManager.signalComplete(address)
            }
        }
    }

    // ============================================================================================
    // Write
    // ============================================================================================

    /**
     * ✅ 특성 쓰기 (address 파라미터 제거, 내부적으로 gatt.device.address 사용)
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun writeCharacteristic(
        serviceUuid: UUID,
        charUuid: UUID,
        data: ByteArray,
        writeType: Int = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
        replaceIfSameKey: Boolean = false,
        coalesceKey: String? = null,
        bypassLcsBlock: Boolean = false
    ): Boolean {
        Perms.ensureBtConnect(context)
        val g = gatt ?: return false
        if (((blockLcsWrites && !bypassLcsBlock) || repeaterLink) && serviceUuid == UuidConstants.LCS_SERVICE && charUuid in BLOCKABLE_LCS_CHARS) {
            Log.w("[GattClient] LCS 쓰기 차단 (${if (repeaterLink) "리피터" else "RF 설정 방송 중"}): ${charUuid.toString().takeLast(8)}")
            return false
        }

        val address = g.device.address  // ✅ 내부에서 주소 가져오기

        val chr = findCharacteristic(g, serviceUuid, charUuid) ?: return false

        val key = coalesceKey ?: "$serviceUuid/$charUuid"
        val charShort = charUuid.toString().takeLast(8)
        Log.d { "[GattClient] writeCharacteristic enqueue: $address char=$charShort key=$key bytes=${data.toHexList()}" }

        queueManager.enqueue(
            address = address,
            operation = "write",
            replaceIfSameKey = replaceIfSameKey,
            coalesceKey = key
        ) {
            Log.d { "[GattClient] writeCharacteristic START: $address char=$charShort bytes=${data.toHexList()}" }
            startGattOp(g, "writeCharacteristic", { writeChr(g, chr, data, writeType) }) { e ->
                Log.w("[GattClient] writeCharacteristic FAILED: $address char=$charShort ${e.message} bytes=${data.toHexList()}")
                queueManager.signalComplete(address)
            }
        }
        return true
    }

    /**
     * OTA 전용: 쓰기 완료(onCharacteristicWrite)를 기다리는 버전.
     * 일반 writeCharacteristic은 큐에 등록만 하고 즉시 반환하지만,
     * 이 함수는 실제 BLE write 콜백 후 onResult를 호출한다.
     * OTA처럼 패킷 단위 순서 보장이 필수인 경우에만 사용.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun writeCharacteristicAndWait(
        serviceUuid: UUID,
        charUuid: UUID,
        data: ByteArray,
        writeType: Int = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
        onResult: (Result<Unit>) -> Unit
    ) {
        Perms.ensureBtConnect(context)
        val g = gatt ?: run {
            onResult(Result.failure(IllegalStateException("Not connected")))
            return
        }
        val address = g.device.address
        val chr = findCharacteristic(g, serviceUuid, charUuid) ?: run {
            onResult(Result.failure(IllegalStateException("OTA characteristic not found: $charUuid")))
            return
        }

        // OTA 쓰기는 write ACK 를 받은 뒤에야 다음 패킷을 보내므로 스스로 속도가 조절된다.
        // 이펙트 프레임용 최소 전송 간격을 적용하면 패킷마다 대기해 OTA 전체 시간 제한(0x0D)을 넘길 수 있어 예외로 둔다.
        val cb = once(onResult)
        queueManager.enqueue(
            address, "ota-write", bypassMinInterval = true,
            onAbort = { e -> pendingWriteAck.remove(address, cb); cb(Result.failure(e)) }
        ) {
            pendingWriteAck[address] = cb
            startGattOp(g, "writeCharacteristic", { writeChr(g, chr, data, writeType) }) { e ->
                pendingWriteAck.remove(address, cb)
                cb(Result.failure(e))
                queueManager.signalComplete(address)
            }
        }
    }

    // ============================================================================================
    // Notification / CCCD
    // ============================================================================================

    /**
     * ✅ Notification 활성화/비활성화 (address 파라미터 제거)
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun setCharacteristicNotification(
        serviceUuid: UUID,
        charUuid: UUID,
        enable: Boolean,
        onResult: (Result<Unit>) -> Unit
    ) {
        Perms.ensureBtConnect(context)
        val g = gatt ?: run {
            onResult(Result.failure(IllegalStateException("Not connected")))
            return
        }

        val address = g.device.address  // ✅ 내부에서 주소 가져오기

        val chr = findCharacteristic(g, serviceUuid, charUuid) ?: run {
            onResult(Result.failure(IllegalStateException("Characteristic not found")))
            return
        }

        try {
            val notifyOk = g.setCharacteristicNotification(chr, enable)
            if (!notifyOk) {
                onResult(Result.failure(IllegalStateException("setCharacteristicNotification returned false")))
                return
            }
        } catch (e: Throwable) {
            onResult(Result.failure(e))
            return
        }

        val desc = chr.getDescriptor(UuidConstants.CCCD) ?: run {
            onResult(Result.failure(IllegalStateException("CCCD not found")))
            return
        }

        val cb = once(onResult)
        queueManager.enqueue(
            address, "writeCCCD",
            // CCCD 쓰기는 응답(onDescriptorWrite)을 기다리는 write-with-response라 간격이 필요 없다.
            bypassMinInterval = true,
            onAbort = { e -> pendingDescWrite.remove(address, cb); cb(Result.failure(e)) }
        ) {
            val value = if (enable) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            pendingDescWrite[address] = cb

            startGattOp(g, "writeDescriptor", { writeDesc(g, desc, value) }) { e ->
                pendingDescWrite.remove(address, cb)
                cb(Result.failure(e))
                queueManager.signalComplete(address)
            }
        }
    }

    // ============================================================================================
    // 쓰기 시작 (API 33+ 새 API + BUSY 재시도)
    // ============================================================================================

    /**
     * 특성 쓰기를 시작하고 [BluetoothStatusCodes] 값을 돌려준다.
     *
     * API 33+에서는 값과 쓰기 타입을 인자로 넘기는 새 API를 쓴다 — 공유 객체인 `chr.value`/`chr.writeType`을
     * 고치지 않으므로 큐에서 앞뒤 명령의 값/타입이 섞일 일이 없다. 그 아래 버전은 기존 API를 쓰되
     * 값/타입 설정을 실행 직전(큐 스레드)에 한다.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun writeChr(g: BluetoothGatt, chr: BluetoothGattCharacteristic, data: ByteArray, writeType: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return g.writeCharacteristic(chr, data, writeType)
        }
        @Suppress("DEPRECATION")
        run {
            chr.writeType = writeType
            chr.value = data
            return if (g.writeCharacteristic(chr)) BluetoothStatusCodes.SUCCESS else LEGACY_START_FAILED
        }
    }

    /** 디스크립터 쓰기를 시작하고 [BluetoothStatusCodes] 값을 돌려준다([writeChr]과 같은 방식). */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun writeDesc(g: BluetoothGatt, desc: BluetoothGattDescriptor, value: ByteArray): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return g.writeDescriptor(desc, value)
        }
        @Suppress("DEPRECATION")
        run {
            desc.value = value
            return if (g.writeDescriptor(desc)) BluetoothStatusCodes.SUCCESS else LEGACY_START_FAILED
        }
    }

    /**
     * [start]로 GATT 쓰기를 시작한다. 큐 러너 안(BLE 스레드)에서 호출한다.
     *
     * API 33+가 `ERROR_GATT_WRITE_REQUEST_BUSY`를 돌려주면(스택이 이전 요청을 아직 처리 중) 바로 실패시키지
     * 않고 [BUSY_RETRY_DELAY_MS] 간격으로 최대 [BUSY_RETRY_MAX]번 다시 시도한다. 그 사이 세션이 바뀌었거나
     * 끝내 시작하지 못하면 [onFailure]를 한 번 부른다 — 호출자는 거기서 결과 콜백과 signalComplete를 처리한다.
     */
    private fun startGattOp(
        g: BluetoothGatt,
        name: String,
        start: () -> Int,
        attempt: Int = 0,
        onFailure: (Throwable) -> Unit
    ) {
        val rc = try {
            start()
        } catch (t: Throwable) {
            onFailure(t)
            return
        }
        when {
            rc == BluetoothStatusCodes.SUCCESS -> Unit
            rc == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY && attempt < BUSY_RETRY_MAX -> {
                Log.d { "[GattClient] $name busy — retry ${attempt + 1}/$BUSY_RETRY_MAX" }
                bleHandler.postDelayed({
                    if (gatt !== g) onFailure(IllegalStateException("$name aborted: session changed"))
                    else startGattOp(g, name, start, attempt + 1, onFailure)
                }, BUSY_RETRY_DELAY_MS)
            }
            rc == LEGACY_START_FAILED -> onFailure(IllegalStateException("$name returned false"))
            else -> onFailure(IllegalStateException("$name failed: status=$rc"))
        }
    }

    /**
     * 실패한 GATT 객체를 닫고 [CONNECT_RETRY_DELAY_MS] 뒤 같은 기기에 한 번 다시 연결한다(BLE 스레드).
     * 대기 중 [disconnect]/[close]나 연결 타임아웃이 오면 재시도는 취소된다. 전체 연결 타임아웃(10초)은 그대로다.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun retryConnect(failed: BluetoothGatt, address: String, status: Int) {
        connectRetried = true
        Log.w("[GattClient] 연결 실패 status=$status(0x${status.toString(16)}) — ${CONNECT_RETRY_DELAY_MS}ms 뒤 한 번 재시도: $address")
        try {
            failed.close()
        } catch (_: Throwable) {
        }
        gatt = null   // 닫은 GATT의 늦은 콜백은 무시된다
        bleHandler.postDelayed({
            if (currentAddress != address || gatt != null || !pendingConnect.containsKey(address)) return@postDelayed
            try {
                gatt = bluetoothAdapter.getRemoteDevice(address).connectGatt(
                    context,
                    false,
                    gattCallback,
                    BluetoothDevice.TRANSPORT_LE
                )
            } catch (e: Throwable) {
                connectTimeouts.remove(address)?.let { bleHandler.removeCallbacks(it) }
                pendingConnect.remove(address)?.onFailed(e)
            }
        }, CONNECT_RETRY_DELAY_MS)
    }

    /**
     * 본딩된 기기인데 탐색 결과에 LCS 서비스나 FF09/FF0A가 없으면 캐시가 오래됐을 수 있다고 본다.
     * (FF09/FF0A가 원래 없는 이전 펌웨어도 여기에 걸리지만, 연결마다 재탐색은 최대 한 번이다.)
     */
    private fun needsCacheRefresh(g: BluetoothGatt): Boolean {
        if (g.device.bondState != BluetoothDevice.BOND_BONDED) return false
        val lcs = g.getService(UuidConstants.LCS_SERVICE) ?: return true
        return lcs.getCharacteristic(UuidConstants.LCS_BROADCASTING) == null ||
            lcs.getCharacteristic(UuidConstants.LCS_CONTROL) == null
    }

    /**
     * 시스템 GATT 서비스 캐시를 비운다 (`BluetoothGatt.refresh()` — 비공개 API, 리플렉션).
     * 실패해도 연결 흐름에는 영향 없음(캐시된 서비스 목록 그대로 사용).
     */
    private fun refreshGattCache(g: BluetoothGatt) {
        try {
            val ok = g.javaClass.getMethod("refresh").invoke(g) as? Boolean
            Log.d { "[GattClient] GATT cache refresh: $ok" }
        } catch (e: Throwable) {
            Log.w("[GattClient] GATT cache refresh unavailable: ${e.message}")
        }
    }

    // ============================================================================================
    // GATT Callback
    // ============================================================================================

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) =
            BleThread.execute { handleConnectionStateChange(gatt, status, newState) }

        private fun handleConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            // A callback that was already queued when this client was closed/replaced: ignore it.
            if (gatt !== this@GattClient.gatt) return
            val address = gatt.device.address
            val stateStr = when (newState) {
                BluetoothProfile.STATE_CONNECTED    -> "CONNECTED"
                BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
                BluetoothProfile.STATE_CONNECTING   -> "CONNECTING"
                BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
                else -> "UNKNOWN($newState)"
            }
            // status=19(0x13)=PEER_TERMINATED, status=8(0x08)=CONN_TIMEOUT, status=0=SUCCESS
            Log.d { "[GattClient] onConnectionStateChange: $address state=$stateStr status=$status(0x${status.toString(16)})" }

            // 연결 수립 중 133/0x3E는 대개 일시적이라 한 번 다시 시도한다. 재시도하는 동안에는 앱에
            // Disconnected를 알리지 않는다 — 재시도까지 실패하면 그때 평소처럼 알린다.
            if (newState == BluetoothProfile.STATE_DISCONNECTED &&
                status in RETRYABLE_CONNECT_STATUS &&
                !connectRetried &&
                pendingConnect.containsKey(address)
            ) {
                retryConnect(gatt, address, status)
                return
            }

            connectionStateListener?.invoke(address, newState, status)

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                // GATT 캐시 갱신은 매번 하지 않고, 탐색 결과에 필요한 characteristic이 없을 때만 한다
                // (handleServicesDiscovered → needsCacheRefresh 참고).
                Log.d { "[GattClient] 서비스 디스커버리 시작: $address" }
                try {
                    gatt.discoverServices()
                } catch (e: SecurityException) {
                    connectTimeouts.remove(address)?.let { bleHandler.removeCallbacks(it) }
                    pendingConnect.remove(address)?.onFailed(SecurityException("Permission denied for discoverServices", e))
                } catch (e: Throwable) {
                    connectTimeouts.remove(address)?.let { bleHandler.removeCallbacks(it) }
                    pendingConnect.remove(address)?.onFailed(e)
                }
            } else {
                if (status != BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.w("[GattClient] 비정상 연결 해제: $address status=$status(0x${status.toString(16)}) — " +
                        when (status) {
                            0x08 -> "연결 타임아웃 (CONN_TIMEOUT)"
                            0x13 -> "피어 기기 연결 종료 (PEER_TERMINATED) — OTA 중 발생 시 디바이스 측 오류 확인 필요"
                            0x16 -> "로컬 호스트 종료 (LOCAL_HOST_TERMINATED)"
                            0x3E -> "연결 실패 (CONN_FAILED_ESTABLISH)"
                            0x85, 0x101 -> "GATT 연결 타임아웃"
                            else -> "알 수 없는 상태 코드"
                        })
                }
                connectTimeouts.remove(address)?.let { bleHandler.removeCallbacks(it) }
                val cb = pendingConnect.remove(address)
                cb?.onFailed(IllegalStateException("Connection failed or disconnected: status=$status"))
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) =
            BleThread.execute { handleServicesDiscovered(gatt, status) }

        private fun handleServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== this@GattClient.gatt) return
            val address = gatt.device.address

            if (status == BluetoothGatt.GATT_SUCCESS && !cacheRefreshTried && needsCacheRefresh(gatt)) {
                // 본딩된 기기는 안드로이드가 GATT 서비스 목록을 캐시한다. 펌웨어 업데이트로 FF09/FF0A 같은
                // 새 characteristic이 추가되면 캐시 때문에 보이지 않으므로(BLE v2.1 §2.5, v2.2 §2.6),
                // 그런 경우에만 캐시를 비우고 한 번 다시 탐색한다. 재탐색 결과가 이 콜백으로 다시 온다.
                cacheRefreshTried = true
                Log.d { "[GattClient] FF09/FF0A 없음(본딩 기기) — GATT 캐시 갱신 후 재탐색: $address" }
                refreshGattCache(gatt)
                val restarted = try {
                    gatt.discoverServices()
                } catch (e: Throwable) {
                    Log.w("[GattClient] 재탐색 시작 실패: $address ${e.message}")
                    false
                }
                if (restarted) return
                // 재탐색을 시작하지 못했으면 지금 결과로 계속 진행한다.
            }

            connectTimeouts.remove(address)?.let { bleHandler.removeCallbacks(it) }
            val cb = pendingConnect.remove(address)
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val serviceUuids = gatt.services.map { it.uuid.toString() }
                Log.d { "[GattClient] 서비스 디스커버리 완료: $address 서비스(${serviceUuids.size}개)=${serviceUuids}" }
                gatt.services.forEach { service ->
                    val charUuids = service.characteristics.map { it.uuid.toString() }
                    Log.d { "[GattClient]   └ 서비스=${service.uuid} 캐릭터리스틱(${charUuids.size}개)=${charUuids}" }
                }
                cb?.onConnected?.invoke()
            } else {
                Log.w("[GattClient] 서비스 디스커버리 실패: $address status=$status")
                cb?.onFailed?.invoke(IllegalStateException("Service discovery failed: $status"))
            }
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            val address = gatt.device.address
            if (status != BluetoothGatt.GATT_SUCCESS) {
                pendingRead.remove(address)?.invoke(
                    Result.failure(GattStatusException("Read failed: $status", status))
                )
                queueManager.signalComplete(address)
                return
            }
            val value: ByteArray = characteristic.value ?: ByteArray(0)
            pendingRead.remove(address)?.invoke(Result.success(value))
            queueManager.signalComplete(address)
        }

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            val address = gatt.device.address
            if (status != BluetoothGatt.GATT_SUCCESS) {
                pendingRead.remove(address)?.invoke(
                    Result.failure(GattStatusException("Read failed: $status", status))
                )
                queueManager.signalComplete(address)
                return
            }
            pendingRead.remove(address)?.invoke(Result.success(value))
            queueManager.signalComplete(address)
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            notificationListeners[characteristic.uuid]?.invoke(characteristic.value ?: return)
        }

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            notificationListeners[characteristic.uuid]?.invoke(value)
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            val address = gatt.device.address
            val charShort = characteristic.uuid.toString().takeLast(8)
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d { "[GattClient] onCharacteristicWrite OK: $address char=$charShort" }
            } else {
                Log.w("[GattClient] onCharacteristicWrite FAIL: $address char=$charShort status=$status(0x${status.toString(16)})")
            }
            // OTA 전용 ack 콜백 (writeCharacteristicAndWait 사용 시)
            pendingWriteAck.remove(address)?.invoke(
                if (status == BluetoothGatt.GATT_SUCCESS) Result.success(Unit)
                else Result.failure(GattStatusException("Write failed: status=$status", status))
            )
            queueManager.signalComplete(address)
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            val address = gatt.device.address
            val cb = pendingDescWrite.remove(address)
            if (status == BluetoothGatt.GATT_SUCCESS) {
                cb?.invoke(Result.success(Unit))
            } else {
                cb?.invoke(Result.failure(IllegalStateException("Descriptor write failed: $status")))
            }
            queueManager.signalComplete(address)
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val address = gatt.device.address
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d { "[GattClient] MTU 협상 완료: $address mtu=$mtu" }
            } else {
                Log.w("[GattClient] MTU 협상 실패: $address status=$status — 기본 MTU(23)로 동작 가능성")
            }
            pendingMtu.remove(address)?.invoke(
                if (status == BluetoothGatt.GATT_SUCCESS) Result.success(mtu)
                else Result.failure(IllegalStateException("onMtuChanged failed: $status"))
            )
            queueManager.signalComplete(address)
        }
    }

    // ============================================================================================
    // Internals
    // ============================================================================================

    /** Wraps [f] so it runs at most once (a result can race between the GATT callback and an abort). */
    private fun <T> once(f: (Result<T>) -> Unit): (Result<T>) -> Unit {
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        return { r -> if (done.compareAndSet(false, true)) f(r) }
    }

    /** "0A,FF,..." — only called inside lazy/warn log messages. */
    private fun ByteArray.toHexList(): String = joinToString(",") { "%02X".format(it) }

    private fun findCharacteristic(
        g: BluetoothGatt,
        serviceUuid: UUID,
        charUuid: UUID
    ): BluetoothGattCharacteristic? {
        val svc = g.getService(serviceUuid) ?: return null
        return svc.getCharacteristic(charUuid)
    }

    private fun buildPropertiesString(props: Int): String {
        val flags = mutableListOf<String>()
        if (props and BluetoothGattCharacteristic.PROPERTY_READ        != 0) flags += "READ"
        if (props and BluetoothGattCharacteristic.PROPERTY_WRITE       != 0) flags += "WRITE"
        if (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) flags += "WRITE_NO_RSP"
        if (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY      != 0) flags += "NOTIFY"
        if (props and BluetoothGattCharacteristic.PROPERTY_INDICATE    != 0) flags += "INDICATE"
        if (props and BluetoothGattCharacteristic.PROPERTY_BROADCAST   != 0) flags += "BROADCAST"
        if (props and BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE != 0) flags += "SIGNED_WRITE"
        if (props and BluetoothGattCharacteristic.PROPERTY_EXTENDED_PROPS != 0) flags += "EXT_PROPS"
        return flags.joinToString("|")
    }
}
/** A GATT operation failed with an ATT/GATT [status] (e.g. 5 / 15 = authentication / encryption needed). */
internal class GattStatusException(message: String, val status: Int) : IllegalStateException(message)
