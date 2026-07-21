package dev.jsketi.adaptiverouting.domain.bonding

/** Timing and streak thresholds for the fast path. */
data class FastHealthConfig(
    val healthEpochMs: Long = 200L,
    val protectAfterMisses: Int = 2,
    val deadAfterMisses: Int = 3,
    val recoveryDeliveries: Int = 3,
    val postFailoverProtectionMs: Long = 2_000L,
) {
    init {
        require(healthEpochMs > 0L) { "healthEpochMs must be positive" }
        require(protectAfterMisses > 0) { "protectAfterMisses must be positive" }
        require(deadAfterMisses > protectAfterMisses) {
            "deadAfterMisses must be greater than protectAfterMisses"
        }
        require(recoveryDeliveries > 0) { "recoveryDeliveries must be positive" }
        require(postFailoverProtectionMs >= 0L) {
            "postFailoverProtectionMs must be non-negative"
        }
    }

    fun epochAt(elapsedMs: Long): Long {
        require(elapsedMs >= 0L) { "elapsedMs must be non-negative" }
        return elapsedMs / healthEpochMs
    }
}

/**
 * Pure Kotlin fast-health core. Its owner must serialize calls to [accept].
 *
 * The machine deliberately never treats a QUIC ACK as proof that an inner packet reached the
 * relay/TUN. A health epoch succeeds only when both application-level uplink and downlink delivery
 * are confirmed. BALANCED and CRITICAL therefore reach PROTECT after two missed 200 ms epochs and
 * mark a leg DEAD after the third missed epoch.
 */
class FastLegHealthStateMachine(
    initialPolicy: BondingPolicy,
    val config: FastHealthConfig = FastHealthConfig(),
) {
    private data class MutableLeg(
        val leg: BondLeg,
        var generation: Long? = null,
        var state: BondLegState = BondLegState.ABSENT,
        var consecutiveMisses: Int = 0,
        var consecutiveDeliveries: Int = 0,
        var lastHealthEpoch: Long? = null,
        var lastTransportSignal: QuicTransportSignal? = null,
        var lastUplinkDelivery: ApplicationDelivery? = null,
        var lastDownlinkDelivery: ApplicationDelivery? = null,
    )

    private val legs = linkedMapOf(
        BondLeg.WIFI to MutableLeg(BondLeg.WIFI),
        BondLeg.CELLULAR to MutableLeg(BondLeg.CELLULAR),
    )

    private var policy = initialPolicy
    private var primaryLeg: BondLeg? = null
    private var lastHealthEpoch: Long? = null
    private var lastHealthAtMs: Long? = null
    private var postFailoverPrimary: BondLeg? = null
    private var postFailoverUntilMs: Long = 0L
    private var postFailoverDeliveries: Int = 0
    private var scheduler = SchedulerSnapshot(
        state = if (initialPolicy.intent == SchedulerIntent.DIRECT_FALLBACK) {
            SchedulerState.DIRECT_FALLBACK
        } else {
            SchedulerState.NO_PATH
        },
        primaryLeg = null,
        transmitLegs = emptySet(),
        policyEpoch = initialPolicy.policyEpoch,
    )

    fun snapshot(): BondingSnapshot = BondingSnapshot(
        policy = policy,
        scheduler = scheduler,
        legs = legs.mapValuesTo(linkedMapOf()) { (_, leg) -> leg.snapshot() },
        lastHealthEpoch = lastHealthEpoch,
    )

    fun accept(command: BondingCommand): BondingTransition {
        val events = mutableListOf<BondingEvent>()
        var failureReasons = emptyMap<BondLeg, FailoverReason>()
        var recompute = false
        var forcePreferred = false

        when (command) {
            is BondingCommand.LegDiscovered -> {
                recompute = discover(command, events)
            }

            is BondingCommand.LegPathReady -> {
                recompute = pathReady(command, events)
            }

            is BondingCommand.BeginDrain -> {
                recompute = beginDrain(command, events)
                if (recompute) {
                    failureReasons = mapOf(command.leg to FailoverReason.CONTROLLED_DRAIN)
                }
            }

            is BondingCommand.LegRemoved -> {
                recompute = remove(command, events)
                if (recompute) {
                    failureReasons = mapOf(command.leg to FailoverReason.LEG_REMOVED)
                }
            }

            is BondingCommand.LegFailed -> {
                recompute = fail(command, events)
                if (recompute) {
                    failureReasons = mapOf(command.leg to command.cause.toFailoverReason())
                }
            }

            is BondingCommand.UpdatePolicy -> {
                if (updatePolicy(command, events)) {
                    recompute = true
                    forcePreferred = command.policy.intent != SchedulerIntent.DIRECT_FALLBACK
                }
            }

            is BondingCommand.HealthTick -> {
                val result = healthTick(command, events)
                recompute = result.accepted
                failureReasons = result.failureReasons
            }
        }

        if (recompute) {
            recomputeScheduler(
                atMs = command.atMs,
                events = events,
                failureReasons = failureReasons,
                forcePreferred = forcePreferred,
            )
        }

        return BondingTransition(snapshot(), events.toList())
    }

    private fun discover(
        command: BondingCommand.LegDiscovered,
        events: MutableList<BondingEvent>,
    ): Boolean {
        if (!acceptSession(command.sessionEpoch, "LegDiscovered", command.atMs, events)) return false
        if (command.generation < 0L) {
            ignored(
                events, "LegDiscovered", IgnoredInputReason.PATH_GENERATION,
                "generation must be non-negative", command.atMs,
            )
            return false
        }
        val leg = legs.getValue(command.leg)
        val previousGeneration = leg.generation
        if (previousGeneration != null && command.generation <= previousGeneration) {
            ignored(
                events, "LegDiscovered", IgnoredInputReason.PATH_GENERATION,
                "current=$previousGeneration incoming=${command.generation}", command.atMs,
            )
            return false
        }

        val from = leg.state
        val reason = if (from == BondLegState.ABSENT) {
            LegTransitionReason.DISCOVERED
        } else {
            LegTransitionReason.REPLACED
        }
        leg.generation = command.generation
        leg.state = BondLegState.CONNECTING
        leg.resetHealth()
        events += BondingEvent.LegStateChanged(
            leg = command.leg,
            generation = command.generation,
            from = from,
            to = BondLegState.CONNECTING,
            reason = reason,
            atMs = command.atMs,
        )
        return true
    }

    private fun pathReady(
        command: BondingCommand.LegPathReady,
        events: MutableList<BondingEvent>,
    ): Boolean {
        if (!acceptSession(command.sessionEpoch, "LegPathReady", command.atMs, events)) return false
        val leg = matchingLeg(command.leg, command.generation, "LegPathReady", command.atMs, events)
            ?: return false
        if (leg.state != BondLegState.CONNECTING) {
            ignored(
                events, "LegPathReady", IgnoredInputReason.INVALID_TRANSITION,
                "state=${leg.state}", command.atMs,
            )
            return false
        }
        transitionLeg(
            leg = leg,
            to = BondLegState.READY,
            reason = LegTransitionReason.PATH_VALIDATED,
            atMs = command.atMs,
            events = events,
        )
        leg.resetHealth()
        return true
    }

    private fun beginDrain(
        command: BondingCommand.BeginDrain,
        events: MutableList<BondingEvent>,
    ): Boolean {
        if (!acceptSession(command.sessionEpoch, "BeginDrain", command.atMs, events)) return false
        val leg = matchingLeg(command.leg, command.generation, "BeginDrain", command.atMs, events)
            ?: return false
        if (leg.state != BondLegState.READY && leg.state != BondLegState.SUSPECT) {
            ignored(
                events, "BeginDrain", IgnoredInputReason.INVALID_TRANSITION,
                "state=${leg.state}", command.atMs,
            )
            return false
        }
        transitionLeg(
            leg = leg,
            to = BondLegState.DRAINING,
            reason = LegTransitionReason.DRAIN_REQUESTED,
            atMs = command.atMs,
            events = events,
        )
        leg.resetHealth()
        return true
    }

    private fun remove(
        command: BondingCommand.LegRemoved,
        events: MutableList<BondingEvent>,
    ): Boolean {
        if (!acceptSession(command.sessionEpoch, "LegRemoved", command.atMs, events)) return false
        val leg = matchingLeg(command.leg, command.generation, "LegRemoved", command.atMs, events)
            ?: return false
        if (leg.state == BondLegState.ABSENT) {
            ignored(
                events, "LegRemoved", IgnoredInputReason.INVALID_TRANSITION,
                "leg is already ABSENT", command.atMs,
            )
            return false
        }
        transitionLeg(
            leg = leg,
            to = BondLegState.ABSENT,
            reason = LegTransitionReason.REMOVED,
            atMs = command.atMs,
            events = events,
        )
        // Keep the last generation as a tombstone so late lifecycle events cannot resurrect it.
        leg.resetHealth()
        return true
    }

    private fun fail(
        command: BondingCommand.LegFailed,
        events: MutableList<BondingEvent>,
    ): Boolean {
        if (!acceptSession(command.sessionEpoch, "LegFailed", command.atMs, events)) return false
        val leg = matchingLeg(command.leg, command.generation, "LegFailed", command.atMs, events)
            ?: return false
        if (leg.state == BondLegState.ABSENT || leg.state == BondLegState.DRAINING) {
            ignored(
                events, "LegFailed", IgnoredInputReason.INVALID_TRANSITION,
                "state=${leg.state}", command.atMs,
            )
            return false
        }
        transitionLeg(
            leg = leg,
            to = BondLegState.DEAD,
            reason = command.cause.toTransitionReason(),
            atMs = command.atMs,
            events = events,
        )
        leg.consecutiveMisses = config.deadAfterMisses
        leg.consecutiveDeliveries = 0
        return true
    }

    private fun updatePolicy(
        command: BondingCommand.UpdatePolicy,
        events: MutableList<BondingEvent>,
    ): Boolean {
        val incoming = command.policy
        if (incoming.sessionEpoch != policy.sessionEpoch) {
            ignored(
                events, "UpdatePolicy", IgnoredInputReason.SESSION_EPOCH,
                "current=${policy.sessionEpoch} incoming=${incoming.sessionEpoch}", command.atMs,
            )
            return false
        }
        if (incoming.policyEpoch <= policy.policyEpoch) {
            ignored(
                events, "UpdatePolicy", IgnoredInputReason.POLICY_EPOCH,
                "current=${policy.policyEpoch} incoming=${incoming.policyEpoch}", command.atMs,
            )
            return false
        }
        val previous = policy
        policy = incoming
        events += BondingEvent.PolicyApplied(previous, incoming, command.atMs)
        return true
    }

    private data class HealthResult(
        val accepted: Boolean,
        val failureReasons: Map<BondLeg, FailoverReason> = emptyMap(),
    )

    private fun healthTick(
        command: BondingCommand.HealthTick,
        events: MutableList<BondingEvent>,
    ): HealthResult {
        val epoch = command.epoch
        if (epoch.sessionEpoch != policy.sessionEpoch) {
            ignored(
                events, "HealthTick", IgnoredInputReason.SESSION_EPOCH,
                "current=${policy.sessionEpoch} incoming=${epoch.sessionEpoch}", command.atMs,
            )
            return HealthResult(false)
        }
        if (epoch.policyEpoch != policy.policyEpoch) {
            ignored(
                events, "HealthTick", IgnoredInputReason.POLICY_EPOCH,
                "current=${policy.policyEpoch} incoming=${epoch.policyEpoch}", command.atMs,
            )
            return HealthResult(false)
        }
        val previousEpoch = lastHealthEpoch
        if (previousEpoch != null && epoch.healthEpoch <= previousEpoch) {
            ignored(
                events, "HealthTick", IgnoredInputReason.HEALTH_EPOCH,
                "last=$previousEpoch incoming=${epoch.healthEpoch}", command.atMs,
            )
            return HealthResult(false)
        }
        val previousAt = lastHealthAtMs
        val epochDelta = previousEpoch?.let { epoch.healthEpoch - it } ?: 1L
        var actualElapsedMs: Long? = null
        if (previousAt != null) {
            val requiredElapsedMs = if (epochDelta > Long.MAX_VALUE / config.healthEpochMs) {
                Long.MAX_VALUE
            } else {
                epochDelta * config.healthEpochMs
            }
            val elapsedMs = if (command.atMs >= previousAt) command.atMs - previousAt else -1L
            actualElapsedMs = elapsedMs
            if (elapsedMs < requiredElapsedMs) {
                ignored(
                    events, "HealthTick", IgnoredInputReason.HEALTH_EPOCH,
                    "epochDelta=$epochDelta requiredMs=$requiredElapsedMs actualMs=$elapsedMs",
                    command.atMs,
                )
                return HealthResult(false)
            }
        }

        lastHealthEpoch = epoch.healthEpoch
        lastHealthAtMs = command.atMs

        val legReports = validLegReports(command, events)
        val downlinkReports = validDownlinkReports(command, events)
        val failureReasons = mutableMapOf<BondLeg, FailoverReason>()
        val primaryAtStart = primaryLeg
        // A delayed owner tick represents real unobserved 200 ms epochs. Apply the bounded gap as
        // misses before evaluating the current report so a 1→10 jump cannot postpone failover.
        val elapsedEpochDelta = actualElapsedMs
            ?.takeIf { it >= 0L }
            ?.div(config.healthEpochMs)
            ?: epochDelta
        val effectiveEpochDelta = maxOf(epochDelta, elapsedEpochDelta)
        val skippedEpochs = (effectiveEpochDelta - 1L)
            .coerceAtMost(config.deadAfterMisses.toLong())
            .toInt()

        for ((legId, leg) in legs) {
            val legReport = legReports[legId]
            val downlinkReport = downlinkReports[legId]

            legReport?.let {
                leg.lastTransportSignal = it.transport
                leg.lastUplinkDelivery = it.uplinkDelivery
            }
            downlinkReport?.let { leg.lastDownlinkDelivery = it.downlinkDelivery }
            if (legReport != null || downlinkReport != null) {
                leg.lastHealthEpoch = epoch.healthEpoch
            }

            val transportFailure = when (legReport?.transport) {
                QuicTransportSignal.SOCKET_ERROR -> FailoverReason.SOCKET_ERROR
                QuicTransportSignal.NETWORK_LOST -> FailoverReason.NETWORK_LOST
                else -> null
            }
            if (transportFailure != null && leg.state != BondLegState.ABSENT &&
                leg.state != BondLegState.DRAINING
            ) {
                transitionLeg(
                    leg = leg,
                    to = BondLegState.DEAD,
                    reason = transportFailure.toTransitionReason(),
                    atMs = command.atMs,
                    events = events,
                )
                leg.consecutiveMisses = config.deadAfterMisses
                leg.consecutiveDeliveries = 0
                failureReasons[legId] = transportFailure
                continue
            }

            if (leg.state == BondLegState.ABSENT || leg.state == BondLegState.CONNECTING ||
                leg.state == BondLegState.DRAINING
            ) {
                continue
            }

            if (skippedEpochs > 0 && shouldMonitor(legId, hasAnyCurrentReport = false)) {
                repeat(skippedEpochs) {
                    val becameDead = onDeliveryMissed(leg, command.atMs, events)
                    if (becameDead) failureReasons[legId] = FailoverReason.THREE_DELIVERY_MISSES
                }
            }

            val hasAnyCurrentReport = legReport != null || downlinkReport != null
            if (!shouldMonitor(legId, hasAnyCurrentReport)) continue

            val applicationDelivered =
                legReport?.uplinkDelivery == ApplicationDelivery.DELIVERED &&
                    downlinkReport?.downlinkDelivery == ApplicationDelivery.DELIVERED

            if (applicationDelivered) {
                onDeliveryConfirmed(leg, command.atMs, events)
            } else {
                val becameDead = onDeliveryMissed(leg, command.atMs, events)
                if (becameDead) failureReasons[legId] = FailoverReason.THREE_DELIVERY_MISSES
            }

            if (postFailoverPrimary == legId && primaryAtStart == legId) {
                if (applicationDelivered) {
                    postFailoverDeliveries += 1
                } else {
                    postFailoverDeliveries = 0
                }
            }
        }

        return HealthResult(true, failureReasons)
    }

    private fun validLegReports(
        command: BondingCommand.HealthTick,
        events: MutableList<BondingEvent>,
    ): Map<BondLeg, LegHealthReport> {
        val accepted = mutableMapOf<BondLeg, LegHealthReport>()
        for (report in command.legReports) {
            val leg = legs.getValue(report.leg)
            when {
                report.healthEpoch != command.epoch.healthEpoch -> {
                    ignored(
                        events, "LegHealthReport", IgnoredInputReason.HEALTH_EPOCH,
                        "tick=${command.epoch.healthEpoch} report=${report.healthEpoch}", command.atMs,
                    )
                }

                report.generation != leg.generation -> {
                    ignored(
                        events, "LegHealthReport", IgnoredInputReason.PATH_GENERATION,
                        "current=${leg.generation} incoming=${report.generation}", command.atMs,
                    )
                }

                accepted.containsKey(report.leg) -> ignored(
                    events, "LegHealthReport", IgnoredInputReason.DUPLICATE_REPORT,
                    "leg=${report.leg} epoch=${report.healthEpoch}", command.atMs,
                )

                else -> accepted[report.leg] = report
            }
        }
        return accepted
    }

    private fun validDownlinkReports(
        command: BondingCommand.HealthTick,
        events: MutableList<BondingEvent>,
    ): Map<BondLeg, DownlinkDeliveryReport> {
        val accepted = mutableMapOf<BondLeg, DownlinkDeliveryReport>()
        for (report in command.downlinkReports) {
            val leg = legs.getValue(report.leg)
            when {
                report.healthEpoch != command.epoch.healthEpoch -> {
                    ignored(
                        events, "DownlinkDeliveryReport", IgnoredInputReason.HEALTH_EPOCH,
                        "tick=${command.epoch.healthEpoch} report=${report.healthEpoch}", command.atMs,
                    )
                }

                report.generation != leg.generation -> {
                    ignored(
                        events, "DownlinkDeliveryReport", IgnoredInputReason.PATH_GENERATION,
                        "current=${leg.generation} incoming=${report.generation}", command.atMs,
                    )
                }

                accepted.containsKey(report.leg) -> ignored(
                    events, "DownlinkDeliveryReport", IgnoredInputReason.DUPLICATE_REPORT,
                    "leg=${report.leg} epoch=${report.healthEpoch}", command.atMs,
                )

                else -> accepted[report.leg] = report
            }
        }
        return accepted
    }

    private fun onDeliveryConfirmed(
        leg: MutableLeg,
        atMs: Long,
        events: MutableList<BondingEvent>,
    ) {
        leg.consecutiveMisses = 0
        leg.consecutiveDeliveries += 1
        if ((leg.state == BondLegState.SUSPECT || leg.state == BondLegState.DEAD) &&
            leg.consecutiveDeliveries >= config.recoveryDeliveries
        ) {
            transitionLeg(
                leg = leg,
                to = BondLegState.READY,
                reason = LegTransitionReason.RECOVERY_CONFIRMED,
                atMs = atMs,
                events = events,
            )
            events += BondingEvent.RecoveryConfirmed(
                leg = leg.leg,
                generation = checkNotNull(leg.generation),
                deliveries = leg.consecutiveDeliveries,
                atMs = atMs,
            )
        }
    }

    private fun onDeliveryMissed(
        leg: MutableLeg,
        atMs: Long,
        events: MutableList<BondingEvent>,
    ): Boolean {
        leg.consecutiveDeliveries = 0
        leg.consecutiveMisses += 1

        if (leg.state == BondLegState.READY &&
            leg.consecutiveMisses >= config.protectAfterMisses
        ) {
            transitionLeg(
                leg = leg,
                to = BondLegState.SUSPECT,
                reason = LegTransitionReason.TWO_DELIVERY_MISSES,
                atMs = atMs,
                events = events,
            )
        }

        if (leg.state == BondLegState.SUSPECT &&
            leg.consecutiveMisses >= config.deadAfterMisses
        ) {
            transitionLeg(
                leg = leg,
                to = BondLegState.DEAD,
                reason = LegTransitionReason.THREE_DELIVERY_MISSES,
                atMs = atMs,
                events = events,
            )
            return true
        }
        return false
    }

    private fun shouldMonitor(leg: BondLeg, hasAnyCurrentReport: Boolean): Boolean {
        if (policy.profile != BondingProfile.ECONOMY) return true
        // ECONOMY may probe standby slower than 200 ms; an explicit report still participates.
        return leg == primaryLeg || hasAnyCurrentReport
    }

    private fun recomputeScheduler(
        atMs: Long,
        events: MutableList<BondingEvent>,
        failureReasons: Map<BondLeg, FailoverReason>,
        forcePreferred: Boolean,
    ) {
        val oldScheduler = scheduler

        if (policy.intent == SchedulerIntent.DIRECT_FALLBACK) {
            scheduler = SchedulerSnapshot(
                state = SchedulerState.DIRECT_FALLBACK,
                primaryLeg = null,
                transmitLegs = emptySet(),
                policyEpoch = policy.policyEpoch,
            )
            emitSchedulerEvents(oldScheduler, scheduler, atMs, events)
            return
        }

        val oldPrimary = primaryLeg
        if (forcePreferred && isUsable(policy.preferredLeg)) {
            primaryLeg = policy.preferredLeg
            clearPostFailoverHold()
        } else if (primaryLeg == null || !isUsable(checkNotNull(primaryLeg))) {
            primaryLeg = selectPrimary()
        }

        val selectedPrimary = primaryLeg
        if (oldPrimary != null && selectedPrimary != null && oldPrimary != selectedPrimary &&
            failureReasons.containsKey(oldPrimary)
        ) {
            val reason = checkNotNull(failureReasons[oldPrimary])
            events += BondingEvent.FastFailover(
                from = oldPrimary,
                to = selectedPrimary,
                reason = reason,
                atMs = atMs,
            )
            postFailoverPrimary = selectedPrimary
            postFailoverUntilMs = atMs + config.postFailoverProtectionMs
            postFailoverDeliveries = 0
        } else if (selectedPrimary == null) {
            clearPostFailoverHold()
        }

        if (postFailoverPrimary == selectedPrimary &&
            atMs >= postFailoverUntilMs &&
            postFailoverDeliveries >= config.recoveryDeliveries
        ) {
            clearPostFailoverHold()
        }

        val usable = BondLeg.values().filterTo(linkedSetOf()) { isUsable(it) }
        val selectedState = when {
            selectedPrimary == null -> SchedulerState.NO_PATH
            shouldProtect(selectedPrimary, usable.size, atMs) -> SchedulerState.PROTECT
            policy.intent == SchedulerIntent.BOND && usable.size >= 2 -> SchedulerState.BOND
            selectedPrimary == BondLeg.WIFI -> SchedulerState.PRIMARY_WIFI
            else -> SchedulerState.PRIMARY_CELL
        }
        val transmitLegs = when (selectedState) {
            SchedulerState.PROTECT, SchedulerState.BOND -> usable
            SchedulerState.PRIMARY_WIFI, SchedulerState.PRIMARY_CELL -> {
                setOf(checkNotNull(selectedPrimary))
            }
            SchedulerState.NO_PATH, SchedulerState.DIRECT_FALLBACK -> emptySet()
        }
        scheduler = SchedulerSnapshot(
            state = selectedState,
            primaryLeg = selectedPrimary,
            transmitLegs = transmitLegs,
            policyEpoch = policy.policyEpoch,
        )
        emitSchedulerEvents(oldScheduler, scheduler, atMs, events)
    }

    private fun shouldProtect(primary: BondLeg, usableCount: Int, atMs: Long): Boolean {
        val primarySuspect = legs.getValue(primary).state == BondLegState.SUSPECT
        val explicitProtect = policy.intent == SchedulerIntent.PROTECT
        val critical = policy.profile == BondingProfile.CRITICAL
        val postFailoverHold = postFailoverPrimary == primary &&
            (atMs < postFailoverUntilMs || postFailoverDeliveries < config.recoveryDeliveries)
        return postFailoverHold || usableCount >= 2 && (primarySuspect || explicitProtect || critical)
    }

    private fun emitSchedulerEvents(
        from: SchedulerSnapshot,
        to: SchedulerSnapshot,
        atMs: Long,
        events: MutableList<BondingEvent>,
    ) {
        if (from == to) return
        if (from.state != SchedulerState.PROTECT && to.state == SchedulerState.PROTECT) {
            val primary = checkNotNull(to.primaryLeg)
            val reason = when {
                legs.getValue(primary).state == BondLegState.SUSPECT -> {
                    ProtectionReason.TWO_DELIVERY_MISSES
                }
                policy.intent == SchedulerIntent.PROTECT -> ProtectionReason.SLOW_POLICY
                policy.profile == BondingProfile.CRITICAL -> ProtectionReason.CRITICAL_PROFILE
                else -> ProtectionReason.POST_FAILOVER_HOLD
            }
            events += BondingEvent.ProtectionActivated(
                primary = primary,
                secondary = to.transmitLegs.firstOrNull { it != primary },
                reason = reason,
                atMs = atMs,
            )
        }
        events += BondingEvent.SchedulerChanged(from, to, atMs)
    }

    private fun selectPrimary(): BondLeg? {
        val preferred = policy.preferredLeg
        val other = preferred.other()
        return when {
            legs.getValue(preferred).state == BondLegState.READY -> preferred
            legs.getValue(other).state == BondLegState.READY -> other
            isUsable(preferred) -> preferred
            isUsable(other) -> other
            else -> null
        }
    }

    private fun isUsable(leg: BondLeg): Boolean {
        val state = legs.getValue(leg).state
        return state == BondLegState.READY || state == BondLegState.SUSPECT
    }

    private fun clearPostFailoverHold() {
        postFailoverPrimary = null
        postFailoverUntilMs = 0L
        postFailoverDeliveries = 0
    }

    private fun acceptSession(
        sessionEpoch: Long,
        inputType: String,
        atMs: Long,
        events: MutableList<BondingEvent>,
    ): Boolean {
        if (sessionEpoch == policy.sessionEpoch) return true
        ignored(
            events, inputType, IgnoredInputReason.SESSION_EPOCH,
            "current=${policy.sessionEpoch} incoming=$sessionEpoch", atMs,
        )
        return false
    }

    private fun matchingLeg(
        legId: BondLeg,
        generation: Long,
        inputType: String,
        atMs: Long,
        events: MutableList<BondingEvent>,
    ): MutableLeg? {
        val leg = legs.getValue(legId)
        if (leg.generation == generation) return leg
        ignored(
            events, inputType, IgnoredInputReason.PATH_GENERATION,
            "current=${leg.generation} incoming=$generation", atMs,
        )
        return null
    }

    private fun transitionLeg(
        leg: MutableLeg,
        to: BondLegState,
        reason: LegTransitionReason,
        atMs: Long,
        events: MutableList<BondingEvent>,
    ) {
        if (leg.state == to) return
        val from = leg.state
        leg.state = to
        events += BondingEvent.LegStateChanged(
            leg = leg.leg,
            generation = leg.generation,
            from = from,
            to = to,
            reason = reason,
            atMs = atMs,
        )
    }

    private fun ignored(
        events: MutableList<BondingEvent>,
        inputType: String,
        reason: IgnoredInputReason,
        detail: String,
        atMs: Long,
    ) {
        events += BondingEvent.InputIgnored(inputType, reason, detail, atMs)
    }

    private fun MutableLeg.resetHealth() {
        consecutiveMisses = 0
        consecutiveDeliveries = 0
        lastHealthEpoch = null
        lastTransportSignal = null
        lastUplinkDelivery = null
        lastDownlinkDelivery = null
    }

    private fun MutableLeg.snapshot() = BondLegSnapshot(
        leg = leg,
        generation = generation,
        state = state,
        consecutiveMisses = consecutiveMisses,
        consecutiveDeliveries = consecutiveDeliveries,
        lastHealthEpoch = lastHealthEpoch,
        lastTransportSignal = lastTransportSignal,
        lastUplinkDelivery = lastUplinkDelivery,
        lastDownlinkDelivery = lastDownlinkDelivery,
    )

    private fun BondLeg.other(): BondLeg = when (this) {
        BondLeg.WIFI -> BondLeg.CELLULAR
        BondLeg.CELLULAR -> BondLeg.WIFI
    }

    private fun ImmediateFailureCause.toTransitionReason(): LegTransitionReason = when (this) {
        ImmediateFailureCause.SOCKET_ERROR -> LegTransitionReason.SOCKET_ERROR
        ImmediateFailureCause.NETWORK_LOST -> LegTransitionReason.NETWORK_LOST
    }

    private fun ImmediateFailureCause.toFailoverReason(): FailoverReason = when (this) {
        ImmediateFailureCause.SOCKET_ERROR -> FailoverReason.SOCKET_ERROR
        ImmediateFailureCause.NETWORK_LOST -> FailoverReason.NETWORK_LOST
    }

    private fun FailoverReason.toTransitionReason(): LegTransitionReason = when (this) {
        FailoverReason.THREE_DELIVERY_MISSES -> LegTransitionReason.THREE_DELIVERY_MISSES
        FailoverReason.SOCKET_ERROR -> LegTransitionReason.SOCKET_ERROR
        FailoverReason.NETWORK_LOST -> LegTransitionReason.NETWORK_LOST
        FailoverReason.CONTROLLED_DRAIN -> LegTransitionReason.DRAIN_REQUESTED
        FailoverReason.LEG_REMOVED -> LegTransitionReason.REMOVED
    }
}
