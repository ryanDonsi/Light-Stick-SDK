package com.lightstick.internal.ble

import androidx.annotation.RestrictTo

/**
 * FF05 (RF Config) value codec. 3 bytes `[channel][pan_lo][pan_hi]` — **PAN little endian**,
 * the same byte order as the RF_CONFIG_ANNOUNCE payload (project decision 2026-12-10; r8 draft
 * still shows `[pan_hi][pan_lo]` and is to be updated). Public for unit tests only.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
object RfConfigCodec {
    const val SIZE = 3
    const val CHANNEL_MIN = 11
    const val CHANNEL_MAX = 26
    const val PAN_MAX = 0xFFFE
    const val DEFAULT_PAN_ID = 0x0011
    const val DEFAULT_CHANNEL = 25

    @JvmStatic
    fun isValid(channel: Int, panId: Int): Boolean = channel in CHANNEL_MIN..CHANNEL_MAX && panId in 0..PAN_MAX

    @JvmStatic
    fun requireValid(channel: Int, panId: Int) {
        require(channel in CHANNEL_MIN..CHANNEL_MAX) { "channel must be within $CHANNEL_MIN..$CHANNEL_MAX" }
        require(panId in 0..PAN_MAX) { "panId must be within 0x0000..0xFFFE (0xFFFF is reserved)" }
    }

    @JvmStatic
    fun encode(channel: Int, panId: Int): ByteArray {
        requireValid(channel, panId)
        return byteArrayOf(channel.toByte(), (panId and 0xFF).toByte(), ((panId ushr 8) and 0xFF).toByte())
    }

    /** (channel, panId), or null if [bytes] is not a 3-byte value. */
    @JvmStatic
    fun decode(bytes: ByteArray?): Pair<Int, Int>? {
        if (bytes == null || bytes.size != SIZE) return null
        val ch = bytes[0].toInt() and 0xFF
        val pan = (bytes[1].toInt() and 0xFF) or ((bytes[2].toInt() and 0xFF) shl 8)
        return ch to pan
    }
}
