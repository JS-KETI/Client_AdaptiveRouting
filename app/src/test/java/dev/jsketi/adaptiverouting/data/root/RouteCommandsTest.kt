package dev.jsketi.adaptiverouting.data.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RouteCommands] 순수 함수 유닛 테스트 (산출물 A §7.2·§7.4·§13, 지침 §4).
 *
 * 검증: WiFi/셀 각 명령 문자열 정확성(via 유무), 주입 가드(악성 iface·IP 거부).
 */
class RouteCommandsTest {

    // ── ROUTE (§7.4-3) — WiFi(게이트웨이 있음) vs 셀(P2P, via 없음) ──

    @Test
    fun `WiFi 경로는 via 게이트웨이 포함 route replace`() {
        val cmd = RouteCommands.routeReplaceDefault("wlan0", "192.168.0.1")
        assertEquals("ip route replace default via 192.168.0.1 dev wlan0 table 900", cmd)
    }

    @Test
    fun `셀 경로는 게이트웨이 null 이면 via 생략(P2P)`() {
        val cmd = RouteCommands.routeReplaceDefault("rmnet_data0", null)
        assertEquals("ip route replace default dev rmnet_data0 table 900", cmd)
    }

    @Test
    fun `기기 편차 iface명(ccmni0)도 화이트리스트 통과`() {
        val cmd = RouteCommands.routeReplaceDefault("ccmni0", null)
        assertEquals("ip route replace default dev ccmni0 table 900", cmd)
    }

    // ── 주입 가드 (§13) — 악성 iface·IP 거부(명령 생성 자체 실패) ──

    @Test
    fun `주입 가드 - 세미콜론 포함 iface 거부`() {
        assertThrows(IllegalArgumentException::class.java) {
            RouteCommands.routeReplaceDefault("wlan0; rm -rf /", null)
        }
    }

    @Test
    fun `주입 가드 - 공백·백틱·달러 포함 iface 거부`() {
        for (bad in listOf("wlan 0", "wlan0`id`", "wlan0\$(id)", "wlan0|nc", "wlan0&", "WLAN0")) {
            assertThrows("악성 iface '$bad' 는 거부돼야 함", IllegalArgumentException::class.java) {
                RouteCommands.routeReplaceDefault(bad, null)
            }
        }
    }

    @Test
    fun `주입 가드 - 잘못된 게이트웨이 IP 거부`() {
        for (bad in listOf("192.168.0.999", "192.168.0", "8.8.8.8; reboot", "not-an-ip", "1.2.3.4.5")) {
            assertThrows("악성 IP '$bad' 는 거부돼야 함", IllegalArgumentException::class.java) {
                RouteCommands.routeReplaceDefault("wlan0", bad)
            }
        }
    }

    @Test
    fun `주입 가드 - 유효 IPv4 판정`() {
        assertTrue(RouteCommands.Guard.isIpv4("0.0.0.0"))
        assertTrue(RouteCommands.Guard.isIpv4("255.255.255.255"))
        assertTrue(RouteCommands.Guard.isIpv4("192.168.0.1"))
        assertFalse(RouteCommands.Guard.isIpv4("256.0.0.1"))
        assertFalse(RouteCommands.Guard.isIpv4("1.2.3"))
        assertFalse(RouteCommands.Guard.isIpv4(""))
    }

    @Test
    fun `주입 가드 - iface명 길이 상한(IFNAMSIZ 15) 초과 거부`() {
        assertFalse(RouteCommands.Guard.isIface("a".repeat(16)))
        assertTrue(RouteCommands.Guard.isIface("a".repeat(15)))
    }

    // ── setup/teardown·verify·reconcile 명령 문자열 ──

    @Test
    fun `setup·teardown 규칙 명령 문자열`() {
        assertEquals("ip rule add pref 1010 from all lookup 900", RouteCommands.ruleAddFromAll())
        assertEquals("ip rule del pref 1010", RouteCommands.ruleDelFromAll())
        assertEquals("ip route flush table 900", RouteCommands.routeFlushTable())
        assertEquals("sysctl -w net.ipv4.ip_forward=1", RouteCommands.sysctlIpForward(true))
    }

    @Test
    fun `verify·reconcile·conntrack 명령 문자열`() {
        assertEquals("ip route get 8.8.8.8", RouteCommands.routeGet())
        assertEquals("ip rule show", RouteCommands.ruleShow())
        assertEquals("ip route show table 900", RouteCommands.routeShowTable())
        assertEquals("conntrack -F", RouteCommands.conntrackFlush())
    }

    @Test
    fun `command -v 바이너리 점검 문자열`() {
        assertEquals("command -v conntrack", RouteCommands.commandExists("conntrack"))
        assertEquals("command -v ss", RouteCommands.commandExists("ss"))
        assertEquals("command -v busybox", RouteCommands.commandExists("busybox"))
    }

    // ── conntrack 확장 탐색·ss fallback 명령 문자열 (§7.7·§7.4-4 B) ──

    @Test
    fun `conntrackFlush - 기본·절대경로·busybox 호출형`() {
        assertEquals("conntrack -F", RouteCommands.conntrackFlush())
        assertEquals("conntrack -F", RouteCommands.conntrackFlush("conntrack"))
        assertEquals("/data/adb/modules/conntrack/system/bin/conntrack -F",
            RouteCommands.conntrackFlush("/data/adb/modules/conntrack/system/bin/conntrack"))
        assertEquals("busybox conntrack -F", RouteCommands.conntrackFlush("busybox conntrack"))
    }

    @Test
    fun `ssKill - 기본 established·상태 상수화`() {
        assertEquals("ss -K state established", RouteCommands.ssKill())
        assertEquals("ss -K state established", RouteCommands.ssKill("ss", RouteCommands.SS_KILL_STATE))
        assertEquals("ss -K state connected", RouteCommands.ssKill("ss", "connected"))
    }

    @Test
    fun `sessionFlushCommand - conntrack 우선 ss 차선 둘다없으면 생략`() {
        // 1) conntrack 발견 → conntrack -F (ss 있어도 conntrack 우선).
        assertEquals("conntrack -F", RouteCommands.sessionFlushCommand("conntrack", "ss"))
        assertEquals("/vendor/bin/conntrack -F", RouteCommands.sessionFlushCommand("/vendor/bin/conntrack", null))
        // 2) conntrack 부재·ss 존재 → ss -K.
        assertEquals("ss -K state established", RouteCommands.sessionFlushCommand(null, "ss"))
        // 3) 둘 다 부재 → null(생략, F11).
        assertNull(RouteCommands.sessionFlushCommand(null, null))
    }

    @Test
    fun `주입 가드 - 악성 conntrack 호출형 거부(명령 미생성)`() {
        for (bad in listOf("conntrack; rm -rf /", "conntrack\$(id)", "/bin/conntrack|nc", "a b c", "conntrack&", "ct`id`")) {
            assertThrows("악성 호출형 '$bad' 거부", IllegalArgumentException::class.java) {
                RouteCommands.conntrackFlush(bad)
            }
        }
        assertFalse(RouteCommands.Guard.isBinaryInvocation("conntrack; reboot"))
        assertFalse(RouteCommands.Guard.isBinaryInvocation("a b c"))
        assertTrue(RouteCommands.Guard.isBinaryInvocation("conntrack"))
        assertTrue(RouteCommands.Guard.isBinaryInvocation("/system/xbin/conntrack"))
        assertTrue(RouteCommands.Guard.isBinaryInvocation("busybox conntrack"))
    }

    @Test
    fun `lsExisting - 후보 절대경로 + Magisk 글롭 ls 한 번`() {
        val cmd = RouteCommands.lsExisting(RouteCommands.CONNTRACK_PATHS, RouteCommands.CONNTRACK_MODULE_GLOB)
        assertEquals(
            "ls -d /system/bin/conntrack /system/xbin/conntrack /vendor/bin/conntrack " +
                "/data/adb/modules/*/system/bin/conntrack 2>/dev/null",
            cmd,
        )
    }

    @Test
    fun `busyboxApplet - help 로 존재만 확인`() {
        assertEquals("busybox conntrack --help", RouteCommands.busyboxApplet("conntrack"))
    }
}
