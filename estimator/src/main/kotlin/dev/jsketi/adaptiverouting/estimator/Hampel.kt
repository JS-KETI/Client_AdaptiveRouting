package dev.jsketi.adaptiverouting.estimator

import kotlin.math.abs

/**
 * Hampel 전처리 필터 (산출물 B §3.4-(1)). RTT 채널 전용.
 *
 * 직전 W_h 샘플의 중앙값 m과 MAD로, |z_k − m| > k_h·1.4826·MAD 이면 z_k를 m으로 대체한다.
 * 대체 여부(outlier 플래그)를 함께 반환한다 — 억제된 스파이크도 열화 증거로는 집계해야 하므로
 * (§3.4-(1): 원값은 loss/스파이크 카운터에 그대로 공급) 상위 오케스트레이터가 원값을 별도로 보관한다.
 *
 * 창은 현재 샘플을 포함해 최근 W_h개로 구성한다(포함형 Hampel — 표준 관례).
 *
 * @param window W_h (§10.1: 5).
 * @param k      k_h (§10.1: 3).
 */
class HampelPrefilter(
    private val window: Int = 5,
    private val k: Double = 3.0,
) {
    private val buf = ArrayDeque<Double>()

    /** MAD 정규화 상수(정규분포 하 σ 추정): 1/Φ⁻¹(3/4) ≈ 1.4826. */
    private val madScale = 1.4826

    /**
     * 샘플 하나를 처리한다.
     *
     * @return (대체값, outlier 여부). 창이 덜 찼거나 MAD=0이면 원값 통과.
     */
    fun process(z: Double): HampelResult {
        // 현재 샘플 포함 창 구성
        buf.addLast(z)
        while (buf.size > window) buf.removeFirst()

        if (buf.size < window) {
            // 워밍업 — 창이 덜 참: 원값 통과(대체 안 함)
            return HampelResult(z, false)
        }
        val arr = buf.toDoubleArray()
        val m = median(arr)
        val mad = medianAbsDev(arr, m)
        val threshold = k * madScale * mad
        // MAD=0(완전 평탄)이면 스파이크 판정을 유보 — 원값 통과(오탐 방지)
        if (mad <= 0.0) return HampelResult(z, false)
        return if (abs(z - m) > threshold) {
            HampelResult(m, true)   // 이상치 → 중앙값 대체
        } else {
            HampelResult(z, false)
        }
    }

    fun reset() = buf.clear()
}

/** Hampel 결과: filtered = 대체 후 값, outlier = 이상치로 판정되어 대체됐는지. */
data class HampelResult(val filtered: Double, val outlier: Boolean)

// ── MAD·중앙값 공용 유틸 (Hampel·적응 R·소프트 리셋 공유) ──

/** 배열 사본을 정렬해 중앙값을 구한다(원본 불변). */
fun median(values: DoubleArray): Double {
    if (values.isEmpty()) return 0.0
    val s = values.copyOf()
    s.sort()
    val n = s.size
    return if (n % 2 == 1) s[n / 2] else 0.5 * (s[n / 2 - 1] + s[n / 2])
}

/** MAD = median(|xᵢ − m|). */
fun medianAbsDev(values: DoubleArray, m: Double): Double {
    if (values.isEmpty()) return 0.0
    val dev = DoubleArray(values.size) { abs(values[it] - m) }
    return median(dev)
}

/** 최근 n개(마지막 n개) 중앙값 — 소프트 리셋의 "최근 3샘플 중앙값"(§3.4-(3))용. */
fun medianOfLast(values: List<Double>, n: Int): Double {
    if (values.isEmpty()) return 0.0
    val take = values.takeLast(n)
    return median(take.toDoubleArray())
}
