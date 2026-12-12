package com.bigmoe.onedge.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeOnLanTest {
    @Test
    fun parsesMacFormats() {
        val want = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0x01, 0x02, 0x03)
        assertArrayEquals(want, WakeOnLan.parseMac("AA:BB:CC:01:02:03"))
        assertArrayEquals(want, WakeOnLan.parseMac("aa-bb-cc-01-02-03"))
        assertArrayEquals(want, WakeOnLan.parseMac("aabbcc010203"))
        assertNull(WakeOnLan.parseMac("aa:bb:cc"))
        assertNull(WakeOnLan.parseMac("zz:bb:cc:01:02:03"))
    }

    @Test
    fun magicPacketIsSyncThenSixteenMacs() {
        val mac = WakeOnLan.parseMac("01:02:03:04:05:06")!!
        val p = WakeOnLan.magicPacket(mac)
        assertEquals(102, p.size)
        for (i in 0 until 6) assertEquals(0xFF.toByte(), p[i])
        assertArrayEquals(mac, p.copyOfRange(96, 102))
    }

    @Test
    fun hostPortFromBaseUrl() {
        assertEquals("192.168.1.20" to 8080, WakeOnLan.hostPort("http://192.168.1.20:8080/v1"))
        assertEquals("example.org" to 443, WakeOnLan.hostPort("https://example.org/v1"))
    }
}
