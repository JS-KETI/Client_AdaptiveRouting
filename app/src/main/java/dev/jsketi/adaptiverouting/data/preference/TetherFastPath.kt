package dev.jsketi.adaptiverouting.data.preference

import dev.jsketi.adaptiverouting.domain.model.NetworkPath

/**
 * Short-lived, app-owned IPv4 forwarding bridge used only while Android netd moves the stock
 * tethering upstream. Implementations must fail open: an unavailable or failed bridge must leave
 * the stock pref-21000 tethering rule usable.
 */
interface TetherFastPath {
    /** Prepare dormant route/NAT/forwarding objects without capturing tether traffic. */
    suspend fun reconcile()

    /** Atomically capture tether traffic onto [target] after all supporting objects are ready. */
    suspend fun activate(target: NetworkPath): TetherFastPathActivation

    /** Stop capturing first, then unlink temporary packet-processing chains. */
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
