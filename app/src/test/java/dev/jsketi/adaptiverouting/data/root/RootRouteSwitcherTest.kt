package dev.jsketi.adaptiverouting.data.root

import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.ProbeResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RootRouteSwitcher] 전환 시퀀스·reconcile 유닛 테스트 (산출물 A §7.4·§7.6, 지침 §4).
 *
 * 페이크 [FakeRootShell] 로 명령 응답을 스크립팅하고, 실행 명령 순서([FakeRootShell.executed])로 §7.4 시퀀스와
 * 롤백 순서를 검증한다. suspend 함수는 [runBlocking] 으로 구동한다(외부 테스트 라이브러리 미추가 — 지침 제약).
 *
 * 시나리오: 성공 경로 / VERIFY 실패→롤백 순서 / PREFLIGHT 실패 / conntrack 부재 모드 /
 *          reconcile 규칙소실 재적용·정상 no-op·storm.
 */
class RootRouteSwitcherTest {

    // conntrack 발견(시스템 PATH) — CONNTRACK 단계는 conntrack -F.
    private val allBinaries = BinaryCheck(ip = true, iptables = true, sysctl = true, conntrackInvocation = "conntrack")
    // conntrack·ss 모두 부재 — 정리 생략(F11).
    private val noConntrack = BinaryCheck(ip = true, iptables = true, sysctl = true)
    // conntrack 부재·ss 존재 — 정리는 ss -K(폰 자체 소켓 fallback, §7.4-4 B).
    private val ssOnly = BinaryCheck(ip = true, iptables = true, sysctl = true, ssInvocation = "ss")

    private fun ok(rtt: Double = 30.0) =
        ProbeResult(ts = 0L, path = NetworkPath.WIFI, seq = 0, rttMs = rtt, timeout = false)

    private fun timeout() =
        ProbeResult(ts = 0L, path = NetworkPath.WIFI, seq = 0, rttMs = null, timeout = true)

    /** 기본: WiFi 링크(wlan0, gw 192.168.0.1) 존재·핸들 존재·프로브 성공. */
    private fun switcher(
        shell: FakeRootShell,
        binaries: BinaryCheck = allBinaries,
        link: LinkInfo? = LinkInfo("wlan0", "192.168.0.1"),
        handle: Boolean = true,
        probe: suspend (NetworkPath) -> ProbeResult = { ok() },
        events: MutableList<SwitchEvent> = mutableListOf(),
        nowMs: () -> Long = { 0L },
    ) = RootRouteSwitcher(
        shell = shell,
        linkInfoFor = { link },
        handlePresent = { handle },
        probeOnce = probe,
        binaries = { binaries },
        nowMs = nowMs,
        onEvent = { events += it },
    )

    // ────────────────────────── 성공 경로 (§7.4-6a) ──────────────────────────

    @Test
    fun `apply 성공 - PREFLIGHT→SNAPSHOT→ROUTE→CONNTRACK→VERIFY 순서·SUCCESS`() = runBlocking {
        // route get 은 대상 iface(wlan0) 반환 → VERIFY(a) 통과. 나머지 RC=0.
        val shell = FakeRootShell { cmd ->
            when {
                cmd.startsWith("ip route get") -> ShellResult("8.8.8.8 via 192.168.0.1 dev wlan0 src x", 0)
                cmd.startsWith("ip route show table") -> ShellResult("default via 10.0.0.1 dev rmnet_data0", 0)
                else -> ShellResult("", 0)
            }
        }
        val events = mutableListOf<SwitchEvent>()
        val sw = switcher(shell, events = events)

        val result = sw.apply(NetworkPath.WIFI, "테스트 전환")
        assertEquals(SwitchResult.SUCCESS, result)
        assertEquals(NetworkPath.WIFI, sw.applied.value)

        // §7.4 시퀀스 명령 순서 대조: SNAPSHOT(route show) → ROUTE(replace) → CONNTRACK(-F) → VERIFY(route get).
        val exec = shell.executed
        val idxSnapshot = exec.indexOfFirst { it.startsWith("ip route show table") }
        val idxRoute = exec.indexOfFirst { it.startsWith("ip route replace default via 192.168.0.1 dev wlan0") }
        val idxConntrack = exec.indexOfFirst { it == "conntrack -F" }
        val idxVerify = exec.indexOfFirst { it.startsWith("ip route get") }
        assertTrue("SNAPSHOT 존재", idxSnapshot >= 0)
        assertTrue("ROUTE 존재", idxRoute >= 0)
        assertTrue("SNAPSHOT→ROUTE 순서", idxSnapshot < idxRoute)
        assertTrue("ROUTE→CONNTRACK 순서", idxRoute < idxConntrack)
        assertTrue("CONNTRACK→VERIFY 순서", idxConntrack < idxVerify)

        // 이벤트: Verified 방출.
        assertTrue(events.any { it is SwitchEvent.Verified })
    }

    // ────────────────────────── VERIFY 실패 → 롤백 (§7.4-6b·F2) ──────────────────────────

    @Test
    fun `VERIFY 실패 시 SNAPSHOT 복원·conntrack 재flush·VERIFY_FAIL`() = runBlocking {
        // route get 이 엉뚱한 dev(rmnet_data0) 반환 → VERIFY(a) 불일치 → 롤백.
        val shell = FakeRootShell { cmd ->
            when {
                cmd.startsWith("ip route get") -> ShellResult("8.8.8.8 dev rmnet_data0", 0)
                cmd.startsWith("ip route show table") -> ShellResult("default via 10.0.0.1 dev rmnet_data0", 0)
                else -> ShellResult("", 0)
            }
        }
        val events = mutableListOf<SwitchEvent>()
        val sw = switcher(shell, events = events)

        val result = sw.apply(NetworkPath.WIFI, "전환")
        assertEquals(SwitchResult.VERIFY_FAIL, result)
        assertNull("실패 → applied 미갱신", sw.applied.value)

        // 롤백: SNAPSHOT(rmnet_data0)으로 route replace 복원 명령이 ROUTE 이후 실행됐는지.
        val exec = shell.executed
        val idxRoute = exec.indexOfFirst { it.contains("dev wlan0") }
        val idxRollback = exec.indexOfLast { it.startsWith("ip route replace default via 10.0.0.1 dev rmnet_data0") }
        assertTrue("롤백 복원 명령 존재", idxRollback >= 0)
        assertTrue("롤백은 ROUTE 이후", idxRoute < idxRollback)
        // 롤백 시 conntrack -F 재실행(§7.4-6b).
        assertTrue("롤백 conntrack -F ≥2회", exec.count { it == "conntrack -F" } >= 2)
        assertTrue(events.any { it is SwitchEvent.RolledBack })
    }

    // ────────────────────────── PREFLIGHT 실패 (§7.4-1·F2) ──────────────────────────

    @Test
    fun `PREFLIGHT - 핸들 없음이면 PRE_FAIL·전환 미시도`() = runBlocking {
        val shell = FakeRootShell()
        val sw = switcher(shell, handle = false)
        val result = sw.apply(NetworkPath.WIFI, "전환")
        assertEquals(SwitchResult.PRE_FAIL, result)
        // ROUTE 명령이 실행되지 않았는지(전환 미시도).
        assertFalse(shell.executed.any { it.startsWith("ip route replace") })
    }

    @Test
    fun `PREFLIGHT - 프로브 무응답이면 PRE_FAIL`() = runBlocking {
        val shell = FakeRootShell()
        val sw = switcher(shell, probe = { timeout() })
        val result = sw.apply(NetworkPath.WIFI, "전환")
        assertEquals(SwitchResult.PRE_FAIL, result)
        assertFalse(shell.executed.any { it.startsWith("ip route replace") })
    }

    // ────────────────────────── 주입 가드 (§13) ──────────────────────────

    @Test
    fun `주입 가드 - 악성 iface 링크면 GUARD_FAIL·명령 미실행`() = runBlocking {
        val shell = FakeRootShell()
        val sw = switcher(shell, link = LinkInfo("wlan0; reboot", null))
        val result = sw.apply(NetworkPath.WIFI, "전환")
        assertEquals(SwitchResult.GUARD_FAIL, result)
        assertTrue("명령 하나도 실행 안 됨", shell.executed.isEmpty())
    }

    // ────────────────────────── conntrack 부재 모드 (§7.7·F11) ──────────────────────────

    @Test
    fun `conntrack 부재면 flush 생략(F11) - conntrack -F 미실행`() = runBlocking {
        val shell = FakeRootShell { cmd ->
            when {
                cmd.startsWith("ip route get") -> ShellResult("8.8.8.8 dev wlan0", 0)
                else -> ShellResult("", 0)
            }
        }
        val sw = switcher(shell, binaries = noConntrack)
        val result = sw.apply(NetworkPath.WIFI, "전환")
        assertEquals(SwitchResult.SUCCESS, result)
        assertFalse("conntrack 부재 → -F 생략", shell.executed.any { it == "conntrack -F" })
        assertFalse("ss도 부재 → ss -K 생략", shell.executed.any { it.startsWith("ss -K") })
    }

    // ────────────────────────── ss -K fallback (§7.4-4 B) ──────────────────────────

    @Test
    fun `conntrack 부재·ss 존재면 CONNTRACK 단계가 ss -K fallback·순서 유지`() = runBlocking {
        val shell = FakeRootShell { cmd ->
            when {
                cmd.startsWith("ip route get") -> ShellResult("8.8.8.8 dev wlan0", 0)
                cmd.startsWith("ip route show table") -> ShellResult("default via 10.0.0.1 dev rmnet_data0", 0)
                else -> ShellResult("", 0)
            }
        }
        val sw = switcher(shell, binaries = ssOnly)
        assertEquals(SwitchResult.SUCCESS, sw.apply(NetworkPath.WIFI, "전환"))

        val exec = shell.executed
        assertFalse("conntrack -F 미실행", exec.any { it == "conntrack -F" })
        val idxRoute = exec.indexOfFirst { it.startsWith("ip route replace default via") }
        val idxSs = exec.indexOfFirst { it == "ss -K state established" }
        val idxVerify = exec.indexOfFirst { it.startsWith("ip route get") }
        assertTrue("ss -K 실행됨", idxSs >= 0)
        assertTrue("ROUTE→ss-K 순서(make-before-break)", idxRoute in 0 until idxSs)
        assertTrue("ss-K→VERIFY 순서", idxSs < idxVerify)
    }

    // ────────────────────────── 전환 갭 로깅 (§7.4 gapMs) ──────────────────────────

    @Test
    fun `Verified 이벤트에 전환 갭 gapMs 집계 - ROUTE 시작~VERIFY 성공`() = runBlocking {
        val shell = FakeRootShell { cmd ->
            when {
                cmd.startsWith("ip route get") -> ShellResult("8.8.8.8 dev wlan0", 0)
                cmd.startsWith("ip route show table") -> ShellResult("default via 10.0.0.1 dev rmnet_data0", 0)
                else -> ShellResult("", 0)
            }
        }
        // nowMs 는 apply 성공 경로에서 (ROUTE 시작, VERIFY 성공) 순으로 호출된다. 100→380 → gap 280.
        val times = longArrayOf(100L, 380L)
        var call = 0
        val events = mutableListOf<SwitchEvent>()
        val sw = switcher(shell, events = events, nowMs = { times[(call++).coerceAtMost(times.size - 1)] })

        assertEquals(SwitchResult.SUCCESS, sw.apply(NetworkPath.WIFI, "전환"))
        val verified = events.filterIsInstance<SwitchEvent.Verified>().single()
        assertEquals("gapMs = VERIFY성공(380) − ROUTE시작(100)", 280L, verified.gapMs)
    }

    // ────────────────────────── ROUTE 명령 실패 (§7.4-3·F1) ──────────────────────────

    @Test
    fun `ROUTE 명령 RC≠0 이면 APPLY_FAIL·롤백`() = runBlocking {
        val shell = FakeRootShell { cmd ->
            when {
                cmd.startsWith("ip route replace default via") -> ShellResult("RTNETLINK error", 2)  // ROUTE 실패
                cmd.startsWith("ip route show table") -> ShellResult("default via 10.0.0.1 dev rmnet_data0", 0)
                else -> ShellResult("", 0)
            }
        }
        val sw = switcher(shell)
        val result = sw.apply(NetworkPath.WIFI, "전환")
        assertEquals(SwitchResult.APPLY_FAIL, result)
        // 롤백 복원 시도.
        assertTrue(shell.executed.any { it.startsWith("ip route replace default via 10.0.0.1 dev rmnet_data0") })
    }

    // ────────────────────────── root 없음 (§7.7·F6) ──────────────────────────

    @Test
    fun `root 없으면 NO_ROOT`() = runBlocking {
        val shell = FakeRootShell(initialAvailable = false)
        val sw = switcher(shell)
        assertEquals(SwitchResult.NO_ROOT, sw.apply(NetworkPath.WIFI, "전환"))
    }

    // ────────────────────────── reconcile (§7.6) ──────────────────────────

    /** 성공 전환으로 desired 를 채운 뒤 reconcile 테스트로 진입시키는 헬퍼. */
    private fun appliedSwitcher(
        ruleShowResp: () -> String,
        routeShowResp: () -> String,
        events: MutableList<SwitchEvent> = mutableListOf(),
        nowMs: () -> Long = { 0L },
    ): Pair<RootRouteSwitcher, FakeRootShell> {
        val shell = FakeRootShell { cmd ->
            when {
                cmd == "ip rule show" -> ShellResult(ruleShowResp(), 0)
                cmd.startsWith("ip route show table") -> ShellResult(routeShowResp(), 0)
                cmd.startsWith("ip route get") -> ShellResult("8.8.8.8 via 192.168.0.1 dev wlan0", 0)
                else -> ShellResult("", 0)
            }
        }
        val sw = switcher(shell, events = events, nowMs = nowMs)
        // 초기 전환으로 desired = {WIFI, wlan0, 192.168.0.1}.
        runBlocking { sw.apply(NetworkPath.WIFI, "초기") }
        shell.executed.clear()
        return sw to shell
    }

    @Test
    fun `reconcile - 규칙 소실 시 재적용(diff)`() = runBlocking {
        // rule show 에 1010 규칙 없음 → 재추가. route 는 desired 와 일치 → 재적용 없음.
        val (sw, shell) = appliedSwitcher(
            ruleShowResp = { "0:  from all lookup local\n32766:  from all lookup main" },
            routeShowResp = { "default via 192.168.0.1 dev wlan0" },
        )
        val r = sw.reconcile()
        assertEquals(1, r.reapplied)
        assertTrue("규칙 재추가 명령", shell.executed.any { it == "ip rule add pref 1010 from all lookup 900" })
        assertEquals(1, sw.reapplyCount.value)
    }

    @Test
    fun `reconcile - 정상 상태면 no-op`() = runBlocking {
        val (sw, shell) = appliedSwitcher(
            ruleShowResp = { "1010:  from all lookup 900" },
            routeShowResp = { "default via 192.168.0.1 dev wlan0" },
        )
        val r = sw.reconcile()
        assertEquals(0, r.reapplied)
        assertFalse("no-op 시 재적용 명령 없음", shell.executed.any { it.startsWith("ip rule add") || it.startsWith("ip route replace") })
    }

    @Test
    fun `reconcile - table900 default 경로 소실 시 재적용`() = runBlocking {
        val (sw, shell) = appliedSwitcher(
            ruleShowResp = { "1010:  from all lookup 900" },
            routeShowResp = { "" },  // table 900 비어버림(IF down/up 후)
        )
        val r = sw.reconcile()
        assertEquals(1, r.reapplied)
        assertTrue("default 경로 재적용", shell.executed.any { it == "ip route replace default via 192.168.0.1 dev wlan0 table 900" })
    }

    @Test
    fun `reconcile - 분당 10회 초과 재적용이면 storm`() = runBlocking {
        var clock = 0L
        // 규칙이 계속 소실된 상태로 매번 재적용되도록.
        val (sw, _) = appliedSwitcher(
            ruleShowResp = { "0:  from all lookup local" },   // 항상 1010 없음 → 매번 재적용
            routeShowResp = { "default via 192.168.0.1 dev wlan0" },
            nowMs = { clock },
        )
        var last = sw.reconcile()
        // 11회째부터 storm(60s 창 내 >10). clock 은 60s 미만으로 촘촘히 진행.
        repeat(11) {
            clock += 1000L
            last = sw.reconcile()
        }
        assertTrue("11회 이상 재적용 → storm", last.storm)
    }

    @Test
    fun `reconcile - LinkProperties 게이트웨이 변화 흡수 후 재적용`() = runBlocking {
        // 초기 desired = wlan0/192.168.0.1. 이후 링크 게이트웨이가 바뀌면 desired 갱신 후 재적용.
        var curLink = LinkInfo("wlan0", "192.168.0.1")
        val shell = FakeRootShell { cmd ->
            when {
                cmd == "ip rule show" -> ShellResult("1010:  from all lookup 900", 0)
                cmd.startsWith("ip route show table") -> ShellResult("default via 192.168.0.1 dev wlan0", 0)
                cmd.startsWith("ip route get") -> ShellResult("8.8.8.8 via 192.168.0.1 dev wlan0", 0)
                else -> ShellResult("", 0)
            }
        }
        val sw = RootRouteSwitcher(
            shell = shell,
            linkInfoFor = { curLink },
            handlePresent = { true },
            probeOnce = { ok() },
            binaries = { allBinaries },
            nowMs = { 0L },
        )
        runBlocking { sw.apply(NetworkPath.WIFI, "초기") }
        shell.executed.clear()

        // 게이트웨이 변경.
        curLink = LinkInfo("wlan0", "192.168.1.254")
        val r = sw.reconcile()
        assertTrue("게이트웨이 변화 → 재적용", r.reapplied >= 1)
        assertTrue("새 게이트웨이로 route replace", shell.executed.any { it.contains("via 192.168.1.254") })
    }
}
