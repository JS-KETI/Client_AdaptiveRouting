package dev.jsketi.adaptiverouting.estimator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * 백스톱 검출기 경계 테스트 (산출물 B §6.3). 원시값 기준.
 */
class BackstopTest {

    // ── RSSI형 ──

    /** RSSI ≤ -72 → 즉시 CRITICAL. */
    @Test
    fun rssi_critical_immediate() {
        val b = BackstopDetector()
        val v = b.evalRssi(-72.0, 0L)
        assertEquals(DetectorLevel.CRITICAL, v.level)
    }

    /**
     * RSSI ≤ -67, 2연속 ‖ 1s 유지 → DEGRADED (F3: MoQ 의미론은 OR).
     * MoQ updateWifiHealth: weakStreak≥2 **또는** sustainedMs≥1000 → WEAK.
     * 따라서 500ms 폴에서 2번째 연속 샘플(t=500)에 streak=2로 즉시 발화한다(기존 AND 기대값 수정).
     */
    @Test
    fun rssi_weak_orDebounce_firesOnSecondSample() {
        val b = BackstopDetector()
        // 1회차 (t=0): streak=1 → 미충족
        assertEquals(DetectorLevel.OK, b.evalRssi(-68.0, 0L).level)
        // 2회차 (t=500): streak=2 → OR로 즉시 DEGRADED (1s 미경과여도)
        assertEquals(DetectorLevel.DEGRADED, b.evalRssi(-68.0, 500L).level)
    }

    /**
     * F3 보강: OR 디바운스로 발화한 뒤 약신호가 계속되면 DEGRADED가 유지된다(1s 경과 후에도).
     * (2연속 streak 경로가 폴 간격=디바운스이므로 항상 sustain 경로보다 먼저 충족된다 — 정상 동작.)
     */
    @Test
    fun rssi_weak_staysDegradedWhileWeak() {
        val b = BackstopDetector()
        assertEquals(DetectorLevel.OK, b.evalRssi(-68.0, 0L).level)         // streak=1
        assertEquals(DetectorLevel.DEGRADED, b.evalRssi(-68.0, 500L).level)  // streak=2 → 발화
        assertEquals(DetectorLevel.DEGRADED, b.evalRssi(-68.0, 1000L).level) // 계속 약신호 → 유지
    }

    /** RSSI ≥ -60 복귀 히스테리시스 → OK, 이후 약신호 카운터 리셋. */
    @Test
    fun rssi_recover_resetsHysteresis() {
        val b = BackstopDetector()
        b.evalRssi(-68.0, 0L)
        b.evalRssi(-68.0, 1000L)   // DEGRADED 도달
        // 복귀
        assertEquals(DetectorLevel.OK, b.evalRssi(-59.0, 1500L).level)
        // 다시 약신호 진입 — 카운터 리셋됐으므로 즉시 DEGRADED 아님
        assertEquals(DetectorLevel.OK, b.evalRssi(-68.0, 2000L).level)
    }

    // ── F4: DEGRADED 래치·중간 대역 처리 (MoQ "이전 상태 유지" 히스테리시스) ──

    /**
     * F4-①: -68,-68(DEGRADED 발화) → -63(중간 대역, latched 유지) → -59(복귀, OK).
     * 중간 대역(-67<z<-60)에서 즉시 OK로 풀리면 FSM 트리거가 깜빡이므로 래치로 유지한다.
     */
    @Test
    fun rssi_latch_holdsThroughMiddleBand() {
        val b = BackstopDetector()
        assertEquals(DetectorLevel.OK, b.evalRssi(-68.0, 0L).level)        // streak=1
        assertEquals(DetectorLevel.DEGRADED, b.evalRssi(-68.0, 500L).level) // streak=2 → 발화·래치
        // 중간 대역: streak 리셋되지만 래치 유지 → 여전히 DEGRADED
        val mid = b.evalRssi(-63.0, 1000L)
        assertEquals(DetectorLevel.DEGRADED, mid.level)
        assertEquals("latched(hysteresis)", mid.reason)
        // 복귀 임계 도달 → 래치 해제, OK
        assertEquals(DetectorLevel.OK, b.evalRssi(-59.0, 1500L).level)
    }

    /**
     * F4-②: 비연속(-68,-65,-68,-65 반복)에서는 streak 조건으로 발화하지 않는다.
     * 중간 대역(-65)마다 streak이 리셋되어 -68이 연속으로 세지 않으므로 streak≥2에 도달 못 함.
     * (sustain 경로는 중간 대역 리셋으로 since도 초기화되어 발화하지 않는다 — 문서 의미론.)
     */
    @Test
    fun rssi_middleBand_resetsStreak_noSpuriousFire() {
        val b = BackstopDetector()
        assertEquals(DetectorLevel.OK, b.evalRssi(-68.0, 0L).level)    // streak=1
        assertEquals(DetectorLevel.OK, b.evalRssi(-65.0, 500L).level)  // 중간 대역 → streak 리셋
        assertEquals(DetectorLevel.OK, b.evalRssi(-68.0, 1000L).level) // streak=1 (비연속)
        assertEquals(DetectorLevel.OK, b.evalRssi(-65.0, 1500L).level) // 중간 대역 → streak 리셋
        assertEquals(DetectorLevel.OK, b.evalRssi(-68.0, 2000L).level) // streak=1, 미발화
    }

    /**
     * F4-③: -73 1샘플 → CRITICAL(즉시), 다음 -65(중간 대역) → DEGRADED(latched).
     * 긴급은 래치 진입시키되, 이후 중간 대역에서는 CRITICAL이 아니라 DEGRADED로 유지된다
     * (CRITICAL은 매 샘플 ≤-72일 때만).
     */
    @Test
    fun rssi_critical_latchesToDegraded() {
        val b = BackstopDetector()
        assertEquals(DetectorLevel.CRITICAL, b.evalRssi(-73.0, 0L).level)  // 긴급 → CRITICAL·래치
        val next = b.evalRssi(-65.0, 500L)                                // 중간 대역
        assertEquals(DetectorLevel.DEGRADED, next.level)                  // 래치 → DEGRADED (CRITICAL 아님)
        assertEquals("latched(hysteresis)", next.reason)
    }

    /** F4-③보강: 긴급이 연속되면 매 샘플 CRITICAL 유지(streak도 계속 카운트). */
    @Test
    fun rssi_critical_repeatsWhileEmergency() {
        val b = BackstopDetector()
        assertEquals(DetectorLevel.CRITICAL, b.evalRssi(-73.0, 0L).level)
        assertEquals(DetectorLevel.CRITICAL, b.evalRssi(-75.0, 500L).level)
        assertEquals(DetectorLevel.CRITICAL, b.evalRssi(-73.0, 1000L).level)
    }

    // ── RTT형 ──

    /** RTT ≥ 600 → 즉시 CRITICAL. */
    @Test
    fun rtt_critical_immediate() {
        val b = BackstopDetector()
        assertEquals(DetectorLevel.CRITICAL, b.evalRtt(600.0, 0L).level)
    }

    /** RTT ≥ 350 sustain 1s → DEGRADED (그 전엔 OK). */
    @Test
    fun rtt_degraded_needsSustain() {
        val b = BackstopDetector()
        assertEquals(DetectorLevel.OK, b.evalRtt(400.0, 0L).level)
        assertEquals(DetectorLevel.OK, b.evalRtt(400.0, 500L).level)
        assertEquals(DetectorLevel.DEGRADED, b.evalRtt(400.0, 1000L).level)
    }

    /** RTT 정상 복귀 시 sustain 리셋. */
    @Test
    fun rtt_normal_resetsSustain() {
        val b = BackstopDetector()
        b.evalRtt(400.0, 0L)
        assertEquals(DetectorLevel.OK, b.evalRtt(100.0, 500L).level)   // 정상 → 리셋
        assertEquals(DetectorLevel.OK, b.evalRtt(400.0, 1000L).level)  // 다시 시작
        assertEquals(DetectorLevel.DEGRADED, b.evalRtt(400.0, 2000L).level)
    }

    // ── loss / 경로 사망 ──

    /** loss ≥ 0.3 sustain 1s → DEGRADED. */
    @Test
    fun loss_degraded_sustain() {
        val b = BackstopDetector()
        assertEquals(DetectorLevel.OK, b.evalLoss(0.35, 0L).level)
        assertEquals(DetectorLevel.DEGRADED, b.evalLoss(0.35, 1000L).level)
    }

    /** 타임아웃 streak ≥ 3 → 즉시 CRITICAL. */
    @Test
    fun timeoutStreak_critical() {
        val b = BackstopDetector()
        assertEquals(DetectorLevel.OK, b.evalTimeoutStreak(2).level)
        assertEquals(DetectorLevel.CRITICAL, b.evalTimeoutStreak(3).level)
    }
}
