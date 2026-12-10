package com.lightstick

import com.lightstick.device.RfConfig
import com.lightstick.internal.ble.ControlFrame
import com.lightstick.internal.ble.RfConfigCodec
import org.junit.Assert.*
import org.junit.Test

/** BLE protocol v2.3 §2.7 (RF_CONFIG_ANNOUNCE / CANCEL) and §2.9 (FF05, PAN little endian). */
class RfConfigProtocolTest {

    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }

    @Test fun announceMatchesSpecExample() {
        // §2.7.2: channel 25, PAN 0x0011, sessionId 1, effectIndex 7
        val f = ControlFrame.announce(channel = 25, panId = 0x0011, sessionId = 1, effectIndex = 7)
        assertEquals("03 00 00 00 00 06 19 11 00 01 AC 00 00 00 00 00 00 07 00 00", hex(f))
        assertEquals(0xAC, ControlFrame.announceCheck(25, 0x0011, 1))
    }

    @Test fun cancelMatchesSpecExample() {
        val f = ControlFrame.cancel(sessionId = 1, effectIndex = 8)
        assertEquals("03 00 00 00 00 07 01 00 00 00 00 00 00 00 00 00 00 08 00 00", hex(f))
    }

    @Test fun announceRejectsInvalidValues() {
        assertThrows(IllegalArgumentException::class.java) { ControlFrame.announce(10, 0x11, 1, 0) }
        assertThrows(IllegalArgumentException::class.java) { ControlFrame.announce(27, 0x11, 1, 0) }
        assertThrows(IllegalArgumentException::class.java) { ControlFrame.announce(25, 0xFFFF, 1, 0) }
        assertThrows(IllegalArgumentException::class.java) { ControlFrame.announce(25, 0x11, 0, 0) }
    }

    @Test fun sessionIdNext() {
        assertEquals(2, ControlFrame.nextSessionId(1))
        assertEquals(1, ControlFrame.nextSessionId(255))
        repeat(200) { assertTrue(ControlFrame.nextSessionId(null) in 1..255) }
        repeat(50) { assertTrue(ControlFrame.nextSessionId(0) in 1..255) }
    }

    @Test fun ff05IsLittleEndian() {
        assertEquals("19 11 00", hex(RfConfigCodec.encode(25, 0x0011)))
        assertEquals("0F 34 12", hex(RfConfigCodec.encode(15, 0x1234)))
        assertEquals(25 to 0x0011, RfConfigCodec.decode(byteArrayOf(0x19, 0x11, 0x00)))
        assertNull(RfConfigCodec.decode(byteArrayOf(0x19, 0x11)))
    }

    @Test fun rfConfigValidation() {
        assertEquals(0x0011, RfConfig(20).panId)
        assertThrows(IllegalArgumentException::class.java) { RfConfig(10) }
        assertThrows(IllegalArgumentException::class.java) { RfConfig(25, 0xFFFF) }
        assertEquals(listOf(15, 20, 25, 26), RfConfig.RECOMMENDED_CHANNELS)
    }
}
