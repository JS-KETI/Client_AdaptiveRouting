package dev.jsketi.adaptiverouting.data.root

import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.ProbeResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4 테더 스캐폴드 설치/제거/재적용/teardown·VERIFY(b) 검증 (산출물 A §7.3·§7.4-5b·§8).
 */
class RootRouteSwitcherTetherTest {

    private val bins = BinaryCheck(
        ip = true, iptables = true, sysctl = true,
        conntrackInvocation = "conntrack", ssInvocation = "ss",
    )

    private fun linkInfo(path: NetworkPath): LinkInfo? = when (path) {
        NetworkPath.WIFI -> LinkInfo("wlan0", "192.168.0.1")
        NetworkPath.CELLULAR -> LinkInfo("rmnet1", null)
    }

    /** 성공 프로브(타임아웃 아님). */
    private val okProbe: suspend (NetworkPath) -> ProbeResult =
        { p -> ProbeResult(ts = 0, path = p, seq = 0, rttMs = 10.0, timeout = false) }

    @Test fun `테더 등장 시 NAT·pref1000·DNAT·MSS·v6 스캐폴드 설치`() = runBlocking {
        var tether: String? = "eth0"
        val events = mutableListOf<SwitchEvent>()
        val shell = FakeRootShell()
        val sw = RootRouteSwitcher(
            shell = shell, linkInfoFor = ::linkInfo, handlePresent = { true },
            probeOnce = okProbe, binaries = { bins }, tetherIfaceFor = { tether },
            onEvent = { events += it },
        )

        sw.reconcile()

        val ex = shell.executed
        assertTrue("pref1000 규칙", ex.contains("ip rule add pref 1000 iif eth0 lookup 900"))
        assertTrue("NAT 링크", ex.contains("iptables -t nat -I POSTROUTING 1 -j ADAPT_NAT"))
        assertTrue("WiFi MASQUERADE", ex.contains("iptables -t nat -A ADAPT_NAT -o wlan0 -j MASQUERADE"))
        assertTrue("셀 MASQUERADE", ex.contains("iptables -t nat -A ADAPT_NAT -o rmnet1 -j MASQUERADE"))
        assertTrue("테더→WiFi forward", ex.contains("iptables -A ADAPT_FWD -i eth0 -o wlan0 -j ACCEPT"))
        assertTrue("DNS DNAT udp", ex.any { it.contains("PREROUTING -i eth0 -p udp --dport 53") })
        assertTrue("MSS 클램프", ex.any { it.contains("--clamp-mss-to-pmtu") })
        assertTrue("v6 차단", ex.contains("ip6tables -A FORWARD -i eth0 -j DROP"))
        assertTrue("TetherScaffold(installed) 이벤트",
            events.any { it is SwitchEvent.TetherScaffold && it.installed && it.iface == "eth0" })
    }

    @Test fun `테더 분리 시 스캐폴드 제거`() = runBlocking {
        var tether: String? = "eth0"
        // pref1000·NAT 링크 존재하도록 응답(유지 중 no-op 되게).
        val shell = FakeRootShell(responder = { cmd ->
            when {
                cmd == "ip rule show" -> ShellResult("1000:\tfrom all iif eth0 lookup 900\n", 0)
                cmd == "iptables -t nat -S" -> ShellResult("-A POSTROUTING -j ADAPT_NAT\n", 0)
                else -> ShellResult("", 0)
            }
        })
        val events = mutableListOf<SwitchEvent>()
        val sw = RootRouteSwitcher(
            shell = shell, linkInfoFor = ::linkInfo, handlePresent = { true },
            probeOnce = okProbe, binaries = { bins }, tetherIfaceFor = { tether },
            onEvent = { events += it },
        )

        sw.reconcile()          // 설치
        shell.executed.clear(); events.clear()
        tether = null           // PC 분리
        sw.reconcile()          // 제거

        val ex = shell.executed
        assertTrue("pref1000 삭제", ex.contains("ip rule del pref 1000"))
        assertTrue("NAT 링크 해제", ex.contains("iptables -t nat -D POSTROUTING -j ADAPT_NAT"))
        assertTrue("NAT 체인 삭제", ex.contains("iptables -t nat -X ADAPT_NAT"))
        assertTrue("v6 차단 해제", ex.contains("ip6tables -D FORWARD -i eth0 -j DROP"))
        assertTrue("TetherScaffold(제거) 이벤트",
            events.any { it is SwitchEvent.TetherScaffold && !it.installed })
    }

    @Test fun `유지 중 규칙 소실 시 재설치`() = runBlocking {
        var natLinked = true
        val shell = FakeRootShell(responder = { cmd ->
            when {
                cmd == "ip rule show" -> ShellResult("1000:\tfrom all iif eth0 lookup 900\n", 0)
                cmd == "iptables -t nat -S" ->
                    ShellResult(if (natLinked) "-A POSTROUTING -j ADAPT_NAT\n" else "", 0)
                else -> ShellResult("", 0)
            }
        })
        val sw = RootRouteSwitcher(
            shell = shell, linkInfoFor = ::linkInfo, handlePresent = { true },
            probeOnce = okProbe, binaries = { bins }, tetherIfaceFor = { "eth0" },
        )
        sw.reconcile()                       // 설치
        shell.executed.clear()
        sw.reconcile()                       // 유지 중 + 규칙 정상 → 재설치 없음
        assertFalse("정상 유지면 재설치 안 함", shell.executed.contains("iptables -t nat -I POSTROUTING 1 -j ADAPT_NAT"))

        natLinked = false                    // netd 등이 NAT 링크를 지움
        shell.executed.clear()
        sw.reconcile()                       // 소실 감지 → 멱등 재설치
        assertTrue("소실 시 재설치", shell.executed.contains("iptables -t nat -I POSTROUTING 1 -j ADAPT_NAT"))
    }

    @Test fun `teardown 이 테더 스캐폴드까지 원복`() = runBlocking {
        val shell = FakeRootShell()
        val sw = RootRouteSwitcher(
            shell = shell, linkInfoFor = ::linkInfo, handlePresent = { true },
            probeOnce = okProbe, binaries = { bins }, tetherIfaceFor = { "eth0" },
        )
        sw.reconcile()          // 스캐폴드 설치
        shell.executed.clear()
        sw.teardown()

        val ex = shell.executed
        assertTrue("teardown pref1000 삭제", ex.contains("ip rule del pref 1000"))
        assertTrue("teardown NAT 체인 삭제", ex.contains("iptables -t nat -X ADAPT_NAT"))
        assertTrue("teardown table900 flush", ex.contains("ip route flush table 900"))
    }

    @Test fun `VERIFY(b) 실패 시 롤백`() = runBlocking {
        // apply 시 VERIFY(a) 는 통과, VERIFY(b)(PC forward)는 다른 dev → 실패해야 함.
        val shell = FakeRootShell(responder = { cmd ->
            when {
                cmd.startsWith("ip route get 8.8.8.8 from") -> ShellResult("8.8.8.8 dev wlan0 \n", 0) // PC 는 wlan0(불일치)
                cmd.startsWith("ip route get 8.8.8.8") -> ShellResult("8.8.8.8 dev rmnet1 \n", 0)     // 폰 자체 정상
                cmd == "ip route show table 900" -> ShellResult("", 0)
                else -> ShellResult("", 0)
            }
        })
        val sw = RootRouteSwitcher(
            shell = shell, linkInfoFor = ::linkInfo, handlePresent = { true },
            probeOnce = okProbe, binaries = { bins },
            tetherIfaceFor = { "eth0" }, pcIpFor = { "192.168.42.129" },
        )
        sw.reconcile()   // 스캐폴드 설치(scaffoldIface=eth0 → VERIFY(b) 활성)
        val result = sw.apply(NetworkPath.CELLULAR, "test")
        assertEquals("PC forward dev 불일치 → VERIFY_FAIL", SwitchResult.VERIFY_FAIL, result)
    }

    @Test fun `VERIFY(b) PC forward 일치면 성공`() = runBlocking {
        val shell = FakeRootShell(responder = { cmd ->
            when {
                cmd.startsWith("ip route get 8.8.8.8 from") -> ShellResult("8.8.8.8 dev rmnet1 \n", 0) // PC 도 rmnet1(일치)
                cmd.startsWith("ip route get 8.8.8.8") -> ShellResult("8.8.8.8 dev rmnet1 \n", 0)
                else -> ShellResult("", 0)
            }
        })
        val sw = RootRouteSwitcher(
            shell = shell, linkInfoFor = ::linkInfo, handlePresent = { true },
            probeOnce = okProbe, binaries = { bins },
            tetherIfaceFor = { "eth0" }, pcIpFor = { "192.168.42.129" },
        )
        sw.reconcile()
        assertEquals(SwitchResult.SUCCESS, sw.apply(NetworkPath.CELLULAR, "test"))
    }
}
