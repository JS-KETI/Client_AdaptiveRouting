package dev.jsketi.adaptiverouting.data.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RouteParsers] 순수 함수 유닛 테스트 (산출물 A §7.6, 지침 §4).
 *
 * 실제 안드로이드 `ip rule show`/`ip route show table 900` 출력 형태 샘플로 검증한다:
 * 정상·빈 테이블·낯선 항목.
 */
class RouteParsersTest {

    // 실제 안드로이드 `ip rule show` 출력(콜론 뒤 탭·다양한 pref·낯선 fwmark/uidrange 항목 포함).
    private val ruleShowSample = """
        0:      from all lookup local
        1010:   from all lookup 900
        10000:  from all fwmark 0xc0000/0xd0000 lookup legacy_system
        22000:  from all fwmark 0x0/0x20000 iif lo uidrange 0-99999 lookup netd_1
        32766:  from all lookup main
    """.trimIndent()

    @Test
    fun `ip rule show 정상 파싱 - pref·lookup 테이블 추출`() {
        val rules = RouteParsers.parseRules(ruleShowSample)
        assertEquals(5, rules.size)
        assertEquals(0, rules[0].pref)
        assertEquals("local", rules[0].lookupTable)
        assertEquals(1010, rules[1].pref)
        assertEquals("900", rules[1].lookupTable)
        assertEquals("legacy_system", rules[2].lookupTable)
        assertEquals("netd_1", rules[3].lookupTable)
        assertEquals("main", rules[4].lookupTable)
    }

    @Test
    fun `우리 규칙(pref 1010 lookup 900) 존재 판정`() {
        val rules = RouteParsers.parseRules(ruleShowSample)
        assertTrue(RouteParsers.hasFromAllRule(rules))
    }

    @Test
    fun `우리 규칙 소실 시 false (netd 덮어쓰기 시나리오)`() {
        // 1010 규칙이 빠진 상태.
        val without = """
            0:      from all lookup local
            32766:  from all lookup main
        """.trimIndent()
        assertFalse(RouteParsers.hasFromAllRule(RouteParsers.parseRules(without)))
    }

    @Test
    fun `빈 rule 출력 → 빈 목록`() {
        assertTrue(RouteParsers.parseRules("").isEmpty())
        assertTrue(RouteParsers.parseRules("   \n  \n").isEmpty())
    }

    @Test
    fun `낯선 항목(콜론 앞 비정수)은 스킵`() {
        val weird = """
            garbage line without colon
            xyz:  from all lookup main
            1010:   from all lookup 900
        """.trimIndent()
        val rules = RouteParsers.parseRules(weird)
        // "garbage..."(콜론 없음)·"xyz:"(비정수 pref) 스킵, 1010 만 남음.
        assertEquals(1, rules.size)
        assertEquals(1010, rules[0].pref)
    }

    // ── ip route show table 900 (WiFi vs 셀 P2P vs 빈 테이블) ──

    @Test
    fun `WiFi default 경로 파싱 - via 게이트웨이·dev`() {
        val route = RouteParsers.parseDefaultRoute("default via 192.168.0.1 dev wlan0")
        assertEquals("wlan0", route!!.iface)
        assertEquals("192.168.0.1", route.gateway)
    }

    @Test
    fun `셀 P2P default 경로 파싱 - 게이트웨이 없음(scope link)`() {
        val route = RouteParsers.parseDefaultRoute("default dev rmnet_data0 scope link")
        assertEquals("rmnet_data0", route!!.iface)
        assertNull("P2P 는 게이트웨이 null", route.gateway)
    }

    @Test
    fun `빈 테이블 → null default 경로`() {
        assertNull(RouteParsers.parseDefaultRoute(""))
        assertNull(RouteParsers.parseDefaultRoute("broadcast 192.168.0.0 dev wlan0"))  // default 아님
    }

    @Test
    fun `여러 항목 중 default 줄만 골라 파싱`() {
        val multi = """
            default via 10.0.0.1 dev rmnet_data0
            10.0.0.0/24 dev rmnet_data0 scope link
        """.trimIndent()
        val route = RouteParsers.parseDefaultRoute(multi)
        assertEquals("rmnet_data0", route!!.iface)
        assertEquals("10.0.0.1", route.gateway)
    }

    // ── ip route get (VERIFY §7.4-5a) ──

    @Test
    fun `route get 에서 dev 추출`() {
        val dev = RouteParsers.parseRouteGetDev("8.8.8.8 via 192.168.0.1 dev wlan0 src 192.168.0.42 uid 0")
        assertEquals("wlan0", dev)
    }

    @Test
    fun `route get 에 dev 없으면 null`() {
        assertNull(RouteParsers.parseRouteGetDev("8.8.8.8 unreachable"))
        assertNull(RouteParsers.parseRouteGetDev(""))
    }

    // ── conntrack 확장 탐색 파싱 (§7.7·F11) ──

    @Test
    fun `ls 출력에서 첫 유효 절대경로 추출`() {
        val ls = """
            /system/xbin/conntrack
            /data/adb/modules/conntrack-tools/system/bin/conntrack
        """.trimIndent()
        assertEquals("/system/xbin/conntrack", RouteParsers.firstExistingPath(ls))
    }

    @Test
    fun `ls 빈 출력이면 null (후보 없음)`() {
        assertNull(RouteParsers.firstExistingPath(""))
        assertNull(RouteParsers.firstExistingPath("   \n "))
    }

    @Test
    fun `ls 출력의 상대경로·주입 문자열은 건너뜀`() {
        // 절대경로(/시작)가 아니거나 주입 가드 위반(공백·메타문자) 줄은 스킵.
        val dirty = """
            conntrack: No such file or directory
            /system/bin/conntrack; rm -rf /
            /vendor/bin/conntrack
        """.trimIndent()
        assertEquals("/vendor/bin/conntrack", RouteParsers.firstExistingPath(dirty))
    }

    @Test
    fun `busybox applet 존재 판정 - not found 신호로 부재 인식`() {
        assertTrue(RouteParsers.busyboxAppletPresent("BusyBox v1.36 usage: conntrack ...", 0))
        assertFalse(RouteParsers.busyboxAppletPresent("conntrack: applet not found", 127))
        assertFalse(RouteParsers.busyboxAppletPresent("/system/bin/sh: busybox: not found", 127))
    }
}
