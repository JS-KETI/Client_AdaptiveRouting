package dev.jsketi.adaptiverouting.data.bonding.transport

import android.net.Network
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Android-facing controller wired directly to NetworkWarmKeeper's two Network flows. */
class AndroidDualLegProbeController(
    wifiNetwork: StateFlow<Network?>,
    cellularNetwork: StateFlow<Network?>,
    config: DualLegProbeConfig = DualLegProbeConfig(),
    deviceInteractive: StateFlow<Boolean> = ALWAYS_INTERACTIVE,
    probe: NetworkBoundProbe<Network> = AndroidUdpNetworkBoundEchoProbe(),
) {
    private val delegate = DualLegProbeController(
        wifiNetwork = wifiNetwork,
        cellularNetwork = cellularNetwork,
        probe = probe,
        networkHandle = Network::getNetworkHandle,
        config = config,
        deviceInteractive = deviceInteractive,
    )

    val wifiState: StateFlow<BondLegProbeState> = delegate.wifiState
    val cellularState: StateFlow<BondLegProbeState> = delegate.cellularState

    fun start() = delegate.start()

    fun stop() = delegate.stop()

    private companion object {
        val ALWAYS_INTERACTIVE: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()
    }
}
