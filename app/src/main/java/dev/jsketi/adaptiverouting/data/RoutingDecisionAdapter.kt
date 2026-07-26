package dev.jsketi.adaptiverouting.data

import android.util.Log
import dev.jsketi.adaptiverouting.domain.model.DetectorLevel
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.PathQuality
import dev.jsketi.adaptiverouting.domain.usecase.FsmConfig
import dev.jsketi.adaptiverouting.domain.usecase.FsmInput
import dev.jsketi.adaptiverouting.domain.usecase.FsmState
import dev.jsketi.adaptiverouting.domain.usecase.Mode
import dev.jsketi.adaptiverouting.domain.usecase.PathSnapshot
import dev.jsketi.adaptiverouting.domain.usecase.RoutingDecisionEngine
import dev.jsketi.adaptiverouting.domain.usecase.SwitchDecision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Decision FSM 어댑터 (산출물 A §3 RoutingDecisionEngine, §9 서비스 배선).
 *
 * 순수 코어 [RoutingDecisionEngine] 를 안드로이드 런타임에 연결한다:
 *  - 0.5s tick 마다 [QualityEstimatorAdapter.quality] + 핸들 존재(WarmKeeper) + 타임아웃 streak 로
 *    [FsmInput] 스냅샷을 만들어 [RoutingDecisionEngine.onTick] 에 주입한다(§6 데이터 흐름).
 *  - 전환 결정(가상)·상태·로그를 StateFlow 로 노출한다.
 *  - 전환(가상) 성공 시 [QualityEstimatorAdapter.onSwitched] 로 3s 억제창을 동기화한다(§6.4·§5).
 *
 * ## 스레드 모델 (Phase 1·2 보고 → Phase 3 수정)
 * Phase 2 는 Estimator 의 confined 디스패처를 **공유**했다(streak+전이 단일 스레드). Phase 3 에서 실전환을
 * 붙이면 switchExecutor 가 셸 I/O 완료까지 대기해야 하는데, 그 대기를 Estimator confined 스레드에 얹으면
 * sample/probe 라우팅이 굶는다(지침 §3 금지). 그래서 Phase 3 은 **FSM 전용 단일 스레드 디스패처**([fsmDispatcher])를
 * 분리한다 — 전환 대기는 FSM 스레드만 블로킹(§7.4 mutex 큐잉 허용), Estimator 는 자기 스레드에서 계속 돈다.
 *
 * streak 일관성: [buildInput] 이 tick 경계에서 quality(StateFlow, 스레드안전)와 timeoutStreaks(Int 원자 읽기)를
 * **먼저 스냅샷**해 onTick 에 주입하므로 스레드 분리 후에도 입력 구성은 안전하다(교차필드 일관성은 Phase 2에서도
 * 순차 읽기 best-effort). onSwitched·setMode 등 Estimator 접근은 estimatorOnSwitched 콜백이 자체 confined 로 넘긴다.
 *
 * ## Phase 3: 실전환 배선
 * [switchExecutor] 에 [NetworkPreferenceSwitchExecutor.invoke] 를 주입하면 실전환된다(토글 OFF면 dry-run).
 * 주입 없으면 기본값(가상 성공)으로 Phase 2 동작 유지.
 *
 * @param quality        경로별 품질 StateFlow(Estimator 출력).
 * @param handlePresent  경로별 핸들 존재 조회(WarmKeeper.networkFor(path) != null).
 * @param timeoutStreaks 경로별 연속 타임아웃 streak 조회(F7 입력).
 * @param osDefaultPath  OS 기본 경로 StateFlow(로깅 참고).
 * @param estimatorOnSwitched 전환 후 억제창 동기화 콜백(QualityEstimatorAdapter.onSwitched).
 * @param config         FSM 파라미터(§6.4·§B10.1).
 * @param switchExecutor 전환 실행 콜백(기본=가상 성공, 실기기에서는 NetworkPreferenceSwitchExecutor).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RoutingDecisionAdapter(
    private val quality: StateFlow<Map<NetworkPath, PathQuality>>,
    private val handlePresent: (NetworkPath) -> Boolean,
    private val timeoutStreaks: () -> Map<NetworkPath, Int>,
    private val osDefaultPath: StateFlow<NetworkPath?>,
    private val estimatorOnSwitched: (Long) -> Unit,
    private val config: FsmConfig = FsmConfig(),
    private val switchExecutor: (SwitchDecision) -> Boolean = { true },
    // 진단 로깅 훅(지침 §2): 새로 추가된 DecisionEvent 를 파일 로거로 방출. 기존 링버퍼(StateFlow)는 유지하고
    // **추가만** 한다(침습 최소). null=미배선. FSM 전용 스레드에서 호출되므로 로거는 스레드 안전해야 함(DiagLogger 는 큐잉).
    private val onDecisionEvent: ((dev.jsketi.adaptiverouting.domain.usecase.DecisionEvent) -> Unit)? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    // FSM 전용 단일 스레드 디스패처(Estimator confined 와 분리 — 전환 대기가 Estimator 를 굶지 않게, §3).
    // 테스트는 Unconfined 등으로 주입 가능. 기본은 병렬도 1의 Default(직렬 tick 보장).
    private val fsmDispatcher: kotlin.coroutines.CoroutineContext =
        Dispatchers.Default.limitedParallelism(1),
) {
    private val engine = RoutingDecisionEngine(
        config = config,
        onSwitched = { ts -> estimatorOnSwitched(ts) },   // 전환(가상) → Estimator 억제창 동기화(§6.4).
        switchExecutor = switchExecutor,
    )

    private val _state = MutableStateFlow<FsmState?>(null)
    /** FSM 상태 StateFlow. */
    val state: StateFlow<FsmState?> = _state.asStateFlow()

    private val _log = MutableStateFlow<List<dev.jsketi.adaptiverouting.domain.usecase.DecisionEvent>>(emptyList())
    /** 결정 로그 StateFlow(오래된→최신, 코어 순서 그대로). */
    val log: StateFlow<List<dev.jsketi.adaptiverouting.domain.usecase.DecisionEvent>> = _log.asStateFlow()

    private var scope: CoroutineScope? = null

    fun start() {
        check(scope == null) { "RoutingDecisionAdapter already started; call stop() first" }
        // FSM 전용 단일 스레드(Estimator confined 와 분리) — 실전환 대기가 Estimator 를 굶지 않게(§3).
        val s = CoroutineScope(SupervisorJob() + fsmDispatcher)
        scope = s
        s.launch { tickLoop() }
        _state.value = engine.state()
        Log.i(TAG, "started — FSM tick 0.5s (FSM 전용 스레드, Phase 3: 실전환 가능)")
    }

    fun stop() {
        scope?.cancel()
        scope = null
        Log.i(TAG, "stopped")
    }

    /** 운용 모드 설정(§3, §6.1). UI AUTO/MANUAL 토글에서 호출. confined 스코프로 넘겨 직렬화. */
    fun setMode(mode: Mode) {
        scope?.launch {
            engine.setMode(mode, nowMs())
            publish()
        } ?: run {
            // 서비스 미기동 시 무시(UI 는 running=false 에서 토글 비활성 권장).
            Log.w(TAG, "setMode ignored — adapter not started")
        }
    }

    /** 원복 직후 FSM의 논리 경로를 실제 OS 기본망에 맞춘다. */
    fun synchronizeActivePath(path: NetworkPath?, reason: String) {
        scope?.launch {
            engine.synchronizeActivePath(path, nowMs(), reason)
            publish()
        } ?: Log.w(TAG, "synchronizeActivePath ignored — adapter not started")
    }

    private suspend fun tickLoop() {
        while (currentCoroutineContext().isActive) {
            val input = buildInput()
            val decision = engine.onTick(input)
            if (decision != null) {
                Log.i(
                    TAG,
                    "DECISION target=${decision.target} trigger=${decision.trigger} " +
                        "reason='${decision.reason}' S(a=${decision.scoreActive},t=${decision.scoreTarget}) " +
                        "tau=${decision.tau} dryRun=${decision.dryRun}",
                )
            }
            publish()
            delay(TICK_MS)
        }
    }

    /** 현 tick 의 FSM 입력 스냅샷 구성(§6 데이터 흐름). */
    private fun buildInput(): FsmInput {
        val q = quality.value
        val streaks = timeoutStreaks()
        return FsmInput(
            nowMs = nowMs(),
            wifi = snapshot(NetworkPath.WIFI, q[NetworkPath.WIFI], streaks[NetworkPath.WIFI] ?: 0),
            cell = snapshot(NetworkPath.CELLULAR, q[NetworkPath.CELLULAR], streaks[NetworkPath.CELLULAR] ?: 0),
            osDefaultPath = osDefaultPath.value,
        )
    }

    private fun snapshot(path: NetworkPath, pq: PathQuality?, streak: Int): PathSnapshot = PathSnapshot(
        detector = pq?.detector ?: DetectorLevel.OK,
        score = pq?.score ?: 0,
        warmedUp = pq?.warmedUp ?: false,
        tau = pq?.tauToThresholdS,
        handlePresent = handlePresent(path),
        timeoutStreak = streak,
        radioBackstop = radioBackstopLevel(pq?.reasons),
    )

    /**
     * reasons 에서 라디오(RSSI) 백스톱 등급만 추출(F7 동결 예외·R1 cold-start 예외, §A12·§B6.3).
     *
     * :estimator(WiFi RSSI 채널 BackstopDetector.evalRssi)의 사유 문자열 계약:
     *  - "backstop:RSSI<=-72.0(긴급)"       → CRITICAL
     *  - "backstop:RSSI<=-67.0(2연속‖1s)"   → DEGRADED
     *  - "backstop:latched(hysteresis)"     → DEGRADED (약신호 발화 래치 유지 — F4-b, MoQ "이전 상태 유지")
     * RSRP/SINR 은 백스톱이 없고, RTT/loss/타임아웃 사유("backstop:RTT.."/"loss.."/"타임아웃..")는 라디오가 아니다.
     *
     * 라디오 소스 판정: "RSSI" 를 포함한 backstop 사유, **또는** WiFi 경로에서 RSSI 채널에서만 나오는
     * "latched(hysteresis)" 사유. (래치 사유엔 "RSSI" 문자열이 없어 RSSI 필터만으로는 누락된다 —
     * 래치는 RSSI 약신호 발화의 히스테리시스 유지이므로 라디오 DEGRADED 로 인정해야 F7·R1 이 무력화되지 않는다.)
     * 긴급(CRITICAL) > 약신호·래치(DEGRADED) 순으로 판정.
     *
     * 가시성: 이 사유 문자열 계약을 실제 [Estimator] 구동으로 고정 검증하기 위해 internal 로 노출한다
     * (RoutingDecisionAdapterRadioBackstopTest — R3). estimator 쪽 문자열이 바뀌면 그 테스트가 실패해
     * F7·R1 의 조용한 무력화를 막는다.
     */
    internal fun radioBackstopLevel(reasons: List<String>?): DetectorLevel {
        if (reasons.isNullOrEmpty()) return DetectorLevel.OK
        val radioReasons = reasons.filter {
            it.contains("backstop:") && (it.contains("RSSI") || it.contains("latched"))
        }
        return when {
            radioReasons.any { it.contains("긴급") } -> DetectorLevel.CRITICAL
            radioReasons.any { it.contains("2연속") || it.contains("latched") } -> DetectorLevel.DEGRADED
            else -> DetectorLevel.OK
        }
    }

    // 진단 로거로 마지막에 방출한 이벤트 참조(FSM 전용 스레드에서만 접근 — publish 는 tick/setMode 콜백 모두 그 스코프).
    // 인덱스가 아니라 **객체 동일성**으로 추적한다: 코어 이벤트 링버퍼는 200 캡에서 앞이 잘려나가 size 가 정체하므로
    // size 비교로는 캡 이후 새 이벤트를 놓친다. 링버퍼가 같은 인스턴스를 보관하므로(===) 마지막 방출본 뒤부터 emit.
    private var lastDiagEvent: dev.jsketi.adaptiverouting.domain.usecase.DecisionEvent? = null

    private fun publish() {
        _state.value = engine.state()
        val log = engine.eventLog()
        _log.value = log
        val sink = onDecisionEvent
        if (sink != null && log.isNotEmpty()) {
            // 마지막 방출본의 위치를 뒤에서 찾아 그 다음부터 방출(못 찾으면=캡으로 밀려남 → 현재 로그 전부 신규).
            val startIdx = lastDiagEvent?.let { last ->
                val idx = log.indexOfLast { it === last }
                if (idx >= 0) idx + 1 else 0
            } ?: 0
            for (i in startIdx until log.size) sink(log[i])
            lastDiagEvent = log.last()
        }
    }

    companion object {
        private const val TAG = "RoutingDecisionAdapter"
        private const val TICK_MS = 500L   // 산출물 A §6 판정 tick 0.5s
    }
}
