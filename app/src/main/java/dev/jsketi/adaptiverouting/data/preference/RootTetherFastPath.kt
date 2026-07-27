package dev.jsketi.adaptiverouting.data.preference

import android.util.Log
import dev.jsketi.adaptiverouting.data.root.RootShell
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import java.io.File
import java.util.UUID

/**
 * IPv4-only transition bridge for rooted devices with both tether offload layers disabled.
 *
 * Dormant preparation does not hook any built-in chain and does not install the capture rule.
 * First activation links prepared chains and installs one pref-20900 rule last. Later switches
 * replace table 900's default route while capture remains installed. Releasing deletes capture
 * first, so every failure falls through to Android's stock pref-21000 tethering rule.
 */
class RootTetherFastPath(
    private val shell: RootShell,
    private val tetherIface: () -> String?,
    private val upstreamFor: (NetworkPath) -> TetherUpstream?,
    private val leaseFile: File,
    private val leasePathForRoot: String = leaseFile.absolutePath,
    private val config: Config = Config(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onEvent: (PreferenceSwitchEvent) -> Unit = {},
) : TetherFastPath {
    data class Config(
        val leaseMs: Long = 35_000L,
        val leaseRefreshMs: Long = 5_000L,
        val unavailableRetryMs: Long = 30_000L,
    )

    private data class Prepared(
        val tether: String,
        val wifi: TetherUpstream?,
        val cellular: TetherUpstream?,
    ) {
        fun upstream(path: NetworkPath): TetherUpstream? = when (path) {
            NetworkPath.WIFI -> wifi
            NetworkPath.CELLULAR -> cellular
        }
    }

    private var prepared: Prepared? = null
    private var activeTarget: NetworkPath? = null
    private var lastLeaseMs = 0L
    private var lastGateCheckMs = Long.MIN_VALUE
    private var lastGateFailure: String? = null
    private var lastUnavailableDetail: String? = null

    override suspend fun reconcile() {
        val current = currentPreparedInputs()
        if (current == null) {
            val currentTether = validatedTetherIface()
            if (currentTether == null || prepared?.tether != currentTether) {
                if (prepared != null || activeTarget != null) teardown()
            }
            return
        }
        // Keep the last dual-leg snapshot while one upstream is disappearing. Rebuilding here
        // would discard the just-lost leg before the FSM can atomically select the survivor.
        val previous = prepared
        if (previous != null && isStrictExtension(previous, current)) {
            if (!extendPrepared(previous, current)) return
        }
        if (previous != null &&
            previous.tether == current.tether &&
            (current.wifi == null || current.cellular == null)
        ) {
            val selected = activeTarget
            if (selected != null &&
                current.upstream(selected) != null &&
                current.upstream(selected) != previous.upstream(selected)
            ) {
                activate(selected)
            } else if (selected != null && nowMs() - lastLeaseMs >= config.leaseRefreshMs) {
                armFailsafe(current.tether)
            }
            return
        }
        if (prepared != current) {
            val selected = activeTarget
            teardown()
            if (prepareDormant(current) && selected != null) {
                activate(selected)
            }
        }
        if (activeTarget != null && nowMs() - lastLeaseMs >= config.leaseRefreshMs) {
            armFailsafe(current.tether)
        }
    }

    /**
     * Adds a newly available leg to dormant/active chains without touching capture or the selected
     * table-900 route. Existing tether traffic therefore stays on the verified active leg.
     */
    private suspend fun extendPrepared(previous: Prepared, current: Prepared): Boolean {
        val added = buildList {
            if (previous.wifi == null) current.wifi?.let { add(it) }
            if (previous.cellular == null) current.cellular?.let { add(it) }
        }
        val commands = buildList {
            added.forEach { upstream ->
                add(TetherFastPathCommands.natMasquerade(upstream.iface))
                add(TetherFastPathCommands.forwardOut(current.tether, upstream.iface))
                add(TetherFastPathCommands.forwardBack(current.tether, upstream.iface))
            }
            if (previous.cellular == null) {
                current.cellular?.let { add(TetherFastPathCommands.mssClamp(it.iface)) }
            }
        }
        if (!execAll(commands)) {
            unavailable("new upstream chain extension failed; active path retained")
            return false
        }
        prepared = current
        lastUnavailableDetail = null
        onEvent(
            PreferenceSwitchEvent.FastPath(
                "Extended",
                activeTarget,
                added.joinToString(separator = ",") { it.iface },
            ),
        )
        return true
    }

    private fun isStrictExtension(previous: Prepared, current: Prepared): Boolean =
        previous.tether == current.tether &&
            (previous.wifi == null || previous.wifi == current.wifi) &&
            (previous.cellular == null || previous.cellular == current.cellular) &&
            ((previous.wifi == null && current.wifi != null) ||
                (previous.cellular == null && current.cellular != null))

    override suspend fun activate(target: NetworkPath): TetherFastPathActivation {
        val inputs = activationInputs(target)
            ?: return unavailable("tether or target upstream is not ready")
        val targetUpstream = inputs.upstream(target)
            ?: return unavailable("target upstream is not ready")

        val previousTarget = activeTarget
        if (previousTarget != null) {
            val previousUpstream = inputs.upstream(previousTarget)
            if (previousUpstream != null &&
                verifyActive(previousTarget, previousUpstream, inputs.tether)
            ) {
                if (!ensureFailsafe(inputs.tether)) {
                    return unavailable("failsafe lease could not be armed")
                }
                if (previousTarget == target) {
                    return TetherFastPathActivation(true, "pref-${TetherFastPathCommands.CAPTURE_RULE_PRIORITY}")
                }

                // The capture rule already points at table 900. Replacing its default route is the
                // only cutover operation; NAT/FORWARD contain both upstreams.
                if (shell.exec(TetherFastPathCommands.routeReplace(targetUpstream)).ok &&
                    verifyActive(target, targetUpstream, inputs.tether)
                ) {
                    activeTarget = target
                    onEvent(PreferenceSwitchEvent.FastPath("Activated", target, targetUpstream.iface))
                    return TetherFastPathActivation(
                        true,
                        "pref-${TetherFastPathCommands.CAPTURE_RULE_PRIORITY}",
                    )
                }

                // Keep the previously verified tether path if the candidate route cannot commit.
                shell.exec(TetherFastPathCommands.routeReplace(previousUpstream))
                verifyActive(previousTarget, previousUpstream, inputs.tether)
                return unavailable("target route could not be committed; previous path retained")
            }
            // Android may have rebuilt tethering chains. Recreate our complete path below.
            activeTarget = null
        }

        if (prepared != inputs && !prepareDormant(inputs)) {
            return TetherFastPathActivation(false, lastUnavailableDetail ?: "prepare failed")
        }
        if (!ensureFailsafe(inputs.tether)) return unavailable("failsafe lease could not be armed")

        if (!activatePrepared(target, targetUpstream, inputs.tether)) {
            // Stock Android sometimes removes even unhooked custom chains while changing tether
            // upstream. Rebuild once at the point of use, then retry.
            if (!prepareDormant(inputs) ||
                !ensureFailsafe(inputs.tether) ||
                !activatePrepared(target, targetUpstream, inputs.tether)
            ) {
                return unavailable("route or packet hooks could not be activated")
            }
        }

        activeTarget = target
        onEvent(PreferenceSwitchEvent.FastPath("Activated", target, targetUpstream.iface))
        return TetherFastPathActivation(true, "pref-${TetherFastPathCommands.CAPTURE_RULE_PRIORITY}")
    }

    private suspend fun activatePrepared(
        target: NetworkPath,
        targetUpstream: TetherUpstream,
        tether: String,
    ): Boolean {
        // No capture rule exists while a missing/stale path is rebuilt. Stock netd remains live.
        deleteOwnedCaptureRules()
        unlinkActiveHooks()
        if (!shell.exec(TetherFastPathCommands.routeReplace(targetUpstream)).ok ||
            !linkActiveHooks() ||
            !shell.exec(TetherFastPathCommands.captureRuleAdd(tether)).ok ||
            !verifyActive(target, targetUpstream, tether)
        ) {
            failOpenCleanup()
            return false
        }
        return true
    }

    override suspend fun release(): Boolean {
        val hadActive = activeTarget != null
        deleteOwnedCaptureRules()
        unlinkActiveHooks()
        activeTarget = null
        invalidateLease()
        val released = !ownedCaptureRulePresent()
        if (hadActive) onEvent(PreferenceSwitchEvent.FastPath("Released", null, "netd fallback=$released"))
        return released
    }

    override suspend fun teardown() {
        release()
        cleanupDormantObjects()
        prepared = null
    }

    private suspend fun prepareDormant(inputs: Prepared): Boolean {
        val gate = offloadGate()
        if (gate != null) {
            unavailable(gate)
            return false
        }

        cleanupDormantObjects()
        // Creation may report "already exists"; cleanup above makes that non-fatal.
        shell.exec(TetherFastPathCommands.natCreate())
        shell.exec(TetherFastPathCommands.forwardCreate())
        shell.exec(TetherFastPathCommands.mssCreate())
        shell.exec(TetherFastPathCommands.ipv6Create())

        val commands = buildList {
            val upstreams = listOfNotNull(inputs.wifi, inputs.cellular)
            add(TetherFastPathCommands.natFlush())
            upstreams.map { it.iface }.distinct().forEach { upstream ->
                add(TetherFastPathCommands.natMasquerade(upstream))
            }
            add(TetherFastPathCommands.forwardFlush())
            upstreams.map { it.iface }.distinct().forEach { upstream ->
                add(TetherFastPathCommands.forwardOut(inputs.tether, upstream))
                add(TetherFastPathCommands.forwardBack(inputs.tether, upstream))
            }
            add(TetherFastPathCommands.mssFlush())
            inputs.cellular?.let { add(TetherFastPathCommands.mssClamp(it.iface)) }
            add(TetherFastPathCommands.ipv6Flush())
            // During the short IPv4 bridge, reject IPv6 immediately so clients use IPv4 instead
            // of waiting on a stale prefix belonging to the previous upstream.
            add(TetherFastPathCommands.ipv6Reject(inputs.tether))
        }
        if (!execAll(commands)) {
            cleanupDormantObjects()
            unavailable("dormant chain preparation failed")
            return false
        }

        prepared = inputs
        lastUnavailableDetail = null
        onEvent(
            PreferenceSwitchEvent.FastPath(
                "Prepared",
                null,
                "${inputs.tether}:${inputs.wifi?.iface ?: "-"}/${inputs.cellular?.iface ?: "-"}",
            ),
        )
        return true
    }

    private suspend fun offloadGate(): String? {
        val now = nowMs()
        if (lastGateFailure != null &&
            lastGateCheckMs != Long.MIN_VALUE &&
            now - lastGateCheckMs < config.unavailableRetryMs
        ) {
            return lastGateFailure
        }
        lastGateCheckMs = now
        val dump = shell.exec(TetherFastPathCommands.dumpsysTethering(), timeoutMs = 5_000L)
        val failure = if (!dump.ok) {
            "dumpsys tethering unavailable"
        } else {
            when (TetherOffloadParser.bpfState(dump.stdout)) {
                TetherOffloadParser.BpfState.ENABLED ->
                    "tether eBPF offload enabled; fast path refused"
                TetherOffloadParser.BpfState.UNKNOWN ->
                    "tether eBPF state unknown; fast path refused"
                TetherOffloadParser.BpfState.DISABLED -> {
                    val hardware = shell.exec(TetherFastPathCommands.hardwareOffloadSetting())
                    if (!hardware.ok ||
                        !TetherOffloadParser.hardwareOffloadDisabled(hardware.stdout)
                    ) {
                        "hardware tether offload is not disabled"
                    } else {
                        null
                    }
                }
            }
        }
        lastGateFailure = failure
        return failure
    }

    private suspend fun linkActiveHooks(): Boolean = execAll(
        listOf(
            TetherFastPathCommands.natLink(),
            TetherFastPathCommands.forwardLink(),
            TetherFastPathCommands.mssLink(),
            TetherFastPathCommands.ipv6Link(),
        ),
    )

    private suspend fun unlinkActiveHooks() {
        // Exact jump deletion is fail-open and harmless when the hook is already absent.
        shell.exec(TetherFastPathCommands.ipv6Unlink())
        shell.exec(TetherFastPathCommands.mssUnlink())
        shell.exec(TetherFastPathCommands.forwardUnlink())
        shell.exec(TetherFastPathCommands.natUnlink())
    }

    private suspend fun cleanupDormantObjects() {
        deleteOwnedCaptureRules()
        unlinkActiveHooks()
        shell.exec(TetherFastPathCommands.ipv6Flush())
        shell.exec(TetherFastPathCommands.ipv6Delete())
        shell.exec(TetherFastPathCommands.mssFlush())
        shell.exec(TetherFastPathCommands.mssDelete())
        shell.exec(TetherFastPathCommands.forwardFlush())
        shell.exec(TetherFastPathCommands.forwardDelete())
        shell.exec(TetherFastPathCommands.natFlush())
        shell.exec(TetherFastPathCommands.natDelete())
        shell.exec(TetherFastPathCommands.activeRouteFlush())
        invalidateLease()
    }

    private suspend fun deleteOwnedCaptureRules() {
        val rules = shell.exec(TetherFastPathCommands.ruleShow())
        if (!rules.ok) return
        NetworkPreferenceParsers.parseTetherRules(rules.stdout)
            .filter {
                it.priority == TetherFastPathCommands.CAPTURE_RULE_PRIORITY &&
                    it.lookup == TetherFastPathCommands.ACTIVE_TABLE.toString()
            }
            .forEach { shell.exec(TetherFastPathCommands.captureRuleDelete(it.inputIface)) }
    }

    private suspend fun ownedCaptureRulePresent(): Boolean {
        val rules = shell.exec(TetherFastPathCommands.ruleShow())
        if (!rules.ok) return true
        return NetworkPreferenceParsers.parseTetherRules(rules.stdout).any {
            it.priority == TetherFastPathCommands.CAPTURE_RULE_PRIORITY &&
                it.lookup == TetherFastPathCommands.ACTIVE_TABLE.toString()
        }
    }

    private suspend fun verifyActive(
        target: NetworkPath,
        upstream: TetherUpstream,
        tether: String,
    ): Boolean {
        val rules = shell.exec(TetherFastPathCommands.ruleShow())
        if (!rules.ok) return false
        val captureOk = NetworkPreferenceParsers.parseTetherRules(rules.stdout).any {
            it.priority == TetherFastPathCommands.CAPTURE_RULE_PRIORITY &&
                it.inputIface == tether &&
                it.lookup == TetherFastPathCommands.ACTIVE_TABLE.toString()
        }
        if (!captureOk) return false
        val routes = shell.exec(TetherFastPathCommands.activeRouteShow())
        return routes.ok &&
            NetworkPreferenceParsers.routeTableUsesPath(
                routes.stdout,
                target,
                upstream.iface,
            )
    }

    private suspend fun armFailsafe(tether: String): Boolean {
        val token = UUID.randomUUID().toString().replace("-", "")
        return runCatching {
            leaseFile.parentFile?.mkdirs()
            val result = shell.exec(
                TetherFastPathCommands.armFailsafe(
                    leasePathForRoot,
                    token,
                    config.leaseMs,
                    tether,
                ),
            )
            if (!result.ok) {
                false
            } else {
                leaseFile.writeText(token, Charsets.US_ASCII)
                lastLeaseMs = nowMs()
                true
            }
        }.getOrElse {
            Log.w(TAG, "fast-path failsafe arm failed: ${it.message}")
            false
        }
    }

    private suspend fun ensureFailsafe(tether: String): Boolean {
        if (lastLeaseMs != 0L && nowMs() - lastLeaseMs < config.leaseRefreshMs) return true
        return armFailsafe(tether)
    }

    private suspend fun failOpenCleanup() {
        deleteOwnedCaptureRules()
        unlinkActiveHooks()
        activeTarget = null
        invalidateLease()
    }

    private fun currentPreparedInputs(): Prepared? {
        val tether = validatedTetherIface() ?: return null
        val wifi = validatedUpstream(NetworkPath.WIFI)
        val cellular = validatedUpstream(NetworkPath.CELLULAR)
        if (wifi == null && cellular == null) return null
        return Prepared(tether, wifi, cellular)
    }

    /**
     * Keep the dual-leg snapshot across an abrupt loss callback. The selected target is always
     * refreshed from current LinkProperties, so a stale interface is never activated.
     */
    private fun activationInputs(target: NetworkPath): Prepared? {
        currentPreparedInputs()?.let { current ->
            if (current.upstream(target) != null) {
                val snapshot = prepared
                return if (snapshot != null && snapshot.tether == current.tether) {
                    current.copy(
                        wifi = current.wifi ?: snapshot.wifi,
                        cellular = current.cellular ?: snapshot.cellular,
                    )
                } else {
                    current
                }
            }
        }
        val snapshot = prepared ?: return null
        val tether = validatedTetherIface() ?: return null
        if (snapshot.tether != tether) return null
        val targetUpstream = validatedUpstream(target) ?: return null
        return when (target) {
            NetworkPath.WIFI -> snapshot.copy(wifi = targetUpstream)
            NetworkPath.CELLULAR -> snapshot.copy(cellular = targetUpstream)
        }
    }

    private fun validatedTetherIface(): String? = tetherIface()?.let {
        runCatching { NetworkPreferenceCommands.requireIface(it) }.getOrNull()
    }

    private fun validatedUpstream(path: NetworkPath): TetherUpstream? {
        val upstream = upstreamFor(path) ?: return null
        return runCatching {
            TetherFastPathCommands.routeReplace(upstream)
            upstream
        }.getOrNull()
    }

    private suspend fun execAll(commands: List<String>): Boolean {
        for (command in commands) {
            if (!shell.exec(command).ok) return false
        }
        return true
    }

    private fun invalidateLease() {
        runCatching { if (leaseFile.exists()) leaseFile.delete() }
        lastLeaseMs = 0L
    }

    private fun unavailable(detail: String): TetherFastPathActivation {
        if (detail != lastUnavailableDetail) {
            onEvent(PreferenceSwitchEvent.FastPath("Unavailable", null, detail))
            Log.w(TAG, detail)
        }
        lastUnavailableDetail = detail
        return TetherFastPathActivation(false, detail)
    }

    companion object {
        private const val TAG = "RootTetherFastPath"
    }
}
