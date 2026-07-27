package dev.jsketi.adaptiverouting.data.root

/**
 * su 세션 sentinel 프로토콜 — **순수 로직** (산출물 A §7.7).
 *
 * 영속 su 세션은 stdin 으로 여러 명령을 흘려보내고 stdout 에서 각 명령의 출력 경계·종료코드를 알아야 한다.
 * 매 명령 뒤에 `echo __RC_<nonce>_$?` 를 붙이면(sentinel), stdout 을 줄 단위로 읽다가 그 마커 줄을 만나는
 * 순간이 명령 종료이고 마커에 실린 값이 종료코드다. nonce 로 서로 다른 명령의 sentinel 충돌을 막는다.
 *
 * 이 객체는 스트림 I/O 없이 **마커 문자열 생성·인식·파싱**만 담당해 [SentinelTest] 가 순수 검증한다.
 * 실제 read/write 는 [SuRootShell] 이 담당한다.
 */
object Sentinel {

    /** sentinel 마커 접두(고유 nonce 로 명령 간 충돌 방지). */
    private const val PREFIX = "__RC_"

    /**
     * 명령 래핑 문자열 생성(§7.7). 원명령 실행 후 sentinel echo 를 붙인다:
     * `<cmd>` 실행 → 다음 줄에서 `echo __RC_<nonce>_$?`.
     *
     * `$?` 는 **원명령의 종료코드**를 잡아야 하므로 줄바꿈으로 잇는다(`&&`는 실패 시 echo 를 건너뛴다).
     * 세미콜론은 `&`로 끝나는 백그라운드 명령 뒤에서 Android sh의 `&;` 구문 오류를 만들 수 있다.
     * 줄바꿈은 일반 명령과 백그라운드 명령 모두에서 명령 구분자로 동작하고, 원명령이 실패해도
     * sentinel 을 반드시 방출한다.
     *
     * @param cmd   원명령(호출부의 고정 템플릿·화이트리스트로 생성). @param nonce 명령별 고유 nonce.
     */
    fun wrap(cmd: String, nonce: Long): String = "$cmd\necho $PREFIX${nonce}_\$?"

    /** 이 줄이 [nonce] 의 sentinel 마커인지 판정. */
    fun isMarker(line: String, nonce: Long): Boolean =
        line.trimEnd().let { it.startsWith("$PREFIX${nonce}_") }

    /**
     * sentinel 마커 줄에서 종료코드 파싱. `__RC_<nonce>_<rc>` → rc(Int). 파싱 불가 시 -1.
     * @return 종료코드(정수) 또는 -1(형식 불량).
     */
    fun parseExitCode(markerLine: String, nonce: Long): Int {
        val trimmed = markerLine.trimEnd()
        val head = "$PREFIX${nonce}_"
        if (!trimmed.startsWith(head)) return -1
        return trimmed.substring(head.length).trim().toIntOrNull() ?: -1
    }

    /**
     * 누적된 stdout 라인 목록에서 [nonce] sentinel 을 찾아 (본문, RC) 로 분리한다(§7.7 파싱).
     * 마커 이전 줄들이 명령 출력이고, 마커의 값이 RC 다. 마커가 없으면 null(아직 미완 — 더 읽어야 함).
     *
     * 스트림 I/O 를 분리하기 위한 순수 함수: [SuRootShell] 은 한 줄씩 읽어 이 목록을 늘려가다
     * [findResult] 가 non-null 을 주면 완료로 판단한다. 테스트는 전체 라인 목록을 한 번에 넣어 검증한다.
     *
     * @return Pair(본문 문자열, 종료코드) 또는 null(마커 미도달).
     */
    fun findResult(lines: List<String>, nonce: Long): Pair<String, Int>? {
        val markerIdx = lines.indexOfFirst { isMarker(it, nonce) }
        if (markerIdx < 0) return null
        val body = lines.subList(0, markerIdx).joinToString("\n")
        val rc = parseExitCode(lines[markerIdx], nonce)
        return body to rc
    }
}
