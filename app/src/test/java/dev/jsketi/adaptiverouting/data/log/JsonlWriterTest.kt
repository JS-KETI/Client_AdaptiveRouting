package dev.jsketi.adaptiverouting.data.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [JsonlWriter] 수동 직렬화·이스케이프 유닛 테스트 (지침 §4).
 *
 * 검증: 특수문자 이스케이프(", \, 개행·탭·제어문자), 타입별 직렬화(null/Bool/Int/Long/Double/RawJson),
 * 비유한 Double → null, 순수 파서([FlatJsonl])로 왕복 파싱(라인 무결성). org.json 은 JVM 유닛 테스트에서
 * 스텁이라 쓰지 않는다(대신 FlatJsonl 로 검증 — 로거 산출물 스키마가 좁아 충분).
 */
class JsonlWriterTest {

    private fun write(fields: List<Pair<String, Any?>>): String =
        StringBuilder().also { JsonlWriter.writeObject(it, fields) }.toString()

    @Test
    fun `기본 타입 직렬화`() {
        val s = write(
            listOf(
                "s" to "hello",
                "i" to 42,
                "l" to 9_000_000_000L,
                "d" to 1.5,
                "b" to true,
                "n" to null,
            ),
        )
        assertEquals("""{"s":"hello","i":42,"l":9000000000,"d":1.5,"b":true,"n":null}""", s)
    }

    @Test
    fun `따옴표·역슬래시·개행·탭 이스케이프`() {
        val s = JsonlWriter.escape("a\"b\\c\nd\te")
        assertEquals("a\\\"b\\\\c\\nd\\te", s)
    }

    @Test
    fun `개행은 JSONL 라인 경계를 깨지 않는다`() {
        // stdout 에 개행이 섞여도 한 줄로 유지되어야 함.
        val line = write(listOf("stdout" to "line1\nline2\nline3"))
        assertFalse("직렬화 결과에 실제 개행이 있으면 안 됨", line.contains('\n'))
        // 순수 파서로 왕복 — 파싱 후 원본 개행 복원.
        val obj = FlatJsonl.parseObject(line)!!
        assertEquals("line1\nline2\nline3", obj["stdout"])
    }

    @Test
    fun `제어문자는 유니코드 이스케이프`() {
        // SOH(0x01) + US(0x1F) — 리터럴 바이트 대신 코드로 구성(파일 인코딩 안전).
        val input = buildString { append(0x01.toChar()); append(0x1F.toChar()) }
        assertEquals("\\u0001\\u001f", JsonlWriter.escape(input))
    }

    @Test
    fun `백스페이스·폼피드 단축 이스케이프`() {
        val input = buildString { append(0x08.toChar()); append(0x0C.toChar()) }
        assertEquals("\\b\\f", JsonlWriter.escape(input))
    }

    @Test
    fun `비유한 Double 은 null 로 낮춤`() {
        val s = write(listOf("nan" to Double.NaN, "inf" to Double.POSITIVE_INFINITY, "ok" to 3.14))
        // NaN/Inf → 리터럴 null. ok → 3.14.
        assertEquals("""{"nan":null,"inf":null,"ok":3.14}""", s)
    }

    @Test
    fun `RawJson 은 그대로 삽입(중첩 배열)`() {
        val arr = JsonlWriter.RawJson("""["a","b"]""")
        val s = write(listOf("reasons" to arr))
        assertEquals("""{"reasons":["a","b"]}""", s)
    }

    @Test
    fun `한글 키·값은 그대로(이스케이프 대상 아님)`() {
        val s = write(listOf("사유" to "약신호(2연속)"))
        assertEquals("""{"사유":"약신호(2연속)"}""", s)
        val obj = FlatJsonl.parseObject(s)!!
        assertEquals("약신호(2연속)", obj["사유"])
    }
}
