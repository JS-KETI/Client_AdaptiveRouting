package dev.jsketi.adaptiverouting.data.bonding.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ar-bond/1 non-DATA semantic payload codec (PROBE 36B, DELIVERY_REPORT 60B).
 *
 * envelope(40-byte header)와 독립적인 payload 계층이다. 모든 multi-byte 정수는
 * network byte order. timestamp는 송신자 monotonic clock의 마이크로초이며 임의
 * 원점을 가진다 — wall clock 금지, 차이값만 의미를 갖는다.
 *
 * production 단일 소스는 Rust `bond-protocol::semantic`이고 이 구현은 golden
 * vector(`bonding/bond_semantic_golden_v1.json`)를 생성·검증하는 oracle이다.
 */
enum class BondSemanticError {
    TRUNCATED_PAYLOAD,
    OVERSIZED_PAYLOAD,
    UNSUPPORTED_PAYLOAD_VERSION,
    UNKNOWN_KIND,
    UNKNOWN_DIRECTION,
    UNKNOWN_LEG,
    NON_ZERO_RESERVED_FIELD,
    UNKNOWN_STATUS_FLAGS,
    NON_CANONICAL_BITMAP,
}

class BondSemanticException(
    val error: BondSemanticError,
    message: String,
) : IllegalArgumentException(message)

enum class BondProbeKind(val wireValue: Int) {
    REQUEST(1),
    RESPONSE(2),
    ;

    companion object {
        internal fun fromWire(wireValue: Int): BondProbeKind? =
            entries.firstOrNull { it.wireValue == wireValue }
    }
}

/**
 * PROBE payload (36 bytes).
 *
 * | Offset | Size | Field |
 * |---|---|---|
 * | 0 | 1 | probe_version (=1) |
 * | 1 | 1 | kind (REQUEST=1, RESPONSE=2) |
 * | 2 | 2 | reserved0 (=0) |
 * | 4 | 8 | health_epoch |
 * | 12 | 8 | leg_generation |
 * | 20 | 8 | sender_timestamp_us (monotonic) |
 * | 28 | 8 | echo_probe_id |
 *
 * RESPONSE는 REQUEST의 echo_probe_id·health_epoch를 그대로 되돌리고
 * sender_timestamp_us만 자신의 clock으로 바꾼다.
 */
data class BondProbePayload(
    val kind: BondProbeKind,
    val healthEpoch: ULong,
    val legGeneration: ULong,
    val senderTimestampUs: ULong,
    val echoProbeId: ULong,
)

object BondProbeCodec {
    const val VERSION: Int = 1
    const val SIZE: Int = 36

    fun encode(payload: BondProbePayload): ByteArray {
        val output = ByteBuffer.allocate(SIZE).order(ByteOrder.BIG_ENDIAN)
        output.put(VERSION.toByte())
        output.put(payload.kind.wireValue.toByte())
        output.putShort(0)
        output.putLong(payload.healthEpoch.toLong())
        output.putLong(payload.legGeneration.toLong())
        output.putLong(payload.senderTimestampUs.toLong())
        output.putLong(payload.echoProbeId.toLong())
        return output.array()
    }

    fun decode(bytes: ByteArray): BondProbePayload {
        if (bytes.size < SIZE) {
            fail(BondSemanticError.TRUNCATED_PAYLOAD, "probe payload has ${bytes.size} of $SIZE bytes")
        }
        if (bytes.size > SIZE) {
            fail(BondSemanticError.OVERSIZED_PAYLOAD, "probe payload has ${bytes.size} bytes; exactly $SIZE required")
        }
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val version = input.get().toInt() and 0xFF
        if (version != VERSION) {
            fail(BondSemanticError.UNSUPPORTED_PAYLOAD_VERSION, "probe version $version")
        }
        val kindWire = input.get().toInt() and 0xFF
        val kind = BondProbeKind.fromWire(kindWire)
            ?: fail(BondSemanticError.UNKNOWN_KIND, "probe kind $kindWire")
        val reserved = input.getShort().toInt() and 0xFFFF
        if (reserved != 0) {
            fail(BondSemanticError.NON_ZERO_RESERVED_FIELD, "probe reserved0 must be zero")
        }
        return BondProbePayload(
            kind = kind,
            healthEpoch = input.getLong().toULong(),
            legGeneration = input.getLong().toULong(),
            senderTimestampUs = input.getLong().toULong(),
            echoProbeId = input.getLong().toULong(),
        )
    }
}

enum class BondReportDirection(val wireValue: Int) {
    UPLINK_DELIVERY(1),
    DOWNLINK_DELIVERY(2),
    ;

    companion object {
        internal fun fromWire(wireValue: Int): BondReportDirection? =
            entries.firstOrNull { it.wireValue == wireValue }
    }
}

enum class BondReportLeg(val wireValue: Int) {
    WIFI(1),
    CELLULAR(2),
    ;

    companion object {
        internal fun fromWire(wireValue: Int): BondReportLeg? =
            entries.firstOrNull { it.wireValue == wireValue }
    }
}

object BondReportStatusFlags {
    const val TUN_BACKPRESSURE: Int = 1 shl 0

    const val KNOWN_MASK: Int = TUN_BACKPRESSURE
}

/**
 * DELIVERY_REPORT payload (60 bytes).
 *
 * | Offset | Size | Field |
 * |---|---|---|
 * | 0 | 1 | report_version (=1) |
 * | 1 | 1 | direction (UPLINK_DELIVERY=1, DOWNLINK_DELIVERY=2) |
 * | 2 | 1 | observed_leg (WIFI=1, CELLULAR=2) |
 * | 3 | 1 | status_flags (bit0 TUN_BACKPRESSURE) |
 * | 4 | 8 | health_epoch |
 * | 12 | 8 | observed_generation |
 * | 20 | 8 | observed_probe_id (0 = 관측 없음) |
 * | 28 | 8 | largest_delivered_data_id |
 * | 36 | 16 | delivery_bitmap |
 * | 52 | 8 | receiver_timestamp_us (monotonic) |
 *
 * delivery_bitmap 비트 k(0..127)는 `largest_delivered_data_id - 1 - k`의
 * delivered 여부다. 비트 k = `(bitmap[k/8] shr (k%8)) and 1` — byte 0의 LSB가
 * largest-1이다. report는 transport ACK의 대체가 아니라 최종 TUN 주입의 증거다.
 */
/**
 * immutable value 타입(§22): deliveryBitmap을 방어 복사해 보관하고 접근 시에도 복사본을
 * 돌려주며, 값 동등성은 bitmap contentEquals로 판정한다. 외부에서 내부 배열을 변경할 수 없다.
 */
class BondDeliveryReportPayload(
    val direction: BondReportDirection,
    val observedLeg: BondReportLeg,
    val statusFlags: Int,
    val healthEpoch: ULong,
    val observedGeneration: ULong,
    val observedProbeId: ULong,
    val largestDeliveredDataId: ULong,
    deliveryBitmap: ByteArray,
    val receiverTimestampUs: ULong,
) {
    private val bitmapStore: ByteArray = deliveryBitmap.copyOf()

    /** 내부 배열의 방어 복사본. 반환값을 변경해도 payload는 불변이다. */
    val deliveryBitmap: ByteArray get() = bitmapStore.copyOf()

    fun copy(
        direction: BondReportDirection = this.direction,
        observedLeg: BondReportLeg = this.observedLeg,
        statusFlags: Int = this.statusFlags,
        healthEpoch: ULong = this.healthEpoch,
        observedGeneration: ULong = this.observedGeneration,
        observedProbeId: ULong = this.observedProbeId,
        largestDeliveredDataId: ULong = this.largestDeliveredDataId,
        deliveryBitmap: ByteArray = this.bitmapStore,
        receiverTimestampUs: ULong = this.receiverTimestampUs,
    ): BondDeliveryReportPayload = BondDeliveryReportPayload(
        direction, observedLeg, statusFlags, healthEpoch, observedGeneration,
        observedProbeId, largestDeliveredDataId, deliveryBitmap, receiverTimestampUs,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BondDeliveryReportPayload) return false
        return direction == other.direction &&
            observedLeg == other.observedLeg &&
            statusFlags == other.statusFlags &&
            healthEpoch == other.healthEpoch &&
            observedGeneration == other.observedGeneration &&
            observedProbeId == other.observedProbeId &&
            largestDeliveredDataId == other.largestDeliveredDataId &&
            receiverTimestampUs == other.receiverTimestampUs &&
            bitmapStore.contentEquals(other.bitmapStore)
    }

    override fun hashCode(): Int {
        var result = direction.hashCode()
        result = 31 * result + observedLeg.hashCode()
        result = 31 * result + statusFlags
        result = 31 * result + healthEpoch.hashCode()
        result = 31 * result + observedGeneration.hashCode()
        result = 31 * result + observedProbeId.hashCode()
        result = 31 * result + largestDeliveredDataId.hashCode()
        result = 31 * result + receiverTimestampUs.hashCode()
        result = 31 * result + bitmapStore.contentHashCode()
        return result
    }
}

/**
 * delivery bitmap canonical 규칙(§20): 비트 k는 `largestDeliveredDataId - 1 - k`를
 * 가리킨다. 존재할 수 없는 id(음수)를 가리키는 비트(k >= largest)는 0이어야 하고,
 * largest==0이면 모든 비트가 0이어야 한다.
 */
internal fun bitmapIsCanonical(largest: ULong, bitmap: ByteArray): Boolean {
    val totalBits = bitmap.size * 8
    val validBits = if (largest >= totalBits.toULong()) totalBits.toULong() else largest
    for (k in 0 until totalBits) {
        val bit = (bitmap[k / 8].toInt() shr (k % 8)) and 1
        if (k.toULong() >= validBits && bit != 0) {
            return false
        }
    }
    return true
}

object BondDeliveryReportCodec {
    const val VERSION: Int = 1
    const val SIZE: Int = 60
    const val BITMAP_SIZE: Int = 16

    fun encode(payload: BondDeliveryReportPayload): ByteArray {
        require(payload.deliveryBitmap.size == BITMAP_SIZE) {
            "deliveryBitmap must be exactly $BITMAP_SIZE bytes"
        }
        if (payload.statusFlags and BondReportStatusFlags.KNOWN_MASK.inv() != 0) {
            fail(
                BondSemanticError.UNKNOWN_STATUS_FLAGS,
                "unknown status flags 0x${(payload.statusFlags and BondReportStatusFlags.KNOWN_MASK.inv()).toString(16)}",
            )
        }
        if (!bitmapIsCanonical(payload.largestDeliveredDataId, payload.deliveryBitmap)) {
            fail(BondSemanticError.NON_CANONICAL_BITMAP, "delivery bitmap points before the first packet")
        }
        val output = ByteBuffer.allocate(SIZE).order(ByteOrder.BIG_ENDIAN)
        output.put(VERSION.toByte())
        output.put(payload.direction.wireValue.toByte())
        output.put(payload.observedLeg.wireValue.toByte())
        output.put(payload.statusFlags.toByte())
        output.putLong(payload.healthEpoch.toLong())
        output.putLong(payload.observedGeneration.toLong())
        output.putLong(payload.observedProbeId.toLong())
        output.putLong(payload.largestDeliveredDataId.toLong())
        output.put(payload.deliveryBitmap)
        output.putLong(payload.receiverTimestampUs.toLong())
        return output.array()
    }

    fun decode(bytes: ByteArray): BondDeliveryReportPayload {
        if (bytes.size < SIZE) {
            fail(BondSemanticError.TRUNCATED_PAYLOAD, "report payload has ${bytes.size} of $SIZE bytes")
        }
        if (bytes.size > SIZE) {
            fail(BondSemanticError.OVERSIZED_PAYLOAD, "report payload has ${bytes.size} bytes; exactly $SIZE required")
        }
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val version = input.get().toInt() and 0xFF
        if (version != VERSION) {
            fail(BondSemanticError.UNSUPPORTED_PAYLOAD_VERSION, "report version $version")
        }
        val directionWire = input.get().toInt() and 0xFF
        val direction = BondReportDirection.fromWire(directionWire)
            ?: fail(BondSemanticError.UNKNOWN_DIRECTION, "report direction $directionWire")
        val legWire = input.get().toInt() and 0xFF
        val leg = BondReportLeg.fromWire(legWire)
            ?: fail(BondSemanticError.UNKNOWN_LEG, "report leg $legWire")
        val statusFlags = input.get().toInt() and 0xFF
        if (statusFlags and BondReportStatusFlags.KNOWN_MASK.inv() != 0) {
            fail(
                BondSemanticError.UNKNOWN_STATUS_FLAGS,
                "unknown status flags 0x${(statusFlags and BondReportStatusFlags.KNOWN_MASK.inv()).toString(16)}",
            )
        }
        val healthEpoch = input.getLong().toULong()
        val observedGeneration = input.getLong().toULong()
        val observedProbeId = input.getLong().toULong()
        val largestDeliveredDataId = input.getLong().toULong()
        val bitmap = ByteArray(BITMAP_SIZE)
        input.get(bitmap)
        if (!bitmapIsCanonical(largestDeliveredDataId, bitmap)) {
            fail(BondSemanticError.NON_CANONICAL_BITMAP, "delivery bitmap points before the first packet")
        }
        val receiverTimestampUs = input.getLong().toULong()
        return BondDeliveryReportPayload(
            direction = direction,
            observedLeg = leg,
            statusFlags = statusFlags,
            healthEpoch = healthEpoch,
            observedGeneration = observedGeneration,
            observedProbeId = observedProbeId,
            largestDeliveredDataId = largestDeliveredDataId,
            deliveryBitmap = bitmap,
            receiverTimestampUs = receiverTimestampUs,
        )
    }
}

private fun fail(error: BondSemanticError, message: String): Nothing =
    throw BondSemanticException(error, message)
