package dev.jsketi.adaptiverouting.data.bonding.protocol

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * fragment-set(여러 datagram으로 구성된 한 packet) golden vector의 생성기이자
 * Kotlin(oracle) 검증. 단일 datagram vector가 다루지 못하는 상호운용 오류를
 * 고정한다: FRAGMENT_SET_MISMATCH / DUPLICATE_FRAGMENT / FRAGMENT_GAP /
 * FRAGMENT_OVERLAP / (encode 전용) FIELD_OUT_OF_RANGE.
 *
 * 같은 JSON이 두 저장소에 커밋된다.
 * - 이 저장소: `app/src/test/resources/bonding/bond_fragmentset_golden_v1.json`
 * - adaptive-routing-bond: `proto/test-vectors/bond_fragmentset_golden_v1.json`
 */
class BondFragmentSetGoldenVectorTest {

    @Test
    fun `모든 vector가 Kotlin fragment set 동작과 일치한다`() {
        BondFragmentSetGoldenVectors.cases.forEach { case ->
            when (case) {
                is BondFragmentSetGoldenVectors.SetCase -> {
                    val datagrams = case.wires.map(BondDatagramCodec::decode)
                    // 개별 datagram이 decode 가능한 경우 재인코딩이 바이트 동일해야 한다
                    // (Rust decode→encode 방향과 함께 양방향 gate를 이룬다).
                    datagrams.forEachIndexed { index, datagram ->
                        assertArrayEquals(
                            "re-encode mismatch: ${case.name}[$index]",
                            case.wires[index],
                            BondDatagramCodec.encode(datagram),
                        )
                    }
                    if (case.expectedError == null) {
                        val assembled = BondFragmentSet.validateAndAssemble(datagrams)
                        assertArrayEquals(
                            "assembled payload mismatch: ${case.name}",
                            requireNotNull(case.assembled),
                            assembled,
                        )
                    } else {
                        val thrown = assertThrows(BondProtocolException::class.java) {
                            BondFragmentSet.validateAndAssemble(datagrams)
                        }
                        assertEquals("error mismatch: ${case.name}", case.expectedError, thrown.error)
                    }
                }

                is BondFragmentSetGoldenVectors.RawSetCase -> {
                    // decode 불가능한 datagram을 포함하는 set — per-datagram 검증이
                    // set 검증보다 먼저 실패함을 고정한다.
                    val thrown = assertThrows(BondProtocolException::class.java) {
                        val datagrams = case.wires.map(BondDatagramCodec::decode)
                        BondFragmentSet.validateAndAssemble(datagrams)
                    }
                    assertEquals("error mismatch: ${case.name}", case.expectedError, thrown.error)
                }

                is BondFragmentSetGoldenVectors.EncodeErrorCase -> {
                    val thrown = assertThrows(BondProtocolException::class.java) {
                        BondDatagramCodec.encode(case.datagram)
                    }
                    assertEquals(
                        "encode error mismatch: ${case.name}",
                        BondProtocolError.FIELD_OUT_OF_RANGE,
                        thrown.error,
                    )
                }
            }
        }
    }

    @Test
    fun `vector 이름은 유일하다`() {
        val names = BondFragmentSetGoldenVectors.cases.map { it.name }
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun `커밋된 fragment-set 리소스가 generator 출력과 동일하다`() {
        val rendered = BondFragmentSetGoldenVectors.renderJson()
        val generated = File(System.getProperty("java.io.tmpdir"), "bond_fragmentset_golden_v1.json")
        generated.writeText(rendered)

        val resource = javaClass.classLoader?.getResourceAsStream(RESOURCE_PATH)
        assertNotNull(
            "리소스 $RESOURCE_PATH 가 없다. 생성 파일을 두 저장소에 복사하라: ${generated.absolutePath}",
            resource,
        )
        val committed = resource!!.use { it.readBytes().decodeToString() }
        assertEquals(
            "fragment-set golden drift. 의도된 변경이면 ${generated.absolutePath} 를 " +
                "이 리소스와 adaptive-routing-bond/proto/test-vectors/ 에 함께 복사하고 " +
                "cross-repo manifest의 SHA도 갱신하라.",
            rendered.normalizeEol(),
            committed.normalizeEol(),
        )
    }

    private fun String.normalizeEol(): String = replace("\r\n", "\n")

    private companion object {
        const val RESOURCE_PATH = "bonding/bond_fragmentset_golden_v1.json"
    }
}

/** fragment-set 케이스 정의와 canonical JSON 직렬화. 테스트 전용. */
internal object BondFragmentSetGoldenVectors {

    sealed interface Case {
        val name: String
        val description: String
    }

    /** 모든 datagram이 개별 decode 가능한 set. */
    class SetCase(
        override val name: String,
        override val description: String,
        val wires: List<ByteArray>,
        val expectedError: BondProtocolError?,
        val assembled: ByteArray?,
    ) : Case

    /** decode 불가능한 datagram을 포함하는 set (per-datagram 오류 우선순위 pin). */
    class RawSetCase(
        override val name: String,
        override val description: String,
        val wires: List<ByteArray>,
        val expectedError: BondProtocolError,
    ) : Case

    /** wire로 표현 불가능한 encode 전용 오류 (FIELD_OUT_OF_RANGE). */
    class EncodeErrorCase(
        override val name: String,
        override val description: String,
        val datagram: BondDatagram,
        val field: String,
        val value: String,
    ) : Case

    val cases: List<Case> by lazy { buildCases() }

    private fun buildCases(): List<Case> {
        val f0 = fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2, 3))
        val f1 = fragment(index = 1, offset = 3, payload = byteArrayOf(4, 5))
        val f2 = fragment(index = 2, offset = 5, payload = byteArrayOf(6, 7))

        return listOf(
            SetCase(
                name = "set_reassemble_out_of_order",
                description = "arrival order must not matter; assembly is by offset",
                wires = encodeAll(f2, f0, f1),
                expectedError = null,
                assembled = byteArrayOf(1, 2, 3, 4, 5, 6, 7),
            ),
            SetCase(
                name = "set_single_unfragmented",
                description = "one canonical unfragmented packet is a complete set",
                wires = encodeAll(unfragmented(byteArrayOf(3, 2, 1))),
                expectedError = null,
                assembled = byteArrayOf(3, 2, 1),
            ),
            SetCase(
                name = "set_empty",
                description = "an empty collection is a set mismatch",
                wires = emptyList(),
                expectedError = BondProtocolError.FRAGMENT_SET_MISMATCH,
                assembled = null,
            ),
            SetCase(
                name = "set_incomplete",
                description = "1 of 3 fragments is a set mismatch",
                wires = encodeAll(f0),
                expectedError = BondProtocolError.FRAGMENT_SET_MISMATCH,
                assembled = null,
            ),
            SetCase(
                name = "set_identity_flow_id_mismatch",
                description = "individually valid datagrams whose flow_id differs cannot form a set",
                wires = encodeAll(f0, f1.withHeader { it.copy(flowId = 99uL) }, f2),
                expectedError = BondProtocolError.FRAGMENT_SET_MISMATCH,
                assembled = null,
            ),
            SetCase(
                name = "set_identity_mtu_epoch_mismatch",
                description = "fragments from different MTU epochs are never combined",
                wires = encodeAll(f0, f1.withHeader { it.copy(mtuEpoch = 9) }, f2),
                expectedError = BondProtocolError.FRAGMENT_SET_MISMATCH,
                assembled = null,
            ),
            SetCase(
                name = "set_duplicate_index",
                description = "the same frag_index appearing twice is rejected before reassembly",
                wires = encodeAll(
                    f0,
                    fragment(index = 0, offset = 3, payload = byteArrayOf(4, 5)),
                    f2,
                ),
                expectedError = BondProtocolError.DUPLICATE_FRAGMENT,
                assembled = null,
            ),
            SetCase(
                name = "set_offset_gap",
                description = "bytes 2..3 are not covered by any fragment",
                wires = encodeAll(
                    fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2)),
                    fragment(index = 1, offset = 3, payload = byteArrayOf(4, 5)),
                    fragment(index = 2, offset = 5, payload = byteArrayOf(6, 7)),
                ),
                expectedError = BondProtocolError.FRAGMENT_GAP,
                assembled = null,
            ),
            SetCase(
                name = "set_offset_overlap",
                description = "fragment starting at 2 overlaps the fragment covering 0..3",
                wires = encodeAll(
                    fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2, 3)),
                    fragment(index = 1, offset = 2, payload = byteArrayOf(4, 5, 6)),
                    fragment(index = 2, offset = 5, payload = byteArrayOf(7, 8)),
                ),
                expectedError = BondProtocolError.FRAGMENT_OVERLAP,
                assembled = null,
            ),
            SetCase(
                name = "set_coverage_short",
                description = "contiguous tiles that still cover less than inner_total are a gap",
                wires = encodeAll(
                    fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2), innerTotal = 5, count = 2),
                    fragment(index = 1, offset = 2, payload = byteArrayOf(3, 4), innerTotal = 5, count = 2),
                ),
                expectedError = BondProtocolError.FRAGMENT_GAP,
                assembled = null,
            ),
            RawSetCase(
                name = "set_per_datagram_error_first",
                description = "a zero-length fragmented datagram fails envelope validation before any set rule",
                wires = listOf(
                    BondDatagramCodec.encode(f0),
                    emptyFragmentWire(),
                    BondDatagramCodec.encode(f2),
                ),
                expectedError = BondProtocolError.INVALID_FRAGMENT,
            ),
            // ---- §19 오류 우선순위 복합 ----
            SetCase(
                // 3개인데 모두 count=2를 주장 + index 0 중복 → 개수 불일치가 먼저.
                name = "set_wrong_count_beats_duplicate_index",
                description = "size != frag_count is detected before the duplicate index",
                wires = encodeAll(
                    fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2), innerTotal = 4, count = 2),
                    fragment(index = 0, offset = 2, payload = byteArrayOf(3, 4), innerTotal = 4, count = 2),
                    fragment(index = 1, offset = 2, payload = byteArrayOf(5, 6), innerTotal = 4, count = 2),
                ),
                expectedError = BondProtocolError.FRAGMENT_SET_MISMATCH,
                assembled = null,
            ),
            SetCase(
                // count=3, index 0 중복 + [4,6) 공백 → 중복 index가 gap보다 먼저.
                name = "set_duplicate_index_beats_gap",
                description = "duplicate index is detected before the offset gap",
                wires = encodeAll(
                    fragment(index = 0, offset = 0, payload = byteArrayOf(1, 2), innerTotal = 6, count = 3),
                    fragment(index = 0, offset = 2, payload = byteArrayOf(3, 4), innerTotal = 6, count = 3),
                    fragment(index = 2, offset = 4, payload = byteArrayOf(5, 6), innerTotal = 6, count = 3),
                ),
                expectedError = BondProtocolError.DUPLICATE_FRAGMENT,
                assembled = null,
            ),
            EncodeErrorCase(
                name = "encode_tunnel_id_out_of_range",
                description = "tunnelId above u32 cannot be encoded",
                datagram = unfragmented(byteArrayOf(1)).withHeader { it.copy(tunnelId = 0x1_0000_0000L) },
                field = "tunnelId",
                value = "4294967296",
            ),
            EncodeErrorCase(
                name = "encode_flow_seq_out_of_range",
                description = "flowSeq above u32 cannot be encoded",
                datagram = unfragmented(byteArrayOf(1)).withHeader { it.copy(flowSeq = 0x1_0000_0000L) },
                field = "flowSeq",
                value = "4294967296",
            ),
            EncodeErrorCase(
                name = "encode_mtu_epoch_out_of_range",
                description = "mtuEpoch above u16 cannot be encoded",
                datagram = unfragmented(byteArrayOf(1)).withHeader { it.copy(mtuEpoch = 0x1_0000) },
                field = "mtuEpoch",
                value = "65536",
            ),
        )
    }

    // ---- 케이스 구성 도우미 (BondFragmentSetTest와 동일한 identity 사용) ----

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

    private fun fragment(
        index: Int,
        offset: Int,
        payload: ByteArray,
        innerTotal: Int = 7,
        count: Int = 3,
    ): BondDatagram = BondDatagram(
        header = header(
            flags = BondDatagramFlags.FRAGMENT,
            index = index,
            count = count,
            offset = offset,
            length = payload.size,
            innerTotal = innerTotal,
        ),
        payload = payload,
    )

    private fun unfragmented(payload: ByteArray): BondDatagram = BondDatagram(
        header = header(
            flags = 0,
            index = 0,
            count = 1,
            offset = 0,
            length = payload.size,
            innerTotal = payload.size,
        ),
        payload = payload,
    )

    /** count=3·len=0의 분할 datagram wire — encode로는 만들 수 없어 바이트를 직접 조작한다. */
    private fun emptyFragmentWire(): ByteArray {
        val valid = BondDatagramCodec.encode(fragment(index = 1, offset = 3, payload = byteArrayOf(4, 5)))
        return valid.copyOf(BondDatagramCodec.HEADER_SIZE).also { it[33] = 0 }
    }

    private fun encodeAll(vararg datagrams: BondDatagram): List<ByteArray> =
        datagrams.map(BondDatagramCodec::encode)

    private fun BondDatagram.withHeader(
        transform: (BondDatagramHeader) -> BondDatagramHeader,
    ): BondDatagram = copy(header = transform(header))

    // ---- canonical JSON 직렬화 ----

    fun renderJson(): String = buildString {
        append("{\n")
        append("  \"format\": \"ar-bond1-fragmentset-golden\",\n")
        append("  \"version\": 1,\n")
        append("  \"generator\": \"Client_AdaptiveRouting BondFragmentSetGoldenVectors (Kotlin oracle)\",\n")
        append("  \"vectors\": [\n")
        cases.forEachIndexed { index, case ->
            append("    {\n")
            append("      \"name\": \"${case.name}\",\n")
            append("      \"description\": \"${case.description}\",\n")
            when (case) {
                is SetCase -> {
                    appendDatagrams(case.wires)
                    if (case.expectedError == null) {
                        append("      \"result\": \"OK\",\n")
                        append("      \"assembledHex\": \"${requireNotNull(case.assembled).toHex()}\"\n")
                    } else {
                        append("      \"result\": \"${case.expectedError.name}\"\n")
                    }
                }

                is RawSetCase -> {
                    appendDatagrams(case.wires)
                    append("      \"result\": \"${case.expectedError.name}\"\n")
                }

                is EncodeErrorCase -> {
                    append("      \"encodeField\": \"${case.field}\",\n")
                    append("      \"encodeValue\": \"${case.value}\",\n")
                    append("      \"result\": \"FIELD_OUT_OF_RANGE\"\n")
                }
            }
            append("    }")
            append(if (index < cases.lastIndex) ",\n" else "\n")
        }
        append("  ]\n")
        append("}\n")
    }

    private fun StringBuilder.appendDatagrams(wires: List<ByteArray>) {
        if (wires.isEmpty()) {
            append("      \"datagrams\": [],\n")
            return
        }
        append("      \"datagrams\": [\n")
        wires.forEachIndexed { index, wire ->
            append("        \"${wire.toHex()}\"")
            append(if (index < wires.lastIndex) ",\n" else "\n")
        }
        append("      ],\n")
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
