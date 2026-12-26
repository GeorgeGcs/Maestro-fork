package maestro.cli.command

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.cli.harmonyos.HarmonyOsBridgeStdout
import maestro.cli.harmonyos.GitInputError
import maestro.cli.harmonyos.HarmonyOsGitChanges
import maestro.cli.harmonyos.HarmonyOsFlowImpact
import picocli.CommandLine
import java.nio.file.Path
import java.util.concurrent.Callable

@CommandLine.Command(
    name = "harmonyos-impact", mixinStandardHelpOptions = true,
    description = ["List suite entries and trace changes to referenced files offline. Paths are relative to --root."],
)
class HarmonyOsImpactCommand : Callable<Int> {
    @CommandLine.Option(names = ["--root"], required = true)
    private lateinit var root: Path

    @CommandLine.Option(names = ["--suite"], required = true, arity = "1", description = ["Suite directory (repeatable)."])
    private lateinit var suites: List<Path>

    @CommandLine.Option(names = ["--changed"], arity = "1", description = ["Changed input (repeatable). Omit to list all entries."])
    private var changed: List<Path> = emptyList()

    @CommandLine.Option(names = ["--changed-since"], description = ["Include working tree changes since a local Git merge base. Cannot be combined with --changed."])
    private var since: String? = null

    @CommandLine.Option(names = ["--config"], description = ["Override workspace configuration for a single suite."])
    private var config: Path? = null

    @CommandLine.Option(names = ["--include-tags"], split = ",")
    private var include: List<String> = emptyList()

    @CommandLine.Option(names = ["--exclude-tags"], split = ",")
    private var exclude: List<String> = emptyList()

    override fun call(): Int {
        val result = try {
            if (since != null && changed.isNotEmpty()) throw GitInputError("Choose --changed or --changed-since.")
            val git = since?.let { HarmonyOsGitChanges.read(root, it) }
            HarmonyOsFlowImpact(root).plan(suites, git?.files ?: changed, include, exclude, config, git)
        } catch (e: GitInputError) {
            System.err.println(e.message)
            return 2
        } catch (e: Exception) {
            System.err.println("Cannot inspect these inputs. Check the workspace boundary, paths and limits (${e.javaClass.simpleName}).")
            return 2
        }
        val output = jacksonObjectMapper().writeValueAsBytes(result)
        if (output.size >= 4 * 1024 * 1024) {
            System.err.println("Impact report exceeds 4 MiB. Select fewer suites or changes.")
            return 2
        }
        HarmonyOsBridgeStdout.output.apply {
            write(output)
            write('\n'.code)
            flush()
        }
        val states = result.suites.map { it.status }
        return when {
            "error" in states -> 2
            "blocked" in states -> 1
            "full" in states -> 3
            else -> 0
        }
    }
}
