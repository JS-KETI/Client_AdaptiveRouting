package dev.jsketi.adaptiverouting.data.root

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BinaryResolverTest {
    private fun shell(help: String, cmdPresent: Boolean = true, ipPresent: Boolean = true) = FakeRootShell { command ->
        when (command) {
            "command -v cmd" -> ShellResult("/system/bin/cmd", if (cmdPresent) 0 else 1)
            "command -v ip" -> ShellResult("/system/bin/ip", if (ipPresent) 0 else 1)
            "cmd wifi help" -> ShellResult(help, 0)
            else -> ShellResult("", 1)
        }
    }

    @Test
    fun `두 score 명령이 help에 있으면 전환 가능`() = runBlocking {
        val result = BinaryResolver.resolve(shell("set-connected-score\nreset-connected-score"))
        assertTrue(result.wifiScoreControl)
        assertTrue(result.ipRuleInspection)
        assertTrue(result.canSwitch)
    }

    @Test
    fun `OEM이 score 명령을 제거하면 전환 불가`() = runBlocking {
        val result = BinaryResolver.resolve(shell("status\nset-wifi-enabled"))
        assertFalse(result.wifiScoreControl)
        assertFalse(result.canSwitch)
    }

    @Test
    fun `ip 부재는 테더 검증만 비활성화`() = runBlocking {
        val result = BinaryResolver.resolve(
            shell("set-connected-score\nreset-connected-score", ipPresent = false),
        )
        assertTrue(result.canSwitch)
        assertFalse(result.ipRuleInspection)
    }
}
