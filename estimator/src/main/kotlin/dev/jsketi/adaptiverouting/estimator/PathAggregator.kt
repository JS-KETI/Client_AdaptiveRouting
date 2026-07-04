package dev.jsketi.adaptiverouting.estimator

/**
 * 경로 종류 (산출물 A §3). WiFi / 셀룰러.
 */
enum class PathKind { WIFI, CELLULAR }

/**
 * 경로 채널 집합을 §9.1 최고 심각도 융합 + §9.2 점수 합성으로 EstimatorOutput으로 묶는다.
 *
 * 융합 규칙(§9.1): CRITICAL > DEGRADED > PREEMPTIVE > OK.
 * 대표 운동학(level/vel/acc/sigmaV/tau)은 가장 심각한 채널의 값을 싣는다 — 동률이면
 * 위험이 임박한(τ 작은) 채널 우선. reasons·warmedUp은 전체 채널을 종합한다.
 *
 * @param pathKind 이 경로 종류.
 * @param score    점수 계산기.
 */
class PathAggregator(
    private val pathKind: PathKind,
    private val score: ScoreCalculator = ScoreCalculator(),
) {
    /**
     * 경로 채널 상태들을 융합한다.
     *
     * @param channels    이 경로의 채널별 최신 ChannelState.
     * @param rssiState   WiFi RSSI 채널 Kalman 상태(점수 예측 입력). null=결측/미보유.
     * @param rsrpState   셀 RSRP 채널 상태. null=결측.
     * @param sinrState   셀 SINR 채널 상태. null=결측.
     * @param rttState    RTT 채널 상태. null=결측.
     * @param lossP       loss 추정치 p̂. null=결측.
     */
    fun aggregate(
        channels: List<ChannelState>,
        rssiState: KalmanState? = null,
        rsrpState: KalmanState? = null,
        sinrState: KalmanState? = null,
        rttState: KalmanState? = null,
        lossP: Double? = null,
    ): EstimatorOutput {
        // ── 최고 심각도 융합 (§9.1) ──
        // 대표 채널: (level 서열 내림차순, τ 오름차순[임박 우선]) 정렬 후 선두
        val representative = channels.maxWithOrNull(
            compareBy<ChannelState> { it.level.ordinal }
                .thenByDescending { it.tau ?: Double.POSITIVE_INFINITY }  // tau 작을수록 우선 → 역정렬로 뒤에
        )

        val fusedLevel = channels.maxOfOrNull { it.level } ?: DetectorLevel.OK
        val reasons = channels.flatMap { it.reasons }
        val warmedUp = channels.isNotEmpty() && channels.all { it.warmedUp }

        // ── 점수 합성 (§9.2) — 예측치 입력 ──
        val s = when (pathKind) {
            PathKind.WIFI -> score.wifiScore(
                rssiPred = rssiState?.let { score.predictLevel(it) },
                rttPred = rttState?.let { score.predictLevel(it) },
                lossP = lossP,
            )
            PathKind.CELLULAR -> score.cellScore(
                rsrpPred = rsrpState?.let { score.predictLevel(it) },
                sinrPred = sinrState?.let { score.predictLevel(it) },
                rttPred = rttState?.let { score.predictLevel(it) },
                lossP = lossP,
            )
        }

        return EstimatorOutput(
            path = pathKind,
            level = representative?.x,
            vel = representative?.v,
            acc = representative?.a,
            sigmaV = representative?.sigmaV,
            tau = representative?.tau,
            score = s,
            detector = fusedLevel,
            reasons = reasons,
            warmedUp = warmedUp,
        )
    }
}

/**
 * 경로 수준 Estimator 출력 (산출물 A §3 PathQuality 대응).
 *
 * @param level 대표 x̂ (심각 채널). @param vel v̂. @param acc â. @param sigmaV σ_v.
 * @param tau   대표 τ (초, null=도달 없음).
 * @param score 0~100 (§9.2).
 * @param detector 융합 검출기 등급 (§9.1).
 * @param reasons 발화 사유 목록. @param warmedUp 전 채널 워밍업 완료 여부.
 */
data class EstimatorOutput(
    val path: PathKind,
    val level: Double?,
    val vel: Double?,
    val acc: Double?,
    val sigmaV: Double?,
    val tau: Double?,
    val score: Int,
    val detector: DetectorLevel,
    val reasons: List<String>,
    val warmedUp: Boolean,
)
