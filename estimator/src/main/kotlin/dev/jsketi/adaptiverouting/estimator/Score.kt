package dev.jsketi.adaptiverouting.estimator

import kotlin.math.ln

/**
 * 인터페이스 점수 계산 (산출물 B §9.2). 경로별 종합 점수 S ∈ [0, 100].
 *
 * S = 100 · Σᵢ wᵢ·gᵢ(x̂ᵢ(t+Δ_s)),  Δ_s = 1 s (예측치 입력 — 점수가 근미래를 선반영).
 *
 * 효용 함수 g는 구간 선형(범위 밖 0/1 포화), RTT만 log 보간.
 * 결측 채널은 가중치를 잔여 채널에 재정규화한다(§9.2).
 *
 * @param cfg 점수 설정 (§10.1, §9.2 표).
 */
class ScoreCalculator(private val cfg: ScoreConfig = ScoreConfig()) {

    /** 채널별 g 값 산출. RTT는 log 보간, 나머지는 선형. loss는 별도 lossG 사용. */
    fun gRssi(x: Double): Double = linear(x, cfg.rssiBottom, cfg.rssiTop)
    fun gRsrp(x: Double): Double = linear(x, cfg.rsrpBottom, cfg.rsrpTop)
    fun gSinr(x: Double): Double = linear(x, cfg.sinrBottom, cfg.sinrTop)
    fun gLoss(p: Double): Double = 1.0 - linear(p, cfg.lossTop, cfg.lossBottom)

    /**
     * RTT g — log 보간 (§9.2). RTT ≤ top(50ms) → 1, ≥ bottom(600ms) → 0.
     * g = (ln(bottom) − ln(x)) / (ln(bottom) − ln(top)), 범위 밖 포화.
     */
    fun gRtt(x: Double): Double {
        if (x <= cfg.rttTop) return 1.0
        if (x >= cfg.rttBottom) return 0.0
        val num = ln(cfg.rttBottom) - ln(x)
        val den = ln(cfg.rttBottom) - ln(cfg.rttTop)
        return (num / den).coerceIn(0.0, 1.0)
    }

    /**
     * WiFi 경로 점수 (§9.2 가중치: RSSI 0.4, RTT 0.4, loss 0.2).
     * 결측 채널은 null로 넘기면 잔여 가중치로 재정규화된다.
     *
     * @param rssiPred  예측치 x̂(t+Δ_s) — RSSI (dBm). null=결측.
     * @param rttPred   예측치 — RTT (ms). null=결측.
     * @param lossP     loss 추정치 p̂ (미분 없음, 순시값). null=결측.
     */
    fun wifiScore(rssiPred: Double?, rttPred: Double?, lossP: Double?): Int {
        val terms = mutableListOf<Pair<Double, Double>>()  // (weight, g)
        rssiPred?.let { terms.add(cfg.wWifiRssi to gRssi(it)) }
        rttPred?.let { terms.add(cfg.wWifiRtt to gRtt(it)) }
        lossP?.let { terms.add(cfg.wWifiLoss to gLoss(it)) }
        return combine(terms)
    }

    /**
     * 셀 경로 점수 (§9.2 가중치: RSRP 0.25, SINR 0.15, RTT 0.4, loss 0.2).
     */
    fun cellScore(rsrpPred: Double?, sinrPred: Double?, rttPred: Double?, lossP: Double?): Int {
        val terms = mutableListOf<Pair<Double, Double>>()
        rsrpPred?.let { terms.add(cfg.wCellRsrp to gRsrp(it)) }
        sinrPred?.let { terms.add(cfg.wCellSinr to gSinr(it)) }
        rttPred?.let { terms.add(cfg.wCellRtt to gRtt(it)) }
        lossP?.let { terms.add(cfg.wCellLoss to gLoss(it)) }
        return combine(terms)
    }

    /**
     * 예측치 산출 헬퍼 (§5.1, §9.2): x̂(t+Δ_s) = x̂ + v̂·Δ_s + ½·â·Δ_s².
     * 점수는 근미래를 선반영하므로 필터 상태에서 Δ_s만큼 외삽한 값을 g에 입력한다.
     */
    fun predictLevel(state: KalmanState): Double {
        val d = cfg.predictHorizonS
        return state.x + state.v * d + 0.5 * state.a * d * d
    }

    // ── 내부 ──

    /** 구간 선형 보간: bottom→0, top→1 (bottom<top 또는 bottom>top 모두 지원). */
    private fun linear(x: Double, bottom: Double, top: Double): Double {
        if (top == bottom) return 0.0
        val g = (x - bottom) / (top - bottom)
        return g.coerceIn(0.0, 1.0)
    }

    /** 가중 합 → 재정규화 → 0~100 정수. 결측 채널은 목록에서 빠져 자동 재정규화. */
    private fun combine(terms: List<Pair<Double, Double>>): Int {
        if (terms.isEmpty()) return 0
        val wSum = terms.sumOf { it.first }
        if (wSum <= 0.0) return 0
        val s = terms.sumOf { it.first * it.second } / wSum
        return (100.0 * s).coerceIn(0.0, 100.0).toInt()
    }
}
