package dev.jsketi.adaptiverouting.domain.usecase

import dev.jsketi.adaptiverouting.domain.model.DetectorLevel
import dev.jsketi.adaptiverouting.domain.model.NetworkPath

/**
 * Decision FSM 데이터 모델 (산출물 A §6, 산출물 B §9.3).
 *
 * FSM 코어([RoutingDecisionEngine])는 **안드로이드 API 0의 순수 Kotlin**이다(§3 인터페이스, §5 제약).
 * 시각·입력을 인자로 주입받아 결정론적으로 동작하므로 유닛 테스트가 시간 주입만으로 재현 가능하다.
 * 이 파일은 그 입력([FsmInput]/[PathSnapshot])·출력([FsmState]/[SwitchDecision]/[DecisionEvent])을 정의한다.
 */

/**
 * FSM 상태 (산출물 A §6.1 상태도).
 *
 * INIT → (wifi 핸들+검증 OK) WIFI_ACTIVE / (wifi 없음·cell만) CELL_ACTIVE.
 * *_ACTIVE → SWITCHING(target) → 성공 시 target 의 *_ACTIVE / 실패 시 SWITCH_FAILED.
 * 양 핸들 소실 → NO_PATH → 핸들 재획득 시 INIT.
 *
 * MANUAL 모드는 이 상태와 **직교**한다(§6.1 note) — [FsmState.manual] 플래그로 표현하고 상태값 자체는
 * WIFI_ACTIVE/CELL_ACTIVE 를 그대로 쓴다.
 */
enum class FsmPhase { INIT, WIFI_ACTIVE, CELL_ACTIVE, SWITCHING, SWITCH_FAILED, NO_PATH }

/**
 * FSM 외부 노출 상태.
 *
 * @param phase     현 상태 단계.
 * @param activePath 현재 활성(논리) 경로 — *_ACTIVE 에서 유효, SWITCHING 중에는 전환 출발 경로.
 * @param intendedPath 앱이 현재 테더링에 사용하려는 경로. 급사 전환 실행이 실패해도 사라진
 *        [activePath]가 아니라 생존 목표 경로를 유지해 UI와 재시도 의도를 정확히 나타낸다.
 * @param switchingTo SWITCHING 중 목표 경로(아니면 null).
 * @param manual    MANUAL 모드 여부(상태와 직교, §6.1).
 * @param manualPath MANUAL 모드에서 사용자가 고정한 경로(manual=true 일 때 유효).
 * @param lockoutUntilMs 전환 실패 3회 후 lockout 종료 시각(ms). 0 = lockout 아님(§6.4).
 * @param frozen    F7 동결 여부(양경로 동시 연속 타임아웃, §A12·§12-F7).
 */
data class FsmState(
    val phase: FsmPhase,
    val activePath: NetworkPath?,
    val intendedPath: NetworkPath?,
    val switchingTo: NetworkPath? = null,
    val manual: Boolean = false,
    val manualPath: NetworkPath? = null,
    val lockoutUntilMs: Long = 0L,
    val frozen: Boolean = false,
)

/** 운용 모드 (산출물 A §3 Mode). MANUAL 은 지정 경로를 유지한다(트리거 평가 정지, §6.1). */
sealed interface Mode {
    /** 자동 판정(기본). */
    object Auto : Mode
    /** 수동 고정 — [path] 를 유지. 핸들 소실 시 자동 failover 는 [autoFailover] 로 제어(§6.1). */
    data class Manual(val path: NetworkPath, val autoFailover: Boolean = true) : Mode
}

/**
 * 경로 1개의 tick 스냅샷 (FSM 입력).
 *
 * Estimator 출력([dev.jsketi.adaptiverouting.domain.model.PathQuality])의 판정 필요 필드 +
 * FSM 전용 필드(핸들 존재, 연속 타임아웃 streak)를 담는다. streak 은 PathQuality 에 노출되지 않으므로
 * 어댑터가 Estimator.loss.timeoutStreak 에서 직접 읽어 채운다(F7 입력, §A12).
 *
 * @param detector 융합 검출기 등급(§9.1). @param score 종합 점수 0~100(§9.2).
 * @param warmedUp 전 채널 워밍업 완료(§B3.3 — 예측 트리거 게이트). @param tau 대표 τ(초, null=도달 없음).
 * @param handlePresent 이 경로의 네트워크 핸들 존재 여부(WarmKeeper). @param timeoutStreak 연속 프로브 타임아웃 수(§6.3·F7).
 * @param radioBackstop 라디오(RSSI) 백스톱 등급(F7 동결 예외용, §A12). 융합 detector 는 RTT/loss 를 섞으므로
 *        "라디오 백스톱만 유효"(F7)를 판정하려면 라디오 소스만 분리해야 한다. 어댑터가 reasons 에서 RSSI 백스톱을
 *        추출해 채운다. RSRP/SINR 은 백스톱이 없으므로(§B6.3 표) 셀 경로는 항상 OK.
 */
data class PathSnapshot(
    val detector: DetectorLevel,
    val score: Int,
    val warmedUp: Boolean,
    val tau: Double?,
    val handlePresent: Boolean,
    val timeoutStreak: Int,
    val radioBackstop: DetectorLevel = DetectorLevel.OK,
)

/**
 * 한 tick 의 FSM 입력 스냅샷 (0.5s 주기 주입, 산출물 A §6 데이터 흐름).
 *
 * @param nowMs    주입 벽시계(ms) — 순수 코어라 시각을 인자로 받는다(§5 제약).
 * @param wifi     WiFi 경로 스냅샷. @param cell 셀 경로 스냅샷.
 * @param osDefaultPath OS 기본 송신 경로(참고·로깅용). @param scores 경로별 점수는 각 PathSnapshot 에 포함.
 */
data class FsmInput(
    val nowMs: Long,
    val wifi: PathSnapshot,
    val cell: PathSnapshot,
    val osDefaultPath: NetworkPath?,
)

/**
 * 전환 결정 (산출물 A §3 SwitchCommand + 파라미터 스냅샷).
 *
 * Phase 2 에서는 이 결정을 **방출만 하고 실제 전환은 하지 않는다**(dryRun=true). Phase 3 에서
 * Switcher 를 [RoutingDecisionEngine] 의 switchExecutor 콜백에 연결하면 이 지점만 교체된다.
 *
 * @param target      전환 목표 경로.
 * @param reason      사유 문자열(§6.2 트리거 표의 사유 + 점수차 — UI 전환 로그 표시용, §A11).
 * @param trigger     트리거 종류(§6.2/§6.3 표와 1:1).
 * @param triggerLevel 검출기 등급(활성 경로 기준).
 * @param scoreActive 결정 시점 활성 경로 점수. @param scoreTarget 목표 경로 점수.
 * @param tau         활성 경로 대표 τ(선제 전환 판정 원자료, §B6.2). null=해당 없음.
 * @param dryRun      Phase 2 로깅 전용 표기(true). Phase 3 실전환 시 false.
 */
data class SwitchDecision(
    val target: NetworkPath,
    val reason: String,
    val trigger: SwitchTrigger,
    val triggerLevel: DetectorLevel,
    val scoreActive: Int,
    val scoreTarget: Int,
    val tau: Double?,
    val dryRun: Boolean = true,
)

/**
 * 전환 트리거 종류 (산출물 A §6.2 WIFI→CELL 표 + §6.3 복귀 + failover).
 *
 * - [CRITICAL]   백스톱 즉시(디바운스 0) — RSSI≤-72·RTT≥600·연속타임아웃≥3·핸들 lost.
 * - [DEGRADED]   200ms 디바운스 + S_cell≥S_floor.
 * - [PREEMPTIVE] 200ms 디바운스 + S_floor + S_cell > S_wifi(예측).
 * - [L2_SCORE]   S_cell − S_wifi ≥ H 가 D 지속(정상상태 최적화).
 * - [WIFI_RETURN] 셀→WiFi 복귀 게이트(§6.3, 예측 미사용).
 * - [MANUAL_FAILOVER] MANUAL 지정 경로 핸들 소실 시 자동 failover(§6.1).
 */
enum class SwitchTrigger { CRITICAL, DEGRADED, PREEMPTIVE, L2_SCORE, WIFI_RETURN, MANUAL_FAILOVER }

/**
 * 결정·상태 전이 로그 이벤트 (산출물 A §6 로깅 요구, §10 events 스키마 대응 — Room 영속화는 Phase 2b).
 *
 * @param ts        발생 시각(ms). @param from 이전 상태 단계. @param to 이후 상태 단계.
 * @param reason    사유 문자열. @param trigger 트리거(전환 결정이면 채워짐, 순수 상태 전이면 null).
 * @param scoreWifi 로깅 시 WiFi 점수. @param scoreCell 셀 점수(점수쌍, §A11 "점수차").
 * @param tau       활성 경로 τ. @param dryRun 가상 전환 표기.
 * @param detail    부가 설명(F7 동결/해제·failover·lockout 등).
 */
data class DecisionEvent(
    val ts: Long,
    val from: FsmPhase,
    val to: FsmPhase,
    val reason: String,
    val trigger: SwitchTrigger?,
    val scoreWifi: Int,
    val scoreCell: Int,
    val tau: Double?,
    val dryRun: Boolean,
    val detail: String? = null,
)

/**
 * FSM 안정화·정책 파라미터 (산출물 A §6.4 표, 산출물 B §9.3·§10.1).
 *
 * 기본값은 설계 문서의 검증값(MoQ 계승)이다. 유닛 테스트는 이 값을 축소 주입해 결정론을 유지한다.
 *
 * @param cellFallbackDebounceMs WIFI→CELL 디바운스(§6.4: 200ms).
 * @param wifiReturnDebounceMs   복귀 디바운스(§6.4: 3s).
 * @param wifiReturnSustainMs    복귀 연속 sustain(§6.3·6.4: 7s). 1s 폴 재평가로 단발 실패 리셋(MoQ 패턴).
 * @param fleeHoldoffMs          flee 후 holdoff(§6.4: 30s).
 *
 * ### fast-return(WiFi 우세 복귀) — 보수 게이트 앞단 비대칭 예외 (§A6.3·산출물 B §6.4)
 * WiFi 가 **강하고(score·detector OK)·빠르고(프로브 정상=timeoutStreak 0)·워밍업**됐을 때에 한해 30s
 * holdoff·7s sustain 을 우회해 빠르게 복귀한다(실기기 로그: WiFi 가 -35dBm·score 90+ 로 아주 강해져도
 * 총 ~40s 걸려 "복귀 안 됨" 체감). "강함+빠름"을 **둘 다** 요구하므로 간섭으로 이탈 후 RSSI 만 회복되고
 * RTT/프로브가 여전히 나쁜 경우엔 timeoutStreak>0 또는 score<fastReturnScore 로 발화하지 않아 핑퐁을 막는다
 * — 복귀 비대칭 원칙(산출물 B §6.4)과 상충하지 않는다(여전히 보수 조건, 단 "결정적으로 좋음"에 한해 빠르게).
 * score = RSSI 0.4 + RTT 0.4 + loss 0.2(§B9.2)이므로 score 문턱 하나로 강함·빠름을 동시에 요구하는 효과.
 * @param fastReturnScore        fast-return WiFi 절대 품질 문턱(강함+빠름 복합, §B9.2). 기본 80.
 * @param fastReturnMargin       fast-return 최소 우위 마진 S_wifi−S_cell(WiFi 선호하되 최소 우위 요구). 기본 10.
 * @param fastReturnSustainMs    fast-return 단발 흔들림 방지용 짧은 연속 확인. 기본 3s(보수 sustain 7s 대비 축소).
 * @param switchSuppressMs       전환 후 판정 억제창(§6.4: 3s) — onSwitched(ts) 로 Estimator 와 동기화.
 * @param hysteresisH            L2 마진 H(§B9.3·10.1: 15점). 복귀 게이트 S_wifi−S_cell≥H 에도 사용.
 * @param dwellMs                L2 dwell D(§B9.3: 5s).
 * @param scoreFloor             대상 경로 최저 점수 S_floor(§B9.3: 30).
 * @param backoffMs              전환 실패 백오프 순서(§6.4: 1→2→4s).
 * @param maxAttempts            lockout 진입 전 최대 시도(§6.4: 3회).
 * @param lockoutMs              lockout 지속(§6.4: 30s).
 * @param timeoutStreakFreeze    F7 동결 진입 streak(각 경로, §A12: ≥3).
 * @param eventBufferSize        결정 로그 링버퍼 용량(§A11: 최근 200건).
 */
data class FsmConfig(
    val cellFallbackDebounceMs: Long = 200L,
    val wifiReturnDebounceMs: Long = 3_000L,
    val wifiReturnSustainMs: Long = 7_000L,
    val fleeHoldoffMs: Long = 30_000L,
    val fastReturnScore: Int = 80,
    val fastReturnMargin: Int = 10,
    val fastReturnSustainMs: Long = 3_000L,
    val switchSuppressMs: Long = 3_000L,
    val hysteresisH: Int = 15,
    val dwellMs: Long = 5_000L,
    val scoreFloor: Int = 30,
    val backoffMs: List<Long> = listOf(1_000L, 2_000L, 4_000L),
    val maxAttempts: Int = 3,
    val lockoutMs: Long = 30_000L,
    val timeoutStreakFreeze: Int = 3,
    val eventBufferSize: Int = 200,
)
