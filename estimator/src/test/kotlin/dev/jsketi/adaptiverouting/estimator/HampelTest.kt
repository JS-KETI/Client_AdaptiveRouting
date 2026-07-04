package dev.jsketi.adaptiverouting.estimator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * Hampel 전처리·MAD 유틸 테스트 (산출물 B §3.4-(1)).
 */
class HampelTest {

    /** 안정 구간 후 단발 스파이크는 중앙값으로 대체되고 outlier=true. */
    @Test
    fun spike_replacedByMedian() {
        val h = HampelPrefilter(5, 3.0)
        // 창 채우기: 100 근방
        val base = doubleArrayOf(100.0, 101.0, 99.0, 100.0, 101.0)
        var last = HampelResult(0.0, false)
        for (v in base) last = h.process(v)
        // 스파이크
        val r = h.process(600.0)
        assertTrue(r.outlier, "600 spike should be flagged outlier")
        assertTrue(abs(r.filtered - 100.0) < 5.0, "replaced with median≈100, got ${r.filtered}")
    }

    /** 정상 변동은 통과(outlier=false). */
    @Test
    fun normalVariation_passesThrough() {
        val h = HampelPrefilter(5, 3.0)
        for (v in doubleArrayOf(100.0, 102.0, 98.0, 101.0, 99.0)) h.process(v)
        val r = h.process(103.0)
        assertFalse(r.outlier, "103 is within normal variation")
        assertEquals(103.0, r.filtered, 1e-9)
    }

    /** 창이 덜 차면 원값 통과. */
    @Test
    fun warmup_passesThrough() {
        val h = HampelPrefilter(5, 3.0)
        val r = h.process(500.0)
        assertFalse(r.outlier)
        assertEquals(500.0, r.filtered, 1e-9)
    }

    /** 완전 평탄(MAD=0)이면 스파이크도 원값 통과(오탐 방지). */
    @Test
    fun flatWindow_madZero_passesThrough() {
        val h = HampelPrefilter(5, 3.0)
        repeat(5) { h.process(100.0) }
        val r = h.process(200.0)
        // MAD=0 → 유보 후 원값 통과
        assertFalse(r.outlier, "flat window (MAD=0) suppresses replacement")
        assertEquals(200.0, r.filtered, 1e-9)
    }

    /** MAD·중앙값 유틸 정확성. */
    @Test
    fun madUtilities() {
        val v = doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0)
        assertEquals(3.0, median(v), 1e-9)
        assertEquals(1.0, medianAbsDev(v, 3.0), 1e-9)  // |dev|={2,1,0,1,2}→median 1
        assertEquals(4.0, medianOfLast(listOf(1.0, 2.0, 3.0, 4.0, 5.0), 3), 1e-9) // {3,4,5}→4
    }
}
