package dev.jsketi.adaptiverouting.data.bonding.transport

/** Physical uplink used by one future bonding transport leg. */
enum class BondTransportLeg {
    WIFI,
    CELLULAR,
}

/**
 * Readiness of a single, explicitly network-bound transport leg.
 *
 * This is deliberately independent from PathProber's signal-quality samples. A READY result only
 * proves that the configured relay endpoint was reachable through the selected Network.
 */
enum class BondLegProbeStatus {
    STOPPED,
    /** No relay endpoint is configured; no external traffic is generated. */
    DISABLED,
    UNAVAILABLE,
    PROBING,
    READY,
    FAILED,
}

data class BondLegProbeState(
    val leg: BondTransportLeg,
    val status: BondLegProbeStatus = BondLegProbeStatus.STOPPED,
    val networkHandle: Long? = null,
    val rttMs: Double? = null,
    /** Exact UDP echo size validated on READY; this is a viability baseline, not a PMTU result. */
    val validatedPayloadBytes: Int? = null,
    val error: String? = null,
    /** Increments whenever the selected Network changes or the controller invalidates a run. */
    val generation: Long = 0L,
    val attempt: Long = 0L,
    val lastAttemptStartedAtMs: Long? = null,
    val lastAttemptCompletedAtMs: Long? = null,
    val nextProbeDelayMs: Long? = null,
)

/**
 * Relay-owned UDP echo endpoint used only for the Phase 0 dual-leg feasibility check.
 *
 * There is intentionally no public Internet default. Requiring a relay health endpoint keeps this
 * low-rate readiness probe separate from PathProber's rotating UDP/DNS targets.
 */
data class UdpEchoEndpoint(
    val host: String,
    val port: Int = 443,
) {
    init {
        require(host.isNotBlank()) { "UDP echo endpoint host must not be blank" }
        require(host == host.trim()) { "UDP echo endpoint host must not have surrounding whitespace" }
        require(host.none(Char::isWhitespace)) { "UDP echo endpoint host must not contain whitespace" }
        require(!host.contains("://") && !host.contains('/') && !host.contains('@')) {
            "UDP echo endpoint host must be a hostname or IP literal"
        }
        require(port in 1..65_535) { "UDP echo endpoint port must be in 1..65535" }
    }
}

data class DualLegProbeConfig(
    /** Must be an operator-controlled exact-echo relay; null is safe and produces DISABLED. */
    val endpoint: UdpEchoEndpoint? = null,
    /** QUIC-sized viability baseline only. It must not be interpreted as discovered path MTU. */
    val payloadBytes: Int = 1_200,
    /** Slow readiness cadence; PathProber remains responsible for 500 ms quality samples. */
    val interactiveIntervalMs: Long = 5_000L,
    /** Cadence retained during screen-off/doze observation runs. */
    val screenOffIntervalMs: Long = 30_000L,
    val timeoutMs: Int = 3_000,
) {
    init {
        require(interactiveIntervalMs > 0L) { "interactiveIntervalMs must be positive" }
        require(screenOffIntervalMs > 0L) { "screenOffIntervalMs must be positive" }
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(payloadBytes in 16..1_400) { "payloadBytes must be in 16..1400" }
    }
}

data class NetworkBoundProbeRequest<N : Any>(
    val leg: BondTransportLeg,
    val network: N,
    val networkHandle: Long,
    val generation: Long,
    val endpoint: UdpEchoEndpoint,
    val payloadBytes: Int,
    val timeoutMs: Int,
)

/** Injectable boundary that keeps controller lifecycle and generation handling JVM-testable. */
fun interface NetworkBoundProbe<N : Any> {
    suspend fun probe(request: NetworkBoundProbeRequest<N>): NetworkBoundProbeResult
}

sealed interface NetworkBoundProbeResult {
    data class Success(
        val rttMs: Double,
        val validatedPayloadBytes: Int,
    ) : NetworkBoundProbeResult {
        init {
            require(rttMs.isFinite() && rttMs >= 0.0) { "rttMs must be finite and non-negative" }
            require(validatedPayloadBytes in 16..1_400) {
                "validatedPayloadBytes must be in 16..1400"
            }
        }
    }

    data class Failure(
        val error: String,
    ) : NetworkBoundProbeResult {
        init {
            require(error.isNotBlank()) { "error must not be blank" }
        }
    }
}
