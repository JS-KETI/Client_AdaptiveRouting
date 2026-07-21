package dev.jsketi.adaptiverouting.data.preference

import dev.jsketi.adaptiverouting.data.root.FakeRootShell
import dev.jsketi.adaptiverouting.data.root.ShellResult
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RootNetworkPreferenceSwitcherTest {
    private data class MutableFixtureState(
        var defaultPath: NetworkPath = NetworkPath.WIFI,
        var now: Long = 0L,
        var wifiSession: Long = 1L,
    )

    private data class Fixture(
        val switcher: RootNetworkPreferenceSwitcher,
        val shell: FakeRootShell,
        val state: MutableFixtureState,
    )

    private fun fixture(unboundProbe: () -> Boolean = { true }): Fixture {
        val state = MutableFixtureState()
        val shell = FakeRootShell { command ->
            when (command) {
                NetworkPreferenceCommands.forceCellular() -> {
                    state.defaultPath = NetworkPath.CELLULAR
                    ShellResult("Updating score", 0)
                }
                NetworkPreferenceCommands.restoreDefault() -> {
                    state.defaultPath = NetworkPath.WIFI
                    ShellResult("", 0)
                }
                NetworkPreferenceCommands.ipRuleShow() -> ShellResult(
                    "21000: from all iif ncm0 lookup ${if (state.defaultPath == NetworkPath.WIFI) "wlan0" else "rmnet1"}",
                    0,
                )
                else -> ShellResult("", 0)
            }
        }
        val lease = Files.createTempDirectory("preference-switcher").resolve("lease").toFile()
        val switcher = RootNetworkPreferenceSwitcher(
            shell = shell,
            targetIface = { if (it == NetworkPath.WIFI) "wlan0" else "rmnet1" },
            handlePresent = { true },
            boundProbeOk = { true },
            unboundProbeOk = { unboundProbe() },
            osDefaultPath = { state.defaultPath },
            tetherIface = { "ncm0" },
            wifiSessionId = { state.wifiSession },
            capabilities = { PreferenceCapabilities(true, true) },
            leaseFile = lease,
            leasePathForRoot = "/data/user/0/dev.jsketi.adaptiverouting/files/test-lease",
            config = PreferenceSwitchConfig(
                verifyTimeoutMs = 100L,
                verifyPollMs = 10L,
                rollbackTimeoutMs = 50L,
                failsafeLeaseMs = 10_000L,
                failsafeRefreshMs = 5_000L,
                reapplyCooldownMs = 100L,
            ),
            nowMs = { state.now },
            waitMs = { state.now += it },
        )
        return Fixture(switcher, shell, state)
    }

    @Test
    fun `셀 요청은 score 0과 default-netd-probe 검증을 거친다`() = runBlocking {
        val f = fixture()
        val result = f.switcher.apply(NetworkPath.CELLULAR, "test")
        assertEquals(PreferenceSwitchResult.SUCCESS, result)
        assertEquals(NetworkPath.CELLULAR, f.switcher.applied.value)
        assertTrue(f.shell.executed.contains(NetworkPreferenceCommands.forceCellular()))
        assertTrue(f.shell.executed.any { it.startsWith("nohup sh -c") })
        assertTrue(f.shell.executed.contains(NetworkPreferenceCommands.ipRuleShow()))
    }

    @Test
    fun `비바인딩 프로브 실패는 이전 WiFi로 롤백한다`() = runBlocking {
        val f = fixture(unboundProbe = { false })
        val result = f.switcher.apply(NetworkPath.CELLULAR, "test")
        assertEquals(PreferenceSwitchResult.VERIFY_FAIL, result)
        assertEquals(NetworkPath.WIFI, f.switcher.applied.value)
        assertEquals(NetworkPreferenceCommands.restoreDefault(), f.shell.executed.last { it.startsWith("cmd wifi") })
    }

    @Test
    fun `prepare는 stale score와 구형 S1을 청소한다`() = runBlocking {
        val f = fixture()
        assertTrue(f.switcher.prepare())
        assertTrue(f.shell.executed.contains("ip rule del pref 1000"))
        assertTrue(f.shell.executed.contains("ip route flush table 900"))
        assertEquals(null, f.switcher.applied.value)
    }

    @Test
    fun `CELLULAR 유지 중 WiFi 세션이 바뀌면 score를 재적용한다`() = runBlocking {
        val f = fixture()
        assertEquals(PreferenceSwitchResult.SUCCESS, f.switcher.apply(NetworkPath.CELLULAR, "test"))
        val before = f.shell.executed.count { it == NetworkPreferenceCommands.forceCellular() }
        f.state.wifiSession = 2L
        f.state.now += 1_000L

        val result = f.switcher.reconcile()

        assertEquals(1, result.reapplied)
        assertEquals(before + 1, f.shell.executed.count { it == NetworkPreferenceCommands.forceCellular() })
    }
}
