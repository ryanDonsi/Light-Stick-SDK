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
     * Not returned since 2.300.3 — the SDK pairs and retries by itself and reports
     * [PAIRING_FAILED] or [BOND_MISMATCH] instead.
     */
    PAIRING_REQUIRED,
    /** The device rejected the value (ATT 0x0D / 0x13). */
    INVALID_VALUE,
    /** Written, but the value read back differs (§2.9.2: the read-back decides success). */
    VERIFY_MISMATCH,
    /** An RF broadcast is running through this device; finish or cancel it first. */
    BROADCASTING,
    /**
     * FF05 needs a bonded (encrypted) link (§2.9.2). The SDK started pairing and retried once,
     * but pairing was rejected / timed out or the device still refused. Ask the user to accept
     * the pairing request and try again. @since 2.300.3
     */
    PAIRING_FAILED,
    /**
     * The phone holds a bond the device no longer has (§2.9.6, e.g. a wand whose bonds were
     * erased). Tell the user to remove the device in the phone's Bluetooth settings (or call
     * [Device.unbond]) and connect again. @since 2.300.3
     */
    BOND_MISMATCH,
    /** A wand with firmware older than 2.3.0: its FF05 is read-only (§2.9). @since 2.300.3 */
    FIRMWARE_TOO_OLD,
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
    /** Time left in the broadcast window (0 once ANNOUNCE has stopped). */
    val remainingMs: Long,
    /** ANNOUNCE frames queued so far. */
    val sentCount: Int,
    /** Why it failed, for [State.FAILED] (connection lost → [RfConfigError.NOT_CONNECTED]). @since 2.300.3 */
    val error: RfConfigError? = null,
    /** The channel / PAN being broadcast (and written to the relay at the end). @since 2.300.3 */
    val target: RfConfig? = null
) {
    /**
     * Order matters: the SDK maps states by ordinal — new states are only appended.
     */
    enum class State {
        RUNNING,
        /**
         * Operator finished ([Device.finishRfConfigBroadcast]): ANNOUNCE stopped and the relay's
         * FF05 was written and verified — the relay is on the new channel. Wands that were not
         * pressed release by themselves 5 s later.
         */
        FINISHED,
        /** [Device.cancelRfConfigBroadcast]: CANCEL sent; waiting wands released at once; relay unchanged. */
        CANCELLED,
        /** The window elapsed; like [FINISHED], the relay's FF05 was written and verified. */
        TIMED_OUT,
        /** Connection dropped, or the relay FF05 step failed — see [RfBroadcastStatus.error]. */
        FAILED,
        /** ANNOUNCE stopped; the SDK is writing the relay's FF05 (may show the pairing dialog). @since 2.300.3 */
        APPLYING_RELAY;

        /** True once the broadcast and its relay step are over (other payloads allowed again). */
        val isEnded: Boolean get() = this != RUNNING && this != APPLYING_RELAY

        /** True if the relay now uses the broadcast's channel / PAN. */
        val relayApplied: Boolean get() = this == FINISHED || this == TIMED_OUT
    }
}

/**
 * Device kind by name suffix (BLE protocol v2.3 §2.8.1). Relays and repeaters share FF06 = 0,
 * so only the name tells them apart.
 *
 * @since 2.300.3
 */
enum class DeviceKind {
    /** Name ends with "RL". */
    RELAY,
    /**
     * Name ends with "RP". Repeaters do not advertise the LCS UUID and ignore FF01~FF03 / FF0A:
     * the SDK refuses those writes; connect only for FF05 and firmware update (§2.8.3).
     */
    REPEATER,
    /** Name ends with "GL" or "LS" (wand in BLE mode). */
    WAND,
    UNKNOWN;

    companion object {
        @JvmStatic
        fun fromName(name: String?): DeviceKind {
            val n = name?.trim()?.uppercase() ?: return UNKNOWN
            return when {
                n.endsWith("RL") -> RELAY
                n.endsWith("RP") -> REPEATER
                n.endsWith("GL") || n.endsWith("LS") -> WAND
                else -> UNKNOWN
            }
        }
    }
}

/**
 * The phone is bonded with the device but the device no longer has the bond (protocol v2.3
 * §2.9.6) — delivered to [Device.connect]'s `onFailed`. Tell the user to remove the device in the
 * phone's Bluetooth settings (Android: [Device.unbond] also works) and connect again.
 *
 * @since 2.300.3
 */
class BondMismatchException(val mac: String, cause: Throwable? = null) :
    Exception("Bond mismatch with $mac: remove the device in the phone's Bluetooth settings and connect again", cause)
