package dev.jsketi.adaptiverouting.data.bonding.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BondDatagramCodecTest {
    @Test
    fun `all unsigned fields survive an exact round trip`() {
        val original = dataDatagram(
            flags = BondDatagramFlags.DUPLICATE or BondDatagramFlags.PRIORITY,
            tunnelId = 0xFFFF_FFFFL,
            packetId = ULong.MAX_VALUE,
            flowId = 0xFEDC_BA98_7654_3210uL,
            flowSeq = 0xFFFF_FFFFL,
            mtuEpoch = 0xFFFF,
            payload = byteArrayOf(0x80.toByte(), 0x00, 0x7F),
        )

        val decoded = BondDatagramCodec.decode(BondDatagramCodec.encode(original))

        assertEquals(original.header, decoded.header)
        assertArrayEquals(original.payload, decoded.payload)
    }

    @Test
    fun `encoder uses the fixed 40 byte network order header`() {
        val datagram = dataDatagram(
            flags = BondDatagramFlags.DUPLICATE or BondDatagramFlags.PRIORITY,
            tunnelId = 0x89AB_CDEFL,
            packetId = 0x0123_4567_89AB_CDEFuL,
            flowId = 0xFEDC_BA98_7654_3210uL,
            flowSeq = 0x1020_3040L,
            mtuEpoch = 0x5060,
            payload = hex("AA BB CC"),
        )

        val expected = hex(
            """
            01 01 00 05 89 AB CD EF
            01 23 45 67 89 AB CD EF
            FE DC BA 98 76 54 32 10
            10 20 30 40 50 60 00 00
            00 03 00 03 00 01 00 00
            AA BB CC
            """,
        )

        assertEquals(40, BondDatagramCodec.HEADER_SIZE)
        assertArrayEquals(expected, BondDatagramCodec.encode(datagram))
    }

    @Test
    fun `all three type ids have a canonical round trip`() {
        val datagrams = listOf(
            dataDatagram(payload = byteArrayOf(1, 2, 3)),
            controlDatagram(BondDatagramType.PROBE, byteArrayOf(4, 5)),
            controlDatagram(BondDatagramType.DELIVERY_REPORT, byteArrayOf(6, 7, 8, 9)),
        )

        datagrams.forEach { original ->
            val wire = BondDatagramCodec.encode(original)
            assertEquals(original.header.type.wireValue, wire[1].toInt() and 0xFF)
            val decoded = BondDatagramCodec.decode(wire)
            assertEquals(original.header, decoded.header)
            assertArrayEquals(original.payload, decoded.payload)
        }
    }

    @Test
    fun `truncated headers are rejected`() {
        listOf(0, 1, BondDatagramCodec.HEADER_SIZE - 1).forEach { size ->
            expectError(BondProtocolError.TRUNCATED_HEADER) {
                BondDatagramCodec.decode(ByteArray(size))
            }
        }
    }

    @Test
    fun `unknown version type and flag bits are rejected`() {
        val valid = BondDatagramCodec.encode(dataDatagram())

        expectMutatedError(valid, 0, 2, BondProtocolError.UNSUPPORTED_VERSION)
        expectMutatedError(valid, 1, 0, BondProtocolError.UNKNOWN_TYPE)
        expectMutatedError(valid, 1, 99, BondProtocolError.UNKNOWN_TYPE)
        expectMutatedError(valid, 2, 0x80, BondProtocolError.UNKNOWN_FLAGS)
    }

    @Test
    fun `reserved field must be zero`() {
        val valid = BondDatagramCodec.encode(dataDatagram())
        expectMutatedError(valid, 39, 1, BondProtocolError.NON_ZERO_RESERVED)

        expectError(BondProtocolError.NON_ZERO_RESERVED) {
            BondDatagramCodec.encode(
                dataDatagram().copy(header = dataDatagram().header.copy(reserved = 1)),
            )
        }
    }

    @Test
    fun `payload length must exactly equal fragment length`() {
        val datagram = dataDatagram(payload = byteArrayOf(1, 2, 3))
        expectError(BondProtocolError.LENGTH_MISMATCH) {
            BondDatagramCodec.encode(datagram.copy(payload = byteArrayOf(1, 2)))
        }

        val valid = BondDatagramCodec.encode(datagram)
        expectError(BondProtocolError.LENGTH_MISMATCH) {
            BondDatagramCodec.decode(valid + 4)
        }
        expectError(BondProtocolError.LENGTH_MISMATCH) {
            BondDatagramCodec.decode(valid.copyOf(valid.size - 1))
        }
    }

    @Test
    fun `fragment count and index bounds are enforced`() {
        val valid = BondDatagramCodec.encode(dataDatagram())
        expectMutatedError(valid, 37, 0, BondProtocolError.INVALID_FRAGMENT)
        expectMutatedError(valid, 37, 17, BondProtocolError.INVALID_FRAGMENT)
        expectMutatedError(valid, 36, 1, BondProtocolError.INVALID_FRAGMENT)
    }

    @Test
    fun `fragment end may not exceed the original packet`() {
        val invalid = fragmentedDatagram(
            index = 0,
            count = 2,
            offset = 3,
            innerTotal = 4,
            payload = byteArrayOf(1, 2),
        )

        expectError(BondProtocolError.INVALID_FRAGMENT) {
            BondDatagramCodec.encode(invalid)
        }
    }

    @Test
    fun `fragment flag and fragment count must agree canonically`() {
        val flaggedSingle = dataDatagram(flags = BondDatagramFlags.FRAGMENT)
        expectError(BondProtocolError.NON_CANONICAL_FIELDS) {
            BondDatagramCodec.encode(flaggedSingle)
        }

        val unflaggedMultiple = fragmentedDatagram(
            flags = 0,
            index = 0,
            count = 2,
            offset = 0,
            innerTotal = 2,
            payload = byteArrayOf(1),
        )
        expectError(BondProtocolError.NON_CANONICAL_FIELDS) {
            BondDatagramCodec.encode(unflaggedMultiple)
        }
    }

    @Test
    fun `unfragmented metadata has one canonical representation`() {
        val base = dataDatagram(payload = byteArrayOf(1, 2))
        expectError(BondProtocolError.INVALID_FRAGMENT) {
            BondDatagramCodec.encode(base.copy(header = base.header.copy(fragOffset = 1)))
        }
        expectError(BondProtocolError.LENGTH_MISMATCH) {
            BondDatagramCodec.encode(base.copy(header = base.header.copy(fragLen = 1)))
        }
        expectError(BondProtocolError.NON_CANONICAL_FIELDS) {
            BondDatagramCodec.encode(base.copy(header = base.header.copy(innerTotal = 3)))
        }
    }

    @Test
    fun `fragmented payloads cannot contain empty fragments`() {
        val empty = fragmentedDatagram(
            index = 0,
            count = 2,
            offset = 0,
            innerTotal = 1,
            payload = byteArrayOf(),
        )
        expectError(BondProtocolError.INVALID_FRAGMENT) {
            BondDatagramCodec.encode(empty)
        }
    }

    @Test
    fun `probe and delivery report require canonical control fields`() {
        BondDatagramType.entries
            .filter { it != BondDatagramType.DATA }
            .forEach { type ->
                val base = controlDatagram(type, byteArrayOf(1))
                val invalidHeaders = listOf(
                    base.header.copy(flowId = 1uL),
                    base.header.copy(flowSeq = 1),
                    base.header.copy(mtuEpoch = 1),
                )
                invalidHeaders.forEach { header ->
                    expectError(BondProtocolError.NON_CANONICAL_FIELDS) {
                        BondDatagramCodec.encode(base.copy(header = header))
                    }
                }
            }
    }

    @Test
    fun `encoder refuses integers outside their unsigned wire range`() {
        val base = dataDatagram()
        listOf(
            base.header.copy(version = -1),
            base.header.copy(flags = 0x1_0000),
            base.header.copy(tunnelId = 0x1_0000_0000L),
            base.header.copy(flowSeq = -1),
            base.header.copy(mtuEpoch = 0x1_0000),
            base.header.copy(fragOffset = -1),
        ).forEach { header ->
            expectError(BondProtocolError.FIELD_OUT_OF_RANGE) {
                BondDatagramCodec.encode(base.copy(header = header))
            }
        }
    }

    private fun dataDatagram(
        flags: Int = 0,
        tunnelId: Long = 7,
        packetId: ULong = 11uL,
        flowId: ULong = 13uL,
        flowSeq: Long = 17,
        mtuEpoch: Int = 2,
        payload: ByteArray = byteArrayOf(1),
    ): BondDatagram = BondDatagram(
        header = BondDatagramHeader(
            type = BondDatagramType.DATA,
            flags = flags,
            tunnelId = tunnelId,
            packetId = packetId,
            flowId = flowId,
            flowSeq = flowSeq,
            mtuEpoch = mtuEpoch,
            fragOffset = 0,
            fragLen = payload.size,
            innerTotal = payload.size,
            fragIndex = 0,
            fragCount = 1,
        ),
        payload = payload,
    )

    private fun controlDatagram(type: BondDatagramType, payload: ByteArray): BondDatagram = BondDatagram(
        header = BondDatagramHeader(
            type = type,
            flags = BondDatagramFlags.PRIORITY,
            tunnelId = 7,
            packetId = 11uL,
            flowId = 0uL,
            flowSeq = 0,
            mtuEpoch = 0,
            fragOffset = 0,
            fragLen = payload.size,
            innerTotal = payload.size,
            fragIndex = 0,
            fragCount = 1,
        ),
        payload = payload,
    )

    private fun fragmentedDatagram(
        flags: Int = BondDatagramFlags.FRAGMENT,
        index: Int,
        count: Int,
        offset: Int,
        innerTotal: Int,
        payload: ByteArray,
    ): BondDatagram = BondDatagram(
        header = BondDatagramHeader(
            type = BondDatagramType.DATA,
            flags = flags,
            tunnelId = 7,
            packetId = 11uL,
            flowId = 13uL,
            flowSeq = 17,
            mtuEpoch = 2,
            fragOffset = offset,
            fragLen = payload.size,
            innerTotal = innerTotal,
            fragIndex = index,
            fragCount = count,
        ),
        payload = payload,
    )

    private fun expectMutatedError(
        valid: ByteArray,
        byteOffset: Int,
        replacement: Int,
        error: BondProtocolError,
    ) {
        val mutated = valid.copyOf()
        mutated[byteOffset] = replacement.toByte()
        expectError(error) { BondDatagramCodec.decode(mutated) }
    }

    private fun expectError(error: BondProtocolError, block: () -> Unit) {
        val thrown = assertThrows(BondProtocolException::class.java, block)
        assertEquals(error, thrown.error)
    }

    private fun hex(value: String): ByteArray = value
        .trimIndent()
        .split(Regex("\\s+"))
        .filter(String::isNotBlank)
        .map { it.toInt(16).toByte() }
        .toByteArray()
}
