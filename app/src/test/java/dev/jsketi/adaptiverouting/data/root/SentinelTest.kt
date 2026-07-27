package dev.jsketi.adaptiverouting.data.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Sentinel] su 세션 프로토콜 유닛 테스트 (산출물 A §7.7, 지침 §4 — sentinel 파싱).
 *
 * 성공(RC=0)·비0 RC·마커 미도달(타임아웃 등가)·nonce 격리를 페이크 라인 스트림으로 검증한다.
 * 실제 스트림 I/O 는 [SuRootShell.Session] 이 담당하나 파싱 경계 로직은 이 순수 객체에 있으므로 여기서 고정한다.
 */
class SentinelTest {

    @Test
    fun `wrap 은 줄바꿈으로 이어 원명령 실패해도 RC 회수`() {
        // && 가 아니라 줄바꿈이어야 원명령 실패 시에도 echo 가 실행돼 경계·RC 를 회수한다.
        assertEquals("ip route get 8.8.8.8\necho __RC_7_\$?", Sentinel.wrap("ip route get 8.8.8.8", 7))
    }

    @Test
    fun `wrap 은 백그라운드 명령 뒤에 잘못된 ampersand semicolon을 만들지 않는다`() {
        assertEquals("sleep 1 &\necho __RC_8_\$?", Sentinel.wrap("sleep 1 &", 8))
    }

    @Test
    fun `성공 - 본문과 RC=0 분리`() {
        val lines = listOf(
            "8.8.8.8 via 192.168.0.1 dev wlan0 src 192.168.0.42 uid 0",
            "__RC_3_0",
        )
        val (body, rc) = Sentinel.findResult(lines, 3)!!
        assertEquals("8.8.8.8 via 192.168.0.1 dev wlan0 src 192.168.0.42 uid 0", body)
        assertEquals(0, rc)
    }

    @Test
    fun `비0 RC - 명령 실패 종료코드 파싱`() {
        val lines = listOf("RTNETLINK answers: No such process", "__RC_5_2")
        val (body, rc) = Sentinel.findResult(lines, 5)!!
        assertTrue(body.contains("No such process"))
        assertEquals(2, rc)
    }

    @Test
    fun `빈 출력 명령 - 본문 빈 문자열·RC=0`() {
        val (body, rc) = Sentinel.findResult(listOf("__RC_9_0"), 9)!!
        assertEquals("", body)
        assertEquals(0, rc)
    }

    @Test
    fun `마커 미도달 → null (타임아웃 등가 — 더 읽어야 함)`() {
        // 마커가 아직 안 왔으면 findResult 는 null → SuRootShell 은 계속 읽거나 타임아웃 처리.
        assertNull(Sentinel.findResult(listOf("partial output line"), 1))
    }

    @Test
    fun `nonce 격리 - 다른 nonce 마커는 무시`() {
        val lines = listOf("output", "__RC_99_0", "more")
        // nonce=1 을 찾는데 스트림엔 nonce=99 마커만 → 매칭 안 됨(null).
        assertNull(Sentinel.findResult(lines, 1))
        assertTrue(Sentinel.isMarker("__RC_99_0", 99))
        assertFalse(Sentinel.isMarker("__RC_99_0", 1))
    }

    @Test
    fun `parseExitCode - 형식 불량이면 -1`() {
        assertEquals(-1, Sentinel.parseExitCode("__RC_2_notanumber", 2))
        assertEquals(-1, Sentinel.parseExitCode("완전 다른 줄", 2))
        assertEquals(130, Sentinel.parseExitCode("__RC_2_130", 2))
    }

    @Test
    fun `여러 줄 본문 - 마커 이전 전체가 본문`() {
        val lines = listOf("line1", "line2", "line3", "__RC_4_0", "노이즈(무시)")
        val (body, rc) = Sentinel.findResult(lines, 4)!!
        assertEquals("line1\nline2\nline3", body)
        assertEquals(0, rc)
    }
}
