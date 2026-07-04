package dev.jsketi.adaptiverouting.data.log

/**
 * SAMPLE 이벤트 JSONL 필드 키 + CSV 컬럼 정의 (산출물 A §10 / 산출물 B §12.2 재생 하니스 스키마).
 *
 * SAMPLE 이벤트는 경로(WIFI/CELLULAR)별로 1건 기록되며, 원시 최신값 + Estimator 집계(PathQuality)를 담는다.
 * CSV 내보내기(튜닝용)는 이 SAMPLE 로그를 재생 하니스 입력 스키마
 * `ts, path, kind, raw, level, vel, acc, sigma_v, tau, score` 로 변환한다.
 *
 * ## kind·raw 매핑 (설계 결정)
 * 산출물 A §10 signal_samples 는 "0.5s×채널"(채널=kind) 단위지만, 앱의 Estimator 출력([PathQuality])은
 * **경로 집계**(level/vel/acc/τ/score 가 경로 대표값)라 채널별 분해값을 그대로 갖고 있지 않다. 재생 하니스는
 * 경로 대표 궤적(level·vel·acc·τ·score)만 소비하므로, CSV 는 **경로당 1행**을 내보내고 `kind` 는 그 경로의
 * 대표 raw 소스(WiFi=RSSI, 셀=RSRP)를, `raw` 는 그 원시 최신값을 싣는다. 채널 분해가 필요해지면(Phase 후반
 * SINR 채널 등) SAMPLE 에 kind별 raw 를 추가하고 CSV 를 kind별 다중 행으로 확장한다.
 */
internal object SampleSchema {

    // ── JSONL SAMPLE 필드 키 (DiagLogger.logSampleTick 이 채우고, CSV 변환기가 읽음) ──
    // 주의: 공통 필드 level(로그레벨)과의 키 충돌을 피하려고 x̂ 는 "xhat" 키를 쓴다(CSV 컬럼명은 level 유지).
    const val K_PATH = "path"          // "WIFI" | "CELLULAR"
    const val K_KIND = "kind"          // 대표 원시 소스 채널: "RSSI"(WiFi) | "RSRP"(셀)
    const val K_RAW = "raw"            // 원시 최신값(dBm 등). null 가능.
    const val K_LEVEL = "xhat"         // x̂ (Kalman level). CSV 컬럼명은 "level". null 가능.
    const val K_VEL = "vel"            // v̂. null 가능.
    const val K_ACC = "acc"            // â. null 가능.
    const val K_SIGMA_V = "sigma_v"    // σ_v. null 가능.
    const val K_TAU = "tau"            // τ(초). null=도달 없음.
    const val K_SCORE = "score"        // 0~100.
    const val K_DETECTOR = "detector"  // OK|PREEMPTIVE|DEGRADED|CRITICAL (진단용, CSV 미포함).
    const val K_WARMED_UP = "warmedUp" // 워밍업 완료(진단용, CSV 미포함).
    const val K_REASONS = "reasons"    // 발화 사유 배열(진단용, CSV 미포함).
    const val K_TIMEOUT_STREAK = "timeoutStreak" // 연속 프로브 타임아웃(진단용, CSV 미포함).

    // 원시 최신 부가값(진단용, CSV 미포함) — 셀 요약·RTT 등 오류 맥락 파악용.
    const val K_RSSI = "rssi"
    const val K_RSRP = "rsrp"
    const val K_SINR = "sinr"

    /** CSV 헤더(재생 하니스 입력 스키마, 산출물 B §12.2 / A §10). 순서 고정. */
    const val CSV_HEADER = "ts,path,kind,raw,level,vel,acc,sigma_v,tau,score"

    /** CSV 컬럼 대응 JSONL 키 순서(ts 는 공통 필드에서 추출). */
    val CSV_VALUE_KEYS = listOf(K_PATH, K_KIND, K_RAW, K_LEVEL, K_VEL, K_ACC, K_SIGMA_V, K_TAU, K_SCORE)
}
