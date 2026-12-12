package maestro.cli.command

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.cli.CliError
import maestro.cli.harmonyos.HarmonyOsBridgeStdout
import maestro.orchestra.error.ValidationError
import maestro.orchestra.workspace.WorkspaceExecutionPlanner
import picocli.CommandLine
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable

/** Read-only input selection for the editor. Use the same globs, tags and ordering as test. */
@CommandLine.Command(name = "harmonyos-flow-inputs", hidden = true)
class HarmonyOsFlowInputsCommand : Callable<Int> {
    @CommandLine.Parameters(index = "0", arity = "1") private lateinit var directory: Path

    override fun call(): Int {
        val bytes = jacksonObjectMapper().writeValueAsBytes(inputs(directory))
        HarmonyOsBridgeStdout.output.apply {
            write(bytes)
            write('\n'.code)
            flush()
        }
        return 0
    }

    internal fun inputs(directory: Path, maxEntries: Int = 50_000, maxDepth: Int = 32): Map<String, Any?> {
        val root = directory.toAbsolutePath().normalize()
        if (!Files.isDirectory(root)) throw CliError("Select a Flow directory.")
        // Bound the editor preflight before the planner reads any YAML. Never follow directory links.
        Files.walk(root, maxDepth + 1).use { entries ->
            var count = 0
            entries.skip(1).forEach { entry ->
                if (++count > maxEntries || root.relativize(entry).nameCount > maxDepth &&
                    Files.isDirectory(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    throw CliError("Flow directory exceeds the editor scan limit. Select a smaller suite.")
                }
            }
        }
        val config = WorkspaceExecutionPlanner.findConfigFile(root)
        val plan = try {
            WorkspaceExecutionPlanner.plan(setOf(root), emptyList(), emptyList(), config)
        } catch (error: ValidationError) {
            throw CliError(error.message).also { it.initCause(error) }
        }
        return mapOf(
            "schemaVersion" to 1,
            "config" to config?.toString(),
            "flows" to (plan.sequence.flows + plan.flowsToRun).distinct().map { it.toString() },
        )
    }
}
