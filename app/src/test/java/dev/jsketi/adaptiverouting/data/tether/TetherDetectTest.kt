package dev.jsketi.adaptiverouting.data.tether

import dev.jsketi.adaptiverouting.data.tether.TetherDetect.Iface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 테더 iface·PC IP 판정 순수 로직 검증 (산출물 A §8·§7.4-5b). */
class TetherDetectTest {

    @Test fun `테더 이름 접두사 판정`() {
        assertTrue(TetherDetect.isTetherName("eth0"))
        assertTrue(TetherDetect.isTetherName("usb0"))
        assertTrue(TetherDetect.isTetherName("rndis0"))
        assertTrue(TetherDetect.isTetherName("ncm0"))
        // 업스트림·루프백은 테더 아님.
        assertFalse(TetherDetect.isTetherName("wlan0"))
        assertFalse(TetherDetect.isTetherName("rmnet_data0"))
        assertFalse(TetherDetect.isTetherName("lo"))
    }

    @Test fun `UP 인 테더 중 이름 오름차순 첫번째`() {
        val ifaces = listOf(
            Iface("lo", true), Iface("wlan0", true), Iface("rmnet1", true),
            Iface("usb0", true), Iface("eth0", true),
        )
        assertEquals("eth0", TetherDetect.pickTether(ifaces))   // eth0 < usb0
    }

    @Test fun `DOWN 테더는 무시`() {
        val ifaces = listOf(Iface("eth0", false), Iface("usb0", true))
        assertEquals("usb0", TetherDetect.pickTether(ifaces))   // eth0 DOWN → usb0
    }

    @Test fun `테더 없음이면 null`() {
        assertNull(TetherDetect.pickTether(listOf(Iface("wlan0", true), Iface("rmnet1", true))))
        assertNull(TetherDetect.pickTether(emptyList()))
    }

    @Test fun `주입 불가 iface명은 제외`() {
        // 실기기엔 없겠지만 방어 — 가드 실패 이름은 후보에서 제외.
        assertNull(TetherDetect.pickTether(listOf(Iface("eth0;x", true))))
    }

    @Test fun `ip neigh 에서 첫 IPv4 PC IP`() {
        val out = """
            192.168.42.129 lladdr 00:11:22:33:44:55 REACHABLE
            192.168.42.130 lladdr aa:bb:cc:dd:ee:ff STALE
        """.trimIndent()
        assertEquals("192.168.42.129", TetherDetect.parseNeighIpv4(out))
    }

    @Test fun `FAILED·INCOMPLETE 이웃은 건너뜀`() {
        val out = """
            192.168.42.200 FAILED
            192.168.42.129 lladdr 00:11:22:33:44:55 REACHABLE
        """.trimIndent()
        assertEquals("192.168.42.129", TetherDetect.parseNeighIpv4(out))
        assertNull(TetherDetect.parseNeighIpv4("192.168.42.200 FAILED"))
        assertNull(TetherDetect.parseNeighIpv4(""))
    }
}
