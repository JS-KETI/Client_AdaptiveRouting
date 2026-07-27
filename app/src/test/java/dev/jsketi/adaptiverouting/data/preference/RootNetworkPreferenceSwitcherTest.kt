package dev.jsketi.adaptiverouting.data.preference

import dev.jsketi.adaptiverouting.data.root.FakeRootShell
import dev.jsketi.adaptiverouting.data.root.ShellResult
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootNetworkPreferenceSwitcherTest {
    @Test
    fun `path selection captures tether traffic without changing global wifi score`() = runBlocking {
        val fastPath = RecordingFastPath()
        val fixture = fixture(fastPath)

        val result = fixture.switcher.apply(NetworkPath.CELLULAR, "abrupt wifi loss")

        assertEquals(PreferenceSwitchResult.SUCCESS, result)
        assertEquals(NetworkPath.CELLULAR, fixture.switcher.applied.value)
        assertEquals(listOf(NetworkPath.CELLULAR), fastPath.activations)
        assertFalse(fixture.shell.executed.any { it.contains("set-connected-score") })
        assertFalse(fixture.shell.executed.any { it.contains("reset-connected-score") })
        assertEquals(0, fastPath.releaseCount)
    }

    @Test
    fun `failed candidate keeps the previously selected tether path`() = runBlocking {
        val fastPath = RecordingFastPath()
        val fixture = fixture(fastPath)
        assertEquals(
            PreferenceSwitchResult.SUCCESS,
            fixture.switcher.apply(NetworkPath.CELLULAR, "initial"),
        )
        fastPath.failTarget = NetworkPath.WIFI

        val result = fixture.switcher.apply(NetworkPath.WIFI, "candidate")

        assertEquals(PreferenceSwitchResult.APPLY_FAIL, result)
        assertEquals(NetworkPath.CELLULAR, fixture.switcher.applied.value)
        assertFalse(fixture.shell.executed.any { it.contains("set-connected-score") })
    }

    @Test
    fun `startup disarms an older score watcher without invoking wifi commands`() = runBlocking {
        val fastPath = RecordingFastPath()
        val withoutLease = fixture(fastPath)
        assertTrue(withoutLease.switcher.prepare())

        val withLease = fixture(RecordingFastPath(), legacyLease = true)
        assertTrue(withLease.switcher.prepare())
        assertFalse(withLease.lease.exists())
        assertFalse(withLease.shell.executed.any { it.startsWith("cmd wifi") })
    }

    private fun fixture(
        fastPath: RecordingFastPath,
        legacyLease: Boolean = false,
    ): Fixture {
        val shell = FakeRootShell { ShellResult("", 0) }
        val lease = Files.createTempDirectory("preference-switcher").resolve("lease").toFile()
        if (legacyLease) lease.writeText("legacy")
        val switcher = RootNetworkPreferenceSwitcher(
            shell = shell,
            targetIface = { if (it == NetworkPath.WIFI) "wlan0" else "rmnet1" },
            handlePresent = { true },
            boundProbeOk = { true },
            tetherIface = { "ncm0" },
            capabilities = { PreferenceCapabilities(ipRuleInspection = true) },
            leaseFile = lease,
            tetherFastPath = fastPath,
        )
        return Fixture(switcher, shell, lease)
    }

    private data class Fixture(
        val switcher: RootNetworkPreferenceSwitcher,
        val shell: FakeRootShell,
        val lease: File,
    )

    private class RecordingFastPath : TetherFastPath {
        val activations = mutableListOf<NetworkPath>()
        var failTarget: NetworkPath? = null
        var releaseCount = 0

        override suspend fun reconcile() = Unit

        override suspend fun activate(target: NetworkPath): TetherFastPathActivation {
            activations += target
            return if (target == failTarget) {
                TetherFastPathActivation(false, "injected failure")
            } else {
                TetherFastPathActivation(true, "active")
            }
        }

        override suspend fun release(): Boolean {
            releaseCount += 1
            return true
        }

        override suspend fun teardown() {
            releaseCount += 1
        }
    }
}
