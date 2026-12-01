package com.lightstick.internal.ble

import android.Manifest
import android.bluetooth.BluetoothGattCharacteristic
import android.os.SystemClock
import com.lightstick.internal.util.Log
import androidx.annotation.MainThread
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * LED 제어 및 타임라인 재생을 위한 매니저
 *
 * ✅ 주요 기능:
 * - 타임라인 기반 이펙트 재생 (나노초 정확도)
 * - 음악 재생 위치 동기화
 * - Effect 전송 ON/OFF 제어
 * - effectIndex 자동 관리 (사용자 투명): 타임라인 프레임을 보낼 때마다 바뀐다
 * - Seek 자동 감지
 */
internal class LedControlManager(
    private val gattClient: GattClient,
    private val control: ControlManager
) : AutoCloseable {

    companion object {
        // LSEffectPayload byte[0] (protocol v2.0): msgType, the sole message-type discriminator.
        // Effect/timeline sends through this manager are always "Effect" — this includes
        // group-targeted control (msgType=EFFECT + groupMask), which is an ordinary effect
        // payload. Only GroupSetup frames bypass this class entirely (see GroupControlManager),
        // since a GroupSetup frame's msgType (GROUP_SETUP) must survive unmodified.
        private const val MSG_TYPE_BYTE_POSITION = 0
        const val MSG_TYPE_EFFECT = 0

        // LSEffectPayload byte[17] (protocol v2.1, u8): effectIndex — pure dedup/sequence
        // number, uninvolved in message-type discrimination (that is msgType at byte[0]).
        // byte[18-19] (u16 LE) is duration; timeline frames always use 0 (hold until next frame).
        private const val EFFECT_INDEX_BYTE_POSITION = 17
        private const val DURATION_BYTE_POSITION = 18
        private const val EFFECT_INDEX_MAX = 0xFF
        // 전송 실패(GATT 미준비) 시 재시도 간격
        private const val RETRY_INTERVAL_MS = 10L
        // 다음 프레임까지 대기할 최대 시간. 위치 보고가 끊겨도 이 간격으로는 상태를 다시 본다.
        private const val MAX_WAIT_MS = 1000L
        private const val IDLE = -1L

        // 타임라인 프레임 전용 coalesce 키. 단발성 sendEffect("LCS:PAYLOAD")와 분리해
        // 일시정지/재개 흐름에서 서로를 치환하지 않게 한다.
        private const val TIMELINE_COALESCE_KEY = "LCS:TIMELINE"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playMutex = Mutex()

    // =========== Timeline 재생 상태 ===========
    @Volatile private var timeline: List<Pair<Long, ByteArray>> = emptyList()
    @Volatile private var lastProcessedPositionMs: Long = -1
    @Volatile private var lastSentIndex: Int = -1

    // =========== 보간을 위한 기준점 ===========
    @Volatile private var anchorPositionMs: Long = 0     // 마지막으로 보고된 음악 위치
    @Volatile private var anchorSystemMs: Long = 0       // 보고 당시 시스템 시각

    // =========== Effect 전송 제어 ===========
    @Volatile private var isEffectTransmissionEnabled: Boolean = true
    @Volatile private var currentEffectIndex: Int = 1
    /** 전송에 실패해 재시도 중인 타임라인 프레임 위치(-1 = 없음). 재시도에는 같은 effectIndex 를 쓴다. */
    private var pendingFrameIndex: Int = -1

    // sendEffectPayload()가 타임라인을 일시정지시키는 동안 기기 LED 상태가 타임라인과
    // 어긋났음을 표시한다. resumeTimeline()이 이 플래그를 보고 재개 시 현재 프레임을
    // 재전송해 상태를 맞춘다 — pauseTimeline()에 의한 "정상" 일시정지에는 관여하지 않는다
    // (그땐 기기 상태가 어긋나지 않았으므로 재전송이 불필요한 애니메이션 재시작만 유발함).
    @Volatile private var pendingResyncAfterManualEffect: Boolean = false

    // =========== 재생 Job ===========
    // 타임라인 모니터: BLE 스레드에서 도는 Runnable. 고정 주기로 돌지 않고 다음 프레임 시각에 맞춰
    // 스스로 다시 예약하며, 일시정지 중이거나 끝까지 재생했으면 쉰다. 위치 보고/재개가 [wakeMonitor]로 깨운다.
    private var monitor: Runnable? = null

    // 타임라인 상태는 공개 API(앱 메인 스레드)와 모니터(BLE 스레드)가 함께 다루므로 이 락으로 보호한다.
    // 락 안에서 하는 일은 상태 갱신과 큐 enqueue(BLE 스레드로 post)뿐이라 짧다.
    private val stateLock = Any()
    @Volatile private var playJob: Job? = null  // 기존 play() 용

    // ============================================================================================
    // 공통 전송 유틸
    // ============================================================================================

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun sendNoResponseCoalesced(
        serviceUuid: java.util.UUID,
        charUuid: java.util.UUID,
        data: ByteArray,
        coalesceKey: String
    ): Boolean {
        return gattClient.writeCharacteristic(
            serviceUuid = serviceUuid,
            charUuid = charUuid,
            data = data,
            writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
            replaceIfSameKey = true,
            coalesceKey = coalesceKey
        )
    }

    /**
     * Timeline frames coalesce under their own key: while a frame still waits in the device's
     * command queue (the previous write has not finished, or the minimum command interval set with
     * `setCommandIntervalMs` has not passed yet), a newer frame replaces it instead of queueing
     * behind it.
     *
     * Every timeline frame is sent with duration=0 ("hold until the next frame"), so the LED's state
     * is always defined by the newest frame; an older frame that has not gone out yet is stale.
     * Queueing them would only make the LED lag behind the music (up to queue size x interval) and
     * then lose the oldest frames on overflow anyway. With coalescing the lag stays within one
     * interval of whatever value is configured (0 = only as long as the previous write takes).
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun sendTimelineFrame(
        serviceUuid: java.util.UUID,
        charUuid: java.util.UUID,
        data: ByteArray
    ): Boolean {
        return gattClient.writeCharacteristic(
            serviceUuid = serviceUuid,
            charUuid = charUuid,
            data = data,
            writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
            replaceIfSameKey = true,
            coalesceKey = TIMELINE_COALESCE_KEY
        )
    }

    // ============================================================================================
    // 기존 API (하위 호환성)
    // ============================================================================================

    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendColorPacket(packet4: ByteArray): Boolean {
        require(packet4.size == 4) { "Color packet must be 4 bytes [R,G,B,transition]" }
        return sendNoResponseCoalesced(
            serviceUuid = UuidConstants.LCS_SERVICE,
            charUuid = UuidConstants.LCS_COLOR,
            data = packet4,
            coalesceKey = "LCS:COLOR"
        )
    }

    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun sendEffectPayload(bytes20: ByteArray): Boolean {
        require(bytes20.size == 20) { "Effect payload must be 20 bytes" }
        suspendBackgroundProducers()
        return sendNoResponseCoalesced(
            serviceUuid = UuidConstants.LCS_SERVICE,
            charUuid = UuidConstants.LCS_PAYLOAD,
            data = setMsgType(bytes20, MSG_TYPE_EFFECT),
            coalesceKey = "LCS:PAYLOAD"
        )
    }

    /**
     * FF02(LCS_PAYLOAD)를 공유하는 백그라운드 생산자를 단발성 전송 앞에서 물러나게 한다.
     *
     * - [play] 시퀀스(`playJob`)는 완전히 취소한다 — 재개하려면 [play]를 다시 호출해야 한다.
     * - [playTimeline] 타임라인은 데이터([timeline], `lastSentIndex`)를 보존한 채 전송만
     *   일시정지한다 — 재개하려면 [resumeTimeline]을 호출해야 한다. 타임라인이 로드되어
     *   있지 않으면 아무 것도 건드리지 않는다.
     */
    private fun suspendBackgroundProducers() {
        playJob?.cancel()
        playJob = null

        synchronized(stateLock) {
            if (timeline.isNotEmpty()) {
                anchorPositionMs = interpolatedPositionMs()
                anchorSystemMs = SystemClock.elapsedRealtime()
                isEffectTransmissionEnabled = false
                pendingResyncAfterManualEffect = true
            }
        }
    }

    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun play(entries: List<Pair<Long, ByteArray>>) {
        require(entries.isNotEmpty()) { "entries is empty" }
        entries.forEach { (_, frame) -> require(frame.size == 20) { "Frame must be 20 bytes" } }

        playJob?.cancel()
        playJob = scope.launch {
            playMutex.withLock {
                val sorted = entries.sortedBy { it.first }
                val baseTs = sorted.first().first
                val start = System.nanoTime()

                for ((tsMs, frame) in sorted) {
                    val dueMs = (tsMs - baseTs).coerceAtLeast(0L)
                    val elapsedMs = (System.nanoTime() - start) / 1_000_000
                    val waitMs = (dueMs - elapsedMs).coerceAtLeast(0L)
                    if (waitMs > 0) delay(waitMs)

                    val ok = sendNoResponseCoalesced(
                        serviceUuid = UuidConstants.LCS_SERVICE,
                        charUuid = UuidConstants.LCS_PAYLOAD,
                        data = setMsgType(frame, MSG_TYPE_EFFECT),
                        coalesceKey = "LCS:PAYLOAD"
                    )
                    if (!ok) {
                        this@launch.cancel("GATT not ready")
                        break
                    }
                }
            }
        }
    }

    @MainThread
    fun stop() {
        playJob?.cancel()
        playJob = null
    }

    // ============================================================================================
    // ✅ 새로운 API: 타임라인 기반 재생 + 음악 동기화
    // ============================================================================================

    /**
     * EFX 타임라인을 시작합니다.
     *
     * 시작과 동시에:
     * 1. 모든 프레임의 msgType을 MSG_TYPE_EFFECT(0)으로 설정 (그룹/게임 msgType과 충돌 방지)
     * 2. effectIndex가 자동으로 증가 (새로운 재생 세션 시작)
     *
     * @param frames 타임라인 엔트리 리스트 (timestampMs, 20B payload)
     */
    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun playTimeline(frames: List<Pair<Long, ByteArray>>) {
        require(frames.all { it.second.size == 20 }) { "All frames must be 20 bytes" }

        // 모든 프레임을 MSG_TYPE_EFFECT(0)으로 고정 (그룹/게임 msgType 충돌 방지). 락 밖에서 준비.
        val prepared = frames.sortedBy { it.first }.map { (timestamp, frame) ->
            timestamp to setMsgType(frame, MSG_TYPE_EFFECT)
        }

        synchronized(stateLock) {
        stopTimeline()
        timeline = prepared

        lastSentIndex = -1
        anchorPositionMs = 0
        anchorSystemMs = SystemClock.elapsedRealtime()
        lastProcessedPositionMs = -1
        isEffectTransmissionEnabled = true
        pendingResyncAfterManualEffect = false

        // ✅ 새 타임라인 로드 시 effectIndex 자동 증가
        currentEffectIndex = nextEffectIndex(currentEffectIndex)

        Log.d { "[LedControlManager] Timeline loaded: ${timeline.size} frames, msgType=MSG_TYPE_EFFECT, effectIndex=$currentEffectIndex" }

        startMonitor()
        }
    }

    /**
     * 현재 음악 재생 위치를 업데이트합니다.
     *
     * 내부 모니터가 보간된 위치로 다음 프레임 시각에 맞춰 dispatch하므로,
     * 이 메서드는 호출 간격(50~200ms)에 관계없이 정밀한 타이밍을 보장합니다.
     *
     * @param currentPositionMs 현재 음악 재생 위치 (밀리초)
     */
    @MainThread
    fun updatePlaybackPosition(currentPositionMs: Long) = synchronized(stateLock) {
        if (timeline.isEmpty()) return

        val now = SystemClock.elapsedRealtime()

        // ✅ Seek 감지 (뒤로 1초 이상)
        if (currentPositionMs < lastProcessedPositionMs - 1000) {
            lastSentIndex = timeline.indexOfLast { it.first <= currentPositionMs }
        }

        // ✅ Seek 감지 (앞으로 10초 이상)
        if (currentPositionMs > lastProcessedPositionMs + 10000) {
            lastSentIndex = timeline.indexOfLast { it.first <= currentPositionMs }
        }

        lastProcessedPositionMs = currentPositionMs

        // 보간 기준점 갱신
        anchorPositionMs = currentPositionMs
        anchorSystemMs = now

        // 위치가 바뀌었으니 다음 프레임까지의 대기 시간을 다시 계산한다(시킹, 끝난 뒤 되감기 포함).
        wakeMonitor()
    }

    /**
     * 보간된 현재 재생 위치를 계산합니다.
     * 마지막 보고 이후 경과한 시스템 시간을 더해 연속적인 위치를 추정합니다.
     *
     * 전송이 비활성 상태([isEffectTransmissionEnabled]=false, 즉 [pauseTimeline]이나
     * [sendEffectPayload]로 일시정지된 상태)일 때는 시간 경과에 따라 계속 증가시키지
     * 않고 [anchorPositionMs]에 고정한다 — 그렇지 않으면 updatePlaybackPosition() 호출이
     * 끊긴 채로 오래 일시정지될 경우(음악은 멈춰있는데 벽시계 시간만 흐름), 보간 위치가
     * 실제 재생 위치보다 한참 앞서 나가버려 lastSentIndex가 잘못 전진하고, 재개 후 실제
     * 위치가 그 지점까지 따라잡을 때까지 전송이 멈춘 것처럼 보이는 문제가 생긴다.
     */
    private fun interpolatedPositionMs(): Long {
        if (!isEffectTransmissionEnabled) return anchorPositionMs
        val elapsed = SystemClock.elapsedRealtime() - anchorSystemMs
        return anchorPositionMs + elapsed
    }

    /**
     * 내부 모니터: 보간된 위치 기준으로 프레임을 dispatch하고, 다음 프레임 시각에 맞춰 다시 예약한다.
     *
     * 고정 10ms 폴링 대신 필요한 시각에만 깨어나므로, 프레임 간격이 긴 타임라인이나 일시정지/재생 끝
     * 상태에서 BLE 스레드가 헛돌지 않는다. 예약은 [stateLock] 안에서 하므로 [wakeMonitor]와 겹쳐도
     * 같은 Runnable이 두 번 예약되지 않는다.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun startMonitor() {
        // 앱 메인 스레드가 UI 작업으로 바빠도 프레임 타이밍이 흔들리지 않도록 BLE 스레드에서 돈다.
        stopMonitor()
        val handler = BleThread.handler
        val r = object : Runnable {
            override fun run() {
                synchronized(stateLock) {
                    if (monitor !== this) return   // 중지되었거나 새 모니터로 교체됨
                    handler.removeCallbacks(this)
                    val next = dispatchFrames(interpolatedPositionMs())
                    if (next != IDLE) handler.postDelayed(this, next)
                }
            }
        }
        monitor = r
        handler.post(r)
    }

    /** 쉬고 있거나 대기 중인 모니터를 지금 바로 한 번 돌린다([stateLock] 안에서 호출). */
    private fun wakeMonitor() {
        val r = monitor ?: return
        val handler = BleThread.handler
        handler.removeCallbacks(r)
        handler.post(r)
    }

    private fun stopMonitor() {
        monitor?.let { BleThread.handler.removeCallbacks(it) }
        monitor = null
    }

    /**
     * 도래한 프레임을 처리하고, 모니터가 다시 깨어날 때까지의 대기 시간(ms)을 돌려준다.
     * [IDLE]이면 [wakeMonitor]가 깨울 때까지 쉰다(일시정지 중, 남은 프레임 없음).
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun dispatchFrames(currentPositionMs: Long): Long {
        if (timeline.isEmpty()) return IDLE

        // ✅ OFF 상태면 인덱스만 업데이트, 전송 스킵. 위치가 고정되어 있으므로 다음 위치 보고나
        // 재개 때까지 쉰다.
        if (!isEffectTransmissionEnabled) {
            while (lastSentIndex + 1 < timeline.size) {
                val (timestamp, _) = timeline[lastSentIndex + 1]
                if (timestamp > currentPositionMs) break
                lastSentIndex++
            }
            return IDLE
        }

        // ✅ ON 상태: 이번 틱까지 도래한 프레임 중 가장 최신 것 하나만 전송한다.
        // 프레임은 duration=0(다음 프레임까지 유지)이라 같은 틱에서 앞선 프레임은 곧바로 덮이고,
        // 큐에 남은 이전 프레임도 같은 키로 치환된다(sendTimelineFrame 참고).
        val firstDue = lastSentIndex + 1
        var newestDue = lastSentIndex
        while (newestDue + 1 < timeline.size && timeline[newestDue + 1].first <= currentPositionMs) {
            newestDue++
        }
        if (newestDue < firstDue) return delayUntilNextFrame(currentPositionMs)

        val (timestamp, frame) = timeline[newestDue]
        // 응원봉은 직전과 20바이트가 같은 프레임을 무시한다. 같은 이펙트가 연달아 놓여도(같은 프리셋을 매 박자에 배치 등)
        // 다시 시작되도록 새 프레임을 보낼 때마다 effectIndex 를 바꾼다. 전송이 실패해 재시도할 때는 그대로 쓴다.
        if (newestDue != pendingFrameIndex) {
            currentEffectIndex = nextEffectIndex(currentEffectIndex)
            pendingFrameIndex = newestDue
        }
        try {
            val ok = sendTimelineFrame(
                serviceUuid = UuidConstants.LCS_SERVICE,
                charUuid = UuidConstants.LCS_PAYLOAD,
                data = insertEffectIndex(frame, currentEffectIndex)
            )
            if (!ok) {
                // GATT 미준비: 인덱스를 전진시키지 않아 다음 틱에 다시 시도한다.
                Log.w("[LedControlManager] Failed to send effect at ${timestamp}ms")
                return RETRY_INTERVAL_MS
            }
        } catch (e: Exception) {
            Log.e("[LedControlManager] Error sending effect at ${timestamp}ms: ${e.message}")
            return RETRY_INTERVAL_MS
        }
        lastSentIndex = newestDue
        pendingFrameIndex = -1

        val skipped = newestDue - firstDue
        if (skipped > 0) {
            Log.d { "[LedControlManager] Sent frame ${newestDue + 1} at ${currentPositionMs}ms, skipped $skipped superseded frame(s) (effectIndex=$currentEffectIndex)" }
        } else {
            Log.d { "[LedControlManager] Sent frame ${newestDue + 1} at ${currentPositionMs}ms (effectIndex=$currentEffectIndex)" }
        }
        return delayUntilNextFrame(currentPositionMs)
    }

    /** 다음 미전송 프레임까지 남은 시간. 남은 프레임이 없으면 [IDLE](되감기 시 [wakeMonitor]가 깨움). */
    private fun delayUntilNextFrame(currentPositionMs: Long): Long {
        val next = lastSentIndex + 1
        if (next >= timeline.size) return IDLE
        return (timeline[next].first - currentPositionMs).coerceIn(0L, MAX_WAIT_MS)
    }

    /**
     * 이펙트 전송을 일시정지합니다 (playTimeline()으로 시작한 타임라인 전용).
     *
     * 이 순간의 보간 위치를 고정시킵니다 — 일시정지 중에는 벽시계 시간이 얼마나
     * 지나든 재생 위치가 더 이상 흐르지 않으며, 재개 시 멈췄던 지점부터 정확히
     * 이어집니다(스킵되는 프레임 없음).
     */
    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun pauseTimeline() = synchronized(stateLock) {
        if (!isEffectTransmissionEnabled) return
        anchorPositionMs = interpolatedPositionMs()
        anchorSystemMs = SystemClock.elapsedRealtime()
        isEffectTransmissionEnabled = false
        // v2.2: 응원봉도 현재 색에서 얼린다 (FF0A PAUSE, groupMask=0).
        sendShowControl(ControlFrame.CMD_PAUSE)
    }

    /**
     * 이펙트 전송을 재개합니다 (playTimeline()으로 시작한 타임라인 전용).
     *
     * 내부적으로 effectIndex가 자동으로 증가하여 디바이스 재동기화가 처리됩니다.
     * 보간 기준 시각을 지금 이 순간으로 다시 맞춰서, 일시정지 동안 흐른 벽시계 시간이
     * 재생 위치에 합산되지 않도록 한다 — [pauseTimeline]/[sendEffectPayload]가 고정해둔
     * 위치에서 정확히 이어서 재개된다.
     *
     * 일시정지 도중 [sendEffectPayload]가 호출되어 기기 LED 상태가 타임라인과 어긋난
     * 경우, 다음 타임라인 프레임 시점까지 기다리지 않고 현재 프레임을 즉시 재전송해
     * 기기 상태를 맞춘다. 순수 [pauseTimeline] 이후의 재개에는 영향 없음(재전송 없음).
     */
    @MainThread
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun resumeTimeline() = synchronized(stateLock) {
        if (isEffectTransmissionEnabled) return

        // v2.2: 재전송할 프레임이 없어도 RESUME은 항상 전달한다(응원봉이 얼어붙은 채 남지 않도록).
        // 응원봉은 일시정지 중일 때만 반응하므로(멱등) 일시정지 중 sendEffect로 이미 해제된
        // 경우에는 무시된다. 아래 재전송 프레임보다 먼저 보낸다.
        sendShowControl(ControlFrame.CMD_RESUME)

        if (timeline.isEmpty()) return
        anchorSystemMs = SystemClock.elapsedRealtime()
        currentEffectIndex = nextEffectIndex(currentEffectIndex)
        isEffectTransmissionEnabled = true

        if (pendingResyncAfterManualEffect) {
            pendingResyncAfterManualEffect = false
            resendCurrentFrame()
        }

        // 일시정지 동안 쉬던 모니터를 깨운다.
        wakeMonitor()
    }

    /**
     * FF0A Control(PAUSE/RESUME, groupMask=0)을 보낸다. 모든 기기가 펌웨어 2.200 이상(FF0A 보유)이라는
     * 전제이며, FF0A가 없으면 쓰기가 실패해 경고 로그만 남기고 SDK 전송 정지만 일어난다.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun sendShowControl(cmdIndex: Int) {
        if (!control.send(cmdIndex, 0L)) {
            Log.w("[LedControlManager] FF0A control cmdIndex=$cmdIndex write failed")
        }
    }

    /** 기기 LED 상태를 [lastSentIndex]가 가리키는 프레임으로 강제로 재전송한다. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun resendCurrentFrame() {
        val idx = lastSentIndex
        if (idx !in timeline.indices) return

        val (_, frame) = timeline[idx]
        val ok = sendTimelineFrame(
            serviceUuid = UuidConstants.LCS_SERVICE,
            charUuid = UuidConstants.LCS_PAYLOAD,
            data = insertEffectIndex(frame, currentEffectIndex, clearDuration = true)
        )
        if (!ok) {
            Log.w("[LedControlManager] Failed to resync current frame at index $idx")
        }
    }

    /**
     * 시작된 타임라인을 중단합니다 — 재생 중단 + timeline 데이터 자체를 비웁니다.
     *
     * 재개하려면 playTimeline()을 처음부터 다시 호출해야 합니다. (playJob 기반
     * play()/stop()과는 완전히 독립된 상태라 서로 영향 없음.)
     */
    @MainThread
    fun stopTimeline() = synchronized(stateLock) {
        stopMonitor()

        timeline = emptyList()
        lastSentIndex = -1
        pendingFrameIndex = -1
        anchorPositionMs = 0
        anchorSystemMs = SystemClock.elapsedRealtime()
        lastProcessedPositionMs = -1
        pendingResyncAfterManualEffect = false
    }

    /**
     * 타임라인 재생 상태 조회
     */
    @MainThread
    fun isTimelinePlaying(): Boolean {
        return timeline.isNotEmpty() && isEffectTransmissionEnabled
    }

    /**
     * 타임라인 데이터 적재 여부를 조회한다 (전송 활성/비활성과 무관).
     *
     * [isTimelinePlaying]과 달리 일시정지 중에도 타임라인이 로드되어 있으면 true를 반환한다 —
     * [sendEffectPayload] 호출 후 [resumeTimeline]을 불러야 하는 상태인지 앱이 판별할 때 사용한다.
     */
    @MainThread
    fun isTimelineLoaded(): Boolean {
        return timeline.isNotEmpty()
    }

    // ============================================================================================
    // 내부 유틸리티
    // ============================================================================================

    /**
     * LSEffectPayload의 byte[0](msgType, protocol v2.x)을 설정합니다.
     */
    private fun setMsgType(frame: ByteArray, msgType: Int): ByteArray {
        require(frame.size == 20) { "Frame must be 20 bytes" }
        require(msgType in 0..0xFF) { "msgType must be 0-255" }

        return frame.copyOf().apply {
            this[MSG_TYPE_BYTE_POSITION] = msgType.toByte()
        }
    }

    /** effectIndex는 u8(1..255)로 순환한다 (0은 "미설정"과 구분하기 위해 건너뜀). */
    private fun nextEffectIndex(current: Int): Int = (current % EFFECT_INDEX_MAX) + 1

    /**
     * 타임라인 프레임의 세션 필드를 설정합니다 (protocol v2.1):
     * - byte[17] effectIndex (u8)
     * - byte[18-19] duration (u16 LE): 앱이 넣은 값을 그대로 보낸다. 0 이면 다음 프레임/명령까지 유지,
     *   0 이 아니면 그 시간(×10ms) 뒤 LED 가 꺼진다 (앱이 일부러 짧게 지정한 이펙트 길이).
     *   다음 프레임까지 이어져야 하는 이펙트는 앱이 0 을 넣는다. v2.0 으로 저장된 EFX(18-19 에 순번)는
     *   앱이 읽을 때 정리해야 한다.
     * - [clearDuration] 이면 duration 을 0 으로 지운다: 이펙트 도중에 같은 프레임을 다시 보내는 재동기화용
     *   (처음부터 다시 세면 원래보다 늦게 꺼지므로, 다음 프레임까지 유지시킨다).
     */
    private fun insertEffectIndex(frame: ByteArray, effectIndex: Int, clearDuration: Boolean = false): ByteArray {
        require(frame.size == 20) { "Frame must be 20 bytes" }
        require(effectIndex in 0..EFFECT_INDEX_MAX) { "effectIndex must be 0-255" }

        return frame.copyOf().apply {
            this[EFFECT_INDEX_BYTE_POSITION] = effectIndex.toByte()
            if (clearDuration) {
                this[DURATION_BYTE_POSITION] = 0
                this[DURATION_BYTE_POSITION + 1] = 0
            }
        }
    }

    // ============================================================================================
    // Cleanup
    // ============================================================================================

    override fun close() {
        stopTimeline()
        stop()
        scope.cancel()
    }
}
