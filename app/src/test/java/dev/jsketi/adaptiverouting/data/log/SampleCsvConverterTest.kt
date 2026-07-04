package dev.jsketi.adaptiverouting.data.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SampleCsvConverter] SAMPLE JSONL → CSV 변환 유닛 테스트 (지침 §4).
 *
 * 검증: 스키마 컬럼 순서(ts,path,kind,raw,level,vel,acc,sigma_v,tau,score), 결측 필드 → 빈 셀,
 * SAMPLE 외 카테고리·깨진 라인 무시, RFC 4180 따옴표 이스케이프.
 */
class SampleCsvConverterTest {

    @Test
    fun `헤더는 재생 하니스 스키마와 일치`() {
        val out = SampleCsvConverter.convertToString(emptyList())
        assertEquals("ts,path,kind,raw,level,vel,acc,sigma_v,tau,score", out)
    }

    @Test
    fun `완전한 SAMPLE 라인을 스키마 순서로 변환`() {
        // x̂ 는 "xhat" 키(공통 level 충돌 회피). CSV level 컬럼은 xhat 에서 채운다.
        val line = """{"ts":1000,"cat":"SAMPLE","level":"DEBUG","path":"WIFI","kind":"RSSI",""" +
            """"raw":-67.0,"xhat":-66.5,"vel":-1.2,"acc":0.1,"sigma_v":0.3,"tau":1.5,"score":58}"""
        val row = SampleCsvConverter.convertLine(line)!!
        val cells = row.split(",")
        assertEquals("1000", cells[0])   // ts
        assertEquals("WIFI", cells[1])   // path
        assertEquals("RSSI", cells[2])   // kind
        assertEquals("-67", cells[3].removeSuffix(".0"))   // raw
        assertEquals("-66.5", cells[4])  // level(=x̂)
        assertEquals("-1.2", cells[5])   // vel
        assertEquals("58", cells[9])     // score
    }

    @Test
    fun `공통 level(로그레벨)은 CSV level 컬럼과 무관`() {
        // 로거 실제 순서: 공통 level(DEBUG) + SAMPLE xhat. CSV level 컬럼은 xhat 만 채운다.
        val line = """{"ts":1,"cat":"SAMPLE","level":"DEBUG","path":"CELLULAR","kind":"RSRP",""" +
            """"raw":-95.0,"xhat":-94.2,"vel":0.0,"acc":0.0,"sigma_v":0.1,"tau":null,"score":72}"""
        val row = SampleCsvConverter.convertLine(line)!!
        val cells = row.split(",")
        // level 컬럼(index 4) = x̂ (-94.2), 로그레벨 DEBUG 가 아님.
        assertEquals("-94.2", cells[4])
        // tau null → 빈 셀.
        assertEquals("", cells[8])
    }

    @Test
    fun `결측 필드는 빈 셀`() {
        val line = """{"ts":5,"cat":"SAMPLE","path":"WIFI","kind":"RSSI","score":0}"""
        val row = SampleCsvConverter.convertLine(line)!!
        val cells = row.split(",")
        assertEquals("5", cells[0])
        assertEquals("WIFI", cells[1])
        assertEquals("RSSI", cells[2])
        assertEquals("", cells[3])   // raw 결측
        assertEquals("", cells[4])   // level 결측
        assertEquals("", cells[7])   // sigma_v 결측
        assertEquals("", cells[8])   // tau 결측
        assertEquals("0", cells[9])  // score
    }

    @Test
    fun `SAMPLE 외 카테고리는 건너뜀`() {
        assertNull(SampleCsvConverter.convertLine("""{"ts":1,"cat":"DECISION","level":"INFO"}"""))
        assertNull(SampleCsvConverter.convertLine("""{"ts":1,"cat":"SHELL","level":"INFO"}"""))
    }

    @Test
    fun `깨진 라인·빈 라인은 건너뜀`() {
        assertNull(SampleCsvConverter.convertLine(""))
        assertNull(SampleCsvConverter.convertLine("not json"))
        assertNull(SampleCsvConverter.convertLine("""{"broken":"""))
    }

    @Test
    fun `여러 라인 스트리밍 변환(헤더 + SAMPLE 만)`() {
        val lines = listOf(
            """{"ts":1,"cat":"LIFECYCLE","level":"INFO","event":"start"}""",
            """{"ts":2,"cat":"SAMPLE","path":"WIFI","kind":"RSSI","raw":-60.0,"score":80}""",
            """{"ts":3,"cat":"SWITCH","level":"INFO","type":"Applied"}""",
            """{"ts":4,"cat":"SAMPLE","path":"CELLULAR","kind":"RSRP","raw":-90.0,"score":70}""",
        )
        val out = SampleCsvConverter.convertToString(lines)
        val rows = out.split("\n")
        assertEquals("헤더 + SAMPLE 2건 = 3줄", 3, rows.size)
        assertEquals("ts,path,kind,raw,level,vel,acc,sigma_v,tau,score", rows[0])
        assertTrue(rows[1].startsWith("2,WIFI,RSSI"))
        assertTrue(rows[2].startsWith("4,CELLULAR,RSRP"))
    }

    @Test
    fun `콤마·따옴표 포함 값은 RFC4180 따옴표 이스케이프`() {
        // kind 자리에 콤마·따옴표를 억지로 넣어 이스케이프 검증(현실적 값은 아니지만 규칙 검증).
        val line = """{"ts":1,"cat":"SAMPLE","path":"WIFI","kind":"a,b\"c","score":1}"""
        val row = SampleCsvConverter.convertLine(line)!!
        // kind 셀은 "a,b""c" 로 감싸져야 함.
        assertTrue("따옴표로 감싸야 함", row.contains("\"a,b\"\"c\""))
    }
}
