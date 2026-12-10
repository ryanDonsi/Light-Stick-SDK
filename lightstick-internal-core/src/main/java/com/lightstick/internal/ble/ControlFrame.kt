package com.lightstick.internal.ble

import androidx.annotation.RestrictTo

/** Pure layout-C Control frame helpers (BLE protocol v2.2 §2.6.1). Public for unit tests only. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
object ControlFrame {
    const val MSG_TYPE_CONTROL = 3
    const val FRAME_SIZE = 20

    // cmdIndex codes (§2.6.3) — mirrored by the public ControlCmd enum.
    const val CMD_PAUSE = 3
    const val CMD_RESUME = 4
    const val CMD_RF_CONFIG_ANNOUNCE = 6
    const val CMD_RF_CONFIG_CANCEL = 7
    private const val EFFECT_INDEX_MAX = 0xFF

    /** Builds a 20-byte layout-C frame: msgType@0, groupMask@1-4 (u32 LE), cmdIndex@5, effectIndex@17. */
    @JvmStatic
    fun build(cmdIndex: Int, groupMask: Long, effectIndex: Int): ByteArray {
        require(cmdIndex in 0..0xFF) { "cmdIndex must be within 0..255" }
        require(groupMask in 0L..0xFFFFFFFFL) { "groupMask must be within 0..0xFFFFFFFF" }
        require(effectIndex in 0..EFFECT_INDEX_MAX) { "effectIndex must be within 0..255" }
        return ByteArray(FRAME_SIZE).also { b ->
            b[0] = MSG_TYPE_CONTROL.toByte()
            b[1] = (groupMask and 0xFF).toByte()
            b[2] = ((groupMask ushr 8) and 0xFF).toByte()
            b[3] = ((groupMask ushr 16) and 0xFF).toByte()
            b[4] = ((groupMask ushr 24) and 0xFF).toByte()
            b[5] = cmdIndex.toByte()
            b[17] = effectIndex.toByte()
        }
    }

    /**
     * RF_CONFIG_ANNOUNCE (cmdIndex 6, v2.3 §2.7.2): groupMask 0, channel@6, panId@7-8 (u16 LE),
     * sessionId@9, check@10 = channel ^ pan_lo ^ pan_hi ^ sessionId ^ 0xA5.
     */
    @JvmStatic
    fun announce(channel: Int, panId: Int, sessionId: Int, effectIndex: Int): ByteArray {
        RfConfigCodec.requireValid(channel, panId)
        require(sessionId in 1..0xFF) { "sessionId must be within 1..255" }
        return build(CMD_RF_CONFIG_ANNOUNCE, 0L, effectIndex).also { b ->
            b[6] = channel.toByte()
            b[7] = (panId and 0xFF).toByte()
            b[8] = ((panId ushr 8) and 0xFF).toByte()
            b[9] = sessionId.toByte()
            b[10] = announceCheck(channel, panId, sessionId).toByte()
        }
    }

    /** RF_CONFIG_CANCEL (cmdIndex 7): groupMask 0, sessionId@6 (0 = every broadcast). */
    @JvmStatic
    fun cancel(sessionId: Int, effectIndex: Int): ByteArray {
        require(sessionId in 0..0xFF) { "sessionId must be within 0..255" }
        return build(CMD_RF_CONFIG_CANCEL, 0L, effectIndex).also { b -> b[6] = sessionId.toByte() }
    }

    @JvmStatic
    fun announceCheck(channel: Int, panId: Int, sessionId: Int): Int =
        (channel xor (panId and 0xFF) xor ((panId ushr 8) and 0xFF) xor sessionId xor 0xA5) and 0xFF

    /** Next broadcast sessionId: previous + 1 (255 → 1), or random 1..255 when none is known. */
    @JvmStatic
    fun nextSessionId(previous: Int?): Int =
        if (previous == null || previous !in 1..0xFF) kotlin.random.Random.nextInt(1, 0x100)
        else if (previous == 0xFF) 1 else previous + 1

    /** 0..255 cyclic. The firmware only needs the value to differ from the previous command. */
    @JvmStatic
    fun nextEffectIndex(current: Int): Int = (current + 1) and EFFECT_INDEX_MAX

    /**
     * Random starting value (0..255) for a new connection. Wands and relays drop a control whose
     * (command, target, effectIndex) equals the previous one, so starting every connection at the
     * same value could drop the first command after a reconnect / app restart (v2.3 §2.7.2) and
     * would often collide with the relay's own auto SHOW_EXIT sequence (§2.6.5).
     */
    @JvmStatic
    fun randomEffectIndex(): Int = kotlin.random.Random.nextInt(EFFECT_INDEX_MAX + 1)
}
