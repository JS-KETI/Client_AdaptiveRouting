package dev.jsketi.adaptiverouting.data

import android.util.Log
import dev.jsketi.adaptiverouting.domain.model.DetectorLevel
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.PathQuality
import dev.jsketi.adaptiverouting.domain.model.ProbeResult
import dev.jsketi.adaptiverouting.domain.model.RadioSample
import dev.jsketi.adaptiverouting.domain.model.SignalKind
import dev.jsketi.adaptiverouting.estimator.Estimator
import dev.jsketi.adaptiverouting.estimator.EstimatorOutput
import dev.jsketi.adaptiverouting.estimator.PathKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import dev.jsketi.adaptiverouting.estimator.DetectorLevel as EstDetectorLevel

/**
 * :estimator 어댑터 (산출물 A §3 QualityEstimator, §5 결합점).
 *
 * 경로별 [Estimator] 인스턴스(WIFI/CELLULAR)를 보유하고:
 *  - [SignalCollector] RadioSample → onRssi/onRsrp (주입 시각 = sample.ts, 산출물 A §5: 시각 인자 주입)
 *  - [PathProber] ProbeResult → onRtt/onRttTimeout (주입 시각 = result.ts)
 *  - 0.5 s tick 마다 각 Estimator.output() → PathQuality 매핑 → StateFlow<Map<NetworkPath, PathQuality>>
 *  - onSwitched(ts) 전파 API (Phase 3 대비 — FSM 전환 후 3 s 억제창 동기화).
 *
 * :estimator 는 순수 Kotlin(안드로이드 의존성 0)이므로 여기서 벽시계(ms)를 인자로 주입한다.
 * :estimator 의 PathKind/DetectorLevel 과 domain/model 의 NetworkPath/DetectorLevel 은 별개 enum이므로
 * 경계에서 매핑한다.
 *
 * 스레드 모델: Estimator 는 순수 상태 기계로 스레드 안전을 보장하지 않는다. 따라서 라우팅(onRssi/…)과
 * tick(output)을 모두 **단일 병렬도 디스패처**(limitedParallelism(1))로 confine 해 직렬화한다 —
 * 두 스트림 collect 와 tick 이 서로 다른 코루틴이어도 실제 Estimator 접근은 한 번에 하나만 실행된다.
 * Phase 2에서 FSM 을 붙일 때도 이 confined 디스패처를 공유해 판정까지 단일 스레드로 유지할 수 있다.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class QualityEstimatorAdapter(
    private val samples: SharedFlow<RadioSample>,
    private val probes: SharedFlow<ProbeResult>,
) {
    private val estimators: Map<NetworkPath, Estimator> = mapOf(
        NetworkPath.WIFI to Estimator(PathKind.WIFI),
        NetworkPath.CELLULAR to Estimator(PathKind.CELLULAR),
    )

    // P2 스로틀 (Phase 1 리뷰): 셀 채널의 마지막 수락 시각(kind별). RSRP/SINR 은 §B3.6 상 T=3s 채널이라
    // push 콜백이 촘촘히 오면(TelephonyCallback 은 push 우선) Kalman 예측 스텝 Δt 가 3s 가정보다
    // 작아져 v̂/τ 가 과대평가된다. 경로별·kind별 마지막 수락 시각을 기록해 2.5s 이내 재도착 샘플은 드롭한다.
    // (RSSI 는 0.5s 채널이므로 스로틀 대상 아님.)
    private val lastCellAcceptMs: MutableMap<SignalKind, Long> = mutableMapOf()

    private val _quality = MutableStateFlow<Map<NetworkPath, PathQuality>>(emptyMap())
    /** 경로별 품질 (산출물 A §3). tick 0.5 s 갱신. */
    val quality: StateFlow<Map<NetworkPath, PathQuality>> = _quality.asStateFlow()

    // Estimator 직렬화용 단일 병렬도 디스패처(모든 Estimator 접근을 이 컨텍스트로 confine).
    private val confined = Dispatchers.Default.limitedParallelism(1)

    private var scope: CoroutineScope? = null
    fun start() {
        check(scope == null) { "QualityEstimatorAdapter already started; call stop() first" }
        // 스코프 전체를 confined 디스패처 위에 둔다 → 라우팅·tick·onSwitched 가 모두 직렬 실행.
        val s = CoroutineScope(SupervisorJob() + confined)
        scope = s
        // 두 스트림 라우팅 + tick 을 각각 독립 코루틴으로. confined(병렬도 1)라 Estimator 접근은 직렬.
        s.launch { samples.collect { routeSample(it) } }
        s.launch { probes.collect { routeProbe(it) } }
        s.launch { tickLoop() }
        Log.i(TAG, "started — 경로별 Estimator 라우팅 + 0.5s tick (confined 단일 스레드)")
    }

    fun stop() {
        scope?.cancel()
        scope = null
        lastCellAcceptMs.clear()   // P2 스로틀 상태 초기화(재기동 시 첫 샘플 즉시 수락).
        Log.i(TAG, "stopped")
    }

    /**
     * 전환 후 억제창 동기화 (산출물 A §5·§6.4). 두 경로 Estimator 모두에 전파.
     * 외부(FSM) 호출을 confined 스코프로 넘겨 Estimator 접근을 직렬화한다.
     * @param nowMs 전환 시각(ms).
     */
    fun onSwitched(nowMs: Long) {
        scope?.launch { estimators.values.forEach { it.onSwitched(nowMs) } }
    }

    /**
     * 경로별 연속 프로브 타임아웃 streak (F7 입력, §A12·§B6.3). PathQuality 에 노출되지 않으므로
     * FSM 어댑터가 이 API 로 직접 읽는다. Estimator.loss.timeoutStreak 는 confined 스레드에서 갱신되지만
     * Int 단일 읽기라 tick 경계 스냅샷 용도로는 원자적으로 충분하다(같은 confined 스코프에서 tick 하면 정합).
     */
    fun timeoutStreaks(): Map<NetworkPath, Int> =
        estimators.mapValues { (_, est) -> est.loss.timeoutStreak }

    /** Estimator 직렬화 confined 디스패처 공유(FSM 어댑터가 판정까지 단일 스레드 유지, Phase 1 보고 권고). */
    fun confinedDispatcher(): kotlin.coroutines.CoroutineContext = confined

    /** RadioSample → onRssi/onRsrp (주입 시각 = sample.ts). */
    private fun routeSample(sample: RadioSample) {
        val est = estimators[sample.path] ?: return
        when (sample.kind) {
            SignalKind.RSSI -> est.onRssi(sample.value, sample.ts)
            SignalKind.RSRP -> {
                // P2 스로틀: 2.5s 이내 재도착 RSRP 는 드롭(§B3.6 셀 채널 T=3s 정합).
                if (acceptCellSample(SignalKind.RSRP, sample.ts)) est.onRsrp(sample.value, sample.ts)
            }
            // SINR 은 현재 Estimator 파사드에 별도 입력이 없음(rsrp/rtt 채널만) — Phase 후반 확장 대상.
            // 산출물 B §3.6: 셀 SINR 채널은 "선택(Phase 후반)". 지금은 UI 표시(SignalCollector)만.
            // 스로틀 시각은 미리 갱신해 두어(Phase 후반 채널 연결 시 즉시 정합) — Estimator 주입은 no-op.
            SignalKind.SINR -> { acceptCellSample(SignalKind.SINR, sample.ts) }
        }
    }

    /**
     * 셀 채널 스로틀 판정(P2). 직전 수락 후 2.5s(§B3.6 T=3s 채널의 하한) 미만이면 false(드롭).
     * 첫 샘플은 항상 수락. 수락 시 마지막 시각을 갱신한다.
     */
    private fun acceptCellSample(kind: SignalKind, ts: Long): Boolean {
        val last = lastCellAcceptMs[kind]
        if (last != null && ts - last < CELL_THROTTLE_MS) return false
        lastCellAcceptMs[kind] = ts
        return true
    }

    /** ProbeResult → onRtt/onRttTimeout (주입 시각 = result.ts). */
    private fun routeProbe(result: ProbeResult) {
        val est = estimators[result.path] ?: return
        if (result.timeout || result.rttMs == null) {
            est.onRttTimeout(result.ts)
        } else {
            est.onRtt(result.rttMs, result.ts)
        }
    }

    private suspend fun tickLoop() {
        while (currentCoroutineContext().isActive) {
            val snapshot = estimators.mapValues { (_, est) -> est.output().toPathQuality() }
            _quality.value = snapshot
            delay(TICK_MS)
        }
    }

    companion object {
        private const val TAG = "QualityEstAdapter"
        private const val TICK_MS = 500L   // 산출물 A §5, B §1.1: 판정 tick 0.5 s
        private const val CELL_THROTTLE_MS = 2500L   // P2: 셀 RSRP/SINR push 최소 간격(§B3.6 T=3s 하한)
    }
}

/** :estimator EstimatorOutput → domain PathQuality 매핑 (경계에서 enum 변환). */
private fun EstimatorOutput.toPathQuality(): PathQuality = PathQuality(
    level = level,
    vel = vel,
    acc = acc,
    sigmaV = sigmaV,
    tauToThresholdS = tau,
    score = score,
    detector = detector.toDomain(),
    reasons = reasons,
    warmedUp = warmedUp,
)

/** :estimator DetectorLevel → domain DetectorLevel (동일 서열, 별개 타입). */
private fun EstDetectorLevel.toDomain(): DetectorLevel = when (this) {
    EstDetectorLevel.OK -> DetectorLevel.OK
    EstDetectorLevel.PREEMPTIVE -> DetectorLevel.PREEMPTIVE
    EstDetectorLevel.DEGRADED -> DetectorLevel.DEGRADED
    EstDetectorLevel.CRITICAL -> DetectorLevel.CRITICAL
}
