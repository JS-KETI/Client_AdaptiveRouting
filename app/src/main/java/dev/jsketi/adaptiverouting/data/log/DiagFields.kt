package dev.jsketi.adaptiverouting.data.log

import dev.jsketi.adaptiverouting.data.network.CellSignal
import dev.jsketi.adaptiverouting.data.preference.PreferenceSwitchEvent
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.PathQuality
import dev.jsketi.adaptiverouting.domain.usecase.DecisionEvent

/**
 * 도메인 이벤트 → [DiagEvent.fields] 변환 헬퍼 (지침 §2 훅 배선).
 *
 * 각 함수는 순서 있는 (key, value) 리스트를 만든다([JsonlWriter] 가 그대로 직렬화). 핫패스(SAMPLE)는
 * 값 타입을 그대로 넘겨 박싱을 최소화하고, 비핫패스(DECISION/SWITCH)는 가독성 우선으로 구성한다.
 */
internal object DiagFields {

    /**
     * SAMPLE 필드(경로 1개). 원시 최신값 + PathQuality 집계 + streak.
     *
     * @param path    경로.
     * @param quality Estimator 집계(null=아직 없음).
     * @param rawKind 대표 원시 소스 채널명("RSSI"/"RSRP").
     * @param raw     대표 원시 최신값(WiFi=RSSI dBm, 셀=RSRP dBm). null 가능.
     * @param rssi/cell 부가 원시 맥락(진단용).
     * @param timeoutStreak 연속 프로브 타임아웃.
     */
    fun sample(
        path: NetworkPath,
        quality: PathQuality?,
        rawKind: String,
        raw: Double?,
        rssi: Int?,
        cell: CellSignal?,
        timeoutStreak: Int,
    ): List<Pair<String, Any?>> = buildList {
        add(SampleSchema.K_PATH to path.name)
        add(SampleSchema.K_KIND to rawKind)
        add(SampleSchema.K_RAW to raw)
        add(SampleSchema.K_LEVEL to quality?.level)
        add(SampleSchema.K_VEL to quality?.vel)
        add(SampleSchema.K_ACC to quality?.acc)
        add(SampleSchema.K_SIGMA_V to quality?.sigmaV)
        add(SampleSchema.K_TAU to quality?.tauToThresholdS)
        add(SampleSchema.K_SCORE to (quality?.score ?: 0))
        add(SampleSchema.K_DETECTOR to (quality?.detector?.name ?: "OK"))
        add(SampleSchema.K_WARMED_UP to (quality?.warmedUp ?: false))
        add(SampleSchema.K_TIMEOUT_STREAK to timeoutStreak)
        // 부가 원시 맥락(오류 시 상황 파악용) — 결측이면 넣지 않아 라인 길이 절약.
        rssi?.let { add(SampleSchema.K_RSSI to it) }
        cell?.rsrpDbm?.let { add(SampleSchema.K_RSRP to it) }
        cell?.sinrDb?.let { add(SampleSchema.K_SINR to it) }
        val reasons = quality?.reasons.orEmpty()
        if (reasons.isNotEmpty()) add(SampleSchema.K_REASONS to jsonStringArray(reasons))
    }

    /** DECISION 필드 — DecisionEvent 전체(이미 파라미터 스냅샷 포함, 지침 §1). */
    fun decision(e: DecisionEvent): List<Pair<String, Any?>> = listOf(
        "from" to e.from.name,
        "to" to e.to.name,
        "reason" to e.reason,
        "trigger" to e.trigger?.name,
        "scoreWifi" to e.scoreWifi,
        "scoreCell" to e.scoreCell,
        "tau" to e.tau,
        "dryRun" to e.dryRun,
        "detail" to e.detail,
    )

    /** SWITCH 필드 — 기본망 선호 요청·검증·원복·lease 이벤트. */
    fun switch(ev: PreferenceSwitchEvent): List<Pair<String, Any?>> = when (ev) {
        is PreferenceSwitchEvent.Prepared -> listOf(
            "type" to "Prepared", "ok" to ev.ok, "legacyCleanup" to ev.legacyCleanup,
        )
        PreferenceSwitchEvent.Restored -> listOf("type" to "Restored")
        is PreferenceSwitchEvent.Requested -> listOf(
            "type" to "Requested", "target" to ev.target.name,
            "iface" to ev.iface, "reason" to ev.reason,
        )
        is PreferenceSwitchEvent.Verified -> listOf(
            "type" to "Verified", "target" to ev.target.name, "iface" to ev.iface,
            "reason" to ev.reason, "durationMs" to ev.durationMs, "tetherVerified" to ev.tetherVerified,
            "commandApplied" to ev.commandApplied, "pcDataPlaneVerified" to ev.pcDataPlaneVerified,
            "fastPathUsed" to ev.fastPathUsed,
        )
        is PreferenceSwitchEvent.Failed -> listOf(
            "type" to "Failed", "target" to ev.target.name,
            "result" to ev.result.name, "detail" to ev.detail,
        )
        is PreferenceSwitchEvent.RolledBack -> listOf(
            "type" to "RolledBack", "to" to ev.to?.name, "verified" to ev.verified,
        )
        is PreferenceSwitchEvent.Reapplied -> listOf(
            "type" to "Reapplied", "count" to ev.count, "storm" to ev.storm, "detail" to ev.detail,
        )
        is PreferenceSwitchEvent.ReapplyStorm -> listOf("type" to "ReapplyStorm", "detail" to ev.detail)
        is PreferenceSwitchEvent.FailsafeArmed -> listOf("type" to "FailsafeArmed", "leaseMs" to ev.leaseMs)
        is PreferenceSwitchEvent.FastPath -> listOf(
            "type" to "FastPath", "state" to ev.state,
            "target" to ev.target?.name, "detail" to ev.detail,
        )
    }

    /** 기본망 전환 이벤트 → 레벨. */
    fun switchLevel(ev: PreferenceSwitchEvent): DiagLevel = when (ev) {
        is PreferenceSwitchEvent.Failed, is PreferenceSwitchEvent.ReapplyStorm -> DiagLevel.WARN
        is PreferenceSwitchEvent.Prepared -> if (ev.ok) DiagLevel.INFO else DiagLevel.WARN
        else -> DiagLevel.INFO
    }

    /** 문자열 리스트 → JSON 배열 조각(reasons 등 중첩용). [JsonlWriter.RawJson] 으로 그대로 삽입. */
    private fun jsonStringArray(items: List<String>): JsonlWriter.RawJson {
        val sb = StringBuilder(items.sumOf { it.length + 4 } + 2)
        sb.append('[')
        items.forEachIndexed { i, s ->
            if (i > 0) sb.append(',')
            sb.append('"')
            JsonlWriter.appendEscaped(sb, s)
            sb.append('"')
        }
        sb.append(']')
        return JsonlWriter.RawJson(sb.toString())
    }
}
