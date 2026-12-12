package maestro.harmonyos

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import maestro.Maestro
import maestro.drivers.HarmonyOSDriver
import maestro.harmonyos.driver.HarmonyOSDriverConfig
import maestro.harmonyos.hdc.HdcClient
import maestro.orchestra.Orchestra
import maestro.orchestra.error.SyntaxError
import maestro.orchestra.yaml.YamlCommandReader
import maestro.utils.FileAccessScope
import maestro.utils.TempFileHandler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class HarmonyOSFlowValidationTest {
    private val header = "appId: org.example.harmonyos.flowfixture\n---\n"
    private val failure = "- assertTrue: \${false}\n"

    private fun inWorkspace(block: (Path) -> Unit) = TempFileHandler().use { temp ->
        block(temp.createTempDirectory("harmonyos-validation-").toPath().resolve("flow.yaml"))
    }

    private fun rejected(file: Path, input: String, expected: String) {
        Files.writeString(file, input)
        val syntax = assertThrows<SyntaxError> { YamlCommandReader.checkSyntax(input, file) }
        val read = assertThrows<SyntaxError> { YamlCommandReader.readCommands(file) }
        for (ex in listOf(syntax, read)) {
            assertThat(ex.message).contains(expected)
        }
    }

    @Test
    fun `trailing documents cannot hide a failing assertion or malformed command`() = inWorkspace { flow ->
        for (tail in listOf(failure, "- invalid: [\n", "# only a comment\n")) {
            rejected(flow, header + "- launchApp\n---\n" + tail, "Unexpected YAML document")
        }
        val child = flow.resolveSibling("child.yaml")
        Files.writeString(child, header + "- launchApp\n---\n" + failure)
        Files.writeString(flow, header + "- runFlow: child.yaml\n")
        val error = assertThrows<SyntaxError> { YamlCommandReader.readCommands(flow) }
        assertThat(error.message).contains("child.yaml")
        val valid = header + "- inputText: |\n    ---\n    Text\n...\n# comment\n"
        Files.writeString(flow, valid)
        YamlCommandReader.checkSyntax(valid, flow)
        YamlCommandReader.readCommands(flow)
    }

    @Test
    fun `duplicate app targets and nested options fail before any device work`() = inWorkspace { flow ->
        for (body in listOf(
            "appId: org.example.first\n" + header + "- launchApp",
            header + "- launchApp:\n    appId: org.example.first\n    appId: org.example.second",
            header + "- retry:\n    maxRetries: 1\n    maxRetries: 0\n    commands:\n      - launchApp",
        )) rejected(flow, body, "Duplicate")
        val two = header + "- launchApp:\n    appId: a.one\n- launchApp:\n    appId: b.two"
        Files.writeString(flow, two)
        YamlCommandReader.checkSyntax(two, flow)
        YamlCommandReader.readCommands(flow)
    }

    private fun counted(kind: String, value: String?): String {
        val key = if (kind == "retry") "maxRetries" else "times"
        return header + "- $kind:\n" + (value?.let { "    $key: $it\n" } ?: "") +
            "    commands:\n      - launchApp\n"
    }

    @Test
    fun `invalid literal counts are rejected also in nested commands`() = inWorkspace { flow ->
        for (kind in listOf("retry", "repeat")) {
            val field = if (kind == "retry") "maxRetries" else "times"
            for (value in listOf("-1", "2.5", "abc", "false", "''", "'2147483648'", "NaN", "null")) {
                rejected(flow, counted(kind, value), field)
            }
            for (value in listOf(null, "0", "1", "'2'", "\${COUNT}")) {
                val text = counted(kind, value)
                Files.writeString(flow, text)
                YamlCommandReader.checkSyntax(text, flow)
                YamlCommandReader.readCommands(flow)
            }
        }
        rejected(flow, header + "- runFlow:\n    commands:\n      - repeat:\n          times: bad\n          commands:\n            - launchApp", "repeat.times")
    }

    private fun runCounted(file: Path, text: String, device: SimulatedHarmonyOSDevice) {
        Files.writeString(file, text)
        val scope = FileAccessScope.under(file.parent)
        val commands = YamlCommandReader.readCommands(file, scope)
        val driver = HarmonyOSDriver(deviceId = SimulatedHarmonyOSDevice.DEVICE_ID,
            hdc = HdcClient(executablePath = "simulated-hdc", runner = device),
            config = HarmonyOSDriverConfig(abilityName = "EntryAbility", commandTimeout = Duration.ofSeconds(2),
                settleTimeout = Duration.ofMillis(250), pollInterval = Duration.ofMillis(1)))
        driver.open()
        Maestro(driver).use { maestro ->
            val orchestra = Orchestra(maestro, scope = scope, onCommandStart = { _, _ ->
                check(device.launchedApps.size < 4) { "Exceeded test launch budget" }
            })
            assertThat(runBlocking { withTimeout(10_000) { orchestra.runFlow(commands).success } }).isTrue()
        }
    }

    @Test
    fun `expression counts are checked before entering the block`() = inWorkspace { flow ->
        for (kind in listOf("retry", "repeat")) {
            for (expr in listOf("1 - 2", "2.5", "MISSING_REVIEW_VARIABLE", "'abc'")) {
                val device = SimulatedHarmonyOSDevice()
                val error = assertThrows<IllegalArgumentException> {
                    runCounted(flow, counted(kind, "\${$expr}"), device)
                }
                assertThat(error.message).contains(kind)
                assertThat(device.launchedApps).isEmpty()
            }
        }
    }

    @Test
    fun `zero retries executes once and a valid expression controls the number of launches`() = inWorkspace { flow ->
        for ((text, launches) in listOf(
            counted("retry", "0") to 1, counted("repeat", "\${1 + 1}") to 2, counted("repeat", "0") to 0,
            header + "- repeat:\n    while:\n      true: \${false}\n    commands:\n      - launchApp" to 0,
        )) {
            val device = SimulatedHarmonyOSDevice()
            runCounted(flow, text, device)
            assertThat(device.launchedApps).hasSize(launches)
        }
    }
}
