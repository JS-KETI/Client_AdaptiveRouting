package dev.jsketi.adaptiverouting.data.log

/**
 * 평탄한 JSONL 오브젝트 파서 (진단 로거 자가 생성 라인 전용, 지침 §제약 — org.json 미의존).
 *
 * ## org.json 미사용 근거
 * `org.json` 은 안드로이드 실기기에는 있으나 **JVM 유닛 테스트에서는 스텁**(android.jar 의 org.json 은
 * `unitTests.isReturnDefaultValues` 하에서 no-op)이라 파싱이 동작하지 않는다. CSV 변환기를 테스트 가능
 * (지침 §4)하게 하려면 순수 파서가 필요하다. 그리고 SAMPLE 라인은 **본 로거([JsonlWriter])가 만든 평탄한
 * key-value 오브젝트**뿐이라(중첩은 reasons 배열 하나뿐, CSV 미대상) 최소 파서로 충분하다.
 *
 * ## 지원 범위 (의도적으로 좁음)
 *  - 최상위 오브젝트의 top-level 키만 추출. 값은 문자열(이스케이프 해석)·숫자·bool·null.
 *  - 중첩 오브젝트/배열 값은 건너뛴다(균형 잡힌 괄호를 스킵 — reasons 배열 등, CSV 미대상).
 *  - 본 로거 산출물이 아닌 임의 JSON 을 완벽 파싱하려는 목적이 아니다(재생 하니스도 CSV 만 소비).
 */
internal object FlatJsonl {

    private val FORM_FEED: Char = 0x0C.toChar()

    /**
     * 한 줄(평탄 JSON 오브젝트) → key→string 맵. 파싱 실패/오브젝트 아님 → null.
     * 값은 CSV 셀에 그대로 쓸 문자열로 정규화한다(문자열은 이스케이프 해석, 숫자·bool 은 원문).
     * 명시적 null 값은 맵에 키를 넣지 않는다(결측과 동일 취급 → CSV 빈 셀).
     */
    fun parseObject(line: String): Map<String, String>? {
        val s = line.trim()
        if (s.length < 2 || s[0] != '{') return null
        val out = HashMap<String, String>()
        var i = 1
        val n = s.length
        while (i < n) {
            i = skipWs(s, i)
            if (i >= n) return null
            if (s[i] == '}') return out
            if (s[i] != '"') return null   // 키는 반드시 문자열.
            val (key, afterKey) = parseString(s, i) ?: return null
            i = skipWs(s, afterKey)
            if (i >= n || s[i] != ':') return null
            i = skipWs(s, i + 1)
            if (i >= n) return null
            val valEnd = when (s[i]) {
                '"' -> {
                    val (str, after) = parseString(s, i) ?: return null
                    out[key] = str
                    after
                }
                '{', '[' -> skipBalanced(s, i)   // 중첩 — CSV 미대상. 값은 맵에 넣지 않고 균형 스킵.
                else -> {
                    // 숫자·true·false·null — 구분자(콤마/}) 전까지.
                    val end = scanPrimitive(s, i)
                    val token = s.substring(i, end).trim()
                    if (token != "null") out[key] = token
                    end
                }
            }
            i = skipWs(s, valEnd)
            if (i >= n) return null
            when (s[i]) {
                ',' -> i++
                '}' -> return out
                else -> return null
            }
        }
        return null   // '}' 없이 끝남.
    }

    private fun skipWs(s: String, from: Int): Int {
        var i = from
        while (i < s.length && s[i].isWhitespace()) i++
        return i
    }

    /** s[start]=='"' 에서 문자열 파싱(이스케이프 해석). @return (해석된 문자열, 닫는 따옴표 다음 인덱스) 또는 null. */
    private fun parseString(s: String, start: Int): Pair<String, Int>? {
        var i = start + 1
        val sb = StringBuilder()
        while (i < s.length) {
            val c = s[i]
            when (c) {
                '"' -> return sb.toString() to (i + 1)
                '\\' -> {
                    if (i + 1 >= s.length) return null
                    when (val e = s[i + 1]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append(FORM_FEED)
                        'u' -> {
                            if (i + 5 >= s.length) return null
                            val hex = s.substring(i + 2, i + 6)
                            val code = hex.toIntOrNull(16) ?: return null
                            sb.append(code.toChar())
                            i += 4
                        }
                        else -> sb.append(e)
                    }
                    i += 2
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return null   // 닫는 따옴표 없음.
    }

    /** 숫자·리터럴 토큰의 끝(콤마/}/] 또는 공백 전)까지 인덱스. */
    private fun scanPrimitive(s: String, start: Int): Int {
        var i = start
        while (i < s.length) {
            val c = s[i]
            if (c == ',' || c == '}' || c == ']') break
            i++
        }
        return i
    }

    /** s[start] 가 여는 괄호({/[)일 때 균형 잡힌 닫는 괄호 다음 인덱스로 스킵(문자열 내 괄호 무시). */
    private fun skipBalanced(s: String, start: Int): Int {
        var depth = 0
        var i = start
        var inStr = false
        while (i < s.length) {
            val c = s[i]
            if (inStr) {
                if (c == '\\') { i += 2; continue }
                if (c == '"') inStr = false
                i++
                continue
            }
            when (c) {
                '"' -> inStr = true
                '{', '[' -> depth++
                '}', ']' -> {
                    depth--
                    if (depth == 0) return i + 1
                }
            }
            i++
        }
        return i
    }
}
