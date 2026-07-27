package dev.jsketi.adaptiverouting.domain.usecase

import dev.jsketi.adaptiverouting.domain.model.DetectorLevel
import dev.jsketi.adaptiverouting.domain.model.NetworkPath

/**
 * Decision FSM 순수 코어 (산출물 A §6, 산출물 B §9.3).
 *
 * **안드로이드 API 0의 순수 Kotlin FSM.** 시각·입력을 인자로 주입받아([onTick]) 결정론적으로 상태를
 * 전이하고 [SwitchDecision] 을 방출한다. StateFlow·코루틴·서비스 배선은 어댑터([RoutingDecisionAdapter])가
 * 담당한다 — 이 코어는 스레드 안전을 가정하지 않고 confined 단일 스레드에서 호출된다(§5, Phase 1 보고 권고).
 *
 * ## Phase 2 범위: 로그만, 실제 전환 없음
 * SWITCHING 진입 후 [switchExecutor] 콜백을 호출한다. 기본 구현은 **가상 성공**(true 반환)이며 결정
 * 이벤트에 dryRun=true 를 표기한다. Phase 3 에서 Switcher 를 이 콜백에 연결하면(suspend (SwitchDecision)->Boolean)
 * 이 지점만 교체된다. 콜백이 false 를 반환하면 §6.4 백오프/lockout 경로를 태운다(전환 실패 시뮬레이션).
 *
 * ## 트리거 대조 (§A6.2 표 그대로)
 * | 트리거      | 조건                                              | 디바운스 | 가드                                   |
 * |-----------|---------------------------------------------------|---------|----------------------------------------|
 * | CRITICAL   | 활성=WiFi 검출기 CRITICAL(백스톱)                  | 0(즉시) | cell 핸들 존재                          |
 * | DEGRADED   | 활성=WiFi 검출기 DEGRADED                          | 200ms   | + S_cell ≥ S_floor(30)                  |
 * | PREEMPTIVE | 활성=WiFi 검출기 PREEMPTIVE                        | 200ms   | + S_floor + S_cell > S_wifi(점수는 예측치) |
 * | L2 점수     | S_cell − S_wifi ≥ H(15)                           | D(5s) 지속 | 정상상태 최적화                         |
 *
 * ## 복귀 게이트 (§A6.3, 예측 미사용)
 * wifi 핸들 ∧ wifi detector OK(백스톱 히스테리시스 USABLE 등가) ∧ 3s 디바운스 + 7s 연속 sustain
 * (1s 폴 재평가 — 단발 실패로 sustain 리셋하되 계속 감시, 영구 고착 금지) + flee 후 30s holdoff ∧ S_wifi − S_cell ≥ H.
 *
 * ### fast-return (WiFi 우세 복귀, §A6.3·산출물 B §6.4 비대칭)
 * 위 보수 게이트 **앞단**에, WiFi 가 강함(score≥fastReturnScore·detector OK)·빠름(timeoutStreak 0)·워밍업이면
 * 30s holdoff·7s sustain 을 우회하고 fastReturnSustainMs(기본 3s)만에 복귀하는 예외 경로. 강함+빠름을 둘 다
 * 요구해 RSSI 만 회복된 간섭 이탈은 배제(핑퐁 방지). 전환 직후 억제창(3s)은 이 경로에도 동일 적용.
 *
 * ## F7 (§A12)
 * 두 경로가 동시에 연속 타임아웃(각 streak≥3) → RTT·PREEMPTIVE 트리거 동결(라디오 백스톱만 유효) + 로깅.
 * 해제: 한쪽이라도 프로브 성공(streak<3).
 *
 * ## MANUAL 모드
 * 트리거 평가 정지·지정 경로 유지. 지정 경로 핸들 소실 시 자동 failover(설정, 기본 on).
 *
 * @param config      안정화·정책 파라미터(§6.4·§B10.1).
 * @param onSwitched  전환(가상) 성공 통지 콜백 — Estimator 3s 억제창 동기화(§6.4·§5). 시각(ms) 전달.
 * @param switchExecutor 전환 실행 콜백. Phase 2 기본=가상 성공(true). Phase 3 에서 Switcher 연결.
 *                    반환 false = 전환 실패(백오프/lockout). true = 성공.
 */
class RoutingDecisionEngine(
    private val config: FsmConfig = FsmConfig(),
    private val onSwitched: (Long) -> Unit = {},
    private val switchExecutor: (SwitchDecision) -> Boolean = { true },
) {
    // ── 상태 ──
    private var phase: FsmPhase = FsmPhase.INIT
    private var activePath: NetworkPath? = null
    private var intendedPath: NetworkPath? = null

    // MANUAL 모드
    private var mode: Mode = Mode.Auto

    // 디바운스/sustain 후보 시작 시각(-1 = 후보 아님). 조건이 깨지면 -1 로 리셋.
    private var degradedSince = -1L
    private var preemptiveSince = -1L
    private var l2Since = -1L
    private var wifiReturnDebounceSince = -1L   // 3s 디바운스 후보 시작
    private var wifiReturnSustainSince = -1L    // 7s 연속 sustain 시작(폴 재평가로 단발 실패 시 -1 리셋)
    private var fastReturnSince = -1L           // WiFi 우세 복귀(fast-return) 후보 시작(-1=미시작). holdoff·7s sustain 우회 경로.

    // 억제창·holdoff·lockout·backoff 타이머
    private var suppressUntilMs = 0L            // 전환 후 3s 판정 억제창(§6.4)
    private var fleeHoldoffUntilMs = 0L         // flee 후 30s holdoff(§6.4·6.3)
    private var lockoutUntilMs = 0L             // 전환 실패 3회 후 30s lockout(§6.4)
    private var failAttempts = 0                // 연속 전환 실패 횟수(백오프 인덱스)
    private var backoffUntilMs = 0L             // 백오프 대기 종료 시각

    // F7 동결
    private var frozen = false

    // 결정 로그 링버퍼(최근 N건, §A11)
    private val events = ArrayDeque<DecisionEvent>()

    /** 현재 상태 스냅샷(어댑터가 StateFlow 로 노출). */
    fun state(): FsmState {
        val (manual, manualPath) = when (val m = mode) {
            is Mode.Manual -> true to m.path
            Mode.Auto -> false to null
        }
        return FsmState(
            phase = phase,
            activePath = activePath,
            intendedPath = intendedPath,
            switchingTo = null,   // SWITCHING 은 onTick 내에서 동기 처리되므로 tick 경계에는 노출되지 않음
            manual = manual,
            manualPath = manualPath,
            lockoutUntilMs = lockoutUntilMs,
            frozen = frozen,
        )
    }

    /** 결정 로그 스냅샷(오래된→최신). */
    fun eventLog(): List<DecisionEvent> = events.toList()

    /**
     * Explicit platform restore 뒤 FSM의 논리 경로를 현재 OS 기본망에 맞춘다.
     * 자동 판단 모드는 유지하되 이전 전환의 debounce/backoff/lockout 상태는 폐기한다.
     */
    fun synchronizeActivePath(observedPath: NetworkPath?, nowMs: Long, reason: String) {
        val from = phase
        activePath = observedPath
        intendedPath = observedPath
        phase = when (observedPath) {
            NetworkPath.WIFI -> FsmPhase.WIFI_ACTIVE
            NetworkPath.CELLULAR -> FsmPhase.CELL_ACTIVE
            null -> FsmPhase.INIT
        }
        resetTriggerTimers()
        suppressUntilMs = 0L
        fleeHoldoffUntilMs = 0L
        lockoutUntilMs = 0L
        failAttempts = 0
        backoffUntilMs = 0L
        frozen = false
        logTransition(
            now = nowMs,
            from = from,
            to = phase,
            reason = "OS_DEFAULT_SYNC: $reason",
            trigger = null,
            tau = null,
            detail = "observed=$observedPath",
        )
    }

    /**
     * 운용 모드 설정 (산출물 A §3). MANUAL 전환 시 지정 경로가 활성이 아니면 즉시 전환을 시도한다
     * (핸들 있으면). AUTO 복귀 시 트리거 평가를 재개한다.
     */
    fun setMode(newMode: Mode, nowMs: Long) {
        val old = mode
        mode = newMode
        if (newMode is Mode.Manual) intendedPath = newMode.path
        resetTriggerTimers()
        when (newMode) {
            is Mode.Manual -> logTransition(
                nowMs, phase, phase, "MODE_CHANGED → MANUAL(${newMode.path})", null, null,
                detail = "autoFailover=${newMode.autoFailover}",
            )
            Mode.Auto -> if (old is Mode.Manual) logTransition(
                nowMs, phase, phase, "MODE_CHANGED → AUTO", null, null,
            )
        }
    }

    /**
     * 한 tick 입력 처리 (0.5s 주기). 상태 전이·전환 결정을 동기적으로 수행한다.
     * @return 이 tick 에서 방출된 전환 결정(없으면 null).
     */
    fun onTick(input: FsmInput): SwitchDecision? {
        val now = input.nowMs

        // ── F7 동결 상태 갱신(§A12): 두 경로 동시 연속 타임아웃 ≥ 임계 ──
        updateFreeze(input)

        // ── INIT / NO_PATH 진입·복구 처리 ──
        when (phase) {
            FsmPhase.INIT -> { initPhase(input); return null }
            FsmPhase.NO_PATH -> { recoverFromNoPath(input); return null }
            FsmPhase.SWITCH_FAILED -> { /* 아래 공통 로직에서 재시도/복귀 처리 */ }
            else -> {}
        }

        // ── 양 핸들 소실 → NO_PATH (§6.1, F5) ──
        if (!input.wifi.handlePresent && !input.cell.handlePresent) {
            transitionTo(FsmPhase.NO_PATH, null, now, "양 핸들 소실", input)
            return null
        }

        // ── MANUAL 모드: 트리거 평가 정지, 지정 경로 유지 + 핸들 소실 시 failover(§6.1) ──
        (mode as? Mode.Manual)?.let { return handleManual(it, input) }

        // ── 활성 경로 급사(핸들 소실) → 생존 경로로 CRITICAL 즉시 전환(§6.1, F4) ──
        activePath?.let { active ->
            if (!snapshotFor(active, input).handlePresent) {
                val other = other(active)
                if (snapshotFor(other, input).handlePresent) {
                    return decideAndSwitch(
                        input, target = other, trigger = SwitchTrigger.CRITICAL,
                        level = DetectorLevel.CRITICAL, reason = "활성 경로($active) 핸들 소실 → 생존 경로 전환",
                        tau = null, bypassSuppress = true,
                    )
                }
            }
        }

        // ── 백오프/lockout 대기 중이면 새 전환 결정을 보류(§6.4) ──
        if (now < backoffUntilMs || now < lockoutUntilMs) {
            // SWITCH_FAILED 상태에서 대기 — 타이머 경과 시 아래 로직이 재평가한다.
            return null
        }
        // lockout 이 방금 만료됐으면 실패 카운터 리셋 후 정상 판정 복귀.
        if (lockoutUntilMs in 1..now) {
            lockoutUntilMs = 0L
            failAttempts = 0
            if (phase == FsmPhase.SWITCH_FAILED) {
                // 원경로 유지 상태로 복귀 표기(§6.1 SWITCH_FAILED → *_ACTIVE 롤백 성공).
                restoreActiveAfterFailure(input)
            }
        }
        if (phase == FsmPhase.SWITCH_FAILED && backoffUntilMs in 1..now) {
            backoffUntilMs = 0L
            // 백오프 만료 — 재판정으로 흐른다(아래).
            restoreActiveAfterFailure(input)
        }

        // ── 방향별 트리거 평가 ──
        return when (activePath) {
            NetworkPath.WIFI -> evalWifiActive(input)
            NetworkPath.CELLULAR -> evalCellActive(input)
            null -> null
        }
    }

    // ────────────────────────────── INIT / NO_PATH ──────────────────────────────

    /** INIT: wifi 우선 선호(§6.1). wifi 핸들 있으면 WIFI_ACTIVE, 아니면 cell 만이면 CELL_ACTIVE. */
    private fun initPhase(input: FsmInput) {
        val now = input.nowMs
        when {
            input.wifi.handlePresent -> transitionTo(FsmPhase.WIFI_ACTIVE, NetworkPath.WIFI, now, "INIT → WiFi 선호", input)
            input.cell.handlePresent -> transitionTo(FsmPhase.CELL_ACTIVE, NetworkPath.CELLULAR, now, "INIT → 셀만 가용", input)
            else -> { /* 아직 핸들 없음 — INIT 유지 */ }
        }
    }

    /** NO_PATH: 핸들 재획득 시 INIT 로(§6.1 NO_PATH → INIT). */
    private fun recoverFromNoPath(input: FsmInput) {
        if (input.wifi.handlePresent || input.cell.handlePresent) {
            transitionTo(FsmPhase.INIT, null, input.nowMs, "핸들 재획득 → INIT", input)
            // 같은 tick 에 INIT 처리로 이어 활성 경로를 정한다.
            initPhase(input)
        }
    }

    // ────────────────────────────── MANUAL ──────────────────────────────

    /**
     * MANUAL 모드 처리(§6.1). 트리거 평가를 하지 않고 지정 경로를 유지하되:
     * - 지정 경로가 아직 활성이 아니고 핸들이 있으면 그쪽으로 전환(사용자 지정 반영).
     * - 지정 경로 핸들 소실 + autoFailover=on 이면 다른 경로로 자동 failover.
     */
    private fun handleManual(m: Mode.Manual, input: FsmInput): SwitchDecision? {
        val want = m.path
        val wantSnap = snapshotFor(want, input)
        // 지정 경로 핸들 소실 → failover(설정 on) 또는 잔류(off).
        if (!wantSnap.handlePresent) {
            val other = other(want)
            if (m.autoFailover && snapshotFor(other, input).handlePresent && activePath != other) {
                return decideAndSwitch(
                    input, target = other, trigger = SwitchTrigger.MANUAL_FAILOVER,
                    level = DetectorLevel.CRITICAL,
                    reason = "MANUAL 지정 경로($want) 핸들 소실 → 자동 failover", tau = null, bypassSuppress = true,
                )
            }
            return null   // failover off 또는 대체 없음 → 잔류
        }
        // 지정 경로 핸들 복귀/보유 중인데 아직 활성이 아니면 지정 경로로 정렬.
        if (activePath != want) {
            return decideAndSwitch(
                input, target = want, trigger = SwitchTrigger.MANUAL_FAILOVER,
                level = DetectorLevel.OK, reason = "MANUAL 지정 경로($want) 정렬", tau = null, bypassSuppress = true,
            )
        }
        return null
    }

    // ────────────────────────────── WIFI_ACTIVE → CELL ──────────────────────────────

    /** WIFI_ACTIVE 트리거 평가(§6.2 표). 우선순위: CRITICAL > DEGRADED > PREEMPTIVE > L2. */
    private fun evalWifiActive(input: FsmInput): SwitchDecision? {
        val now = input.nowMs
        val wifi = input.wifi
        val cell = input.cell
        val cellHandle = cell.handlePresent

        // 백스톱 트리거의 소스 선택 — 두 경우에 융합 detector 대신 라디오(RSSI) 소스만 사용한다:
        //  (1) F7 동결(§A12): RTT·PREEMPTIVE 동결, 라디오 백스톱만 유효.
        //  (2) 전환 직후 억제창(§6.4, R1): 새 활성 경로의 cold-start RTT 스파이크(≥600ms 1샘플·타임아웃 streak)가
        //      즉시 재이탈(핑퐁)을 유발하지 못하도록, MoQ 처럼 억제창 3s 동안 RTT 기반 flee 평가 전체(severe 포함)를
        //      억제한다. 라디오 CRITICAL(RSSI≤-72)과 활성 핸들 소실(F4)은 억제창 중에도 통과(아래·onTick 상단).
        // 융합 detector 는 RTT/loss/타임아웃을 섞으므로, 위 두 경우엔 radioBackstop 만으로 CRITICAL/DEGRADED 를
        // 판정한다. 둘 다 아니면 융합 detector 를 그대로 쓴다(RTT 경로사망 CRITICAL 등 정상 반영).
        val coldStart = now < suppressUntilMs
        val backstopLevel = if (frozen || coldStart) wifi.radioBackstop else wifi.detector

        // CRITICAL(백스톱): 디바운스 0, cell 핸들 존재만 확인.
        if (backstopLevel == DetectorLevel.CRITICAL) {
            resetTriggerTimers()
            if (cellHandle) {
                val src = when {
                    frozen -> " [F7:라디오만]"
                    coldStart -> " [cold-start:라디오만]"
                    else -> ""
                }
                return decideAndSwitch(
                    input, target = NetworkPath.CELLULAR, trigger = SwitchTrigger.CRITICAL,
                    level = DetectorLevel.CRITICAL,
                    reason = "CRITICAL 백스톱 (S ${wifi.score}→${cell.score})$src",
                    tau = wifi.tau,
                )
            }
            // 갈 곳 없음 — 잔류+로깅(§6.2 대상 경로 건강 가드, MoQ currentPathUnusable).
            logStay(input, "CRITICAL 이나 cell 핸들 없음 — 잔류")
            return null
        }

        // 억제창 안이면 비긴급 트리거 평가 정지(§6.4). CRITICAL 만 위에서 통과.
        if (now < suppressUntilMs) return null

        // DEGRADED: 200ms 디바운스 + S_cell ≥ S_floor. (동결 시 라디오 DEGRADED 만.)
        if (backstopLevel == DetectorLevel.DEGRADED && cellHandle) {
            if (debounceElapsed(::degradedSince, now, config.cellFallbackDebounceMs)) {
                if (cell.score >= config.scoreFloor) {
                    return decideAndSwitch(
                        input, target = NetworkPath.CELLULAR, trigger = SwitchTrigger.DEGRADED,
                        level = DetectorLevel.DEGRADED,
                        reason = "DEGRADED 200ms (S_cell ${cell.score}≥${config.scoreFloor}, ΔS ${cell.score - wifi.score})",
                        tau = wifi.tau,
                    )
                } else {
                    logStay(input, "DEGRADED 이나 S_cell ${cell.score}<S_floor ${config.scoreFloor} — 잔류")
                    // 디바운스는 리셋하지 않고 유지(가드만 미충족) — 점수 회복 시 즉시 발화 가능.
                    return null
                }
            }
        } else {
            degradedSince = -1L
        }

        // PREEMPTIVE: 200ms 디바운스 + S_floor + S_cell > S_wifi(예측 점수). F7 동결 시 억제(§A12).
        if (!frozen && wifi.detector == DetectorLevel.PREEMPTIVE && cellHandle) {
            if (debounceElapsed(::preemptiveSince, now, config.cellFallbackDebounceMs)) {
                if (cell.score >= config.scoreFloor && cell.score > wifi.score) {
                    return decideAndSwitch(
                        input, target = NetworkPath.CELLULAR, trigger = SwitchTrigger.PREEMPTIVE,
                        level = DetectorLevel.PREEMPTIVE,
                        reason = "PREEMPTIVE 200ms (τ=${fmtTau(wifi.tau)}, S_cell ${cell.score}>S_wifi ${wifi.score})",
                        tau = wifi.tau,
                    )
                } else {
                    logStay(input, "PREEMPTIVE 가드 미충족 (S_cell ${cell.score} vs S_wifi ${wifi.score}, floor ${config.scoreFloor}) — 잔류")
                    return null
                }
            }
        } else {
            preemptiveSince = -1L
        }

        // L2 점수: S_cell − S_wifi ≥ H 가 D 지속(정상상태 최적화). 예측 점수 기반, F7 동결 시 억제.
        if (!frozen && cellHandle && cell.score >= config.scoreFloor &&
            (cell.score - wifi.score) >= config.hysteresisH
        ) {
            if (debounceElapsed(::l2Since, now, config.dwellMs)) {
                return decideAndSwitch(
                    input, target = NetworkPath.CELLULAR, trigger = SwitchTrigger.L2_SCORE,
                    level = wifi.detector,
                    reason = "L2 점수차 +${cell.score - wifi.score} (≥H ${config.hysteresisH}, D ${config.dwellMs}ms)",
                    tau = null,
                )
            }
        } else {
            l2Since = -1L
        }

        return null
    }

    // ────────────────────────────── CELL_ACTIVE → WIFI (복귀) ──────────────────────────────

    /**
     * CELL_ACTIVE 트리거 평가(§6.3 복귀 게이트, 예측 미사용). **두 경로가 공존**한다.
     *
     * ### 1) fast-return — WiFi 우세 복귀(신규, §A6.3·산출물 B §6.4 비대칭)
     * 보수 게이트 **앞단**에서, WiFi 가 **강하고(score≥fastReturnScore·detector OK)·빠르고(timeoutStreak==0 =
     * 프로브 정상)·워밍업**됐으면 30s holdoff 와 7s sustain 을 **우회**하고 fastReturnSustainMs(기본 3s)만에
     * 복귀한다. 실기기 로그에서 WiFi 가 아주 강해져도(-35dBm·score 90+) 총 ~40s(30s holdoff + 3s debounce +
     * 7s sustain) 걸려 "복귀가 안 된다"고 체감된 문제를 해소한다.
     *
     * 설계 의도(핑퐁 방지): "강함"과 "빠름"을 **둘 다** 요구하므로, 간섭으로 떠났다가 RSSI 만 회복되고
     * RTT/프로브는 여전히 나쁜 경우엔 timeoutStreak>0 또는 score<fastReturnScore 로 fast-return 이 걸리지 않고
     * 기존 30s holdoff 보수 게이트가 유지된다. WiFi 가 진짜로 강하고 빠를 때만 holdoff 를 우회하므로 복귀
     * 비대칭 원칙(산출물 B §6.4)과 상충하지 않는다 — 여전히 보수적 조건, 다만 "결정적으로 좋음"에 한해 빠르게.
     * 전환 직후 억제창(suppressUntilMs, 3s)은 fast-return 에도 동일 적용해 최소 anti-flap 을 유지한다.
     *
     * ### 2) 보수 게이트(기존 로직 — 변경 없음)
     * 복귀 AND 조건: wifi 핸들 ∧ wifi detector OK ∧ 3s 디바운스 + 7s 연속 sustain(1s 폴 재평가) +
     * flee 후 30s holdoff ∧ S_wifi − S_cell ≥ H. sustain 은 MoQ 폴 루프 의미론(단발 실패로 sustain 리셋하되
     * 계속 재평가 — 영구 고착 금지)을 "since 시각" 방식으로 구현한다: all-clear 가 처음 참이면
     * wifiReturnSustainSince 를 찍고, 이후 tick 에서 여전히 참이면 유지, 한 tick 이라도 거짓이면 -1 로 리셋
     * (다음 all-clear 에서 재시작). 7s 연속 충족 시 전환.
     *
     * 셀도 열화하면 반대 방향(cell→wifi 이지만 wifi 우위)이 아니라 위 게이트로만 판단한다 —
     * 셀 열화 자체는 복귀가 아니라 "갈 곳" 점수 우위(S_wifi−S_cell≥H)로 자연 반영된다.
     */
    private fun evalCellActive(input: FsmInput): SwitchDecision? {
        val now = input.nowMs
        val wifi = input.wifi
        val cell = input.cell

        // 전환 직후 3s 억제창(§6.4)은 fast-return·보수 경로 모두에 선적용 — 전환 직후 3초 내 재발화 금지(최소 anti-flap).
        if (now < suppressUntilMs) { resetReturnTimers(); return null }

        // ── (1) fast-return: WiFi 우세 복귀 — 강함+빠름+워밍업 결정적일 때만 holdoff·7s sustain 우회(§B6.4 상충 없음) ──
        val wifiDecisive =
            wifi.handlePresent &&
                wifi.warmedUp &&                                 // 전 채널 워밍업 완료(§B3.3)
                wifi.detector == DetectorLevel.OK &&             // 강함: 백스톱 히스테리시스 USABLE 등가
                wifi.timeoutStreak == 0 &&                       // 빠름: 프로브 정상(간섭 잔존 배제 → 핑퐁 방지)
                wifi.score >= config.fastReturnScore &&          // 강함+빠름 복합 절대 문턱(§B9.2)
                (wifi.score - cell.score) >= config.fastReturnMargin  // WiFi 최소 우위

        if (wifiDecisive) {
            // 단발 흔들림 방지용 짧은 연속 확인(fastReturnSustainMs). 30s holdoff·3s debounce·7s sustain 은 우회.
            if (fastReturnSince < 0L) fastReturnSince = now
            if (now - fastReturnSince >= config.fastReturnSustainMs) {
                return decideAndSwitch(
                    input, target = NetworkPath.WIFI, trigger = SwitchTrigger.WIFI_RETURN,
                    level = DetectorLevel.OK,
                    reason = "WiFi 우세 복귀 (decisive: score ${wifi.score}≥${config.fastReturnScore}, " +
                        "ΔS +${wifi.score - cell.score}, holdoff 우회)",
                    tau = null,
                )
            }
            return null   // sustain 미충족 — 계속 누적(보수 타이머는 건드리지 않음).
        }
        // 결정적이지 않음 → fast-return 후보 리셋 후 아래 보수 게이트로 진행(fall through).
        fastReturnSince = -1L

        // ── (2) 보수 복귀 게이트(기존 로직 — 변경 없음) ──
        // all-clear "지금" 판정(§6.3 AND, 예측 미사용). holdoff·debounce·sustain 은 시간 조건이라 별도.
        val allClearNow =
            wifi.handlePresent &&
                wifi.detector == DetectorLevel.OK &&              // 백스톱 히스테리시스 USABLE 등가
                (wifi.score - cell.score) >= config.hysteresisH &&
                now >= fleeHoldoffUntilMs                         // flee 후 30s holdoff 경과

        if (!allClearNow) {
            // 조건 깨짐 → 디바운스·sustain 리셋(폴 루프에서 단발 실패 시 리셋과 동일). 계속 감시.
            resetReturnTimers()
            return null
        }

        // 3s 디바운스: all-clear 가 처음 참이 된 시각 기준.
        if (wifiReturnDebounceSince < 0L) wifiReturnDebounceSince = now
        if (now - wifiReturnDebounceSince < config.wifiReturnDebounceMs) return null

        // 7s 연속 sustain: 디바운스 통과 후 sustain 시작. 매 tick 재평가(폴 루프).
        if (wifiReturnSustainSince < 0L) wifiReturnSustainSince = now
        if (now - wifiReturnSustainSince < config.wifiReturnSustainMs) return null

        // 7s 연속 all-clear 충족 → WiFi 복귀 전환.
        return decideAndSwitch(
            input, target = NetworkPath.WIFI, trigger = SwitchTrigger.WIFI_RETURN,
            level = DetectorLevel.OK,
            reason = "WiFi 복귀 (3s+7s sustain, ΔS +${wifi.score - cell.score}≥H ${config.hysteresisH})",
            tau = null,
        )
    }

    // ────────────────────────────── 전환 실행(가상) ──────────────────────────────

    /**
     * 전환 결정 방출 + (가상) 실행. Phase 2: SWITCHING 진입 → switchExecutor 호출 → 성공 시 target ACTIVE
     * 로 복귀(가상 성공), 실패 시 §6.4 백오프/lockout.
     *
     * @param bypassSuppress 진입 가드에서 억제창을 무시(활성 급사·MANUAL failover 등 긴급 — F4)하고 발화할 수
     *        있음을 뜻한다. **성공 후 억제창 설정 여부와는 무관하다**(R2): cold-start 억제는 전환 종류와 관계없이
     *        항상 필요하므로 성공 시 always suppressUntilMs 를 설정한다. 현재 CRITICAL·급사·MANUAL 경로는 모두
     *        억제창 검사보다 앞에 있어 진입 가드로서의 bypassSuppress 는 실질 분기 없이 문서적 의미만 갖는다.
     */
    private fun decideAndSwitch(
        input: FsmInput,
        target: NetworkPath,
        trigger: SwitchTrigger,
        level: DetectorLevel,
        reason: String,
        tau: Double?,
        bypassSuppress: Boolean = false,
    ): SwitchDecision {
        val now = input.nowMs
        val from = phase
        val fromPath = activePath
        val scoreActive = fromPath?.let { snapshotFor(it, input).score } ?: 0
        val scoreTarget = snapshotFor(target, input).score

        val decision = SwitchDecision(
            target = target, reason = reason, trigger = trigger, triggerLevel = level,
            scoreActive = scoreActive, scoreTarget = scoreTarget, tau = tau, dryRun = true,
        )

        // SWITCHING 진입(§6.1 상태도) — 결정 이벤트 로깅.
        logEvent(
            DecisionEvent(
                ts = now, from = from, to = FsmPhase.SWITCHING, reason = "SWITCH_DECIDED: $reason",
                trigger = trigger, scoreWifi = input.wifi.score, scoreCell = input.cell.score,
                tau = tau, dryRun = true, detail = "target=$target",
            )
        )
        phase = FsmPhase.SWITCHING
        intendedPath = target

        // switchExecutor 호출(Phase 2 기본=가상 성공). Phase 3 에서 Switcher 로 교체.
        val ok = switchExecutor(decision)
        if (ok) {
            // 가상 성공 → target ACTIVE. onSwitched(ts)로 억제창 시작(§6.4·§5).
            failAttempts = 0
            backoffUntilMs = 0L
            activePath = target
            intendedPath = target
            phase = if (target == NetworkPath.WIFI) FsmPhase.WIFI_ACTIVE else FsmPhase.CELL_ACTIVE
            resetTriggerTimers()
            // R2: 전환 성공 후 억제창은 **항상** 설정(전환 종류 무관 — cold-start 스파이크 억제 목적, §6.4).
            // bypassSuppress 는 진입 가드 의미로만 남는다(위 문서 참고).
            suppressUntilMs = now + config.switchSuppressMs
            onSwitched(now)

            // flee holdoff: WiFi→CELL 이탈(flee) 시 30s holdoff 래치(§6.3·6.4) — 복귀 핑퐁 방지.
            if (target == NetworkPath.CELLULAR && trigger != SwitchTrigger.MANUAL_FAILOVER) {
                fleeHoldoffUntilMs = now + config.fleeHoldoffMs
            }
            logEvent(
                DecisionEvent(
                    ts = now, from = FsmPhase.SWITCHING, to = phase, reason = "SWITCH_VERIFIED(dryRun): $reason",
                    trigger = trigger, scoreWifi = input.wifi.score, scoreCell = input.cell.score,
                    tau = tau, dryRun = true, detail = "가상 성공 → $target ACTIVE",
                )
            )
        } else {
            // 전환 실패(§6.4): 백오프 1→2→4s, 3회 후 30s lockout. 원경로 유지.
            handleSwitchFailure(input, decision)
        }
        return decision
    }

    /** 전환 실패 처리(§6.4·F1). 백오프·lockout·SWITCH_FAILED 상태 표기, 원경로 유지. */
    private fun handleSwitchFailure(input: FsmInput, decision: SwitchDecision) {
        val now = input.nowMs
        // A failed quality-driven candidate returns to the still-live source. If the source handle
        // has disappeared, however, the only valid routing intent is the surviving target.
        intendedPath = activePath
            ?.takeIf { snapshotFor(it, input).handlePresent }
            ?: decision.target
        failAttempts++
        phase = FsmPhase.SWITCH_FAILED
        if (failAttempts >= config.maxAttempts) {
            lockoutUntilMs = now + config.lockoutMs
            backoffUntilMs = 0L
            logEvent(
                DecisionEvent(
                    ts = now, from = FsmPhase.SWITCHING, to = FsmPhase.SWITCH_FAILED,
                    reason = "SWITCH_FAILED: ${decision.reason}", trigger = decision.trigger,
                    scoreWifi = input.wifi.score, scoreCell = input.cell.score, tau = decision.tau,
                    dryRun = true, detail = "실패 ${failAttempts}회 → ${config.lockoutMs}ms lockout",
                )
            )
        } else {
            val backoff = config.backoffMs[(failAttempts - 1).coerceIn(0, config.backoffMs.lastIndex)]
            backoffUntilMs = now + backoff
            logEvent(
                DecisionEvent(
                    ts = now, from = FsmPhase.SWITCHING, to = FsmPhase.SWITCH_FAILED,
                    reason = "SWITCH_FAILED: ${decision.reason}", trigger = decision.trigger,
                    scoreWifi = input.wifi.score, scoreCell = input.cell.score, tau = decision.tau,
                    dryRun = true, detail = "실패 ${failAttempts}회 → 백오프 ${backoff}ms",
                )
            )
        }
    }

    /** SWITCH_FAILED 에서 백오프/lockout 만료 후 원경로 ACTIVE 로 복귀 표기(§6.1 롤백 성공). */
    private fun restoreActiveAfterFailure(input: FsmInput) {
        val active = activePath
        if (active == null) { phase = FsmPhase.INIT; return }
        phase = if (active == NetworkPath.WIFI) FsmPhase.WIFI_ACTIVE else FsmPhase.CELL_ACTIVE
    }

    // ────────────────────────────── F7 동결 ──────────────────────────────

    /** F7(§A12): 두 경로 동시 연속 타임아웃 ≥ 임계 → 동결. 한쪽이라도 회복(streak<임계)이면 해제. */
    private fun updateFreeze(input: FsmInput) {
        val bothTimingOut =
            input.wifi.timeoutStreak >= config.timeoutStreakFreeze &&
                input.cell.timeoutStreak >= config.timeoutStreakFreeze
        if (bothTimingOut && !frozen) {
            frozen = true
            logTransition(
                input.nowMs, phase, phase, "F7 동결 — 양경로 동시 타임아웃(streak≥${config.timeoutStreakFreeze})",
                null, null, detail = "RTT·PREEMPTIVE 트리거 동결, 라디오 백스톱만 유효",
            )
        } else if (!bothTimingOut && frozen) {
            frozen = false
            logTransition(
                input.nowMs, phase, phase, "F7 해제 — 한쪽 프로브 성공",
                null, null, detail = "wifiStreak=${input.wifi.timeoutStreak} cellStreak=${input.cell.timeoutStreak}",
            )
        }
    }

    // ────────────────────────────── 헬퍼 ──────────────────────────────

    /**
     * 디바운스 경과 판정. 후보 시작 시각이 없으면 지금 찍고 false(아직), 있으면 경과 여부 반환.
     * @param since 후보 시작 시각 프로퍼티 참조(-1=미시작).
     */
    private fun debounceElapsed(since: kotlin.reflect.KMutableProperty0<Long>, now: Long, ms: Long): Boolean {
        if (since.get() < 0L) since.set(now)
        return now - since.get() >= ms
    }

    private fun resetTriggerTimers() {
        degradedSince = -1L; preemptiveSince = -1L; l2Since = -1L
        resetReturnTimers()
    }

    private fun resetReturnTimers() {
        wifiReturnDebounceSince = -1L; wifiReturnSustainSince = -1L; fastReturnSince = -1L
    }

    private fun transitionTo(newPhase: FsmPhase, newActive: NetworkPath?, now: Long, reason: String, input: FsmInput) {
        val from = phase
        phase = newPhase
        activePath = newActive
        intendedPath = newActive
        if (newPhase != FsmPhase.INIT) resetTriggerTimers()
        logEvent(
            DecisionEvent(
                ts = now, from = from, to = newPhase, reason = reason, trigger = null,
                scoreWifi = input.wifi.score, scoreCell = input.cell.score, tau = null, dryRun = true,
            )
        )
    }

    private fun logStay(input: FsmInput, reason: String) {
        logEvent(
            DecisionEvent(
                ts = input.nowMs, from = phase, to = phase, reason = "STAY: $reason", trigger = null,
                scoreWifi = input.wifi.score, scoreCell = input.cell.score, tau = null, dryRun = true,
            )
        )
    }

    private fun logTransition(
        now: Long, from: FsmPhase, to: FsmPhase, reason: String,
        trigger: SwitchTrigger?, tau: Double?, detail: String? = null,
    ) {
        logEvent(
            DecisionEvent(
                ts = now, from = from, to = to, reason = reason, trigger = trigger,
                scoreWifi = 0, scoreCell = 0, tau = tau, dryRun = true, detail = detail,
            )
        )
    }

    private fun logEvent(e: DecisionEvent) {
        events.addLast(e)
        while (events.size > config.eventBufferSize) events.removeFirst()
    }

    private fun snapshotFor(path: NetworkPath, input: FsmInput): PathSnapshot =
        if (path == NetworkPath.WIFI) input.wifi else input.cell

    private fun other(path: NetworkPath): NetworkPath =
        if (path == NetworkPath.WIFI) NetworkPath.CELLULAR else NetworkPath.WIFI

    private fun fmtTau(tau: Double?): String =
        tau?.let { String.format(java.util.Locale.ROOT, "%.2fs", it) } ?: "n/a"
}
