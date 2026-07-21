package dev.jsketi.adaptiverouting.data.bonding.transport

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UdpNetworkBoundEchoProbeTest {
    @Test
    fun `leg-bound resolver and socket binder reach an exact UDP echo`() = runBlocking {
        val server = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val serverJob = launch(Dispatchers.IO) { echoOne(server, mutate = false) }
        val binding = RecordingBinding()
        val nonce = ByteArray(1_200) { it.toByte() }
        val probe = UdpNetworkBoundEchoProbe(
            binding = binding,
            nonceBytes = { nonce.copyOf() },
        )

        try {
            val result = probe.probe(request(server.localPort))

            assertTrue(result is NetworkBoundProbeResult.Success)
            assertEquals("wifi-network", binding.resolvedNetwork)
            assertEquals("relay.test", binding.resolvedHost)
            assertEquals("wifi-network", binding.boundNetwork)
            assertTrue((result as NetworkBoundProbeResult.Success).rttMs >= 0.0)
            assertEquals(1_200, result.validatedPayloadBytes)
        } finally {
            server.close()
            serverJob.join()
        }
    }

    @Test
    fun `non-matching echo is rejected`() = runBlocking {
        val server = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val serverJob = launch(Dispatchers.IO) { echoOne(server, mutate = true) }
        val probe = UdpNetworkBoundEchoProbe(
            binding = RecordingBinding(),
            nonceBytes = { ByteArray(it) { index -> index.toByte() } },
        )

        try {
            val result = probe.probe(request(server.localPort))

            assertEquals(
                "echo_mismatch",
                (result as NetworkBoundProbeResult.Failure).error,
            )
        } finally {
            server.close()
            serverJob.join()
        }
    }

    @Test
    fun `a failed first resolved address falls through to the next address`() = runBlocking {
        val server = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val serverJob = launch(Dispatchers.IO) { echoOne(server, mutate = false) }
        val binding = RecordingBinding(
            addresses = listOf(
                InetAddress.getByName("192.0.2.1"),
                InetAddress.getLoopbackAddress(),
            ),
        )
        val probe = UdpNetworkBoundEchoProbe(
            binding = binding,
            nonceBytes = { ByteArray(it) { index -> index.toByte() } },
        )

        try {
            val result = probe.probe(request(server.localPort, timeoutMs = 1_000))
            assertTrue(result is NetworkBoundProbeResult.Success)
        } finally {
            server.close()
            serverJob.join()
        }
    }

    @Test
    fun `resolver work is included in the configured timeout`() = runBlocking {
        val binding = object : DatagramNetworkBinding<String> {
            override fun resolve(network: String, host: String): List<InetAddress> {
                Thread.sleep(10_000L)
                return listOf(InetAddress.getLoopbackAddress())
            }

            override fun bind(network: String, socket: DatagramSocket) = Unit
        }
        val probe = UdpNetworkBoundEchoProbe(binding)

        val result = probe.probe(request(port = 443, timeoutMs = 50))

        assertEquals("dns_timeout", (result as NetworkBoundProbeResult.Failure).error)
    }

    private fun request(port: Int, timeoutMs: Int = 1_000) = NetworkBoundProbeRequest(
        leg = BondTransportLeg.WIFI,
        network = "wifi-network",
        networkHandle = 101L,
        generation = 1L,
        endpoint = UdpEchoEndpoint(host = "relay.test", port = port),
        payloadBytes = 1_200,
        timeoutMs = timeoutMs,
    )

    private fun echoOne(server: DatagramSocket, mutate: Boolean) {
        val buffer = ByteArray(1_201)
        val request = DatagramPacket(buffer, buffer.size)
        server.receive(request)
        if (mutate && request.length > 0) buffer[0] = (buffer[0].toInt() xor 0xff).toByte()
        server.send(DatagramPacket(buffer, request.length, request.socketAddress))
    }

    private class RecordingBinding(
        private val addresses: List<InetAddress> = listOf(InetAddress.getLoopbackAddress()),
    ) : DatagramNetworkBinding<String> {
        var resolvedNetwork: String? = null
        var resolvedHost: String? = null
        var boundNetwork: String? = null

        override fun resolve(network: String, host: String): List<InetAddress> {
            resolvedNetwork = network
            resolvedHost = host
            return addresses
        }

        override fun bind(network: String, socket: DatagramSocket) {
            boundNetwork = network
        }
    }
}
