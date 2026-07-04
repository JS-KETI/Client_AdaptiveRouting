package dev.jsketi.adaptiverouting.data

import android.util.Log
import dev.jsketi.adaptiverouting.data.root.RouteSwitcher
import dev.jsketi.adaptiverouting.data.root.SwitchResult
import dev.jsketi.adaptiverouting.domain.usecase.SwitchDecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * FSM ↔ Switcher 배선 어댑터 (산출물 A §7.4·§9, 지침 §3).
 *
 * [dev.jsketi.adaptiverouting.domain.usecase.RoutingDecisionEngine] 의 switchExecutor 는 **동기**
 * `(SwitchDecision) -> Boolean` 계약이다(Phase 2 코어 — 변경 시 유닛테스트 60여 호출부 파급, 그대로 유지).
 * 반면 [RouteSwitcher.apply] 는 셸 I/O 를 하는 suspend 다. 이 어댑터가 그 경계를 넘긴다.
 *
 * ## 스레드 모델 — "confined(Estimator) 스레드 IO 대기 금지" 준수 (지침 §3, Phase 1·2 인계)
 * 이 executor 는 **FSM 전용 단일 스레드 디스패처**([RoutingDecisionAdapter] 가 소유)에서만 호출된다 —
 * Estimator 의 confined 디스패처와 **분리**된 스레드다. 따라서:
 *  - `withContext(Dispatchers.IO) { apply(...) }` 를 `runBlocking` 으로 감싸 apply 완료까지 **FSM 스레드만**
 *    블로킹한다. §7.4 는 전환 중 tick 을 mutex 로 큐잉하도록 규정하므로 FSM 스레드의 이 대기는 설계상 허용이다.
 *  - Estimator 의 sample/probe 라우팅·output tick 은 **별도 confined 스레드**에서 계속 돈다 → IO 대기가
 *    Estimator 를 굶기지 않는다(지침의 금지 사항 = "confined(Estimator) 스레드에서 IO 대기"를 회피).
 *  - 실제 I/O 는 `Dispatchers.IO` 에서 수행(runBlocking 이 FSM 스레드에서 도되, 내부 withContext 로 IO 위임)
 *    → 블로킹 지점은 FSM 스레드 1개로 국한.
 *
 * streak 일관성(Phase 2 근거): FSM 입력은 [RoutingDecisionAdapter.buildInput] 이 tick 경계에서 quality(StateFlow,
 * 스레드안전)와 timeoutStreaks(Int 원자 읽기)를 **먼저 스냅샷**한 뒤 onTick 에 주입하므로, FSM 스레드 분리 후에도
 * 입력 구성은 안전하다(교차필드 일관성은 Phase 2에서도 best-effort — 순차 읽기).
 *
 * ## dry-run 토글 (지침 §3 — 실전환(root) 활성화, 기본 OFF)
 * [realSwitchEnabled] 가 false 면 apply 를 호출하지 않고 **가상 성공(true)** 을 반환한다(기존 Phase 2 동작 유지 —
 * 안전한 실기기 테스트 절차). true 면 실제 [RouteSwitcher.apply] 결과([SwitchResult.isSuccess])를 반환한다.
 *
 * @param switcher          실 전환기(root). null 이면 항상 dry-run(root 미확보 — 모니터 전용 F6).
 * @param realSwitchEnabled 실전환 활성 여부 공급(설정 토글, 기본 false).
 */
class RouteSwitchExecutor(
    private val switcher: RouteSwitcher?,
    private val realSwitchEnabled: () -> Boolean,
) {
    /**
     * FSM 동기 executor 진입점. FSM 전용 스레드에서 호출된다(위 스레드 모델).
     * @return 전환 성공 여부(FSM 이 target ACTIVE / 백오프 분기에 사용).
     */
    fun invoke(decision: SwitchDecision): Boolean {
        val sw = switcher
        if (sw == null || !realSwitchEnabled()) {
            // dry-run: 실제 전환 없이 가상 성공(Phase 2 동작). FSM 은 dryRun=true 로 로깅.
            Log.d(TAG, "dry-run 전환 (root=${sw != null}, enabled=${realSwitchEnabled()}) target=${decision.target}")
            return true
        }
        // 실전환: FSM 스레드에서 apply 완료까지 대기(§7.4 mutex 큐잉 허용). I/O 는 내부에서 Dispatchers.IO.
        return runBlocking {
            val result = withContext(Dispatchers.IO) {
                sw.apply(decision.target, decision.reason)
            }
            Log.i(TAG, "실전환 결과 target=${decision.target} result=$result")
            result == SwitchResult.SUCCESS
        }
    }

    companion object {
        private const val TAG = "RouteSwitchExecutor"
    }
}
