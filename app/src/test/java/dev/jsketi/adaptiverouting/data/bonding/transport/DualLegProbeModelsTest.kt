package dev.jsketi.adaptiverouting.data.bonding.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DualLegProbeModelsTest {
    @Test
    fun `endpoint requires a bare host and valid UDP echo parameters`() {
        assertThrows(IllegalArgumentException::class.java) {
            UdpEchoEndpoint("https://relay.example.test/healthz")
        }
        assertThrows(IllegalArgumentException::class.java) {
            UdpEchoEndpoint("relay.example.test", port = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            UdpEchoEndpoint("relay example.test")
        }

        assertEquals(
            443,
            UdpEchoEndpoint("relay.example.test").port,
        )
    }

    @Test
    fun `screen-off and interactive intervals must be positive`() {
        val endpoint = UdpEchoEndpoint("relay.example.test")
        assertThrows(IllegalArgumentException::class.java) {
            DualLegProbeConfig(endpoint = endpoint, interactiveIntervalMs = 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DualLegProbeConfig(endpoint = endpoint, screenOffIntervalMs = 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DualLegProbeConfig(endpoint = endpoint, payloadBytes = 1_401)
        }
    }

    @Test
    fun `default config is explicitly disabled`() {
        assertEquals(null, DualLegProbeConfig().endpoint)
        assertEquals(1_200, DualLegProbeConfig().payloadBytes)
    }
}
