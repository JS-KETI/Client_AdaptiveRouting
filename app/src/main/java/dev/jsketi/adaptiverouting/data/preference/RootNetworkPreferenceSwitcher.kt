package dev.jsketi.adaptiverouting.data.preference

import dev.jsketi.adaptiverouting.data.root.RootShell
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Routes only tether-originated traffic through the app-selected upstream.
 *
 * The phone's global default network is deliberately left to Android. In particular, normal path
 * changes never invoke `cmd wifi set/reset-connected-score` or wait for ConnectivityService/netd to move
 * its stock tether upstream. [TetherFastPath] owns pref-20900/table-900 for the lifetime of the
 * selected tether path; switching changes that table after the target path has passed a bound
 * reachability probe.
 */
class RootNetworkPreferenceSwitcher(
    private val shell: RootShell,
    private val targetIface: (NetworkPath) -> String?,
    private val handlePresent: (NetworkPath) -> Boolean,
    private val boundProbeOk: suspend (NetworkPath) -> Boolean,
    private val tetherIface: () -> String?,
    private val capabilities: () -> PreferenceCapabilities,
    private val leaseFile: File,
    private val tetherFastPath: TetherFastPath = NoopTetherFastPath,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onEvent: (PreferenceSwitchEvent) -> Unit = {},
) : NetworkPreferenceSwitcher {
    private val mutex = Mutex()
    private val _applied = MutableStateFlow<NetworkPath?>(null)
    override val applied: StateFlow<NetworkPath?> = _applied.asStateFlow()
    private val _reapplyCount = MutableStateFlow(0)
    override val reapplyCount: StateFlow<Int> = _reapplyCount.asStateFlow()

    private var desired: NetworkPath? = null
    private var cleanedTether: String? = null

    override suspend fun prepare(): Boolean = mutex.withLock {
        tetherFastPath.teardown()

        // Disarm a watcher left by an older build without invoking the OEM Wi-Fi scorer.
        invalidateLegacyScoreLease()
        val legacyCleaned = cleanupLegacy(tetherIface())
        desired = null
        _applied.value = null
        onEvent(PreferenceSwitchEvent.Prepared(true, legacyCleaned))
        true
    }

    override suspend fun apply(target: NetworkPath, reason: String): PreferenceSwitchResult =
        mutex.withLock {
            val iface = targetIface(target)?.let {
                runCatching { NetworkPreferenceCommands.requireIface(it) }.getOrNull()
            } ?: return@withLock fail(
                target,
                PreferenceSwitchResult.PRE_FAIL,
                "target interface unavailable",
            )
            if (tetherIface() == null) {
                return@withLock fail(
                    target,
                    PreferenceSwitchResult.PRE_FAIL,
                    "tether interface unavailable",
                )
            }
            if (!handlePresent(target)) {
                return@withLock fail(target, PreferenceSwitchResult.PRE_FAIL, "target handle unavailable")
            }
            if (!boundProbeOk(target)) {
                return@withLock fail(target, PreferenceSwitchResult.PRE_FAIL, "target bound probe failed")
            }
            if (!shell.available.value) {
                return@withLock fail(target, PreferenceSwitchResult.NO_ROOT, "root unavailable")
            }
            if (!capabilities().ipRuleInspection) {
                return@withLock fail(
                    target,
                    PreferenceSwitchResult.UNSUPPORTED,
                    "ip rule inspection unavailable",
                )
            }

            cleanupLegacyIfNeeded()
            val start = nowMs()
            onEvent(PreferenceSwitchEvent.Requested(target, iface, reason))
            val activation = tetherFastPath.activate(target)
            if (!activation.active) {
                return@withLock fail(
                    target,
                    PreferenceSwitchResult.APPLY_FAIL,
                    "tether path activation failed: ${activation.detail}",
                )
            }

            desired = target
            _applied.value = target
            onEvent(
                PreferenceSwitchEvent.Verified(
                    target = target,
                    iface = iface,
                    reason = reason,
                    durationMs = nowMs() - start,
                    tetherVerified = true,
                    commandApplied = true,
                    fastPathUsed = true,
                ),
            )
            PreferenceSwitchResult.SUCCESS
        }

    override suspend fun reconcile(): PreferenceReconcileResult = mutex.withLock {
        if (shell.available.value) cleanupLegacyIfNeeded()
        tetherFastPath.reconcile()
        val target = desired ?: return@withLock PreferenceReconcileResult(0)
        if (tetherIface() == null || !handlePresent(target)) {
            return@withLock PreferenceReconcileResult(0, detail = "selected tether path unavailable")
        }

        // activate() is idempotent. It verifies an existing capture path cheaply and repairs it
        // after Android has rebuilt tethering chains, without touching the global Wi-Fi score.
        val activation = tetherFastPath.activate(target)
        if (!activation.active) {
            return@withLock PreferenceReconcileResult(0, detail = activation.detail)
        }
        _applied.value = target
        PreferenceReconcileResult(0)
    }

    override suspend fun restoreDefault() = mutex.withLock {
        tetherFastPath.teardown()
        desired = null
        _applied.value = null

        invalidateLegacyScoreLease()
        cleanupLegacy(tetherIface())
        onEvent(PreferenceSwitchEvent.Restored)
    }

    private suspend fun cleanupLegacyIfNeeded() {
        val tether = tetherIface()
        if (tether != null && tether != cleanedTether) cleanupLegacy(tether)
    }

    private suspend fun cleanupLegacy(tether: String?): Boolean {
        val safeTether = tether?.let {
            runCatching { NetworkPreferenceCommands.requireIface(it) }.getOrNull()
        }
        NetworkPreferenceCommands.legacyCleanup(safeTether).forEach { shell.exec(it) }
        if (safeTether != null) cleanedTether = safeTether
        return true
    }

    private fun invalidateLegacyScoreLease() {
        runCatching { if (leaseFile.exists()) leaseFile.delete() }
    }

    private fun fail(
        target: NetworkPath,
        result: PreferenceSwitchResult,
        detail: String,
    ): PreferenceSwitchResult {
        onEvent(PreferenceSwitchEvent.Failed(target, result, detail))
        return result
    }
}
