package dev.jsketi.adaptiverouting.data.root

import kotlinx.coroutines.flow.StateFlow

/**
 * root 셸 추상화 (산출물 A §3 RootShell, §7.7).
 *
 * 실구현([SuRootShell])은 **영속 su 세션 1개**를 유지해 매 명령 su 포크 비용을 제거한다(§7.7 —
 * 전환 지연 예산의 지배 항 제거). 테스트용 페이크([FakeRootShell])는 스트림 시뮬레이션으로 sentinel
 * 파싱·타임아웃·큐 직렬화를 검증한다(지침 §4). 인터페이스로 분리해 필드 배포 시 init 데몬 구현으로
 * 교체 가능하게 격리한다(§13 필드 리스크 — Switcher 를 인터페이스 뒤에 둔 것과 동일 취지).
 *
 * @property available su 획득·세션 생존 여부(§7.7). false → 앱은 모니터 전용 모드(F6)로 동작.
 */
interface RootShell {
    /** su 세션 생존·명령 실행 가능 여부(§7.7·F6). */
    val available: StateFlow<Boolean>

    /**
     * 명령 1개 실행(직렬 큐, §7.7). sentinel 로 출력 경계·종료코드를 파싱한다.
     * 타임아웃 초과 시 세션을 재생성하고 [ShellResult.timedOut]=true 로 반환한다.
     *
     * @param cmd 실행할 셸 명령(호출부가 [RouteCommands] 로 생성·검증한 것만).
     * @param timeoutMs 명령별 타임아웃(§7.7 기본 2s).
     * @return 표준출력·종료코드·타임아웃 여부.
     */
    suspend fun exec(cmd: String, timeoutMs: Long = 2_000L): ShellResult

    /** 세션 종료·자원 정리(서비스 종료 시). */
    fun close()
}

/**
 * 셸 실행 결과 (산출물 A §7.7 sentinel 파싱 산물).
 *
 * @param stdout   표준출력(sentinel 라인 제거 후). @param exitCode 종료코드(sentinel `$?`, 타임아웃/오류 시 -1).
 * @param timedOut 타임아웃 초과 여부(true 면 세션 재생성됨). @param sessionError su 세션 자체 오류(available=false 유발).
 */
data class ShellResult(
    val stdout: String,
    val exitCode: Int,
    val timedOut: Boolean = false,
    val sessionError: Boolean = false,
) {
    /** RC==0 && 타임아웃·세션오류 아님 → 성공. */
    val ok: Boolean get() = exitCode == 0 && !timedOut && !sessionError
}
