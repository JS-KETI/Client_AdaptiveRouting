package dev.jsketi.adaptiverouting.data.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [FlatJsonl] 순수 JSONL 파서 유닛 테스트 (지침 §4 — CSV 변환기의 파싱 계약 고정).
 */
class FlatJsonlTest {

    @Test
    fun `평탄 오브젝트 파싱`() {
        val m = FlatJsonl.parseObject("""{"a":"x","b":42,"c":true,"d":1.5}""")!!
        assertEquals("x", m["a"])
        assertEquals("42", m["b"])
        assertEquals("true", m["c"])
        assertEquals("1.5", m["d"])
    }

    @Test
    fun `명시적 null 은 키 미포함(결측 취급)`() {
        val m = FlatJsonl.parseObject("""{"a":null,"b":1}""")!!
        assertEquals(null, m["a"])
        assertEquals("1", m["b"])
    }

    @Test
    fun `문자열 이스케이프 해석`() {
        val m = FlatJsonl.parseObject("""{"s":"a\"b\\c\nd"}""")!!
        assertEquals("a\"b\\c\nd", m["s"])
    }

    @Test
    fun `유니코드 이스케이프 해석`() {
        val m = FlatJsonl.parseObject("""{"s":"Aé"}""")!!
        assertEquals("Aé", m["s"])
    }

    @Test
    fun `중첩 배열 값은 건너뜀(스킵), 뒤 필드는 정상 파싱`() {
        val m = FlatJsonl.parseObject("""{"reasons":["a","b,c"],"score":58}""")!!
        assertEquals(null, m["reasons"])   // 배열은 맵에 안 들어감.
        assertEquals("58", m["score"])     // 스킵 후 뒤 필드 정상.
    }

    @Test
    fun `중첩 오브젝트 값은 건너뜀`() {
        val m = FlatJsonl.parseObject("""{"nested":{"x":1,"y":2},"ok":"yes"}""")!!
        assertEquals(null, m["nested"])
        assertEquals("yes", m["ok"])
    }

    @Test
    fun `배열 내부 콤마·중첩이 필드 경계로 오인되지 않음`() {
        val m = FlatJsonl.parseObject("""{"a":["x",{"k":"v,w"}],"b":"end"}""")!!
        assertEquals("end", m["b"])
    }

    @Test
    fun `빈 오브젝트`() {
        assertEquals(emptyMap<String, String>(), FlatJsonl.parseObject("{}"))
    }

    @Test
    fun `오브젝트 아님·깨진 라인 은 null`() {
        assertNull(FlatJsonl.parseObject(""))
        assertNull(FlatJsonl.parseObject("not json"))
        assertNull(FlatJsonl.parseObject("""{"a":"""))       // 닫힘 없음
        assertNull(FlatJsonl.parseObject("""["array"]"""))   // 최상위 배열 미지원
    }

    @Test
    fun `공백 있는 라인`() {
        val m = FlatJsonl.parseObject("""  { "a" : "b" , "c" : 3 }  """)!!
        assertEquals("b", m["a"])
        assertEquals("3", m["c"])
    }
}
