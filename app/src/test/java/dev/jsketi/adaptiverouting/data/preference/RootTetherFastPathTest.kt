package dev.jsketi.adaptiverouting.data.preference

import dev.jsketi.adaptiverouting.data.root.FakeRootShell
import dev.jsketi.adaptiverouting.data.root.ShellResult
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootTetherFastPathTest {
    private data class ShellState(
        var captureInstalled: Boolean = false,
        var routeIface: String? = null,
    )

    @Test
    fun `activation prepares forwarding before the capture rule and releases capture first`() = runBlocking {
        val state = ShellState()
        val shell = fastPathShell(state, bpfEnabled = false)
        val fastPath = fastPath(shell)

        fastPath.reconcile()
        val start = shell.executed.size
        assertTrue(fastPath.activate(NetworkPath.CELLULAR).active)
        val activation = shell.executed.drop(start)

        assertTrue(
            activation.indexOfFirst { it == TetherFastPathCommands.routeReplace(CELLULAR) } <
                activation.indexOfFirst { it == TetherFastPathCommands.captureRuleAdd(TETHER) },
        )
        assertTrue(
            activation.indexOfFirst { it == TetherFastPathCommands.natLink() } <
                activation.indexOfFirst { it == TetherFastPathCommands.captureRuleAdd(TETHER) },
        )

        val releaseStart = shell.executed.size
        assertTrue(fastPath.release())
        val release = shell.executed.drop(releaseStart)
        assertTrue(
            release.indexOfFirst { it == TetherFastPathCommands.captureRuleDelete(TETHER) } <
                release.indexOfFirst { it == TetherFastPathCommands.ipv6Unlink() },
        )
    }

    @Test
    fun `active tether path switches by replacing only the captured route`() = runBlocking {
        val state = ShellState()
        val shell = fastPathShell(state, bpfEnabled = false)
        val fastPath = fastPath(shell)
        fastPath.reconcile()
        assertTrue(fastPath.activate(NetworkPath.CELLULAR).active)
        val start = shell.executed.size

        assertTrue(fastPath.activate(NetworkPath.WIFI).active)
        val switching = shell.executed.drop(start)

        assertTrue(switching.contains(TetherFastPathCommands.routeReplace(WIFI)))
        assertFalse(switching.contains(TetherFastPathCommands.captureRuleDelete(TETHER)))
        assertFalse(switching.contains(TetherFastPathCommands.captureRuleAdd(TETHER)))
        assertFalse(switching.contains(TetherFastPathCommands.natCreate()))
        assertFalse(switching.any { it.startsWith("nohup sh -c") })
    }

    @Test
    fun `prepared cellular path survives abrupt wifi loss`() = runBlocking {
        val state = ShellState()
        var wifiPresent = true
        val shell = fastPathShell(state, bpfEnabled = false)
        val fastPath = fastPath(shell) { path ->
            when (path) {
                NetworkPath.WIFI -> WIFI.takeIf { wifiPresent }
                NetworkPath.CELLULAR -> CELLULAR
            }
        }

        fastPath.reconcile()
        wifiPresent = false
        fastPath.reconcile()

        assertTrue(fastPath.activate(NetworkPath.CELLULAR).active)
    }

    @Test
    fun `first activation works with only the surviving cellular upstream`() = runBlocking {
        val state = ShellState()
        val shell = fastPathShell(state, bpfEnabled = false)
        val fastPath = fastPath(shell) { path ->
            if (path == NetworkPath.CELLULAR) CELLULAR else null
        }

        assertTrue(fastPath.activate(NetworkPath.CELLULAR).active)
        assertTrue(state.captureInstalled)
        assertTrue(state.routeIface == CELLULAR.iface)
    }

    @Test
    fun `new wifi leg extends an active cellular path without releasing capture`() = runBlocking {
        val state = ShellState()
        var wifiPresent = false
        val shell = fastPathShell(state, bpfEnabled = false)
        val fastPath = fastPath(shell) { path ->
            when (path) {
                NetworkPath.WIFI -> WIFI.takeIf { wifiPresent }
                NetworkPath.CELLULAR -> CELLULAR
            }
        }
        assertTrue(fastPath.activate(NetworkPath.CELLULAR).active)
        val start = shell.executed.size

        wifiPresent = true
        fastPath.reconcile()
        val extension = shell.executed.drop(start)

        assertFalse(extension.contains(TetherFastPathCommands.captureRuleDelete(TETHER)))
        assertFalse(extension.contains(TetherFastPathCommands.activeRouteFlush()))
        assertTrue(extension.contains(TetherFastPathCommands.natMasquerade(WIFI.iface)))
        assertTrue(extension.contains(TetherFastPathCommands.forwardOut(TETHER, WIFI.iface)))
        assertTrue(state.captureInstalled)
        assertTrue(state.routeIface == CELLULAR.iface)
    }

    @Test
    fun `enabled tether bpf refuses the app owned capture path`() = runBlocking {
        val state = ShellState()
        val shell = fastPathShell(state, bpfEnabled = true)
        val fastPath = fastPath(shell)

        fastPath.reconcile()
        val activation = fastPath.activate(NetworkPath.CELLULAR)

        assertFalse(activation.active)
        assertFalse(shell.executed.contains(TetherFastPathCommands.captureRuleAdd(TETHER)))
        assertFalse(shell.executed.contains(TetherFastPathCommands.natLink()))
    }

    private fun fastPath(
        shell: FakeRootShell,
        upstreamFor: (NetworkPath) -> TetherUpstream? = {
            if (it == NetworkPath.WIFI) WIFI else CELLULAR
        },
    ): RootTetherFastPath {
        val lease = Files.createTempDirectory("tether-fast-path").resolve("lease").toFile()
        return RootTetherFastPath(
            shell = shell,
            tetherIface = { TETHER },
            upstreamFor = upstreamFor,
            leaseFile = lease,
            leasePathForRoot = "/data/user/0/dev.jsketi.adaptiverouting/files/test-fast-path",
        )
    }

    private fun fastPathShell(state: ShellState, bpfEnabled: Boolean): FakeRootShell =
        FakeRootShell { command ->
            when (command) {
                TetherFastPathCommands.dumpsysTethering() ->
                    ShellResult("mIsBpfEnabled: $bpfEnabled", 0)
                TetherFastPathCommands.hardwareOffloadSetting() -> ShellResult("1", 0)
                TetherFastPathCommands.ruleShow() -> {
                    val rule = if (state.captureInstalled) {
                        "${TetherFastPathCommands.CAPTURE_RULE_PRIORITY}: from all iif $TETHER " +
                            "lookup ${TetherFastPathCommands.ACTIVE_TABLE}"
                    } else {
                        ""
                    }
                    ShellResult(rule, 0)
                }
                TetherFastPathCommands.captureRuleAdd(TETHER) -> {
                    state.captureInstalled = true
                    ShellResult("", 0)
                }
                TetherFastPathCommands.captureRuleDelete(TETHER) -> {
                    state.captureInstalled = false
                    ShellResult("", 0)
                }
                TetherFastPathCommands.routeReplace(WIFI) -> {
                    state.routeIface = WIFI.iface
                    ShellResult("", 0)
                }
                TetherFastPathCommands.routeReplace(CELLULAR) -> {
                    state.routeIface = CELLULAR.iface
                    ShellResult("", 0)
                }
                TetherFastPathCommands.activeRouteShow() ->
                    ShellResult("default dev ${state.routeIface}", 0)
                else -> ShellResult("", 0)
            }
        }

    private companion object {
        const val TETHER = "ncm0"
        val WIFI = TetherUpstream("wlan0", "192.168.1.1")
        val CELLULAR = TetherUpstream("rmnet1", null)
    }
}
