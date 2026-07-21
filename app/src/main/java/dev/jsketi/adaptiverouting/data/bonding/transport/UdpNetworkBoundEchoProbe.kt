package dev.jsketi.adaptiverouting.data.bonding.transport

import android.net.Network
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Operations that must be performed through the selected network rather than the OS default. */
interface DatagramNetworkBinding<N : Any> {
    fun resolve(network: N, host: String): List<InetAddress>

    fun bind(network: N, socket: DatagramSocket)
}

/** Android binding used by the production Phase 0 probe. */
object AndroidDatagramNetworkBinding : DatagramNetworkBinding<Network> {
    override fun resolve(network: Network, host: String): List<InetAddress> =
        network.getAllByName(host).toList()

    override fun bind(network: Network, socket: DatagramSocket) {
        network.bindSocket(socket)
    }
}

/**
 * Sends a random nonce to a relay UDP echo service and accepts only a byte-for-byte echo.
 *
 * Resolution uses [DatagramNetworkBinding.resolve] and the socket is bound before connect/send, so
 * both DNS and UDP/443 use the specific warm WiFi or cellular network. The default 1,200-byte echo
 * is a minimum QUIC viability baseline, not PMTU discovery. This is a transport feasibility gate,
 * not a substitute for PathProber's quality/loss sampling.
 */
class UdpNetworkBoundEchoProbe<N : Any>(
    private val binding: DatagramNetworkBinding<N>,
    private val nonceBytes: (Int) -> ByteArray = { size ->
        ByteArray(size).also(SECURE_RANDOM::nextBytes)
    },
) : NetworkBoundProbe<N> {
    override suspend fun probe(
        request: NetworkBoundProbeRequest<N>,
    ): NetworkBoundProbeResult = withContext(Dispatchers.IO) {
        val deadlineNs = System.nanoTime() + request.timeoutMs * 1_000_000L
        val payload = nonceBytes(request.payloadBytes)
        if (payload.size != request.payloadBytes) {
            return@withContext NetworkBoundProbeResult.Failure("invalid_nonce_size")
        }

        val addresses = try {
            withTimeout(request.timeoutMs.toLong()) {
                runInterruptible { binding.resolve(request.network, request.endpoint.host) }
            }.distinct()
        } catch (_: TimeoutCancellationException) {
            return@withContext NetworkBoundProbeResult.Failure("dns_timeout")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            return@withContext NetworkBoundProbeResult.Failure(failure.asProbeError())
        }
        if (addresses.isEmpty()) {
            return@withContext NetworkBoundProbeResult.Failure("dns_no_addresses")
        }

        var lastFailure: NetworkBoundProbeResult.Failure =
            NetworkBoundProbeResult.Failure("udp_timeout")
        addresses.forEachIndexed { index, address ->
            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) {
                return@withContext NetworkBoundProbeResult.Failure("udp_timeout")
            }
            // A black-holed first AAAA/A result must not consume the entire request budget.
            val addressesLeft = addresses.size - index
            val remainingMs = ((remainingNs + 999_999L) / 1_000_000L).coerceAtLeast(1L)
            val perAddressTimeoutMs = (remainingMs / addressesLeft)
                .coerceIn(1L, Int.MAX_VALUE.toLong())
                .toInt()
            when (val result = probeAddress(request, address, payload, perAddressTimeoutMs)) {
                is NetworkBoundProbeResult.Success -> return@withContext result
                is NetworkBoundProbeResult.Failure -> lastFailure = result
            }
        }
        lastFailure
    }

    private fun probeAddress(
        request: NetworkBoundProbeRequest<N>,
        address: InetAddress,
        payload: ByteArray,
        timeoutMs: Int,
    ): NetworkBoundProbeResult {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(null)
            socket.reuseAddress = false
            socket.bind(InetSocketAddress(0))
            binding.bind(request.network, socket)
            socket.connect(InetSocketAddress(address, request.endpoint.port))
            socket.soTimeout = timeoutMs

            val startedNs = System.nanoTime()
            socket.send(DatagramPacket(payload, payload.size))
            val receivedBytes = ByteArray(request.payloadBytes + 1)
            val received = DatagramPacket(receivedBytes, receivedBytes.size)
            socket.receive(received)
            val rttMs = (System.nanoTime() - startedNs) / 1_000_000.0

            if (received.length != payload.size ||
                !payload.contentEquals(receivedBytes.copyOf(received.length))
            ) {
                return NetworkBoundProbeResult.Failure("echo_mismatch")
            } else {
                return NetworkBoundProbeResult.Success(
                    rttMs = rttMs,
                    validatedPayloadBytes = payload.size,
                )
            }
        } catch (_: SocketTimeoutException) {
            return NetworkBoundProbeResult.Failure("udp_timeout")
        } catch (failure: Throwable) {
            return NetworkBoundProbeResult.Failure(failure.asProbeError())
        } finally {
            socket?.close()
        }
    }

    private companion object {
        val SECURE_RANDOM = SecureRandom()
    }
}

/** Production probe with Android's per-Network resolver and socket binding. */
class AndroidUdpNetworkBoundEchoProbe : NetworkBoundProbe<Network> by
    UdpNetworkBoundEchoProbe(AndroidDatagramNetworkBinding)

internal fun Throwable.asProbeError(): String {
    val type = javaClass.simpleName.ifBlank { "probe_error" }
    val detail = message?.trim()?.takeIf { it.isNotEmpty() }?.take(160)
    return if (detail == null) type else "$type: $detail"
}
