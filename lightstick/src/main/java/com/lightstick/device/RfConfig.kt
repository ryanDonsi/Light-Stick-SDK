package com.lightstick.device

/**
 * 802.15.4 RF channel / PAN of a relay, repeater or wand (BLE protocol v2.3 §2.7, §2.9).
 *
 * All three device kinds must share the same (channel, panId) to talk to each other. PAN is fixed
 * to [DEFAULT_PAN_ID] in the apps; only the channel is edited.
 *
 * @since 2.300.2
 */
data class RfConfig(
    val channel: Int,
    val panId: Int = DEFAULT_PAN_ID
) {
    init {
        require(channel in CHANNEL_RANGE) { "channel must be within $CHANNEL_RANGE" }
        require(panId in 0..MAX_PAN_ID) { "panId must be within 0x0000..0xFFFE (0xFFFF is reserved)" }
    }

    override fun toString(): String = "RfConfig(channel=$channel, panId=0x${"%04X".format(panId)})"

    companion object {
        /** Valid 802.15.4 channels. */
        @JvmField val CHANNEL_RANGE: IntRange = 11..26
        const val DEFAULT_CHANNEL: Int = 25
        const val DEFAULT_PAN_ID: Int = 0x0011
        const val MAX_PAN_ID: Int = 0xFFFE

        /** Channels in the gaps between Wi-Fi 1/6/11 (§2.7.3-6). */
        @JvmField val RECOMMENDED_CHANNELS: List<Int> = listOf(15, 20, 25, 26)

        fun isValidChannel(channel: Int): Boolean = channel in CHANNEL_RANGE
    }
}

/**
 * Why an FF05 RF Config read / write failed.
 *
 * @since 2.300.2
 */
enum class RfConfigError {
    /** Not connected. */
    NOT_CONNECTED,
    /** The device has no FF05 under LCS (old firmware, or not a relay / repeater / v2.3 wand). */
    NOT_SUPPORTED,
    /**
     * ATT 0x05 / 0x0F: FF05 needs a bonded (encrypted) link. Android usually starts pairing by
     * itself; if pairing failed (e.g. the device erased its bonds) tell the user to remove the
     * device in the phone's Bluetooth settings and connect again (§2.9.6).
     */
    PAIRING_REQUIRED,
    /** The device rejected the value (ATT 0x0D / 0x13). */
    INVALID_VALUE,
    /** Written, but the value read back differs (§2.9.2: the read-back decides success). */
    VERIFY_MISMATCH,
    /** An RF broadcast is running through this device; finish or cancel it first. */
    BROADCASTING,
    OTHER
}

/** FF05 failure. @since 2.300.2 */
class RfConfigException(val error: RfConfigError, message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * Progress of an RF_CONFIG_ANNOUNCE broadcast ([Device.startRfConfigBroadcast]).
 *
 * @since 2.300.2
 */
data class RfBroadcastStatus(
    val state: State,
    /** 1..255, the same for the whole broadcast. */
    val sessionId: Int,
    /** Time left in the broadcast window (0 once ended). */
    val remainingMs: Long,
    /** ANNOUNCE frames queued so far. */
    val sentCount: Int
) {
    enum class State {
        RUNNING,
        /** [Device.finishRfConfigBroadcast]: ANNOUNCE stopped; wands release by themselves 5 s later. */
        FINISHED,
        /** [Device.cancelRfConfigBroadcast]: CANCEL sent; waiting wands released at once. */
        CANCELLED,
        /** The broadcast window elapsed. */
        TIMED_OUT,
        /** The connection dropped. */
        FAILED;

        val isEnded: Boolean get() = this != RUNNING
    }
}
