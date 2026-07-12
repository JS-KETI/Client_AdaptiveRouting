package dev.jsketi.adaptiverouting.data.root

/**
 * 라우팅 셸 명령 문자열 생성 — **순수 함수/객체** (산출물 A §7.2·§7.4·§13).
 *
 * 지침 §2 "명령 문자열 생성을 순수 함수/객체(RouteCommands)로 분리(유닛 테스트 대상)".
 * 안드로이드 의존성 0 — [RouteCommandsTest] 가 문자열 정확성·주입 가드를 결정론적으로 검증한다.
 *
 * ## 전략 S1 (§7.1) — 전용 테이블 900 + 고우선순위 ip rule
 * netd 규칙(pref ≥ 10000)보다 앞선 pref 1010 규칙 하나가 폰 자체 트래픽의 기본 경로 스위치다.
 * 테이블 900 이 비면 두 규칙 모두 폴스루 → stock 동작(fail-open, §1). 원복은 규칙 삭제 2줄.
 *
 * ## 주입 가드 (§13)
 * 외부(LinkProperties)에서 온 iface명·게이트웨이 IP 는 반드시 [Guard] 로 검증한 뒤에만 템플릿에 삽입한다.
 * 검증 실패 시 [IllegalArgumentException] 을 던져 **명령을 생성조차 하지 않는다**(호출부가 이벤트 기록 후 미실행).
 * iface: `[a-z0-9_.-]+` 화이트리스트, IPv4: 4옥텟 0~255. 셸 메타문자(;·&·|·$·백틱·공백)는 화이트리스트에서 원천 배제.
 *
 * ## Phase 4 확장 여지 (지침 ※)
 * pref 1000 iif <tether> 규칙·NAT 체인(ADAPT_NAT MASQUERADE)·DNAT/MSS·IPv6 차단은 Phase 4 범위다.
 * 여기서는 pref 1010(from all) + table 900 default + (선택) ip_forward 만 다루고, 나머지는
 * [DesiredState] 의 확장 필드(natInstall 등)로 자리만 남긴다.
 */
object RouteCommands {

    /** 본 앱 소유 라우팅 테이블 번호(§7.2). netd 가 관리하지 않는 우리 소유 테이블. */
    const val TABLE = 900

    /** 폰 자체 트래픽(시스템 전체 전환) 규칙 우선순위(§7.2 pref 1010 from all). */
    const val PREF_FROM_ALL = 1010

    /**
     * 인자 주입 가드 (§13). iface명·IPv4 형식만 통과시킨다. 셸 미경유가 원칙이나(소켓 API), ip/iptables 는
     * 셸 문자열이므로 화이트리스트로 메타문자를 원천 차단한다.
     */
    object Guard {
        // iface: 소문자·숫자·밑줄·점·하이픈. rmnet_data0·wlan0·ccmni0·eth0·usb0 등 기기 편차 흡수(§7.2).
        private val IFACE = Regex("^[a-z0-9_.-]+$")

        /** iface명 검증. 실패 시 [IllegalArgumentException]. 길이 상한(IFNAMSIZ 15)도 방어. */
        fun requireIface(name: String): String {
            require(name.length in 1..15 && IFACE.matches(name)) {
                "허용되지 않은 iface명(주입 가드 §13): '$name'"
            }
            return name
        }

        /** IPv4 리터럴 검증(게이트웨이). 4옥텟 0~255. 실패 시 [IllegalArgumentException]. */
        fun requireIpv4(ip: String): String {
            require(isIpv4(ip)) { "허용되지 않은 IPv4(주입 가드 §13): '$ip'" }
            return ip
        }

        /** IPv4 리터럴 형식 판정(예외 없음, 검증용). */
        fun isIpv4(ip: String): Boolean {
            val parts = ip.split('.')
            if (parts.size != 4) return false
            return parts.all { p ->
                p.isNotEmpty() && p.length <= 3 && p.all(Char::isDigit) && p.toInt() in 0..255
            }
        }

        /** iface명 형식 판정(예외 없음, 검증용). */
        fun isIface(name: String): Boolean = name.length in 1..15 && IFACE.matches(name)

        // ── 바이너리 호출 경로 가드 (§7.7 conntrack 확장 탐색·§13) ──
        // 절대경로/호출형 토큰: 영숫자·`_ / . : -` 만. 셸 메타문자(공백·;·&·|·$·백틱·글롭 *)는 원천 배제.
        private val BIN_PATH = Regex("^[a-zA-Z0-9_/.:-]+$")
        // 탐색 후보(글롭 `*` 허용) — ls 입력 상수의 방어 검증 전용(외부 입력 아님).
        private val GLOB_PATH = Regex("^[a-zA-Z0-9_/.:*-]+$")

        /** 바이너리 절대경로/이름 토큰 형식 판정(글롭 불허). 길이 상한 128. */
        fun isPath(s: String): Boolean = s.length in 1..128 && BIN_PATH.matches(s)

        /** 탐색 후보 경로 형식 판정(글롭 `*` 허용). ls 입력 상수 방어 검증용. */
        fun isGlobPath(s: String): Boolean = s.length in 1..128 && GLOB_PATH.matches(s)

        /**
         * 바이너리 호출형 판정: 단일 경로("conntrack"·"/system/bin/conntrack") 또는
         * 2토큰 applet 형("busybox conntrack"). 각 토큰이 [isPath] 를 만족해야 한다.
         */
        fun isBinaryInvocation(inv: String): Boolean {
            val tokens = inv.trim().split(Regex("\\s+"))
            return tokens.size in 1..2 && tokens.all { isPath(it) }
        }

        /**
         * 바이너리 호출형 검증(내부 공백 1칸 정규화 후 반환). 실패 시 [IllegalArgumentException] —
         * 셸 출력 유래 경로가 명령에 삽입되기 전 마지막 방어선(명령 미생성).
         */
        fun requireBinaryInvocation(inv: String): String {
            require(isBinaryInvocation(inv)) { "허용되지 않은 바이너리 호출형(주입 가드 §13): '$inv'" }
            return inv.trim().replace(Regex("\\s+"), " ")
        }
    }

    // ────────────────────────── setup / teardown (§7.2, 멱등) ──────────────────────────

    /**
     * pref 1010 규칙 존재 확인용 파싱은 파서가 담당한다. 여기서는 add/del 명령만.
     * `ip rule add` 는 중복 추가 시 커널이 동일 규칙을 하나 더 만든다 — 멱등을 위해 setup 전에 항상
     * [ruleDelFromAll] 로 청소 후 add 한다(add 만 반복하면 규칙이 쌓인다). 호출부(RouteSwitcher.setup)가 순서를 보장.
     */
    fun ruleAddFromAll(): String = "ip rule add pref $PREF_FROM_ALL from all lookup $TABLE"

    /** pref 1010 규칙 삭제(원복·멱등 청소). 규칙이 없으면 RC≠0 이나 무해(호출부가 관용). */
    fun ruleDelFromAll(): String = "ip rule del pref $PREF_FROM_ALL"

    /** 테이블 900 전체 비우기(teardown — 폴스루로 stock 복귀, §7.2). */
    fun routeFlushTable(): String = "ip route flush table $TABLE"

    /** ip_forward 활성(§7.3 선설치 — 폰 자체 전환에는 불필요하나 테더 forward 대비 멱등 설치). */
    fun sysctlIpForward(on: Boolean): String = "sysctl -w net.ipv4.ip_forward=${if (on) 1 else 0}"

    // ────────────────────────── ROUTE (§7.4-3) ──────────────────────────

    /**
     * 테이블 900 의 default 경로 교체 (§7.4-3). **LinkProperties 의 RouteInfo 형태 그대로**(§7.2 하드코딩 금지):
     *  - WiFi: 게이트웨이 있음 → `ip route replace default via <gw> dev <iface> table 900`
     *  - 셀(P2P): 게이트웨이 없음 → `ip route replace default dev <iface> table 900` (via 생략)
     *
     * `route replace` 는 있으면 교체·없으면 추가 → 멱등. iface·gw 는 [Guard] 로 검증 후 삽입.
     *
     * @param iface 대상 인터페이스명(검증됨). @param gateway 게이트웨이 IPv4(null=P2P, via 생략).
     */
    fun routeReplaceDefault(iface: String, gateway: String?): String {
        val ifaceOk = Guard.requireIface(iface)
        return if (gateway != null) {
            val gwOk = Guard.requireIpv4(gateway)
            "ip route replace default via $gwOk dev $ifaceOk table $TABLE"
        } else {
            "ip route replace default dev $ifaceOk table $TABLE"
        }
    }

    // ────────────────────────── CONNTRACK / 세션 정리 (§7.4-4) ──────────────────────────

    /**
     * 낡은 NAT 매핑·구경로 고착 세션 정리(§7.4-4). [invocation] 은 확장 탐색(§7.7)으로 발견된 conntrack
     * 호출형("conntrack"·절대경로·"busybox conntrack")이며 [Guard.requireBinaryInvocation] 로 재검증한다
     * (방어적 — 셸 출력 유래 경로의 주입 차단). 부재 기기(F11)는 호출부가 [sessionFlushCommand] 로
     * ss fallback 또는 생략을 고른다.
     *
     * 주의: conntrack 은 폰 자체 세션은 물론 **NAT된 PC 트래픽(Phase 4)의 매핑까지** 정리한다 — 이것이
     * ss -K fallback(폰 자체 소켓 한정)과의 결정적 차이다.
     */
    fun conntrackFlush(invocation: String = "conntrack"): String {
        val inv = Guard.requireBinaryInvocation(invocation)
        return "$inv -F"
    }

    /** `ss -K` 대상 established 상태 셀렉터(기본값). 과도하면 좁힐 수 있게 상수화(§7.4-4 B). */
    const val SS_KILL_STATE: String = "established"

    /**
     * iproute2 `ss -K` 로 기존 established TCP 소켓을 강제 종료해 새 경로 재연결을 유도한다
     * (§7.4-4 B — conntrack 가 **끝내 없을 때**의 best-effort fallback).
     *
     * ## 한계·근거 (중요)
     *  - `ss -K` 는 **폰 자체 소켓에만** 유효하다. **NAT된 PC 트래픽(Phase 4)엔 conntrack 가 여전히 필요**하다
     *    (커널 conntrack 테이블의 낡은 NAT 매핑은 소켓 종료로 지워지지 않는다).
     *  - `ip route replace` 는 atomic 이라 **새 연결은 이미 seamless**(gap≈0)다. 이 명령은 구경로에 고착된
     *    **기존 연결의 재홈(re-home)을 돕는 보조**일 뿐, 전환 자체의 필수 단계가 아니다.
     *  - 커널이 `-K`(SOCK_DESTROY, CONFIG_INET_DIAG_DESTROY) 미지원이면 실패해도 무해 — 호출부가 rc 무시(로그만).
     *
     * @param invocation ss 호출형(검증됨, 기본 "ss"). @param state 종료 대상 상태(기본 established).
     */
    fun ssKill(invocation: String = "ss", state: String = SS_KILL_STATE): String {
        val inv = Guard.requireBinaryInvocation(invocation)
        require(state.isNotEmpty() && state.all { it.isLetterOrDigit() || it == '-' }) {
            "허용되지 않은 ss state(주입 가드 §13): '$state'"
        }
        return "$inv -K state $state"
    }

    /**
     * CONNTRACK 단계(§7.4-4)에서 실행할 세션 정리 명령을 우선순위로 고른다(전환 갭 최소화).
     *  1) `conntrack -F` (발견 시) — 폰 자체 + NAT(PC, Phase 4) 매핑 모두 정리.
     *  2) `ss -K state established` (conntrack 부재·ss 존재) — 폰 자체 소켓만(best-effort).
     *  3) `null` — 둘 다 없음 → 생략(현행 F11, 세션 정리를 커널 타임아웃에 위임).
     *
     * @return 실행할 명령 문자열 또는 null(생략). 순수 — apply/rollback 이 동일 로직을 공유한다.
     */
    fun sessionFlushCommand(conntrackInvocation: String?, ssInvocation: String?): String? = when {
        conntrackInvocation != null -> conntrackFlush(conntrackInvocation)
        ssInvocation != null -> ssKill(ssInvocation)
        else -> null
    }

    // ────────────────────────── VERIFY (§7.4-5a) ──────────────────────────

    /** 폰 자체 경로 확인용 — `ip route get 8.8.8.8` 의 dev 가 대상 iface 인지 파서로 대조(§7.4-5a). */
    fun routeGet(target: String = "8.8.8.8"): String {
        // target 은 상수(8.8.8.8)이나 방어적으로 검증(외부 주입 확장 대비).
        Guard.requireIpv4(target)
        return "ip route get $target"
    }

    // ────────────────────────── reconcile 파싱 입력 (§7.6) ──────────────────────────

    /** 현 ip rule 목록 덤프(§7.6 reconcile). 파서가 pref 1010 존재를 대조. */
    fun ruleShow(): String = "ip rule show"

    /** 테이블 900 경로 덤프(§7.6 reconcile). 파서가 default 경로의 iface·gw 를 대조. */
    fun routeShowTable(): String = "ip route show table $TABLE"

    // ────────────────────────── 바이너리 점검·탐색 (§7.7·F11) ──────────────────────────

    /** 바이너리 존재 확인(`command -v`). 부재 시 RC≠0(§7.7 시작 점검). 시스템 PATH만 본다. */
    fun commandExists(binary: String): String {
        // binary 는 코드 내 상수(ip/iptables/conntrack/sysctl/ss/busybox)이나 방어적 검증.
        require(binary.isNotEmpty() && binary.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
            "허용되지 않은 바이너리명: '$binary'"
        }
        return "command -v $binary"
    }

    /**
     * conntrack 대체 탐색 후보 절대경로(§7.7 — 시스템 PATH에 없을 때). 사용자가 Magisk 모듈/vendor 로
     * conntrack 를 넣으면 자동 발견되게 한다. `/system/bin` 은 통상 PATH에 있어 `command -v` 가 먼저 잡지만,
     * PATH 편차 대비 후보에도 포함한다.
     */
    val CONNTRACK_PATHS: List<String> = listOf(
        "/system/bin/conntrack",
        "/system/xbin/conntrack",
        "/vendor/bin/conntrack",
    )

    /** Magisk 모듈에 동봉된 conntrack 글롭(§7.7 — PATH 밖. 셸이 확장, ls 한 번으로 탐색). */
    const val CONNTRACK_MODULE_GLOB: String = "/data/adb/modules/*/system/bin/conntrack"

    /**
     * 후보 절대경로/글롭을 `ls -d` 한 번으로 탐색(§7.7 확장 탐색). 존재하는 경로만 stdout 한 줄씩,
     * 없으면 빈 출력(에러는 `2>/dev/null` 로 폐기, rc≠0 무해). 글롭은 셸이 확장한다.
     * 후보는 코드 내 상수지만 방어적으로 글롭 화이트리스트 검증([Guard.isGlobPath]).
     */
    fun lsExisting(paths: List<String>, glob: String? = null): String {
        val all = paths + listOfNotNull(glob)
        require(all.isNotEmpty()) { "탐색 후보가 비었음" }
        all.forEach { require(Guard.isGlobPath(it)) { "허용되지 않은 탐색 경로(주입 가드 §13): '$it'" } }
        return "ls -d ${all.joinToString(" ")} 2>/dev/null"
    }

    /**
     * busybox applet 존재만 확인(§7.7 — `busybox <applet> --help`, 비파괴적). 미컴파일 applet 은
     * "applet not found" 를 내며, 호출부([RouteParsers.busyboxAppletPresent])가 출력으로 판정한다.
     */
    fun busyboxApplet(applet: String): String {
        require(applet.isNotEmpty() && applet.all { it.isLetterOrDigit() }) {
            "허용되지 않은 applet: '$applet'"
        }
        return "busybox $applet --help"
    }
}
