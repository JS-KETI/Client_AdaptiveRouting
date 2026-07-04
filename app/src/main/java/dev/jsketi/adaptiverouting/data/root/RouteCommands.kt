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

    // ────────────────────────── CONNTRACK (§7.4-4) ──────────────────────────

    /** 낡은 NAT 매핑·구경로 고착 세션 정리(§7.4-4). conntrack 부재 기기(F11)는 호출부가 생략. */
    fun conntrackFlush(): String = "conntrack -F"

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

    // ────────────────────────── 바이너리 점검 (§7.7·F11) ──────────────────────────

    /** 바이너리 존재 확인(`command -v`). 부재 시 RC≠0(§7.7 시작 점검). */
    fun commandExists(binary: String): String {
        // binary 는 코드 내 상수(ip/iptables/conntrack/sysctl)이나 방어적 검증.
        require(binary.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
            "허용되지 않은 바이너리명: '$binary'"
        }
        return "command -v $binary"
    }
}
