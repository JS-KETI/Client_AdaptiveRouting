package dev.jsketi.adaptiverouting.data.root

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BinaryResolver] conntrack 확장 탐색·ss fallback 선택 로직 유닛 테스트 (산출물 A §7.7·§7.4-4 B, 지침 §4).
 *
 * 페이크 [FakeRootShell] 로 각 탐색 명령(command -v / ls -d / busybox --help)에 응답을 스크립팅해,
 * 브리프가 요구한 경우별 선택을 검증한다:
 *   시스템 있음 / 대체경로만 / busybox만 / 전부 없음+ss 있음 / 전부 없음+ss도 없음.
 */
class BinaryResolverTest {

    /**
     * @param present        `command -v <bin>` 이 PATH에서 찾을 바이너리(비면 rc≠0).
     * @param lsPaths        `ls -d ...` 가 반환할(=존재하는) 절대경로들(비면 빈 출력·rc≠0).
     * @param busyboxApplets busybox 가 컴파일해 가진 applet(그 외엔 "applet not found").
     */
    private fun shellWith(
        present: Set<String> = emptySet(),
        lsPaths: List<String> = emptyList(),
        busyboxApplets: Set<String> = emptySet(),
    ) = FakeRootShell { cmd ->
        when {
            cmd.startsWith("command -v ") -> {
                val bin = cmd.removePrefix("command -v ").trim()
                if (bin in present) ShellResult("/system/bin/$bin", 0) else ShellResult("", 1)
            }
            cmd.startsWith("ls -d ") ->
                if (lsPaths.isEmpty()) ShellResult("", 1) else ShellResult(lsPaths.joinToString("\n"), 0)
            cmd.startsWith("busybox ") && cmd.endsWith("--help") -> {
                val applet = cmd.removePrefix("busybox ").removeSuffix(" --help").trim()
                if (applet in busyboxApplets) ShellResult("BusyBox v1.36 usage: $applet ...", 0)
                else ShellResult("$applet: applet not found", 127)
            }
            else -> ShellResult("", 0)
        }
    }

    @Test
    fun `시스템 PATH 에 conntrack 있으면 conntrack 선택`() = runBlocking {
        val bin = BinaryResolver.resolve(shellWith(present = setOf("conntrack", "ss")))
        assertEquals("conntrack", bin.conntrackInvocation)
        assertEquals("conntrack -F", bin.sessionFlushCommand())   // conntrack 우선(ss 있어도)
    }

    @Test
    fun `PATH 없고 대체 절대경로만 있으면 그 경로 선택`() = runBlocking {
        val bin = BinaryResolver.resolve(shellWith(present = setOf("ss"), lsPaths = listOf("/vendor/bin/conntrack")))
        assertEquals("/vendor/bin/conntrack", bin.conntrackInvocation)
        assertEquals("/vendor/bin/conntrack -F", bin.sessionFlushCommand())
    }

    @Test
    fun `Magisk 모듈 글롭 경로도 발견`() = runBlocking {
        val path = "/data/adb/modules/conntrack-tools/system/bin/conntrack"
        assertEquals(path, BinaryResolver.resolveConntrack(shellWith(lsPaths = listOf(path))))
    }

    @Test
    fun `busybox conntrack applet 만 있으면 busybox conntrack 선택`() = runBlocking {
        val inv = BinaryResolver.resolveConntrack(shellWith(present = setOf("busybox"), busyboxApplets = setOf("conntrack")))
        assertEquals("busybox conntrack", inv)
    }

    @Test
    fun `busybox 있어도 conntrack applet 없으면 미발견`() = runBlocking {
        assertNull(BinaryResolver.resolveConntrack(shellWith(present = setOf("busybox"))))
    }

    @Test
    fun `conntrack 전부 부재·ss 존재면 ss fallback`() = runBlocking {
        val bin = BinaryResolver.resolve(shellWith(present = setOf("ss")))
        assertNull(bin.conntrackInvocation)
        assertEquals("ss", bin.ssInvocation)
        assertEquals("ss -K state established", bin.sessionFlushCommand())
    }

    @Test
    fun `conntrack·ss 전부 부재면 세션 정리 생략(F11)`() = runBlocking {
        val bin = BinaryResolver.resolve(shellWith())
        assertNull(bin.conntrackInvocation)
        assertNull(bin.ssInvocation)
        assertNull("둘 다 없으면 sessionFlushCommand=null(생략)", bin.sessionFlushCommand())
    }

    @Test
    fun `ip 존재 여부가 canSwitch 를 결정`() = runBlocking {
        assertTrue(BinaryResolver.resolve(shellWith(present = setOf("ip"))).canSwitch)
        assertFalse(BinaryResolver.resolve(shellWith()).canSwitch)
    }
}
