package dev.jsketi.adaptiverouting.data.bonding.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BondFragmentSetTest {
    @Test
    fun `fragments assemble by offset regardless of arrival order`() {
        val fragments = listOf(
            fragment(index = 2, offset = 5, payload = byteArrayOf(6, 7)),
            fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2, 3)),
            fragment(index = 1, offset = 3, payload = byteArrayOf(4, 5)),
        )

        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 5, 6, 7),
            BondFragmentSet.validateAndAssemble(fragments),
        )
    }

    @Test
    fun `one canonical unfragmented packet is a valid complete set`() {
        val packet = BondDatagram(
            header = header(
                flags = 0,
                index = 0,
                count = 1,
                offset = 0,
                length = 3,
                innerTotal = 3,
            ),
            payload = byteArrayOf(3, 2, 1),
        )

        assertArrayEquals(
            byteArrayOf(3, 2, 1),
            BondFragmentSet.validateAndAssemble(listOf(packet)),
        )
    }

    @Test
    fun `empty and incomplete fragment sets are rejected`() {
        expectError(BondProtocolError.FRAGMENT_SET_MISMATCH) {
            BondFragmentSet.validateAndAssemble(emptyList())
        }
        expectError(BondProtocolError.FRAGMENT_SET_MISMATCH) {
            BondFragmentSet.validateAndAssemble(
                listOf(fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2))),
            )
        }
    }

    @Test
    fun `duplicate fragment indexes are rejected before reassembly`() {
        val duplicateIndex = listOf(
            fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2, 3)),
            fragment(index = 0, offset = 3, payload = byteArrayOf(4, 5)),
            fragment(index = 2, offset = 5, payload = byteArrayOf(6, 7)),
        )

        expectError(BondProtocolError.DUPLICATE_FRAGMENT) {
            BondFragmentSet.validateAndAssemble(duplicateIndex)
        }
    }

    @Test
    fun `offset gaps are rejected`() {
        val gap = listOf(
            fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2)),
            fragment(index = 1, offset = 3, payload = byteArrayOf(4, 5, 6, 7)),
            fragment(index = 2, offset = 7, payload = byteArrayOf()),
        )
        // Empty fragmented payload is rejected at the individual envelope first.
        expectError(BondProtocolError.INVALID_FRAGMENT) {
            BondFragmentSet.validateAndAssemble(gap)
        }

        val validEnvelopeGap = listOf(
            fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2)),
            fragment(index = 1, offset = 3, payload = byteArrayOf(4, 5)),
            fragment(index = 2, offset = 5, payload = byteArrayOf(6, 7)),
        )
        expectError(BondProtocolError.FRAGMENT_GAP) {
            BondFragmentSet.validateAndAssemble(validEnvelopeGap)
        }
    }

    @Test
    fun `overlapping offsets are rejected`() {
        val overlap = listOf(
            fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2, 3)),
            fragment(index = 1, offset = 2, payload = byteArrayOf(4, 5, 6)),
            fragment(index = 2, offset = 5, payload = byteArrayOf(7, 8)),
        )

        expectError(BondProtocolError.FRAGMENT_OVERLAP) {
            BondFragmentSet.validateAndAssemble(overlap)
        }
    }

    @Test
    fun `packet and flow identity cannot change within a fragment set`() {
        val first = fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2, 3))
        val second = fragment(index = 1, offset = 3, payload = byteArrayOf(4, 5))
        val third = fragment(index = 2, offset = 5, payload = byteArrayOf(6, 7))

        listOf(
            second.copy(header = second.header.copy(packetId = 99uL)),
            second.copy(header = second.header.copy(flowId = 99uL)),
            second.copy(header = second.header.copy(flowSeq = 99)),
            second.copy(header = second.header.copy(mtuEpoch = 99)),
            second.copy(header = second.header.copy(innerTotal = 8)),
        ).forEach { altered ->
            expectError(BondProtocolError.FRAGMENT_SET_MISMATCH) {
                BondFragmentSet.validateAndAssemble(listOf(first, altered, third))
            }
        }
    }

    private fun fragment(index: Int, offset: Int, payload: ByteArray): BondDatagram = BondDatagram(
        header = header(
            flags = BondDatagramFlags.FRAGMENT or BondDatagramFlags.DUPLICATE,
            index = index,
            count = 3,
            offset = offset,
            length = payload.size,
            innerTotal = 7,
        ),
        payload = payload,
    )

    private fun header(
        flags: Int,
        index: Int,
        count: Int,
        offset: Int,
        length: Int,
        innerTotal: Int,
    ): BondDatagramHeader = BondDatagramHeader(
        type = BondDatagramType.DATA,
        flags = flags,
        tunnelId = 0x1234,
        packetId = 42uL,
        flowId = 84uL,
        flowSeq = 3,
        mtuEpoch = 2,
        fragOffset = offset,
        fragLen = length,
        innerTotal = innerTotal,
        fragIndex = index,
        fragCount = count,
    )

    private fun expectError(error: BondProtocolError, block: () -> Unit) {
        val thrown = assertThrows(BondProtocolException::class.java, block)
        assertEquals(error, thrown.error)
    }
}
