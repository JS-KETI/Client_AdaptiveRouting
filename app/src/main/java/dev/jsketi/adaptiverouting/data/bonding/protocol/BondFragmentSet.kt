package dev.jsketi.adaptiverouting.data.bonding.protocol

/**
 * Fields that must remain identical for every fragment and duplicate leg copy.
 * ar-bond/1 defines tunnelId as a logical-session short ID (not a QUIC-connection ID), and both
 * copies set the same DUPLICATE/PRIORITY flags; keeping them here rejects cross-session mixing.
 */
data class BondPacketIdentity(
    val version: Int,
    val type: BondDatagramType,
    val flags: Int,
    val tunnelId: Long,
    val packetId: ULong,
    val flowId: ULong,
    val flowSeq: Long,
    val mtuEpoch: Int,
    val innerTotal: Int,
    val fragCount: Int,
) {
    companion object {
        fun from(header: BondDatagramHeader): BondPacketIdentity = BondPacketIdentity(
            version = header.version,
            type = header.type,
            flags = header.flags,
            tunnelId = header.tunnelId,
            packetId = header.packetId,
            flowId = header.flowId,
            flowSeq = header.flowSeq,
            mtuEpoch = header.mtuEpoch,
            innerTotal = header.innerTotal,
            fragCount = header.fragCount,
        )
    }
}

object BondFragmentSet {
    /**
     * Validates one complete packet and returns its reassembled inner payload.
     * Duplicate leg copies must be removed before calling this method.
     */
    fun validateAndAssemble(fragments: Collection<BondDatagram>): ByteArray {
        if (fragments.isEmpty()) {
            BondDatagramCodec.fail(
                BondProtocolError.FRAGMENT_SET_MISMATCH,
                "fragment set is empty",
            )
        }

        fragments.forEach(BondDatagramCodec::validate)
        val first = fragments.first()
        val identity = BondPacketIdentity.from(first.header)
        if (fragments.any { BondPacketIdentity.from(it.header) != identity }) {
            BondDatagramCodec.fail(
                BondProtocolError.FRAGMENT_SET_MISMATCH,
                "fragment canonical fields do not match",
            )
        }
        if (fragments.size != identity.fragCount) {
            BondDatagramCodec.fail(
                BondProtocolError.FRAGMENT_SET_MISMATCH,
                "received ${fragments.size} of ${identity.fragCount} fragments",
            )
        }

        val byIndex = fragments.groupBy { it.header.fragIndex }
        if (byIndex.values.any { it.size != 1 }) {
            BondDatagramCodec.fail(
                BondProtocolError.DUPLICATE_FRAGMENT,
                "fragment index appears more than once",
            )
        }
        if (byIndex.keys != (0 until identity.fragCount).toSet()) {
            BondDatagramCodec.fail(
                BondProtocolError.FRAGMENT_SET_MISMATCH,
                "fragment indexes are incomplete",
            )
        }

        val byOffset = fragments.sortedBy { it.header.fragOffset }
        var nextOffset = 0
        byOffset.forEach { fragment ->
            when {
                fragment.header.fragOffset < nextOffset -> BondDatagramCodec.fail(
                    BondProtocolError.FRAGMENT_OVERLAP,
                    "fragment at ${fragment.header.fragOffset} overlaps prior data",
                )

                fragment.header.fragOffset > nextOffset -> BondDatagramCodec.fail(
                    BondProtocolError.FRAGMENT_GAP,
                    "fragment gap from $nextOffset to ${fragment.header.fragOffset}",
                )
            }
            nextOffset += fragment.header.fragLen
        }
        if (nextOffset != identity.innerTotal) {
            BondDatagramCodec.fail(
                BondProtocolError.FRAGMENT_GAP,
                "fragments cover $nextOffset of ${identity.innerTotal} bytes",
            )
        }

        return ByteArray(identity.innerTotal).also { assembled ->
            byOffset.forEach { fragment ->
                fragment.payload.copyInto(assembled, destinationOffset = fragment.header.fragOffset)
            }
        }
    }
}
