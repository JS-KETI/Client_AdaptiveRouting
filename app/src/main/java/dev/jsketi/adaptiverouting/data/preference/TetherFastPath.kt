package dev.jsketi.adaptiverouting.data.preference

import dev.jsketi.adaptiverouting.domain.model.NetworkPath

/**
 * App-owned IPv4 path for tether-originated traffic.
 *
 * The selected path remains captured while routing is enabled; it is not coupled to the phone's
 * global default network or Android netd's stock tether-upstream convergence. Implementations must
 * fail open so an unavailable path leaves the stock pref-21000 tethering rule usable.
 */
interface TetherFastPath {
    /** Prepare dormant route/NAT/forwarding objects without capturing tether traffic. */
    suspend fun reconcile()

    /** Atomically capture tether traffic onto [target] after all supporting objects are ready. */
    suspend fun activate(target: NetworkPath): TetherFastPathActivation

    /** Stop capturing first, then unlink app-owned packet-processing chains. */
    suspend fun release(): Boolean

    /** Remove all app-owned state. Safe to call after a previous process crash. */
    suspend fun teardown()
}

data class TetherFastPathActivation(
    val active: Boolean,
    val detail: String,
)

data class TetherUpstream(
    val iface: String,
    val ipv4Gateway: String?,
)

object NoopTetherFastPath : TetherFastPath {
    override suspend fun reconcile() = Unit

    override suspend fun activate(target: NetworkPath) =
        TetherFastPathActivation(active = false, detail = "disabled")

    override suspend fun release(): Boolean = true

    override suspend fun teardown() = Unit
}
