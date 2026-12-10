package com.lightstick.internal.ble

import java.util.UUID

/**
 * Centralized UUID constants used by the internal BLE layer.
 *
 * Keeping UUIDs in one place avoids scattering literals in code and simplifies
 * product-wide updates. Ensure these values match the current **product UUID plan**.
 *
 * @since 1.0.0
 */
internal object UuidConstants {

    // ===== CCCD (Descriptor) ==================================================
    /** Client Characteristic Configuration Descriptor UUID (표준 0x2902) */
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** CCCD: Notifications 활성화 (0x0100) */
    val CCCD_ENABLE_NOTIFICATION: ByteArray = byteArrayOf(0x01, 0x00)
    /** CCCD: Indications 활성화 (0x0200) */
    val CCCD_ENABLE_INDICATION: ByteArray = byteArrayOf(0x02, 0x00)
    /** CCCD: 비활성화 (0x0000) */
    val CCCD_DISABLE: ByteArray = byteArrayOf(0x00, 0x00)

    // ===== LED Control Service (Custom, 0001fe01) ============================
    // All FF01–FF04 characteristics belong to this single service.
    /** LED Control Service (LCS). */
    val LCS_SERVICE: UUID = UUID.fromString("0001fe01-0000-1000-8000-00805f9800c4")

    /** FF01 — 4B color packet: [R, G, B, transition]. */
    val LCS_COLOR: UUID = UUID.fromString("0001ff01-0000-1000-8000-00805f9800c4")
    /** FF02 — 20B effect payload (LSEffectPayload v1.4). */
    val LCS_PAYLOAD: UUID = UUID.fromString("0001ff02-0000-1000-8000-00805f9800c4")
    /** FF03 — Game Command: Write READY / STOP / CLEAR payloads (spec §9.2). */
    val LCS_GAME_CMD: UUID = UUID.fromString("0001ff03-0000-1000-8000-00805f9800c4")
    /** FF04 — Game Result: Notify 20-byte result packets from relay (spec §2.3 / §7.1). */
    val LCS_GAME_RESULT: UUID = UUID.fromString("0001ff04-0000-1000-8000-00805f9800c4")
    /** FF06 — Device Mode: Read-only, 1 byte (0=relay/중계기, 1=BLE Only) (spec v2.8 §2.1). */
    val LCS_DEVICE_MODE: UUID = UUID.fromString("0001ff06-0000-1000-8000-00805f9800c4")

    /**
     * FF09 — Broadcasting: Read/Write (with response), 1 byte (0=single, 1=relay to nearby wands,
     * default 1). BLE-mode wands only; absent on relays (BLE protocol v2.1 §2.5).
     */
    val LCS_BROADCASTING: UUID = UUID.fromString("0001ff09-0000-1000-8000-00805f9800c4")

    /**
     * FF0A — Control (공연 제어): Write With Response, 20B layout C (msgType=3). Present on relays
     * and BLE-mode master wands (BLE protocol v2.2 §2.6).
     */
    val LCS_CONTROL: UUID = UUID.fromString("0001ff0a-0000-1000-8000-00805f9800c4")

    /**
     * FF05 RF Config under LCS (v2.3 §2.9): Read / Write With Response, 3 bytes
     * [channel][pan_lo][pan_hi]. Needs an encrypted (bonded) link. Same UUID as [MAC_CHAR], but
     * a different service — always look it up under [LCS_SERVICE].
     */
    val LCS_RF_CONFIG: UUID = UUID.fromString("0001ff05-0000-1000-8000-00805f9800c4")

    // ===== Generic Access Profile (Standard) =====================================
    /** Generic Access Profile (GAP) service. Device Name (0x2A00) lives here, not in DIS. */
    val GAP_SERVICE: UUID = UUID.fromString("00001800-0000-1000-8000-00805f9b34fb")

    // ===== Battery Service (Standard) ========================================
    /** Battery Service (BAS). */
    val BAS_SERVICE: UUID = UUID.fromString("0000180F-0000-1000-8000-00805f9b34fb")

    /** Battery Level characteristic (0..100%). */
    val BAS_LEVEL: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

    // ===== Device Information (Standard) =====================================
    /** Device Information Service (DIS). */
    val DIS_SERVICE: UUID = UUID.fromString("0000180A-0000-1000-8000-00805f9b34fb")

    /** Device name shown to users (e.g., “LightStick A”) */
    val DIS_DEVICE_NAME: UUID = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")
    /** Model Number String. */
    val DIS_MODEL_NUMBER: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
    /** Firmware revision string (e.g., v1.0.3) */
    val DIS_FW_REVISION: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
    /** Manufacturer Name String. */
    val DIS_MANUFACTURER: UUID = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb")


    // ===== MAC (Custom) ======================================================
    /** Custom service exposing internal MAC address string (if separate from adv MAC). */
    val MAC_SERVICE: UUID = UUID.fromString("0001fe03-0000-1000-8000-00805f9800c4")

    /** Internal MAC address characteristic. */
    val MAC_CHAR: UUID = UUID.fromString("0001ff05-0000-1000-8000-00805f9800c4")

    // ===== OTA (Telink style) ================================================
    /** OTA Update Service. */
    val OTA_SERVICE: UUID = UUID.fromString("1d14d6ee-fd63-4fa1-bfa4-8f47b42119f0")

    /** OTA Data characteristic (write/notify as per protocol). */
    val OTA_DATA: UUID = UUID.fromString("1d14d6ee-fd63-4fa1-bfa4-8f47b42119f1")

    // ===== SMP (MCUmgr, relay / repeater firmware update — protocol v2.3 §4.9) ==========
    val SMP_SERVICE: UUID = UUID.fromString("8d53dc1d-1db7-4cd3-868b-8a527460aa84")

    val SMP_CHAR: UUID = UUID.fromString("da2e7828-fbce-4e01-ae9e-261174997c48")

    // ===== Concert Library (Optional Custom, 0001fe02) =======================
    /** Concert Library Service (optional, for batch EFX sync). */
    val CONCERT_SERVICE: UUID = UUID.fromString("0001fe02-0000-1000-8000-00805f9800c4")

    /** Concert data characteristic (FF04 under CONCERT_SERVICE — distinct from LCS_GAME_RESULT). */
    val CONCERT_CHAR: UUID = UUID.fromString("0001ff04-0000-1000-8000-00805f9800c4")
}
