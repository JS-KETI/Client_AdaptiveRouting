package dev.jsketi.adaptiverouting.estimator

import kotlin.math.sqrt

/**
 * 손실(loss) 추정기 (산출물 B §8).
 *
 * 프로브 결과 b_k ∈ {0(성공), 1(손실)}에 대해:
 * - EWMA: p̂_k = α_L·b_k + (1−α_L)·p̂_{k−1} (α_L=0.1, 시상수 ≈ 10 샘플).
 * - 소표본 보정: 직근 창 W=10의 손실수로 Wilson score 상한을 병기.
 * - 트리거 값: min(p̂, Wilson상한) — 표본이 작을 때 EWMA 과신 방지.
 * - 연속 타임아웃 streak: 경로 사망 판정(§6.3, ≥3 → CRITICAL)에 사용.
 *
 * 미분·예측 없음(§8) — 이진 과정의 순시 미분은 무의미.
 *
 * @param cfg loss 설정 (§10.1).
 */
class LossEstimator(private val cfg: LossConfig = LossConfig()) {

    private var ewma = 0.0
    private var seeded = false
    private val window = ArrayDeque<Int>()   // 최근 W개 손실 이진값(1=손실)
    /** 누적 관측(프로브) 건수 (F2: 0건이면 점수에서 loss를 결측 처리). */
    private var observations = 0
    /** 연속 타임아웃 streak (§6.3 경로 사망). */
    var timeoutStreak = 0
        private set

    /**
     * 프로브 결과 1건 반영.
     * @param lost true = 손실(타임아웃), false = 성공.
     */
    fun add(lost: Boolean) {
        val b = if (lost) 1 else 0
        observations++
        // EWMA
        ewma = if (!seeded) {
            seeded = true
            b.toDouble()
        } else {
            cfg.alpha * b + (1.0 - cfg.alpha) * ewma
        }
        // 창
        window.addLast(b)
        while (window.size > cfg.window) window.removeFirst()
        // streak
        timeoutStreak = if (lost) timeoutStreak + 1 else 0
    }

    /** EWMA 추정치 p̂. */
    fun ewma(): Double = ewma

    /** 누적 관측(프로브) 건수 (F2). */
    fun observationCount(): Int = observations

    /** 관측이 1건 이상 있는지 (F2: 점수 결측 재정규화 판단, §9.2). */
    fun hasObservations(): Boolean = observations > 0

    /** 창 내 손실 비율(관측 비율). */
    fun windowRate(): Double =
        if (window.isEmpty()) 0.0 else window.sum().toDouble() / window.size

    /**
     * Wilson score 상한 (§8). 창의 손실수/표본수로 계산.
     * 표본이 적을 때 상한이 넓어져 EWMA 과신을 방지한다.
     */
    fun wilsonUpper(): Double {
        val n = window.size
        if (n == 0) return 0.0
        val phat = window.sum().toDouble() / n
        val z = cfg.wilsonZ
        val z2 = z * z
        val denom = 1.0 + z2 / n
        val center = phat + z2 / (2.0 * n)
        val margin = z * sqrt(phat * (1.0 - phat) / n + z2 / (4.0 * n * n))
        return ((center + margin) / denom).coerceIn(0.0, 1.0)
    }

    /**
     * 트리거 값: min(p̂, Wilson상한) (§8).
     * 이 값 ≥ cfg.trigger(0.3)이 sustain 1 s 지속되면 백스톱 loss 규칙 발화(§6.3).
     */
    fun triggerValue(): Double = minOf(ewma, wilsonUpper())

    /** 경로 사망 여부(연속 타임아웃 ≥ 임계, §6.3). */
    fun isPathDead(): Boolean = timeoutStreak >= cfg.timeoutStreakCritical

    fun reset() {
        ewma = 0.0; seeded = false; window.clear(); timeoutStreak = 0; observations = 0
    }
}
