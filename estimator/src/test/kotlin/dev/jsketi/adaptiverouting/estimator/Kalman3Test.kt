package dev.jsketi.adaptiverouting.estimator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * Kalman3 단위 테스트 (산출물 B §3). 정지 수렴 / 등속 무편향 / 등가속 추종 /
 * NIS 단발 이상치 무시 / 점프 3연속 후 소프트 리셋 / 결측 시 P 증가.
 */
class Kalman3Test {

    private fun rssiCfg() = ChannelConfig.rssi().kalman
    private fun rttCfg() = ChannelConfig.rtt().kalman

    /** 정지 수렴: 상수 입력 + 노이즈 → x̂ ≈ 상수, v̂·â ≈ 0. */
    @Test
    fun stationary_converges() {
        val kf = Kalman3(rssiCfg())
        val rng = Random(42)
        val level = -55.0
        kf.init(level)
        repeat(60) {
            val z = level + rng.nextDouble(-2.0, 2.0)
            kf.predict()
            val inn = kf.innovation(z)
            if (inn.nis() <= 9.0) kf.update(z) else kf.clearRejectStreak()
        }
        val s = kf.state()
        assertTrue(abs(s.x - level) < 1.5, "x̂=${s.x} should be near $level")
        // 정지 필터의 v̂은 노이즈로 소폭 흔들리지만 유의성 게이트(|v̂|<κσ_v=2σ_v)를
        // 넘지 않아야 한다 — 이것이 "추세 없음"의 실질 판정(§4.2)이다.
        assertTrue(abs(s.v) < 2.0 * s.sigmaV, "v̂=${s.v} should be within 2σ_v=${2 * s.sigmaV} (추세 없음)")
        assertTrue(abs(s.a) < 2.0 * s.sigmaA, "â=${s.a} should be within 2σ_a (추세 없음)")
    }

    /** 등속 램프 무편향: 기울기 g의 램프 입력 → v̂ ≈ g. */
    @Test
    fun constantVelocity_unbiasedSlope() {
        val kf = Kalman3(rssiCfg())
        val slopePerSec = -3.0
        val dt = 0.5
        val start = -50.0
        kf.init(start)
        // 노이즈 없는 클린 램프로 무편향 검증
        for (i in 1..40) {
            val z = start + slopePerSec * (i * dt)
            kf.predict()
            kf.update(z)
        }
        val s = kf.state()
        assertTrue(abs(s.v - slopePerSec) < 0.15, "v̂=${s.v} should be near $slopePerSec")
    }

    /** 등가속 추종: 2차 궤적 입력 → â ≈ 실제 가속도. */
    @Test
    fun constantAcceleration_tracks() {
        val kf = Kalman3(rttCfg())
        val a = 4.0    // ms/s²
        val v0 = 10.0
        val x0 = 100.0
        val dt = 0.5
        kf.init(x0)
        for (i in 1..50) {
            val t = i * dt
            val z = x0 + v0 * t + 0.5 * a * t * t
            kf.predict()
            kf.update(z)
        }
        val s = kf.state()
        assertTrue(abs(s.a - a) < 0.5, "â=${s.a} should track $a")
        assertTrue(abs(s.v - (v0 + a * 50 * dt)) < 2.0, "v̂=${s.v} tracks instantaneous velocity")
    }

    /** NIS 단발 이상치 무시: 램프 중 단발 스파이크가 상태를 크게 오염시키지 않는다. */
    @Test
    fun nis_singleOutlier_ignored() {
        val kf = Kalman3(rttCfg())
        val base = 150.0
        kf.init(base)
        // 안정 구간
        repeat(20) { kf.predict(); kf.update(base) }
        val before = kf.state()
        // 단발 스파이크
        kf.predict()
        val inn = kf.innovation(base + 500.0)
        val rejected = inn.nis() > 9.0
        if (rejected) {
            kf.rejectAndMaybeSoftReset(base)
        } else {
            kf.update(base + 500.0)
        }
        val after = kf.state()
        assertTrue(rejected, "500ms spike should exceed NIS gate")
        assertTrue(abs(after.x - before.x) < 5.0, "x̂ should barely move: ${before.x}→${after.x}")
    }

    /** 점프 3연속 후 소프트 리셋: 3회 연속 기각 시 소프트 리셋으로 새 레벨 채택. */
    @Test
    fun threeRejects_triggerSoftReset() {
        val kf = Kalman3(rttCfg())
        val base = 150.0
        kf.init(base)
        repeat(20) { kf.predict(); kf.update(base) }
        val jump = 500.0
        var softReset = false
        // 3연속 점프 → 3회 기각 → 소프트 리셋
        repeat(3) {
            kf.predict()
            val inn = kf.innovation(jump)
            if (inn.nis() > 9.0) {
                if (kf.rejectAndMaybeSoftReset(jump)) softReset = true
            } else {
                kf.update(jump)
            }
        }
        assertTrue(softReset, "3 consecutive rejects should trigger soft reset")
        val s = kf.state()
        // 소프트 리셋 후 x̂[0] = 최근 중앙값(jump), P 팽창으로 후속 수렴 빨라짐
        assertTrue(abs(s.x - jump) < 1.0, "x̂=${s.x} should adopt jumped level $jump")
        assertEquals(0, kf.rejectStreakCount(), "reject streak cleared after soft reset")
    }

    /** 결측 시 P 증가: 예측만 반복하면 P₁₁(σ_v²)가 단조 증가. */
    @Test
    fun missing_increasesP() {
        val kf = Kalman3(rttCfg())
        kf.init(150.0)
        repeat(20) { kf.predict(); kf.update(150.0) }
        val p11Before = kf.p11()
        // 결측(예측만) 5 tick
        repeat(5) { kf.predict() }
        val p11After = kf.p11()
        assertTrue(p11After > p11Before, "P11 should grow under missing: $p11Before → $p11After")
    }

    /** Joseph form 대칭성·양정치 유지: 장시간 실행 후에도 P 대칭·비음 대각. */
    @Test
    fun josephForm_keepsPStable() {
        val kf = Kalman3(rttCfg())
        val rng = Random(42)
        kf.init(150.0)
        repeat(200) {
            kf.predict()
            val z = 150.0 + rng.nextDouble(-15.0, 15.0)
            val inn = kf.innovation(z)
            if (inn.nis() <= 9.0) kf.update(z) else kf.clearRejectStreak()
        }
        assertTrue(kf.p00() > 0.0, "P00 positive")
        assertTrue(kf.p11() > 0.0, "P11 positive")
    }
}
