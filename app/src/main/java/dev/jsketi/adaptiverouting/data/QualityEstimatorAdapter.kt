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
        Log.i(TAG, "stopped")
    }

    /**
     * 전환 후 억제창 동기화 (Phase 3 대비 — 산출물 A §5). 두 경로 Estimator 모두에 전파.
     * 외부(FSM) 호출을 confined 스코프로 넘겨 Estimator 접근을 직렬화한다.
     * @param nowMs 전환 시각(ms).
     */
    fun onSwitched(nowMs: Long) {
        scope?.launch { estimators.values.forEach { it.onSwitched(nowMs) } }
    }

    /** RadioSample → onRssi/onRsrp (주입 시각 = sample.ts). */
    private fun routeSample(sample: RadioSample) {
        val est = estimators[sample.path] ?: return
        when (sample.kind) {
            SignalKind.RSSI -> est.onRssi(sample.value, sample.ts)
            SignalKind.RSRP -> est.onRsrp(sample.value, sample.ts)
            // SINR 은 현재 Estimator 파사드에 별도 입력이 없음(rsrp/rtt 채널만) — Phase 후반 확장 대상.
            // 산출물 B §3.6: 셀 SINR 채널은 "선택(Phase 후반)". 지금은 UI 표시(SignalCollector)만.
            SignalKind.SINR -> { /* no-op: Estimator 파사드 미노출 채널 */ }
        }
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
