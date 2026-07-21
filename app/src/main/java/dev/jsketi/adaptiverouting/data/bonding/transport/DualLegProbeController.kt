package dev.jsketi.adaptiverouting.data.bonding.transport

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps independent readiness observations for warm WiFi and cellular transport legs.
 *
 * Production callers pass NetworkWarmKeeper.wifiNetwork/cellularNetwork, an
 * [AndroidUdpNetworkBoundEchoProbe], and `{ it.networkHandle }`. The generic Network type is intentional: it
 * makes lifecycle, concurrent probing and stale-result rejection testable on the local JVM without
 * mocking Android framework classes.
 *
 * A network-flow update increments that leg's generation before cancelling its old worker. A probe
 * that ignores cancellation can finish later, but its generation no longer matches and its result
 * is discarded. WiFi and cellular use separate workers, so a blocked leg cannot delay the other.
 */
class DualLegProbeController<N : Any>(
    private val wifiNetwork: StateFlow<N?>,
    private val cellularNetwork: StateFlow<N?>,
    private val probe: NetworkBoundProbe<N>,
    private val networkHandle: (N) -> Long,
    private val config: DualLegProbeConfig = DualLegProbeConfig(),
    private val deviceInteractive: StateFlow<Boolean> = ALWAYS_INTERACTIVE,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
) {
    private val lifecycleEpoch = AtomicLong(0L)
    private val wifiGeneration = AtomicLong(0L)
    private val cellularGeneration = AtomicLong(0L)
    private val lifecycleLock = Any()
    private val wifiStateLock = Any()
    private val cellularStateLock = Any()

    private val _wifiState = MutableStateFlow(BondLegProbeState(BondTransportLeg.WIFI))
    val wifiState: StateFlow<BondLegProbeState> = _wifiState.asStateFlow()

    private val _cellularState = MutableStateFlow(BondLegProbeState(BondTransportLeg.CELLULAR))
    val cellularState: StateFlow<BondLegProbeState> = _cellularState.asStateFlow()

    @Volatile
    private var scope: CoroutineScope? = null

    fun start() {
        synchronized(lifecycleLock) {
            check(scope == null) { "DualLegProbeController already started; call stop() first" }
            val epoch = lifecycleEpoch.incrementAndGet()
            val newScope = CoroutineScope(SupervisorJob() + dispatcher)
            scope = newScope
            newScope.launch {
                observeLeg(
                    leg = BondTransportLeg.WIFI,
                    networks = wifiNetwork,
                    generation = wifiGeneration,
                    epoch = epoch,
                )
            }
            newScope.launch {
                observeLeg(
                    leg = BondTransportLeg.CELLULAR,
                    networks = cellularNetwork,
                    generation = cellularGeneration,
                    epoch = epoch,
                )
            }
        }
    }

    fun stop() {
        val oldScope = synchronized(lifecycleLock) {
            val current = scope ?: return
            scope = null
            lifecycleEpoch.incrementAndGet()
            stopLeg(BondTransportLeg.WIFI)
            stopLeg(BondTransportLeg.CELLULAR)
            current
        }
        oldScope.cancel()
    }

    private suspend fun observeLeg(
        leg: BondTransportLeg,
        networks: StateFlow<N?>,
        generation: AtomicLong,
        epoch: Long,
    ) {
        var worker: Job? = null
        try {
            networks.collect { network ->
                // Invalidate the previous result before cancellation; blocking platform I/O may be
                // late to observe cancellation.
                val nextGeneration = synchronized(stateLockFor(leg)) {
                    generation.incrementAndGet()
                }
                worker?.cancel()
                worker = null

                val endpoint = config.endpoint
                if (endpoint == null) {
                    publish(
                        leg,
                        epoch,
                        nextGeneration,
                        BondLegProbeState(
                            leg = leg,
                            status = BondLegProbeStatus.DISABLED,
                            generation = nextGeneration,
                        ),
                    )
                    return@collect
                }

                if (network == null) {
                    publish(
                        leg,
                        epoch,
                        nextGeneration,
                        BondLegProbeState(
                            leg = leg,
                            status = BondLegProbeStatus.UNAVAILABLE,
                            generation = nextGeneration,
                        ),
                    )
                    return@collect
                }

                val handle = try {
                    networkHandle(network).also {
                        require(it > 0L) { "network handle must be positive" }
                    }
                } catch (failure: Throwable) {
                    publish(
                        leg,
                        epoch,
                        nextGeneration,
                        BondLegProbeState(
                            leg = leg,
                            status = BondLegProbeStatus.FAILED,
                            error = "network_handle: ${failure.asProbeError()}",
                            generation = nextGeneration,
                        ),
                    )
                    return@collect
                }

                worker = currentCoroutineContext().let {
                    CoroutineScope(it).launch {
                        runProbeLoop(leg, network, handle, endpoint, epoch, nextGeneration)
                    }
                }
            }
        } finally {
            worker?.cancel()
        }
    }

    private suspend fun runProbeLoop(
        leg: BondTransportLeg,
        network: N,
        handle: Long,
        endpoint: UdpEchoEndpoint,
        epoch: Long,
        generation: Long,
    ) {
        var attempt = 0L
        while (currentCoroutineContext().isActive) {
            attempt++
            val startedAtMs = nowMs()
            val previous = stateFor(leg).value
            val probingState = if (
                previous.generation == generation && previous.networkHandle == handle
            ) {
                // Keep the last verified observation visible while refreshing it. Consumers can
                // distinguish this from READY by status without flashing the leg back to unknown.
                previous.copy(
                    status = BondLegProbeStatus.PROBING,
                    error = null,
                    attempt = attempt,
                    lastAttemptStartedAtMs = startedAtMs,
                    nextProbeDelayMs = null,
                )
            } else {
                BondLegProbeState(
                    leg = leg,
                    status = BondLegProbeStatus.PROBING,
                    networkHandle = handle,
                    generation = generation,
                    attempt = attempt,
                    lastAttemptStartedAtMs = startedAtMs,
                )
            }
            publish(
                leg,
                epoch,
                generation,
                probingState,
            )

            val result = try {
                probe.probe(
                    NetworkBoundProbeRequest(
                        leg = leg,
                        network = network,
                        networkHandle = handle,
                        generation = generation,
                        endpoint = endpoint,
                        payloadBytes = config.payloadBytes,
                        timeoutMs = config.timeoutMs,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                NetworkBoundProbeResult.Failure(failure.asProbeError())
            }

            val completedAtMs = nowMs()
            val delayMs = if (deviceInteractive.value) {
                config.interactiveIntervalMs
            } else {
                config.screenOffIntervalMs
            }
            val state = when (result) {
                is NetworkBoundProbeResult.Success -> BondLegProbeState(
                    leg = leg,
                    status = BondLegProbeStatus.READY,
                    networkHandle = handle,
                    rttMs = result.rttMs,
                    validatedPayloadBytes = result.validatedPayloadBytes,
                    generation = generation,
                    attempt = attempt,
                    lastAttemptStartedAtMs = startedAtMs,
                    lastAttemptCompletedAtMs = completedAtMs,
                    nextProbeDelayMs = delayMs,
                )
                is NetworkBoundProbeResult.Failure -> BondLegProbeState(
                    leg = leg,
                    status = BondLegProbeStatus.FAILED,
                    networkHandle = handle,
                    error = result.error,
                    generation = generation,
                    attempt = attempt,
                    lastAttemptStartedAtMs = startedAtMs,
                    lastAttemptCompletedAtMs = completedAtMs,
                    nextProbeDelayMs = delayMs,
                )
            }
            publish(leg, epoch, generation, state)
            sleeper(delayMs)
        }
    }

    private fun publish(
        leg: BondTransportLeg,
        epoch: Long,
        generation: Long,
        state: BondLegProbeState,
    ) {
        synchronized(stateLockFor(leg)) {
            if (scope == null || lifecycleEpoch.get() != epoch || generationFor(leg).get() != generation) {
                return
            }
            stateFor(leg).value = state
        }
    }

    private fun stopLeg(leg: BondTransportLeg) {
        synchronized(stateLockFor(leg)) {
            val generation = generationFor(leg).incrementAndGet()
            stateFor(leg).value = BondLegProbeState(
                leg = leg,
                status = BondLegProbeStatus.STOPPED,
                generation = generation,
            )
        }
    }

    private fun generationFor(leg: BondTransportLeg): AtomicLong = when (leg) {
        BondTransportLeg.WIFI -> wifiGeneration
        BondTransportLeg.CELLULAR -> cellularGeneration
    }

    private fun stateFor(leg: BondTransportLeg): MutableStateFlow<BondLegProbeState> = when (leg) {
        BondTransportLeg.WIFI -> _wifiState
        BondTransportLeg.CELLULAR -> _cellularState
    }

    private fun stateLockFor(leg: BondTransportLeg): Any = when (leg) {
        BondTransportLeg.WIFI -> wifiStateLock
        BondTransportLeg.CELLULAR -> cellularStateLock
    }

    private companion object {
        val ALWAYS_INTERACTIVE: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()
    }
}
