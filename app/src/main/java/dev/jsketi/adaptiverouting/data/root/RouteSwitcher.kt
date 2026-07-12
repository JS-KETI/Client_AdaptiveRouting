package dev.jsketi.adaptiverouting.data.root

import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import kotlinx.coroutines.flow.StateFlow

/**
 * 시스템 전체 라우팅 전환기 (산출물 A §3 RouteSwitcher, §7 ★핵심).
 *
 * 전략 S1(§7.1): 고우선순위 ip rule(pref 1010 from all) + 전용 테이블 900 default 경로. 실구현은
 * [RootRouteSwitcher]. 인터페이스로 분리해 필드 배포(init 데몬) 교체 여지를 남긴다(§13).
 *
 * @property applied 현재 적용된(검증 통과) 경로. null=미적용(setup 전 또는 teardown 후, fail-open).
 * @property reapplyCount reconcile 재적용 누적 횟수(§7.6 watchdog 지표, UI 표시).
 */
interface RouteSwitcher {
    /** 전환 시퀀스 실행(§7.4, 멱등). @return 성공/실패 종류. */
    suspend fun apply(target: NetworkPath, reason: String): SwitchResult

    /** 규칙·테이블·체인 설치(§7.2, 멱등). setup 후에도 table 900 은 비어 있어 폴스루(전환 전까지 stock). */
    suspend fun setup(): Boolean

    /** DesiredState 와 실제 커널 상태 diff → 차이만 재적용(§7.6 watchdog 진입점). */
    suspend fun reconcile(): ReconcileResult

    /** 전부 제거(원복·kill-switch, §7.2 teardown — pref 1010 del + table 900 flush). */
    suspend fun teardown()

    val applied: StateFlow<NetworkPath?>
    val reapplyCount: StateFlow<Int>
}

/**
 * 전환 결과 (산출물 A §7.4 6a/6b, §12 F1/F2). FSM switchExecutor 는 [isSuccess] 만 본다(성공=true).
 *
 * - [SUCCESS]      §7.4-6a: 검증 통과.
 * - [PRE_FAIL]     §7.4-1: PREFLIGHT 실패(대상 핸들 없음 또는 프로브 무응답) — 전환 미시도.
 * - [VERIFY_FAIL]  §7.4-6b: ROUTE 적용은 됐으나 검증 실패 → SNAPSHOT 롤백 완료. FSM 백오프가 이어받음(F2).
 * - [APPLY_FAIL]   §7.4-3/4: ip/iptables 명령 자체 실패(RC≠0) → 롤백(F1).
 * - [NO_ROOT]      §7.7·F6: root 세션 불가 — 전환 불가(모니터 전용).
 * - [GUARD_FAIL]   §13: iface/IP 검증 실패 — 명령 미실행.
 */
enum class SwitchResult {
    SUCCESS, PRE_FAIL, VERIFY_FAIL, APPLY_FAIL, NO_ROOT, GUARD_FAIL;

    val isSuccess: Boolean get() = this == SUCCESS
}

/**
 * reconcile 결과 (산출물 A §7.6). @param reapplied 이번에 재적용한 diff 항목 수. @param storm 분당 >10회 급증 여부.
 * @param detail diff 요약(이벤트 로깅용).
 */
data class ReconcileResult(
    val reapplied: Int,
    val storm: Boolean = false,
    val detail: String? = null,
)

/**
 * 원하는 라우팅 상태 선언(산출물 A §7.6 DesiredState). reconcile 이 이 선언과 실제 커널을 diff 한다.
 *
 * Phase 3 범위: pref 1010(from all) 규칙 + table 900 의 default(target iface·gw) + ip_forward.
 * Phase 4 확장 여지(지침 ※ — 구조상 자리만): [natInstall]·pref 1000(iif tether)·DNAT/MSS·IPv6 차단.
 * 지금은 natInstall 을 항상 false 로 두고 필드만 남긴다.
 *
 * @param targetPath  전환 목표 경로(null=미설정, 폴스루). @param iface 대상 iface명(검증됨).
 * @param gateway     게이트웨이 IPv4(null=P2P). @param ipForward ip_forward 활성 여부.
 * @param natInstall  NAT 체인 설치 여부(Phase 4 — 현재 false). @param tetherIface Phase 4 pref 1000 대상(현재 null).
 */
data class DesiredState(
    val targetPath: NetworkPath?,
    val iface: String?,
    val gateway: String?,
    val ipForward: Boolean = true,
    // ── Phase 4 확장 여지(지침 ※) — 현재 미사용, 구조 자리만 ──
    val natInstall: Boolean = false,
    val tetherIface: String? = null,
) {
    companion object {
        /** 초기(전환 전) 상태 — 폴스루(fail-open). */
        val EMPTY = DesiredState(targetPath = null, iface = null, gateway = null)
    }
}

/**
 * 시작 시 바이너리 점검·탐색 결과 (산출물 A §7.7·F11). 전환 갭 최소화를 위해 conntrack 를 시스템 PATH
 * 뿐 아니라 대체 경로·Magisk 모듈·busybox applet 까지 확장 탐색하고([BinaryResolver]), 끝내 없을 때를
 * 대비해 iproute2 `ss` 존재도 함께 담는다(§7.4-4 B fallback).
 *
 * @param ip·iptables·sysctl 각 바이너리 존재 여부(command -v).
 * @param conntrackInvocation 발견된 conntrack 호출형("conntrack"·절대경로·"busybox conntrack"), 부재 시 null.
 * @param ssInvocation        발견된 ss 호출형(보통 "ss"), 부재 시 null. conntrack 부재 시 폰 자체 소켓 종료용.
 */
data class BinaryCheck(
    val ip: Boolean,
    val iptables: Boolean,
    val sysctl: Boolean,
    val conntrackInvocation: String? = null,
    val ssInvocation: String? = null,
) {
    /** ip 는 필수(전환 자체 불가면 전환 무의미). iptables 는 Phase 3 폰 전환엔 불요(NAT=Phase 4). */
    val canSwitch: Boolean get() = ip

    /** conntrack 발견 여부(UI 진단 F11 — false 면 flush 생략/ss fallback 모드). */
    val conntrack: Boolean get() = conntrackInvocation != null

    /** ss 발견 여부(conntrack 부재 시 fallback 가용). */
    val ss: Boolean get() = ssInvocation != null

    /**
     * 전환 CONNTRACK 단계(§7.4-4)에서 실행할 세션 정리 명령. conntrack -F > ss -K > null(생략) 우선순위를
     * [RouteCommands.sessionFlushCommand](순수) 에 위임한다. null 이면 현행 F11(생략).
     */
    fun sessionFlushCommand(): String? =
        RouteCommands.sessionFlushCommand(conntrackInvocation, ssInvocation)
}
