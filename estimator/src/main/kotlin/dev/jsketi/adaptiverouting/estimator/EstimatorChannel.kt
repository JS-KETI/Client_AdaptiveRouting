package dev.jsketi.adaptiverouting.estimator

import kotlin.math.abs

/**
 * 채널 = (경로, 신호종류) 하나의 tick 오케스트레이션 (산출물 B §13 의사코드).
 *
 * 파이프라인: 전처리(L0) → Kalman 필터(L1) → 검출기(게이팅·유의성·τ·sustain + 백스톱).
 * 모든 시각은 밀리초 Long으로 주입한다(안드로이드 API·벽시계 직접 조회 금지).
 *
 * 출력 ChannelState: (x̂, v̂, â, σ_v, τ, DetectorLevel, reasons).
 *
 * 채널별 백스톱은 kind에 따라 RSSI형/RTT형으로 분기하며, RTT/loss 채널은 loss·타임아웃 streak도 다룬다.
 *
 * @param cfg 채널 설정 (§10.1).
 * @param loss 이 채널에 연결된 loss 추정기(RTT/프로브 채널만 의미 있음). null이면 loss·타임아웃 백스톱 비활성.
 */
class EstimatorChannel(
    val cfg: ChannelConfig,
    private val loss: LossEstimator? = null,
) {
    private val kf = Kalman3(cfg.kalman)
    private val hampel = if (cfg.kalman.useHampel) HampelPrefilter(5, 3.0) else null
    // F1: 백스톱 임계를 하드코딩하지 않고 cfg.backstop을 주입(채널별 임계 분리 대비, §6.3).
    private val backstop = BackstopDetector(cfg.backstop)

    // 워밍업·sustain·억제창 상태
    private var warmup = 0
    private var sustainCnt = 0
    /** 마지막 전환 시각(억제창 계산용). Long.MIN_VALUE = 전환 이력 없음. */
    private var lastSwitchMs = Long.MIN_VALUE

    // 적응 R MAD 창(§3.4-(4)) — 최근 W개 원시 RTT
    private val rWindow = ArrayDeque<Double>()
    // 소프트 리셋용 최근 원시값(중앙값 산출, §3.4-(3))
    private val rawHistory = ArrayDeque<Double>()

    // 상대경로 존재 플래그(C5 — 대상 경로 핸들 존재). 기본 true.
    private var targetPathAvailable = true

    /** FSM → Estimator: 전환 후 3 s 억제창 동기화 (산출물 A §5, §6.2 C5). */
    fun onSwitched(nowMs: Long) {
        lastSwitchMs = nowMs
        sustainCnt = 0
    }

    /** 대상 경로 핸들 존재 플래그 주입 (C5). */
    fun setTargetPathAvailable(available: Boolean) {
        targetPathAvailable = available
    }

    /** 억제창 내부인지(전환 후 3 s). */
    private fun inSuppressWindow(nowMs: Long): Boolean {
        if (lastSwitchMs == Long.MIN_VALUE) return false
        return (nowMs - lastSwitchMs) < cfg.suppressAfterSwitchMs
    }

    /**
     * 측정 tick 처리 (§13). z가 유효 측정치.
     * @param z     원시 측정치(z_raw).
     * @param nowMs 주입 벽시계(ms).
     */
    fun onSample(z: Double, nowMs: Long): ChannelState {
        // ── L0 전처리 ──
        loss?.add(false)   // 성공 프로브(타임아웃 아님) — RTT/프로브 채널에서만 loss 연결
        rawHistory.addLast(z)
        while (rawHistory.size > 8) rawHistory.removeFirst()

        // Hampel(RTT) 또는 물리 클램프(RSSI)
        val zPre: Double = when {
            hampel != null -> hampel.process(z).filtered
            else -> clamp(z)
        }

        // 적응 R (§3.4-(4)) — RTT 채널만
        if (cfg.kalman.adaptiveR) {
            rWindow.addLast(z)
            while (rWindow.size > cfg.kalman.adaptiveRWindow) rWindow.removeFirst()
            if (rWindow.size >= 2) {
                val arr = rWindow.toDoubleArray()
                val m = median(arr)
                val mad = medianAbsDev(arr, m)
                val rEst = (1.4826 * mad) * (1.4826 * mad)
                kf.setR(rEst.coerceIn(cfg.kalman.adaptiveRMin, cfg.kalman.adaptiveRMax))
            }
        }

        // ── L1 필터 ──
        if (!kf.isInitialized()) {
            kf.init(zPre)
        } else {
            kf.predict()
            val inn = kf.innovation(zPre)
            if (inn.nis() > cfg.kalman.nisGate) {
                // NIS 게이트: 갱신 스킵 + 기각 카운터. 연속 M_rej → 소프트 리셋
                kf.rejectAndMaybeSoftReset(medianOfLast(rawHistory.toList(), 3))
            } else {
                kf.update(zPre)
                kf.clearRejectStreak()
            }
        }
        warmup++

        // ── 검출기 ──
        return emit(zRaw = z, nowMs = nowMs, timedOut = false)
    }

    /**
     * 결측(프로브 타임아웃) tick 처리 (§3.5, §13). 예측만 수행.
     * @param nowMs 주입 벽시계(ms).
     */
    fun onTimeout(nowMs: Long): ChannelState {
        loss?.add(true)   // 타임아웃 = 손실 (streak 증가)
        if (kf.isInitialized()) {
            kf.predict()   // 예측만 — P 증가로 신뢰도 자동 하락
        }
        // 워밍업은 결측 tick에도 진행(시간 경과) — 필터 상태는 예측으로 전개됨
        warmup++
        return emit(zRaw = Double.NaN, nowMs = nowMs, timedOut = true)
    }

    /**
     * 검출기 발화 및 상태 방출 (§13 EMIT).
     * @param zRaw     원시값(백스톱용). 타임아웃 tick이면 NaN.
     * @param timedOut 타임아웃 tick 여부.
     */
    private fun emit(zRaw: Double, nowMs: Long, timedOut: Boolean): ChannelState {
        val st = kf.state()
        val reasons = mutableListOf<String>()

        // ── 백스톱(§6.3) — 원시값 기준, 항상 평가 ──
        var backstopLevel = DetectorLevel.OK
        fun raise(v: BackstopVerdict) {
            if (v.level.ordinal > backstopLevel.ordinal) backstopLevel = v.level
            if (v.reason != null) reasons.add("backstop:${v.reason}")
        }

        when (cfg.kind) {
            // F1: §6.3 표에는 RSSI·RTT·loss·타임아웃 백스톱만 존재.
            // RSRP(-85~-115dBm 통상값)를 RSSI 임계(-72/-67)로 평가하면 셀 경로가 상시 CRITICAL이 되므로
            // RSRP·SINR은 백스톱 평가 없음(예측 계층 C1~C5만으로 판정).
            ChannelKind.RSSI -> {
                if (!timedOut) raise(backstop.evalRssi(zRaw, nowMs))
            }
            ChannelKind.RTT -> {
                if (!timedOut) raise(backstop.evalRtt(zRaw, nowMs))
            }
            ChannelKind.RSRP, ChannelKind.SINR -> { /* RSRP·SINR 백스톱 없음(§6.3) */ }
        }
        // loss·타임아웃 streak 백스톱(RTT/프로브 채널)
        loss?.let { l ->
            raise(backstop.evalLoss(l.triggerValue(), nowMs))
            raise(backstop.evalTimeoutStreak(l.timeoutStreak))
        }

        // ── 예측(PREEMPTIVE) 판정 (§6.2 C1~C5, §13) ──
        var preemptive = false
        var tau = TimeToThreshold.NEVER
        val warmedUp = warmup >= cfg.kalman.warmupTicks

        // C5: 워밍업 완료 ∧ 억제창 밖 ∧ 대상 경로 핸들 존재
        val c5 = warmedUp && !inSuppressWindow(nowMs) && targetPathAvailable
        if (c5) {
            val inBand = inBand(st.x)                                    // C1
            val towardRisk = when (cfg.risk) {                          // C2 방향
                RiskDirection.FALLING -> st.v < 0.0
                RiskDirection.RISING -> st.v > 0.0
            }
            val velSignificant = abs(st.v) >= cfg.kalman.kappa * st.sigmaV  // C2 유의
            if (inBand && towardRisk && velSignificant) {
                // 가속도 유의성(§4.2): 유의하지 않으면 â=0으로 선형 τ
                val aEff = if (abs(st.a) >= cfg.kalman.kappaA * st.sigmaA) st.a else 0.0
                tau = TimeToThreshold.compute(
                    x = st.x, v = st.v, a = aEff,
                    theta = cfg.theta, risk = cfg.risk, tauMax = cfg.tauMax,
                    sigmaA = st.sigmaA, kappaA = cfg.kalman.kappaA,
                )
                // C3·C4: τ ≤ τ_act 가 M tick 연속
                sustainCnt = if (tau <= cfg.tauAct) sustainCnt + 1 else 0
                if (sustainCnt >= cfg.sustainM) {
                    preemptive = true
                    // F5: 로케일 무관 포맷(java.util.Locale.ROOT) — 소수 구분자를 항상 '.'로 고정.
                    reasons.add(
                        String.format(
                            java.util.Locale.ROOT,
                            "preemptive:τ=%.2fs v̂=%.3f σv=%.3f", tau, st.v, st.sigmaV,
                        ),
                    )
                }
            } else {
                sustainCnt = 0
            }
        } else {
            sustainCnt = 0
        }

        // 최고 심각도 융합 (§9.1): CRITICAL > DEGRADED > PREEMPTIVE > OK
        var level = backstopLevel
        if (preemptive && level.ordinal < DetectorLevel.PREEMPTIVE.ordinal) {
            level = DetectorLevel.PREEMPTIVE
        }

        return ChannelState(
            kind = cfg.kind,
            x = st.x, v = st.v, a = st.a,
            sigmaV = st.sigmaV, sigmaA = st.sigmaA,
            tau = if (tau == TimeToThreshold.NEVER) null else tau,
            level = level,
            reasons = reasons,
            warmedUp = warmedUp,
            timedOut = timedOut,
        )
    }

    /** 관심대역(floor) 게이팅 C1 (§4.3). */
    private fun inBand(x: Double): Boolean = when (cfg.risk) {
        RiskDirection.FALLING -> x <= cfg.bandFloor   // RSSI/RSRP: x̂ ≤ floor
        RiskDirection.RISING -> x >= cfg.bandFloor    // RTT: x̂ ≥ floor
    }

    /** 물리 범위 클램프 (§3.4-(1), RSSI/RSRP). */
    private fun clamp(z: Double): Double {
        var v = z
        cfg.kalman.clampMin?.let { if (v < it) v = it }
        cfg.kalman.clampMax?.let { if (v > it) v = it }
        return v
    }

    /** 현재 Kalman 상태 스냅샷(테스트·점수 계산용). */
    fun kalmanState(): KalmanState = kf.state()
    /** P[1,1] (결측 시 P 증가 검증용). */
    fun p11(): Double = kf.p11()
    /** 워밍업 완료 여부. */
    fun isWarmedUp(): Boolean = warmup >= cfg.kalman.warmupTicks
    /**
     * Kalman 초기화 여부(내부 kf 위임, F2). 첫 유효 측정 전에는 상태가 [0,0,0]이므로
     * 점수 계산(§9.2)에서 이 채널을 결측으로 처리(재정규화)해야 만점 오염을 막는다.
     */
    fun isInitialized(): Boolean = kf.isInitialized()

    /**
     * 초기화된 경우에만 Kalman 상태를 반환, 미초기화면 null (F2, §9.2 결측 재정규화).
     * 점수 계산 입력용 — 미초기화 채널이 g(0)=1.0로 만점 기여하는 것을 차단한다.
     */
    fun kalmanStateOrNull(): KalmanState? = if (kf.isInitialized()) kf.state() else null
}

/**
 * 채널 tick 출력 (산출물 B §13). PathAggregator/Score의 입력.
 *
 * @param tau null = 도달 없음(τ_max 초과 또는 위험방향 아님).
 * @param timedOut 이번 tick이 프로브 타임아웃이었는지.
 */
data class ChannelState(
    val kind: ChannelKind,
    val x: Double,
    val v: Double,
    val a: Double,
    val sigmaV: Double,
    val sigmaA: Double,
    val tau: Double?,
    val level: DetectorLevel,
    val reasons: List<String>,
    val warmedUp: Boolean,
    val timedOut: Boolean,
)
