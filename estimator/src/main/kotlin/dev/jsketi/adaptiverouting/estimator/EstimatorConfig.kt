package dev.jsketi.adaptiverouting.estimator

/**
 * 검출기 등급 (산출물 B §9.1). 최고 심각도 우선 융합에서 서열: OK < PREEMPTIVE < DEGRADED < CRITICAL.
 * `ordinal` 순서가 곧 심각도이므로 enum 정의 순서를 바꾸지 말 것.
 */
enum class DetectorLevel { OK, PREEMPTIVE, DEGRADED, CRITICAL }

/**
 * MoQ NetworkHealth 의미론 등가물 (산출물 A §3 재사용 매핑, 산출물 B §6.3 백스톱).
 * USABLE(정상) / WEAK(약신호·히스테리시스 관찰 대역) / UNAVAILABLE(사용 불가).
 */
enum class NetworkHealth { USABLE, WEAK, UNAVAILABLE }

/**
 * 위험 방향 (산출물 B §1.1 위험 방향 열).
 * FALLING: 값이 낮아질수록 위험(RSSI/RSRP 하락형).
 * RISING : 값이 높아질수록 위험(RTT 상승형).
 */
enum class RiskDirection { FALLING, RISING }

/**
 * 채널 종류. 파라미터 표(§10.1)와 백스톱 표(§6.3)를 채널별로 분기하기 위한 태그.
 */
enum class ChannelKind { RSSI, RSRP, SINR, RTT }

/**
 * Kalman 코어 파라미터 (산출물 B §3, §10.1 표).
 *
 * @param tSeconds        판정 tick 주기 T (§10.1: 0.5 s. 셀 채널은 3 s).
 * @param qTilde          저크 PSD q̃ (§3.1 DWPA). RSSI 0.5, RTT 50, RSRP 0.1.
 * @param r0              초기 측정 분산 R₀ (§10.1). RSSI 9, RTT 25(=R_min), RSRP 9.
 * @param sigmaV0         초기 속도 표준편차 (§3.3 무정보 큰 분산).
 * @param sigmaA0         초기 가속도 표준편차 (§3.3).
 * @param nisGate         NIS 게이트 γ (§3.4-(2), §10.1: 9 ≈ 3σ).
 * @param mRej            연속 기각 소프트 리셋 임계 (§3.4-(3), §10.1: 3).
 * @param warmupTicks     워밍업 N_w (§3.3, §10.1: 10 tick).
 * @param kappa           속도 유의성 계수 κ (§4.2, §10.1: 2).
 * @param kappaA          가속도 유의성 계수 κ_a (§4.2, §10.1: 2).
 * @param adaptiveR       적응 R 사용 여부 (§3.4-(4)). RTT만 on.
 * @param adaptiveRMin    적응 R 하한 R_min (§10.1: RTT 25).
 * @param adaptiveRMax    적응 R 상한 R_max (§10.1: RTT 1e4).
 * @param adaptiveRWindow 적응 R MAD 창 W (§3.4-(4): 8).
 * @param useHampel       Hampel 전처리 사용 여부 (§3.4-(1)). RTT만 on.
 * @param clampMin        물리 클램프 하한 (§3.4-(1) RSSI [-95,-20]). null이면 클램프 없음.
 * @param clampMax        물리 클램프 상한.
 */
data class KalmanConfig(
    val tSeconds: Double = 0.5,
    val qTilde: Double = 0.5,
    val r0: Double = 9.0,
    val sigmaV0: Double = 10.0,
    val sigmaA0: Double = 10.0,
    val nisGate: Double = 9.0,
    val mRej: Int = 3,
    val warmupTicks: Int = 10,
    val kappa: Double = 2.0,
    val kappaA: Double = 2.0,
    val adaptiveR: Boolean = false,
    val adaptiveRMin: Double = 25.0,
    val adaptiveRMax: Double = 1.0e4,
    val adaptiveRWindow: Int = 8,
    val useHampel: Boolean = false,
    val clampMin: Double? = null,
    val clampMax: Double? = null,
)

/**
 * 채널 검출기 설정 (산출물 B §4.3 게이팅, §5.2 지평, §6 판정).
 *
 * @param kind          채널 종류.
 * @param risk          위험 방향.
 * @param theta         예측 목표 임계 θ (§6.1, §10.1). RSSI -67, RTT 350, RSRP -110.
 * @param bandFloor     관심대역 경계 (§4.3, C1). RSSI/RSRP: x̂ ≤ bandFloor. RTT: x̂ ≥ bandFloor.
 * @param tauAct        행동 임계 τ_act (§5.2, §10.1: 1.5 s).
 * @param tauMax        τ 신뢰 상한 τ_max (§5.2, §10.1: 5 s. 셀 15 s).
 * @param sustainM      예측 sustain 수 M (§6.2 C4, §10.1: 2 tick).
 * @param suppressAfterSwitchMs 전환 후 억제창 (§3.3, §6.2 C5: 3 s).
 * @param backstop      백스톱 임계 설정 (§6.3). 채널별 임계 분리를 위해 주입(F1). 기본은 MoQ 검증값.
 * @param kalman        Kalman 코어 설정.
 */
data class ChannelConfig(
    val kind: ChannelKind,
    val risk: RiskDirection,
    val theta: Double,
    val bandFloor: Double,
    val tauAct: Double = 1.5,
    val tauMax: Double = 5.0,
    val sustainM: Int = 2,
    val suppressAfterSwitchMs: Long = 3000L,
    val backstop: BackstopConfig = BackstopConfig(),
    val kalman: KalmanConfig,
) {
    companion object {
        /** WiFi RSSI 채널 기본 구성 (§3.6, §4.3, §6, §10.1). Hampel off·클램프만·고정 R. */
        fun rssi() = ChannelConfig(
            kind = ChannelKind.RSSI,
            risk = RiskDirection.FALLING,
            theta = -67.0,
            bandFloor = -60.0,   // C1: x̂ ≤ -60 dBm
            kalman = KalmanConfig(
                tSeconds = 0.5, qTilde = 0.5, r0 = 9.0,
                adaptiveR = false, useHampel = false,
                clampMin = -95.0, clampMax = -20.0,
            ),
        )

        /** 경로별 RTT 채널 기본 구성 (§3.6, §4.3, §6, §10.1). Hampel on·적응 R·프로브 타임아웃=결측. */
        fun rtt() = ChannelConfig(
            kind = ChannelKind.RTT,
            risk = RiskDirection.RISING,
            theta = 350.0,
            bandFloor = 100.0,   // C1: x̂ ≥ 100 ms
            kalman = KalmanConfig(
                tSeconds = 0.5, qTilde = 50.0, r0 = 25.0,
                adaptiveR = true, adaptiveRMin = 25.0, adaptiveRMax = 1.0e4, adaptiveRWindow = 8,
                useHampel = true,
                clampMin = null, clampMax = null,
            ),
        )

        /** 셀 RSRP 채널 기본 구성 (§3.6, §4.3, §5.2, §10.1). 3 s tick·τ_max 15 s. */
        fun rsrp() = ChannelConfig(
            kind = ChannelKind.RSRP,
            risk = RiskDirection.FALLING,
            theta = -110.0,
            bandFloor = -100.0,  // C1: x̂ ≤ -100 dBm
            tauMax = 15.0,
            kalman = KalmanConfig(
                tSeconds = 3.0, qTilde = 0.1, r0 = 9.0,
                adaptiveR = false, useHampel = false,
                clampMin = -140.0, clampMax = -44.0,
            ),
        )
    }
}

/**
 * 백스톱 임계 설정 (산출물 B §6.3 표, 원시값 기준). MoQ 검증값.
 */
data class BackstopConfig(
    // RSSI형 (dBm)
    val rssiCritical: Double = -72.0,          // 즉시 CRITICAL
    val rssiWeak: Double = -67.0,              // 2연속/1 s → DEGRADED
    val rssiRecover: Double = -60.0,           // 히스테리시스 복귀 (health USABLE 진입)
    val rssiWeakSustainMs: Long = 1000L,
    // RTT형 (ms)
    val rttCritical: Double = 600.0,           // 즉시 CRITICAL
    val rttDegraded: Double = 350.0,           // sustain 1 s → DEGRADED
    val rttDegradedSustainMs: Long = 1000L,
    // loss
    val lossDegraded: Double = 0.3,            // sustain 1 s → DEGRADED
    val lossDegradedSustainMs: Long = 1000L,
    // 경로 사망
    val timeoutStreakCritical: Int = 3,        // 연속 타임아웃 ≥ 3 → CRITICAL
)

/**
 * loss 추정기 설정 (산출물 B §8, §10.1).
 */
data class LossConfig(
    val alpha: Double = 0.1,                   // α_L EWMA
    val window: Int = 10,                      // Wilson 창 W
    val wilsonZ: Double = 1.96,                // 95% 상한 (z)
    val trigger: Double = 0.3,                 // DEGRADED 임계
    val timeoutStreakCritical: Int = 3,        // CRITICAL(경로 사망)
)

/**
 * 점수 계산 설정 (산출물 B §9.2 표).
 * 효용 함수 g의 만점/바닥 경계와 채널 가중치.
 */
data class ScoreConfig(
    val predictHorizonS: Double = 1.0,         // Δ_s = 1 s
    // g 경계 (만점, 바닥)
    val rssiTop: Double = -55.0, val rssiBottom: Double = -85.0,
    val rsrpTop: Double = -85.0, val rsrpBottom: Double = -115.0,
    val sinrTop: Double = 20.0, val sinrBottom: Double = -5.0,
    val rttTop: Double = 50.0, val rttBottom: Double = 600.0,     // log 보간
    val lossTop: Double = 0.0, val lossBottom: Double = 0.2,
    // 가중치 (WiFi / 셀)
    val wWifiRssi: Double = 0.4, val wWifiRtt: Double = 0.4, val wWifiLoss: Double = 0.2,
    val wCellRsrp: Double = 0.25, val wCellSinr: Double = 0.15, val wCellRtt: Double = 0.4, val wCellLoss: Double = 0.2,
)
