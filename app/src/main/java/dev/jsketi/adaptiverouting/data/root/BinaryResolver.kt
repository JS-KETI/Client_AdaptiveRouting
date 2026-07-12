package dev.jsketi.adaptiverouting.data.root

/**
 * 시작 바이너리 점검·**확장 탐색** (산출물 A §7.7·F11 — 전환 갭 최소화).
 *
 * 기존 점검은 `command -v <bin>`(시스템 PATH)만 봤다. Pixel 8a 처럼 conntrack 가 PATH에 없는 기기에서도
 * 사용자가 Magisk 모듈/vendor 로 넣은 conntrack 를 **자동 발견**하도록 탐색을 넓히고, 끝내 없을 때를 대비해
 * iproute2 `ss` 존재도 함께 확인한다(§7.4-4 B — 폰 자체 소켓 강제 종료 fallback).
 *
 * ## 순수/부수효과 분리 (지침 §2)
 * 탐색할 **명령 문자열**은 전부 [RouteCommands](순수·주입 가드)에서, **출력 파싱**은 [RouteParsers](순수)에서
 * 만든다. 이 객체는 그 둘을 [RootShell] 로 엮는 얇은 오케스트레이션이라 [FakeRootShell] 로 결정론적 검증
 * 가능하다(각 명령에 응답을 스크립팅해 선택 로직을 관찰).
 *
 * ## conntrack 탐색 우선순위 (§7.7)
 *  1) `command -v conntrack` — 시스템 PATH(/system/bin 등). 발견 시 "conntrack".
 *  2) `ls -d <후보 절대경로> <Magisk 글롭>` — PATH 밖의 vendor/xbin/Magisk 모듈. 첫 존재 경로(절대경로).
 *  3) `busybox conntrack --help` — busybox applet(존재만 확인). 발견 시 "busybox conntrack".
 *  4) 모두 실패 → null(F11 flush 생략 or ss fallback).
 */
object BinaryResolver {

    /** 시작 시 1회 전체 점검(§7.7·§9). su 없으면 첫 exec 가 sessionError → 전부 false/null(모니터 전용 F6). */
    suspend fun resolve(shell: RootShell): BinaryCheck {
        val ip = shell.exec(RouteCommands.commandExists("ip")).ok
        val iptables = shell.exec(RouteCommands.commandExists("iptables")).ok
        val sysctl = shell.exec(RouteCommands.commandExists("sysctl")).ok
        val conntrack = resolveConntrack(shell)
        val ss = resolveSs(shell)
        return BinaryCheck(
            ip = ip,
            iptables = iptables,
            sysctl = sysctl,
            conntrackInvocation = conntrack,
            ssInvocation = ss,
        )
    }

    /**
     * conntrack 호출형 탐색(§7.7). PATH → 대체 절대경로/Magisk 글롭 → busybox applet 순. 못 찾으면 null.
     * 반환 문자열은 그대로 [RouteCommands.conntrackFlush] 에 삽입되며 거기서 주입 가드 재검증된다.
     */
    suspend fun resolveConntrack(shell: RootShell): String? {
        // 1) 시스템 PATH. rc==0 && stdout 비지 않음(경로) → 발견.
        val onPath = shell.exec(RouteCommands.commandExists("conntrack"))
        if (onPath.ok && onPath.stdout.isNotBlank()) return "conntrack"

        // 2) 대체 절대경로 + Magisk 모듈 글롭(ls 한 번). 첫 존재 경로를 절대경로로 사용.
        val ls = shell.exec(
            RouteCommands.lsExisting(RouteCommands.CONNTRACK_PATHS, RouteCommands.CONNTRACK_MODULE_GLOB),
        )
        RouteParsers.firstExistingPath(ls.stdout)?.let { return it }

        // 3) busybox applet(존재만 확인). busybox 자체가 PATH에 있어야 시도.
        if (shell.exec(RouteCommands.commandExists("busybox")).ok) {
            val help = shell.exec(RouteCommands.busyboxApplet("conntrack"))
            if (RouteParsers.busyboxAppletPresent(help.stdout, help.exitCode)) return "busybox conntrack"
        }
        return null
    }

    /**
     * ss(iproute2) 호출형 탐색 — conntrack 부재 시 폰 자체 established 소켓 강제 종료 fallback(§7.4-4 B).
     * 이 폰엔 `ip` 가 있어 `ss` 도 있을 확률이 높다. PATH만 확인(ss 는 통상 /system/bin). 부재 시 null.
     */
    suspend fun resolveSs(shell: RootShell): String? =
        if (shell.exec(RouteCommands.commandExists("ss")).ok) "ss" else null
}
