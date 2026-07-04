package dev.jsketi.adaptiverouting.estimator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * LossEstimator 테스트 (산출물 B §8). EWMA · Wilson · streak.
 */
class LossEstimatorTest {

    /** EWMA α=0.1: 모두 손실이면 p̂ 점진 상승, 첫 샘플은 시드. */
    @Test
    fun ewma_seedAndGrow() {
        val le = LossEstimator()
        le.add(true)
        assertEquals(1.0, le.ewma(), 1e-9)   // 첫 샘플 시드
        le.reset()
        le.add(false)
        assertEquals(0.0, le.ewma(), 1e-9)
        le.add(true)   // 0.1*1 + 0.9*0 = 0.1
        assertEquals(0.1, le.ewma(), 1e-9)
    }

    /** Wilson 상한은 관측 비율보다 크거나 같다(소표본 과신 방지). */
    @Test
    fun wilson_upperBoundsObserved() {
        val le = LossEstimator()
        // 창 10개 중 2개 손실 → 관측 0.2
        repeat(8) { le.add(false) }
        repeat(2) { le.add(true) }
        assertEquals(0.2, le.windowRate(), 1e-9)
        assertTrue(le.wilsonUpper() > le.windowRate(), "Wilson상한 ${le.wilsonUpper()} > 관측 0.2")
    }

    /** triggerValue = min(p̂, Wilson상한). */
    @Test
    fun triggerValue_isMin() {
        val le = LossEstimator()
        repeat(5) { le.add(true) }   // EWMA 상승, 창도 손실 위주
        val tv = le.triggerValue()
        assertTrue(tv <= le.ewma() + 1e-9)
        assertTrue(tv <= le.wilsonUpper() + 1e-9)
    }

    /** 연속 타임아웃 streak: 손실 연속이면 증가, 성공에 리셋. 경로 사망은 ≥3. */
    @Test
    fun timeoutStreak_pathDeath() {
        val le = LossEstimator()
        le.add(true); le.add(true)
        assertEquals(2, le.timeoutStreak)
        assertTrue(!le.isPathDead())
        le.add(true)
        assertEquals(3, le.timeoutStreak)
        assertTrue(le.isPathDead())
        le.add(false)   // 성공 → 리셋
        assertEquals(0, le.timeoutStreak)
        assertTrue(!le.isPathDead())
    }
}
