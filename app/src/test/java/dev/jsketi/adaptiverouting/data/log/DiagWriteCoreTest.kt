package dev.jsketi.adaptiverouting.data.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [DiagWriteCore] write·flush·샘플링 순수 코어 유닛 테스트 (지침 §4 — ERROR 즉시 flush, 4:1 샘플링, 회전).
 */
class DiagWriteCoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun dir(): File = tmp.newFolder("diag")

    private fun ev(cat: DiagCategory, level: DiagLevel, vararg fields: Pair<String, Any?>): DiagEvent =
        DiagEvent(ts = 1L, cat = cat, level = level, fields = fields.toList())

    /** diag-*.jsonl 전체 내용(현재 디스크 상태). */
    private fun diskContent(d: File): String =
        RotatingJsonlFileSize.logFiles(d).joinToString("") { it.readText() }

    @Test
    fun `공통 3필드 + 카테고리 필드 직렬화`() {
        val d = dir()
        val core = DiagWriteCore(d)
        core.write(ev(DiagCategory.LIFECYCLE, DiagLevel.INFO, "event" to "start"))
        core.flush()
        core.close()
        val line = diskContent(d).trim()
        assertTrue(line.startsWith("""{"ts":1,"cat":"LIFECYCLE","level":"INFO","event":"start"}"""))
    }

    @Test
    fun `ERROR 는 즉시 flush 되어 close 전에 디스크에 존재`() {
        val d = dir()
        val core = DiagWriteCore(d)
        // 일반 이벤트는 버퍼에만(아직 flush 안 됨) — 디스크에 없을 수 있음.
        core.write(ev(DiagCategory.LIFECYCLE, DiagLevel.INFO, "event" to "before"))
        // ERROR write → 즉시 flush 반환 true.
        val flushed = core.write(ev(DiagCategory.ERROR, DiagLevel.ERROR, "message" to "boom"))
        assertTrue("ERROR write 는 flush 를 유발해야 함", flushed)
        // close 하지 않은 상태에서 디스크를 읽어 ERROR 라인이 이미 반영됐는지 확인.
        val content = diskContent(d)
        assertTrue("ERROR 라인이 즉시 flush 되어야 함", content.contains(""""cat":"ERROR""""))
        assertTrue("ERROR 즉시 flush 시 앞선 버퍼도 함께 반영", content.contains(""""event":"before""""))
        assertFalse("flush 후 dirty 아님", core.dirtyForTest())
        core.close()
    }

    @Test
    fun `SAMPLE 배치는 tick 단위 4대1 스로틀(verbose OFF)`() {
        val d = dir()
        val core = DiagWriteCore(d, keepEvery = 4)
        // 각 tick 마다 경로 2건 배치. 12 tick → keep tick 0,4,8 → 3 tick × 2건 = 6 라인.
        repeat(12) { tick ->
            val batch = listOf(
                ev(DiagCategory.SAMPLE, DiagLevel.DEBUG, "path" to "WIFI", "t" to tick),
                ev(DiagCategory.SAMPLE, DiagLevel.DEBUG, "path" to "CELLULAR", "t" to tick),
            )
            core.writeSampleBatch(batch, verbose = false)
        }
        core.flush(); core.close()
        val lines = diskContent(d).trim().split("\n").filter { it.isNotBlank() }
        assertEquals("12 tick 중 3 tick keep × 2경로 = 6 라인", 6, lines.size)
        // 유지된 tick 은 0,4,8 이어야 함(각 tick 두 경로가 함께).
        assertTrue(lines[0].contains(""""t":0"""))
        assertTrue(lines[1].contains(""""t":0"""))
        assertTrue(lines[2].contains(""""t":4"""))
        assertTrue(lines[4].contains(""""t":8"""))
    }

    @Test
    fun `verbose ON 이면 SAMPLE 전부 기록`() {
        val d = dir()
        val core = DiagWriteCore(d, keepEvery = 4)
        repeat(3) {
            core.writeSampleBatch(listOf(ev(DiagCategory.SAMPLE, DiagLevel.DEBUG, "t" to it)), verbose = true)
        }
        core.flush(); core.close()
        val lines = diskContent(d).trim().split("\n").filter { it.isNotBlank() }
        assertEquals(3, lines.size)
    }

    @Test
    fun `상한 초과 시 회전되어 여러 파일 생성·6개 캡`() {
        val d = dir()
        // 파일당 작은 상한으로 강제 회전. maxFiles=6.
        val core = DiagWriteCore(d, maxBytes = 200, maxFiles = 6)
        // 큰 필드로 여러 번 write → 여러 파일.
        repeat(100) { core.write(ev(DiagCategory.LIFECYCLE, DiagLevel.INFO, "pad" to "x".repeat(80), "i" to it)) }
        core.flush(); core.close()
        val files = RotatingJsonlFileSize.logFiles(d)
        assertTrue("회전으로 2개 이상 파일", files.size >= 2)
        assertTrue("파일 수 6개 캡 준수", files.size <= 6)
    }
}
