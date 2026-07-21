package dev.jsketi.adaptiverouting.service

import dev.jsketi.adaptiverouting.data.bonding.transport.BondLegProbeState
import dev.jsketi.adaptiverouting.data.bonding.transport.BondLegProbeStatus
import dev.jsketi.adaptiverouting.data.bonding.transport.BondTransportLeg

/** UI/diagnostic snapshot for the operator-controlled Phase 0 UDP/443 dual-leg gate. */
data class BondingFeasibilityState(
    val configured: Boolean = false,
    val configurationError: String? = null,
    val tetherInterface: String? = null,
    val wakeLockHeld: Boolean = false,
    val wifi: BondLegProbeState = BondLegProbeState(BondTransportLeg.WIFI),
    val cellular: BondLegProbeState = BondLegProbeState(BondTransportLeg.CELLULAR),
) {
    /** Both paths' latest completed observation (or in-flight refresh) has a successful 1,200-byte echo. */
    val bothLegsReady: Boolean
        get() = wifi.isReadyOrRechecking() && cellular.isReadyOrRechecking()

    val active: Boolean
        get() = configured && tetherInterface != null
}

private fun BondLegProbeState.isReadyOrRechecking(): Boolean =
    status == BondLegProbeStatus.READY ||
        (status == BondLegProbeStatus.PROBING && validatedPayloadBytes != null)
