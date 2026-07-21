package dev.jsketi.adaptiverouting.data.bonding.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Strict ar-bond/1 network-byte-order codec and per-datagram validator. */
object BondDatagramCodec {
    const val VERSION: Int = 1
    const val HEADER_SIZE: Int = 40
    const val MAX_FRAGMENT_COUNT: Int = 16

    private const val U8_MAX = 0xFF
    private const val U16_MAX = 0xFFFF
    private const val U32_MAX = 0xFFFF_FFFFL

    fun encode(datagram: BondDatagram): ByteArray {
        validate(datagram)
        val header = datagram.header
        val output = ByteBuffer.allocate(HEADER_SIZE + datagram.payload.size)
            .order(ByteOrder.BIG_ENDIAN)

        output.put(header.version.toByte())
        output.put(header.type.wireValue.toByte())
        output.putShort(header.flags.toShort())
        output.putInt(header.tunnelId.toInt())
        output.putLong(header.packetId.toLong())
        output.putLong(header.flowId.toLong())
        output.putInt(header.flowSeq.toInt())
        output.putShort(header.mtuEpoch.toShort())
        output.putShort(header.fragOffset.toShort())
        output.putShort(header.fragLen.toShort())
        output.putShort(header.innerTotal.toShort())
        output.put(header.fragIndex.toByte())
        output.put(header.fragCount.toByte())
        output.putShort(header.reserved.toShort())
        output.put(datagram.payload)
        return output.array()
    }

    fun decode(bytes: ByteArray): BondDatagram {
        if (bytes.size < HEADER_SIZE) {
            fail(
                BondProtocolError.TRUNCATED_HEADER,
                "datagram has ${bytes.size} bytes; at least $HEADER_SIZE are required",
            )
        }

        val input = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val version = input.get().toInt() and U8_MAX
        if (version != VERSION) {
            fail(BondProtocolError.UNSUPPORTED_VERSION, "unsupported version $version")
        }

        val typeWire = input.get().toInt() and U8_MAX
        val type = BondDatagramType.fromWire(typeWire)
            ?: fail(BondProtocolError.UNKNOWN_TYPE, "unknown datagram type $typeWire")

        val header = BondDatagramHeader(
            version = version,
            type = type,
            flags = input.getShort().toInt() and U16_MAX,
            tunnelId = input.getInt().toLong() and U32_MAX,
            packetId = input.getLong().toULong(),
            flowId = input.getLong().toULong(),
            flowSeq = input.getInt().toLong() and U32_MAX,
            mtuEpoch = input.getShort().toInt() and U16_MAX,
            fragOffset = input.getShort().toInt() and U16_MAX,
            fragLen = input.getShort().toInt() and U16_MAX,
            innerTotal = input.getShort().toInt() and U16_MAX,
            fragIndex = input.get().toInt() and U8_MAX,
            fragCount = input.get().toInt() and U8_MAX,
            reserved = input.getShort().toInt() and U16_MAX,
        )
        val payload = ByteArray(input.remaining())
        input.get(payload)
        return BondDatagram(header, payload).also(::validate)
    }

    fun validate(datagram: BondDatagram) {
        val header = datagram.header
        requireRange("version", header.version, U8_MAX)
        requireRange("flags", header.flags, U16_MAX)
        requireRange("tunnelId", header.tunnelId, U32_MAX)
        requireRange("flowSeq", header.flowSeq, U32_MAX)
        requireRange("mtuEpoch", header.mtuEpoch, U16_MAX)
        requireRange("fragOffset", header.fragOffset, U16_MAX)
        requireRange("fragLen", header.fragLen, U16_MAX)
        requireRange("innerTotal", header.innerTotal, U16_MAX)
        requireRange("fragIndex", header.fragIndex, U8_MAX)
        requireRange("fragCount", header.fragCount, U8_MAX)
        requireRange("reserved", header.reserved, U16_MAX)

        if (header.version != VERSION) {
            fail(BondProtocolError.UNSUPPORTED_VERSION, "unsupported version ${header.version}")
        }
        if (header.flags and BondDatagramFlags.KNOWN_MASK.inv() != 0) {
            fail(
                BondProtocolError.UNKNOWN_FLAGS,
                "unknown flags 0x${(header.flags and BondDatagramFlags.KNOWN_MASK.inv()).toString(16)}",
            )
        }
        if (header.reserved != 0) {
            fail(BondProtocolError.NON_ZERO_RESERVED, "reserved must be zero")
        }
        if (datagram.payload.size != header.fragLen) {
            fail(
                BondProtocolError.LENGTH_MISMATCH,
                "payload has ${datagram.payload.size} bytes, header declares ${header.fragLen}",
            )
        }

        validateFragmentEnvelope(header)
        validateTypeCanonicalFields(header)
    }

    private fun validateFragmentEnvelope(header: BondDatagramHeader) {
        if (header.fragCount !in 1..MAX_FRAGMENT_COUNT) {
            fail(
                BondProtocolError.INVALID_FRAGMENT,
                "fragCount must be in 1..$MAX_FRAGMENT_COUNT",
            )
        }
        if (header.fragIndex !in 0 until header.fragCount) {
            fail(BondProtocolError.INVALID_FRAGMENT, "fragIndex must be less than fragCount")
        }
        if (header.fragOffset + header.fragLen > header.innerTotal) {
            fail(
                BondProtocolError.INVALID_FRAGMENT,
                "fragment end exceeds innerTotal",
            )
        }

        val fragmentFlag = header.flags and BondDatagramFlags.FRAGMENT != 0
        if (header.fragCount == 1) {
            if (
                fragmentFlag ||
                header.fragIndex != 0 ||
                header.fragOffset != 0 ||
                header.fragLen != header.innerTotal
            ) {
                fail(
                    BondProtocolError.NON_CANONICAL_FIELDS,
                    "an unfragmented datagram requires count=1, index=0, offset=0, len=innerTotal and no FRAGMENT flag",
                )
            }
        } else {
            if (!fragmentFlag) {
                fail(
                    BondProtocolError.NON_CANONICAL_FIELDS,
                    "a fragmented datagram requires the FRAGMENT flag",
                )
            }
            if (header.fragLen == 0 || header.innerTotal == 0) {
                fail(BondProtocolError.INVALID_FRAGMENT, "fragmented payloads must not be empty")
            }
        }
    }

    private fun validateTypeCanonicalFields(header: BondDatagramHeader) {
        if (header.type == BondDatagramType.DATA) return

        if (
            header.flowId != 0uL ||
            header.flowSeq != 0L ||
            header.mtuEpoch != 0 ||
            header.fragCount != 1 ||
            header.flags and BondDatagramFlags.FRAGMENT != 0
        ) {
            fail(
                BondProtocolError.NON_CANONICAL_FIELDS,
                "${header.type} requires zero flow/MTU fields and an unfragmented payload",
            )
        }
    }

    private fun requireRange(name: String, value: Int, max: Int) {
        if (value !in 0..max) {
            fail(BondProtocolError.FIELD_OUT_OF_RANGE, "$name is outside u${bitWidth(max)}")
        }
    }

    private fun requireRange(name: String, value: Long, max: Long) {
        if (value !in 0..max) {
            fail(BondProtocolError.FIELD_OUT_OF_RANGE, "$name is outside u${bitWidth(max)}")
        }
    }

    private fun bitWidth(max: Int): Int = Integer.SIZE - Integer.numberOfLeadingZeros(max)

    private fun bitWidth(max: Long): Int = java.lang.Long.SIZE - java.lang.Long.numberOfLeadingZeros(max)

    internal fun fail(error: BondProtocolError, message: String): Nothing =
        throw BondProtocolException(error, message)
}
