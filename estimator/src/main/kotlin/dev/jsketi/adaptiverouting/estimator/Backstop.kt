package dev.jsketi.adaptiverouting.estimator

/**
 * 백스톱(반응형) 검출기 (산출물 B §6.3 표). **원시값 기준** — 필터·전처리와 완전 독립.
 *
 * 예측 계층(필터 포함)이 어떤 방식으로 고장 나도 독립적으로 동작하도록,
 * 입력은 항상 원시 측정치(z_raw)와 벽시계 밀리초(주입)만 사용한다(§6.3).
 *
 * 규칙(§6.3 표):
 * | RSSI 긴급  | 원시 ≤ -72 dBm            | CRITICAL(즉시)    |
 * | RSSI 약신호 | 원시 ≤ -67 dBm, 2연속‖1 s | DEGRADED          |
 * | RSSI 복귀  | 원시 ≥ -60 dBm            | (히스테리시스 복귀) |
 * | RTT 심각   | 원시 ≥ 600 ms            | CRITICAL(즉시)    |
 * | RTT 열화   | 원시 ≥ 350 ms, sustain 1s | DEGRADED          |
 * | loss 급증  | p̂ ≥ 0.3, sustain 1 s     | DEGRADED          |
 * | 경로 사망   | 프로브 연속 타임아웃 ≥ 3    | CRITICAL(즉시)    |
 *
 * RSSI 디바운스·래치는 MoQ NetworkManagerImpl.updateWifiHealth() 의미론을 그대로 옮긴다:
 * - 약신호(≤-67): weakStreak≥2 **또는** sustainedMs≥1000 이면 WEAK(F3 — AND가 아니라 OR).
 * - 중간 대역(-67<z<-60): 약신호 streak/sustain **리셋**(비연속을 연속으로 세지 않음, F4-a),
 *   단 이미 발화한 WEAK/CRITICAL은 z≥-60 복귀 전까지 **래치 유지**(F4-b, "이전 상태 유지").
 * - 긴급(≤-72): 즉시 CRITICAL이지만 streak은 계속 카운트(MoQ "추적은 유지", F4-c), 래치도 진입.
 * - 복귀(≥-60): 래치·streak·sustain 전부 해제(F4).
 *
 * 각 채널 유형(RSSI형/RTT형)은 별도 인스턴스로 쓴다.
 *
 * @param cfg 백스톱 임계 설정 (§10.1, MoQ 검증값).
 */
class BackstopDetector(private val cfg: BackstopConfig = BackstopConfig()) {

    // ── RSSI형 상태 ──
    /** RSSI 약신호 연속 카운터(weakStreak) 및 sustain 시작 시각(weakSince0Ms). */
    private var rssiWeakCount = 0
    private var rssiWeakStartMs = 0L
    /**
     * DEGRADED/CRITICAL 발화 래치(F4). MoQ의 "이전 상태 유지" 히스테리시스에 대응.
     * true인 동안 중간 대역(-67<z<-60)에서도 DEGRADED를 유지하며, z≥-60(복귀) 시에만 해제한다.
     */
    private var degradedLatched = false

    // ── RTT형 상태 ──
    private var rttDegradedStartMs = -1L   // -1 = 미시작

    // ── loss 상태 ──
    private var lossStartMs = -1L

    /**
     * RSSI형 원시 샘플 1건 평가 (§6.3, MoQ updateWifiHealth 의미론).
     * @param zRaw   원시 RSSI (dBm).
     * @param nowMs  주입 벽시계(ms).
     * @return 백스톱 등급과 사유.
     */
    fun evalRssi(zRaw: Double, nowMs: Long): BackstopVerdict {
        // 복귀(≥-60): 래치·약신호 추적 전부 해제 → OK (F4-b clear).
        if (zRaw >= cfg.rssiRecover) {
            degradedLatched = false
            rssiWeakCount = 0
            rssiWeakStartMs = 0L
            return BackstopVerdict(DetectorLevel.OK, null)
        }
        // 긴급(≤-72): 매 샘플 즉시 CRITICAL. streak은 계속 카운트(F4-c, MoQ "추적은 유지"), 래치 진입.
        if (zRaw <= cfg.rssiCritical) {
            if (rssiWeakCount == 0) rssiWeakStartMs = nowMs
            rssiWeakCount++
            degradedLatched = true
            return BackstopVerdict(DetectorLevel.CRITICAL, "RSSI<=${cfg.rssiCritical}(긴급)")
        }
        // 약신호(≤-67, >-72): weakStreak≥2 ‖ sustain≥1s → DEGRADED (F3 OR).
        if (zRaw <= cfg.rssiWeak) {
            if (rssiWeakCount == 0) rssiWeakStartMs = nowMs
            rssiWeakCount++
            val sustained = rssiWeakCount >= 2 ||
                (nowMs - rssiWeakStartMs) >= cfg.rssiWeakSustainMs
            return if (sustained) {
                degradedLatched = true
                BackstopVerdict(DetectorLevel.DEGRADED, "RSSI<=${cfg.rssiWeak}(2연속‖1s)")
            } else if (degradedLatched) {
                // 디바운스 미충족이나 이미 래치됨 → 이전 DEGRADED 유지(F4-b, MoQ "이전 상태 유지").
                BackstopVerdict(DetectorLevel.DEGRADED, "latched(hysteresis)")
            } else {
                BackstopVerdict(DetectorLevel.OK, null)
            }
        }
        // 중간 대역(-67<z<-60): 약신호 추적 리셋(비연속 누적 방지, F4-a).
        // 단 래치돼 있으면 DEGRADED 유지(F4-b — z≥-60 전까지 풀리지 않음).
        rssiWeakCount = 0
        rssiWeakStartMs = 0L
        return if (degradedLatched) {
            BackstopVerdict(DetectorLevel.DEGRADED, "latched(hysteresis)")
        } else {
            BackstopVerdict(DetectorLevel.OK, null)
        }
    }

    /**
     * RTT형 원시 샘플 1건 평가 (§6.3). 타임아웃 tick은 evalRtt를 호출하지 않고
     * 경로 사망(loss streak)으로 처리한다(§13 의사코드).
     * @param zRaw   원시 RTT (ms).
     * @param nowMs  주입 벽시계(ms).
     */
    fun evalRtt(zRaw: Double, nowMs: Long): BackstopVerdict {
        // 심각: 즉시 CRITICAL
        if (zRaw >= cfg.rttCritical) {
            rttDegradedStartMs = -1L
            return BackstopVerdict(DetectorLevel.CRITICAL, "RTT>=${cfg.rttCritical}(심각)")
        }
        // 열화: 350 이상 sustain 1s → DEGRADED
        if (zRaw >= cfg.rttDegraded) {
            if (rttDegradedStartMs < 0L) rttDegradedStartMs = nowMs
            val sustained = (nowMs - rttDegradedStartMs) >= cfg.rttDegradedSustainMs
            return if (sustained) {
                BackstopVerdict(DetectorLevel.DEGRADED, "RTT>=${cfg.rttDegraded}(sustain 1s)")
            } else {
                BackstopVerdict(DetectorLevel.OK, null)
            }
        }
        // 정상 → sustain 리셋
        rttDegradedStartMs = -1L
        return BackstopVerdict(DetectorLevel.OK, null)
    }

    /**
     * loss 급증 평가 (§6.3): triggerValue ≥ 0.3 sustain 1s → DEGRADED.
     * triggerValue는 LossEstimator.triggerValue() = min(p̂, Wilson상한).
     */
    fun evalLoss(triggerValue: Double, nowMs: Long): BackstopVerdict {
        if (triggerValue >= cfg.lossDegraded) {
            if (lossStartMs < 0L) lossStartMs = nowMs
            val sustained = (nowMs - lossStartMs) >= cfg.lossDegradedSustainMs
            return if (sustained) {
                BackstopVerdict(DetectorLevel.DEGRADED, "loss>=${cfg.lossDegraded}(sustain 1s)")
            } else {
                BackstopVerdict(DetectorLevel.OK, null)
            }
        }
        lossStartMs = -1L
        return BackstopVerdict(DetectorLevel.OK, null)
    }

    /**
     * 경로 사망 평가 (§6.3): 프로브 연속 타임아웃 ≥ 3 → 즉시 CRITICAL.
     */
    fun evalTimeoutStreak(streak: Int): BackstopVerdict {
        return if (streak >= cfg.timeoutStreakCritical) {
            BackstopVerdict(DetectorLevel.CRITICAL, "타임아웃streak>=${cfg.timeoutStreakCritical}(경로사망)")
        } else {
            BackstopVerdict(DetectorLevel.OK, null)
        }
    }

    fun reset() {
        rssiWeakCount = 0; rssiWeakStartMs = 0L; degradedLatched = false
        rttDegradedStartMs = -1L; lossStartMs = -1L
    }
}

/** 백스톱 판정 결과. reason은 발화 시에만 채워짐(OK면 null). */
data class BackstopVerdict(val level: DetectorLevel, val reason: String?)
