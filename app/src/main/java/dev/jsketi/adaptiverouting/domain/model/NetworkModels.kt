package dev.jsketi.adaptiverouting.domain.model

// 산출물 A §3 데이터 모델 — 그대로 이식. Phase 1 이후 Collector/Estimator가 채운다.

/** 라우팅 대상 경로. */
enum class NetworkPath { WIFI, CELLULAR }

/** 라디오 신호 종류. */
enum class SignalKind { RSSI, RSRP, SINR }

/** Estimator 검출기 레벨 (산출물 A §3·§6.2). */
enum class DetectorLevel { OK, PREEMPTIVE, DEGRADED, CRITICAL }

/** Collector가 방출하는 라디오 원시 샘플. */
data class RadioSample(
    val ts: Long,
    val path: NetworkPath,
    val kind: SignalKind,
    val value: Double,
)

/** PathProber가 방출하는 능동 프로브 결과. */
data class ProbeResult(
    val ts: Long,
    val path: NetworkPath,
    val seq: Long,
    val rttMs: Double?,
    val timeout: Boolean,
)

/** Estimator 출력 — 경로별 품질 (산출물 A §3, 산출물 B §6·§9). */
data class PathQuality(
    val level: Double?,
    val vel: Double?,
    val acc: Double?,
    val sigmaV: Double?,
    val tauToThresholdS: Double?,   // §B6.1 — null = 임계 도달 없음
    val score: Int,                 // 0~100 (§B9.2)
    val detector: DetectorLevel,    // OK | PREEMPTIVE | DEGRADED | CRITICAL
    val reasons: List<String>,
    val warmedUp: Boolean,
)
