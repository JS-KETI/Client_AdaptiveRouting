package dev.jsketi.adaptiverouting.estimator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Estimator 파사드·PathAggregator 통합 테스트 (산출물 B §9, 산출물 A §5).
 */
class EstimatorFacadeTest {

    // ── F1: RSRP는 RSSI 백스톱으로 라우팅되지 않는다(§6.3 표에 RSRP 백스톱 없음) ──

    /**
     * F1: RSRP 채널에 -95~-105 램프를 먹여도 backstop 사유의 CRITICAL/DEGRADED가 발생하지 않는다.
     * (기존엔 RSRP가 evalRssi로 라우팅돼 -72/-67 임계에 걸려 셀 경로가 상시 CRITICAL이었음.)
     * PREEMPTIVE는 예측 조건 충족 시 가능하므로 backstop: 접두 사유만 검사한다.
     */
    @Test
    fun rsrpChannel_neverBackstopCriticalOrDegraded() {
        val ch = EstimatorChannel(ChannelConfig.rsrp())
        // -95 → -105 하강 램프(RSRP 통상값). RSSI 긴급(-72)·약신호(-67) 임계 아래를 관통.
        for (i in 0 until 30) {
            val z = -95.0 - i * (10.0 / 30.0)   // -95 ~ -105
            val st = ch.onSample(z, i * 3000L)   // 셀 tick 3s
            val backstopFired = st.reasons.any { it.startsWith("backstop:") }
            assertFalse(backstopFired,
                "RSRP는 백스톱 사유가 없어야 함 (tick $i, z=$z, reasons=${st.reasons})")
            assertTrue(
                st.level == DetectorLevel.OK || st.level == DetectorLevel.PREEMPTIVE,
                "RSRP level은 OK 또는 PREEMPTIVE만 (tick $i, level=${st.level})",
            )
        }
    }

    /** WiFi 경로: 좋은 신호에서 높은 점수, 워밍업 후 OK. */
    @Test
    fun wifiPath_goodSignal_highScore() {
        val est = Estimator(PathKind.WIFI)
        for (i in 0 until 20) {
            val now = i * 500L
            est.onRssi(-50.0, now)
            est.onRtt(30.0, now)
        }
        val out = est.output()
        assertEquals(PathKind.WIFI, out.path)
        assertTrue(out.warmedUp, "워밍업 완료되어야 함")
        assertEquals(DetectorLevel.OK, out.detector, "좋은 신호는 OK")
        assertTrue(out.score >= 90, "좋은 신호 점수 ${out.score} ≥ 90")
    }

    /** 최고 심각도 융합: 한 채널 CRITICAL이면 경로도 CRITICAL. */
    @Test
    fun fusion_maxSeverity() {
        val est = Estimator(PathKind.WIFI)
        for (i in 0 until 20) {
            val now = i * 500L
            est.onRssi(-50.0, now)      // RSSI는 좋음
            est.onRtt(700.0, now)       // RTT ≥ 600 → CRITICAL 백스톱
        }
        val out = est.output()
        assertEquals(DetectorLevel.CRITICAL, out.detector, "RTT CRITICAL이 경로로 융합")
    }

    /** 프로브 타임아웃 3연속 → 경로 사망 CRITICAL. */
    @Test
    fun probeTimeout_pathDeath() {
        val est = Estimator(PathKind.WIFI)
        for (i in 0 until 15) est.onRtt(50.0, i * 500L)   // 워밍업·정상
        // 3연속 타임아웃
        var now = 15 * 500L
        est.onRttTimeout(now); now += 500
        est.onRttTimeout(now); now += 500
        est.onRttTimeout(now)
        val out = est.output()
        assertEquals(DetectorLevel.CRITICAL, out.detector, "타임아웃 3연속 → 경로 사망")
    }

    // ── F2: 미초기화 채널이 점수에 만점 기여하지 않도록 결측 재정규화(§9.2) ──

    /**
     * F2: 샘플을 하나도 넣지 않은 Estimator(WIFI)의 score == 0.
     * (기존엔 RSSI·RTT Kalman 상태가 [0,0,0]이라 gRssi(0)=gRtt(0)=1.0 → 측정 없는 경로가 ~100.)
     * 모든 채널 미초기화 + loss 관측 0건 → 재정규화 항이 비어 combine()이 0을 반환.
     */
    @Test
    fun noSamples_scoreIsZero() {
        val est = Estimator(PathKind.WIFI)
        val out = est.output()
        assertEquals(0, out.score, "측정 없는 경로 점수는 0이어야 함(만점 오염 금지)")
    }

    /**
     * F2: RSSI만 넣은 경우 RSSI 가중치만으로 재정규화된 점수인지 확인.
     * RSSI=-70 정상 유지 → gRssi(-70)=0.5. RTT 미초기화·loss 관측 0건 → 결측 → RSSI(w=0.4)만 잔존,
     * 재정규화되어 score = 100·0.5 = 50. (RTT/loss가 만점 기여했다면 50보다 커진다.)
     */
    @Test
    fun onlyRssi_renormalizesToRssiWeight() {
        val est = Estimator(PathKind.WIFI)
        for (i in 0 until 20) est.onRssi(-70.0, i * 500L)   // 정상 유지 → v≈0, 예측 x̂≈-70
        val out = est.output()
        assertEquals(50, out.score, "RSSI만 관측 시 gRssi(-70)=0.5로 재정규화된 50점")
    }
}
