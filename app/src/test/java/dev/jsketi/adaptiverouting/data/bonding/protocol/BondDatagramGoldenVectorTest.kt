package dev.jsketi.adaptiverouting.data.bonding.protocol

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * ar-bond/1 datagram golden vector의 생성기이자 Kotlin(oracle) 검증.
 *
 * 같은 JSON 파일이 두 저장소에 커밋된다.
 * - 이 저장소: `app/src/test/resources/bonding/bond_datagram_golden_v1.json`
 * - adaptive-routing-bond: `proto/test-vectors/bond_datagram_golden_v1.json`
 *
 * Rust `bond-protocol`이 동일 파일로 encode/decode/오류 코드를 검증하므로,
 * 한쪽 저장소만 protocol을 바꾸는 commit을 만들면 이 테스트가 drift를 잡는다.
 * vector를 의도적으로 바꿀 때는 이 생성기를 수정하고, 실패 메시지가 알려주는
 * 생성 파일을 두 저장소 모두에 복사한다.
 */
class BondDatagramGoldenVectorTest {

    @Test
    fun `모든 vector가 Kotlin codec 동작과 일치한다`() {
        BondDatagramGoldenVectors.cases.forEach { case ->
            if (case.expectedError == null) {
                val expected = requireNotNull(case.datagram) { "OK case needs a datagram: ${case.name}" }
                val decoded = BondDatagramCodec.decode(case.bytes)
                assertEquals("decode header mismatch: ${case.name}", expected.header, decoded.header)
                assertArrayEquals("decode payload mismatch: ${case.name}", expected.payload, decoded.payload)
                assertArrayEquals(
                    "encode mismatch: ${case.name}",
                    case.bytes,
                    BondDatagramCodec.encode(expected),
                )
            } else {
                assertNull("error case must not carry a datagram: ${case.name}", case.datagram)
                val thrown = assertThrows(BondProtocolException::class.java) {
                    BondDatagramCodec.decode(case.bytes)
                }
                assertEquals("error mismatch: ${case.name}", case.expectedError, thrown.error)
            }
        }
    }

    @Test
    fun `vector 이름은 유일하다`() {
        val names = BondDatagramGoldenVectors.cases.map { it.name }
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun `커밋된 golden vector 리소스가 generator 출력과 동일하다`() {
        val rendered = BondDatagramGoldenVectors.renderJson()
        val generated = File(System.getProperty("java.io.tmpdir"), "bond_datagram_golden_v1.json")
        generated.writeText(rendered)

        val resource = javaClass.classLoader?.getResourceAsStream(RESOURCE_PATH)
        assertNotNull(
            "리소스 $RESOURCE_PATH 가 없다. 생성 파일을 두 저장소에 복사하라: ${generated.absolutePath}",
            resource,
        )
        val committed = resource!!.use { it.readBytes().decodeToString() }
        assertEquals(
            "golden vector drift. 의도된 변경이면 ${generated.absolutePath} 를 " +
                "이 리소스와 adaptive-routing-bond/proto/test-vectors/ 에 함께 복사하라.",
            rendered.normalizeEol(),
            committed.normalizeEol(),
        )
    }

    private fun String.normalizeEol(): String = replace("\r\n", "\n")

    private companion object {
        const val RESOURCE_PATH = "bonding/bond_datagram_golden_v1.json"
    }
}

/** 케이스 정의와 canonical JSON 직렬화. 테스트 전용. */
internal object BondDatagramGoldenVectors {

    class GoldenCase(
        val name: String,
        val description: String,
        val bytes: ByteArray,
        val expectedError: BondProtocolError?,
        val datagram: BondDatagram?,
    )

    val cases: List<GoldenCase> by lazy { buildCases() }

    private fun ok(name: String, description: String, datagram: BondDatagram): GoldenCase =
        GoldenCase(name, description, BondDatagramCodec.encode(datagram), null, datagram)

    private fun bad(
        name: String,
        description: String,
        bytes: ByteArray,
        error: BondProtocolError,
    ): GoldenCase = GoldenCase(name, description, bytes, error, null)

    private fun buildCases(): List<GoldenCase> {
        val minimal = data(payload = byteArrayOf(0x01))
        val pair = data(payload = byteArrayOf(0x01, 0x02))
        val layoutPin = data(
            flags = BondDatagramFlags.DUPLICATE or BondDatagramFlags.PRIORITY,
            tunnelId = 0x89AB_CDEFL,
            packetId = 0x0123_4567_89AB_CDEFuL,
            flowId = 0xFEDC_BA98_7654_3210uL,
            flowSeq = 0x1020_3040L,
            mtuEpoch = 0x5060,
            payload = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte()),
        )
        val fragFirst = fragment(index = 0, offset = 0, payload = bytes(4, 0x10))
        val fragMiddle = fragment(index = 1, offset = 4, payload = bytes(4, 0x20))
        val minimalWire = BondDatagramCodec.encode(minimal)
        val layoutWire = BondDatagramCodec.encode(layoutPin)
        val probe = control(BondDatagramType.PROBE, byteArrayOf(0x04, 0x05))
        val probeWire = BondDatagramCodec.encode(probe)

        return listOf(
            // ---- 유효 사례 ----
            ok("data_minimal", "smallest canonical DATA, 1-byte payload", minimal),
            ok("data_pair", "canonical DATA with 2-byte payload", pair),
            ok(
                "data_wire_layout_pin",
                "pins the exact 40-byte big-endian layout used by the Kotlin unit test",
                layoutPin,
            ),
            ok(
                "data_max_unsigned",
                "every unsigned field at its maximum wire value",
                data(
                    flags = BondDatagramFlags.DUPLICATE or BondDatagramFlags.PRIORITY,
                    tunnelId = 0xFFFF_FFFFL,
                    packetId = ULong.MAX_VALUE,
                    flowId = ULong.MAX_VALUE,
                    flowSeq = 0xFFFF_FFFFL,
                    mtuEpoch = 0xFFFF,
                    payload = byteArrayOf(0x80.toByte(), 0x00, 0x7F),
                ),
            ),
            ok("data_empty_payload", "zero-length inner packet is canonical", data(payload = ByteArray(0))),
            ok("data_priority_flag", "PRIORITY flag alone", data(flags = BondDatagramFlags.PRIORITY)),
            ok("data_duplicate_flag", "DUPLICATE flag alone", data(flags = BondDatagramFlags.DUPLICATE)),
            ok("frag_first", "fragment 0/3 of a 10-byte inner packet", fragFirst),
            ok("frag_middle", "fragment 1/3 of a 10-byte inner packet", fragMiddle),
            ok("frag_last", "fragment 2/3 of a 10-byte inner packet", fragment(index = 2, offset = 8, payload = bytes(2, 0x30))),
            ok(
                "frag_max_count",
                "last fragment with the maximum fragment count 16",
                BondDatagram(
                    header = BondDatagramHeader(
                        type = BondDatagramType.DATA,
                        flags = BondDatagramFlags.FRAGMENT,
                        tunnelId = 7,
                        packetId = 11uL,
                        flowId = 13uL,
                        flowSeq = 17,
                        mtuEpoch = 2,
                        fragOffset = 15,
                        fragLen = 1,
                        innerTotal = 16,
                        fragIndex = 15,
                        fragCount = 16,
                    ),
                    payload = byteArrayOf(0x77),
                ),
            ),
            ok("probe_canonical", "PROBE with canonical zeroed flow/MTU fields", probe),
            ok(
                "probe_36b_payload",
                "PROBE carrying the PROPOSED 36-byte payload size (payload bytes opaque here)",
                control(BondDatagramType.PROBE, ByteArray(36) { it.toByte() }),
            ),
            ok(
                "report_canonical",
                "DELIVERY_REPORT with canonical zeroed flow/MTU fields",
                control(BondDatagramType.DELIVERY_REPORT, byteArrayOf(0x06, 0x07, 0x08, 0x09), flags = 0),
            ),
            ok(
                "report_60b_payload",
                "DELIVERY_REPORT carrying the PROPOSED 60-byte payload size",
                control(BondDatagramType.DELIVERY_REPORT, ByteArray(60) { it.toByte() }, flags = 0),
            ),

            // ---- 거부 사례 ----
            bad("truncated_empty", "0 bytes", ByteArray(0), BondProtocolError.TRUNCATED_HEADER),
            bad("truncated_39", "one byte short of the fixed header", ByteArray(39), BondProtocolError.TRUNCATED_HEADER),
            bad("bad_version_2", "version 2 is not supported", minimalWire.mutate(0, 2), BondProtocolError.UNSUPPORTED_VERSION),
            bad(
                "version_checked_before_type",
                "version 2 with unknown type 0 must report UNSUPPORTED_VERSION",
                minimalWire.mutate(0, 2).mutate(1, 0),
                BondProtocolError.UNSUPPORTED_VERSION,
            ),
            bad("unknown_type_0", "type 0 is unassigned", minimalWire.mutate(1, 0), BondProtocolError.UNKNOWN_TYPE),
            bad("unknown_type_99", "type 99 is unassigned", minimalWire.mutate(1, 99), BondProtocolError.UNKNOWN_TYPE),
            bad(
                "type_checked_before_flags",
                "unknown type with unknown flag must report UNKNOWN_TYPE",
                minimalWire.mutate(1, 99).mutate(2, 0x80),
                BondProtocolError.UNKNOWN_TYPE,
            ),
            bad("unknown_flag_bit15", "flag bit 15 is unassigned", minimalWire.mutate(2, 0x80), BondProtocolError.UNKNOWN_FLAGS),
            bad("unknown_flag_bit3", "flag bit 3 is unassigned", minimalWire.mutate(3, 0x08), BondProtocolError.UNKNOWN_FLAGS),
            bad("reserved_nonzero", "reserved must decode as zero", minimalWire.mutate(39, 1), BondProtocolError.NON_ZERO_RESERVED),
            bad(
                "length_mismatch_extra",
                "trailing bytes beyond frag_len",
                layoutWire + byteArrayOf(0, 0, 0, 0),
                BondProtocolError.LENGTH_MISMATCH,
            ),
            bad(
                "length_mismatch_short_payload",
                "payload one byte shorter than frag_len",
                layoutWire.copyOf(layoutWire.size - 1),
                BondProtocolError.LENGTH_MISMATCH,
            ),
            bad("frag_count_zero", "frag_count 0 is invalid", minimalWire.mutate(37, 0), BondProtocolError.INVALID_FRAGMENT),
            bad("frag_count_17", "frag_count 17 exceeds the maximum 16", minimalWire.mutate(37, 17), BondProtocolError.INVALID_FRAGMENT),
            bad("frag_index_ge_count", "frag_index must be below frag_count", minimalWire.mutate(36, 1), BondProtocolError.INVALID_FRAGMENT),
            bad(
                "frag_end_exceeds_total",
                "offset 4 + len 4 exceeds mutated inner_total 7",
                BondDatagramCodec.encode(fragMiddle).mutate(34, 0).mutate(35, 7),
                BondProtocolError.INVALID_FRAGMENT,
            ),
            bad(
                "unfrag_offset_nonzero",
                "offset 1 on an unfragmented datagram overruns inner_total",
                minimalWire.mutate(31, 1),
                BondProtocolError.INVALID_FRAGMENT,
            ),
            bad(
                "unfrag_inner_total_bigger",
                "inner_total larger than the single fragment is non-canonical",
                BondDatagramCodec.encode(pair).mutate(35, 3),
                BondProtocolError.NON_CANONICAL_FIELDS,
            ),
            bad(
                "unfrag_with_fragment_flag",
                "FRAGMENT flag with frag_count 1 is non-canonical",
                minimalWire.mutate(3, BondDatagramFlags.FRAGMENT),
                BondProtocolError.NON_CANONICAL_FIELDS,
            ),
            bad(
                "frag_without_flag",
                "frag_count above 1 without the FRAGMENT flag",
                BondDatagramCodec.encode(fragFirst).mutate(3, 0),
                BondProtocolError.NON_CANONICAL_FIELDS,
            ),
            bad(
                "frag_empty_payload",
                "fragmented datagram with a zero-length fragment",
                BondDatagramCodec.encode(fragFirst).copyOf(BondDatagramCodec.HEADER_SIZE).mutate(33, 0),
                BondProtocolError.INVALID_FRAGMENT,
            ),
            bad(
                "probe_with_flow_id",
                "PROBE must zero flow_id",
                probeWire.mutate(23, 1),
                BondProtocolError.NON_CANONICAL_FIELDS,
            ),
            bad(
                "probe_with_flow_seq",
                "PROBE must zero flow_seq",
                probeWire.mutate(27, 1),
                BondProtocolError.NON_CANONICAL_FIELDS,
            ),
            bad(
                "probe_with_mtu_epoch",
                "PROBE must zero mtu_epoch",
                probeWire.mutate(29, 1),
                BondProtocolError.NON_CANONICAL_FIELDS,
            ),
            bad(
                "report_fragmented",
                "a well-formed fragment envelope is still rejected for non-DATA types",
                BondDatagramCodec.encode(
                    data(
                        flags = BondDatagramFlags.FRAGMENT,
                        flowId = 0uL,
                        flowSeq = 0L,
                        mtuEpoch = 0,
                        fragOffset = 0,
                        fragLen = 1,
                        innerTotal = 2,
                        fragIndex = 0,
                        fragCount = 2,
                        payload = byteArrayOf(0xAB.toByte()),
                    ),
                ).mutate(1, BondDatagramType.DELIVERY_REPORT.wireValue),
                BondProtocolError.NON_CANONICAL_FIELDS,
            ),
        )
    }

    // ---- 케이스 구성 도우미 ----

    private fun data(
        flags: Int = 0,
        tunnelId: Long = 7,
        packetId: ULong = 11uL,
        flowId: ULong = 13uL,
        flowSeq: Long = 17,
        mtuEpoch: Int = 2,
        fragOffset: Int = 0,
        fragLen: Int = -1,
        innerTotal: Int = -1,
        fragIndex: Int = 0,
        fragCount: Int = 1,
        payload: ByteArray = byteArrayOf(0x01),
    ): BondDatagram = BondDatagram(
        header = BondDatagramHeader(
            type = BondDatagramType.DATA,
            flags = flags,
            tunnelId = tunnelId,
            packetId = packetId,
            flowId = flowId,
            flowSeq = flowSeq,
            mtuEpoch = mtuEpoch,
            fragOffset = fragOffset,
            fragLen = if (fragLen >= 0) fragLen else payload.size,
            innerTotal = if (innerTotal >= 0) innerTotal else payload.size,
            fragIndex = fragIndex,
            fragCount = fragCount,
        ),
        payload = payload,
    )

    private fun fragment(index: Int, offset: Int, payload: ByteArray): BondDatagram = data(
        flags = BondDatagramFlags.FRAGMENT,
        fragOffset = offset,
        fragLen = payload.size,
        innerTotal = 10,
        fragIndex = index,
        fragCount = 3,
        payload = payload,
    )

    private fun control(
        type: BondDatagramType,
        payload: ByteArray,
        flags: Int = BondDatagramFlags.PRIORITY,
    ): BondDatagram = BondDatagram(
        header = BondDatagramHeader(
            type = type,
            flags = flags,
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

    private fun bytes(size: Int, base: Int): ByteArray = ByteArray(size) { (base + it).toByte() }

    private fun ByteArray.mutate(offset: Int, value: Int): ByteArray =
        copyOf().also { it[offset] = value.toByte() }

    // ---- canonical JSON 직렬화 (외부 라이브러리 없이 결정적 출력) ----

    fun renderJson(): String = buildString {
        append("{\n")
        append("  \"format\": \"ar-bond1-datagram-golden\",\n")
        append("  \"version\": 1,\n")
        append("  \"generator\": \"Client_AdaptiveRouting BondDatagramGoldenVectors (Kotlin oracle)\",\n")
        append("  \"vectors\": [\n")
        cases.forEachIndexed { index, case ->
            append("    {\n")
            append("      \"name\": \"${case.name}\",\n")
            append("      \"description\": \"${case.description}\",\n")
            append("      \"hex\": \"${case.bytes.toHex()}\",\n")
            if (case.expectedError == null) {
                val datagram = checkNotNull(case.datagram)
                val header = datagram.header
                append("      \"result\": \"OK\",\n")
                append("      \"header\": {\n")
                append("        \"version\": ${header.version},\n")
                append("        \"type\": \"${header.type.name}\",\n")
                append("        \"flags\": ${header.flags},\n")
                append("        \"tunnelId\": ${header.tunnelId},\n")
                append("        \"packetId\": \"${header.packetId}\",\n")
                append("        \"flowId\": \"${header.flowId}\",\n")
                append("        \"flowSeq\": ${header.flowSeq},\n")
                append("        \"mtuEpoch\": ${header.mtuEpoch},\n")
                append("        \"fragOffset\": ${header.fragOffset},\n")
                append("        \"fragLen\": ${header.fragLen},\n")
                append("        \"innerTotal\": ${header.innerTotal},\n")
                append("        \"fragIndex\": ${header.fragIndex},\n")
                append("        \"fragCount\": ${header.fragCount},\n")
                append("        \"reserved\": ${header.reserved}\n")
                append("      },\n")
                append("      \"payloadHex\": \"${datagram.payload.toHex()}\"\n")
            } else {
                append("      \"result\": \"${case.expectedError.name}\"\n")
            }
            append("    }")
            append(if (index < cases.lastIndex) ",\n" else "\n")
        }
        append("  ]\n")
        append("}\n")
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
