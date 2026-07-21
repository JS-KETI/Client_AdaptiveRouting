package dev.jsketi.adaptiverouting.data.bonding.transport

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DualLegProbeControllerTest {
    private val config = DualLegProbeConfig(
        endpoint = UdpEchoEndpoint("relay.example.test"),
        interactiveIntervalMs = 60_000L,
        screenOffIntervalMs = 120_000L,
        timeoutMs = 1_000,
    )

    @Test
    fun `wifi and cellular probes execute independently and become ready`() = runBlocking {
        val wifi = MutableStateFlow<String?>("wifi-101")
        val cellular = MutableStateFlow<String?>("cell-202")
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val entered = AtomicInteger(0)
        val bothEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val probe = NetworkBoundProbe<String> { request ->
            val current = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, current) }
            if (entered.incrementAndGet() == 2) bothEntered.complete(Unit)
            try {
                release.await()
                NetworkBoundProbeResult.Success(
                    rttMs = if (request.leg == BondTransportLeg.WIFI) 11.0 else 22.0,
                    validatedPayloadBytes = request.payloadBytes,
                )
            } finally {
                active.decrementAndGet()
            }
        }
        val controller = controller(wifi, cellular, probe)

        controller.start()
        withTimeout(2_000L) { bothEntered.await() }
        assertEquals(2, maxActive.get())
        release.complete(Unit)

        awaitState { controller.wifiState.value.status == BondLegProbeStatus.READY }
        awaitState { controller.cellularState.value.status == BondLegProbeStatus.READY }
        assertEquals(101L, controller.wifiState.value.networkHandle)
        assertEquals(202L, controller.cellularState.value.networkHandle)
        assertEquals(11.0, controller.wifiState.value.rttMs!!, 0.0)
        assertEquals(22.0, controller.cellularState.value.rttMs!!, 0.0)
        assertEquals(1_200, controller.wifiState.value.validatedPayloadBytes)
        assertEquals(1_200, controller.cellularState.value.validatedPayloadBytes)
        controller.stop()
    }

    @Test
    fun `network replacement rejects a late result from the previous generation`() = runBlocking {
        val wifi = MutableStateFlow<String?>("wifi-101")
        val cellular = MutableStateFlow<String?>(null)
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val probe = NetworkBoundProbe<String> { request ->
            if (request.networkHandle == 101L) {
                oldStarted.complete(Unit)
                // Model platform I/O that does not return immediately when its Job is cancelled.
                withContext(NonCancellable) { releaseOld.await() }
                NetworkBoundProbeResult.Success(999.0, request.payloadBytes)
            } else {
                NetworkBoundProbeResult.Success(17.0, request.payloadBytes)
            }
        }
        val controller = controller(wifi, cellular, probe)

        controller.start()
        withTimeout(2_000L) { oldStarted.await() }
        val oldGeneration = controller.wifiState.value.generation
        wifi.value = "wifi-303"

        awaitState {
            val state = controller.wifiState.value
            state.status == BondLegProbeStatus.READY && state.networkHandle == 303L
        }
        val replacementGeneration = controller.wifiState.value.generation
        assertTrue(replacementGeneration > oldGeneration)
        releaseOld.complete(Unit)
        delay(50L)

        assertEquals(303L, controller.wifiState.value.networkHandle)
        assertEquals(17.0, controller.wifiState.value.rttMs!!, 0.0)
        assertEquals(replacementGeneration, controller.wifiState.value.generation)
        controller.stop()
    }

    @Test
    fun `stop invalidates an in-flight result and is idempotent`() = runBlocking {
        val wifi = MutableStateFlow<String?>("wifi-101")
        val cellular = MutableStateFlow<String?>(null)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val probe = NetworkBoundProbe<String> {
            started.complete(Unit)
            withContext(NonCancellable) { release.await() }
            NetworkBoundProbeResult.Success(5.0, it.payloadBytes)
        }
        val controller = controller(wifi, cellular, probe)

        controller.start()
        withTimeout(2_000L) { started.await() }
        controller.stop()
        controller.stop()
        val stoppedGeneration = controller.wifiState.value.generation
        release.complete(Unit)
        delay(50L)

        assertEquals(BondLegProbeStatus.STOPPED, controller.wifiState.value.status)
        assertEquals(stoppedGeneration, controller.wifiState.value.generation)
    }

    @Test
    fun `screen-off cadence is visible in state and used by the scheduler`() = runBlocking {
        val wifi = MutableStateFlow<String?>("wifi-101")
        val cellular = MutableStateFlow<String?>(null)
        val interactive = MutableStateFlow(false)
        val scheduledDelay = CompletableDeferred<Long>()
        val controller = DualLegProbeController(
            wifiNetwork = wifi,
            cellularNetwork = cellular,
            probe = NetworkBoundProbe {
                NetworkBoundProbeResult.Success(9.0, it.payloadBytes)
            },
            networkHandle = ::handleOf,
            config = config,
            deviceInteractive = interactive,
            dispatcher = Dispatchers.Default,
            sleeper = {
                scheduledDelay.complete(it)
                awaitCancellation()
            },
        )

        controller.start()
        assertEquals(120_000L, withTimeout(2_000L) { scheduledDelay.await() })
        awaitState { controller.wifiState.value.status == BondLegProbeStatus.READY }
        assertEquals(120_000L, controller.wifiState.value.nextProbeDelayMs)
        controller.stop()
    }

    @Test
    fun `probe exception becomes a leg-local failed state`() = runBlocking {
        val wifi = MutableStateFlow<String?>("wifi-101")
        val cellular = MutableStateFlow<String?>(null)
        val controller = controller(
            wifi,
            cellular,
            NetworkBoundProbe { throw IllegalStateException("relay unavailable") },
        )

        controller.start()
        awaitState { controller.wifiState.value.status == BondLegProbeStatus.FAILED }
        assertTrue(controller.wifiState.value.error!!.contains("relay unavailable"))
        assertEquals(BondLegProbeStatus.UNAVAILABLE, controller.cellularState.value.status)
        controller.stop()
    }

    @Test
    fun `refresh probing preserves the last ready observation`() = runBlocking {
        val wifi = MutableStateFlow<String?>("wifi-101")
        val cellular = MutableStateFlow<String?>(null)
        val calls = AtomicInteger(0)
        val refreshStarted = CompletableDeferred<Unit>()
        val controller = DualLegProbeController(
            wifiNetwork = wifi,
            cellularNetwork = cellular,
            probe = NetworkBoundProbe { request ->
                if (calls.incrementAndGet() == 1) {
                    NetworkBoundProbeResult.Success(12.0, request.payloadBytes)
                } else {
                    refreshStarted.complete(Unit)
                    awaitCancellation()
                }
            },
            networkHandle = ::handleOf,
            config = config,
            dispatcher = Dispatchers.Default,
            sleeper = { },
        )

        controller.start()
        withTimeout(2_000L) { refreshStarted.await() }
        val refreshing = controller.wifiState.value
        assertEquals(BondLegProbeStatus.PROBING, refreshing.status)
        assertEquals(12.0, refreshing.rttMs!!, 0.0)
        assertEquals(1_200, refreshing.validatedPayloadBytes)
        assertTrue(refreshing.lastAttemptCompletedAtMs != null)
        assertEquals(2L, refreshing.attempt)
        controller.stop()
    }

    @Test
    fun `missing relay endpoint is disabled and emits no probe traffic`() = runBlocking {
        val wifi = MutableStateFlow<String?>("wifi-101")
        val cellular = MutableStateFlow<String?>("cell-202")
        val calls = AtomicInteger(0)
        val controller = DualLegProbeController(
            wifiNetwork = wifi,
            cellularNetwork = cellular,
            probe = NetworkBoundProbe<String> {
                calls.incrementAndGet()
                NetworkBoundProbeResult.Success(1.0, it.payloadBytes)
            },
            networkHandle = ::handleOf,
            dispatcher = Dispatchers.Default,
        )

        controller.start()
        awaitState {
            controller.wifiState.value.status == BondLegProbeStatus.DISABLED &&
                controller.cellularState.value.status == BondLegProbeStatus.DISABLED
        }
        assertEquals(0, calls.get())
        controller.stop()
    }

    private fun controller(
        wifi: MutableStateFlow<String?>,
        cellular: MutableStateFlow<String?>,
        probe: NetworkBoundProbe<String>,
    ) = DualLegProbeController(
        wifiNetwork = wifi,
        cellularNetwork = cellular,
        probe = probe,
        networkHandle = ::handleOf,
        config = config,
        dispatcher = Dispatchers.Default,
    )

    private suspend fun awaitState(predicate: () -> Boolean) {
        withTimeout(2_000L) {
            while (!predicate()) delay(5L)
        }
    }

    private companion object {
        fun handleOf(network: String): Long = network.substringAfterLast('-').toLong()
    }
}
