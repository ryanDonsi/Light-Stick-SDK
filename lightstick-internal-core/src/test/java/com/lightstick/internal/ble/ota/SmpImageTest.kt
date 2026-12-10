package com.lightstick.internal.ble.ota

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SmpImageTest {

    /** MCUboot header: magic 0x96F3B83D (LE) @0, version major/minor/revision(u16 LE)/build(u32) @20. */
    private fun header(major: Int, minor: Int, revision: Int) = ByteArray(64).also { b ->
        b[0] = 0x3D; b[1] = 0xB8.toByte(); b[2] = 0xF3.toByte(); b[3] = 0x96.toByte()
        b[20] = major.toByte(); b[21] = minor.toByte()
        b[22] = (revision and 0xFF).toByte(); b[23] = (revision shr 8).toByte()
    }

    @Test fun readsVersionFromHeader() {
        assertEquals(SmpImage.Version(2, 3, 1), SmpImage.version(header(2, 3, 1)))
        assertEquals(SmpImage.Version(2, 2, 203), SmpImage.version(header(2, 2, 203)))   // legacy image 2.2.203
        assertEquals(SmpImage.Version(2, 3, 300), SmpImage.version(header(2, 3, 300)))   // u16 revision
        assertEquals("2.3.25", SmpImage.version(header(2, 3, 25)).toString())
    }

    @Test fun rejectsNonMcuBootFiles() {
        assertTrue(SmpImage.isMcuBootImage(header(2, 3, 0)))
        assertFalse(SmpImage.isMcuBootImage(ByteArray(64)))            // e.g. a Telink .bin
        assertFalse(SmpImage.isMcuBootImage(header(2, 3, 0).copyOf(16)))  // too short
        assertThrows(IllegalArgumentException::class.java) { SmpImage.version(ByteArray(64)) }
    }

    @Test fun parsesSlotVersionStrings() {
        assertEquals(SmpImage.Version(2, 3, 1), SmpImage.parseSlotVersion("2.3.1"))
        assertEquals(SmpImage.Version(2, 3, 1), SmpImage.parseSlotVersion("2.3.1.0"))
        assertNull(SmpImage.parseSlotVersion("2.3"))
        assertNull(SmpImage.parseSlotVersion("x.y.z"))
        assertNull(SmpImage.parseSlotVersion(null))
    }
}
