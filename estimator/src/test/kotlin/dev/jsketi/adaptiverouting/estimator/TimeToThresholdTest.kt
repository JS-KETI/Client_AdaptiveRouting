package dev.jsketi.adaptiverouting.estimator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * TimeToThreshold τ 산출 테스트 (산출물 B §6.1).
 * 선형 / 2차 / 판별식<0 / 이미 초과 / τ_max 캡 / 역방향.
 */
class TimeToThresholdTest {

    private val NEVER = TimeToThreshold.NEVER

    /** 선형(RTT 상승형): a=0, x=100, v=40 ms/s, θ=350 → τ=(350-100)/40=6.25, τ_max=10 → 6.25. */
    @Test
    fun linear_rising() {
        val tau = TimeToThreshold.compute(
            x = 100.0, v = 40.0, a = 0.0, theta = 350.0,
            risk = RiskDirection.RISING, tauMax = 10.0,
        )
        assertTrue(abs(tau - 6.25) < 1e-9, "τ=$tau expected 6.25")
    }

    /** 선형(RSSI 하락형): x=-62, v=-3 dB/s, θ=-67 → τ=(-67-(-62))/(-3)=1.667. */
    @Test
    fun linear_falling() {
        val tau = TimeToThreshold.compute(
            x = -62.0, v = -3.0, a = 0.0, theta = -67.0,
            risk = RiskDirection.FALLING, tauMax = 5.0,
        )
        assertTrue(abs(tau - 5.0 / 3.0) < 1e-9, "τ=$tau expected 1.667")
    }

    /** 2차: 가속하는 상승. x=100,v=20,a=20(유의),θ=350. ½·20·τ²+20τ-250=0 → 최소 양근. */
    @Test
    fun quadratic_acceleratingRise() {
        // 10τ² + 20τ − 250 = 0 → τ² + 2τ − 25 = 0 → τ = -1+√26 ≈ 4.099
        val tau = TimeToThreshold.compute(
            x = 100.0, v = 20.0, a = 20.0, theta = 350.0,
            risk = RiskDirection.RISING, tauMax = 10.0,
            sigmaA = 1.0, kappaA = 2.0,   // a=20 ≥ 2·1 → 유의
        )
        val expected = -1.0 + kotlin.math.sqrt(26.0)
        assertTrue(abs(tau - expected) < 1e-6, "τ=$tau expected $expected")
    }

    /** 판별식<0: 감속하여 임계에 못 미침. x=100,v=10,a=-5(위험쪽 감속),θ=350. D=100-2(-5)(100-350)=100-2500<0. */
    @Test
    fun discriminantNegative_never() {
        val tau = TimeToThreshold.compute(
            x = 100.0, v = 10.0, a = -5.0, theta = 350.0,
            risk = RiskDirection.RISING, tauMax = 10.0,
            sigmaA = 1.0, kappaA = 2.0,
        )
        assertEquals(NEVER, tau, "감속으로 임계 미도달 → NEVER")
    }

    /** 이미 초과(상승형): x=400 ≥ θ=350 → 0. */
    @Test
    fun alreadyExceeded_rising() {
        val tau = TimeToThreshold.compute(
            x = 400.0, v = 10.0, a = 0.0, theta = 350.0,
            risk = RiskDirection.RISING, tauMax = 10.0,
        )
        assertEquals(0.0, tau)
    }

    /** 이미 초과(하락형): x=-70 ≤ θ=-67 → 0. */
    @Test
    fun alreadyExceeded_falling() {
        val tau = TimeToThreshold.compute(
            x = -70.0, v = -3.0, a = 0.0, theta = -67.0,
            risk = RiskDirection.FALLING, tauMax = 5.0,
        )
        assertEquals(0.0, tau)
    }

    /** τ_max 캡: 완만한 램프로 τ가 τ_max를 넘으면 NEVER. x=100,v=10,θ=350 → τ=25 > τ_max=5. */
    @Test
    fun tauMaxCap() {
        val tau = TimeToThreshold.compute(
            x = 100.0, v = 10.0, a = 0.0, theta = 350.0,
            risk = RiskDirection.RISING, tauMax = 5.0,
        )
        assertEquals(NEVER, tau, "τ=25 > τ_max=5 → NEVER")
    }

    /** 역방향: 위험 반대로 움직임(개선 중). 상승형인데 v<0 → NEVER. */
    @Test
    fun reverseDirection_never() {
        val tau = TimeToThreshold.compute(
            x = 200.0, v = -30.0, a = 0.0, theta = 350.0,
            risk = RiskDirection.RISING, tauMax = 10.0,
        )
        assertEquals(NEVER, tau, "RTT 감소 중 → 임계 도달 없음")
    }

    /** 가속도 유의하지 않으면 선형 처리(a 무시). a=100이지만 σ_a 큼 → 선형식. */
    @Test
    fun insignificantAcceleration_fallsBackToLinear() {
        val tau = TimeToThreshold.compute(
            x = 100.0, v = 40.0, a = 100.0, theta = 350.0,
            risk = RiskDirection.RISING, tauMax = 10.0,
            sigmaA = 100.0, kappaA = 2.0,   // |a|=100 < 2·100=200 → 유의하지 않음 → 선형
        )
        assertTrue(abs(tau - 6.25) < 1e-9, "τ=$tau should use linear 6.25 (a ignored)")
    }
}
