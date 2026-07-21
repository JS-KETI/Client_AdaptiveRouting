package dev.jsketi.adaptiverouting.service

import dev.jsketi.adaptiverouting.data.bonding.transport.BondLegProbeState
import dev.jsketi.adaptiverouting.data.bonding.transport.BondLegProbeStatus
import dev.jsketi.adaptiverouting.data.bonding.transport.BondTransportLeg
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BondingFeasibilityStateTest {
    @Test
    fun `gate passes only after both legs validate an echo`() {
        val wifi = ready(BondTransportLeg.WIFI)
        assertFalse(BondingFeasibilityState(wifi = wifi).bothLegsReady)
        assertTrue(
            BondingFeasibilityState(
                wifi = wifi,
                cellular = ready(BondTransportLeg.CELLULAR),
            ).bothLegsReady,
        )
    }

    @Test
    fun `periodic recheck preserves a prior ready observation without UI flicker`() {
        val rechecking = ready(BondTransportLeg.WIFI).copy(status = BondLegProbeStatus.PROBING)
        assertTrue(
            BondingFeasibilityState(
                wifi = rechecking,
                cellular = ready(BondTransportLeg.CELLULAR),
            ).bothLegsReady,
        )

        assertFalse(
            BondingFeasibilityState(
                wifi = BondLegProbeState(BondTransportLeg.WIFI, BondLegProbeStatus.PROBING),
                cellular = ready(BondTransportLeg.CELLULAR),
            ).bothLegsReady,
        )
    }

    @Test
    fun `phase zero is active only with configuration and an attached PC`() {
        assertFalse(BondingFeasibilityState(configured = true).active)
        assertFalse(BondingFeasibilityState(tetherInterface = "ncm0").active)
        assertTrue(BondingFeasibilityState(configured = true, tetherInterface = "ncm0").active)
    }

    private fun ready(leg: BondTransportLeg) = BondLegProbeState(
        leg = leg,
        status = BondLegProbeStatus.READY,
        validatedPayloadBytes = 1_200,
        rttMs = 12.0,
    )
}
