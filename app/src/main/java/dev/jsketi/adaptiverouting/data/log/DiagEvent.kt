package dev.jsketi.adaptiverouting.data.log

/**
 * 진단 이벤트 카테고리 (지침 §1). JSONL 공통 필드 `cat` 값으로 직렬화된다.
 *
 * - [SAMPLE]    0.5s tick 경로별 실측/추정 스냅샷(재생 하니스 원료 → CSV 변환 대상).
 * - [DECISION]  FSM 전환 결정(사유·τ·점수·트리거·dryRun).
 * - [SWITCH]    Switcher 전환 이벤트(Applied/Verified/Failed/RolledBack/Reapplied/Storm/Guard/Setup/Teardown).
 * - [SHELL]     root 셸 명령 실행(cmd/rc/durationMs/stdout 절단/timedOut/sessionError).
 * - [LEG]       multipath leg generation/readiness/RTT/오류(Phase 0부터 사용).
 * - [SCHEDULER] bonding primary/protect/failover와 policy epoch.
 * - [LIFECYCLE] 서비스·컴포넌트 시작·중지, root available 변화, 모드·토글 변화.
 * - [ERROR]     예외(message + 스택트레이스). 기록 즉시 flush.
 */
enum class DiagCategory { SAMPLE, DECISION, SWITCH, SHELL, LEG, SCHEDULER, LIFECYCLE, ERROR }

/**
 * 로그 레벨 (JSONL 공통 필드 `level`). 필터·중요도 표기용(현재 회전/보존엔 미사용, 재생·조회 편의).
 */
enum class DiagLevel { DEBUG, INFO, WARN, ERROR }

/**
 * 직렬화 대상 진단 이벤트 (지침 §1 공통 필드: ts, cat, level + 카테고리별 필드).
 *
 * 성능(지침 §1 성능 가드): 핫패스에서 이 객체 생성 비용을 낮추려고 **필드를 순서 있는 리스트**로 받는다
 * (맵 X — 순서 보존 + 박싱 최소). [JsonlWriter] 가 이 리스트를 그대로 직렬화한다. 공통 3필드는 직렬화
 * 시점에 앞에 붙인다([DiagLogger] 참고).
 *
 * @param ts    발생 시각(ms, 벽시계). @param cat 카테고리. @param level 레벨.
 * @param fields 카테고리별 (key,value) 목록(공통 3필드 제외). value 규칙은 [JsonlWriter.writeObject] 참고.
 */
data class DiagEvent(
    val ts: Long,
    val cat: DiagCategory,
    val level: DiagLevel,
    val fields: List<Pair<String, Any?>>,
)
