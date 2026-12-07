package com.lightstick.ota

/**
 * Firmware update method.
 *
 * @property code Value shared with the internal layer (not the ordinal).
 * @since 2.300.0
 */
enum class OtaType(internal val code: Int) {
    /** Pick from the connected device's GATT services: Telink OTA service → [TELINK], SMP → [NORDIC_SMP]. */
    AUTO(0),

    /** Wands (Telink OTA, protocol §4.6). */
    TELINK(1),

    /**
     * Relay (RL) / repeater (RP): MCUboot + SMP (protocol v2.3 §4.9). Needs
     * `no.nordicsemi.android:mcumgr-ble:2.2.1` in the app. The image must be the signed
     * `zephyr.signed.bin` (not the .zip). Relay and repeater images are signed with the same key,
     * so the device does not reject the wrong one — **the app must make sure the file matches
     * the target (RL vs RP)**.
     */
    NORDIC_SMP(2);

    companion object {
        internal fun fromCode(code: Int): OtaType? = entries.firstOrNull { it.code == code && it != AUTO }
    }
}
