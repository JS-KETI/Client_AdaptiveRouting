package dev.jsketi.adaptiverouting.data.root

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SuRootShell] 세션 획득 실패 경로 유닛 테스트 (산출물 A §7.7·F6).
 *
 * 테스트 호스트(JVM, 비루트)에는 su 바이너리가 없으므로 존재하지 않는 su 명령을 주입해
 * "su 획득 실패 → available=false → sessionError 반환"(§7.7·F6)을 검증한다. sentinel 파싱 성공/비0 RC/
 * 타임아웃 경계 로직 자체는 [SentinelTest] 가 페이크 라인 스트림으로 이미 고정한다(파싱 로직은 [Sentinel] 에 분리).
 */
class SuRootShellTest {

    @Test
    fun `su 획득 실패 시 available=false·sessionError 반환(F6 모니터 전용)`() = runBlocking {
        // 존재하지 않는 바이너리 → ProcessBuilder.start() 가 IOException → 세션 생성 실패.
        val shell = SuRootShell(suCommand = "definitely-not-a-real-su-binary-xyz")
        assertFalse("초기 available=false", shell.available.value)
        val result = shell.exec("ip route get 8.8.8.8")
        assertTrue("세션 생성 불가 → sessionError", result.sessionError)
        assertFalse("성공 아님", result.ok)
        assertFalse("available 여전히 false", shell.available.value)
        shell.close()
    }
}
