package dev.jsketi.adaptiverouting.data.probe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DNS 프로브 패킷 조립/파싱 순수 로직 테스트 (산출물 A §4.2).
 * 지침: DNS 패킷 조립/파싱은 테스트 가치가 높으니 추가.
 */
class DnsProbePacketTest {

    @Test
    fun `transactionId 는 seq 하위 16비트`() {
        assertEquals(0x0000, DnsProbePacket.transactionId(0))
        assertEquals(0x0001, DnsProbePacket.transactionId(1))
        assertEquals(0xFFFF, DnsProbePacket.transactionId(0xFFFF))
        // 상위 비트는 버려짐(하위 16비트만)
        assertEquals(0x0000, DnsProbePacket.transactionId(0x1_0000))
        assertEquals(0x0001, DnsProbePacket.transactionId(0x1_0001))
    }

    @Test
    fun `질의 헤더 필드 조립 검증`() {
        val seq = 0x1234L
        val q = DnsProbePacket.buildQuery("a.bc", seq)
        // ID = 하위 16비트
        assertEquals(0x12, q[0].toInt() and 0xFF)
        assertEquals(0x34, q[1].toInt() and 0xFF)
        // 플래그: QR=0, RD=1 (기본) → 첫 플래그 바이트 0x01
        assertEquals(0x01, q[2].toInt() and 0xFF)
        assertEquals(0x00, q[3].toInt() and 0xFF)
        // QDCOUNT = 1
        assertEquals(0x00, q[4].toInt() and 0xFF)
        assertEquals(0x01, q[5].toInt() and 0xFF)
        // ANCOUNT/NSCOUNT/ARCOUNT = 0
        for (i in 6..11) assertEquals(0x00, q[i].toInt() and 0xFF)
    }

    @Test
    fun `QNAME 라벨 인코딩 검증`() {
        // "a.bc" → [1,'a',2,'b','c',0] 이후 QTYPE(2)+QCLASS(2)
        val q = DnsProbePacket.buildQuery("a.bc", 0)
        val qnameStart = DnsProbePacket.HEADER_LEN
        val expectedQname = byteArrayOf(
            1, 'a'.code.toByte(),
            2, 'b'.code.toByte(), 'c'.code.toByte(),
            0,
        )
        val actualQname = q.copyOfRange(qnameStart, qnameStart + expectedQname.size)
        assertArrayEquals(expectedQname, actualQname)
        // QTYPE = A(1), QCLASS = IN(1)
        val tail = q.copyOfRange(q.size - 4, q.size)
        assertArrayEquals(byteArrayOf(0, 1, 0, 1), tail)
    }

    @Test
    fun `RD false 면 플래그 바이트 0`() {
        val q = DnsProbePacket.buildQuery("x.y", 0, recursionDesired = false)
        assertEquals(0x00, q[2].toInt() and 0xFF)
    }

    @Test
    fun `응답 트랜잭션 ID 매칭 성공 - NOERROR`() {
        val seq = 42L
        // 최소 헤더: ID=42, QR=1 (플래그 상위 0x80), RCODE=0
        val resp = ByteArray(DnsProbePacket.HEADER_LEN)
        resp[0] = 0x00; resp[1] = 42
        resp[2] = 0x80.toByte()  // QR=1
        resp[3] = 0x00           // RCODE=0
        val r = DnsProbePacket.parseResponse(resp, resp.size, seq)
        assertTrue(r.matched)
        assertEquals(DnsProbePacket.RCODE_NOERROR, r.rcode)
        assertTrue(r.isValidResponse)
    }

    @Test
    fun `응답 ID 불일치는 매칭 실패`() {
        val resp = ByteArray(DnsProbePacket.HEADER_LEN)
        resp[0] = 0x00; resp[1] = 7
        resp[2] = 0x80.toByte()
        val r = DnsProbePacket.parseResponse(resp, resp.size, expectedSeq = 8L)
        assertFalse(r.matched)
    }

    @Test
    fun `QR=0 (질의) 는 매칭 실패`() {
        val resp = ByteArray(DnsProbePacket.HEADER_LEN)
        resp[0] = 0x00; resp[1] = 9
        resp[2] = 0x00  // QR=0
        val r = DnsProbePacket.parseResponse(resp, resp.size, expectedSeq = 9L)
        assertFalse(r.matched)
    }

    @Test
    fun `RCODE 비영은 매칭됐어도 유효응답 아님`() {
        val resp = ByteArray(DnsProbePacket.HEADER_LEN)
        resp[0] = 0x00; resp[1] = 5
        resp[2] = 0x80.toByte()
        resp[3] = 0x02  // RCODE=2 (SERVFAIL)
        val r = DnsProbePacket.parseResponse(resp, resp.size, expectedSeq = 5L)
        assertTrue(r.matched)
        assertEquals(2, r.rcode)
        assertFalse(r.isValidResponse)
    }

    @Test
    fun `헤더보다 짧은 패킷은 매칭 실패`() {
        val short = ByteArray(4)
        val r = DnsProbePacket.parseResponse(short, short.size, expectedSeq = 0L)
        assertFalse(r.matched)
        assertEquals(-1, r.rcode)
    }

    @Test
    fun `조립 - 파싱 왕복 라운드트립`() {
        // 조립한 질의의 ID 를 응답이 되받았다고 가정하고 매칭 확인
        val seq = 0xBEEFL
        val q = DnsProbePacket.buildQuery("connectivitycheck.gstatic.com", seq)
        // 응답 헤더를 질의 ID + QR=1 로 구성
        val resp = ByteArray(DnsProbePacket.HEADER_LEN)
        resp[0] = q[0]; resp[1] = q[1]     // 동일 ID
        resp[2] = 0x80.toByte()            // QR=1
        resp[3] = 0x00                     // NOERROR
        val r = DnsProbePacket.parseResponse(resp, resp.size, seq)
        assertTrue(r.isValidResponse)
        assertEquals(DnsProbePacket.transactionId(seq), r.transactionId)
    }
}
