package maestro.cli.harmonyos

import com.google.common.truth.Truth.assertThat
import maestro.cli.CliError
import maestro.cli.command.CheckSyntaxCommand
import maestro.orchestra.error.SyntaxError
import maestro.orchestra.yaml.YamlCommandReader
import maestro.utils.TempFileHandler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import picocli.CommandLine
import java.nio.file.Files
import java.nio.file.Path

class HarmonyOsCheckSyntaxTest {
    private fun check(file: Path, vararg options: String): Int {
        val command = CheckSyntaxCommand()
        CommandLine(command).parseArgs(*options, "--", file.toString())
        return command.call()
    }

    @Test
    fun `file checks match execution diagnostics and refer to a real source line`() = TempFileHandler().use { temp ->
        val file = temp.createTempDirectory("check-flow-").toPath().resolve("sample.yaml")
        for ((text, reason) in listOf(
            "appId: demo.app" to "Commands Section Required",
            "appId: demo.app\r\n" to "Commands Section Required",
            "- launchApp\n" to "Config Section Required",
            "# only a comment\n" to "Config Section Required",
            "appId: demo.app\n---\n- back\n---\n- launchApp" to "Unexpected YAML document",
        )) {
            Files.writeString(file, text)
            val cli = assertThrows<CliError> { check(file) }
            val read = assertThrows<SyntaxError> { YamlCommandReader.readCommands(file) }
            for (error in listOf(cli, read)) {
                assertThat(error.message).contains(reason)
                assertThat(error.message).contains(file.toString())
                assertThat(error.message).doesNotContain("NullPointerException")
                if (reason != "Unexpected YAML document") assertThat(error.message).contains("sample.yaml:1:")
            }
        }
        Files.writeString(file, "appId: demo.app\n---\n- runFlow: missing-child.yaml")
        assertThat(check(file)).isEqualTo(0)
    }

    @Test
    fun `stdin and explicit fragment checks retain support for commands without a header`() = TempFileHandler().use { temp ->
        val file = temp.createTempDirectory("check-fragment-").toPath().resolve("part.yaml")
        for (fragment in listOf("- back\n- launchApp", "tapOn: OK")) {
            Files.writeString(file, fragment)
            YamlCommandReader.checkSyntax(fragment, null)
            assertThat(check(file, "--fragment")).isEqualTo(0)
        }
        for (text in listOf("# comment", "appId: demo.app")) {
            val error = assertThrows<SyntaxError> { YamlCommandReader.checkSyntax(text, null) }
            assertThat(error.message).contains("Section Required")
        }
    }
}
