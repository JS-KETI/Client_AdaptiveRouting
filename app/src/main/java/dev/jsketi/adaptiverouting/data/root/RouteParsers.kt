package dev.jsketi.adaptiverouting.data.root

/**
 * `ip rule show` / `ip route show table 900` 출력 파서 — **순수 함수** (산출물 A §7.6 reconcile).
 *
 * 지침 §2 "ip rule/ip route 출력 파서도 순수 함수로". reconcile 이 실제 커널 상태를 파싱해 [DesiredState] 와
 * diff 하려면 안드로이드 `ip` 도구의 텍스트 출력을 구조화해야 한다. 안드로이드 의존성 0 —
 * [RouteParsersTest] 가 실제 안드로이드 출력 형태 샘플(정상·빈 테이블·낯선 항목)을 결정론적으로 검증한다.
 *
 * ## 실제 안드로이드 출력 형태 (참고)
 * `ip rule show`:
 * ```
 * 0:      from all lookup local
 * 1010:   from all lookup 900
 * 10000:  from all fwmark 0xc0000/0xd0000 lookup legacy_system
 * 22000:  from all fwmark 0x0/0x20000 iif lo uidrange 0-99999 lookup netd_...
 * 32766:  from all lookup main
 * ```
 * `ip route show table 900` (WiFi, 게이트웨이 있음):
 * ```
 * default via 192.168.0.1 dev wlan0
 * ```
 * `ip route show table 900` (셀 P2P, 게이트웨이 없음):
 * ```
 * default dev rmnet_data0 scope link
 * ```
 * 빈 테이블: 출력 없음(빈 문자열).
 */
object RouteParsers {

    /**
     * `ip rule show` 파싱 결과 1줄. pref(우선순위)와 lookup 테이블명만 관심(§7.6 — 우리 규칙 존재 대조).
     *
     * @param pref  규칙 우선순위(콜론 앞 숫자). @param lookupTable lookup 대상 테이블명(없으면 null).
     * @param raw   원본 줄(디버깅·낯선 항목 보존).
     */
    data class RuleLine(val pref: Int, val lookupTable: String?, val raw: String)

    /**
     * `ip route show table N` 의 default 경로 파싱 결과(§7.6·§7.4). via(게이트웨이)·dev(iface).
     *
     * @param iface  dev 뒤 인터페이스명(필수 — 없으면 이 데이터 자체를 만들지 않음).
     * @param gateway via 뒤 게이트웨이 IPv4(P2P면 null).
     * @param raw    원본 줄.
     */
    data class DefaultRoute(val iface: String, val gateway: String?, val raw: String)

    /**
     * `ip rule show` 전체 파싱 → RuleLine 목록. 낯선/파싱 불가 줄은 pref 를 못 읽으면 스킵하되,
     * pref 만 읽히면 lookupTable=null 로 보존한다(낯선 항목도 목록엔 남겨 진단 가능하게).
     * 빈 입력 → 빈 목록.
     */
    fun parseRules(output: String): List<RuleLine> =
        output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line -> parseRuleLine(line) }
            .toList()

    /** 한 줄 파싱: `"1010:   from all lookup 900"`. 콜론 앞이 정수가 아니면 null(스킵). */
    private fun parseRuleLine(line: String): RuleLine? {
        val colon = line.indexOf(':')
        if (colon <= 0) return null
        val pref = line.substring(0, colon).trim().toIntOrNull() ?: return null
        val rest = line.substring(colon + 1).trim()
        // "lookup <table>" 토큰 추출. 테이블명은 숫자(900) 또는 이름(main/local/legacy_system 등).
        val tokens = rest.split(Regex("\\s+"))
        val lookupIdx = tokens.indexOf("lookup")
        val table = if (lookupIdx >= 0 && lookupIdx + 1 < tokens.size) tokens[lookupIdx + 1] else null
        return RuleLine(pref = pref, lookupTable = table, raw = line)
    }

    /**
     * 우리 규칙(pref 1010, lookup 900)이 존재하는지 판정(§7.6 diff 입력).
     * @param table 대조 테이블(기본 900). @param pref 대조 우선순위(기본 1010).
     */
    fun hasFromAllRule(
        rules: List<RuleLine>,
        pref: Int = RouteCommands.PREF_FROM_ALL,
        table: Int = RouteCommands.TABLE,
    ): Boolean = rules.any { it.pref == pref && it.lookupTable == table.toString() }

    /**
     * PC(테더) 규칙(pref 1000, lookup 900)이 존재하는지 판정(§7.6·§7.3 Phase 4).
     * pref 1000 + lookup 900 이면 iif 여부와 무관하게 우리 규칙으로 본다(우리는 이 pref 를 하나만 설치).
     */
    fun hasIifTetherRule(
        rules: List<RuleLine>,
        pref: Int = RouteCommands.PREF_IIF_TETHER,
        table: Int = RouteCommands.TABLE,
    ): Boolean = rules.any { it.pref == pref && it.lookupTable == table.toString() }

    /**
     * `iptables -t nat -S` 출력에서 ADAPT_NAT 체인이 POSTROUTING 에 링크됐는지 판정(§7.6·§7.3 Phase 4).
     * 예 링크 줄: `-A POSTROUTING -j ADAPT_NAT`. 체인만 생성(-N)되고 링크가 빠지면 PC NAT 이 무효라
     * 링크 존재를 핵심 지표로 본다.
     */
    fun hasNatChainLinked(output: String, chain: String = RouteCommands.NAT_CHAIN): Boolean =
        output.lineSequence()
            .map { it.trim() }
            .any { it.startsWith("-A POSTROUTING") && it.endsWith("-j $chain") }

    /**
     * `ip route show table N` 에서 default 경로 1건 파싱(§7.4·§7.6). default 줄이 없으면 null(빈 테이블).
     * 여러 default 가 있으면 첫 줄만(우리는 단일 default 만 설치).
     */
    fun parseDefaultRoute(output: String): DefaultRoute? {
        val line = output.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("default") }
            ?: return null
        val tokens = line.split(Regex("\\s+"))
        val devIdx = tokens.indexOf("dev")
        val iface = if (devIdx >= 0 && devIdx + 1 < tokens.size) tokens[devIdx + 1] else return null
        val viaIdx = tokens.indexOf("via")
        val gateway = if (viaIdx >= 0 && viaIdx + 1 < tokens.size) tokens[viaIdx + 1] else null
        return DefaultRoute(iface = iface, gateway = gateway, raw = line)
    }

    /**
     * `ip route get 8.8.8.8` 출력에서 실제 선택된 dev(iface) 추출(§7.4-5a VERIFY).
     * 예: `8.8.8.8 via 192.168.0.1 dev wlan0 src 192.168.0.42 uid 0` → "wlan0".
     * dev 토큰이 없으면 null(검증 실패로 취급).
     */
    fun parseRouteGetDev(output: String): String? {
        val line = output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        val tokens = line.split(Regex("\\s+"))
        val devIdx = tokens.indexOf("dev")
        return if (devIdx >= 0 && devIdx + 1 < tokens.size) tokens[devIdx + 1] else null
    }

    // ────────────────────────── conntrack 확장 탐색 파싱 (§7.7·F11) ──────────────────────────

    /**
     * `ls -d <후보들>` 출력에서 **첫 유효 절대경로** 1건 추출(§7.7 conntrack 대체 경로 탐색).
     * ls 는 존재하는 경로만 한 줄씩 출력한다(에러는 `2>/dev/null` 로 폐기). 절대경로(`/` 시작) +
     * 주입 가드([RouteCommands.Guard.isPath]) 통과 줄만 취한다 — 셸 출력 유래 문자열의 방어.
     * 없으면 null(생략/다음 후보로).
     */
    fun firstExistingPath(output: String): String? =
        output.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("/") && RouteCommands.Guard.isPath(it) }

    /**
     * `busybox <applet> --help` 출력으로 applet **존재만** 판정(§7.7). busybox 는 미컴파일 applet 에
     * "applet not found" 를 낸다(busybox 자체 부재면 셸이 "not found"). 그 신호가 없으면 존재로 본다
     * (best-effort — `--help` 의 rc 는 applet마다 0/1 편차라 무시하고 출력 텍스트로 판정).
     */
    fun busyboxAppletPresent(output: String, @Suppress("UNUSED_PARAMETER") exitCode: Int): Boolean {
        val o = output.lowercase()
        return !(o.contains("applet not found") || o.contains("not found") || o.contains("no such file"))
    }
}
