package dev.jsketi.adaptiverouting.data

import dev.jsketi.adaptiverouting.domain.model.DetectorLevel
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.PathQuality
import dev.jsketi.adaptiverouting.estimator.Estimator
import dev.jsketi.adaptiverouting.estimator.PathKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R3 — [RoutingDecisionAdapter.radioBackstopLevel] 이 :estimator 사유 문자열 계약에 실제로 물려 있는지
 * **실제 [Estimator](WIFI) 를 구동**해 통합 검증한다.
 *
 * 배경: radioBackstopLevel 은 reasons 리스트에서 "backstop:…RSSI…(긴급/2연속/latched)" 문자열을 파싱해
 * 라디오(RSSI) 백스톱 등급을 복원한다(F7 동결 예외·R1 cold-start 예외의 입력). estimator 쪽 사유 문자열이
 * 바뀌면 이 파싱이 조용히 빗나가 F7·R1 이 무력화된다. 이 테스트는 estimator 를 직접 구동해 그 결합을 고정한다.
 *
 * :estimator 소스는 수정하지 않는다. 실제 [Estimator.output] 의 reasons 를 그대로 radioBackstopLevel 에 넣는다.
 */
class RoutingDecisionAdapterRadioBackstopTest {

    /** radioBackstopLevel 만 호출하기 위한 최소 어댑터(서비스 미기동 — start() 호출 안 함). */
    private fun adapter(): RoutingDecisionAdapter = RoutingDecisionAdapter(
        quality = MutableStateFlow(emptyMap()),
        handlePresent = { true },
        timeoutStreaks = { emptyMap() },
        osDefaultPath = MutableStateFlow(null),
        estimatorOnSwitched = {},
        fsmDispatcher = Dispatchers.Unconfined,   // Phase 3: FSM 전용 디스패처(테스트는 Unconfined 주입).
    )

    /** 실제 WiFi Estimator 를 워밍업(정상 RSSI/RTT)시켜 초기화한다. */
    private fun warmedWifiEstimator(): Estimator {
        val est = Estimator(PathKind.WIFI)
        // 정상 신호로 워밍업(RSSI -50, RTT 30) — 이후 백스톱 사유만 주입 관찰.
        for (i in 0 until 12) {
            val now = i * 500L
            est.onRssi(-50.0, now)
            est.onRtt(30.0, now)
        }
        return est
    }

    @Test
    fun `RSSI 긴급(-73) 실사유가 radioBackstop CRITICAL 로 복원된다`() {
        val a = adapter()
        val est = warmedWifiEstimator()
        // RSSI ≤ -72 → 즉시 CRITICAL 백스톱 사유("backstop:RSSI<=-72.0(긴급)").
        est.onRssi(-73.0, 6000L)
        est.onRtt(30.0, 6000L)   // RTT 는 정상 유지(RTT계 사유 배제)
        val reasons = est.output().reasons
        assertTrue(
            "estimator 가 RSSI 긴급 백스톱 사유를 실어야 함 — 실제=$reasons",
            reasons.any { it.contains("backstop:") && it.contains("RSSI") && it.contains("긴급") },
        )
        assertEquals(DetectorLevel.CRITICAL, a.radioBackstopLevel(reasons))
    }

    @Test
    fun `RSSI 약신호 2연속(-68) 실사유가 radioBackstop DEGRADED 로 복원된다`() {
        val a = adapter()
        val est = warmedWifiEstimator()
        // -68 을 2연속 → weakStreak≥2 → DEGRADED("backstop:RSSI<=-67.0(2연속‖1s)").
        est.onRssi(-68.0, 6000L); est.onRtt(30.0, 6000L)
        est.onRssi(-68.0, 6500L); est.onRtt(30.0, 6500L)
        val reasons = est.output().reasons
        assertTrue(
            "estimator 가 RSSI 약신호(2연속) 백스톱 사유를 실어야 함 — 실제=$reasons",
            reasons.any { it.contains("backstop:") && it.contains("RSSI") && it.contains("2연속") },
        )
        assertEquals(DetectorLevel.DEGRADED, a.radioBackstopLevel(reasons))
    }

    @Test
    fun `RSSI 래치(latched) 상태 실사유가 radioBackstop DEGRADED 로 복원된다`() {
        val a = adapter()
        val est = warmedWifiEstimator()
        // 먼저 DEGRADED 발화(2연속 -68) → 래치 진입. 이후 중간대역(-65)에서도 래치로 DEGRADED 유지.
        est.onRssi(-68.0, 6000L); est.onRtt(30.0, 6000L)
        est.onRssi(-68.0, 6500L); est.onRtt(30.0, 6500L)
        // 중간대역(-67<z<-60): 약신호 추적 리셋이지만 degradedLatched 로 DEGRADED 유지("backstop:latched(hysteresis)").
        est.onRssi(-65.0, 7000L); est.onRtt(30.0, 7000L)
        val reasons = est.output().reasons
        assertTrue(
            "estimator 가 래치(hysteresis) 백스톱 사유를 실어야 함 — 실제=$reasons",
            reasons.any { it.contains("backstop:") && it.contains("latched") },
        )
        assertEquals(
            "래치된 RSSI 히스테리시스는 라디오 DEGRADED 로 인식돼야 함(F7·R1 입력)",
            DetectorLevel.DEGRADED, a.radioBackstopLevel(reasons),
        )
    }

    @Test
    fun `RTT 열화(600ms) 사유만 있을 때 radioBackstop 은 OK(라디오 아님)`() {
        val a = adapter()
        val est = warmedWifiEstimator()
        // RSSI 는 정상 유지, RTT ≥ 600 → RTT계 CRITICAL 백스톱("backstop:RTT>=600.0(심각)"). 라디오 소스 아님.
        est.onRssi(-50.0, 6000L)
        est.onRtt(700.0, 6000L)
        val reasons = est.output().reasons
        assertTrue(
            "RTT계 백스톱 사유가 있어야 함(테스트 전제) — 실제=$reasons",
            reasons.any { it.contains("backstop:") && it.contains("RTT") },
        )
        assertTrue(
            "RSSI 라디오 사유는 없어야 함 — 실제=$reasons",
            reasons.none { it.contains("backstop:") && it.contains("RSSI") },
        )
        assertEquals(
            "RTT 열화만으로는 라디오 백스톱 아님 → OK(F7 동결·R1 cold-start 시 억제 대상)",
            DetectorLevel.OK, a.radioBackstopLevel(reasons),
        )
    }

    @Test
    fun `사유 없음(정상)이면 radioBackstop OK`() {
        val a = adapter()
        assertEquals(DetectorLevel.OK, a.radioBackstopLevel(null))
        assertEquals(DetectorLevel.OK, a.radioBackstopLevel(emptyList()))
        // 실제 정상 신호 estimator 출력도 OK.
        val est = warmedWifiEstimator()
        assertEquals(DetectorLevel.OK, a.radioBackstopLevel(est.output().reasons))
    }

    /** PathQuality 를 거쳐도(어댑터 실경로) 동일 계약임을 확인(reasons 전달 경로 고정). */
    @Test
    fun `PathQuality reasons 경유 CRITICAL 복원`() {
        val a = adapter()
        val est = warmedWifiEstimator()
        est.onRssi(-73.0, 6000L); est.onRtt(30.0, 6000L)
        val out = est.output()
        val pq = PathQuality(
            level = out.level, vel = out.vel, acc = out.acc, sigmaV = out.sigmaV,
            tauToThresholdS = out.tau, score = out.score,
            detector = DetectorLevel.valueOf(out.detector.name),
            reasons = out.reasons, warmedUp = out.warmedUp,
        )
        assertEquals(NetworkPath.WIFI, NetworkPath.WIFI)
        assertEquals(DetectorLevel.CRITICAL, a.radioBackstopLevel(pq.reasons))
    }
}
