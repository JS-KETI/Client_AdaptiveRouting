package dev.jsketi.adaptiverouting.data.probe

/**
 * 능동 경로 프로브용 표준 DNS A-질의 패킷 조립·파싱 (산출물 A §4.2).
 *
 * 프로브는 공용 리졸버(8.8.8.8 / 1.1.1.1)에 A 질의를 UDP로 쏘고 왕복시간(RTT)을 잰다.
 * 여기서는 안드로이드 의존성 없는 순수 바이트 조립/검증만 담당한다(단위 테스트 대상 — 지침 §제약).
 *
 * 요구 수준(지침): "파싱은 트랜잭션 ID 매칭 + RCODE 확인 수준이면 충분".
 * - 조립: 표준 DNS 질의 헤더(12B) + QNAME(라벨열) + QTYPE(A=1) + QCLASS(IN=1).
 * - 매칭: 응답의 트랜잭션 ID가 질의 ID와 같은지, QR 비트(응답)와 RCODE(0=NOERROR)만 확인.
 *
 * 트랜잭션 ID는 seq 하위 16비트를 사용한다(지침) — 지연·중복 응답을 seq로 매칭하기 위함.
 *
 * DNS 헤더 포맷(RFC 1035 §4.1.1):
 * ```
 *   0  1  2  3  4  5  6  7  8  9 10 11 12 13 14 15
 * +--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+
 * |                      ID                       |
 * +--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+
 * |QR|   Opcode  |AA|TC|RD|RA|   Z    |   RCODE   |
 * +--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+
 * |                    QDCOUNT                     |
 * +--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+
 * |                    ANCOUNT                     |
 * +--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+
 * |                    NSCOUNT                     |
 * +--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+
 * |                    ARCOUNT                     |
 * +--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+--+
 * ```
 */
object DnsProbePacket {

    /** DNS 헤더 고정 길이(바이트). */
    const val HEADER_LEN = 12

    /** QTYPE A 레코드. */
    private const val QTYPE_A = 1
    /** QCLASS IN. */
    private const val QCLASS_IN = 1

    /**
     * seq → 트랜잭션 ID(하위 16비트). 조립·매칭 양쪽에서 동일하게 사용.
     */
    fun transactionId(seq: Long): Int = (seq and 0xFFFF).toInt()

    /**
     * 표준 DNS A-질의 패킷을 조립한다.
     *
     * @param qname   질의명(예: "connectivitycheck.gstatic.com"). ASCII 라벨만 가정.
     * @param seq     프로브 시퀀스 — 트랜잭션 ID(하위 16비트)로 사용.
     * @param recursionDesired RD 비트(기본 true — 공용 리졸버가 재귀 해석).
     * @return UDP 페이로드 바이트 배열(수십 바이트).
     */
    fun buildQuery(qname: String, seq: Long, recursionDesired: Boolean = true): ByteArray {
        val id = transactionId(seq)
        val qnameBytes = encodeQName(qname)
        // 헤더(12) + QNAME + QTYPE(2) + QCLASS(2)
        val out = ByteArray(HEADER_LEN + qnameBytes.size + 4)
        var i = 0
        // ID
        out[i++] = (id ushr 8).toByte()
        out[i++] = (id and 0xFF).toByte()
        // 플래그: QR=0(질의), Opcode=0(QUERY), RD 비트만 옵션
        val flagsHi = if (recursionDesired) 0x01 else 0x00  // RD 는 첫 바이트의 최하위 비트
        out[i++] = flagsHi.toByte()
        out[i++] = 0x00
        // QDCOUNT = 1
        out[i++] = 0x00; out[i++] = 0x01
        // ANCOUNT / NSCOUNT / ARCOUNT = 0
        out[i++] = 0x00; out[i++] = 0x00
        out[i++] = 0x00; out[i++] = 0x00
        out[i++] = 0x00; out[i++] = 0x00
        // QNAME
        System.arraycopy(qnameBytes, 0, out, i, qnameBytes.size)
        i += qnameBytes.size
        // QTYPE = A(1)
        out[i++] = (QTYPE_A ushr 8).toByte(); out[i++] = (QTYPE_A and 0xFF).toByte()
        // QCLASS = IN(1)
        out[i++] = (QCLASS_IN ushr 8).toByte(); out[i] = (QCLASS_IN and 0xFF).toByte()
        return out
    }

    /**
     * 응답 검증 결과. 지침 요구 수준(트랜잭션 ID 매칭 + RCODE 확인)에 맞춘 최소 정보만 담는다.
     *
     * @param matched     응답 ID가 기대 seq의 트랜잭션 ID와 일치하고 QR=1(응답)인가.
     * @param rcode       RCODE(0=NOERROR). matched=false면 의미 없음(-1).
     * @param transactionId 응답에서 읽은 트랜잭션 ID(디버그·로깅용).
     */
    data class ParseResult(
        val matched: Boolean,
        val rcode: Int,
        val transactionId: Int,
    ) {
        /** 프로브 성공으로 집계할 응답인가(매칭 + NOERROR). */
        val isValidResponse: Boolean get() = matched && rcode == RCODE_NOERROR
    }

    /**
     * DNS 응답을 파싱한다 — 트랜잭션 ID 매칭 + QR/RCODE 확인 수준(지침).
     *
     * A 레코드 주소나 앤서 섹션은 파싱하지 않는다(도달성만 관심). 짧은/손상 패킷은 matched=false.
     *
     * @param data        수신 바이트.
     * @param length      유효 길이(DatagramPacket.length).
     * @param expectedSeq 이 응답이 대응해야 할 프로브 seq.
     */
    fun parseResponse(data: ByteArray, length: Int, expectedSeq: Long): ParseResult {
        if (length < HEADER_LEN) return ParseResult(false, -1, -1)
        val id = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        val flagsHi = data[2].toInt() and 0xFF
        val flagsLo = data[3].toInt() and 0xFF
        val qr = (flagsHi ushr 7) and 0x01         // 1 = 응답
        val rcode = flagsLo and 0x0F
        val expectedId = transactionId(expectedSeq)
        val matched = (qr == 1) && (id == expectedId)
        return ParseResult(matched = matched, rcode = rcode, transactionId = id)
    }

    /**
     * 도메인명을 DNS QNAME(라벨열)으로 인코딩한다: 각 라벨 앞에 1바이트 길이, 끝에 0바이트 루트.
     * 예: "a.b" → [1,'a',1,'b',0]. 빈 라벨(연속 점)·과길이(>63) 라벨은 거른다.
     */
    private fun encodeQName(qname: String): ByteArray {
        val labels = qname.split('.').filter { it.isNotEmpty() }
        // 각 라벨: 길이(1) + 바이트, 끝에 루트 0
        var size = 1
        for (l in labels) size += 1 + l.length
        val out = ByteArray(size)
        var i = 0
        for (l in labels) {
            val bytes = l.toByteArray(Charsets.US_ASCII)
            require(bytes.size in 1..63) { "DNS label out of range: $l" }
            out[i++] = bytes.size.toByte()
            System.arraycopy(bytes, 0, out, i, bytes.size)
            i += bytes.size
        }
        out[i] = 0  // 루트 라벨
        return out
    }

    const val RCODE_NOERROR = 0
}
