package dev.jsketi.adaptiverouting.data.bonding.protocol

/** Stable wire values for the ar-bond/1 datagram envelope. */
enum class BondDatagramType(val wireValue: Int) {
    DATA(1),
    PROBE(2),
    DELIVERY_REPORT(3),
    ;

    companion object {
        internal fun fromWire(wireValue: Int): BondDatagramType? =
            entries.firstOrNull { it.wireValue == wireValue }
    }
}

object BondDatagramFlags {
    const val DUPLICATE: Int = 1 shl 0
    const val FRAGMENT: Int = 1 shl 1
    const val PRIORITY: Int = 1 shl 2

    const val KNOWN_MASK: Int = DUPLICATE or FRAGMENT or PRIORITY
}

/**
 * The fixed 40-byte ar-bond/1 header.
 *
 * Unsigned wire fields wider than 16 bits use [Long] or [ULong] so every wire
 * value can be represented without sign extension. Range and canonical-form
 * validation is performed by [BondDatagramCodec].
 */
data class BondDatagramHeader(
    val version: Int = BondDatagramCodec.VERSION,
    val type: BondDatagramType,
    val flags: Int,
    val tunnelId: Long,
    val packetId: ULong,
    val flowId: ULong,
    val flowSeq: Long,
    val mtuEpoch: Int,
    val fragOffset: Int,
    val fragLen: Int,
    val innerTotal: Int,
    val fragIndex: Int,
    val fragCount: Int,
    val reserved: Int = 0,
)

/**
 * A decoded datagram. The payload is a defensive copy at codec boundaries;
 * callers constructing this model must treat [payload] as owned by this value.
 */
data class BondDatagram(
    val header: BondDatagramHeader,
    val payload: ByteArray,
)

enum class BondProtocolError {
    TRUNCATED_HEADER,
    UNSUPPORTED_VERSION,
    UNKNOWN_TYPE,
    UNKNOWN_FLAGS,
    NON_ZERO_RESERVED,
    FIELD_OUT_OF_RANGE,
    LENGTH_MISMATCH,
    INVALID_FRAGMENT,
    NON_CANONICAL_FIELDS,
    FRAGMENT_SET_MISMATCH,
    DUPLICATE_FRAGMENT,
    FRAGMENT_GAP,
    FRAGMENT_OVERLAP,
}

class BondProtocolException(
    val error: BondProtocolError,
    message: String,
) : IllegalArgumentException(message)
