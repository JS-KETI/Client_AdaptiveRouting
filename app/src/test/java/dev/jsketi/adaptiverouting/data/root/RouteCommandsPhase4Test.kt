package dev.jsketi.adaptiverouting.data.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4(테더링) 명령 생성·주입 가드 검증 (산출물 A §7.3·§13). 전부 순수 함수.
 */
class RouteCommandsPhase4Test {

    @Test fun `pref 1000 iif tether 규칙`() {
        assertEquals("ip rule add pref 1000 iif eth0 lookup 900", RouteCommands.ruleAddIifTether("eth0"))
        assertEquals("ip rule del pref 1000", RouteCommands.ruleDelIifTether())
    }

    @Test fun `NAT 체인 생성·링크·MASQUERADE`() {
        assertEquals("iptables -t nat -N ADAPT_NAT", RouteCommands.natChainNew())
        assertEquals("iptables -t nat -I POSTROUTING 1 -j ADAPT_NAT", RouteCommands.natChainLink())
        assertEquals("iptables -t nat -D POSTROUTING -j ADAPT_NAT", RouteCommands.natChainUnlink())
        assertEquals("iptables -t nat -A ADAPT_NAT -o wlan0 -j MASQUERADE", RouteCommands.natMasquerade("wlan0"))
        assertEquals("iptables -t nat -A ADAPT_NAT -o rmnet1 -j MASQUERADE", RouteCommands.natMasquerade("rmnet1"))
    }

    @Test fun `FWD 체인·허용`() {
        assertEquals("iptables -N ADAPT_FWD", RouteCommands.fwdChainNew())
        assertEquals("iptables -I FORWARD 1 -j ADAPT_FWD", RouteCommands.fwdChainLink())
        assertEquals("iptables -A ADAPT_FWD -i eth0 -o wlan0 -j ACCEPT", RouteCommands.fwdAcceptTetherToUpstream("eth0", "wlan0"))
        assertTrue(RouteCommands.fwdEstablished().contains("ESTABLISHED,RELATED"))
    }

    @Test fun `DNS DNAT udp tcp`() {
        assertEquals(
            "iptables -t nat -A PREROUTING -i eth0 -p udp --dport 53 -j DNAT --to-destination 8.8.8.8",
            RouteCommands.dnsDnat("eth0", "udp"),
        )
        assertEquals(
            "iptables -t nat -A PREROUTING -i eth0 -p tcp --dport 53 -j DNAT --to-destination 1.1.1.1",
            RouteCommands.dnsDnat("eth0", "tcp", "1.1.1.1"),
        )
        // del 은 -A 가 -D 로.
        assertTrue(RouteCommands.dnsDnatDel("eth0", "udp").startsWith("iptables -t nat -D PREROUTING"))
    }

    @Test fun `MSS 고정 클램프·IPv6 차단`() {
        // 고정 MSS(--set-mss)로 셀룰러 MTU 블랙홀 차단(clamp-to-pmtu 는 낙관 MTU 의존이라 부적합).
        // 실기기 실측(1300 통과/1400 실패)에 맞춰 기본 1240(IP 1280B).
        assertTrue(RouteCommands.mssClampAdd().contains("--set-mss 1240"))
        assertTrue(RouteCommands.mssClampAdd().contains("-A FORWARD"))
        assertTrue(RouteCommands.mssClampDel().contains("-D FORWARD"))
        assertTrue(RouteCommands.mssClampAdd(1400).contains("--set-mss 1400"))
        assertEquals("ip6tables -A FORWARD -i eth0 -j DROP", RouteCommands.ip6ForwardDrop("eth0"))
        assertEquals("ip6tables -D FORWARD -i eth0 -j DROP", RouteCommands.ip6ForwardDropDel("eth0"))
    }

    @Test fun `VERIFY(b)·neigh 명령`() {
        assertEquals(
            "ip route get 8.8.8.8 from 192.168.42.129 iif eth0",
            RouteCommands.routeGetFrom("192.168.42.129", "eth0"),
        )
        assertEquals("ip neigh show dev eth0", RouteCommands.neighShow("eth0"))
    }

    // ── 주입 가드(§13) — 악성 iface/IP/proto 거부(명령 생성조차 안 함) ──

    @Test fun `악성 테더 iface 거부`() {
        assertThrows(IllegalArgumentException::class.java) { RouteCommands.ruleAddIifTether("eth0; reboot") }
        assertThrows(IllegalArgumentException::class.java) { RouteCommands.natMasquerade("wlan0 -j ACCEPT") }
        assertThrows(IllegalArgumentException::class.java) { RouteCommands.ip6ForwardDrop("\$(id)") }
    }

    @Test fun `악성 DNS resolver·proto 거부`() {
        assertThrows(IllegalArgumentException::class.java) { RouteCommands.dnsDnat("eth0", "udp", "8.8.8.8; rm") }
        assertThrows(IllegalArgumentException::class.java) { RouteCommands.dnsDnat("eth0", "icmp") }
        assertThrows(IllegalArgumentException::class.java) { RouteCommands.routeGetFrom("not-an-ip", "eth0") }
    }
}
