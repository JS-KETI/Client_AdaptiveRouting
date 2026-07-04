package dev.jsketi.adaptiverouting.estimator

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Time-to-threshold τ 산출 (산출물 B §6.1).
 *
 * 임계 θ에 대해 ½â·τ² + v̂·τ + (x̂ − θ) = 0 의 **최소 양근**을 구한다.
 * 위험 방향(하락형 FALLING / 상승형 RISING)으로 파라미터화한다.
 *
 * §6.1 의사코드를 그대로 옮긴다:
 * - 이미 임계 초과(위험방향 기준): 0
 * - |â| < κ_a·σ_a (가속도 유의하지 않음): 선형식. v̂가 위험방향 아니면 ∞, 아니면 (θ−x̂)/v̂
 * - 그 외: 판별식 D = v̂² − 2â(x̂−θ). D<0이면 ∞. 최소 양근을 취하고 τ_max 초과면 ∞.
 *
 * 호출측(EstimatorChannel)이 a_eff를 이미 유의성 판정해 넘기는 구조이지만(§13 의사코드),
 * 본 함수도 방어적으로 동일 판정을 수행한다. sigmaA/kappaA가 주어지면 내부에서 재확인.
 * a_eff를 이미 0으로 눌러 넘겼다면 |â|<κ_a·σ_a 분기가 자연히 선형식을 탄다.
 */
object TimeToThreshold {

    /** "도달 없음"을 나타내는 센티넬. Double.POSITIVE_INFINITY. */
    const val NEVER = Double.POSITIVE_INFINITY

    /**
     * @param x       현재 추정값 x̂.
     * @param v       속도 v̂.
     * @param a       가속도 (호출측에서 유의성 게이팅 후의 a_eff — 유의하지 않으면 0을 넘김).
     * @param theta   목표 임계 θ.
     * @param risk    위험 방향.
     * @param tauMax  τ 신뢰 상한 (§5.2). 초과 시 NEVER.
     * @param sigmaA  가속도 표준편차 (내부 재판정용). 기본 0 → a 그대로 사용.
     * @param kappaA  가속도 유의성 계수 (내부 재판정용).
     * @return τ (초). 도달 없음이면 NEVER, 이미 초과면 0.
     */
    fun compute(
        x: Double,
        v: Double,
        a: Double,
        theta: Double,
        risk: RiskDirection,
        tauMax: Double,
        sigmaA: Double = 0.0,
        kappaA: Double = 2.0,
    ): Double {
        // 이미 임계 초과(위험방향 기준) → 0
        val alreadyExceeded = when (risk) {
            RiskDirection.FALLING -> x <= theta   // 하락형: 값이 임계 이하로 떨어졌으면 초과
            RiskDirection.RISING -> x >= theta    // 상승형: 값이 임계 이상으로 올랐으면 초과
        }
        if (alreadyExceeded) return 0.0

        // 위험 방향 부호: 위험쪽으로 움직이는 v의 부호
        //  FALLING(하락 위험) → v<0 이 위험, RISING(상승 위험) → v>0 이 위험
        val towardRisk = when (risk) {
            RiskDirection.FALLING -> v < 0.0
            RiskDirection.RISING -> v > 0.0
        }

        // 가속도 유의성: 유의하지 않으면 선형식(§6.1)
        val aSignificant = abs(a) >= kappaA * sigmaA && a != 0.0
        if (!aSignificant) {
            if (!towardRisk) return NEVER
            val tau = (theta - x) / v   // 위험방향이므로 (θ−x)와 v의 부호가 일치 → 항상 > 0
            return if (tau in 0.0..tauMax) tau else NEVER
        }

        // 2차: D = v² − 2·a·(x − θ)
        val d = v * v - 2.0 * a * (x - theta)
        if (d < 0.0) return NEVER   // 도달 안 함(감속하여 되돌아감)
        val sqrtD = sqrt(d)
        val tau1 = (-v + sqrtD) / a
        val tau2 = (-v - sqrtD) / a
        // 최소 양근
        var best = NEVER
        if (tau1 > 0.0 && tau1 < best) best = tau1
        if (tau2 > 0.0 && tau2 < best) best = tau2
        if (best == NEVER) return NEVER
        return if (best <= tauMax) best else NEVER
    }
}
