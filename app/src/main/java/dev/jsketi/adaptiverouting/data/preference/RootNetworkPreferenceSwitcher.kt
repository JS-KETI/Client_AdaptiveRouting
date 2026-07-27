package dev.jsketi.adaptiverouting.data.preference

import android.util.Log
import dev.jsketi.adaptiverouting.data.root.RootShell
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * `cmd wifi set-connected-score` 기반 기본망 선호 실행부.
 *
 * CELLULAR는 연결 WiFi 점수를 0으로 내려 셀이 이기게 하고, WIFI는 scorer override를 reset한다. 적용 뒤에는
 * ConnectivityManager 기본 콜백과 netd 우선순위 21000 테더 규칙을 함께 확인한다. 지원되는 루팅
 * 기기에서는 netd 수렴 중에만 [TetherFastPath]를 사용하고 즉시 제거한다.
 */
class RootNetworkPreferenceSwitcher(
    private val shell: RootShell,
    private val targetIface: (NetworkPath) -> String?,
    private val handlePresent: (NetworkPath) -> Boolean,
    private val boundProbeOk: suspend (NetworkPath) -> Boolean,
    private val unboundProbeOk: suspend (NetworkPath) -> Boolean,
    private val osDefaultPath: () -> NetworkPath?,
    private val tetherIface: () -> String?,
    private val wifiSessionId: () -> Long?,
    private val capabilities: () -> PreferenceCapabilities,
    private val leaseFile: File,
    private val leasePathForRoot: String = leaseFile.absolutePath,
    private val tetherFastPath: TetherFastPath = NoopTetherFastPath,
    private val config: PreferenceSwitchConfig = PreferenceSwitchConfig(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val waitMs: suspend (Long) -> Unit = { delay(it) },
    private val onEvent: (PreferenceSwitchEvent) -> Unit = {},
) : NetworkPreferenceSwitcher {
    private val mutex = Mutex()
    private val _applied = MutableStateFlow<NetworkPath?>(null)
    override val applied: StateFlow<NetworkPath?> = _applied.asStateFlow()
    private val _reapplyCount = MutableStateFlow(0)
    override val reapplyCount: StateFlow<Int> = _reapplyCount.asStateFlow()

    private var desired: NetworkPath? = null
    private var appliedWifiSession: Long? = null
    private var scoreOverrideManaged = false
    private var lastCommandMs = 0L
    private var lastLeaseMs = 0L
    private var cleanedTether: String? = null
    private val reapplyTimes = ArrayDeque<Long>()

    override suspend fun prepare(): Boolean = mutex.withLock {
        tetherFastPath.teardown()
        val reset = shell.exec(NetworkPreferenceCommands.restoreDefault())
        if (reset.ok) invalidateLease()
        val legacy = cleanupLegacy(tetherIface())
        desired = null
        appliedWifiSession = null
        scoreOverrideManaged = false
        _applied.value = null
        onEvent(PreferenceSwitchEvent.Prepared(reset.ok, legacy))
        reset.ok
    }

    override suspend fun apply(target: NetworkPath, reason: String): PreferenceSwitchResult = mutex.withLock {
        val iface = targetIface(target)?.let {
            runCatching { NetworkPreferenceCommands.requireIface(it) }.getOrNull()
        } ?: return@withLock fail(target, PreferenceSwitchResult.PRE_FAIL, "목표 iface 없음/거부")
        if (!handlePresent(target)) return@withLock fail(target, PreferenceSwitchResult.PRE_FAIL, "목표 핸들 없음")
        if (!boundProbeOk(target)) return@withLock fail(target, PreferenceSwitchResult.PRE_FAIL, "목표 경로 프로브 실패")

        if (shell.available.value) cleanupLegacyIfNeeded()
        val previous = osDefaultPath()
        val alreadyConverged = controlPlaneConverged(target, iface)
        val mustResetManagedOverride = target == NetworkPath.WIFI && scoreOverrideManaged
        if (alreadyConverged.success && !mustResetManagedOverride) {
            return@withLock acceptConvergedWithoutCommand(
                target, iface, reason, alreadyConverged, durationMs = 0L,
            )
        }

        if (target == NetworkPath.CELLULAR && wifiSessionId() == null) {
            val fastPath = tetherFastPath.activate(target)
            val start = nowMs()
            val naturalFailover = verify(
                target = target,
                iface = iface,
                timeoutMs = if (fastPath.active) {
                    config.verifyTimeoutMs
                } else {
                    config.naturalFailoverWaitMs
                },
                requireProbe = false,
            )
            if (naturalFailover.success) {
                tetherFastPath.release()
                return@withLock acceptConvergedWithoutCommand(
                    target, iface, reason, naturalFailover, nowMs() - start,
                    fastPathUsed = fastPath.active,
                )
            }
            tetherFastPath.release()
            return@withLock fail(
                target,
                PreferenceSwitchResult.VERIFY_FAIL,
                "WiFi 세션 없음; 자연 셀룰러 전환 미확인 (${naturalFailover.tetherDetail})",
            )
        }

        if (!shell.available.value) return@withLock fail(target, PreferenceSwitchResult.NO_ROOT, "root 세션 없음")
        if (!capabilities().canSwitch) {
            return@withLock fail(target, PreferenceSwitchResult.UNSUPPORTED, "cmd wifi score 명령 미지원")
        }
        if (tetherIface() != null && !capabilities().ipRuleInspection) {
            return@withLock fail(target, PreferenceSwitchResult.UNSUPPORTED, "테더 netd 규칙 검증에 ip 필요")
        }
        if (target == NetworkPath.CELLULAR && !armFailsafe()) {
            return@withLock fail(target, PreferenceSwitchResult.APPLY_FAIL, "failsafe lease 기동 실패")
        }
        val fastPath = tetherFastPath.activate(target)
        val command = commandFor(target)
        val start = nowMs()
        val result = shell.exec(command)
        lastCommandMs = nowMs()
        if (!result.ok) {
            tetherFastPath.release()
            return@withLock fail(target, PreferenceSwitchResult.APPLY_FAIL, "점수 명령 rc=${result.exitCode}")
        }
        desired = target
        appliedWifiSession = if (target == NetworkPath.CELLULAR) wifiSessionId() else null
        scoreOverrideManaged = target == NetworkPath.CELLULAR
        onEvent(PreferenceSwitchEvent.Requested(target, iface, reason))

        val verification = verify(target, iface, config.verifyTimeoutMs, requireProbe = true)
        if (verification.success) {
            tetherFastPath.release()
            _applied.value = target
            if (target == NetworkPath.WIFI) invalidateLease()
            onEvent(
                PreferenceSwitchEvent.Verified(
                    target, iface, reason, nowMs() - start, verification.tetherVerified,
                    fastPathUsed = fastPath.active,
                ),
            )
            return@withLock PreferenceSwitchResult.SUCCESS
        }

        tetherFastPath.release()
        val rollbackVerified = rollback(previous)
        fail(
            target,
            PreferenceSwitchResult.VERIFY_FAIL,
            "timeout=${config.verifyTimeoutMs}ms default=${osDefaultPath()} tether=${verification.tetherDetail}",
        )
        onEvent(PreferenceSwitchEvent.RolledBack(previous, rollbackVerified))
        PreferenceSwitchResult.VERIFY_FAIL
    }

    override suspend fun reconcile(): PreferenceReconcileResult = mutex.withLock {
        if (shell.available.value) cleanupLegacyIfNeeded()
        tetherFastPath.reconcile()
        val target = desired ?: return@withLock PreferenceReconcileResult(0)

        val iface = targetIface(target)?.let {
            runCatching { NetworkPreferenceCommands.requireIface(it) }.getOrNull()
        } ?: return@withLock PreferenceReconcileResult(0, detail = "목표 iface 없음")
        val currentWifiSession = wifiSessionId()
        val sessionChanged = target == NetworkPath.CELLULAR && currentWifiSession != appliedWifiSession
        val converged = controlPlaneConverged(target, iface).success

        if (target == NetworkPath.CELLULAR && currentWifiSession == null && converged) {
            appliedWifiSession = null
            if (scoreOverrideManaged) invalidateLease()
            scoreOverrideManaged = false
            return@withLock PreferenceReconcileResult(0, detail = "WiFi 없음; 자연 셀룰러 전환 유지")
        }
        if (!sessionChanged && converged) {
            if (
                target == NetworkPath.CELLULAR &&
                scoreOverrideManaged &&
                nowMs() - lastLeaseMs >= config.failsafeRefreshMs
            ) {
                armFailsafe()
            }
            return@withLock PreferenceReconcileResult(0)
        }
        if (target == NetworkPath.CELLULAR && currentWifiSession == null) {
            return@withLock PreferenceReconcileResult(0, detail = "WiFi 세션 없음; score 명령 생략")
        }
        if (nowMs() - lastCommandMs < config.reapplyCooldownMs) {
            return@withLock PreferenceReconcileResult(0, detail = "재적용 cooldown")
        }
        if (target == NetworkPath.CELLULAR && !armFailsafe()) {
            return@withLock PreferenceReconcileResult(0, detail = "failsafe 갱신 실패")
        }
        val applied = shell.exec(commandFor(target))
        lastCommandMs = nowMs()
        if (!applied.ok) return@withLock PreferenceReconcileResult(0, detail = "재적용 명령 실패")
        appliedWifiSession = if (target == NetworkPath.CELLULAR) wifiSessionId() else null
        scoreOverrideManaged = target == NetworkPath.CELLULAR
        if (target == NetworkPath.WIFI) invalidateLease()
        val count = _reapplyCount.value + 1
        _reapplyCount.value = count
        val why = if (sessionChanged) "WiFi 세션 변경" else "기본망/netd upstream 이탈"
        val storm = recordReapplyAndCheckStorm()
        onEvent(PreferenceSwitchEvent.Reapplied(count, storm, why))
        if (storm) onEvent(PreferenceSwitchEvent.ReapplyStorm(why))
        PreferenceReconcileResult(1, storm, why)
    }

    override suspend fun restoreDefault() = mutex.withLock {
        tetherFastPath.teardown()
        desired = null
        _applied.value = null
        appliedWifiSession = null
        scoreOverrideManaged = false
        val reset = shell.exec(NetworkPreferenceCommands.restoreDefault())
        // reset이 실패하면 기존 root lease를 살려 두어 프로세스 종료 뒤에도 한 번 더 원복을 시도하게 한다.
        if (reset.ok) invalidateLease()
        cleanupLegacy(tetherIface())
        onEvent(PreferenceSwitchEvent.Restored)
    }

    private suspend fun rollback(previous: NetworkPath?): Boolean {
        desired = previous
        if (previous == NetworkPath.CELLULAR && !armFailsafe()) {
            desired = null
            _applied.value = null
            return false
        }
        val command = if (previous == NetworkPath.CELLULAR) {
            NetworkPreferenceCommands.forceCellular()
        } else {
            NetworkPreferenceCommands.restoreDefault()
        }
        if (!shell.exec(command).ok) {
            scoreOverrideManaged = false
            _applied.value = null
            return false
        }
        scoreOverrideManaged = previous == NetworkPath.CELLULAR
        if (!scoreOverrideManaged) invalidateLease()
        val iface = previous?.let(targetIface)?.let {
            runCatching { NetworkPreferenceCommands.requireIface(it) }.getOrNull()
        }
        if (previous == null || iface == null) {
            desired = null
            _applied.value = null
            return true
        }
        val result = verify(previous, iface, config.rollbackTimeoutMs, requireProbe = false).success
        _applied.value = if (result) previous else null
        return result
    }

    private data class Verification(
        val success: Boolean,
        val tetherVerified: Boolean,
        val tetherDetail: String,
    )

    private fun acceptConvergedWithoutCommand(
        target: NetworkPath,
        iface: String,
        reason: String,
        verification: Verification,
        durationMs: Long,
        fastPathUsed: Boolean = false,
    ): PreferenceSwitchResult {
        desired = target
        appliedWifiSession = if (target == NetworkPath.CELLULAR) wifiSessionId() else null
        if (target == NetworkPath.WIFI || appliedWifiSession == null) {
            scoreOverrideManaged = false
            invalidateLease()
        }
        _applied.value = target
        onEvent(
            PreferenceSwitchEvent.Verified(
                target = target,
                iface = iface,
                reason = reason,
                durationMs = durationMs,
                tetherVerified = verification.tetherVerified,
                commandApplied = false,
                fastPathUsed = fastPathUsed,
            ),
        )
        return PreferenceSwitchResult.SUCCESS
    }

    private suspend fun verify(
        target: NetworkPath,
        iface: String,
        timeoutMs: Long,
        requireProbe: Boolean,
    ): Verification {
        val deadline = nowMs() + timeoutMs
        var last = Verification(false, false, "미확인")
        while (nowMs() <= deadline) {
            last = controlPlaneConverged(target, iface)
            if (last.success && (!requireProbe || unboundProbeOk(target))) return last
            waitMs(config.verifyPollMs)
        }
        return last.copy(success = false)
    }

    private suspend fun controlPlaneConverged(target: NetworkPath, iface: String): Verification {
        if (osDefaultPath() != target) return Verification(false, false, "OS 기본망 불일치")
        val tether = tetherIface() ?: return Verification(true, false, "테더 미연결")
        if (!capabilities().ipRuleInspection) return Verification(false, false, "ip rule 검증 미지원")
        val rules = shell.exec(NetworkPreferenceCommands.ipRuleShow())
        if (!rules.ok) return Verification(false, false, "ip rule show 실패")
        val lookup = NetworkPreferenceParsers.tetherLookup(rules.stdout, tether)
            ?: return Verification(false, false, "pref 21000 iif $tether 없음")
        if (NetworkPreferenceParsers.interfaceMatchesPath(lookup, target, iface)) {
            return Verification(true, true, "lookup $lookup")
        }
        val routeCmd = runCatching { NetworkPreferenceCommands.routeTableShow(lookup) }.getOrNull()
            ?: return Verification(false, false, "lookup table 거부: $lookup")
        val routes = shell.exec(routeCmd)
        val match = routes.ok && NetworkPreferenceParsers.routeTableUsesPath(routes.stdout, target, iface)
        return Verification(match, match, "lookup $lookup -> dev $iface=${if (match) "일치" else "불일치"}")
    }

    private suspend fun armFailsafe(): Boolean {
        val token = UUID.randomUUID().toString().replace("-", "")
        return runCatching {
            leaseFile.parentFile?.mkdirs()
            // 먼저 watcher를 기동하고 마지막에 토큰을 교체한다. 중간에 프로세스가 죽으면 이전 토큰/watcher가
            // 그대로 유효하고, 첫 적용이라면 아직 score 명령 전이므로 override가 남지 않는다.
            val result = shell.exec(
                NetworkPreferenceCommands.armFailsafe(leasePathForRoot, token, config.failsafeLeaseMs),
            )
            if (!result.ok) {
                false
            } else {
                leaseFile.writeText(token, Charsets.US_ASCII)
                lastLeaseMs = nowMs()
                onEvent(PreferenceSwitchEvent.FailsafeArmed(config.failsafeLeaseMs))
                true
            }
        }.getOrElse {
            Log.w(TAG, "failsafe lease 실패: ${it.message}")
            false
        }
    }

    private fun invalidateLease() {
        runCatching { if (leaseFile.exists()) leaseFile.delete() }
        lastLeaseMs = 0L
    }

    private suspend fun cleanupLegacyIfNeeded() {
        val tether = tetherIface()
        if (tether != null && tether != cleanedTether) cleanupLegacy(tether)
    }

    private suspend fun cleanupLegacy(tether: String?): Boolean {
        val safeTether = tether?.let { runCatching { NetworkPreferenceCommands.requireIface(it) }.getOrNull() }
        NetworkPreferenceCommands.legacyCleanup(safeTether).forEach { shell.exec(it) }
        if (safeTether != null) cleanedTether = safeTether
        return true
    }

    private fun commandFor(target: NetworkPath): String = when (target) {
        NetworkPath.WIFI -> NetworkPreferenceCommands.restoreDefault()
        NetworkPath.CELLULAR -> NetworkPreferenceCommands.forceCellular()
    }

    private fun fail(
        target: NetworkPath,
        result: PreferenceSwitchResult,
        detail: String,
    ): PreferenceSwitchResult {
        onEvent(PreferenceSwitchEvent.Failed(target, result, detail))
        return result
    }

    private fun recordReapplyAndCheckStorm(): Boolean {
        val now = nowMs()
        reapplyTimes.addLast(now)
        while (reapplyTimes.isNotEmpty() && now - reapplyTimes.first() > config.stormWindowMs) {
            reapplyTimes.removeFirst()
        }
        return reapplyTimes.size > config.stormThreshold
    }

    companion object { private const val TAG = "RootPreferenceSwitch" }
}
