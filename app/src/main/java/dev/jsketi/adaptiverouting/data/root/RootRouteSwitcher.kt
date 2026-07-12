package dev.jsketi.adaptiverouting.data.root

import android.util.Log
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.ProbeResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 전략 S1 라우팅 전환기 실구현 (산출물 A §7.1·7.2·7.4·7.6 ★핵심).
 *
 * [RootShell] 로 ip rule/route 명령을 실행해 폰 기본 라우팅을 대상 인터페이스로 바꾼다. 명령 문자열은
 * 전부 [RouteCommands](순수·검증됨)에서 생성하고, 링크 정보는 [linkInfoFor](LinkProperties→[LinkInfo])로
 * 동적 취득한다(§7.2 하드코딩 금지). 프로브는 [probeOnce](PathProber.probeOnce)로 검증한다.
 *
 * ## 이벤트 콜백
 * 전환·롤백·재적용·주입가드·storm 을 [onEvent] 로 방출한다(§10 events 스키마 대응 — Room 영속화는 후속).
 * 페이크 주입으로 테스트가 시퀀스·순서를 관찰한다.
 *
 * ## 스레드 (지침 §3)
 * 모든 메서드는 suspend 이고 호출부(서비스 배선)가 Dispatchers.IO 에서 실행한다. RootShell.exec 자체도
 * 내부에서 IO 로 confine 하므로 FSM confined 스레드는 절대 점유되지 않는다.
 *
 * @param shell        root 셸(영속 su 세션).
 * @param linkInfoFor  경로별 [LinkInfo] 공급(WarmKeeper.linkPropsFor → LinkInfo.from). null=핸들/링크 없음.
 * @param handlePresent 경로별 핸들 존재(WarmKeeper.networkFor != null) — PREFLIGHT 게이트(§7.4-1).
 * @param probeOnce    바인딩 왕복 프로브(§7.4-1 PREFLIGHT — 대상 경로를 핸들 바인딩으로 측정). PathProber.probeOnce.
 * @param probeUnbound 비바인딩 왕복 프로브(§7.4-5c VERIFY(c) — 현 커널 라우팅 실측). PathProber.probeUnbound.
 * @param binaries     시작 바이너리 점검·탐색 결과 공급(§7.7·F11). CONNTRACK 단계는 conntrack -F > ss -K >
 *                     생략 순으로 자동 선택(BinaryCheck.sessionFlushCommand). 공급자로 받아 점검이 비동기로
 *                     늦게 끝나도(메인스레드 ANR 회피) 실행 시점에 최신값을 읽는다.
 * @param tetherIfaceFor 현재 테더(PC) 인터페이스명 공급(§8 — eth0/usb0/rndis0). null=PC 미연결.
 *                     Phase 4: 값이 있으면 reconcile 이 NAT/pref1000/DNAT/MSS/v6 스캐폴딩을 멱등 설치,
 *                     사라지면 제거한다. 기본 {null} → Phase 3 동작(테더 없음)과 동일(기존 테스트 무손상).
 * @param pcIpFor      VERIFY(b)용 PC 테더 IP 공급(best-effort, §7.4-5b). null 이면 (b) 검증 생략.
 * @param dnsResolver  테더 발 DNS DNAT 목적지(§7.3, 설정 가능). 기본 8.8.8.8.
 * @param nowMs        벽시계(테스트 주입).
 * @param onEvent      전환·재적용·가드·storm·테더 이벤트 방출(§10).
 */
class RootRouteSwitcher(
    private val shell: RootShell,
    private val linkInfoFor: (NetworkPath) -> LinkInfo?,
    private val handlePresent: (NetworkPath) -> Boolean,
    private val probeOnce: suspend (NetworkPath) -> ProbeResult,
    private val probeUnbound: suspend (NetworkPath) -> ProbeResult = probeOnce,
    private val binaries: () -> BinaryCheck,
    private val tetherIfaceFor: () -> String? = { null },
    private val pcIpFor: () -> String? = { null },
    private val dnsResolver: String = RouteCommands.DEFAULT_DNS_RESOLVER,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onEvent: (SwitchEvent) -> Unit = {},
) : RouteSwitcher {

    // Phase 4 테더 스캐폴드가 설치된 iface(null=미설치). reconcile 이 tetherIfaceFor()와 비교해 설치/제거.
    private var scaffoldIface: String? = null

    private val mutex = Mutex()   // §7.4 전환 시퀀스 재진입 금지(내부 mutex). reconcile 과도 상호배제.

    private val _applied = MutableStateFlow<NetworkPath?>(null)
    override val applied: StateFlow<NetworkPath?> = _applied.asStateFlow()

    private val _reapplyCount = MutableStateFlow(0)
    override val reapplyCount: StateFlow<Int> = _reapplyCount.asStateFlow()

    // 현재 원하는 상태(§7.6). apply 성공 시 갱신, reconcile 이 이걸로 diff.
    private var desired: DesiredState = DesiredState.EMPTY

    // reconcile storm 감지용 타임스탬프 링(§7.6 분당 >10회).
    private val reapplyTimes = ArrayDeque<Long>()

    // ────────────────────────── setup (§7.2, 멱등) ──────────────────────────

    /**
     * 규칙 설치(§7.2). pref 1010 from all lookup 900 규칙을 멱등 설치(기존 삭제 후 추가 — add 반복 방지)한다.
     * ip_forward=1 (§7.3 선설치, 폰 전환엔 불요하나 Phase 4 테더 forward 대비 멱등). table 900 은 비운다
     * → 전환 전까지 폴스루(stock 동작, fail-open §1). NAT 체인은 Phase 4(natInstall=false).
     */
    override suspend fun setup(): Boolean = mutex.withLock {
        if (!ensureRoot()) return false
        // 멱등: 기존 규칙 청소 후 1회만 추가(중복 add 방지, §7.2 주석).
        shell.exec(RouteCommands.ruleDelFromAll())          // 없으면 RC≠0 무해
        val add = shell.exec(RouteCommands.ruleAddFromAll())
        shell.exec(RouteCommands.sysctlIpForward(true))
        val ok = add.ok
        onEvent(SwitchEvent.Setup(ok))
        Log.i(TAG, "setup — ruleAdd rc=${add.exitCode} ok=$ok")
        ok
    }

    // ────────────────────────── teardown (§7.2 원복) ──────────────────────────

    /**
     * 원복(§7.2 teardown): pref 1010 규칙 삭제 + table 900 flush + (Phase 4) 테더 스캐폴드 제거
     * → 폴스루 stock 복귀(fail-open).
     */
    override suspend fun teardown(): Unit = mutex.withLock {
        if (shell.available.value) {
            scaffoldIface?.let { removeTetherScaffold(it) }   // Phase 4 NAT/pref1000/DNAT/MSS/v6 원복
            shell.exec(RouteCommands.routeFlushTable())
            shell.exec(RouteCommands.ruleDelFromAll())
        }
        scaffoldIface = null
        desired = DesiredState.EMPTY
        _applied.value = null
        onEvent(SwitchEvent.Teardown)
        Log.i(TAG, "teardown — 규칙 삭제·table900 flush·테더 스캐폴드 제거 (fail-open 복귀)")
    }

    // ────────────────────────── apply (§7.4 시퀀스) ──────────────────────────

    /**
     * 전환 시퀀스(§7.4 그대로, make-before-break). 내부 mutex 로 동시 실행 금지(§7.4).
     *
     * 1 PREFLIGHT → 2 SNAPSHOT → 3 ROUTE → 4 CONNTRACK → 5 VERIFY → 6a 성공/6b 롤백.
     */
    override suspend fun apply(target: NetworkPath, reason: String): SwitchResult = mutex.withLock {
        if (!ensureRoot()) {
            onEvent(SwitchEvent.Failed(target, SwitchResult.NO_ROOT, reason))
            return SwitchResult.NO_ROOT
        }

        // ── 링크 정보 취득 + 주입 가드(§7.2·§13) ── 명령 생성 전에 iface/gw 형식 검증.
        val link = linkInfoFor(target)
        if (link == null || !RouteCommands.Guard.isIface(link.iface) ||
            (link.gateway != null && !RouteCommands.Guard.isIpv4(link.gateway))
        ) {
            onEvent(SwitchEvent.GuardRejected(target, link?.iface, link?.gateway))
            Log.w(TAG, "주입 가드 거부(§13) target=$target link=$link — 명령 미실행")
            return SwitchResult.GUARD_FAIL
        }

        // ── 1 PREFLIGHT: 대상 핸들 존재 && 직근 프로브 성공(2s 내) 아니면 probeOnce 1회(§7.4-1) ──
        if (!handlePresent(target)) {
            onEvent(SwitchEvent.Failed(target, SwitchResult.PRE_FAIL, "핸들 없음"))
            return SwitchResult.PRE_FAIL
        }
        val pre = probeOnce(target)
        if (pre.timeout) {
            onEvent(SwitchEvent.Failed(target, SwitchResult.PRE_FAIL, "PREFLIGHT 프로브 무응답"))
            Log.w(TAG, "PREFLIGHT 실패 target=$target — 프로브 무응답")
            return SwitchResult.PRE_FAIL
        }

        // ── 2 SNAPSHOT: 현 table 900 내용 저장(롤백용, §7.4-2) ──
        val snapshot = shell.exec(RouteCommands.routeShowTable()).let { if (it.ok) it.stdout else "" }

        // ── 3 ROUTE: default 경로 교체(§7.4-3, LinkProperties route 형태 그대로) ──
        //   make-before-break 보장: `ip route replace` 는 **원자적 교체**(delete+add 아님 — 커널 RTM_NEWROUTE
        //   NLM_F_REPLACE)라 table 900 의 default 가 **한 순간도 비지 않는다**. 따라서 새 연결은 전환 중에도
        //   공백 없이 신경로로 이어진다(§7.4 전환 갭 최소화의 핵심 근거, gap≈0).
        //   전환 갭(gapMs) 계측 시작점 = ROUTE 시작(§7.4 다운타임 목표 <300ms 대조).
        val routeStartMs = nowMs()
        val routeCmd = RouteCommands.routeReplaceDefault(link.iface, link.gateway)
        val route = shell.exec(routeCmd)
        onEvent(SwitchEvent.Applied(target, link.iface, link.gateway, reason))
        if (!route.ok) {
            // §7.4 F1: 명령 자체 실패 → 롤백.
            rollback(snapshot, target)
            onEvent(SwitchEvent.Failed(target, SwitchResult.APPLY_FAIL, "ROUTE rc=${route.exitCode}"))
            Log.w(TAG, "ROUTE 실패 rc=${route.exitCode} → 롤백")
            return SwitchResult.APPLY_FAIL
        }

        // ── 4 CONNTRACK: 낡은 세션/NAT 매핑 정리(§7.4-4) ──
        //   순서 근거(§7.4·make-before-break): 정리는 **새 경로 선 적용(ROUTE 직후)·VERIFY 앞**이 맞다.
        //   route replace 가 atomic 이라 새 연결엔 갭이 없고(위 3단계), 이 단계는 구경로에 **고착된 기존
        //   연결·낡은 NAT 매핑**을 털어 신경로로 재수렴시킨다. VERIFY(c) 비바인딩 프로브가 이 정리 **후**
        //   상태를 실측해야 "정리 결과까지 반영된" 도달성이 검증된다(정리를 VERIFY 뒤로 미루면 성공 판정
        //   직후 세션이 다시 흔들려 부정확). → 설계 문서 순서(3 ROUTE→4 CONNTRACK→5 VERIFY) 유지가 타당.
        //   명령 선택: conntrack -F(발견 시, 폰+NAT) > ss -K(부재+ss, 폰 자체 소켓 한정 best-effort) > 생략(F11).
        //   rc 무시(best-effort — 실패해도 전환 성패엔 무영향, 커널 미지원 등은 로그만).
        binaries().sessionFlushCommand()?.let { shell.exec(it) }

        // ── 5 VERIFY: (a) ip route get dev==iface, (c) 비바인딩 프로브 OK(§7.4-5) ──
        //    (b) PC forward 경로·(d) STUN 은 Phase 4 범위(지침 ※) — 여기서는 (a)(c)만.
        val verified = verify(target, link.iface)
        if (verified) {
            // ── 6a 성공(§7.4-6a) ── 전환 갭 = VERIFY 성공 − ROUTE 시작(단계별 SHELL durationMs 를 한 값으로 집계).
            val gapMs = nowMs() - routeStartMs
            desired = DesiredState(
                targetPath = target, iface = link.iface, gateway = link.gateway,
                ipForward = true,
            )
            _applied.value = target
            onEvent(SwitchEvent.Verified(target, link.iface, reason, gapMs))
            Log.i(TAG, "SWITCH_VERIFIED target=$target dev=${link.iface} gapMs=$gapMs")
            return SwitchResult.SUCCESS
        }

        // ── 6b 실패: SNAPSHOT 복원 + conntrack -F + 재검증(§7.4-6b) ──
        rollback(snapshot, target)
        onEvent(SwitchEvent.Failed(target, SwitchResult.VERIFY_FAIL, "VERIFY 불일치/무응답"))
        Log.w(TAG, "VERIFY 실패 target=$target → 롤백(FSM 백오프 인계)")
        return SwitchResult.VERIFY_FAIL
    }

    /**
     * §7.4-5 VERIFY: (a) ip route get 8.8.8.8 의 dev==target iface, (c) 비바인딩 프로브 응답 OK,
     * (b) [Phase 4] PC(테더) forward 경로도 대상 iface 로 나가는지(테더+PC IP 알 때만, best-effort).
     */
    private suspend fun verify(target: NetworkPath, iface: String): Boolean {
        // (a) 폰 자체 경로 — 커널 라우팅 직접 확인.
        val routeGet = shell.exec(RouteCommands.routeGet())
        val dev = RouteParsers.parseRouteGetDev(routeGet.stdout)
        if (!routeGet.ok || dev != iface) {
            Log.w(TAG, "VERIFY(a) 실패 — route get dev=$dev != $iface")
            return false
        }
        // (b) PC forward 경로(§7.4-5b, Phase 4) — 테더 스캐폴드 활성 + PC IP 알 때만. 커널 시뮬레이션이라
        //     실제 PC 없이도 검증되며, 불일치면 PC 트래픽이 안 따라가는 것이므로 실패로 본다.
        val tether = scaffoldIface
        val pcIp = pcIpFor()?.takeIf { RouteCommands.Guard.isIpv4(it) }
        if (tether != null && pcIp != null) {
            val fwdGet = shell.exec(RouteCommands.routeGetFrom(pcIp, tether))
            val fwdDev = RouteParsers.parseRouteGetDev(fwdGet.stdout)
            if (!fwdGet.ok || fwdDev != iface) {
                Log.w(TAG, "VERIFY(b) 실패 — PC forward dev=$fwdDev != $iface (pcIp=$pcIp iif=$tether)")
                return false
            }
        }
        // (c) 비바인딩 프로브 — 현 커널 라우팅으로 실제 왕복 도달성 실측(§7.4-5c).
        val probe = probeUnbound(target)
        if (probe.timeout) {
            Log.w(TAG, "VERIFY(c) 실패 — 비바인딩 프로브 무응답")
            return false
        }
        return true
    }

    /** SNAPSHOT 복원 + conntrack -F(§7.4-6b·F2 롤백). 스냅샷이 비면 table 900 flush(폴스루 복귀). */
    private suspend fun rollback(snapshot: String, target: NetworkPath) {
        val prev = RouteParsers.parseDefaultRoute(snapshot)
        if (prev != null && RouteCommands.Guard.isIface(prev.iface) &&
            (prev.gateway == null || RouteCommands.Guard.isIpv4(prev.gateway))
        ) {
            shell.exec(RouteCommands.routeReplaceDefault(prev.iface, prev.gateway))
        } else {
            // 스냅샷 없음/불량 → table 900 비워 stock 폴스루로 복귀(fail-open, §1).
            shell.exec(RouteCommands.routeFlushTable())
        }
        // 복원 경로에서도 낡은 세션 정리(§7.4-6b) — apply 와 동일 우선순위(conntrack -F > ss -K > 생략).
        binaries().sessionFlushCommand()?.let { shell.exec(it) }
        onEvent(SwitchEvent.RolledBack(target))
    }

    // ────────────────────────── reconcile (§7.6 watchdog) ──────────────────────────

    /**
     * DesiredState 와 실제 커널 상태 diff → 차이만 재적용(§7.6). 1s tick + 핸들/LinkProperties 변화에서 호출.
     *
     * 1) LinkProperties 변화를 먼저 흡수(게이트웨이·iface 변경 → desired 갱신, §7.6 "DesiredState 자체 갱신").
     * 2) ip rule show → pref 1010 규칙 소실 시 재추가.
     * 3) ip route show table 900 → default 경로 iface/gw 불일치 시 재적용.
     * 4) 재적용이 있으면 reapplyCount++·storm(분당>10) 판정(§7.6).
     */
    override suspend fun reconcile(): ReconcileResult = mutex.withLock {
        if (!shell.available.value) return ReconcileResult(0, detail = "root 없음(F6)")

        var reapplied = 0
        val diffs = mutableListOf<String>()

        // A) 테더(PC) 스캐폴드 관리(§7.3·§8 — Phase 4). 전환 여부와 무관하게 PC 경로를 준비/원복한다.
        //    (전환 전엔 table 900 이 비어 pref 1000 도 폴스루 → PC 는 stock 테더링. 스캐폴드는 선설치라 무해.)
        reconcileTetherScaffold()?.let { reapplied++; diffs += it }

        // B) 전환 후 라우팅 reconcile(전환 전이면 route/pref1010 조정은 불필요 — 폴스루 유지).
        val want = desired
        if (want.targetPath != null) {
            // 1) LinkProperties 변화 흡수(§7.6). 대상 경로의 현 링크가 desired 와 다르면 desired 갱신 후 재적용 유도.
            val curLink = linkInfoFor(want.targetPath)
            if (curLink != null && RouteCommands.Guard.isIface(curLink.iface) &&
                (curLink.gateway == null || RouteCommands.Guard.isIpv4(curLink.gateway)) &&
                (curLink.iface != want.iface || curLink.gateway != want.gateway)
            ) {
                desired = desired.copy(iface = curLink.iface, gateway = curLink.gateway)
                diffs += "link변화 ${want.iface}/${want.gateway}→${curLink.iface}/${curLink.gateway}"
            }
            val effective = desired

            // 2) pref 1010 규칙 소실 검사(§7.6).
            val rules = RouteParsers.parseRules(shell.exec(RouteCommands.ruleShow()).stdout)
            if (!RouteParsers.hasFromAllRule(rules)) {
                shell.exec(RouteCommands.ruleAddFromAll())
                reapplied++; diffs += "pref${RouteCommands.PREF_FROM_ALL} 규칙 재추가"
            }

            // 3) table 900 default 경로 검사(§7.6).
            val actual = RouteParsers.parseDefaultRoute(shell.exec(RouteCommands.routeShowTable()).stdout)
            val ifaceOk = effective.iface != null && RouteCommands.Guard.isIface(effective.iface)
            if (ifaceOk && (actual == null || actual.iface != effective.iface || actual.gateway != effective.gateway)) {
                shell.exec(RouteCommands.routeReplaceDefault(effective.iface!!, effective.gateway))
                reapplied++; diffs += "table900 default 재적용→${effective.iface}"
            }
        }

        if (reapplied > 0) {
            _reapplyCount.value = _reapplyCount.value + reapplied
            val storm = registerReapplyAndDetectStorm()
            val detail = diffs.joinToString("; ")
            onEvent(SwitchEvent.Reapplied(reapplied, storm, detail))
            if (storm) {
                onEvent(SwitchEvent.ReapplyStorm(detail))
                Log.w(TAG, "REAPPLY_STORM — 분당 >10회 재적용(외부 간섭 의심): $detail")
            }
            return ReconcileResult(reapplied, storm, detail)
        }
        return ReconcileResult(0)
    }

    // ────────────────────────── Phase 4 — 테더 스캐폴드 (§7.3·§8) ──────────────────────────

    /**
     * 테더(PC) 인터페이스가 붙으면 NAT/pref1000/DNAT/MSS/v6 스캐폴딩을 멱등 설치, 사라지면 제거한다.
     * reconcile 이 매 tick 호출한다. 실제 설치/제거는 tether 가 등장/변경/소실될 때만(매 tick 아님).
     * 유지 중일 때는 핵심 규칙(pref 1000·ADAPT_NAT 링크) 소실만 검사해 재적용한다.
     *
     * @return 재적용/설치/제거가 일어났으면 diff 문자열, 없으면 null.
     */
    private suspend fun reconcileTetherScaffold(): String? {
        val tether = tetherIfaceFor()?.takeIf { RouteCommands.Guard.isIface(it) }
        val installed = scaffoldIface
        return when {
            // 등장 또는 변경: 기존 있으면 제거 후 새로 설치.
            tether != null && installed != tether -> {
                if (installed != null) removeTetherScaffold(installed)
                installTetherScaffold(tether)
                scaffoldIface = tether
                desired = desired.copy(natInstall = true, tetherIface = tether)
                onEvent(SwitchEvent.TetherScaffold(installed = true, iface = tether))
                Log.i(TAG, "테더 스캐폴드 설치 iface=$tether")
                "테더 스캐폴드 설치 iface=$tether"
            }
            // 소실: PC 분리 → 스캐폴드 제거(fail-open — 없어도 무해하나 깔끔히 원복).
            tether == null && installed != null -> {
                removeTetherScaffold(installed)
                scaffoldIface = null
                desired = desired.copy(natInstall = false, tetherIface = null)
                onEvent(SwitchEvent.TetherScaffold(installed = false, iface = installed))
                Log.i(TAG, "테더 해제 → 스캐폴드 제거 iface=$installed")
                "테더 스캐폴드 제거 iface=$installed"
            }
            // 유지 중: 핵심 규칙 소실 검사(§7.6 netd/외부 간섭 대비).
            tether != null && installed == tether -> {
                val rules = RouteParsers.parseRules(shell.exec(RouteCommands.ruleShow()).stdout)
                val natS = shell.exec(RouteCommands.natRulesShow()).stdout
                val missing = !RouteParsers.hasIifTetherRule(rules) ||
                    !RouteParsers.hasNatChainLinked(natS)
                if (missing) {
                    installTetherScaffold(tether)   // 멱등 재설치
                    Log.w(TAG, "테더 스캐폴드 규칙 소실 → 재설치 iface=$tether")
                    "테더 스캐폴드 재적용 iface=$tether"
                } else {
                    null
                }
            }
            else -> null
        }
    }

    /**
     * 테더 스캐폴드 멱등 설치(§7.3): pref 1000(iif tether) + ADAPT_NAT(양 업스트림 MASQUERADE) +
     * ADAPT_FWD + 테더 발 DNS DNAT(udp/tcp) + MSS 클램프 + IPv6 차단. 각 규칙은 del 후 add 또는
     * flush 후 재구성으로 중복을 방지한다. 업스트림 iface(wifi/cell)는 linkInfoFor 로 동적 취득(§7.2).
     */
    private suspend fun installTetherScaffold(tether: String) {
        val upstreams = listOfNotNull(
            linkInfoFor(NetworkPath.WIFI)?.iface,
            linkInfoFor(NetworkPath.CELLULAR)?.iface,
        ).filter { RouteCommands.Guard.isIface(it) }.distinct()

        // pref 1000: PC 발 트래픽도 table 900 (멱등: del 후 add).
        shell.exec(RouteCommands.ruleDelIifTether())
        shell.exec(RouteCommands.ruleAddIifTether(tether))
        shell.exec(RouteCommands.sysctlIpForward(true))

        // ADAPT_NAT: 생성 → flush(중복 방지) → 링크 재삽입 → 업스트림별 MASQUERADE.
        shell.exec(RouteCommands.natChainNew())      // 존재 시 rc≠0 무해
        shell.exec(RouteCommands.natChainFlush())
        shell.exec(RouteCommands.natChainUnlink())   // 기존 링크 제거(중복 방지)
        shell.exec(RouteCommands.natChainLink())
        upstreams.forEach { shell.exec(RouteCommands.natMasquerade(it)) }

        // ADAPT_FWD: 생성 → flush → 링크 → 테더↔업스트림 허용 + established.
        shell.exec(RouteCommands.fwdChainNew())
        shell.exec(RouteCommands.fwdChainFlush())
        shell.exec(RouteCommands.fwdChainUnlink())
        shell.exec(RouteCommands.fwdChainLink())
        upstreams.forEach { shell.exec(RouteCommands.fwdAcceptTetherToUpstream(tether, it)) }
        shell.exec(RouteCommands.fwdEstablished())

        // 테더 발 DNS DNAT(멱등: del 후 add) — udp/tcp.
        for (proto in listOf("udp", "tcp")) {
            shell.exec(RouteCommands.dnsDnatDel(tether, proto, dnsResolver))
            shell.exec(RouteCommands.dnsDnat(tether, proto, dnsResolver))
        }

        // MSS 클램프(멱등: del 후 add).
        shell.exec(RouteCommands.mssClampDel())
        shell.exec(RouteCommands.mssClampAdd())

        // IPv6 차단(멱등: del 후 add).
        shell.exec(RouteCommands.ip6ForwardDropDel(tether))
        shell.exec(RouteCommands.ip6ForwardDrop(tether))
    }

    /** 테더 스캐폴드 원복(§7.3 — teardown/PC 분리). 설치의 역순, 전부 멱등(없으면 rc≠0 무해). */
    private suspend fun removeTetherScaffold(tether: String) {
        shell.exec(RouteCommands.ruleDelIifTether())
        shell.exec(RouteCommands.natChainUnlink())
        shell.exec(RouteCommands.natChainFlush())
        shell.exec(RouteCommands.natChainDelete())
        shell.exec(RouteCommands.fwdChainUnlink())
        shell.exec(RouteCommands.fwdChainFlush())
        shell.exec(RouteCommands.fwdChainDelete())
        for (proto in listOf("udp", "tcp")) shell.exec(RouteCommands.dnsDnatDel(tether, proto, dnsResolver))
        shell.exec(RouteCommands.mssClampDel())
        shell.exec(RouteCommands.ip6ForwardDropDel(tether))
    }

    /** 재적용 시각 등록 후 최근 60s 창의 재적용 횟수가 10 초과인지 판정(§7.6 storm). */
    private fun registerReapplyAndDetectStorm(): Boolean {
        val now = nowMs()
        reapplyTimes.addLast(now)
        while (reapplyTimes.isNotEmpty() && now - reapplyTimes.first() > 60_000L) reapplyTimes.removeFirst()
        return reapplyTimes.size > 10
    }

    private fun ensureRoot(): Boolean = shell.available.value.also {
        if (!it) Log.w(TAG, "root 세션 없음(F6) — 전환/설치 불가")
    }

    companion object {
        private const val TAG = "RootRouteSwitcher"
    }
}

/**
 * Switcher 이벤트 (산출물 A §10 events 스키마 대응 — SWITCH_APPLIED/VERIFIED/FAILED/ROLLBACK/REAPPLY 등).
 * Room 영속화·UI 배지는 후속. 지금은 로깅·테스트 관찰·DetectionState 펌프용.
 */
sealed interface SwitchEvent {
    data class Setup(val ok: Boolean) : SwitchEvent
    data object Teardown : SwitchEvent
    data class Applied(val target: NetworkPath, val iface: String, val gateway: String?, val reason: String) : SwitchEvent
    /** @param gapMs 전환 갭(ROUTE 시작~VERIFY 성공, ms) — 진단 집계용(§7.4 다운타임 목표 <300ms 대조). */
    data class Verified(val target: NetworkPath, val iface: String, val reason: String, val gapMs: Long) : SwitchEvent
    data class Failed(val target: NetworkPath, val result: SwitchResult, val detail: String) : SwitchEvent
    data class RolledBack(val target: NetworkPath) : SwitchEvent
    data class GuardRejected(val target: NetworkPath, val iface: String?, val gateway: String?) : SwitchEvent
    data class Reapplied(val count: Int, val storm: Boolean, val detail: String) : SwitchEvent
    data class ReapplyStorm(val detail: String) : SwitchEvent

    /** Phase 4(§7.3·§8): 테더 NAT/pref1000 스캐폴드 설치(installed=true)/제거(false). */
    data class TetherScaffold(val installed: Boolean, val iface: String) : SwitchEvent
}
