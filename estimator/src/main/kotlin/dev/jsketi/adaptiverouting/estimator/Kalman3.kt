package dev.jsketi.adaptiverouting.estimator

import kotlin.math.sqrt

/**
 * 등가속도(DWPA, Wiener-process acceleration) 3상태 Kalman 필터 (산출물 B §3).
 *
 * 상태 x = [x, v, a]ᵀ (값, 속도[unit/s], 가속도[unit/s²]).
 * 모든 연속 신호 채널(RSSI/RTT/RSRP/SINR)에 파라미터만 달리해 인스턴스화한다(§3, §3.6).
 *
 * 구현 원칙:
 * - Double(float64) 사용, Joseph form 갱신 + 매 tick 후 P 대칭화(§3.2).
 * - 벽시계·안드로이드 API 미사용 — 순수 계산 코어.
 * - 3×3 행렬은 평탄한 DoubleArray(row-major, 인덱스 r*3+c)로 직접 전개해 할당을 최소화한다(§3.7).
 *
 * @param cfg Kalman 파라미터 (§10.1 표).
 */
class Kalman3(private val cfg: KalmanConfig) {

    // ── 상태 ──
    /** 상태 벡터 [x, v, a]. */
    private val x = DoubleArray(3)
    /** 상태 공분산 P (3×3, row-major). */
    private val p = DoubleArray(9)

    /** 현재 측정 분산 R (적응 R 훅에서 tick마다 갱신될 수 있음, §3.4-(4)). */
    var r: Double = cfg.r0
        private set

    /** 초기화 여부 — 첫 유효 측정 전까지는 예측/갱신을 수행하지 않는다. */
    private var initialized = false

    /** 연속 기각 카운터 (§3.4-(3) 소프트 리셋 트리거). */
    private var rejectStreak = 0

    private val t = cfg.tSeconds

    // F 행렬 상수 (F는 상태와 무관, T만 의존 — §3.1)
    private val f01 = t
    private val f02 = t * t / 2.0
    private val f12 = t

    // Q 행렬 (DWPA, q̃·[...], §3.1) — 대칭이므로 6개 성분만 상수화
    private val t2 = t * t
    private val t3 = t2 * t
    private val t4 = t3 * t
    private val t5 = t4 * t
    private val q00 = cfg.qTilde * t5 / 20.0
    private val q01 = cfg.qTilde * t4 / 8.0
    private val q02 = cfg.qTilde * t3 / 6.0
    private val q11 = cfg.qTilde * t3 / 3.0
    private val q12 = cfg.qTilde * t2 / 2.0
    private val q22 = cfg.qTilde * t

    /** 초기화 여부 조회. */
    fun isInitialized(): Boolean = initialized

    /**
     * 초기화 (§3.3). x̂₀ = [z₀, 0, 0], P₀ = diag(R, σ_v0², σ_a0²).
     * 첫 유효 측정치로 1회 호출한다.
     */
    fun init(z0: Double) {
        x[0] = z0; x[1] = 0.0; x[2] = 0.0
        for (i in 0 until 9) p[i] = 0.0
        p[0] = cfg.r0
        p[4] = cfg.sigmaV0 * cfg.sigmaV0
        p[8] = cfg.sigmaA0 * cfg.sigmaA0
        r = cfg.r0
        rejectStreak = 0
        initialized = true
    }

    /**
     * 예측 스텝 (§3.2): x̂⁻ = F·x̂, P⁻ = F·P·Fᵀ + Q.
     * 결측(프로브 타임아웃) tick에서는 이것만 수행한다(§3.5) — P가 커지며 신뢰도 자동 하락.
     */
    fun predict() {
        if (!initialized) return
        // x̂⁻ = F·x̂  (F = 상삼각 [1,T,T²/2; 0,1,T; 0,0,1])
        val nx0 = x[0] + f01 * x[1] + f02 * x[2]
        val nx1 = x[1] + f12 * x[2]
        val nx2 = x[2]
        x[0] = nx0; x[1] = nx1; x[2] = nx2

        // P⁻ = F·P·Fᵀ + Q  (P 대칭 가정, F 상삼각 전개)
        fpft()
        p[0] += q00; p[1] += q01; p[2] += q02
        p[3] += q01; p[4] += q11; p[5] += q12
        p[6] += q02; p[7] += q12; p[8] += q22
        symmetrize()
    }

    /**
     * 혁신 계산 (§3.2): ν = z − H·x̂⁻, S = H·P⁻·Hᵀ + R = P⁻[0,0] + R.
     * predict() 이후에 호출한다. NIS 게이팅 판정에 사용.
     */
    fun innovation(z: Double): Innovation {
        val nu = z - x[0]
        val s = p[0] + r
        return Innovation(nu, s)
    }

    /**
     * 측정 갱신 (§3.2, Joseph form): K = P⁻·Hᵀ/S, x̂ = x̂⁻ + K·ν,
     * P = (I−KH)·P⁻·(I−KH)ᵀ + K·R·Kᵀ. H = [1 0 0] 이므로 KH는 첫 열만 채워진다.
     */
    fun update(z: Double) {
        if (!initialized) return
        val inn = innovation(z)
        val s = inn.s
        // K = P⁻·Hᵀ / S = P⁻[:,0] / S
        val k0 = p[0] / s
        val k1 = p[3] / s
        val k2 = p[6] / s

        // x̂ = x̂⁻ + K·ν
        x[0] += k0 * inn.nu
        x[1] += k1 * inn.nu
        x[2] += k2 * inn.nu

        // A = I − K·H  (H=[1 0 0]): A = [[1−k0,0,0],[−k1,1,0],[−k2,0,1]]
        val a00 = 1.0 - k0; val a10 = -k1; val a20 = -k2
        // P' = A·P·Aᵀ + K·R·Kᵀ  — 명시 전개(대칭 유지)
        josephUpdate(a00, a10, a20, k0, k1, k2, r)
        symmetrize()
    }

    /**
     * NIS 게이트 기각 처리 (§3.4-(2)~(3)): 갱신 스킵 + 기각 카운터 증가.
     * 연속 기각이 M_rej에 도달하면 소프트 리셋을 수행하고 true를 반환한다.
     *
     * @param recentMedian 최근 3샘플 중앙값 (소프트 리셋 시 x̂[0]에 주입, §3.4-(3)).
     * @return 소프트 리셋이 발생했으면 true.
     */
    fun rejectAndMaybeSoftReset(recentMedian: Double): Boolean {
        rejectStreak++
        if (rejectStreak >= cfg.mRej) {
            softReset(recentMedian)
            rejectStreak = 0
            return true
        }
        return false
    }

    /** 정상 갱신 시 기각 카운터를 리셋한다. */
    fun clearRejectStreak() { rejectStreak = 0 }

    /** 현재 연속 기각 수(테스트·로깅용). */
    fun rejectStreakCount(): Int = rejectStreak

    /**
     * 소프트 리셋 (§3.4-(3)): "이상치가 아니라 진짜 점프"로 판단.
     * x̂[0] ← 최근 3샘플 중앙값, v̂·â ← ½ 감쇠, P ← P×10 (팽창).
     */
    fun softReset(recentMedian: Double) {
        x[0] = recentMedian
        x[1] *= 0.5
        x[2] *= 0.5
        for (i in 0 until 9) p[i] *= 10.0
        symmetrize()
    }

    /**
     * 적응 R 훅 (§3.4-(4)): R_k = clamp((1.4826·MAD_W)², R_min, R_max).
     * RTT 채널에서 tick마다 예측 전에 호출한다.
     */
    fun setR(value: Double) { r = value }

    /** 현재 상태 스냅샷 (x̂, v̂, â, σ_v, σ_a). */
    fun state(): KalmanState = KalmanState(
        x = x[0], v = x[1], a = x[2],
        sigmaV = sqrt(maxOf(0.0, p[4])),
        sigmaA = sqrt(maxOf(0.0, p[8])),
    )

    /** P[0,0] (예측 분산·검증용). */
    fun p00(): Double = p[0]
    /** P[1,1] (σ_v² — 결측 시 P 증가 검증용). */
    fun p11(): Double = p[4]

    // ── 내부 행렬 연산 ──

    /** P ← F·P·Fᵀ (F 상삼각 전개). 결과를 p[]에 in-place로 쓴다. */
    private fun fpft() {
        val a = f01; val b = f02; val c = f12
        // 현재 P 원소
        val p00 = p[0]; val p01 = p[1]; val p02 = p[2]
        val p11 = p[4]; val p12 = p[5]
        val p22 = p[8]
        // M = F·P
        val m00 = p00 + a * p01 + b * p02
        val m01 = p01 + a * p11 + b * p12
        val m02 = p02 + a * p12 + b * p22
        val m10 = p01 + c * p02      // (F행1 = [0,1,c]) · P열0 = p10 + c·p20 = p01 + c·p02
        val m11 = p11 + c * p12
        val m12 = p12 + c * p22
        val m20 = p02                // (F행2 = [0,0,1]) · P열0 = p20 = p02
        val m21 = p12
        val m22 = p22
        // P' = M·Fᵀ.  P'[i][j] = Σ_k M[i][k]·Fᵀ[k][j] = Σ_k M[i][k]·F[j][k].
        //  j=0: F행0=[1,a,b] → M[i][0] + a·M[i][1] + b·M[i][2]
        //  j=1: F행1=[0,1,c] → M[i][1] + c·M[i][2]
        //  j=2: F행2=[0,0,1] → M[i][2]
        p[0] = m00 + a * m01 + b * m02   // P'[0][0]
        p[1] = m01 + c * m02             // P'[0][1]
        p[2] = m02                       // P'[0][2]
        p[3] = m10 + a * m11 + b * m12   // P'[1][0]
        p[4] = m11 + c * m12             // P'[1][1]
        p[5] = m12                       // P'[1][2]
        p[6] = m20 + a * m21 + b * m22   // P'[2][0]
        p[7] = m21 + c * m22             // P'[2][1]
        p[8] = m22                       // P'[2][2]
    }

    /**
     * Joseph form 갱신: P ← A·P·Aᵀ + K·R·Kᵀ.
     * A = I − KH = [[a00,0,0],[a10,1,0],[a20,0,1]] (H=[1 0 0]).
     */
    private fun josephUpdate(
        a00: Double, a10: Double, a20: Double,
        k0: Double, k1: Double, k2: Double, rr: Double,
    ) {
        val p00 = p[0]; val p01 = p[1]; val p02 = p[2]
        val p10 = p[3]; val p11 = p[4]; val p12 = p[5]
        val p20 = p[6]; val p21 = p[7]; val p22 = p[8]
        // M = A·P
        val m00 = a00 * p00
        val m01 = a00 * p01
        val m02 = a00 * p02
        val m10 = a10 * p00 + p10
        val m11 = a10 * p01 + p11
        val m12 = a10 * p02 + p12
        val m20 = a20 * p00 + p20
        val m21 = a20 * p01 + p21
        val m22 = a20 * p02 + p22
        // N = M·Aᵀ.  N[i][j] = Σ_k M[i][k]·Aᵀ[k][j] = Σ_k M[i][k]·A[j][k].
        //  A행0=[a00,0,0] → N[i][0] = M[i][0]·a00
        //  A행1=[a10,1,0] → N[i][1] = M[i][0]·a10 + M[i][1]
        //  A행2=[a20,0,1] → N[i][2] = M[i][0]·a20 + M[i][2]
        val n00 = m00 * a00
        val n01 = m00 * a10 + m01
        val n02 = m00 * a20 + m02
        val n10 = m10 * a00
        val n11 = m10 * a10 + m11
        val n12 = m10 * a20 + m12
        val n20 = m20 * a00
        val n21 = m20 * a10 + m21
        val n22 = m20 * a20 + m22
        // + K·R·Kᵀ (rank-1: rr·k⊗k)
        p[0] = n00 + rr * k0 * k0
        p[1] = n01 + rr * k0 * k1
        p[2] = n02 + rr * k0 * k2
        p[3] = n10 + rr * k1 * k0
        p[4] = n11 + rr * k1 * k1
        p[5] = n12 + rr * k1 * k2
        p[6] = n20 + rr * k2 * k0
        p[7] = n21 + rr * k2 * k1
        p[8] = n22 + rr * k2 * k2
    }

    /** P ← (P + Pᵀ)/2 대칭화 (§3.2). */
    private fun symmetrize() {
        val s01 = 0.5 * (p[1] + p[3]); p[1] = s01; p[3] = s01
        val s02 = 0.5 * (p[2] + p[6]); p[2] = s02; p[6] = s02
        val s12 = 0.5 * (p[5] + p[7]); p[5] = s12; p[7] = s12
    }
}

/** 혁신 ν와 그 분산 S (§3.2). */
data class Innovation(val nu: Double, val s: Double) {
    /** NIS = ν²/S (§3.4-(2)). */
    fun nis(): Double = nu * nu / s
}

/** Kalman 상태 스냅샷 (§4.1). */
data class KalmanState(
    val x: Double,
    val v: Double,
    val a: Double,
    val sigmaV: Double,
    val sigmaA: Double,
)
