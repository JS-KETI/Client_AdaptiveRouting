package dev.jsketi.adaptiverouting.data.root

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BinaryResolverTest {
    @Test
    fun `policy routing is available when ip exists`() = runBlocking {
        val result = BinaryResolver.resolve(shell(ipPresent = true))
        assertTrue(result.canSwitch)
        assertTrue(result.ipRuleInspection)
    }

    @Test
    fun `policy routing is unavailable without ip`() = runBlocking {
        val result = BinaryResolver.resolve(shell(ipPresent = false))
        assertFalse(result.canSwitch)
        assertFalse(result.ipRuleInspection)
    }

    private fun shell(ipPresent: Boolean) = FakeRootShell { command ->
        when (command) {
            "command -v ip" -> ShellResult("/system/bin/ip", if (ipPresent) 0 else 1)
            else -> ShellResult("", 1)
        }
    }
}
