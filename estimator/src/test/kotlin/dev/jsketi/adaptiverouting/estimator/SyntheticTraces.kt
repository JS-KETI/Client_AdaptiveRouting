package dev.jsketi.adaptiverouting.estimator

import kotlin.random.Random

/**
 * 합성 트레이스 생성기 (산출물 B §12.1). 시나리오 통합 테스트용.
 *
 * seed 고정 Random(42)로 재현 가능한 노이즈를 생성한다. 벽시계 미사용 — tick 인덱스로 시각 산출.
 * T = 0.5 s, nowMs = tickIndex * 500.
 */
object SyntheticTraces {

    const val TICK_MS = 500L

    /** 가우시안 노이즈 1건 (Box–Muller). */
    private fun gaussian(rng: Random, sigma: Double): Double {
        val u1 = rng.nextDouble().coerceIn(1e-12, 1.0)
        val u2 = rng.nextDouble()
        val z = kotlin.math.sqrt(-2.0 * kotlin.math.ln(u1)) *
            kotlin.math.cos(2.0 * Math.PI * u2)
        return z * sigma
    }

    /**
     * ⓐ walk-away: 정상 연결(steady) 구간 후 start에서 slope 등속 하락 (§11.3-(a)).
     *
     * 현실 시나리오는 "이미 연결된 폰이 걷기 시작"이므로 필터가 이미 수렴한 상태에서 하락이 시작된다.
     * 따라서 하락 전에 steadyTicks 만큼 start 근방 정상 구간을 두어 워밍업·수렴을 마친다.
     * (walk-away 이탈 시점을 인덱스 offset = steadyTicks 로 반환하려면 walkAwayStart 참고.)
     *
     * @param start 이탈 시작(=steady 레벨) RSSI (dBm).
     * @param slopePerSec 초당 변화(음수=하락).
     * @param steadyTicks 하락 전 정상 구간 tick 수(워밍업+수렴용).
     * @param rampTicks 하락 구간 tick 수.
     */
    fun rssiWalkAway(
        start: Double = -55.0,
        slopePerSec: Double = -3.0,
        sigma: Double = 2.0,
        steadyTicks: Int = 16,
        rampTicks: Int = 24,
        seed: Int = 42,
    ): List<Double> {
        val rng = Random(seed)
        val dtPerTick = TICK_MS / 1000.0
        val out = ArrayList<Double>(steadyTicks + rampTicks)
        repeat(steadyTicks) { out.add(start + gaussian(rng, sigma)) }
        for (i in 0 until rampTicks) {
            val clean = start + slopePerSec * (i * dtPerTick)
            out.add(clean + gaussian(rng, sigma))
        }
        return out
    }

    /** ⓐ walk-away 이탈 시작 tick 인덱스(steadyTicks). 리드타임 기준점. */
    fun walkAwayStartTick(steadyTicks: Int = 16): Int = steadyTicks

    /** ⓑ 정지 + 노이즈: RSSI가 level 고정, σ 노이즈만. 오탐 측정용. */
    fun rssiStationary(
        level: Double = -55.0,
        sigma: Double = 2.0,
        ticks: Int = 600,   // 300 s
        seed: Int = 42,
    ): List<Double> {
        val rng = Random(seed)
        return (0 until ticks).map { level + gaussian(rng, sigma) }
    }

    /**
     * ⓒ RTT 램프: base에서 slope ms/s 등속 상승, σ 지터.
     */
    fun rttRamp(
        base: Double = 100.0,
        slopePerSec: Double = 40.0,
        sigma: Double = 10.0,
        ticks: Int = 40,
        seed: Int = 42,
    ): List<Double> {
        val rng = Random(seed)
        val dtPerTick = TICK_MS / 1000.0
        return (0 until ticks).map { i ->
            val clean = base + slopePerSec * (i * dtPerTick)
            (clean + gaussian(rng, sigma)).coerceAtLeast(1.0)
        }
    }

    /**
     * ⓓ RTT 스파이크: base 정상 + σ 지터에 단발 스파이크 3회 삽입.
     * @param spikeAt 스파이크 tick 인덱스들. @param spikeMag 스파이크 크기(ms).
     */
    fun rttSpikes(
        base: Double = 120.0,
        sigma: Double = 10.0,
        ticks: Int = 60,
        spikeAt: List<Int> = listOf(15, 30, 45),
        spikeMag: Double = 400.0,
        seed: Int = 42,
    ): List<Double> {
        val rng = Random(seed)
        return (0 until ticks).map { i ->
            var v = base + gaussian(rng, sigma)
            if (i in spikeAt) v += spikeMag
            v.coerceAtLeast(1.0)
        }
    }
}
