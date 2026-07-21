package dev.jsketi.adaptiverouting.domain.bonding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FastLegHealthStateMachineTest {
    private val sessionEpoch = 7L

    private data class DirectionHealth(
        val uplink: ApplicationDelivery = ApplicationDelivery.DELIVERED,
        val downlink: ApplicationDelivery = ApplicationDelivery.DELIVERED,
        val transport: QuicTransportSignal = QuicTransportSignal.ACKED,
        val generation: Long,
    )

    private fun machine(
        profile: BondingProfile = BondingProfile.BALANCED,
    ) = FastLegHealthStateMachine(
        initialPolicy = BondingPolicy(
            sessionEpoch = sessionEpoch,
            policyEpoch = 1L,
            profile = profile,
        ),
    )

    private fun ready(
        machine: FastLegHealthStateMachine,
        leg: BondLeg,
        generation: Long,
        atMs: Long = 0L,
    ) {
        machine.accept(BondingCommand.LegDiscovered(sessionEpoch, leg, generation, atMs))
        machine.accept(BondingCommand.LegPathReady(sessionEpoch, leg, generation, atMs))
    }

    private fun readyBoth(machine: FastLegHealthStateMachine) {
        ready(machine, BondLeg.WIFI, 10L)
        ready(machine, BondLeg.CELLULAR, 20L)
    }

    private fun tick(
        machine: FastLegHealthStateMachine,
        epoch: Long,
        wifi: DirectionHealth? = DirectionHealth(generation = 10L),
        cell: DirectionHealth? = DirectionHealth(generation = 20L),
        policyEpoch: Long = 1L,
        atMs: Long = epoch * 200L,
    ): BondingTransition {
        val health = listOfNotNull(
            wifi?.let {
                LegHealthReport(BondLeg.WIFI, it.generation, epoch, it.transport, it.uplink)
            },
            cell?.let {
                LegHealthReport(BondLeg.CELLULAR, it.generation, epoch, it.transport, it.uplink)
            },
        )
        val downlink = listOfNotNull(
            wifi?.let {
                DownlinkDeliveryReport(BondLeg.WIFI, it.generation, epoch, it.downlink)
            },
            cell?.let {
                DownlinkDeliveryReport(BondLeg.CELLULAR, it.generation, epoch, it.downlink)
            },
        )
        return machine.accept(
            BondingCommand.HealthTick(
                epoch = HealthEpochId(sessionEpoch, policyEpoch, epoch),
                atMs = atMs,
                legReports = health,
                downlinkReports = downlink,
            ),
        )
    }

    @Test
    fun `transport ACK cannot replace bidirectional application delivery`() {
        val machine = machine()
        readyBoth(machine)
        val downlinkMiss = DirectionHealth(
            generation = 10L,
            transport = QuicTransportSignal.ACKED,
            uplink = ApplicationDelivery.DELIVERED,
            downlink = ApplicationDelivery.MISSED,
        )

        tick(machine, epoch = 1L, wifi = downlinkMiss)
        val second = tick(machine, epoch = 2L, wifi = downlinkMiss)

        val wifi = second.snapshot.legs.getValue(BondLeg.WIFI)
        assertEquals(QuicTransportSignal.ACKED, wifi.lastTransportSignal)
        assertEquals(ApplicationDelivery.DELIVERED, wifi.lastUplinkDelivery)
        assertEquals(ApplicationDelivery.MISSED, wifi.lastDownlinkDelivery)
        assertEquals(BondLegState.SUSPECT, wifi.state)
        assertEquals(2, wifi.consecutiveMisses)
        assertEquals(SchedulerState.PROTECT, second.snapshot.scheduler.state)
        assertTrue(
            second.events.filterIsInstance<BondingEvent.ProtectionActivated>().any {
                it.reason == ProtectionReason.TWO_DELIVERY_MISSES
            },
        )
    }

    @Test
    fun `third delivery miss fails over within three 200ms epochs`() {
        val machine = machine()
        readyBoth(machine)
        val missed = DirectionHealth(
            generation = 10L,
            transport = QuicTransportSignal.ACKED,
            uplink = ApplicationDelivery.MISSED,
            downlink = ApplicationDelivery.MISSED,
        )

        tick(machine, 1L, wifi = missed)
        tick(machine, 2L, wifi = missed)
        val third = tick(machine, 3L, wifi = missed)

        assertEquals(BondLegState.DEAD, third.snapshot.legs.getValue(BondLeg.WIFI).state)
        assertEquals(BondLeg.CELLULAR, third.snapshot.scheduler.primaryLeg)
        // The packet primary has moved, while the minimum post-failover protection hold remains.
        assertEquals(SchedulerState.PROTECT, third.snapshot.scheduler.state)
        assertTrue(
            third.events.filterIsInstance<BondingEvent.FastFailover>().any {
                it.from == BondLeg.WIFI &&
                    it.to == BondLeg.CELLULAR &&
                    it.reason == FailoverReason.THREE_DELIVERY_MISSES
            },
        )

        for (epoch in 4L..12L) tick(machine, epoch, wifi = null)
        val released = tick(machine, 13L, wifi = null, atMs = 2_600L)
        assertEquals(SchedulerState.PRIMARY_CELL, released.snapshot.scheduler.state)
    }

    @Test
    fun `dead leg recovers only after three consecutive bidirectional deliveries`() {
        val machine = machine()
        readyBoth(machine)
        val missed = DirectionHealth(
            generation = 10L,
            uplink = ApplicationDelivery.MISSED,
            downlink = ApplicationDelivery.MISSED,
        )
        tick(machine, 1L, wifi = missed)
        tick(machine, 2L, wifi = missed)
        tick(machine, 3L, wifi = missed)

        tick(machine, 4L)
        val secondRecovery = tick(machine, 5L)
        assertEquals(
            BondLegState.DEAD,
            secondRecovery.snapshot.legs.getValue(BondLeg.WIFI).state,
        )

        val recovered = tick(machine, 6L)
        assertEquals(BondLegState.READY, recovered.snapshot.legs.getValue(BondLeg.WIFI).state)
        assertEquals(BondLeg.CELLULAR, recovered.snapshot.scheduler.primaryLeg)
        assertTrue(recovered.events.any { it is BondingEvent.RecoveryConfirmed })

        val policyChange = machine.accept(
            BondingCommand.UpdatePolicy(
                policy = BondingPolicy(
                    sessionEpoch = sessionEpoch,
                    policyEpoch = 2L,
                    preferredLeg = BondLeg.WIFI,
                ),
                atMs = 3_000L,
            ),
        )
        assertEquals(BondLeg.WIFI, policyChange.snapshot.scheduler.primaryLeg)
    }

    @Test
    fun `draining generation rejects delayed lifecycle and health events`() {
        val machine = machine()
        readyBoth(machine)

        val draining = machine.accept(
            BondingCommand.BeginDrain(sessionEpoch, BondLeg.WIFI, 10L, atMs = 100L),
        )
        assertEquals(BondLegState.DRAINING, draining.snapshot.legs.getValue(BondLeg.WIFI).state)
        assertEquals(BondLeg.CELLULAR, draining.snapshot.scheduler.primaryLeg)

        machine.accept(BondingCommand.LegDiscovered(sessionEpoch, BondLeg.WIFI, 11L, atMs = 120L))
        val staleReady = machine.accept(
            BondingCommand.LegPathReady(sessionEpoch, BondLeg.WIFI, 10L, atMs = 140L),
        )
        assertEquals(BondLegState.CONNECTING, staleReady.snapshot.legs.getValue(BondLeg.WIFI).state)
        assertTrue(
            staleReady.events.filterIsInstance<BondingEvent.InputIgnored>().any {
                it.reason == IgnoredInputReason.PATH_GENERATION
            },
        )

        val staleHealth = tick(
            machine = machine,
            epoch = 1L,
            wifi = DirectionHealth(generation = 10L),
        )
        assertEquals(BondLegState.CONNECTING, staleHealth.snapshot.legs.getValue(BondLeg.WIFI).state)
        assertTrue(staleHealth.events.any { it is BondingEvent.InputIgnored })

        machine.accept(BondingCommand.LegPathReady(sessionEpoch, BondLeg.WIFI, 11L, atMs = 220L))
        val lateRemove = machine.accept(
            BondingCommand.LegRemoved(sessionEpoch, BondLeg.WIFI, 10L, atMs = 240L),
        )
        assertEquals(BondLegState.READY, lateRemove.snapshot.legs.getValue(BondLeg.WIFI).state)
        assertTrue(
            lateRemove.events.filterIsInstance<BondingEvent.InputIgnored>().any {
                it.reason == IgnoredInputReason.PATH_GENERATION
            },
        )
    }

    @Test
    fun `stale health and policy epochs cannot advance miss counters`() {
        val machine = machine()
        readyBoth(machine)
        val missed = DirectionHealth(
            generation = 10L,
            uplink = ApplicationDelivery.MISSED,
            downlink = ApplicationDelivery.MISSED,
        )
        tick(machine, epoch = 1L, wifi = missed)

        val duplicate = tick(machine, epoch = 1L, wifi = missed, atMs = 220L)
        assertEquals(1, duplicate.snapshot.legs.getValue(BondLeg.WIFI).consecutiveMisses)
        assertTrue(
            duplicate.events.filterIsInstance<BondingEvent.InputIgnored>().any {
                it.reason == IgnoredInputReason.HEALTH_EPOCH
            },
        )

        val wrongPolicy = tick(machine, epoch = 2L, wifi = missed, policyEpoch = 99L)
        assertEquals(1, wrongPolicy.snapshot.legs.getValue(BondLeg.WIFI).consecutiveMisses)
        assertEquals(1L, wrongPolicy.snapshot.lastHealthEpoch)

        val stalePolicy = machine.accept(
            BondingCommand.UpdatePolicy(
                policy = BondingPolicy(sessionEpoch, policyEpoch = 1L),
                atMs = 500L,
            ),
        )
        assertFalse(stalePolicy.events.any { it is BondingEvent.PolicyApplied })
        assertTrue(
            stalePolicy.events.filterIsInstance<BondingEvent.InputIgnored>().any {
                it.reason == IgnoredInputReason.POLICY_EPOCH
            },
        )

        val healthy = tick(machine, epoch = 2L)
        assertEquals(0, healthy.snapshot.legs.getValue(BondLeg.WIFI).consecutiveMisses)
        assertEquals(BondLegState.READY, healthy.snapshot.legs.getValue(BondLeg.WIFI).state)
    }

    @Test
    fun `stale generation reports do not hide missing reports for a ready replacement`() {
        val machine = machine()
        readyBoth(machine)
        ready(machine, BondLeg.WIFI, generation = 11L, atMs = 100L)

        val staleWifi = DirectionHealth(generation = 10L)
        tick(machine, epoch = 1L, wifi = staleWifi)
        val second = tick(machine, epoch = 2L, wifi = staleWifi)
        assertEquals(BondLegState.SUSPECT, second.snapshot.legs.getValue(BondLeg.WIFI).state)

        val third = tick(machine, epoch = 3L, wifi = staleWifi)
        assertEquals(BondLegState.DEAD, third.snapshot.legs.getValue(BondLeg.WIFI).state)
        assertEquals(BondLeg.CELLULAR, third.snapshot.scheduler.primaryLeg)
    }

    @Test
    fun `skipped health epochs consume the real miss budget`() {
        val machine = machine()
        readyBoth(machine)
        tick(machine, epoch = 1L)

        val jumped = tick(machine, epoch = 5L, wifi = null, atMs = 1_000L)

        assertEquals(BondLegState.DEAD, jumped.snapshot.legs.getValue(BondLeg.WIFI).state)
        assertEquals(BondLegState.DEAD, jumped.snapshot.legs.getValue(BondLeg.CELLULAR).state)
        assertEquals(SchedulerState.NO_PATH, jumped.snapshot.scheduler.state)
    }

    @Test
    fun `health epoch cannot advance faster than the configured 200ms clock`() {
        val machine = machine()
        readyBoth(machine)
        tick(machine, epoch = 1L, atMs = 200L)

        val early = tick(machine, epoch = 2L, wifi = null, atMs = 200L)

        assertEquals(1L, early.snapshot.lastHealthEpoch)
        assertEquals(0, early.snapshot.legs.getValue(BondLeg.WIFI).consecutiveMisses)
        assertTrue(
            early.events.filterIsInstance<BondingEvent.InputIgnored>().any {
                it.reason == IgnoredInputReason.HEALTH_EPOCH
            },
        )
    }

    @Test
    fun `elapsed clock gaps consume misses even if the owner increments epoch only once`() {
        val machine = machine()
        readyBoth(machine)
        tick(machine, epoch = 1L, atMs = 200L)

        val delayed = tick(machine, epoch = 2L, atMs = 2_200L)

        assertEquals(BondLegState.DEAD, delayed.snapshot.legs.getValue(BondLeg.WIFI).state)
        assertEquals(BondLegState.DEAD, delayed.snapshot.legs.getValue(BondLeg.CELLULAR).state)
        assertEquals(SchedulerState.NO_PATH, delayed.snapshot.scheduler.state)
    }

    @Test
    fun `network loss bypasses miss debounce and immediately selects ready alternate`() {
        val machine = machine()
        readyBoth(machine)

        val failed = machine.accept(
            BondingCommand.LegFailed(
                sessionEpoch = sessionEpoch,
                leg = BondLeg.WIFI,
                generation = 10L,
                cause = ImmediateFailureCause.NETWORK_LOST,
                atMs = 100L,
            ),
        )

        assertEquals(BondLegState.DEAD, failed.snapshot.legs.getValue(BondLeg.WIFI).state)
        assertEquals(BondLeg.CELLULAR, failed.snapshot.scheduler.primaryLeg)
        assertTrue(
            failed.events.filterIsInstance<BondingEvent.FastFailover>().any {
                it.reason == FailoverReason.NETWORK_LOST
            },
        )
    }

    @Test
    fun `critical duplicates both legs while economy does not penalize an unsampled standby`() {
        val critical = machine(BondingProfile.CRITICAL)
        readyBoth(critical)
        assertEquals(SchedulerState.PROTECT, critical.snapshot().scheduler.state)
        assertEquals(setOf(BondLeg.WIFI, BondLeg.CELLULAR), critical.snapshot().scheduler.transmitLegs)

        val economy = machine(BondingProfile.ECONOMY)
        readyBoth(economy)
        tick(economy, epoch = 1L, cell = null)
        tick(economy, epoch = 2L, cell = null)
        val standby = economy.snapshot().legs.getValue(BondLeg.CELLULAR)
        assertEquals(BondLegState.READY, standby.state)
        assertEquals(0, standby.consecutiveMisses)
        assertEquals(SchedulerState.PRIMARY_WIFI, economy.snapshot().scheduler.state)
    }

    @Test
    fun `monotonic slow policy can select bond and direct fallback scheduler states`() {
        val machine = machine()
        readyBoth(machine)

        val bonded = machine.accept(
            BondingCommand.UpdatePolicy(
                BondingPolicy(
                    sessionEpoch = sessionEpoch,
                    policyEpoch = 2L,
                    intent = SchedulerIntent.BOND,
                ),
                atMs = 100L,
            ),
        )
        assertEquals(SchedulerState.BOND, bonded.snapshot.scheduler.state)

        val fallback = machine.accept(
            BondingCommand.UpdatePolicy(
                BondingPolicy(
                    sessionEpoch = sessionEpoch,
                    policyEpoch = 3L,
                    intent = SchedulerIntent.DIRECT_FALLBACK,
                ),
                atMs = 200L,
            ),
        )
        assertEquals(SchedulerState.DIRECT_FALLBACK, fallback.snapshot.scheduler.state)
        assertTrue(fallback.snapshot.scheduler.transmitLegs.isEmpty())
    }
}
