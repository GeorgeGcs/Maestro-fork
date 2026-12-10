package maestro.cli.session

import maestro.cli.harmonyos.AgentProtocolException
import maestro.harmonyos.hdc.HdcClient
import maestro.harmonyos.hdc.HdcCommandResult
import maestro.harmonyos.hdc.HdcCommandRunner
import maestro.harmonyos.hdc.HdcTimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration

class HarmonyOsDevicePoolTest {
    @TempDir lateinit var stateDirectory: Path

    @Test
    fun `positive selection budget bounds initial discovery`() {
        val timeout = Duration.ofMillis(300)
        val device = HarmonyOsDevicePool.Device("phone-a", "phone", "harmonyos", 26)
        val hdc = HdcClient("fixture-hdc", HdcCommandRunner { command, budget ->
            assertEquals(listOf("fixture-hdc", "list", "targets"), command)
            throw HdcTimeoutException(budget)
        }, Duration.ofSeconds(3))

        val failure = assertThrows(HdcTimeoutException::class.java) {
            HarmonyOsDevicePool.select(listOf(device), HarmonyOsDevicePool.Filter(), stateDirectory, timeout, hdc)
        }
        assertTrue(failure.timeout > Duration.ZERO && failure.timeout <= timeout)
    }

    @Test
    fun `zero selection budget runs one discovery using the HDC bound`() {
        val device = HarmonyOsDevicePool.Device("phone-a", "phone", "harmonyos", 26)
        val observed = mutableListOf<Duration>()
        val hdc = HdcClient("fixture-hdc", HdcCommandRunner { _, budget ->
            observed += budget
            HdcCommandResult(0, "[Empty]", "")
        }, Duration.ofSeconds(3))

        assertThrows(AgentProtocolException::class.java) {
            HarmonyOsDevicePool.select(listOf(device), HarmonyOsDevicePool.Filter(), stateDirectory, Duration.ZERO, hdc)
        }
        assertEquals(listOf(Duration.ofSeconds(3)), observed)
    }
}
