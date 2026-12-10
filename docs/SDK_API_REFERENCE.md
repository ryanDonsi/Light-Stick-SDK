# Light-Stick SDK API 레퍼런스 (v2.300.3)

`com.lightstick` 패키지(모듈: `lightstick`, `lightstick-internal-core`, 배포 아티팩트: `lightstick-sdk`)가 제공하는
**공개(public) Kotlin API**를 모두 정리한 문서. 순수 BLE 와이어 프로토콜은 [`BLE_PROTOCOL.md`](./BLE_PROTOCOL.md)를 참고.

---

## 0. 모듈 / 패키지 구조

| 패키지 | 내용 |
|---|---|
| `com.lightstick` | `LSBluetooth` (전역 진입점) |
| `com.lightstick.device` | `Device`, `DeviceInfo`, `DeviceState`, `ConnectionState`, `DeviceInfoResult` |
| `com.lightstick.config` | `DeviceFilter`, `InitConfig`/`InitResult`(§9 참고 — 현재 미사용) |
| `com.lightstick.types` | `Color`, `Colors`, `EffectType`, `MsgType`, `Group`, `GroupPalette`, `LSEffectPayload` |
| `com.lightstick.control` | `ControlCmd` (v2.2 공연 제어 명령) |
| `com.lightstick.game` | `GameCmd`, `GameMode`, `GameLevel`, `GameResult` |
| `com.lightstick.efx` | `Efx`, `EfxHeader`, `EfxBody`, `EfxEntry`, `MusicId` |
| `com.lightstick.ota` | `OtaManager` (+ 중첩 `OtaProgress`/`OtaResult`) |
| `com.lightstick.samples` | KDoc `@sample`용 예제 모음 (런타임에서 직접 쓰는 코드 아님) |

**API 공통 원칙**
- 대부분의 메서드는 `Boolean`을 반환하며, 의미는 **"BLE 스택에 요청이 제출됨"**이지 "기기에서 실제로 성공했음"이 아니다.
- 성공/실패 데이터가 필요한 호출은 `Result<T>` 콜백으로 전달된다.
- `false` 반환 또는 `Result.failure(...)`가 유일한 실패 통지 경로 — 별도의 `onError` 콜백은 없다.
- `@RequiresPermission(BLUETOOTH_CONNECT)`가 붙은 메서드는 Android 12+ 런타임 권한이 없으면 `SecurityException`을 던진다.
- 공개 콜백(`onConnected`/`onFailed`/`onDeviceInfo`, 각종 `read*`·`requestMtu`·`bond`/`unbond`의 결과, `startScan`의 `onFound`, OTA `onProgress`/`onResult`, 게임 결과 Notify)은 **항상 메인 스레드에서 호출**된다. 메인 스레드에서 이미 호출 중이면 바로 실행되고, 그렇지 않으면 메인 스레드로 post된다. 콜백 안에서 UI를 바로 다뤄도 되며, 무거운 작업은 앱이 직접 백그라운드로 넘겨야 한다. `Flow`(`deviceStates` 등)는 수집하는 쪽의 컨텍스트를 따른다.

---

## 1. `LSBluetooth` — 전역 진입점 (`object`)

앱 전체에서 한 번 초기화하고, 스캔/전역 조회/브로드캐스트/상태 관찰/종료를 담당한다. 기기별 제어는 `Device`를 사용한다.

### 1.1 초기화

| 메서드 | 설명 |
|---|---|
| `initialize(context, deviceFilter: DeviceFilter? = null, allowUnknownDevices: Boolean = false)` | SDK 초기화. 앱 시작 시 1회 (여러 번 호출해도 최초 1회만 적용). 내부적으로 시스템 레벨에 이미 연결된 기기 세션 복원도 시도한다. |
| `setDebugLoggingEnabled(enabled: Boolean)` | 패킷 TX/RX, 연결/서비스디스커버리/OTA 진단 로그를 `Lightstick` 태그로 ON/OFF. 기본값 `false`. 언제든 호출 가능. |

| `setCommandIntervalMs(intervalMs: Long)` / `getCommandIntervalMs(): Long` | 기기별 GATT 명령 큐의 **최소 전송 간격**(기본 `DEFAULT_COMMAND_INTERVAL_MS` = **50ms**, 범위 `0..MAX_COMMAND_INTERVAL_MS`=1000, 0 = 간격 없음). 한 명령이 끝난 뒤 다음 명령까지 대기하는 시간이라 FF02 이펙트/타임라인 프레임과 FF03, FF0A 쓰기에 적용됨. **DIS/BAS 읽기와 CCCD 쓰기는 기기 응답을 기다리며 스스로 속도가 조절되므로 간격을 적용하지 않는다**(연결 직후 준비 시간 단축). 값이 클수록 프레임 간격이 벌어져 유실 여유는 늘지만 지연이 커지고, 큐(기기당 64개)가 가득 차면 가장 오래된 대기 명령부터 버려짐. 이미 연결된/연결 중인 기기에도 즉시 적용, 앱 재시작 시 초기화(저장 안 됨). 범위를 벗어나면 `IllegalArgumentException`. `initialize` 전에도 호출 가능 (@since 2.200.0) **OTA 펌웨어 쓰기는 이 간격의 적용을 받지 않는다**(쓰기 ACK를 기다리며 스스로 속도가 조절되고, 간격을 적용하면 기기의 OTA 전체 시간 제한(결과 0x0D)을 넘길 수 있음). |

| `setCommandQueueSize(size: Int)` / `getCommandQueueSize(): Int` | 기기별 GATT 명령 큐의 **대기 명령 최대 개수**(기본 `DEFAULT_COMMAND_QUEUE_SIZE` = **8**, 범위 `1..MAX_COMMAND_QUEUE_SIZE`=256, 실행 중인 명령은 제외). 초과하면 **가장 오래된 대기 명령부터 버려짐** — 실행되지 않으며, 결과 콜백이 있는 명령(읽기, 알림 설정, OTA 쓰기)은 `CommandAbortedException`(reason=`QUEUE_OVERFLOW`)으로 즉시 실패 처리됨. 타임라인과 단발 이펙트/색상 프레임은 최신 것으로 치환되므로 큐를 거의 차지하지 않는다(§2.4). `playEffects` 같은 앱의 연속 전송이나 FF03/FF0A 명령을 간격보다 빠르게 보내면 대략 `큐 크기 × 간격`(기본 8×50ms=400ms)만큼 밀린 뒤 버려진다. 연결 직후 병렬 읽기나 한꺼번에 많이 보내는 앱은 키울 것. 연결된 기기에도 즉시 적용(줄이면 다음 enqueue 때 정리), 저장 안 됨. 범위를 벗어나면 `IllegalArgumentException` (@since 2.200.0) |

### 1.2 스캔

| 메서드 | 설명 |
|---|---|
| `startScan(scanTimeSeconds: Int = 3, onFound: (Device) -> Unit)` | BLE 스캔 시작 (1~300초, 범위 밖이면 클램프). 발견될 때마다 `onFound` 호출. |
| `stopScan()` | 스캔 중단. |

### 1.3 전역 조회

| 메서드 | 반환 |
|---|---|
| `connectedDevices(): List<Device>` | 현재 연결된 기기 목록 |
| `connectedCount(): Int` | 연결된 기기 수 |
| `bondedDevices(): List<Device>` | 시스템 페어링된 기기 목록 (rssi=null) |
| `bondedCount(): Int` | 페어링된 기기 수 |

### 1.4 상태 관찰

| 메서드 | 반환 | 설명 |
|---|---|---|
| `observeDeviceStateEvents(): SharedFlow<DeviceStateEvent>` | 연결 상태가 바뀔 때마다 1건씩 발행되는 이벤트 스트림 (`DeviceStateEvent(mac, state)`) |
| `observeDeviceStates(): StateFlow<Map<String, DeviceState>>` | mac별 통합 상태(연결상태+DeviceInfo) 스냅샷. **실제 값 변경 시에만 재발행** (v2.0.0에서 무의미한 재발행 버그 수정됨) |
| `observeConnectionStates(): StateFlow<Map<String, ConnectionState>>` | mac별 연결 상태만 |
| `getCachedDeviceInfo(mac: String): DeviceInfoResult` | 캐시된 기기 정보 스냅샷 (동기, Flow 아님) |

> ⚠️ **RSSI 관련 알려진 특성**: `DeviceState.deviceInfo.rssi`는 스캔이 계속 진행 중이면 매우 자주 바뀌는 값이라, 신호세기를 실시간으로 추적하려는 용도로 `observeDeviceStates()`를 쓰면 원치 않게 자주 재발행될 수 있다. RSSI 전용 별도 스트림은 아직 없음(논의 중) — 현재는 `observeDeviceStates()`가 유일한 경로.

### 1.5 종료

| 메서드 | 설명 |
|---|---|
| `shutdown()` | 모든 기기 연결 해제 + SDK 리소스 정리 |

---

## 2. `Device` — 기기별 API (`data class`)

```kotlin
data class Device(val mac: String, val name: String? = null, val rssi: Int? = null) : Parcelable
```
스캔 결과 또는 `Device(mac, name, rssi)`로 직접 생성해서 사용. 모든 메서드는 `this.mac`을 대상으로 동작한다.

### 2.1 연결 / 해제 / 페어링

| 메서드 | 설명 |
|---|---|
| `connect(onConnected: () -> Unit = {}, onFailed: (Throwable) -> Unit = {}, onDeviceInfo: ((DeviceInfo) -> Unit)? = null)` | 연결. `onDeviceInfo`를 넘기면 DIS/BAS/MAC 자동 읽기 완료 후 `onConnected` 직전에 1회 호출됨(항상 보장). 연결이 진행 중인 기기에 다시 `connect`하면 두 번째 GATT 연결을 열지 않고 진행 중인 연결의 결과를 함께 받는다. DIS 읽기 도중 연결이 끊기면 `onConnected` 대신 `onFailed`가 호출된다. 연결 수립 중 일시적 실패(status 133, 0x3E)는 SDK가 0.5초 뒤 한 번 자동으로 다시 시도하며, 그동안 `Disconnected`는 알리지 않는다. 스캔 없이 MAC으로 바로 연결할 때(앱 시작 시 자동 연결 등) 스캔·BT 캐시에 이름이 없으면 `Device.name`을 이름 필터에 쓴다(2.200.3~). |
| `disconnect(): Boolean` | 연결 해제. 연결 진행 중에 호출하면 그 연결을 취소하고, 기다리던 `connect`의 `onFailed`가 호출된다. |
| `bond(onDone: (() -> Unit)? = null, onFailed: ((Throwable) -> Unit)? = null): Boolean` | 시스템 페어링 요청 |
| `unbond(onDone: (() -> Unit)? = null): Boolean` | 페어링 해제 요청 |
| `isConnected(): Boolean` | 연결 여부 |
| `isBonded(): Boolean` | 페어링 여부 |

### 2.2 LED 색상 / 이펙트 (단발)

| 메서드 | 설명 |
|---|---|
| `sendColor(color: Color, transition: Int): Boolean` | FF01 4바이트 컬러 패킷 전송 |
| `sendEffect(payload: LSEffectPayload): Boolean` | FF02 20바이트 이펙트 전송. **그룹 컨트롤도 이 메서드 하나** — `payload.groupMask`만 다르게 주면 됨 (별도 그룹 API 없음). 진행 중이던 `playEffects`는 취소되고(재개하려면 재호출), 진행 중이던 `playTimeline`은 **호출할 때마다 매번 일시정지**됨(데이터는 보존 — 재개하려면 반드시 마지막으로 `resumeTimeline()`을 한 번 더 호출). 로드된 타임라인이 없으면 타임라인 상태에 영향 없음. ⚠️ 재생 중 `resumeTimeline()` → `sendEffect()` 순서로 호출하고 그 뒤로 `resumeTimeline()`을 다시 안 부르면 타임라인이 영구 정지함 — 재생 중 sendEffect를 쓰는 흐름에서는 항상 **가장 마지막에** `resumeTimeline()`을 호출할 것. ⚠️ **effectIndex는 SDK가 자동 증가시키지 않는다(앱 관리)** — 같은 이펙트를 다시 보낼 땐(duration 만료 후 재점등 포함) effectIndex를 바꿀 것. `duration`은 그대로 전송되며 0이 아니면 10 이상 권장. 응원봉이 Control PAUSE 상태면 새 Effect가 일시정지를 해제한다. |

### 2.3 이펙트 재생 — `playEffects`/`stopEffects` (자체 시계, 원샷)

| 메서드 | 설명 |
|---|---|
| `playEffects(frames: List<Pair<Long, ByteArray>>): Boolean` | 타임스탬프가 찍힌 프레임 시퀀스를 SDK 자체 시계(나노초 정밀 `delay()`)로 1회 재생. 외부 동기화 불필요. |
| `stopEffects(): Boolean` | 진행 중인 `playEffects` 취소 |

특징: 나노초 정밀 타이밍 · 드랍 허용(backpressure 시 coalesce 가능) · effectIndex 안 찍음 · pause 불가.

### 2.4 타임라인 재생 — `playTimeline`/`stopTimeline` (외부 동기화·pause 가능)

| 메서드 | 설명 |
|---|---|
| `playTimeline(frames: List<Pair<Long, ByteArray>>): Boolean` | 타임라인 시작. `updatePlaybackPosition()`을 안 부르면 로드 시점부터 자체 시계로 free-run. |
| `updatePlaybackPosition(currentPositionMs: Long): Boolean` | 외부 음악 재생 위치와 동기화 (권장 100ms 주기 호출). 뒤로 1초 이상/앞으로 10초 이상 점프 시 자동 seek 감지. |
| `pauseTimeline(): Boolean` | 전송 일시정지. 이 순간의 재생 위치를 고정 — 일시정지 중에는 벽시계 시간이 얼마나 지나든 내부 보간 위치가 더 이상 흐르지 않음(과거 "내부 시계는 계속 흐름" 동작은 버그로 확인되어 수정됨). **v2.2**: Control `PAUSE`(groupMask=0, 도달 가능한 모든 응원봉)도 함께 전송해 응원봉이 현재 색에서 얼어붙음. |
| `resumeTimeline(): Boolean` | 재개. 고정해뒀던 위치에서 정확히 이어서 재개 — 일시정지 동안 지난 시간만큼 위치가 튀거나 프레임이 유실되지 않음. 일시정지 중 `sendEffect()`가 호출되어 기기 LED 상태가 어긋나 있었다면, 다음 타임라인 프레임 시점까지 기다리지 않고 현재 프레임을 즉시 재전송해 상태를 맞춤. 이미 전송 활성 상태면 no-op. **v2.2**: 재전송할 프레임이 없어도 Control `RESUME`(groupMask=0)을 **항상 먼저** 전송 — 응원봉은 마지막 효과를 *처음부터* 재시작하므로 타임라인 위치와 위상이 다를 수 있고, 일시정지 중이 아니면(예: 일시정지 중 `sendEffect`로 이미 해제됨) 응원봉이 RESUME을 무시함. 프레임 재전송은 RESUME 다음에 수행. RESUME은 **1회만** 전송(ACK/자동 재전송 없음) — 놓친 응원봉이 있으면 앱이 `resumeShow()`로 재전송(멱등). |
| `stopTimeline(): Boolean` | 타임라인 중단 + 데이터 클리어. 재개하려면 `playTimeline()` 재호출 |
| `isTimelinePlaying(): Boolean` | 로드됨 + 전송 활성 상태인지 조회 |
| `isTimelineLoaded(): Boolean` | 전송 활성/비활성과 무관하게 타임라인 데이터 적재 여부만 조회. `isTimelinePlaying()`과 달리 일시정지 중에도 `true` — `sendEffect()` 호출 후 `resumeTimeline()`을 불러야 하는 상태인지 판별할 때 사용. |

특징: 10ms tick 디스패치 · **최신 프레임 우선** · 세션마다 effectIndex 찍음(기기 dedup) · pause/resume 지원.

**최신 프레임 우선 전송**: LED 상태는 항상 가장 최신 프레임이 결정한다(프레임의 effectIndex·duration은 앱이 넣은 값 그대로 보낸다). 그래서 한 틱에 여러 프레임이 도래하면 가장 최신 것만 보내고, 이전 쓰기가 끝나지 않았거나 `setCommandIntervalMs` 간격이 아직 지나지 않아 큐에서 기다리는 프레임은 새 프레임으로 치환된다(`CommandQueueStats.replaced`에 집계). 음악 대비 지연은 설정한 간격 1회 이내로 유지되며(간격 0이면 직전 쓰기 시간만큼), 대신 간격보다 짧은 중간 프레임은 건너뛸 수 있다. 이전에는 모든 프레임을 큐에 쌓아 최대 `큐 크기 × 간격`(기본 400ms)만큼 밀린 뒤 오래된 프레임이 오버플로로 버려졌다.

> `playEffects`/`stopEffects`와 `playTimeline`/`stopTimeline`은 서로 다른 내부 재생 잡(playJob/monitorJob)이라 서로를 취소하지 않는다 — 동시에 호출하면 두 메커니즘이 FF02에 동시에 쓸 수 있으므로 앱에서 하나만 쓰거나 명시적으로 순서를 맞춰야 한다. 단, `sendEffect()`(그룹 컨트롤 포함)는 예외적으로 둘 다 선점한다 — 진행 중인 `playEffects`는 취소하고, 진행 중인 `playTimeline`은 데이터를 보존한 채 일시정지한다(§2.2 참고).

### 2.5 MTU

| 메서드 | 설명 |
|---|---|
| `requestMtu(preferred: Int, onResult: ((Result<Int>) -> Unit)? = null): Boolean` | MTU 협상 요청. 기기 GATT 명령 큐를 거치므로 진행 중인 읽기/쓰기와 겹치지 않는다. `onResult`(선택)로 협상된 MTU 또는 실패(거부, 연결 해제, 응답 시간 초과)를 받는다. 콜백은 메인 스레드에서 호출된다. |

### 2.6 기기 정보 (DIS / BAS / MAC)

| 메서드 | 설명 |
|---|---|
| `readDeviceName(onResult: (Result<String>) -> Unit): Boolean` | GAP 0x2A00 |
| `readModelNumber(onResult: (Result<String>) -> Unit): Boolean` | DIS 0x2A24 |
| `readFirmwareRevision(onResult: (Result<String>) -> Unit): Boolean` | DIS 0x2A26 |
| `readManufacturer(onResult: (Result<String>) -> Unit): Boolean` | DIS 0x2A29 |
| `readMacAddress(onResult: (Result<String>) -> Unit): Boolean` | 커스텀 MAC 캐릭터리스틱 |
| `supportsBattery(): Boolean` | BAS 0x2A19 지원 여부 (연결 후 서비스 디스커버리 완료 후 호출) |
| `readBattery(onResult: (Result<Int>) -> Unit): Boolean` | 배터리 잔량 (0..100) 단건 조회 — DIS는 건드리지 않음 |
| `fetchDeviceInfo(onResult: (DeviceInfo) -> Unit): Boolean` | 위 4개 DIS 필드를 병렬로 읽어 취합한 콜백 1회 |
| `supportsDeviceMode(): Boolean` | FF06 지원 여부 (spec v2.8 §2.1) |
| `supportsBroadcasting(): Boolean` | FF09 지원 여부 (BLE 모드 응원봉만 true, 중계기 false) |
| `readBroadcasting(onResult: (Result<Boolean>) -> Unit): Boolean` | FF09 조회 (true=주변 전파, 기본 / false=싱글) |
| `setBroadcasting(enabled: Boolean): Boolean` | FF09 설정 (Write With Response). 응원봉은 연결마다 true로 초기화되므로 연결할 때마다 다시 호출. FF02에만 적용, 게임 명령은 항상 전파 |
| `readDeviceMode(onResult: (Result<DeviceMode>) -> Unit): Boolean` | 현재 응원봉 동작 모드 조회 (`DeviceMode.RELAY`=중계기 / `DeviceMode.BLE`=BLE Only). BLE Only 모드는 그룹 제어·게임모드4를 지원하지 않으므로 앱이 이 값으로 해당 메뉴를 비활성화해야 함 |

> 배터리만 주기적으로 갱신하고 싶다면 `readBattery`만 앱 쪽 타이머로 반복 호출하면 된다 — SDK가 자동으로 폴링하지 않는다.

### 2.6.1 공연 제어 (FF0A, v2.2)

| 메서드 | 설명 |
|---|---|
| `getCommandQueueStats(): CommandQueueStats?` | 이 기기의 GATT 명령 큐 카운터(디버그/튜닝용). 연결되지 않았으면 `null`. 필드는 §3 `CommandQueueStats` 참고. `dropped`가 0이 아니면 큐 오버플로로 명령이 유실된 것 — `LSBluetooth.setCommandQueueSize`/`setCommandIntervalMs`를 조정. 어느 스레드에서든 호출 가능하지만 값들은 대략적으로만 일관됨 (@since 2.200.0) |
| `resetCommandQueueStats(): Boolean` | 위 카운터를 0으로 초기화(대기 중인 명령은 그대로, `peakPending`은 현재 대기 수부터 다시 집계). 연결되지 않았으면 `false` (@since 2.200.0) |
| `supportsControl(): Boolean` | FF0A(Control) **특성 존재 여부** 확인 (중계기 / BLE 모드 Master) |
| `sendControl(cmd: ControlCmd, groupMask: Long = Group.ALL_SINGLE): Boolean` | FF0A Write With Response. `groupMask` 기본 0 = **모든 응원봉**, `ALL_GROUPS` = 그룹 배정된 모든 응원봉, `GRPn` OR 조합 = 해당 그룹(미배정 응원봉은 0이 아닌 마스크를 무시). effectIndex는 SDK가 호출마다 자동 증가(0..255 순환, 연결마다 무작위 시작, 2.300.0~). 연결 안 됨/FF0A 없음이면 `false` |
| `showExit()` | `SHOW_EXIT` (groupMask=0) — **잠금 해제**(v2.3: LOCKED → IDLE) |
| ~~`showEnter()`~~ | **Deprecated(2.300.0~)** — v2.3 응원봉은 SHOW_ENTER를 무시하고 payload가 적용되면 스스로 버튼을 잠근다. v2.2 응원봉 혼재 대비로만 남김 |
| `pauseShow(groupMask = 0)` / `resumeShow(groupMask = 0)` | `PAUSE`(현재 색에서 얼림) / `RESUME`(마지막 효과를 **처음부터** 재시작, 일시정지 중일 때만 동작) |
| `systemOff(groupMask = 0)` | `SYSTEM_OFF` — **원격 복구 불가**(버튼으로만 켤 수 있음). 사용자 확인 UI는 **앱이 구현**, SDK는 확인하지 않음 |

> **전제**: 모든 중계기/응원봉은 펌웨어 **2.200 이상**이어야 한다(하위 버전 미지원). `sendControl`은 연결 여부와 FF0A 존재만 확인하고 펌웨어 버전은 확인하지 않는다. ACK/상태 통지는 없다.
>
> **`pauseTimeline`/`resumeTimeline`과의 관계**: §2.4의 타임라인 pause/resume은 위 `PAUSE`/`RESUME`을 자동 전송하며 **groupMask=0(모든 응원봉) 고정**이다(그룹 단위는 `pauseShow(groupMask)`/`resumeShow(groupMask)` 사용). BLE 모드 FF09=0이어도 Control은 규격상 항상 전파되므로 개인 알림 이벤트에는 `pauseTimeline` 대신 `sendEffect`를 쓴다. 일시정지 중에는 프레임/Effect를 보내지 말 것 — 새 Effect는 응원봉의 일시정지를 해제한다.

### 2.7 OTA

| 메서드 | 설명 |
|---|---|
| `startOta(firmware: ByteArray, onProgress: ((Int) -> Unit)? = null, onResult: ((Result<Unit>) -> Unit)? = null): Boolean` | OTA 시작 (내부적으로 `com.lightstick.ota.OtaManager` 위임). 방식은 GATT 서비스로 자동 선택(응원봉 Telink / 중계기·리피터 SMP, §8) |
| `startOta(firmware: ByteArray, otaType: OtaType, onProgress, onResult): Boolean` | 방식 지정 (@since 2.300.0) |
| `abortOta(): Boolean` | 진행 중인 OTA 중단. SMP 업데이트 중에는 SDK 연결이 없어도 동작 |

### 2.8 게임 모드

| 메서드 | 설명 |
|---|---|
| `supportsGameMode(): Boolean` | FF03/FF04 지원 여부 |
| `setNotifyGameResults(onResult: (GameResult) -> Unit): Boolean` | FF04 Notify 활성화만 함(명령 전송 없음) |
| `sendGameCmd(cmd: GameCmd, mode: GameMode? = null, level: Int = 0, option: Int = 0, wandId: Int = 0, onResult: ((GameResult) -> Unit)? = null): Boolean` | **모든 게임 명령의 단일 진입점**. `onResult`를 넘기면 전송 전에 `setNotifyGameResults`를 자동 호출(재호출해도 안전). |
| `clearNotifyGameResults()` | FF04 Notify 비활성화 (명령 전송 없음) |

`sendGameCmd`의 파라미터 의미는 `cmd`에 따라 달라진다:

| `cmd` | 사용 파라미터 |
|---|---|
| `GameCmd.START` | `mode` + `level`(난이도, Mode4는 라운드 수 1~3) + `option`(Mode3 랜덤팀=`GAME_OPTION_RANDOM_TEAM`, Mode4는 라운드당 측정시간ms) |
| `GameCmd.WINNER` | `mode`(Mode1/2 한정 — `TEAM_BATTLE`이면 `false` 반환) + `wandId` |
| `GameCmd.TEAM_ASSIGN` / `GameCmd.TEAM_ASSIGN_END` | `level` = 팀 id (0=RED/1=BLUE), `mode` 무시(항상 Mode4) |
| `GameCmd.STOP` / `GameCmd.CLEAR` | 추가 파라미터 없음 |

companion 상수: `Device.GAME_OPTION_RANDOM_TEAM = 0xFF` (Mode3 랜덤 팀 배정용 `option` 값)

### 2.9 그룹 세팅

| 메서드 | 설명 |
|---|---|
| `sendGroupSetting(groupId: Int): Boolean` | GroupSetup 비콘 방송(groupId: 1~20). 호출 1회당 같은 프레임을 150ms 간격으로 3회 보낸다(손실 대비, 2.200.2~). 새 호출은 이전 호출의 남은 재전송을 취소한다. 응원봉 ACK가 없으므로 그 이상의 주기 재전송은 없고, 앱은 그룹을 탭할 때마다 다시 호출한다. 그룹 *컨트롤*은 `sendEffect`로 하며 별도 메서드 없음. |

### 2.10 코루틴(suspend) API — `com.lightstick.device` 확장 함수 (@since 2.200.0)

콜백 메서드를 감싼 `suspend` 확장 함수. 콜백이 올 때까지 일시 중단했다가 성공 값을 반환하고, 실패하면 그 예외를 던진다. 요청 제출 자체가 안 되면(콜백 메서드가 `false`, 예: 미연결) `IllegalStateException`. 코루틴을 취소하면 대기만 끝나며, `connectAwait`는 연결을 끊고 `startOtaAwait`는 OTA를 중단한다.

| 함수 | 반환 | 감싸는 메서드 |
|---|---|---|
| `connectAwait()` | `DeviceInfo?` (연결 중 읽은 정보) | `connect` |
| `requestMtuAwait(preferred: Int)` | `Int` (협상된 MTU) | `requestMtu` |
| `readDeviceNameAwait()` / `readModelNumberAwait()` / `readFirmwareRevisionAwait()` / `readManufacturerAwait()` / `readMacAddressAwait()` | `String` | `read*` |
| `readBatteryAwait()` | `Int` (0~100) | `readBattery` |
| `readDeviceModeAwait()` | `DeviceMode` | `readDeviceMode` |
| `readBroadcastingAwait()` | `Boolean` | `readBroadcasting` |
| `fetchDeviceInfoAwait()` | `DeviceInfo` | `fetchDeviceInfo` |
| `bondAwait()` | `Unit` | `bond` |
| `startOtaAwait(firmware: ByteArray, onProgress: ((Int) -> Unit)? = null)` | `Unit` | `startOta` |

```kotlin
lifecycleScope.launch {
    try {
        val info = device.connectAwait()
        val battery = device.readBatteryAwait()
    } catch (e: Throwable) { /* 연결/읽기 실패 */ }
}
```

---

## 3. 상태/정보 타입 (`com.lightstick.device`)

### `ConnectionState` (sealed class)
```kotlin
sealed class ConnectionState {
    data class Disconnected(reason: DisconnectReason = UNKNOWN, timestamp: Long)
    data class Connecting(timestamp: Long)
    data class Connected(timestamp: Long, mtu: Int? = null)
    data class Disconnecting(timestamp: Long)
    enum class DisconnectReason { USER_REQUESTED, DEVICE_POWERED_OFF, TIMEOUT, OUT_OF_RANGE, GATT_ERROR, UNKNOWN }
}
```

### `DeviceInfo` (data class)
```kotlin
data class DeviceInfo(
    val modelName: String? = null,       // GAP 2A00 (펌웨어 내부 모델명)
    val deviceName: String? = null,      // 스캔 advertising에서 관찰된 이름
    val modelNumber: String? = null,     // DIS 2A24
    val firmwareRevision: String? = null,// DIS 2A26
    val manufacturer: String? = null,    // DIS 2A29
    val batteryLevel: Int? = null,       // BAS 2A19, 0..100
    val macAddress: String,
    val rssi: Int? = null,
    val isConnected: Boolean = false,
    val lastUpdated: Long = System.currentTimeMillis()
) {
    val firmwareVersion: FirmwareVersion?                 // firmwareRevision 파싱 (v2.3 §6.5, 구형 2.2xx 포함), 실패 시 null
}
```

### `FirmwareVersion(major, minor, build)` (data class, `Comparable`) — v2.3 §6
펌웨어 버전 `<메이저>.<마이너>.<빌드>`(예: `2.3.0`, `2.3.25`). 비교는 **숫자**(메이저 → 마이너 → 빌드)이며 `1.0.7 < 2.2.0(구형 2.200) < 2.2.3(구형 2.203) < 2.3.0 < 2.3.1 < 2.3.25`. `FirmwareVersion.parse(String?)`는 숫자 3개는 그대로, 숫자 2개이고 둘째가 3자리이면 구형 표기(`2.203` → 2.2.3)로 읽고 그 밖은 `null`. `toString()`은 항상 `2.2.3` 형식. 상수 `PROTOCOL_2_2`(2.2.0), `PROTOCOL_2_3`(2.3.0). **2.300.0에서 생성자가 `(major, minorBuild)` → `(major, minor, build)`로 바뀜.**

### `CommandQueueStats` (data class) — `Device.getCommandQueueStats()` 반환 (@since 2.200.0)
```kotlin
data class CommandQueueStats(
    val pending: Int,       // 지금 대기 중인 명령 수 (실행 중인 1개는 제외)
    val peakPending: Int,   // 대기 수 최댓값 — 설정한 큐 크기와 같으면 한 번이라도 가득 찼다는 뜻
    val dropped: Long,      // 오버플로로 버려진 명령 수 (실행되지 않음, 결과 콜백은 실패로 호출됨)
    val replaced: Long,     // 같은 coalesce 키의 새 명령으로 치환된 대기 명령 수 (단발 이펙트/색상, 타임라인 프레임)
    val executed: Long,     // BLE 스택에 실행 요청된 명령 수
    val timedOut: Long = 0  // 3초 안에 GATT 콜백이 오지 않아 SDK가 실패 처리하고 다음 명령으로 넘어간 수 (0이 아니면 링크 불안정 의심)
)
```
큐는 그 기기의 **모든** GATT 작업(FF02 프레임, 읽기, CCCD, FF03/FF0A, OTA)이 공유한다. 카운터는 연결 시점(또는 마지막 `resetCommandQueueStats()`)부터 누적되며, 디버그 로그를 켜면(`setDebugLoggingEnabled(true)`) 버려질 때마다 `[CmdQueue] ... overflow: dropped pending '<작업>'` 경고가 남는다.

**명령이 완료되지 못하는 경우** — 결과 콜백이 있는 명령(읽기, 알림 설정, OTA 쓰기)은 아래 경우 콜백이 `Result.failure(CommandAbortedException)`으로 정확히 한 번 호출된다(`IllegalStateException` 하위 클래스, `reason`으로 구분). 이전에는 콜백이 영영 호출되지 않아 호출 측이 무한 대기할 수 있었다.
- `QUEUE_OVERFLOW`: 큐가 가득 차서 버려짐.
- `DISCONNECTED`: 실행 중이거나 대기 중에 연결이 끊김(또는 끊긴 뒤 요청됨).
- `TIMEOUT`: 실행을 시작했지만 3초(`COMMAND_TIMEOUT_MS`) 안에 GATT 콜백이 오지 않음. 큐는 다음 명령으로 넘어가므로 콜백 하나를 놓쳐도 기기 큐가 멈추지 않는다.

### `DeviceState` (data class)
```kotlin
data class DeviceState(
    val macAddress: String,
    val connectionState: ConnectionState,
    val deviceInfo: DeviceInfo? = null,  // DIS 읽기 전이면 null
    val lastSeenTimestamp: Long
)
```

### `DeviceInfoResult` (sealed class) — `LSBluetooth.getCachedDeviceInfo()` 반환용
```kotlin
sealed class DeviceInfoResult {
    data class Available(val info: DeviceInfo) : DeviceInfoResult()
    data class Error(val code: ErrorCode) : DeviceInfoResult()
    enum class ErrorCode { NOT_CONNECTED, INFO_NOT_READY }
}
```

---

## 4. `DeviceFilter` (`com.lightstick.config`)

`LSBluetooth.initialize(context, deviceFilter = ...)`에 전달해 스캔/연결/페어링목록/시스템복원 전체에 적용되는 전역 필터.

### 4.1 팩토리

| 메서드 | 설명 |
|---|---|
| `DeviceFilter.byName(pattern: String, mode: MatchMode = CONTAINS, ignoreCase: Boolean = true)` | 이름 패턴 매칭 |
| `DeviceFilter.byMacPrefix(prefix: String)` | MAC OUI(제조사) prefix 매칭 |
| `DeviceFilter.byMacPrefixes(vararg prefixes: String)` | 여러 prefix를 OR로 매칭 |
| `DeviceFilter.byMacAddress(macAddress: String)` | 정확히 하나의 MAC만 매칭 |
| `DeviceFilter.byMinRssi(minRssi: Int)` | 최소 RSSI 이상만 통과 |
| `DeviceFilter.byRssiRange(minRssi: Int, maxRssi: Int)` | RSSI 범위 |
| `DeviceFilter.custom(predicate: (Device) -> Boolean)` | 커스텀 조건 |
| `DeviceFilter.acceptAll()` / `DeviceFilter.rejectAll()` | 전체 허용/전체 거부 |

`MatchMode`: `CONTAINS`, `STARTS_WITH`, `ENDS_WITH`, `EQUALS`, `REGEX`

### 4.2 조합

| 메서드 | 설명 |
|---|---|
| `filter.and(other)` | AND 결합 |
| `filter.or(other)` | OR 결합 |
| `filter.not()` | 반전 |
| `DeviceFilter.Builder().addName(...).addName(...).build()` | 이름 패턴 여러 개를 조건부로 누적해서 OR-결합할 때(고정 리스트가 아닐 때) 사용하는 가변 빌더 |

```kotlin
val filter = DeviceFilter.byName("LS")
    .and(DeviceFilter.byMacPrefix("AA:BB:CC"))
    .and(DeviceFilter.byMinRssi(-70))
LSBluetooth.initialize(context, deviceFilter = filter)
```

---

## 5. 색상 / 이펙트 타입 (`com.lightstick.types`)

### `Color` / `Colors`
```kotlin
data class Color(val r: Int, val g: Int, val b: Int)   // 0..255 각 채널
fun Color.toRgbBytes(): ByteArray                        // [r,g,b] 3바이트
```
`Colors`: `BLACK`, `WHITE`, `RED`, `GREEN`, `BLUE`, `YELLOW`, `CYAN`, `MAGENTA`, `ORANGE`, `PURPLE`, `PINK` (프리셋 상수)

### `EffectType` (enum, code)
| 값 | code |
|---|---|
| OFF | 0 |
| ON | 1 |
| STROBE | 2 |
| BLINK | 3 |
| BREATH | 4 |

`EffectType.fromCode(code)` — 알 수 없는 코드는 `OFF`로 안전 폴백.

### `MsgType` (enum, code) — FF02 offset 0
| 값 | code | 설명 |
|---|---|---|
| EFFECT | 0 | 단일/그룹 이펙트 (기본값) |
| GAME_MODE | 1 | FF02에서는 사용 안 함 (FF03/FF04 전용 레이아웃) |
| GROUP_SETUP | 2 | `Device.sendGroupSetting`에서만 사용 |
| CONTROL | 3 | v2.2 공연 제어 — FF0A 전용(레이아웃 C). `LSEffectPayload`로는 만들 수 없음, `Device.sendControl` 사용 |

`MsgType.fromCode(code)`는 알 수 없는 값에 **`null`**을 반환한다(v2.2: 알 수 없는 msgType은 Effect로 해석하지 않고 무시). `LSEffectPayload.fromByteArray`는 알 수 없는 msgType도 예외로 거부한다.

### `ControlCmd` (enum, cmdIndex) — `Device.sendControl`의 명령 인자 (v2.2)
| 값 | cmdIndex | 설명 |
|---|---|---|
| ~~SHOW_ENTER~~ | 1 | **Deprecated(2.300.0~)** v2.3 응원봉은 무시(v2.2 공연 모드 진입) |
| SHOW_EXIT | 2 | **잠금 해제**(v2.3: LOCKED → IDLE, 일시정지 중이면 해제 + 소등). 앱 연결이 끊기면 v2.3 중계기가 10초 뒤 스스로 방송 |
| PAUSE | 3 | 현재 효과를 얼림 (duration 타이머도 정지) |
| RESUME | 4 | 얼린 효과를 처음부터 재시작 (일시정지 중일 때만) |
| SYSTEM_OFF | 5 | 전원 끄기 — 복구 불가 |

### `Group` (object, 상수 전용)
```kotlin
object Group {
    val GRP1..GRP32: Long   // 1L shl (N-1)
    val ALL_SINGLE: Long = 0L
    val ALL_GROUPS: Long = 0xFFFFFFFFL
}
```
`LSEffectPayload.groupMask`에 OR로 조합해서 사용: `Group.GRP1 or Group.GRP3`.

### `GroupPalette` (object) — 그룹 1~20 고정 팔레트
```kotlin
object GroupPalette {
    const val MIN_GROUP_ID = 1
    const val MAX_GROUP_ID = 20
    val PALETTE: List<Color>
    fun colorFor(groupId: Int): Color   // 1..20, 범위 밖이면 IllegalArgumentException
}
```
골든 앵글(≈137.508°) 방식으로 생성되어 인접 그룹 번호끼리도 색이 뚜렷이 구분됨. `sendGroupSetting`이 내부적으로 이 팔레트를 사용.

### `LSEffectPayload` (data class) — FF02 20바이트 페이로드
```kotlin
data class LSEffectPayload(
    val groupMask: Long = Group.ALL_SINGLE,
    val effectType: EffectType = EffectType.ON,
    val color: Color = Colors.WHITE,
    val backgroundColor: Color = Colors.BLACK,
    val msgType: MsgType = MsgType.EFFECT,
    val period: Int = 10,
    val spf: Int = 100,
    val randomColor: Int = 0,
    val randomDelay: Int = 0,
    val fade: Int = 100,
    val duration: Int = 0,      // 10ms 단위, 0 = 다음 명령까지 유지 (protocol v2.1)
    val effectIndex: Int = 0    // 0..255 (u8) — 동일 프레임 재전송 시 앱이 변경해야 함(§2.2)
)
fun toByteArray(): ByteArray                       // 20바이트 인코딩
companion fun fromByteArray(bytes: ByteArray): LSEffectPayload  // 디코딩 (msgType=GAME_MODE/CONTROL/알 수 없는 값이면 예외)
```
정확한 바이트 오프셋/범위는 [`BLE_PROTOCOL.md` §2.2](./BLE_PROTOCOL.md#22-ff02--effect-payload-20바이트-le_led_patload_t-protocol-v21)참고.

**`LSEffectPayload.Effects`** — 자주 쓰는 이펙트 팩토리:
| 함수 | 설명 |
|---|---|
| `Effects.on(color, transit=0, ...)` | 상시 점등 |
| `Effects.off(transit=0, ...)` | 소등 |
| `Effects.strobe(period, color, backgroundColor=BLACK, ...)` | 스트로브 |
| `Effects.blink(period, color, backgroundColor=BLACK, ...)` | 블링크 |
| `Effects.breath(period, color, backgroundColor=BLACK, ...)` | 브레스 |

모두 `msgType`/`groupMask`/`spf`/`fade`/`duration`/`effectIndex`를 선택 파라미터로 받아 `LSEffectPayload`를 반환한다.

---

## 6. 게임 모드 타입 (`com.lightstick.game`)

### `GameCmd` (enum, cmdIndex) — `Device.sendGameCmd`의 명령 인자
```kotlin
enum class GameCmd(val cmdIndex: Int) {
    START(1), STOP(3), CLEAR(4), WINNER(6), TEAM_ASSIGN(7), TEAM_ASSIGN_END(9)
}
```

### `GameMode` (enum, subIndex)
| 값 | subIndex | 설명 |
|---|---|---|
| SPEED_REACTION | 1 | LED ON 후 빠르게 흔들기, 5선승 |
| TEMPO | 2 | LED 템포에 맞춰 제한시간 내 5회 연속 (easy 20초 / normal 15초 / hard 10초) |
| TEAM_BATTLE | 3 | RED/BLUE 5라운드 팀전 |
| TEAM_SIMULTANEOUS | 4 | 수동 팀배정(§2.8) 후 1~3라운드 동시 흔들기 |

`GameMode.fromSubIndex(subIndex): GameMode?`
`GameMode.resultTimeoutMs(level: GameLevel): Long` — `sendGameCmd(START, ...)` 후 결과 Notify를 기다릴 최대 시간(ms). `TEAM_SIMULTANEOUS`는 라운드수/측정시간이 앱 재량이라 최악값(3라운드×8초) 기준 보수적 상한(30_000L) 반환.

### `GameLevel` (enum, value)
```kotlin
enum class GameLevel(val value: Int) { EASY(1), NORMAL(2), HARD(3) }
```

### `GameResult` (data class) — FF04 Notify 파싱 결과
```kotlin
data class GameResult(
    val mode: GameMode,
    val cmdIndex: Int,       // CMD_RESULT(5) 또는 CMD_TEAM_CONFIRM(8)
    val redScore: Int,
    val blueScore: Int,
    val totalCount: Int,
    val wandId: Int
) {
    val isWandIdValid: Boolean   // cmdIndex==CMD_RESULT && wandId not in {0x0000,0xFFFF}
    companion object { const val CMD_RESULT = 5; const val CMD_TEAM_CONFIRM = 8 }
}
```
필드 의미는 `cmdIndex`에 따라 달라짐 — 상세는 [`BLE_PROTOCOL.md` §2.4](./BLE_PROTOCOL.md#24-ff04--game-result-notify-20바이트-ff03과-동일한-레이아웃-b-공유) 참고.

---

## 7. EFX 타임라인 파일 포맷 (`com.lightstick.efx`)

`.efx` 바이너리(헤더 + 프레임 목록)를 만들고 읽기 위한 타입들. 재생 자체는 `Device.playEffects`/`playTimeline`으로 한다(프레임 리스트만 여기서 만듦).

### `EfxHeader` (data class)
```kotlin
data class EfxHeader(
    val magic: String = "EFX1",
    val version: Int = 0x0104,
    val reserved: ByteArray = [0,0,0],
    val musicId: Int = 0,
    val entryCount: Int = 0
)
```

### `EfxEntry` / `EfxBody`
```kotlin
data class EfxEntry(val timestampMs: Long, val payload: LSEffectPayload) {
    fun toFrame(): Pair<Long, ByteArray>
}
data class EfxBody(val entries: List<EfxEntry>) {
    constructor(vararg entries: EfxEntry)
    val size: Int
    fun toFrames(): List<Pair<Long, ByteArray>>   // timestampMs 오름차순 정렬
}
```

### `Efx` (data class) — 헤더+바디 전체
```kotlin
data class Efx(val header: EfxHeader, val body: EfxBody) {
    fun toByteArray(): ByteArray
    fun write(file: File): Boolean
    companion object {
        fun read(bytes: ByteArray): Efx
        fun read(file: File): Efx
        fun toFrames(entries: List<EfxEntry>): List<Pair<Long, ByteArray>>
    }
}
```
사용 예:
```kotlin
val efx = Efx.read(musicFile)
device.playTimeline(efx.body.toFrames())
```

### `MusicId` (object) — 결정적 32비트 음악 ID (SHA-256 앞 4바이트, LE)
| 메서드 | 설명 |
|---|---|
| `MusicId.fromFile(file: File): Int` | 20MB 이하는 전체, 초과 시 앞 4MB만 해시 |
| `MusicId.fromStream(stream: InputStream, filenameHint: String? = null): Int` | |
| `MusicId.fromUri(context: Context, uri: Uri): Int` | SAF/MediaStore 등 |

---

## 8. OTA (`com.lightstick.ota`)

### `OtaManager` (object)
| 메서드 | 설명 |
|---|---|
| `startOta(device: Device, firmwareBytes: ByteArray, preferredMtu: Int = 247, startOpcodes: ByteArray? = null, onProgress: (OtaProgress) -> Unit = {}, onResult: (OtaResult) -> Unit = {})` | OTA 시작(`OtaType.AUTO`). 연결 안 돼있으면 즉시 `onResult(false, ...)` |
| `startOta(device, firmwareBytes, otaType: OtaType, preferredMtu, startOpcodes, onProgress, onResult)` | 방식 지정 (@since 2.300.0) |
| `detectOtaType(device): OtaType?` | 연결된 기기의 GATT 서비스로 판별: Telink OTA 서비스 → `TELINK`, SMP 서비스 → `NORDIC_SMP`, 없으면 `null` (@since 2.300.0) |
| `readImageVersion(firmwareBytes): FirmwareVersion?` | 중계기·리피터 이미지(MCUboot 헤더)의 버전, MCUboot 이미지가 아니면(예: 응원봉 Telink 파일) `null`. 파일 이름·기기와 대조하는 데 쓴다. mcumgr-ble 불필요 (@since 2.300.0) |
| `isSmpLibraryAvailable(): Boolean` | 앱에 `mcumgr-ble`이 들어 있는지 (@since 2.300.0) |
| `isSmpUpdateInProgress(device): Boolean` | 중계기·리피터 SMP 업데이트 진행 중 여부(이 동안 SDK는 그 기기와 연결돼 있지 않음) (@since 2.300.0) |
| `abortOta(device: Device)` | 중단 (세션 없어도 안전) |
| `state(device: Device): Flow<OtaStatus>` | 상태 Flow (hot) |

`OtaManager.OtaStatus`(enum): `IDLE, PREPARING, NEGOTIATING_MTU, ENABLING_NOTIFY, TRANSFERRING, VERIFYING, COMPLETED, ABORTED, ERROR`

`OtaManager` 안에 **중첩된** 콜백 DTO (실제 `startOta` 콜백이 사용하는 타입):
```kotlin
data class OtaProgress(val percent: Int)          // OtaManager.OtaProgress
data class OtaResult(val ok: Boolean, val message: String? = null)  // OtaManager.OtaResult
```

내부 프로토콜(Telink Legacy OTA — MTU 협상 → START → PDU 전송 → END → RESULT notify)은 [`BLE_PROTOCOL.md` §4.6](./BLE_PROTOCOL.md#46-ota-telink-legacy-프로토콜-시퀀스) 참고.

`Device.startOta`/`Device.abortOta`는 이 `OtaManager`를 내부적으로 호출하는 편의 래퍼.

### `OtaType` (enum, @since 2.300.0)
`AUTO`(GATT 서비스로 선택) / `TELINK`(응원봉) / `NORDIC_SMP`(중계기 RL·리피터 RP, 규격 v2.3 §4.9)

### 중계기·리피터 OTA (SMP, 규격 v2.3 §4.9) — 2.300.0~
- **앱 의존성 필수**: SDK를 .aar 파일로 넣으므로 전이 의존성이 없다. 앱 `build.gradle.kts`에 `implementation("no.nordicsemi.android:mcumgr-ble:2.2.2")`을 추가한다(없으면 SMP 업데이트만 실패하고 나머지는 동작). 2.2.2 이상이어야 SHA-512 이미지 해시(TLV 0x12, nRF54L·ED25519 서명 빌드 기본값)를 읽는다(2.2.1은 "does not have a valid mcu header"로 거부). 2.2.x는 Kotlin 2.0 stdlib(2.0.21)로 빌드된 마지막 계열이다 — 더 새 버전은 kotlin-stdlib 2.1~2.4를 끌어와 Kotlin 2.0.x 앱이 컴파일하지 못할 수 있다.
- **파일**: 서명된 `zephyr.signed.bin`을 그대로 넘긴다(.zip 아님). MCUboot 이미지가 아니면 연결을 건드리기 전에 실패한다. 중계기·리피터 이미지는 같은 키로 서명돼 기기가 거부하지 않으므로 **RL/RP 파일 구분은 앱이 한다**(파일 이름·기기 이름 접미사).
- **흐름**: SDK가 자기 GATT 연결을 먼저 끊고(기기는 동시 연결 1개 — 앱에는 `Disconnected(USER_REQUESTED)`가 온다) 0.5초 뒤 라이브러리가 새로 연결해 **TEST_ONLY** 모드로 업로드한다(라이브러리 기본값 CONFIRM_ONLY는 롤백이 없어 쓰지 않음). 기기가 재부팅하면 SDK가 SMP로 다시 연결해 ① 60초 안에 돌아오는지 ② slot 0이 새 이미지인지(해시, 없으면 버전 — 이전 이미지면 **롤백 실패**) ③ 펌웨어가 부팅 30초 뒤 스스로 확정해 `confirmed`가 되는지(재연결 후 90초 안)를 확인한 뒤에만 성공을 알린다.
- **진행률**: 업로드 0~95, 확정 확인 후 100. 상태 Flow는 PREPARE → TRANSFER → VERIFY → COMPLETE.
- 업데이트가 끝날 때까지 그 기기에 대한 `connect`는 실패한다. 끝나면 앱이 다시 연결한다. 본딩이 안 된 폰은 연결 때 페어링 팝업이 뜬다(Just Works).
- 공연 중 업데이트 금지, 화면 꺼짐·백그라운드 전환 방지(포그라운드 서비스 등)는 앱이 맡는다(§4.9.7).

---

## 8-1. RF 채널 / PAN (v2.3 §2.7, §2.9, @since 2.300.2)

- `RfConfig(channel, panId = 0x0011)` — 채널 11~26, PAN 0x0000~0xFFFE(0xFFFF 금지). 앱은 PAN을 기본값으로 고정한다. `RECOMMENDED_CHANNELS` = 15, 20, 25, 26.
- **FF05 바이트 순서: `[channel][pan_lo][pan_hi]` (PAN 리틀 엔디언)** — 2026-12-10 결정으로 ANNOUNCE 페이로드와 같다. r8 문서의 `[pan_hi][pan_lo]` 표기는 갱신 대상이다. 예: 채널 25 / PAN 0x0011 → `19 11 00`.

| API | 설명 |
|---|---|
| `Device.kind: DeviceKind` | 이름 접미사로 판별(§2.8.1): `… RL` RELAY, `… RP` REPEATER, `…GL`/`…LS` WAND, 그 밖 UNKNOWN (@since 2.300.3) |
| `Device.isRfConfigSupported()` | LCS 아래 FF05가 있는가 (중계기·리피터, v2.3 응원봉 BLE 모드) |
| `Device.canWriteRfConfig()` | FF05가 있고, 응원봉이면 펌웨어 2.3.0 이상(버전을 모르면 허용). 2.2 응원봉의 FF05는 읽기 전용 (@since 2.300.3) |
| `Device.readRfConfig { Result<RfConfig> }` | FF05 읽기. **본딩 필요** — 기기가 ATT 0x05/0x0F(또는 0x89)로 거부하면 SDK가 페어링(시스템 창이 뜰 수 있음)을 기다린 뒤(최대 30초) 1회 재시도한다(2.300.3~) |
| `Device.writeRfConfig(config) { Result<RfConfig> }` | FF05 쓰기(Write With Response) 후 다시 읽어 같을 때만 성공. 중계기·리피터는 즉시 적용(BLE 연결 유지), 응원봉은 다음 RF 모드 부팅 때 적용. 방송 중에는 `BROADCASTING`, 2.3.0 미만 응원봉은 `FIRMWARE_TOO_OLD`로 거부. 페어링 재시도는 읽기와 같다 |
| `Device.startRfConfigBroadcast(config, windowMs = 60000, periodMs = 500) { RfBroadcastStatus }` | **중계기**에 FF0A cmdIndex 6(RF_CONFIG_ANNOUNCE)을 500ms마다 보낸다. sessionId는 방송마다 하나(앱 저장값 +1, 255 다음 1, 없으면 무작위), effectIndex는 프레임마다 +1. **방송 동안 이 기기로 가는 FF01/FF02/FF03/FF0A 전송은 모두 거부**되고, 재생 중인 타임라인·이펙트는 멈춘다 |
| `Device.finishRfConfigBroadcast()` | 정상 종료: ANNOUNCE 중지(CANCEL은 보내지 않음 — 안 누른 응원봉은 5초 뒤 스스로 대기 해제)하고 다른 전송 차단을 푼다 → FINISHED. 방송 창이 끝나도 같다(→ TIMED_OUT). **중계기 FF05는 바꾸지 않는다** — 앱이 운영자에게 이어서 할지 물은 뒤 `writeRfConfig`로 바꾼다 |
| `Device.cancelRfConfigBroadcast()` | 중단: RF_CONFIG_CANCEL(cmdIndex 7)을 150ms 간격 3회 → 대기 중인 응원봉이 바로 원래대로. 중계기 채널은 그대로 |
| `Device.sendRfConfigConfirmEffect()` | 도달 확인 Effect(`RF_CONFIRM_EFFECT`: 흰색 blink 200ms 주기, 1초 뒤 꺼짐). 자동으로 보내지 않는다 — 앱이 운영자에게 물어본 뒤 호출. 방송 중이면 `false` (@since 2.300.3) |
| `Device.isRfConfigBroadcasting()` | 방송 중인가 |

`RfBroadcastStatus.State`: RUNNING(전송마다) → FINISHED / TIMED_OUT(`endedNormally`, 중계기는 그대로) 또는 FAILED(연결 끊김, `error`). 취소는 RUNNING → CANCELLED. `RfBroadcastStatus.target` = 방송한 채널/PAN.

`RfConfigException.error`: NOT_CONNECTED, NOT_SUPPORTED, INVALID_VALUE(0x0D/0x13), VERIFY_MISMATCH, BROADCASTING, **PAIRING_FAILED**(페어링 거부·시간 초과 또는 페어링 후에도 거부 — 페어링 요청을 수락하고 다시 시도하라고 안내), **BOND_MISMATCH**(폰은 본딩돼 있는데 기기 쪽 본딩이 지워짐 — "휴대폰 블루투스 설정에서 기기 삭제 후 다시 연결", Android는 `Device.unbond()`도 가능, §2.9.6), FIRMWARE_TOO_OLD, OTHER. PAIRING_REQUIRED는 2.300.3부터 반환하지 않는다.

**본딩 불일치(§2.9.6, 2.300.3~)**: 연결을 시작할 때 폰이 본딩돼 있었는데 연결이 인증 실패(HCI 0x05/0x06)로 끊기거나 본딩이 사라지면 `ConnectionState.Disconnected(reason = BOND_MISMATCH)`, 연결 중 실패였다면 `connect`의 `onFailed`에 `BondMismatchException`.

**리피터(§2.8.3, 2.300.3~)**: 이름이 `RP`로 끝나는 기기에는 FF01/FF02/FF03/FF0A 쓰기를 SDK가 거부(`false`)한다. 리피터 연결은 FF05와 OTA용. 방송(`startRfConfigBroadcast`)도 거부. 앱 스캔 필터에 `addName("RP", ENDS_WITH)`를 넣어야 목록에 나온다(LCS UUID를 광고하지 않음).

권장 순서(§2.7.7): 방송 시작 → 운영자가 응원봉 버튼을 눌러 확정 → `finishRfConfigBroadcast()` → 운영자에게 "이어서 중계기 변경·확인 신호를 보낼까요?"를 물은 뒤 `writeRfConfig(config)`(중계기) → `sendRfConfigConfirmEffect()`(흰색 1초) → 리피터는 따로 FF05 변경(안내).

## 9. 버전

`lightstick` / `lightstick-internal-core` / `lightstick-sdk` 세 모듈 모두 `group="com.lightstick"`, `version="2.300.4"`으로 통일 배포.

**버전 형식**: 펌웨어가 `M.m.b`(규격 v2.3 §6)이면 SDK는 `M.mbb.B` — 앞 두 자리는 대응하는 프로토콜/펌웨어, 마지막 `B`는 SDK 빌드. 규격서 외 사유로 SDK를 고치면 `B`를 1 올린다.

| SDK | 내용 |
|---|---|
| 2.300.4 | 방송 "완료"·창 만료 때 중계기 FF05를 자동으로 바꾸지 않음(`APPLYING_RELAY`·`relayApplied` 제거, `endedNormally` 추가) — 앱이 이어서 할지 물은 뒤 `writeRfConfig` + `sendRfConfigConfirmEffect` |
| 2.300.3 | RF 채널 마무리: FF05 자동 페어링·1회 재시도(`PAIRING_FAILED` / `BOND_MISMATCH`), 방송 종료·창 만료는 ANNOUNCE만 멈춤(중계기 변경은 앱이 물은 뒤 `writeRfConfig`, `State.endedNormally`, CANCEL은 취소 때만), 2.3.0 미만 응원봉 FF05 쓰기 거부(`canWriteRfConfig`, `FIRMWARE_TOO_OLD`), 본딩 불일치(`DisconnectReason.BOND_MISMATCH`, `BondMismatchException`), `DeviceKind`·리피터 쓰기 차단, 확인 Effect `sendRfConfigConfirmEffect()` |
| 2.300.0 | 프로토콜 v2.3 r8 대응: `FirmwareVersion` 3자리(구형 2.2xx 포함), `SHOW_ENTER` deprecated, Control effectIndex 0..255 순환·연결마다 무작위 시작, 중계기·리피터 SMP OTA(`OtaType`) |
