package dev.jsketi.adaptiverouting.data.log

/**
 * JSONL(한 줄=한 JSON 객체) 수동 직렬화기 (진단 로거 전용, 지침 §1).
 *
 * ## 라이브러리 미사용 근거 (지침 §제약)
 * 외부 JSON 라이브러리(kotlinx.serialization/Gson/Moshi) 추가 금지. org.json 은 허용되나
 * [org.json.JSONObject] 는 매 이벤트 HashMap + 박싱 객체를 만들어 핫패스(0.5s tick)에서 GC 압력을 준다.
 * 진단 이벤트는 **평탄한 key-value** 구조뿐이라 [StringBuilder] 직렬화로 충분하고 훨씬 싸다 —
 * 이벤트당 임시 객체 0(전달받은 [StringBuilder] 재사용). 이스케이프만 정확하면 스키마가 단순해
 * 재생·파싱 측(JVM 하니스)에서 표준 JSON 파서로 읽을 수 있다.
 *
 * ## 이스케이프 (RFC 8259)
 * `"` `\` 및 제어문자(<0x20)를 이스케이프한다. 개행(\n)은 JSONL 라인 경계를 깨므로 반드시 이스케이프.
 * 로그 문자열(셸 stdout·예외 메시지·스택)에 임의 바이트가 섞일 수 있으므로 필수.
 *
 * 스레드: 이 클래스는 상태가 없다(전달받은 [StringBuilder] 에만 쓴다). 실제 직렬 write 는 [DiagLogger]
 * 전용 스레드에서만 일어나므로 [StringBuilder] 재사용이 안전하다.
 */
internal object JsonlWriter {

    /**
     * 한 이벤트를 JSON 오브젝트 1줄로 [sb] 에 append 한다(개행은 붙이지 않음 — 호출부가 라인 경계 관리).
     *
     * @param sb     재사용 버퍼(호출 전 clear 는 호출부 책임 — 핫패스 할당 최소화).
     * @param fields 순서 있는 (key, value) 목록. value 타입별 직렬화:
     *   - null → `null`
     *   - Boolean/Int/Long/Double(유한) → 리터럴, 비유한 Double(NaN/Inf) → `null`(JSON 은 NaN 불가)
     *   - CharSequence → 이스케이프된 문자열
     *   - RawJson → 이미 직렬화된 JSON 조각 그대로(중첩 객체/배열용)
     *   - 그 외 → toString() 후 문자열 처리
     */
    fun writeObject(sb: StringBuilder, fields: List<Pair<String, Any?>>) {
        sb.append('{')
        var first = true
        for ((k, v) in fields) {
            if (!first) sb.append(',')
            first = false
            appendKey(sb, k)
            sb.append(':')
            appendValue(sb, v)
        }
        sb.append('}')
    }

    /** 이미 직렬화된 JSON 조각(중첩 구조를 문자열로 감싸지 않고 그대로 삽입할 때). */
    @JvmInline
    value class RawJson(val json: String)

    private fun appendKey(sb: StringBuilder, key: String) {
        sb.append('"')
        appendEscaped(sb, key)
        sb.append('"')
    }

    private fun appendValue(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is RawJson -> sb.append(v.json)
            is Boolean -> sb.append(if (v) "true" else "false")
            is Int -> sb.append(v)
            is Long -> sb.append(v)
            is Double -> {
                // JSON 은 NaN/Infinity 불가 → null 로 낮춘다(파서 호환).
                if (v.isFinite()) sb.append(v) else sb.append("null")
            }
            is Float -> {
                val d = v.toDouble()
                if (d.isFinite()) sb.append(d) else sb.append("null")
            }
            is CharSequence -> {
                sb.append('"')
                appendEscaped(sb, v)
                sb.append('"')
            }
            else -> {
                sb.append('"')
                appendEscaped(sb, v.toString())
                sb.append('"')
            }
        }
    }

    /** RFC 8259 문자열 이스케이프. `"` `\` 개행·탭 등 제어문자(<0x20)를 \uXXXX/단축시퀀스로. */
    fun appendEscaped(sb: StringBuilder, s: CharSequence) {
        for (i in s.indices) {
            when (val code = s[i].code) {
                '"'.code -> sb.append("\\\"")
                '\\'.code -> sb.append("\\\\")
                0x0A -> sb.append("\\n")   // line feed
                0x0D -> sb.append("\\r")   // carriage return
                0x09 -> sb.append("\\t")   // tab
                0x08 -> sb.append("\\b")   // backspace
                0x0C -> sb.append("\\f")   // form feed
                else ->
                    if (code < 0x20) {
                        // 기타 제어문자 → \u00XX
                        sb.append("\\u")
                        val hex = code.toString(16)
                        repeat(4 - hex.length) { sb.append('0') }
                        sb.append(hex)
                    } else {
                        sb.append(s[i])
                    }
            }
        }
    }

    /** 단일 문자열 이스케이프(테스트·조각 조립용). */
    fun escape(s: CharSequence): String = StringBuilder(s.length + 8).also { appendEscaped(it, s) }.toString()
}
