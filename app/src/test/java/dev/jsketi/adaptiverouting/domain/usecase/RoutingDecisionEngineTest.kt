package dev.jsketi.adaptiverouting.domain.usecase

import dev.jsketi.adaptiverouting.domain.model.DetectorLevel
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decision FSM 코어 유닛 테스트 (산출물 A §6, 지침 §4 필수 시나리오 ①~⑨).
 *
 * FSM 은 순수 코어라 **시각 주입**으로 결정론적이다. 각 테스트는 nowMs 를 명시적으로 진행시켜
 * 디바운스·sustain·holdoff·lockout 타이밍을 재현한다. switchExecutor 를 제어해 전환 성공/실패를
 * 시뮬레이션한다(Phase 2: 실제 전환 없음).
 *
 * 헬퍼: [okSnap]/[snap] 으로 경로 스냅샷을, [tick] 으로 한 tick 입력을 구성한다.
 */
class RoutingDecisionEngineTest {

    // 기본 파라미터(설계 검증값). 테스트는 이 값 기준으로 시각을 진행한다.
    private val cfg = FsmConfig()

    private fun snap(
        detector: DetectorLevel = DetectorLevel.OK,
        score: Int = 70,
        warmedUp: Boolean = true,
        tau: Double? = null,
        handle: Boolean = true,
        streak: Int = 0,
        radioBackstop: DetectorLevel = DetectorLevel.OK,
    ) = PathSnapshot(detector, score, warmedUp, tau, handle, streak, radioBackstop)

    private fun input(
        now: Long,
        wifi: PathSnapshot,
        cell: PathSnapshot,
        osDefault: NetworkPath? = null,
    ) = FsmInput(now, wifi, cell, osDefault)

    /** WIFI_ACTIVE 정상상태로 엔진을 진입시킨다(INIT tick 1회). */
    private fun engineOnWifi(
        onSwitched: (Long) -> Unit = {},
        exec: (SwitchDecision) -> Boolean = { true },
    ): RoutingDecisionEngine {
        val e = RoutingDecisionEngine(cfg, onSwitched, exec)
        e.onTick(input(0L, snap(), snap()))   // INIT → WIFI_ACTIVE
        assertEquals(FsmPhase.WIFI_ACTIVE, e.state().phase)
        assertEquals(NetworkPath.WIFI, e.state().activePath)
        return e
    }

    // ────────────────────────── ① CRITICAL 즉시 결정 ──────────────────────────

    @Test
    fun `시나리오1 - CRITICAL 은 디바운스 없이 즉시 전환 결정`() {
        val e = engineOnWifi()
        // WiFi CRITICAL, cell 핸들 존재 → 같은 tick 즉시 결정(디바운스 0).
        val d = e.onTick(input(1000L, wifi = snap(DetectorLevel.CRITICAL, score = 10), cell = snap(score = 60)))
        assertNotNull("CRITICAL 은 즉시 결정해야 함", d)
        assertEquals(SwitchTrigger.CRITICAL, d!!.trigger)
        assertEquals(NetworkPath.CELLULAR, d.target)
        assertTrue("Phase 2 는 dryRun", d.dryRun)
        assertEquals(FsmPhase.CELL_ACTIVE, e.state().phase)   // 가상 성공 → CELL_ACTIVE
    }

    @Test
    fun `시나리오1b - CRITICAL 이나 cell 핸들 없으면 잔류`() {
        val e = engineOnWifi()
        val d = e.onTick(input(1000L, wifi = snap(DetectorLevel.CRITICAL, score = 10), cell = snap(handle = false)))
        assertNull("갈 곳 없으면 전환 안 함", d)
        assertEquals(FsmPhase.WIFI_ACTIVE, e.state().phase)   // 잔류
    }

    // ────────────────────────── ② DEGRADED 200ms 디바운스 + S_floor 거부 ──────────────────────────

    @Test
    fun `시나리오2 - DEGRADED 는 200ms 디바운스 후 전환`() {
        val e = engineOnWifi()
        // t=1000: DEGRADED 시작 — 디바운스 미충족(후보만).
        val d0 = e.onTick(input(1000L, wifi = snap(DetectorLevel.DEGRADED, score = 20), cell = snap(score = 60)))
        assertNull("디바운스 전에는 결정 없음", d0)
        // t=1100: 아직 200ms 미만.
        val d1 = e.onTick(input(1100L, wifi = snap(DetectorLevel.DEGRADED, score = 20), cell = snap(score = 60)))
        assertNull(d1)
        // t=1200: 200ms 경과 → 전환.
        val d2 = e.onTick(input(1200L, wifi = snap(DetectorLevel.DEGRADED, score = 20), cell = snap(score = 60)))
        assertNotNull("200ms 경과 후 전환", d2)
        assertEquals(SwitchTrigger.DEGRADED, d2!!.trigger)
    }

    @Test
    fun `시나리오2b - DEGRADED 라도 S_cell 이 S_floor 미만이면 거부`() {
        val e = engineOnWifi()
        // cell 점수 25 < S_floor(30) → 디바운스 충족해도 거부.
        e.onTick(input(1000L, wifi = snap(DetectorLevel.DEGRADED, score = 20), cell = snap(score = 25)))
        val d = e.onTick(input(1300L, wifi = snap(DetectorLevel.DEGRADED, score = 20), cell = snap(score = 25)))
        assertNull("S_cell<S_floor 거부", d)
        assertEquals(FsmPhase.WIFI_ACTIVE, e.state().phase)
    }

    // ────────────────────────── ③ PREEMPTIVE 가드 (S_cell>S_wifi 불충족 거부) ──────────────────────────

    @Test
    fun `시나리오3 - PREEMPTIVE 는 S_cell 이 S_wifi 초과하지 않으면 거부`() {
        val e = engineOnWifi()
        // WiFi PREEMPTIVE, 하지만 S_cell(50) ≤ S_wifi(55) → 거부.
        e.onTick(input(1000L, wifi = snap(DetectorLevel.PREEMPTIVE, score = 55, tau = 1.2), cell = snap(score = 50)))
        val d = e.onTick(input(1300L, wifi = snap(DetectorLevel.PREEMPTIVE, score = 55, tau = 1.2), cell = snap(score = 50)))
        assertNull("S_cell>S_wifi 불충족 거부", d)
        assertEquals(FsmPhase.WIFI_ACTIVE, e.state().phase)
    }

    @Test
    fun `시나리오3b - PREEMPTIVE 가드 충족(S_cell 우위 + floor) 200ms 후 전환`() {
        val e = engineOnWifi()
        e.onTick(input(1000L, wifi = snap(DetectorLevel.PREEMPTIVE, score = 40, tau = 1.2), cell = snap(score = 70)))
        val d = e.onTick(input(1300L, wifi = snap(DetectorLevel.PREEMPTIVE, score = 40, tau = 1.2), cell = snap(score = 70)))
        assertNotNull(d)
        assertEquals(SwitchTrigger.PREEMPTIVE, d!!.trigger)
        assertEquals(1.2, d.tau!!, 1e-9)
    }

    // ────────────────────────── ④ L2 H·D 충족 전환 ──────────────────────────

    @Test
    fun `시나리오4 - L2 점수차 H 이상이 D(5s) 지속되면 전환`() {
        val e = engineOnWifi()
        // WiFi OK 이지만 cell 점수가 H(15) 이상 우위. detector 는 OK(백스톱/예측 미발화).
        val w = snap(DetectorLevel.OK, score = 50)
        val c = snap(DetectorLevel.OK, score = 70)   // ΔS = 20 ≥ H(15)
        e.onTick(input(1000L, w, c))   // 후보 시작
        // 4.9s 경과 — 아직 D 미충족.
        assertNull(e.onTick(input(5800L, w, c)))
        // 5s 경과 → 전환.
        val d = e.onTick(input(6100L, w, c))
        assertNotNull("D(5s) 지속 후 L2 전환", d)
        assertEquals(SwitchTrigger.L2_SCORE, d!!.trigger)
        assertEquals(NetworkPath.CELLULAR, d.target)
    }

    // ────────────────────────── ⑤ 복귀 7s sustain 중 1s 실패 → 리셋 후 재시도 성공(고착 없음) ──────────────────────────

    @Test
    fun `시나리오5 - 복귀 sustain 중 단발 실패는 리셋 후 재시도로 결국 복귀(영구 고착 없음)`() {
        // 셀에서 시작(WiFi 없음) → CELL_ACTIVE.
        val e = RoutingDecisionEngine(cfg)
        e.onTick(input(0L, wifi = snap(handle = false), cell = snap()))
        assertEquals(FsmPhase.CELL_ACTIVE, e.state().phase)

        // 복귀 all-clear 조건: wifi 핸들 + wifi OK + ΔS(S_wifi-S_cell)≥H. holdoff 는 flee 없었으니 0.
        // WiFi score 70 은 우위(ΔS 20≥H)지만 fastReturnScore(80) 미만 → 보수 게이트만 태운다(fast-return 회피).
        val w = snap(DetectorLevel.OK, score = 70)   // WiFi 우위(단, 결정적 아님 → 보수 경로)
        val c = snap(DetectorLevel.OK, score = 50)
        var t = 1000L
        // 3s 디바운스 + 7s sustain = 총 10s 연속 필요. 중간에 단발 실패를 넣어 리셋을 유발.
        // 우선 5s 진행(디바운스 통과 + sustain 일부).
        e.onTick(input(t, w, c)); t += 500       // debounce 시작
        while (t <= 6000L) { e.onTick(input(t, w, c)); t += 500 }   // 진행 중
        assertEquals("아직 복귀 전", FsmPhase.CELL_ACTIVE, e.state().phase)
        // 단발 실패(wifi 순간 DEGRADED) — sustain·debounce 리셋.
        assertNull(e.onTick(input(t, wifi = snap(DetectorLevel.DEGRADED, score = 80), cell = c))); t += 500
        // 다시 all-clear 로 복귀 — 이번엔 리셋된 지점부터 다시 3s+7s 채워야 함.
        val startAgain = t
        var switched: SwitchDecision? = null
        while (t <= startAgain + 11_000L) {
            val d = e.onTick(input(t, w, c))
            if (d != null) { switched = d; break }
            t += 500
        }
        assertNotNull("리셋 후 재시도로 결국 복귀(고착 없음)", switched)
        assertEquals(SwitchTrigger.WIFI_RETURN, switched!!.trigger)
        assertEquals(NetworkPath.WIFI, switched.target)
    }

    // ────────────────────────── ⑥ 30s holdoff 차단 ──────────────────────────

    @Test
    fun `시나리오6 - WiFi flee 직후 30s holdoff 동안은 복귀 차단`() {
        val e = engineOnWifi()
        // WiFi DEGRADED 로 셀 flee(200ms 디바운스). 이 전환이 holdoff 를 건다.
        e.onTick(input(1000L, wifi = snap(DetectorLevel.DEGRADED, score = 20), cell = snap(score = 70)))
        val flee = e.onTick(input(1300L, wifi = snap(DetectorLevel.DEGRADED, score = 20), cell = snap(score = 70)))
        assertNotNull(flee)
        assertEquals(FsmPhase.CELL_ACTIVE, e.state().phase)
        val fleeAt = 1300L

        // 전환 직후 억제창(3s) + holdoff(30s). WiFi 가 회복해도 holdoff 내에는 복귀 금지.
        // score 70 은 fastReturnScore(80) 미만이라 fast-return 비대상 → 보수 게이트가 holdoff 로 차단하는지 검증.
        // (decisive WiFi 의 holdoff 우회는 별도 fast-return 테스트에서 확인.)
        val w = snap(DetectorLevel.OK, score = 70)
        val c = snap(DetectorLevel.OK, score = 40)
        var t = fleeAt + 3500L   // 억제창 지난 뒤부터
        var returned: SwitchDecision? = null
        // holdoff 종료(=fleeAt+30s) 이전까지는 복귀가 없어야 함.
        while (t < fleeAt + cfg.fleeHoldoffMs) {
            val d = e.onTick(input(t, w, c))
            if (d != null) returned = d
            t += 500
        }
        assertNull("holdoff 내 복귀 차단", returned)
        assertEquals(FsmPhase.CELL_ACTIVE, e.state().phase)

        // holdoff 종료 후 3s+7s 채우면 복귀.
        var switched: SwitchDecision? = null
        val startAfter = fleeAt + cfg.fleeHoldoffMs
        t = startAfter
        while (t <= startAfter + 11_000L) {
            val d = e.onTick(input(t, w, c))
            if (d != null) { switched = d; break }
            t += 500
        }
        assertNotNull("holdoff 종료 후에는 복귀 가능", switched)
        assertEquals(SwitchTrigger.WIFI_RETURN, switched!!.trigger)
    }

    // ────────────────────────── ⑦ F7 동결·해제 ──────────────────────────

    @Test
    fun `시나리오7 - 양경로 동시 타임아웃 streak3 이면 PREEMPTIVE 동결, 한쪽 회복 시 해제`() {
        val e = engineOnWifi()
        // 두 경로 streak≥3 → 동결. WiFi PREEMPTIVE 여도 전환 금지(라디오 백스톱만 유효).
        val d = e.onTick(
            input(
                1000L,
                wifi = snap(DetectorLevel.PREEMPTIVE, score = 40, tau = 1.0, streak = 3),
                cell = snap(score = 70, streak = 3),
            ),
        )
        // 디바운스 전이라 어차피 null 이므로, 200ms 더 진행해도 동결로 계속 null 이어야 한다.
        val d2 = e.onTick(
            input(
                1300L,
                wifi = snap(DetectorLevel.PREEMPTIVE, score = 40, tau = 1.0, streak = 3),
                cell = snap(score = 70, streak = 3),
            ),
        )
        assertNull("동결 중 PREEMPTIVE 는 발화 안 함", d)
        assertNull("동결 중 PREEMPTIVE 는 발화 안 함", d2)
        assertTrue("F7 동결 상태", e.state().frozen)

        // 한쪽(cell) 프로브 성공 → streak 0 → 해제. 이제 PREEMPTIVE 재개.
        e.onTick(input(1500L, wifi = snap(DetectorLevel.PREEMPTIVE, score = 40, tau = 1.0, streak = 4), cell = snap(score = 70, streak = 0)))
        assertTrue("해제됨", !e.state().frozen)
        // 해제 후 200ms 디바운스 채워 전환 확인.
        e.onTick(input(1600L, wifi = snap(DetectorLevel.PREEMPTIVE, score = 40, tau = 1.0, streak = 4), cell = snap(score = 70, streak = 0)))
        val d3 = e.onTick(input(1900L, wifi = snap(DetectorLevel.PREEMPTIVE, score = 40, tau = 1.0, streak = 4), cell = snap(score = 70, streak = 0)))
        assertNotNull("해제 후 PREEMPTIVE 재개", d3)
        assertEquals(SwitchTrigger.PREEMPTIVE, d3!!.trigger)
    }

    @Test
    fun `시나리오7b - 동결 중에도 RSSI 라디오 CRITICAL 백스톱은 유효`() {
        val e = engineOnWifi()
        // 동결(양 streak≥3)이지만 WiFi 가 RSSI 라디오 백스톱 CRITICAL(≤-72) → 즉시 전환 허용(§A12 "라디오 백스톱만 유효").
        val d = e.onTick(
            input(
                1000L,
                wifi = snap(DetectorLevel.CRITICAL, score = 10, streak = 3, radioBackstop = DetectorLevel.CRITICAL),
                cell = snap(score = 60, streak = 3),
            ),
        )
        assertNotNull("동결 중에도 RSSI 라디오 CRITICAL 은 유효", d)
        assertEquals(SwitchTrigger.CRITICAL, d!!.trigger)
    }

    @Test
    fun `시나리오7c - 동결 중 RTT 경로사망 CRITICAL(라디오 아님)은 억제`() {
        val e = engineOnWifi()
        // 동결 상태에서 융합 detector 는 CRITICAL(RTT 경로사망)이지만 radioBackstop=OK(RSSI 정상).
        // → 라디오 소스가 아니므로 전환 억제(F7: 라디오 백스톱만 유효). 무의미한 셀 전환 방지.
        val d = e.onTick(
            input(
                1000L,
                wifi = snap(DetectorLevel.CRITICAL, score = 10, streak = 3, radioBackstop = DetectorLevel.OK),
                cell = snap(score = 60, streak = 3),
            ),
        )
        val d2 = e.onTick(
            input(
                1300L,
                wifi = snap(DetectorLevel.CRITICAL, score = 10, streak = 3, radioBackstop = DetectorLevel.OK),
                cell = snap(score = 60, streak = 3),
            ),
        )
        assertNull("동결 중 RTT 경로사망 CRITICAL 은 억제", d)
        assertNull("동결 중 RTT 경로사망 CRITICAL 은 억제", d2)
        assertTrue(e.state().frozen)
        assertEquals(FsmPhase.WIFI_ACTIVE, e.state().phase)
    }

    // ────────────────────────── ⑧ MANUAL failover ──────────────────────────

    @Test
    fun `시나리오8 - MANUAL 은 트리거를 무시하고 지정 경로 유지, 핸들 소실 시 failover`() {
        val e = engineOnWifi()
        // MANUAL WiFi 고정.
        e.setMode(Mode.Manual(NetworkPath.WIFI, autoFailover = true), 1000L)
        assertTrue(e.state().manual)

        // WiFi DEGRADED 여도 MANUAL 이라 전환 안 함(트리거 정지).
        val d0 = e.onTick(input(1500L, wifi = snap(DetectorLevel.DEGRADED, score = 20), cell = snap(score = 90)))
        assertNull("MANUAL 은 트리거 무시", d0)
        assertEquals(NetworkPath.WIFI, e.state().activePath)

        // WiFi 핸들 소실 → autoFailover 로 셀 전환.
        val d1 = e.onTick(input(2000L, wifi = snap(handle = false), cell = snap(score = 60)))
        assertNotNull("핸들 소실 시 failover", d1)
        assertEquals(SwitchTrigger.MANUAL_FAILOVER, d1!!.trigger)
        assertEquals(NetworkPath.CELLULAR, d1.target)
    }

    @Test
    fun `시나리오8b - MANUAL failover off 이면 핸들 소실에도 잔류`() {
        val e = engineOnWifi()
        e.setMode(Mode.Manual(NetworkPath.WIFI, autoFailover = false), 1000L)
        val d = e.onTick(input(2000L, wifi = snap(handle = false), cell = snap(score = 60)))
        assertNull("failover off → 잔류", d)
    }

    // ────────────────────────── ⑨ flapping 부재 (경계 진동 ≤ 왕복 1회) ──────────────────────────

    @Test
    fun `시나리오9 - 경계 진동 입력에서 전환 결정은 왕복 1회 이하`() {
        // WiFi 시작. 경계에서 cell 이 근소 우위↔열위를 0.5s마다 진동시킨다.
        val e = engineOnWifi()
        var switches = 0
        var t = 1000L
        // 60초 동안 진동. 30s holdoff + L2 dwell(5s) + 히스테리시스(H)로 핑퐁이 억제되어야 한다.
        var i = 0
        while (t <= 61_000L) {
            // 진동: 짝수 tick 은 cell 이 H 이상 우위(전환 유혹), 홀수 tick 은 wifi 우위(복귀 유혹).
            // 단 경계라 우위 폭은 딱 H 근처에서 흔들린다.
            val cellHigh = (i % 2 == 0)
            val w: PathSnapshot
            val c: PathSnapshot
            if (cellHigh) {
                w = snap(DetectorLevel.OK, score = 50)
                c = snap(DetectorLevel.OK, score = 66)   // ΔS=16≥H
            } else {
                w = snap(DetectorLevel.OK, score = 66)
                c = snap(DetectorLevel.OK, score = 50)
            }
            val d = e.onTick(input(t, w, c))
            if (d != null) switches++
            t += 500
            i++
        }
        // dwell(5s)·holdoff(30s)로 진동 입력은 어느 방향도 지속 충족을 못 채우므로 전환이 거의 없어야 한다.
        assertTrue("경계 진동에서 전환은 왕복 1회(≤2) 이하여야 함 — 실제=$switches", switches <= 2)
    }

    @Test
    fun `시나리오9b - 진동이 한 방향으로 안정되면 정확히 1회 전환`() {
        val e = engineOnWifi()
        // cell 이 계속 H 이상 우위로 안정 → L2 dwell 채워 정확히 1회 전환.
        val w = snap(DetectorLevel.OK, score = 50)
        val c = snap(DetectorLevel.OK, score = 70)
        var switches = 0
        var t = 1000L
        while (t <= 12_000L) {
            val d = e.onTick(input(t, w, c))
            if (d != null) switches++
            t += 500
        }
        assertEquals("안정된 우위 → 정확히 1회 전환", 1, switches)
        assertEquals(NetworkPath.CELLULAR, e.state().activePath)
    }

    // ────────────────────────── 추가: 전환 실패 백오프·lockout (§6.4) ──────────────────────────

    @Test
    fun `전환 실패 3회 후 lockout, 만료 후 재시도 가능`() {
        var failCount = 0
        // switchExecutor 가 항상 false → 전환 실패 시뮬레이션.
        val e = RoutingDecisionEngine(cfg, {}, { failCount++; false })
        e.onTick(input(0L, snap(), snap()))   // WIFI_ACTIVE

        var t = 1000L
        // 1회차 실패 → 백오프 1s.
        e.onTick(input(t, wifi = snap(DetectorLevel.CRITICAL, score = 10), cell = snap(score = 60)))
        assertEquals(FsmPhase.SWITCH_FAILED, e.state().phase)
        assertEquals(1, failCount)

        // 백오프 대기 중에는 재시도 안 함.
        t += 500
        e.onTick(input(t, wifi = snap(DetectorLevel.CRITICAL, score = 10), cell = snap(score = 60)))
        assertEquals("백오프 대기 중 재시도 없음", 1, failCount)

        // 백오프(1s) 경과 후 재시도(2회차) → 실패, 백오프 2s.
        t = 2100L
        e.onTick(input(t, wifi = snap(DetectorLevel.CRITICAL, score = 10), cell = snap(score = 60)))
        assertEquals(2, failCount)

        // 3회차 → lockout 진입.
        t = 4300L
        e.onTick(input(t, wifi = snap(DetectorLevel.CRITICAL, score = 10), cell = snap(score = 60)))
        assertEquals(3, failCount)
        assertTrue("lockout 진입", e.state().lockoutUntilMs > 0L)

        // lockout 중에는 재시도 없음.
        t = 5000L
        e.onTick(input(t, wifi = snap(DetectorLevel.CRITICAL, score = 10), cell = snap(score = 60)))
        assertEquals("lockout 중 재시도 없음", 3, failCount)

        // lockout(30s) 만료 후 재시도 가능.
        t = 4300L + cfg.lockoutMs + 500L
        e.onTick(input(t, wifi = snap(DetectorLevel.CRITICAL, score = 10), cell = snap(score = 60)))
        assertEquals("lockout 만료 후 재시도", 4, failCount)
    }

    @Test
    fun `활성 WiFi 급사 전환 실패 중에도 앱 의도는 생존 셀룰러를 가리킨다`() {
        val e = RoutingDecisionEngine(cfg, {}, { false })
        e.onTick(input(0L, snap(), snap()))

        e.onTick(
            input(
                500L,
                wifi = snap(handle = false),
                cell = snap(handle = true),
            ),
        )

        assertEquals(FsmPhase.SWITCH_FAILED, e.state().phase)
        assertEquals(NetworkPath.WIFI, e.state().activePath)
        assertEquals(NetworkPath.CELLULAR, e.state().intendedPath)
    }

    // ────────────────────────── 추가: 억제창 (§6.4) ──────────────────────────

    @Test
    fun `전환 성공 후 3s 억제창 동안 비긴급 트리거 억제, onSwitched 통지`() {
        var switchedTs: Long? = null
        val e = engineOnWifi(onSwitched = { switchedTs = it })
        // CRITICAL 전환(bypassSuppress=false 아님 — CRITICAL 은 억제창 걸림).
        e.onTick(input(1000L, wifi = snap(DetectorLevel.CRITICAL, score = 10), cell = snap(score = 60)))
        assertEquals(1000L, switchedTs)   // onSwitched 통지됨
        assertEquals(FsmPhase.CELL_ACTIVE, e.state().phase)

        // 억제창(3s) 내 — 복귀 조건 충족돼도 억제.
        val w = snap(DetectorLevel.OK, score = 90)
        val c = snap(DetectorLevel.OK, score = 40)
        val d = e.onTick(input(2000L, w, c))   // 1s 후, 억제창 내
        assertNull("억제창 내 복귀 억제", d)
    }

    // ────────────────────────── R1: 전환 직후 억제창이 CRITICAL 백스톱에도 적용 (cold-start 핑퐁) ──────────────────────────

    /**
     * 셀에서 시작해 복귀 게이트로 WiFi 로 전환시켜 **WiFi_ACTIVE + 억제창 내** 상태를 만든다.
     * @return (엔진, 복귀 전환 시각). 복귀 시각 기준 [FsmConfig.switchSuppressMs] 동안 억제창이 유효하다.
     */
    private fun engineOnWifiInSuppressWindow(): Pair<RoutingDecisionEngine, Long> {
        val e = RoutingDecisionEngine(cfg)
        // 셀에서 시작(WiFi 핸들 없음) → CELL_ACTIVE. flee 이력이 없어 holdoff=0.
        e.onTick(input(0L, wifi = snap(handle = false), cell = snap()))
        assertEquals(FsmPhase.CELL_ACTIVE, e.state().phase)

        // 복귀 all-clear: wifi 핸들 + wifi OK + ΔS(S_wifi−S_cell)≥H. 3s 디바운스 + 7s sustain 연속 충족.
        // score 70(<fastReturnScore 80) → 보수 경로로만 복귀(이 헬퍼는 억제창 진입 상태 구성이 목적이므로 보수 경로 유지).
        val w = snap(DetectorLevel.OK, score = 70)
        val c = snap(DetectorLevel.OK, score = 50)
        var t = 1000L
        var switched: SwitchDecision? = null
        var switchAt = -1L
        while (t <= 1000L + 12_000L) {
            val d = e.onTick(input(t, w, c))
            if (d != null) { switched = d; switchAt = t; break }
            t += 500
        }
        assertNotNull("복귀 전환이 발생해야 함(설정 오류 방지)", switched)
        assertEquals(SwitchTrigger.WIFI_RETURN, switched!!.trigger)
        assertEquals(FsmPhase.WIFI_ACTIVE, e.state().phase)
        return e to switchAt
    }

    @Test
    fun `R1 - 전환 직후 억제창 내 RTT계 CRITICAL(라디오 OK)은 재전환 억제, 억제창 경과 후 전환`() {
        val (e, switchAt) = engineOnWifiInSuppressWindow()
        // cold-start RTT 스파이크: 융합 detector=CRITICAL(RTT≥600ms·타임아웃 streak)이나 radioBackstop=OK(RSSI 정상).
        // R1: 억제창 내에는 라디오 소스만 유효 → RTT계 CRITICAL 은 재이탈(핑퐁)을 유발하지 못한다.
        val wCritRtt = snap(DetectorLevel.CRITICAL, score = 10, streak = 3, radioBackstop = DetectorLevel.OK)
        val c = snap(DetectorLevel.OK, score = 70)

        // 억제창 내(전환 직후 +500ms) — 억제되어야 함.
        val dIn = e.onTick(input(switchAt + 500L, wifi = wCritRtt, cell = c))
        assertNull("억제창 내 RTT계 CRITICAL 은 억제(cold-start 핑퐁 방지)", dIn)
        assertEquals(FsmPhase.WIFI_ACTIVE, e.state().phase)

        // 억제창(3s) 경과 후 — 동일 입력이면 이제 융합 detector CRITICAL 이 유효 → 전환.
        val dOut = e.onTick(input(switchAt + cfg.switchSuppressMs + 500L, wifi = wCritRtt, cell = c))
        assertNotNull("억제창 경과 후 동일 입력은 전환", dOut)
        assertEquals(SwitchTrigger.CRITICAL, dOut!!.trigger)
        assertEquals(NetworkPath.CELLULAR, dOut.target)
    }

    @Test
    fun `R1b - 억제창 내라도 라디오(RSSI) CRITICAL 백스톱은 전환 허용`() {
        val (e, switchAt) = engineOnWifiInSuppressWindow()
        // RSSI≤-72 라디오 백스톱 CRITICAL — 억제창 중에도 통과(라디오 소스는 cold-start 억제 예외).
        val wRadioCrit = snap(DetectorLevel.CRITICAL, score = 10, radioBackstop = DetectorLevel.CRITICAL)
        val c = snap(DetectorLevel.OK, score = 70)

        val d = e.onTick(input(switchAt + 500L, wifi = wRadioCrit, cell = c))   // 억제창 내
        assertNotNull("억제창 내라도 라디오 CRITICAL 은 전환 허용", d)
        assertEquals(SwitchTrigger.CRITICAL, d!!.trigger)
        assertEquals(NetworkPath.CELLULAR, d.target)
        assertTrue("사유에 cold-start 라디오 표기", d.reason.contains("cold-start:라디오만"))
    }

    @Test
    fun `R1c - 억제창 내 활성 핸들 소실(F4)은 억제와 무관하게 즉시 전환`() {
        val (e, switchAt) = engineOnWifiInSuppressWindow()
        // 활성(WiFi) 핸들 소실 → onTick 상단 급사 경로(§6.1 F4) — evalWifiActive 억제창 검사 이전이라 즉시 통과.
        val d = e.onTick(input(switchAt + 500L, wifi = snap(handle = false), cell = snap(score = 60)))
        assertNotNull("활성 핸들 소실은 억제창과 무관하게 즉시 전환", d)
        assertEquals(SwitchTrigger.CRITICAL, d!!.trigger)
        assertEquals(NetworkPath.CELLULAR, d.target)
    }

    // ────────────────────────── R2: bypassSuppress 여도 성공 후 억제창 설정 ──────────────────────────

    @Test
    fun `R2 - bypassSuppress(MANUAL) 전환 성공 직후에도 억제창이 설정된다`() {
        // 셀에서 시작 → CELL_ACTIVE. MANUAL(WiFi) 지정 → 지정 경로 정렬로 WiFi 전환(bypassSuppress=true).
        val e = RoutingDecisionEngine(cfg)
        e.onTick(input(0L, wifi = snap(handle = false), cell = snap()))
        assertEquals(FsmPhase.CELL_ACTIVE, e.state().phase)

        // WiFi 핸들 복귀 + MANUAL(WiFi) → 지정 경로 정렬 전환(bypassSuppress=true). t=1000 에 성공.
        e.setMode(Mode.Manual(NetworkPath.WIFI, autoFailover = true), 900L)
        val align = e.onTick(input(1000L, wifi = snap(DetectorLevel.OK, score = 80), cell = snap(score = 50)))
        assertNotNull("MANUAL 지정 경로 정렬 전환", align)
        assertEquals(SwitchTrigger.MANUAL_FAILOVER, align!!.trigger)
        assertEquals(NetworkPath.WIFI, align.target)
        assertEquals(FsmPhase.WIFI_ACTIVE, e.state().phase)
        // R2 이전: bypassSuppress=true 라 suppressUntilMs 미설정 → 아래 DEGRADED 가 억제창 내에서 발화(오탐).
        // R2 이후: 성공 시 always 억제창(1000+3000=4000)이 설정 → 억제창 내 DEGRADED 억제.

        // AUTO 복귀 후 WiFi DEGRADED + 강한 셀. DEGRADED 는 200ms 디바운스라 억제창이 없으면 곧바로 발화한다.
        e.setMode(Mode.Auto, 1100L)
        val wDeg = snap(DetectorLevel.DEGRADED, score = 20)
        val cStrong = snap(DetectorLevel.OK, score = 70)
        // 억제창 내(1000+3000=4000 이전): DEGRADED 억제되어야 함.
        var t = 1500L
        var firedInWindow: SwitchDecision? = null
        while (t < 1000L + cfg.switchSuppressMs) {
            val dd = e.onTick(input(t, wDeg, cStrong))
            if (dd != null) { firedInWindow = dd; break }
            t += 500
        }
        assertNull("bypassSuppress 전환 후에도 억제창 내 DEGRADED 는 억제(R2: 억제창 설정됨)", firedInWindow)

        // 억제창 경과 후에는 DEGRADED 가 200ms 디바운스 채워 정상 발화(억제창이 영구 아님 확인).
        e.onTick(input(4500L, wDeg, cStrong))   // 디바운스 시작
        val after = e.onTick(input(4800L, wDeg, cStrong))
        assertNotNull("억제창 경과 후 DEGRADED 발화", after)
        assertEquals(SwitchTrigger.DEGRADED, after!!.trigger)
    }

    // ────────────────────────── 추가: NO_PATH ↔ 복구 (§6.1, F5) ──────────────────────────

    @Test
    fun `양 핸들 소실 시 NO_PATH, 재획득 시 복구`() {
        val e = engineOnWifi()
        e.onTick(input(1000L, wifi = snap(handle = false), cell = snap(handle = false)))
        assertEquals(FsmPhase.NO_PATH, e.state().phase)
        // WiFi 재획득 → INIT → WIFI_ACTIVE.
        e.onTick(input(2000L, wifi = snap(handle = true), cell = snap(handle = false)))
        assertEquals(FsmPhase.WIFI_ACTIVE, e.state().phase)
    }

    // ────────────────────────── 추가: 로그 링버퍼 ──────────────────────────

    @Test
    fun `결정 로그가 이벤트를 기록하고 dryRun 을 표기한다`() {
        val e = engineOnWifi()
        e.onTick(input(1000L, wifi = snap(DetectorLevel.CRITICAL, score = 10), cell = snap(score = 60)))
        val log = e.eventLog()
        assertTrue("전환 결정 이벤트 기록됨", log.any { it.reason.startsWith("SWITCH_DECIDED") && it.dryRun })
        assertTrue("가상 성공 이벤트 기록됨", log.any { it.reason.startsWith("SWITCH_VERIFIED") })
    }

    // ────────────────────────── fast-return: WiFi 우세 복귀 (§A6.3·산출물 B §6.4) ──────────────────────────

    /**
     * WIFI_ACTIVE 에서 DEGRADED flee 로 CELL_ACTIVE 로 이탈시킨다(§6.2 DEGRADED 200ms).
     * 전환 성공으로 억제창(switchSuppressMs=3s)·flee holdoff(fleeHoldoffMs=30s)가 걸린 상태가 된다.
     * @return (엔진, flee 성공 시각=1300). 이후 fast-return/보수 복귀 타이밍의 기준점.
     */
    private fun engineFleedToCell(): Pair<RoutingDecisionEngine, Long> {
        val e = engineOnWifi()
        e.onTick(input(1000L, wifi = snap(DetectorLevel.DEGRADED, score = 20), cell = snap(score = 70)))
        val flee = e.onTick(input(1300L, wifi = snap(DetectorLevel.DEGRADED, score = 20), cell = snap(score = 70)))
        assertNotNull("flee 전환 발생", flee)
        assertEquals(FsmPhase.CELL_ACTIVE, e.state().phase)
        return e to 1300L
    }

    @Test
    fun `fast-return 1 - flee 직후 decisive WiFi 는 30s holdoff 우회하고 빠르게 복귀`() {
        val (e, fleeAt) = engineFleedToCell()
        val suppressEnd = fleeAt + cfg.switchSuppressMs        // 4300 — 억제창 종료
        val holdoffEnd = fleeAt + cfg.fleeHoldoffMs            // 31300 — 보수 holdoff 종료

        // decisive WiFi: 강함(score 88·OK)·빠름(streak 0)·워밍업, 셀 60 대비 ΔS +28(≥fastReturnMargin 10).
        val w = snap(DetectorLevel.OK, score = 88, warmedUp = true, streak = 0)
        val c = snap(DetectorLevel.OK, score = 60)

        var fireAt = -1L
        var d: SwitchDecision? = null
        var t = suppressEnd     // 억제창 지난 직후부터 decisive 연속 주입
        while (t <= holdoffEnd) {
            val r = e.onTick(input(t, w, c))
            if (r != null) { d = r; fireAt = t; break }
            t += 500
        }
        assertNotNull("decisive WiFi 는 holdoff 전에 fast-return 복귀해야 함", d)
        assertEquals(SwitchTrigger.WIFI_RETURN, d!!.trigger)
        assertEquals(NetworkPath.WIFI, d.target)
        assertEquals(FsmPhase.WIFI_ACTIVE, e.state().phase)
        assertTrue("사유에 holdoff 우회 표기", d.reason.contains("holdoff 우회"))
        // 발화 시각이 flee+30s(holdoff 종료)보다 훨씬 이른가 — 억제창 종료 + fastReturnSustain 수준.
        assertTrue("holdoff(=$holdoffEnd) 우회: 실제 발화 $fireAt", fireAt < holdoffEnd)
        assertTrue(
            "발화는 억제창 종료+fastReturnSustain 근방이어야(실제 $fireAt)",
            fireAt <= suppressEnd + cfg.fastReturnSustainMs + 500L,
        )
    }

    @Test
    fun `fast-return 2 - 전환 직후 억제창 안에서는 decisive 여도 미발화`() {
        val (e, fleeAt) = engineFleedToCell()
        // 명백히 decisive 한 WiFi 라도 전환 직후 억제창(fleeAt..fleeAt+3s) 안에서는 발화 금지(최소 anti-flap).
        val w = snap(DetectorLevel.OK, score = 90, warmedUp = true, streak = 0)
        val c = snap(DetectorLevel.OK, score = 40)

        var t = fleeAt + 500L
        while (t < fleeAt + cfg.switchSuppressMs) {
            assertNull("억제창 내 fast-return 억제(t=$t)", e.onTick(input(t, w, c)))
            t += 500
        }
        assertEquals(FsmPhase.CELL_ACTIVE, e.state().phase)
    }

    @Test
    fun `fast-return 3 - decisive 중 DEGRADED 로 떨어지면 fastReturnSince 리셋(핑퐁 방지)`() {
        val (e, fleeAt) = engineFleedToCell()
        val suppressEnd = fleeAt + cfg.switchSuppressMs    // 4300
        val w = snap(DetectorLevel.OK, score = 88, warmedUp = true, streak = 0)
        val c = snap(DetectorLevel.OK, score = 55)

        // 억제창 직후부터 decisive 를 fastReturnSustain 미만(약 2s)만 유지 — 아직 미발화.
        var t = suppressEnd
        val firstDecisiveStart = t
        while (t < firstDecisiveStart + 2_000L) {
            assertNull("fastReturnSustain 미충족(t=$t)", e.onTick(input(t, w, c)))
            t += 500
        }
        // WiFi 순간 DEGRADED(간섭 재유입) → wifiDecisive 거짓 → fastReturnSince 리셋.
        assertNull(e.onTick(input(t, wifi = snap(DetectorLevel.DEGRADED, score = 88), cell = c))); t += 500

        // 다시 decisive — 리셋됐으므로 이 시점부터 fastReturnSustain 을 새로 채워야 발화.
        val reStart = t
        var fired: SwitchDecision? = null
        var fireAt = -1L
        while (t <= reStart + cfg.fastReturnSustainMs + 1_000L) {
            val r = e.onTick(input(t, w, c))
            if (r != null) { fired = r; fireAt = t; break }
            t += 500
        }
        assertNotNull("리셋 후 재축적으로 결국 발화", fired)
        assertEquals(SwitchTrigger.WIFI_RETURN, fired!!.trigger)
        // 리셋 증명: 리셋이 없었다면 firstDecisiveStart 기준으로 이미 발화했을 것. 재decisive 시작 후
        // fastReturnSustain 이상 지나서야 발화 → fastReturnSince 가 DEGRADED tick 에서 초기화됐음을 뜻한다.
        assertTrue(
            "리셋 증명: 재decisive+fastReturnSustain 이후 발화(실제 fireAt=$fireAt, reStart=$reStart)",
            fireAt >= reStart + cfg.fastReturnSustainMs,
        )
    }

    @Test
    fun `fast-return 4a - WiFi score 문턱 미만이면 fast 미발화 보수 holdoff 가 지배`() {
        val (e, fleeAt) = engineFleedToCell()
        val suppressEnd = fleeAt + cfg.switchSuppressMs      // 4300
        val holdoffEnd = fleeAt + cfg.fleeHoldoffMs          // 31300

        // WiFi 우위지만 score 70(<fastReturnScore 80): fast 미발화. 보수 게이트는 holdoff 로 차단.
        val w = snap(DetectorLevel.OK, score = 70, warmedUp = true, streak = 0)
        val c = snap(DetectorLevel.OK, score = 40)   // ΔS +30 ≥ H(15) → 보수 all-clear 조건 자체는 충족

        var t = suppressEnd
        var returnedInHoldoff: SwitchDecision? = null
        while (t < holdoffEnd) {
            val r = e.onTick(input(t, w, c))
            if (r != null) { returnedInHoldoff = r; break }
            t += 500
        }
        assertNull("score<문턱 → fast 미발화, holdoff 내 보수 복귀도 차단", returnedInHoldoff)
        assertEquals(FsmPhase.CELL_ACTIVE, e.state().phase)

        // holdoff 종료 후에는 보수 게이트(3s+7s)가 정상 지배해 복귀 — 보수 경로 무손상 확인.
        var switched: SwitchDecision? = null
        t = holdoffEnd
        while (t <= holdoffEnd + 11_000L) {
            val r = e.onTick(input(t, w, c))
            if (r != null) { switched = r; break }
            t += 500
        }
        assertNotNull("holdoff 종료 후 보수 복귀", switched)
        assertEquals(SwitchTrigger.WIFI_RETURN, switched!!.trigger)
        assertTrue("보수 경로 사유(3s+7s)", switched.reason.contains("3s+7s"))
    }

    @Test
    fun `fast-return 4b - timeoutStreak 이면 fast 미발화, streak 0 되면 holdoff 우회 발화`() {
        val (e, fleeAt) = engineFleedToCell()
        val suppressEnd = fleeAt + cfg.switchSuppressMs      // 4300
        val holdoffEnd = fleeAt + cfg.fleeHoldoffMs          // 31300

        // 강한 WiFi(score 88·OK)지만 timeoutStreak=1(프로브 아직 불안정 = "느림"): fast 미발화.
        // RSSI 만 회복되고 RTT/프로브는 나쁜 간섭-이탈 케이스 → 보수 holdoff 유지(핑퐁 방지).
        val wFlaky = snap(DetectorLevel.OK, score = 88, warmedUp = true, streak = 1)
        val c = snap(DetectorLevel.OK, score = 50)

        var t = suppressEnd
        var returnedFlaky: SwitchDecision? = null
        while (t < 15_000L) {   // holdoff(31300) 한참 이전까지 관찰
            val r = e.onTick(input(t, wFlaky, c))
            if (r != null) { returnedFlaky = r; break }
            t += 500
        }
        assertNull("streak>0 면 fast 미발화(holdoff 이전 복귀 없음)", returnedFlaky)
        assertEquals(FsmPhase.CELL_ACTIVE, e.state().phase)

        // 프로브 정상화(streak 0) → 이제 decisive → fastReturnSustain 후 holdoff 우회 복귀.
        val wGood = snap(DetectorLevel.OK, score = 88, warmedUp = true, streak = 0)
        val reStart = t
        var switched: SwitchDecision? = null
        var fireAt = -1L
        while (t <= reStart + cfg.fastReturnSustainMs + 1_000L) {
            val r = e.onTick(input(t, wGood, c))
            if (r != null) { switched = r; fireAt = t; break }
            t += 500
        }
        assertNotNull("streak 0 회복 후 fast-return 발화", switched)
        assertEquals(SwitchTrigger.WIFI_RETURN, switched!!.trigger)
        assertTrue("holdoff(=$holdoffEnd) 우회: 실제 발화 $fireAt", fireAt < holdoffEnd)
        assertTrue("사유에 holdoff 우회 표기", switched.reason.contains("holdoff 우회"))
    }
}
