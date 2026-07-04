package dev.jsketi.adaptiverouting.estimator

import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 시나리오 통합 테스트 (산출물 B §12). seed 고정 Random(42) 합성 트레이스 구동.
 *
 * ⓐ walk-away → PREEMPTIVE가 백스톱보다 선행 발화 + 발화 시 τ ≤ τ_act
 * ⓑ 정지+노이즈 300s → PREEMPTIVE 0회
 * ⓒ RTT 램프 +40ms/s → 350 도달 전 발화
 * ⓓ RTT 단발 스파이크 3회 → 무발화
 * ⓔ 워밍업 중 무발화
 *
 * 각 tick은 nowMs = i*500 으로 시각을 주입한다(벽시계 미사용).
 */
class ScenarioIntegrationTest {

    /** 채널을 트레이스로 구동하며 첫 PREEMPTIVE / 첫 백스톱(DEGRADED↑) tick을 기록. */
    private data class RunResult(
        val firstPreemptiveTick: Int?,
        val firstPreemptiveTau: Double?,
        val firstPreemptiveLevel: Double?,
        val firstBackstopTick: Int?,
        val preemptiveCount: Int,
    )

    private fun runRssi(trace: List<Double>): RunResult {
        val ch = EstimatorChannel(ChannelConfig.rssi())
        return drive(ch, trace)
    }

    private fun runRtt(trace: List<Double>): RunResult {
        val loss = LossEstimator()
        val ch = EstimatorChannel(ChannelConfig.rtt(), loss)
        return drive(ch, trace)
    }

    private fun drive(ch: EstimatorChannel, trace: List<Double>): RunResult {
        var firstPre: Int? = null
        var firstPreTau: Double? = null
        var firstPreLevel: Double? = null
        var firstBackstop: Int? = null
        var preCount = 0
        trace.forEachIndexed { i, z ->
            val nowMs = i * SyntheticTraces.TICK_MS
            val st = ch.onSample(z, nowMs)
            // PREEMPTIVE 발화(융합 결과가 정확히 PREEMPTIVE — 백스톱이 더 심각하면 그건 백스톱)
            val fired = st.reasons.any { it.startsWith("preemptive:") }
            if (fired) {
                preCount++
                if (firstPre == null) {
                    firstPre = i; firstPreTau = st.tau; firstPreLevel = st.x
                }
            }
            // 백스톱 DEGRADED 이상 발화
            val backstopFired = st.reasons.any { it.startsWith("backstop:") } &&
                st.level.ordinal >= DetectorLevel.DEGRADED.ordinal
            if (backstopFired && firstBackstop == null) firstBackstop = i
        }
        return RunResult(firstPre, firstPreTau, firstPreLevel, firstBackstop, preCount)
    }

    /** ⓐ walk-away: PREEMPTIVE가 백스톱보다 선행, 발화 시 τ ≤ τ_act. */
    @Test
    fun scenarioA_walkAway_preemptiveLeadsBackstop() {
        // 정상 연결(16 tick) 후 -6 dB/s 하락(§1.2 -2~-8 dB/s 범위). σ=2 dB.
        // 필터 수렴(σ_v↓) 후 하락이 시작되므로 유의성 게이트가 진짜 추세를 잡는다.
        val trace = SyntheticTraces.rssiWalkAway(
            start = -55.0, slopePerSec = -6.0, sigma = 2.0, steadyTicks = 16, rampTicks = 20,
        )
        val r = runRssi(trace)

        assertNotNull(r.firstPreemptiveTick, "ⓐ PREEMPTIVE가 발화해야 함")
        assertTrue(r.firstPreemptiveTau!! <= ChannelConfig.rssi().tauAct + 1e-9,
            "ⓐ 발화 시 τ=${r.firstPreemptiveTau} ≤ τ_act=${ChannelConfig.rssi().tauAct}")
        // 백스톱보다 선행(백스톱이 아예 안 났거나, PREEMPTIVE tick이 더 이르다)
        val lead = (r.firstBackstopTick ?: Int.MAX_VALUE) - r.firstPreemptiveTick!!
        assertTrue(lead > 0,
            "ⓐ PREEMPTIVE(tick ${r.firstPreemptiveTick}) < 백스톱(tick ${r.firstBackstopTick})")
        println("ⓐ walk-away: PREEMPTIVE tick=${r.firstPreemptiveTick}(t=${r.firstPreemptiveTick!! * 0.5}s) " +
            "τ=${"%.2f".format(r.firstPreemptiveTau)} RSSI=${"%.1f".format(r.firstPreemptiveLevel)} " +
            "backstop tick=${r.firstBackstopTick} 선행=${lead * 0.5}s")
    }

    /** ⓑ 정지+노이즈 300s: PREEMPTIVE 0회 (오탐 없음). */
    @Test
    fun scenarioB_stationary_noPreemptive() {
        // -55 dBm은 관심대역(-60 이하) 밖이라 C1에서 차단 — 대역 안(-62) 정지도 함께 검증
        val trace = SyntheticTraces.rssiStationary(level = -62.0, sigma = 2.0, ticks = 600)
        val r = runRssi(trace)
        assertTrue(r.preemptiveCount == 0,
            "ⓑ 정지+노이즈 300s에서 PREEMPTIVE ${r.preemptiveCount}회 (0이어야 함)")
        println("ⓑ stationary 300s: PREEMPTIVE ${r.preemptiveCount}회 (오탐)")
    }

    /** ⓒ RTT 램프 +40ms/s: 350 도달 전 발화. */
    @Test
    fun scenarioC_rttRamp_firesBeforeThreshold() {
        // base 100, +40ms/s → 350까지 (350-100)/40=6.25s=12.5 tick. 넉넉히 40 tick.
        val trace = SyntheticTraces.rttRamp(base = 100.0, slopePerSec = 40.0, sigma = 10.0, ticks = 40)
        val r = runRtt(trace)
        assertNotNull(r.firstPreemptiveTick, "ⓒ PREEMPTIVE 발화해야 함")
        // 발화 시점 추정 RTT가 350 미만
        assertTrue(r.firstPreemptiveLevel!! < 350.0,
            "ⓒ 발화 시 x̂=${r.firstPreemptiveLevel} < 350 (임계 전)")
        // 발화 tick의 clean RTT도 350 미만(임계 실제 도달 전)
        val cleanAtFire = 100.0 + 40.0 * (r.firstPreemptiveTick!! * 0.5)
        assertTrue(cleanAtFire < 350.0,
            "ⓒ 발화 tick ${r.firstPreemptiveTick}의 실제 RTT=${cleanAtFire} < 350")
        println("ⓒ RTT ramp +40: PREEMPTIVE tick=${r.firstPreemptiveTick}(t=${r.firstPreemptiveTick!! * 0.5}s) " +
            "x̂=${"%.1f".format(r.firstPreemptiveLevel)} τ=${"%.2f".format(r.firstPreemptiveTau)} " +
            "실제RTT=${"%.0f".format(cleanAtFire)}")
    }

    /** ⓓ RTT 단발 스파이크 3회: 무발화. */
    @Test
    fun scenarioD_rttSpikes_noPreemptive() {
        val trace = SyntheticTraces.rttSpikes(base = 120.0, sigma = 10.0, ticks = 60,
            spikeAt = listOf(15, 30, 45), spikeMag = 400.0)
        val r = runRtt(trace)
        assertTrue(r.preemptiveCount == 0,
            "ⓓ 단발 스파이크 3회에서 PREEMPTIVE ${r.preemptiveCount}회 (0이어야 함)")
        println("ⓓ RTT spikes ×3: PREEMPTIVE ${r.preemptiveCount}회 (오탐)")
    }

    /** ⓔ 워밍업 중 무발화: 급락 트레이스라도 N_w tick 전엔 발화 없음. */
    @Test
    fun scenarioE_warmup_noPreemptive() {
        // steady 없이 콜드스타트부터 급락(-8 dB/s)으로 워밍업 중 조건 충족 유도
        val trace = SyntheticTraces.rssiWalkAway(
            start = -60.0, slopePerSec = -8.0, sigma = 1.0, steadyTicks = 0, rampTicks = 20,
        )
        val ch = EstimatorChannel(ChannelConfig.rssi())
        val warmupTicks = ChannelConfig.rssi().kalman.warmupTicks
        var firedDuringWarmup = 0
        trace.forEachIndexed { i, z ->
            val st = ch.onSample(z, i * SyntheticTraces.TICK_MS)
            if (i < warmupTicks && st.reasons.any { it.startsWith("preemptive:") }) firedDuringWarmup++
        }
        assertTrue(firedDuringWarmup == 0,
            "ⓔ 워밍업($warmupTicks tick) 중 PREEMPTIVE $firedDuringWarmup 회 (0이어야 함)")
        println("ⓔ warmup: 워밍업 중 발화 $firedDuringWarmup 회")
    }
}
