package dev.jsketi.adaptiverouting.data.bonding.protocol

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * PROBE(36B)·DELIVERY_REPORT(60B) semantic payload golden vector의 생성기이자
 * Kotlin(oracle) 검증. envelope vector와 별개로 payload 내부 field layout·
 * 오류 우선순위(길이 → version → kind/direction → leg → reserved/status)를 고정한다.
 *
 * 같은 JSON이 두 저장소에 커밋된다.
 * - 이 저장소: `app/src/test/resources/bonding/bond_semantic_golden_v1.json`
 * - adaptive-routing-bond: `proto/test-vectors/bond_semantic_golden_v1.json`
 */
class BondSemanticGoldenVectorTest {

    @Test
    fun `모든 vector가 Kotlin semantic codec 동작과 일치한다`() {
        BondSemanticGoldenVectors.cases.forEach { case ->
            when (case) {
                is BondSemanticGoldenVectors.ProbeOk -> {
                    val decoded = BondProbeCodec.decode(case.bytes)
                    assertEquals("probe decode mismatch: ${case.name}", case.payload, decoded)
                    assertArrayEquals(
                        "probe encode mismatch: ${case.name}",
                        case.bytes,
                        BondProbeCodec.encode(case.payload),
                    )
                }

                is BondSemanticGoldenVectors.ReportOk -> {
                    val decoded = BondDeliveryReportCodec.decode(case.bytes)
                    assertEquals("report field mismatch: ${case.name}", case.payload.direction, decoded.direction)
                    assertEquals(case.payload.observedLeg, decoded.observedLeg)
                    assertEquals(case.payload.statusFlags, decoded.statusFlags)
                    assertEquals(case.payload.healthEpoch, decoded.healthEpoch)
                    assertEquals(case.payload.observedGeneration, decoded.observedGeneration)
                    assertEquals(case.payload.observedProbeId, decoded.observedProbeId)
                    assertEquals(case.payload.largestDeliveredDataId, decoded.largestDeliveredDataId)
                    assertEquals(case.payload.receiverTimestampUs, decoded.receiverTimestampUs)
                    assertArrayEquals(case.payload.deliveryBitmap, decoded.deliveryBitmap)
                    assertArrayEquals(
                        "report encode mismatch: ${case.name}",
                        case.bytes,
                        BondDeliveryReportCodec.encode(case.payload),
                    )
                }

                is BondSemanticGoldenVectors.ProbeError -> {
                    val thrown = assertThrows(BondSemanticException::class.java) {
                        BondProbeCodec.decode(case.bytes)
                    }
                    assertEquals("probe error mismatch: ${case.name}", case.expectedError, thrown.error)
                }

                is BondSemanticGoldenVectors.ReportError -> {
                    val thrown = assertThrows(BondSemanticException::class.java) {
                        BondDeliveryReportCodec.decode(case.bytes)
                    }
                    assertEquals("report error mismatch: ${case.name}", case.expectedError, thrown.error)
                }
            }
        }
    }

    @Test
    fun `vector 이름은 유일하다`() {
        val names = BondSemanticGoldenVectors.cases.map { it.name }
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun `커밋된 semantic 리소스가 generator 출력과 동일하다`() {
        val rendered = BondSemanticGoldenVectors.renderJson()
        val generated = File(System.getProperty("java.io.tmpdir"), "bond_semantic_golden_v1.json")
        generated.writeText(rendered)

        val resource = javaClass.classLoader?.getResourceAsStream(RESOURCE_PATH)
        assertNotNull(
            "리소스 $RESOURCE_PATH 가 없다. 생성 파일을 두 저장소에 복사하라: ${generated.absolutePath}",
            resource,
        )
        val committed = resource!!.use { it.readBytes().decodeToString() }
        assertEquals(
            "semantic golden drift. 의도된 변경이면 ${generated.absolutePath} 를 " +
                "이 리소스와 adaptive-routing-bond/proto/test-vectors/ 에 함께 복사하고 " +
                "cross-repo manifest의 SHA도 갱신하라.",
            rendered.normalizeEol(),
            committed.normalizeEol(),
        )
    }

    private fun String.normalizeEol(): String = replace("\r\n", "\n")

    private companion object {
        const val RESOURCE_PATH = "bonding/bond_semantic_golden_v1.json"
    }
}

/** semantic payload 케이스 정의와 canonical JSON 직렬화. 테스트 전용. */
internal object BondSemanticGoldenVectors {

    sealed interface Case {
        val name: String
        val description: String
        val bytes: ByteArray
    }

    class ProbeOk(
        override val name: String,
        override val description: String,
        val payload: BondProbePayload,
    ) : Case {
        override val bytes: ByteArray = BondProbeCodec.encode(payload)
    }

    class ProbeError(
        override val name: String,
        override val description: String,
        override val bytes: ByteArray,
        val expectedError: BondSemanticError,
    ) : Case

    class ReportOk(
        override val name: String,
        override val description: String,
        val payload: BondDeliveryReportPayload,
    ) : Case {
        override val bytes: ByteArray = BondDeliveryReportCodec.encode(payload)
    }

    class ReportError(
        override val name: String,
        override val description: String,
        override val bytes: ByteArray,
        val expectedError: BondSemanticError,
    ) : Case

    val cases: List<Case> by lazy { buildCases() }

    private fun buildCases(): List<Case> {
        val probe = BondProbePayload(
            kind = BondProbeKind.REQUEST,
            healthEpoch = 5uL,
            legGeneration = 2uL,
            senderTimestampUs = 1_000uL,
            echoProbeId = 7uL,
        )
        val probeWire = BondProbeCodec.encode(probe)

        val report = BondDeliveryReportPayload(
            direction = BondReportDirection.UPLINK_DELIVERY,
            observedLeg = BondReportLeg.WIFI,
            statusFlags = 0,
            healthEpoch = 5uL,
            observedGeneration = 2uL,
            observedProbeId = 9uL,
            largestDeliveredDataId = 100uL,
            deliveryBitmap = bitmap(0 to 0x01),
            receiverTimestampUs = 2_000uL,
        )
        val reportWire = BondDeliveryReportCodec.encode(report)

        return listOf(
            // ---- PROBE 유효 ----
            ProbeOk("probe_request_minimal", "REQUEST with small field values", probe),
            ProbeOk(
                "probe_response_echo",
                "RESPONSE echoes probe id and epoch with its own timestamp",
                probe.copy(kind = BondProbeKind.RESPONSE, senderTimestampUs = 2_000uL),
            ),
            ProbeOk(
                "probe_max_unsigned",
                "every u64 field at its maximum",
                BondProbePayload(
                    kind = BondProbeKind.RESPONSE,
                    healthEpoch = ULong.MAX_VALUE,
                    legGeneration = ULong.MAX_VALUE,
                    senderTimestampUs = ULong.MAX_VALUE,
                    echoProbeId = ULong.MAX_VALUE,
                ),
            ),
            ProbeOk(
                "probe_zero_fields",
                "all-zero u64 fields are valid",
                BondProbePayload(BondProbeKind.REQUEST, 0uL, 0uL, 0uL, 0uL),
            ),
            // ---- PROBE 거부 ----
            ProbeError(
                "probe_truncated_35",
                "one byte short of the fixed probe size",
                probeWire.copyOf(35),
                BondSemanticError.TRUNCATED_PAYLOAD,
            ),
            ProbeError(
                "probe_truncated_beats_version",
                "length is checked before version",
                probeWire.copyOf(35).also { it[0] = 9 },
                BondSemanticError.TRUNCATED_PAYLOAD,
            ),
            ProbeError(
                "probe_oversized_37",
                "one trailing byte beyond the fixed probe size",
                probeWire + byteArrayOf(0),
                BondSemanticError.OVERSIZED_PAYLOAD,
            ),
            ProbeError(
                "probe_version_0",
                "probe version 0 is unsupported",
                probeWire.mutate(0, 0),
                BondSemanticError.UNSUPPORTED_PAYLOAD_VERSION,
            ),
            ProbeError(
                "probe_version_beats_kind",
                "version is checked before kind",
                probeWire.mutate(0, 2).mutate(1, 0),
                BondSemanticError.UNSUPPORTED_PAYLOAD_VERSION,
            ),
            ProbeError(
                "probe_kind_0",
                "probe kind 0 is unassigned",
                probeWire.mutate(1, 0),
                BondSemanticError.UNKNOWN_KIND,
            ),
            ProbeError(
                "probe_kind_3",
                "probe kind 3 is unassigned",
                probeWire.mutate(1, 3),
                BondSemanticError.UNKNOWN_KIND,
            ),
            ProbeError(
                "probe_reserved_nonzero",
                "reserved0 must decode as zero",
                probeWire.mutate(3, 1),
                BondSemanticError.NON_ZERO_RESERVED_FIELD,
            ),
            ProbeError(
                "probe_kind_beats_reserved",
                "bad kind + nonzero reserved → kind first",
                probeWire.mutate(1, 0).mutate(3, 1),
                BondSemanticError.UNKNOWN_KIND,
            ),
            // ---- DELIVERY_REPORT 유효 ----
            ReportOk("report_uplink_minimal", "uplink report with largest-1 delivered", report),
            ReportOk(
                "report_downlink_bitmap_pattern",
                "bitmap bit0 covers largest-1 and bit127 covers largest-128",
                report.copy(
                    direction = BondReportDirection.DOWNLINK_DELIVERY,
                    observedLeg = BondReportLeg.CELLULAR,
                    largestDeliveredDataId = 1_000uL,
                    deliveryBitmap = bitmap(0 to 0xFF, 15 to 0x80),
                ),
            ),
            ReportOk(
                "report_backpressure_flag",
                "TUN_BACKPRESSURE is the only assigned status flag",
                report.copy(statusFlags = BondReportStatusFlags.TUN_BACKPRESSURE),
            ),
            ReportOk(
                "report_max_unsigned",
                "every u64 field at its maximum with a full bitmap",
                BondDeliveryReportPayload(
                    direction = BondReportDirection.DOWNLINK_DELIVERY,
                    observedLeg = BondReportLeg.CELLULAR,
                    statusFlags = BondReportStatusFlags.TUN_BACKPRESSURE,
                    healthEpoch = ULong.MAX_VALUE,
                    observedGeneration = ULong.MAX_VALUE,
                    observedProbeId = ULong.MAX_VALUE,
                    largestDeliveredDataId = ULong.MAX_VALUE,
                    deliveryBitmap = ByteArray(16) { 0xFF.toByte() },
                    receiverTimestampUs = ULong.MAX_VALUE,
                ),
            ),
            ReportOk(
                "report_probe_id_zero",
                "observed_probe_id 0 means no probe was observed",
                report.copy(observedProbeId = 0uL),
            ),
            // ---- DELIVERY_REPORT 거부 ----
            ReportError(
                "report_truncated_59",
                "one byte short of the fixed report size",
                reportWire.copyOf(59),
                BondSemanticError.TRUNCATED_PAYLOAD,
            ),
            ReportError(
                "report_oversized_61",
                "one trailing byte beyond the fixed report size",
                reportWire + byteArrayOf(0),
                BondSemanticError.OVERSIZED_PAYLOAD,
            ),
            ReportError(
                "report_version_2",
                "report version 2 is unsupported",
                reportWire.mutate(0, 2),
                BondSemanticError.UNSUPPORTED_PAYLOAD_VERSION,
            ),
            ReportError(
                "report_direction_0",
                "direction 0 is unassigned",
                reportWire.mutate(1, 0),
                BondSemanticError.UNKNOWN_DIRECTION,
            ),
            ReportError(
                "report_direction_3",
                "direction 3 is unassigned",
                reportWire.mutate(1, 3),
                BondSemanticError.UNKNOWN_DIRECTION,
            ),
            ReportError(
                "report_direction_beats_leg",
                "direction is checked before observed_leg",
                reportWire.mutate(1, 0).mutate(2, 0),
                BondSemanticError.UNKNOWN_DIRECTION,
            ),
            ReportError(
                "report_leg_0",
                "observed_leg 0 is unassigned",
                reportWire.mutate(2, 0),
                BondSemanticError.UNKNOWN_LEG,
            ),
            ReportError(
                "report_leg_3",
                "observed_leg 3 is unassigned",
                reportWire.mutate(2, 3),
                BondSemanticError.UNKNOWN_LEG,
            ),
            ReportError(
                "report_status_unknown_bit7",
                "status flag bit7 is unassigned",
                reportWire.mutate(3, 0x80),
                BondSemanticError.UNKNOWN_STATUS_FLAGS,
            ),
            // ---- §20 canonical bitmap ----
            ReportOk(
                "report_largest_zero_empty_bitmap",
                "largest 0 requires an all-zero bitmap",
                report.copy(largestDeliveredDataId = 0uL, deliveryBitmap = bitmap()),
            ),
            ReportError(
                "report_largest_zero_with_set_bit",
                "a set bit with largest 0 points before the first packet",
                reportWire.mutateU64(28, 0uL), // largest→0, bitmap byte0=0x01 남음
                BondSemanticError.NON_CANONICAL_BITMAP,
            ),
            ReportError(
                "report_bit_beyond_largest",
                "bits at index >= largest must be zero",
                // downlink base: largest 1000, byte0=0xFF. largest를 3으로 낮추면 bit3..7 무효.
                report.copy(
                    direction = BondReportDirection.DOWNLINK_DELIVERY,
                    observedLeg = BondReportLeg.CELLULAR,
                    largestDeliveredDataId = 1_000uL,
                    deliveryBitmap = bitmap(0 to 0xFF),
                ).let { BondDeliveryReportCodec.encode(it) }.mutateU64(28, 3uL),
                BondSemanticError.NON_CANONICAL_BITMAP,
            ),
            // ---- §19 오류 우선순위 복합 ----
            ReportError(
                "report_oversized_beats_version",
                "length is checked before version",
                (reportWire + byteArrayOf(0)).mutate(0, 9),
                BondSemanticError.OVERSIZED_PAYLOAD,
            ),
            ReportError(
                "report_direction_beats_leg_combo",
                "bad direction + bad leg → direction first",
                reportWire.mutate(1, 9).mutate(2, 9),
                BondSemanticError.UNKNOWN_DIRECTION,
            ),
            ReportError(
                "report_leg_beats_status",
                "bad leg + unknown status flags → leg first",
                reportWire.mutate(2, 0).mutate(3, 0x80),
                BondSemanticError.UNKNOWN_LEG,
            ),
        )
    }

    private fun bitmap(vararg bytes: Pair<Int, Int>): ByteArray =
        ByteArray(BondDeliveryReportCodec.BITMAP_SIZE).also { array ->
            bytes.forEach { (index, value) -> array[index] = value.toByte() }
        }

    private fun ByteArray.mutate(offset: Int, value: Int): ByteArray =
        copyOf().also { it[offset] = value.toByte() }

    private fun ByteArray.mutateU64(offset: Int, value: ULong): ByteArray =
        copyOf().also {
            for (i in 0 until 8) {
                it[offset + i] = ((value shr (8 * (7 - i))) and 0xFFuL).toByte()
            }
        }

    // ---- canonical JSON 직렬화 ----

    fun renderJson(): String = buildString {
        append("{\n")
        append("  \"format\": \"ar-bond1-semantic-golden\",\n")
        append("  \"version\": 1,\n")
        append("  \"generator\": \"Client_AdaptiveRouting BondSemanticGoldenVectors (Kotlin oracle)\",\n")
        append("  \"vectors\": [\n")
        cases.forEachIndexed { index, case ->
            append("    {\n")
            append("      \"name\": \"${case.name}\",\n")
            append("      \"description\": \"${case.description}\",\n")
            when (case) {
                is ProbeOk -> {
                    append("      \"payload\": \"PROBE\",\n")
                    append("      \"hex\": \"${case.bytes.toHex()}\",\n")
                    append("      \"result\": \"OK\",\n")
                    append("      \"probe\": {\n")
                    append("        \"kind\": \"${case.payload.kind.name}\",\n")
                    append("        \"healthEpoch\": \"${case.payload.healthEpoch}\",\n")
                    append("        \"legGeneration\": \"${case.payload.legGeneration}\",\n")
                    append("        \"senderTimestampUs\": \"${case.payload.senderTimestampUs}\",\n")
                    append("        \"echoProbeId\": \"${case.payload.echoProbeId}\"\n")
                    append("      }\n")
                }

                is ReportOk -> {
                    append("      \"payload\": \"DELIVERY_REPORT\",\n")
                    append("      \"hex\": \"${case.bytes.toHex()}\",\n")
                    append("      \"result\": \"OK\",\n")
                    append("      \"report\": {\n")
                    append("        \"direction\": \"${case.payload.direction.name}\",\n")
                    append("        \"observedLeg\": \"${case.payload.observedLeg.name}\",\n")
                    append("        \"statusFlags\": ${case.payload.statusFlags},\n")
                    append("        \"healthEpoch\": \"${case.payload.healthEpoch}\",\n")
                    append("        \"observedGeneration\": \"${case.payload.observedGeneration}\",\n")
                    append("        \"observedProbeId\": \"${case.payload.observedProbeId}\",\n")
                    append("        \"largestDeliveredDataId\": \"${case.payload.largestDeliveredDataId}\",\n")
                    append("        \"deliveryBitmapHex\": \"${case.payload.deliveryBitmap.toHex()}\",\n")
                    append("        \"receiverTimestampUs\": \"${case.payload.receiverTimestampUs}\"\n")
                    append("      }\n")
                }

                is ProbeError -> {
                    append("      \"payload\": \"PROBE\",\n")
                    append("      \"hex\": \"${case.bytes.toHex()}\",\n")
                    append("      \"result\": \"${case.expectedError.name}\"\n")
                }

                is ReportError -> {
                    append("      \"payload\": \"DELIVERY_REPORT\",\n")
                    append("      \"hex\": \"${case.bytes.toHex()}\",\n")
                    append("      \"result\": \"${case.expectedError.name}\"\n")
                }
            }
            append("    }")
            append(if (index < cases.lastIndex) ",\n" else "\n")
        }
        append("  ]\n")
        append("}\n")
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
