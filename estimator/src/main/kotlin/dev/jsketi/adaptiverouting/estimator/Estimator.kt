package dev.jsketi.adaptiverouting.estimator

/**
 * :estimator 모듈 파사드 (산출물 B 파이프라인 · 산출물 A §5 결합점).
 *
 * 전처리 → Kalman-CA → 게이팅 → τ → 검출기 + 점수를 경로·신호별 채널로 인스턴스화한다.
 * 이 모듈은 **안드로이드 의존성 0**을 유지하며, 모든 시각은 밀리초 Long으로 주입한다
 * (SystemClock·Log 등 금지 — 산출물 A §5, 산출물 B §12.2).
 *
 * 안드로이드측 어댑터(QualityEstimator, 산출물 A §3)는 app 모듈에서 이 코어를 감싸
 * RadioSample/ProbeResult → onSample/onTimeout, onSwitched, StateFlow 방출을 담당한다.
 *
 * 본 클래스는 한 경로(WiFi 또는 셀)의 채널 묶음을 관리하는 편의 컨테이너다.
 * 시스템은 경로마다 하나씩 인스턴스화한다.
 *
 * @param pathKind 이 경로 종류.
 * @param scoreCfg 점수 설정.
 */
class Estimator(
    private val pathKind: PathKind,
    scoreCfg: ScoreConfig = ScoreConfig(),
) {
    private val aggregator = PathAggregator(pathKind, ScoreCalculator(scoreCfg))

    /** 이 경로의 loss 추정기(프로브 채널 공유). */
    val loss: LossEstimator = LossEstimator()

    // 경로별 채널 (구성에 없는 신호는 null)
    private val rssiCh: EstimatorChannel? =
        if (pathKind == PathKind.WIFI) EstimatorChannel(ChannelConfig.rssi()) else null
    private val rsrpCh: EstimatorChannel? =
        if (pathKind == PathKind.CELLULAR) EstimatorChannel(ChannelConfig.rsrp()) else null
    private val rttCh: EstimatorChannel = EstimatorChannel(ChannelConfig.rtt(), loss)

    private var lastRssi: ChannelState? = null
    private var lastRsrp: ChannelState? = null
    private var lastRtt: ChannelState? = null

    /** 전환 후 3 s 억제창 동기화 (산출물 A §5). 모든 채널에 전파. */
    fun onSwitched(nowMs: Long) {
        rssiCh?.onSwitched(nowMs); rsrpCh?.onSwitched(nowMs); rttCh.onSwitched(nowMs)
    }

    /** RSSI 원시 샘플 반영(WiFi 경로). */
    fun onRssi(z: Double, nowMs: Long) { lastRssi = rssiCh?.onSample(z, nowMs) }
    /** RSRP 원시 샘플 반영(셀 경로). */
    fun onRsrp(z: Double, nowMs: Long) { lastRsrp = rsrpCh?.onSample(z, nowMs) }
    /** RTT 프로브 성공 반영. */
    fun onRtt(z: Double, nowMs: Long) { lastRtt = rttCh.onSample(z, nowMs) }
    /** RTT 프로브 타임아웃 반영(결측). */
    fun onRttTimeout(nowMs: Long) { lastRtt = rttCh.onTimeout(nowMs) }

    /** 현재 경로 종합 출력 산출 (§9). */
    fun output(): EstimatorOutput {
        val channels = listOfNotNull(lastRssi, lastRsrp, lastRtt)
        return aggregator.aggregate(
            channels = channels,
            // F2: 미초기화 채널(샘플 0개)은 상태가 [0,0,0]이라 g(0)=1.0로 만점 오염 → null 전달로
            // §9.2 결측 재정규화 경로를 태운다. loss도 프로브 0건이면 null(관측 없음 = 결측).
            rssiState = rssiCh?.kalmanStateOrNull(),
            rsrpState = rsrpCh?.kalmanStateOrNull(),
            rttState = rttCh.kalmanStateOrNull(),
            lossP = if (loss.hasObservations()) loss.triggerValue() else null,
        )
    }
}
