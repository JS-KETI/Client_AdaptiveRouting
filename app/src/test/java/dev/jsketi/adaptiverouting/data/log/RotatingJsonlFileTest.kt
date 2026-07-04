package dev.jsketi.adaptiverouting.data.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [RotatingJsonlFile] 회전·캡·이어쓰기 유닛 테스트 (지침 §4).
 *
 * 파일 I/O 는 [TemporaryFolder] 로. 회전 파라미터를 축소(작은 maxBytes)해 결정론적으로 검증한다.
 */
class RotatingJsonlFileTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun dir(): File = tmp.newFolder("diag")

    @Test
    fun `상한 초과 시 다음 인덱스로 회전`() {
        val d = dir()
        // 파일당 최대 50바이트, 최대 3개. 각 라인 ~20바이트.
        val rot = RotatingJsonlFile(d, maxBytes = 50, maxFiles = 3, baseName = "diag")
        rot.writeLine("0123456789012345678")   // 20바이트(+개행=21)
        assertEquals("첫 write 는 idx 0", 0, rot.currentIndexForTest())
        rot.writeLine("0123456789012345678")   // 42바이트 누적 — 아직 <50
        assertEquals(0, rot.currentIndexForTest())
        rot.writeLine("0123456789012345678")   // 63바이트 — 초과 → 회전
        assertEquals("상한 초과 후 idx 1 로 회전", 1, rot.currentIndexForTest())
        rot.close()
    }

    @Test
    fun `최대 파일 수를 넘으면 가장 오래된 것부터 재사용(총량 상한)`() {
        val d = dir()
        val rot = RotatingJsonlFile(d, maxBytes = 30, maxFiles = 3, baseName = "diag")
        // 각 라인이 상한 초과를 유발하도록 큰 라인. 여러 번 써서 여러 번 회전.
        repeat(10) { rot.writeLine("x".repeat(40)) }   // 매 write 마다 회전(41>30)
        rot.close()
        // diag-0/1/2 3개만 존재해야 함(모듈로 회전).
        val files = d.listFiles { f -> f.name.startsWith("diag-") }!!.map { it.name }.sorted()
        assertEquals(listOf("diag-0.jsonl", "diag-1.jsonl", "diag-2.jsonl"), files)
        assertTrue("파일 수 캡 3 준수", files.size <= 3)
    }

    @Test
    fun `시작 시 가장 최근 파일에 이어쓴다`() {
        val d = dir()
        // 1차 세션: idx 0 에 한 줄.
        RotatingJsonlFile(d, maxBytes = 10_000, maxFiles = 6).apply {
            writeLine("first")
            close()
        }
        val idx0 = File(d, "diag-0.jsonl")
        val sizeAfterFirst = idx0.length()
        assertTrue(sizeAfterFirst > 0)

        // 2차 세션: 같은 dir → idx 0 에 이어쓰기(덮어쓰기 아님).
        RotatingJsonlFile(d, maxBytes = 10_000, maxFiles = 6).apply {
            writeLine("second")
            close()
        }
        val content = idx0.readText()
        assertTrue("첫 세션 줄이 남아있어야 함(이어쓰기)", content.contains("first"))
        assertTrue("둘째 세션 줄도 있어야 함", content.contains("second"))
    }

    @Test
    fun `이어쓰기 채택 파일이 상한 초과면 즉시 회전`() {
        val d = dir()
        // idx 0 을 상한 초과 상태로 만든다.
        File(d, "diag-0.jsonl").writeText("y".repeat(100))
        val rot = RotatingJsonlFile(d, maxBytes = 50, maxFiles = 6)
        // 채택 즉시 회전되어 다음 write 는 idx 1.
        assertEquals(1, rot.currentIndexForTest())
        rot.writeLine("new")
        assertEquals("diag-1.jsonl", rot.currentFileForTest().name)
        rot.close()
    }

    @Test
    fun `logFiles 는 인덱스 순 정렬`() {
        val d = dir()
        val rot = RotatingJsonlFile(d, maxBytes = 30, maxFiles = 4)
        repeat(3) { rot.writeLine("z".repeat(40)) }   // 회전 몇 번
        rot.close()
        val names = rot.logFiles().map { it.name }
        assertEquals(names.sorted(), names)   // 이미 인덱스 순
    }
}
