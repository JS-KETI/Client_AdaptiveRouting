package dev.jsketi.adaptiverouting.estimator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * ScoreCalculator 테스트 (산출물 B §9.2). g 함수·가중치·재정규화·예측 입력.
 */
class ScoreTest {

    private val sc = ScoreCalculator()

    /** RSSI g 포화·선형. */
    @Test
    fun rssiG_saturationAndLinear() {
        assertEquals(1.0, sc.gRssi(-50.0), 1e-9)   // ≥ -55 만점
        assertEquals(0.0, sc.gRssi(-90.0), 1e-9)   // ≤ -85 바닥
        assertEquals(0.5, sc.gRssi(-70.0), 1e-9)   // 중간
    }

    /** RTT log 보간: 경계 만점/바닥, 중간은 log 스케일. */
    @Test
    fun rttG_logInterpolation() {
        assertEquals(1.0, sc.gRtt(50.0), 1e-9)
        assertEquals(0.0, sc.gRtt(600.0), 1e-9)
        // 기하평균 √(50·600)≈173.2 에서 g≈0.5
        val gMid = sc.gRtt(kotlin.math.sqrt(50.0 * 600.0))
        assertTrue(kotlin.math.abs(gMid - 0.5) < 0.02, "log 중점 g≈0.5, got $gMid")
    }

    /** loss g: 0이면 만점, ≥0.2면 바닥. */
    @Test
    fun lossG() {
        assertEquals(1.0, sc.gLoss(0.0), 1e-9)
        assertEquals(0.0, sc.gLoss(0.25), 1e-9)
    }

    /** WiFi 만점 조합 → 100 근처. */
    @Test
    fun wifiScore_allPerfect() {
        val s = sc.wifiScore(rssiPred = -50.0, rttPred = 40.0, lossP = 0.0)
        assertEquals(100, s)
    }

    /** 결측 채널 재정규화: loss 결측 시 RSSI·RTT만으로 정규화. */
    @Test
    fun missingChannel_renormalizes() {
        // RSSI 만점, RTT 만점, loss 결측 → 100 (0.4+0.4=0.8 재정규화)
        val s = sc.wifiScore(rssiPred = -50.0, rttPred = 40.0, lossP = null)
        assertEquals(100, s)
        // RSSI 바닥, RTT 만점, loss 결측 → 가중치 0.4/0.8=0.5 → 50
        val s2 = sc.wifiScore(rssiPred = -90.0, rttPred = 40.0, lossP = null)
        assertEquals(50, s2)
    }

    /** 예측 입력: 하락 중인 상태는 현재값보다 낮은 예측치로 점수 계산. */
    @Test
    fun predictLevel_extrapolates() {
        val st = KalmanState(x = -60.0, v = -3.0, a = 0.0, sigmaV = 0.5, sigmaA = 0.5)
        val pred = sc.predictLevel(st)   // -60 + (-3)*1 = -63
        assertEquals(-63.0, pred, 1e-9)
    }
}
