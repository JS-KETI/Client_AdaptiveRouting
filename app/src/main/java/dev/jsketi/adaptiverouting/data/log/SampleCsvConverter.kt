package dev.jsketi.adaptiverouting.data.log

/**
 * SAMPLE JSONL → CSV 변환기 (산출물 A §10 / B §12.2 재생 하니스 입력, 지침 §3).
 *
 * SAMPLE 카테고리 JSONL 라인만 골라 재생 하니스 스키마
 * `ts,path,kind,raw,level,vel,acc,sigma_v,tau,score` CSV 로 변환한다. 나머지 카테고리는 무시한다.
 *
 * ## 파싱 ([FlatJsonl], org.json 미의존, 지침 §제약)
 * org.json 은 JVM 유닛 테스트에서 스텁이라(지침 §4 테스트 요구) 순수 [FlatJsonl] 로 파싱한다. SAMPLE 라인은
 * 본 로거가 만든 평탄 오브젝트라 최소 파서로 충분하다. 기록(핫패스)은 [JsonlWriter] 수동 직렬화, 변환(비핫패스)은
 * [FlatJsonl] 파싱 — 둘 다 순수.
 *
 * ## 결측·형식
 *  - SAMPLE 이 아닌 라인, 파싱 실패 라인(깨진 tail 등)은 건너뛴다(fail-open — 부분 로그도 변환).
 *  - 필드 결측/null → 빈 셀. CSV 값은 콤마·따옴표·개행 시 RFC 4180 따옴표 이스케이프.
 *  - 헤더는 [SampleSchema.CSV_HEADER] 로 1회 방출.
 */
object SampleCsvConverter {

    /** JSONL 라인 시퀀스 → CSV 라인 시퀀스(헤더 포함). 스트리밍(대용량 로그도 메모리 상수). */
    fun convert(lines: Sequence<String>): Sequence<String> = sequence {
        yield(SampleSchema.CSV_HEADER)
        for (line in lines) {
            val row = convertLine(line) ?: continue
            yield(row)
        }
    }

    /** 라인 리스트 → CSV 문자열(테스트·소규모용). */
    fun convertToString(lines: List<String>): String =
        convert(lines.asSequence()).joinToString("\n")

    /**
     * 한 JSONL 라인을 CSV 행으로. SAMPLE 이 아니거나 파싱 실패면 null(건너뜀).
     */
    fun convertLine(line: String): String? {
        val obj = FlatJsonl.parseObject(line) ?: return null
        if (obj["cat"] != DiagCategory.SAMPLE.name) return null

        val cells = ArrayList<String>(SampleSchema.CSV_VALUE_KEYS.size + 1)
        cells.add(csvCell(obj["ts"].orEmpty()))
        for (key in SampleSchema.CSV_VALUE_KEYS) {
            cells.add(csvCell(obj[key].orEmpty()))
        }
        return cells.joinToString(",")
    }

    /** RFC 4180: 콤마·따옴표·개행 포함 시 큰따옴표로 감싸고 내부 따옴표는 2배로. */
    private fun csvCell(value: String): String {
        if (value.isEmpty()) return ""
        val needsQuote = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        if (!needsQuote) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }
}
