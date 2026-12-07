package com.lightstick.device

/**
 * Wand / relay / repeater firmware version, per the BLE protocol v2.3 §6 versioning rule:
 * `<protocol major>.<protocol minor>.<build>` (e.g. `2.3.0`, `2.3.1`, `2.3.25`).
 *
 * The major.minor part is the protocol version and the build grows from 0 within one protocol.
 * Comparison is numeric — major, then minor, then build — never lexical or as a decimal, so
 * `1.0.7 < 2.2.0 < 2.2.3 < 2.3.0 < 2.3.1 < 2.3.25`.
 *
 * [parse] also reads the legacy v2.2 notation (§6.3): two numbers whose second has 3 digits,
 * where the first digit is the minor and the last two are the build (`2.203` → `2.2.3`,
 * `2.200` → `2.2.0`).
 *
 * @property major Protocol major.
 * @property minor Protocol minor.
 * @property build Build number within the protocol (0..65535).
 * @since 2.300.0 (replaces the 2.200.x `FirmwareVersion(major, minorBuild)`)
 */
data class FirmwareVersion(val major: Int, val minor: Int, val build: Int) : Comparable<FirmwareVersion> {

    init {
        require(major >= 0 && minor >= 0 && build >= 0) { "version parts must be >= 0" }
    }

    override fun compareTo(other: FirmwareVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.build })

    /** Always the v2.3 form `major.minor.build` (a legacy `2.203` prints as `2.2.3`). */
    override fun toString(): String = "$major.$minor.$build"

    companion object {
        /** First firmware that implements protocol v2.2 (Control / FF0A). Legacy `2.200`. */
        @JvmField val PROTOCOL_2_2 = FirmwareVersion(2, 2, 0)

        /**
         * First firmware that implements protocol v2.3 (button-state model, RF channel/PAN
         * broadcast change, wand FF05 write, relay auto SHOW_EXIT).
         */
        @JvmField val PROTOCOL_2_3 = FirmwareVersion(2, 3, 0)

        /**
         * Parses a DIS Firmware Revision string (§6.5).
         *
         * - three numbers → (major, minor, build): `"2.3.1"` → 2.3.1, `"1.0.7"` → 1.0.7
         * - two numbers whose second has exactly 3 digits → legacy v2.2 notation:
         *   `"2.203"` → 2.2.3
         *
         * A leading `v`/`V` and surrounding whitespace / NULs are ignored.
         *
         * @return the parsed version, or `null` for anything else (e.g. `"2.2"`, `"2.2000"`).
         */
        @JvmStatic
        fun parse(raw: String?): FirmwareVersion? {
            val s = raw?.trim { it.isWhitespace() || it == '\u0000' }
                ?.removePrefix("v")?.removePrefix("V") ?: return null
            val parts = s.split('.')
            if (parts.any { it.isEmpty() || !it.all(Char::isDigit) || it.length > 5 }) return null
            return when (parts.size) {
                3 -> FirmwareVersion(parts[0].toInt(), parts[1].toInt(), parts[2].toInt())
                2 -> {
                    val legacy = parts[1]
                    if (legacy.length != 3) return null
                    FirmwareVersion(parts[0].toInt(), legacy.substring(0, 1).toInt(), legacy.substring(1).toInt())
                }
                else -> null
            }
        }
    }
}
