package dev.jsketi.adaptiverouting.domain.bonding

/** A logical uplink. A new Android Network for the same uplink uses a new generation. */
enum class BondLeg {
    WIFI,
    CELLULAR,
}

/** Lifecycle of one logical uplink generation. */
enum class BondLegState {
    ABSENT,
    CONNECTING,
    READY,
    SUSPECT,
    DEAD,
    DRAINING,
}

/** Data/cost trade-off selected by the user or the slow policy loop. */
enum class BondingProfile {
    ECONOMY,
    BALANCED,
    CRITICAL,
}

/** Packet scheduler modes shared by the phone and relay. */
enum class SchedulerState {
    PRIMARY_WIFI,
    PROTECT,
    PRIMARY_CELL,
    BOND,
    NO_PATH,
    DIRECT_FALLBACK,
}

/** Explicit slow-loop request. AUTO still applies the selected profile. */
enum class SchedulerIntent {
    AUTO,
    PROTECT,
    BOND,
    DIRECT_FALLBACK,
}

/**
 * Slow-loop policy consumed by the fast health state machine.
 *
 * A health input is accepted only when both its session and policy epoch match this value. This
 * prevents a delayed relay/control message from reverting a newer scheduling decision.
 */
data class BondingPolicy(
    val sessionEpoch: Long,
    val policyEpoch: Long,
    val profile: BondingProfile = BondingProfile.BALANCED,
    val preferredLeg: BondLeg = BondLeg.WIFI,
    val intent: SchedulerIntent = SchedulerIntent.AUTO,
    val directFallbackAllowed: Boolean = true,
) {
    init {
        require(sessionEpoch >= 0L) { "sessionEpoch must be non-negative" }
        require(policyEpoch >= 0L) { "policyEpoch must be non-negative" }
        require(intent != SchedulerIntent.DIRECT_FALLBACK || directFallbackAllowed) {
            "DIRECT_FALLBACK intent requires directFallbackAllowed"
        }
    }
}

/** QUIC reachability is deliberately separate from inner-packet delivery. */
enum class QuicTransportSignal {
    ACKED,
    NOT_ACKED,
    SOCKET_ERROR,
    NETWORK_LOST,
}

/** Application delivery of an inner packet, not a QUIC packet acknowledgement. */
enum class ApplicationDelivery {
    DELIVERED,
    MISSED,
    NOT_REPORTED,
}

/** Local/relay observation for traffic travelling from the phone towards the relay. */
data class LegHealthReport(
    val leg: BondLeg,
    val generation: Long,
    val healthEpoch: Long,
    val transport: QuicTransportSignal,
    val uplinkDelivery: ApplicationDelivery,
) {
    init {
        require(generation >= 0L) { "generation must be non-negative" }
        require(healthEpoch >= 0L) { "healthEpoch must be non-negative" }
    }
}

/** Relay-to-phone application delivery report for the same health epoch. */
data class DownlinkDeliveryReport(
    val leg: BondLeg,
    val generation: Long,
    val healthEpoch: Long,
    val downlinkDelivery: ApplicationDelivery,
) {
    init {
        require(generation >= 0L) { "generation must be non-negative" }
        require(healthEpoch >= 0L) { "healthEpoch must be non-negative" }
    }
}

/** Identity carried by every 200 ms fast-health tick. */
data class HealthEpochId(
    val sessionEpoch: Long,
    val policyEpoch: Long,
    val healthEpoch: Long,
) {
    init {
        require(sessionEpoch >= 0L) { "sessionEpoch must be non-negative" }
        require(policyEpoch >= 0L) { "policyEpoch must be non-negative" }
        require(healthEpoch >= 0L) { "healthEpoch must be non-negative" }
    }
}

/** Commands are serialized by the owner of [FastLegHealthStateMachine]. */
sealed interface BondingCommand {
    val atMs: Long

    data class LegDiscovered(
        val sessionEpoch: Long,
        val leg: BondLeg,
        val generation: Long,
        override val atMs: Long,
    ) : BondingCommand

    /** Handshake, path probe and initial bidirectional delivery have all succeeded. */
    data class LegPathReady(
        val sessionEpoch: Long,
        val leg: BondLeg,
        val generation: Long,
        override val atMs: Long,
    ) : BondingCommand

    data class BeginDrain(
        val sessionEpoch: Long,
        val leg: BondLeg,
        val generation: Long,
        override val atMs: Long,
    ) : BondingCommand

    data class LegRemoved(
        val sessionEpoch: Long,
        val leg: BondLeg,
        val generation: Long,
        override val atMs: Long,
    ) : BondingCommand

    data class LegFailed(
        val sessionEpoch: Long,
        val leg: BondLeg,
        val generation: Long,
        val cause: ImmediateFailureCause,
        override val atMs: Long,
    ) : BondingCommand

    data class UpdatePolicy(
        val policy: BondingPolicy,
        override val atMs: Long,
    ) : BondingCommand

    /**
     * Exactly one command should be submitted per health epoch. Missing reports for a monitored
     * READY/SUSPECT leg count as an application-delivery miss.
     */
    data class HealthTick(
        val epoch: HealthEpochId,
        override val atMs: Long,
        val legReports: List<LegHealthReport>,
        val downlinkReports: List<DownlinkDeliveryReport>,
    ) : BondingCommand
}

enum class ImmediateFailureCause {
    SOCKET_ERROR,
    NETWORK_LOST,
}

enum class LegTransitionReason {
    DISCOVERED,
    REPLACED,
    PATH_VALIDATED,
    TWO_DELIVERY_MISSES,
    THREE_DELIVERY_MISSES,
    SOCKET_ERROR,
    NETWORK_LOST,
    RECOVERY_CONFIRMED,
    DRAIN_REQUESTED,
    REMOVED,
}

enum class ProtectionReason {
    TWO_DELIVERY_MISSES,
    SLOW_POLICY,
    CRITICAL_PROFILE,
    POST_FAILOVER_HOLD,
}

enum class FailoverReason {
    THREE_DELIVERY_MISSES,
    SOCKET_ERROR,
    NETWORK_LOST,
    CONTROLLED_DRAIN,
    LEG_REMOVED,
}

enum class IgnoredInputReason {
    SESSION_EPOCH,
    POLICY_EPOCH,
    HEALTH_EPOCH,
    PATH_GENERATION,
    DUPLICATE_REPORT,
    INVALID_TRANSITION,
}

/** Immutable state exposed to Android orchestration and diagnostics. */
data class BondLegSnapshot(
    val leg: BondLeg,
    val generation: Long?,
    val state: BondLegState,
    val consecutiveMisses: Int,
    val consecutiveDeliveries: Int,
    val lastHealthEpoch: Long?,
    val lastTransportSignal: QuicTransportSignal?,
    val lastUplinkDelivery: ApplicationDelivery?,
    val lastDownlinkDelivery: ApplicationDelivery?,
)

data class SchedulerSnapshot(
    val state: SchedulerState,
    val primaryLeg: BondLeg?,
    /** Legs that may receive a new packet in the current scheduler state. */
    val transmitLegs: Set<BondLeg>,
    val policyEpoch: Long,
)

data class BondingSnapshot(
    val policy: BondingPolicy,
    val scheduler: SchedulerSnapshot,
    val legs: Map<BondLeg, BondLegSnapshot>,
    val lastHealthEpoch: Long?,
)

/** Events are suitable for the existing diagnostic event pipeline. */
sealed interface BondingEvent {
    val atMs: Long

    data class LegStateChanged(
        val leg: BondLeg,
        val generation: Long?,
        val from: BondLegState,
        val to: BondLegState,
        val reason: LegTransitionReason,
        override val atMs: Long,
    ) : BondingEvent

    data class SchedulerChanged(
        val from: SchedulerSnapshot,
        val to: SchedulerSnapshot,
        override val atMs: Long,
    ) : BondingEvent

    data class ProtectionActivated(
        val primary: BondLeg,
        val secondary: BondLeg?,
        val reason: ProtectionReason,
        override val atMs: Long,
    ) : BondingEvent

    data class FastFailover(
        val from: BondLeg,
        val to: BondLeg,
        val reason: FailoverReason,
        override val atMs: Long,
    ) : BondingEvent

    data class RecoveryConfirmed(
        val leg: BondLeg,
        val generation: Long,
        val deliveries: Int,
        override val atMs: Long,
    ) : BondingEvent

    data class PolicyApplied(
        val from: BondingPolicy,
        val to: BondingPolicy,
        override val atMs: Long,
    ) : BondingEvent

    data class InputIgnored(
        val inputType: String,
        val reason: IgnoredInputReason,
        val detail: String,
        override val atMs: Long,
    ) : BondingEvent
}

data class BondingTransition(
    val snapshot: BondingSnapshot,
    val events: List<BondingEvent>,
)
