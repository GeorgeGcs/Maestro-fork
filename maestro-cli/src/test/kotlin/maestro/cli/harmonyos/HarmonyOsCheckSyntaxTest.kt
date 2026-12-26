package maestro.cli.harmonyos

import com.google.common.truth.Truth.assertThat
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
    private fun checker(file: Path, vararg options: String): CheckSyntaxCommand {
        val command = CheckSyntaxCommand()
        CommandLine(command).parseArgs(*options, "--", file.toString())
        return command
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
            val command = checker(file)
            assertThat(command.call()).isEqualTo(1)
            val cli = command.check().single()
            assertThat(cli.ioError).isNull()
            assertThat(cli.path).isEqualTo(file.toString())
            val issue = cli.problems.single()
            assertThat(issue.title).contains(reason)
            if (reason != "Unexpected YAML document") assertThat(issue.line).isEqualTo(1)
            val read = assertThrows<SyntaxError> { YamlCommandReader.readCommands(file) }
            assertThat(read.message).contains(reason)
            assertThat(read.message).contains(file.toString())
            assertThat(read.message).doesNotContain("NullPointerException")
            if (reason != "Unexpected YAML document") assertThat(read.message).contains("sample.yaml:1:")
        }
        Files.writeString(file, "appId: demo.app\n---\n- runFlow: missing-child.yaml")
        // The 2.14 reader resolves runFlow before execution.
        assertThat(checker(file).call()).isEqualTo(1)
        Files.writeString(file.resolveSibling("missing-child.yaml"), "appId: demo.app\n---\n- back")
        assertThat(checker(file).call()).isEqualTo(0)
    }

    @Test
    fun `stdin and explicit fragment checks retain support for commands without a header`() = TempFileHandler().use { temp ->
        val file = temp.createTempDirectory("check-fragment-").toPath().resolve("part.yaml")
        for (fragment in listOf("- back\n- launchApp", "tapOn: OK")) {
            Files.writeString(file, fragment)
            YamlCommandReader.checkSyntax(fragment, null)
            assertThat(checker(file, "--fragment").call()).isEqualTo(0)
            assertThat(checker(file).call()).isEqualTo(1)
        }
        for (text in listOf("# comment", "appId: demo.app")) {
            val error = assertThrows<SyntaxError> { YamlCommandReader.checkSyntax(text, null) }
            assertThat(error.message).contains("Section Required")
        }
    }

    @Test
    fun `fragment mode keeps referenced flows strict`() = TempFileHandler().use { temp ->
        val dir = temp.createTempDirectory("referenced-fragment-").toPath()
        val file = dir.resolve("commands.yaml")
        Files.writeString(file, "- runFlow: child.yaml")
        Files.writeString(dir.resolve("child.yaml"), "- launchApp")
        val command = checker(file, "--fragment")
        assertThat(command.call()).isEqualTo(1)
        val child = command.check().single { it.referenced }
        assertThat(child.path).endsWith("child.yaml")
        assertThat(child.problems.single().title).contains("Config Section Required")
        Files.writeString(dir.resolve("child.yaml"), "appId: demo.app\n---\n- launchApp")
        assertThat(command.call()).isEqualTo(0)
    }
}
