package com.lightstick.internal.ble.ota

import androidx.annotation.RestrictTo

/**
 * Minimal MCUboot image header reader (no Nordic library needed), used to reject a non-MCUboot
 * file before disconnecting anything and to know the version the device must report afterwards.
 *
 * MCUboot `image_header` (little endian): magic u32 @0 = 0x96F3B83D, ..., version @20 =
 * major u8, minor u8, revision u16, build_num u32. Protocol v2.3 §4.9.6: the relay / repeater
 * firmware version is `major.minor.revision` (e.g. 2.3.1).
 *
 * Public for unit tests only.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
object SmpImage {
    const val MAGIC = 0x96F3B83DL
    private const val HEADER_SIZE = 32

    /** (major, minor, revision) of an MCUboot image. */
    data class Version(val major: Int, val minor: Int, val revision: Int) {
        override fun toString(): String = "$major.$minor.$revision"
    }

    @JvmStatic
    fun isMcuBootImage(bytes: ByteArray): Boolean = bytes.size >= HEADER_SIZE && u32(bytes, 0) == MAGIC

    /** @throws IllegalArgumentException if [bytes] is not an MCUboot image (e.g. a Telink .bin). */
    @JvmStatic
    fun version(bytes: ByteArray): Version {
        require(isMcuBootImage(bytes)) { "Not an MCUboot image (signed .bin expected, magic 0x96F3B83D)" }
        return Version(
            major = bytes[20].toInt() and 0xFF,
            minor = bytes[21].toInt() and 0xFF,
            revision = (bytes[22].toInt() and 0xFF) or ((bytes[23].toInt() and 0xFF) shl 8)
        )
    }

    /**
     * Parses the version string the SMP image list reports for a slot ("2.3.1", or "2.3.1.0"
     * when a build number is appended). Returns null if it does not start with three numbers.
     */
    @JvmStatic
    fun parseSlotVersion(raw: String?): Version? {
        val parts = raw?.trim()?.split('.') ?: return null
        if (parts.size < 3) return null
        val n = parts.take(3).map { it.toIntOrNull() ?: return null }
        return Version(n[0], n[1], n[2])
    }

    private fun u32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)
}
