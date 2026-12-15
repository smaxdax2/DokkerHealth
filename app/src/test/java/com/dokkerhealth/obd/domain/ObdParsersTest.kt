package com.dokkerhealth.obd.domain

import com.dokkerhealth.obd.bluetooth.ReadOnlyElm327Manager
import com.dokkerhealth.obd.location.GpsMotionTracker
import com.dokkerhealth.obd.model.MotionPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ObdParsersTest {

    @Test
    fun `enforces strict read-only command whitelist`() {
        // Allowed read-only commands
        listOf("ATZ", "ATRV", "0105", "020C00", "03", "07", "0902", "0A", "1003", "10C0", "1902FF", "22242C")
            .forEach { ReadOnlyElm327Manager.assertReadOnlyCommand(it) }

        // Blocked write / clear / reset / coding commands
        val forbidden = listOf("04", "14FFFFFF", "1101", "2E200100", "3101FF00", "2F123403", "2701")
        for (cmd in forbidden) {
            var blocked = false
            try {
                ReadOnlyElm327Manager.assertReadOnlyCommand(cmd)
            } catch (_: SecurityException) {
                blocked = true
            }
            assertTrue("Expected non-read-only command $cmd to be blocked!", blocked)
        }
    }

    @Test
    fun `parses supported Mode 01 PID bitmap`() {
        // 41 00 BE 1F A8 13 -> bit 31=PID 01, bit 29=PID 03, bit 28=PID 04, bit 27=PID 05, ... bit 0=PID 20
        val supported = ObdParsers.parseSupportedPidBitmap("4100BE1FA813", 0x00)
        assertTrue(0x04 in supported)
        assertTrue(0x05 in supported)
        assertTrue(0x0C in supported)
        assertTrue(0x0D in supported)
        assertTrue(0x20 in supported)
        assertFalse(0x02 in supported)
    }

    @Test
    fun `parses diesel Mode 0101 readiness status`() {
        // A=00 (MIL OFF, 0 DTCs), B=0F (Compression Ignition bit3=1 + Misfire/Fuel/Comp avail & ready), C=C0 (DPF+EGR avail), D=00 (both ready)
        val (milOn, count, summary) = ObdParsers.parseMode0101Readiness("41 01 00 0F C0 00")
        assertFalse(milOn)
        assertEquals(0, count)
        assertTrue(summary.contains("Diesel/CI"))
        assertTrue(summary.contains("DPF_PM_Filter=OK"))
        assertTrue(summary.contains("EGR_VVT=OK"))
    }

    @Test
    fun `parses multi-frame VIN from Mode 0902`() {
        // "UU10SDCJ550000001" in ASCII hex
        val vinHex = "UU10SDCJ550000001".toByteArray(Charsets.US_ASCII).joinToString("") { "%02X".format(it) }
        val raw = "014\n0:490201${vinHex.substring(0, 6)}\n1:${vinHex.substring(6, 20)}\n2:${vinHex.substring(20)}"
        assertEquals("UU10SDCJ550000001", ObdParsers.parseVin0902(raw))
    }

    @Test
    fun `parses standard OBD and UDS DTCs`() {
        assertEquals(listOf("P0409"), ObdParsers.parseStandardObdDtcs("43 01 04 09", "43"))
        assertEquals(
            listOf("P0530-16(st:2F)"),
            ObdParsers.parseUds1902Dtcs("59 02 FF 05 30 16 2F")
        )
    }

    @Test
    fun `classifies GPS motion phases cleanly`() {
        assertEquals(MotionPhase.STOPPED, GpsMotionTracker.classifyPhase(0.5, 0.0))
        assertEquals(MotionPhase.ACCEL, GpsMotionTracker.classifyPhase(45.0, 1.2))
        assertEquals(MotionPhase.CRUISE, GpsMotionTracker.classifyPhase(80.0, 0.05))
        assertEquals(MotionPhase.DECEL, GpsMotionTracker.classifyPhase(50.0, -1.1))
    }
}
