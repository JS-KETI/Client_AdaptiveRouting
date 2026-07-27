package dev.jsketi.adaptiverouting.data.preference

import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import kotlinx.coroutines.flow.StateFlow

/**
 * OS 기본망 선호 전환기.
 *
 * ConnectivityService 기본망을 바꾼 뒤 netd 테더링 upstream의 수렴을 검증한다. 지원되는
 * 루팅 기기에서는 수렴 중에만 짧은 앱 소유 forwarding/NAT 브리지를 사용할 수 있다.
 */
interface NetworkPreferenceSwitcher {
    /** 시작/마이그레이션 복구. 남은 WiFi 점수 override와 구형 table 900 규칙을 원복한다. */
    suspend fun prepare(): Boolean

    /** 목표 경로를 OS 기본망으로 요청하고 폰·테더 제어면 수렴을 검증한다. */
    suspend fun apply(target: NetworkPath, reason: String): PreferenceSwitchResult

    /** WiFi 세션 교체나 외부 상태 변경으로 선호가 풀렸으면 재적용한다. */
    suspend fun reconcile(): PreferenceReconcileResult

    /** WiFi 점수 override와 구형 라우팅 잔존물을 제거해 Android 기본 선택으로 복귀한다. */
    suspend fun restoreDefault()

    val applied: StateFlow<NetworkPath?>
    val reapplyCount: StateFlow<Int>
}

enum class PreferenceSwitchResult {
    SUCCESS,
    PRE_FAIL,
    VERIFY_FAIL,
    APPLY_FAIL,
    NO_ROOT,
    UNSUPPORTED;

    val isSuccess: Boolean get() = this == SUCCESS
}

data class PreferenceReconcileResult(
    val reapplied: Int,
    val storm: Boolean = false,
    val detail: String? = null,
)

/** 기기에서 확인한 실행·검증 surface. */
data class PreferenceCapabilities(
    val wifiScoreControl: Boolean,
    val ipRuleInspection: Boolean,
) {
    val canSwitch: Boolean get() = wifiScoreControl
}

data class PreferenceSwitchConfig(
    /** Pixel 8a 실측 전파 10~20초에 여유를 둔 검증 제한. */
    val verifyTimeoutMs: Long = 25_000L,
    /** WiFi가 이미 소실된 경우 Android의 자연 셀룰러 전환 콜백을 기다리는 짧은 제한. */
    val naturalFailoverWaitMs: Long = 3_000L,
    val verifyPollMs: Long = 500L,
    val rollbackTimeoutMs: Long = 8_000L,
    /** 프로세스 사망 시 root 백그라운드 작업이 점수를 원복하는 lease. */
    val failsafeLeaseMs: Long = 60_000L,
    val failsafeRefreshMs: Long = 30_000L,
    val reapplyCooldownMs: Long = 5_000L,
    val stormWindowMs: Long = 60_000L,
    val stormThreshold: Int = 10,
)

/** SWITCH 진단 이벤트. 실기기에서 전파 지연과 실패 원인을 재구성할 수 있는 최소 필드를 남긴다. */
sealed interface PreferenceSwitchEvent {
    data class Prepared(val ok: Boolean, val legacyCleanup: Boolean) : PreferenceSwitchEvent
    data class Requested(val target: NetworkPath, val iface: String, val reason: String) : PreferenceSwitchEvent
    data class Verified(
        val target: NetworkPath,
        val iface: String,
        val reason: String,
        val durationMs: Long,
        val tetherVerified: Boolean,
        val commandApplied: Boolean = true,
        val pcDataPlaneVerified: Boolean = false,
        val fastPathUsed: Boolean = false,
    ) : PreferenceSwitchEvent
    data class Failed(
        val target: NetworkPath,
        val result: PreferenceSwitchResult,
        val detail: String,
    ) : PreferenceSwitchEvent
    data class RolledBack(val to: NetworkPath?, val verified: Boolean) : PreferenceSwitchEvent
    data class Reapplied(val count: Int, val storm: Boolean, val detail: String) : PreferenceSwitchEvent
    data class ReapplyStorm(val detail: String) : PreferenceSwitchEvent
    data class FailsafeArmed(val leaseMs: Long) : PreferenceSwitchEvent
    data class FastPath(
        val state: String,
        val target: NetworkPath?,
        val detail: String,
    ) : PreferenceSwitchEvent
    data object Restored : PreferenceSwitchEvent
}
