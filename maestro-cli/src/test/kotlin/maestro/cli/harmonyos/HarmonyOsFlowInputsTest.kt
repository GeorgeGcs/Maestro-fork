package maestro.cli.harmonyos

import com.google.common.truth.Truth.assertThat
import maestro.cli.CliError
import maestro.cli.command.HarmonyOsFlowInputsCommand
import maestro.utils.TempFileHandler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files

class HarmonyOsFlowInputsTest {
    private val planner = HarmonyOsFlowInputsCommand()
    private val flow = "appId: test.example\ntags: [smoke]\n---\n- launchApp\n"

    @Test
    fun `suite inputs include hidden ordered flows but exclude other globs and tags`() = TempFileHandler().use { temp ->
        val root = temp.createTempDirectory("flow-inputs-").toPath().toAbsolutePath()
        val hidden = Files.createDirectory(root.resolve(".maestro"))
        val first = Files.writeString(hidden.resolve("first.yaml"), flow)
        val second = Files.writeString(root.resolve("second.yml"), flow)
        Files.writeString(root.resolve("unrelated.yaml"), "not a valid flow")
        Files.writeString(hidden.resolve("draft.yaml"), "not a valid flow")
        Files.writeString(hidden.resolve("other.yaml"), flow.replace("smoke", "other"))
        val config = Files.writeString(root.resolve("config.yml"), """
            flows: ['.maestro/*.yaml', 'second.yml', '!.maestro/draft.yaml']
            includeTags: [smoke]
            executionOrder:
              flowsOrder: [first]
        """.trimIndent())
        val result = planner.inputs(root)
        assertThat(result["config"]).isEqualTo(config.toString())
        assertThat(result["flows"]).isEqualTo(listOf(first.toString(), second.toString()))
    }

    @Test
    fun `default globs and editor bounds are enforced without starting a device`() = TempFileHandler().use { temp ->
        val root = temp.createTempDirectory("flow-inputs-").toPath().toAbsolutePath()
        val first = Files.writeString(root.resolve("first.yaml"), flow)
        Files.writeString(Files.createDirectory(root.resolve("child")).resolve("other.yaml"), flow)
        assertThat(planner.inputs(root)["flows"]).isEqualTo(listOf(first.toString()))
        assertThrows<CliError> { planner.inputs(root, maxEntries = 1) }
        assertThrows<CliError> { planner.inputs(root, maxDepth = 0) }
        Unit
    }
}
