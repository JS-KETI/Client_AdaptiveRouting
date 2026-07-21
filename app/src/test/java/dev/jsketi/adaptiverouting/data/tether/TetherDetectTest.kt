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

    @Test fun `ip -o link show 파싱 — 실기기 ncm0 테더 감지`() {
        // Pixel 8a·Android 16 실기기 형태(USB-C 테더 = ncm0). NetworkInterface 로는 안 보이던 IF.
        val out = """
            1: lo: <LOOPBACK,UP,LOWER_UP> mtu 65536 qdisc noqueue state UNKNOWN mode DEFAULT group default qlen 1000\    link/loopback 00:00:00:00:00:00
            2: rmnet1: <UP,LOWER_UP> mtu 1500 qdisc pfifo_fast state UNKNOWN mode DEFAULT group default qlen 1000\    link/[519]
            23: wlan0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500 qdisc pfifo_fast state UP mode DORMANT group default qlen 1000\    link/ether aa:bb:cc:dd:ee:ff
            41: ncm0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500 qdisc pfifo_fast state UP mode DEFAULT group default qlen 1000\    link/ether 12:34:56:78:9a:bc
        """.trimIndent()
        val ifaces = TetherDetect.parseIpLink(out)
        // ncm0 이 파싱되고 UP 이며, pickTether 가 그것을 택해야 한다(과거엔 감지 실패로 스캐폴딩 미설치).
        assertTrue("ncm0 파싱됨", ifaces.any { it.name == "ncm0" && it.up && it.carrier })
        assertEquals("ncm0", TetherDetect.pickTether(ifaces))
    }

    @Test fun `admin UP 이지만 carrier 없는 테더는 PC 연결로 보지 않음`() {
        val out = "41: ncm0: <BROADCAST,MULTICAST,UP> mtu 1500 qdisc noop state DOWN"
        val parsed = TetherDetect.parseIpLink(out)
        assertTrue(parsed.single().up)
        assertFalse(parsed.single().carrier)
        assertNull(TetherDetect.pickTether(parsed))
    }

    @Test fun `ip -o link 에서 DOWN 인 테더는 제외`() {
        val out = """
            41: ncm0: <BROADCAST,MULTICAST> mtu 1500 qdisc noop state DOWN mode DEFAULT group default qlen 1000\    link/ether 12:34:56:78:9a:bc
        """.trimIndent()
        // 플래그에 UP 없음 → up=false → pickTether 제외.
        assertNull(TetherDetect.pickTether(TetherDetect.parseIpLink(out)))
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
