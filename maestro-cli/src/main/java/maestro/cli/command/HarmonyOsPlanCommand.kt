package maestro.cli.command

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.cli.CliError
import maestro.cli.harmonyos.GitInputError
import maestro.cli.harmonyos.HarmonyOsBridgeStdout
import maestro.cli.harmonyos.HarmonyOsFlowCheck
import maestro.cli.harmonyos.HarmonyOsShardPlanner
import maestro.cli.harmonyos.ShardSources
import maestro.orchestra.workspace.WorkspaceExecutionPlanner
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.Parameters
import java.nio.file.Path
import java.util.concurrent.Callable

@Command(
    name = "harmonyos-plan", mixinStandardHelpOptions = true,
    description = ["Preview HarmonyOS test selection and device assignments offline. Does not run Flows or contact HDC."],
)
class HarmonyOsPlanCommand : Callable<Int> {
    @Parameters(arity = "1..*", description = ["Flow files or suite directories."])
    private lateinit var files: List<Path>

    @Option(names = ["--include-tags"], split = ",") private var include: List<String> = emptyList()
    @Option(names = ["--exclude-tags"], split = ",") private var exclude: List<String> = emptyList()
    @Option(names = ["--config"]) private var config: Path? = null
    @Option(names = ["--shard-split"], description = ["Distribute independent Flows over N devices."])
    private var split: Int? = null

    @Option(names = ["--shard-all"], description = ["Repeat every Flow on each of N devices."])
    private var all: Int? = null

    @Option(names = ["--shard-history"], description = ["Use a prior successful summary.json as timing hints."])
    private var history: Path? = null

    @Option(names = ["--shard-affinity"], description = ["Specify a JSON map of Flow paths to 1-based device positions."])
    private var affinity: Path? = null

    @Option(names = ["--changed-since"], description = ["Select entries affected since a Git revision in the current workspace."])
    private var since: String? = null

    override fun call(): Int {
        try {
            val inputs = files.map { it.toAbsolutePath().normalize() }.toSet()
            val configFile = config?.toAbsolutePath()?.normalize()
            HarmonyOsShardPlanner.validateCounts(split, all)
            val sources = ShardSources()
            val check = HarmonyOsFlowCheck.checkInputs(inputs, include, exclude, configFile, sources)
            var execution: WorkspaceExecutionPlanner.ExecutionPlan? = null
            if (check.exitCode == 0) check.guard(inputs.first()) {
                execution = WorkspaceExecutionPlanner.plan(inputs, include, exclude, configFile)
            }
            if (check.exitCode != 0) {
                System.err.println(check.text())
                return check.exitCode
            }
            val report = HarmonyOsShardPlanner.plan(checkNotNull(execution), inputs, split, all, history,
                since, include, exclude, configFile, affinity = affinity, sources = sources).report
            val bytes = jacksonObjectMapper().writeValueAsBytes(report)
            if (bytes.size >= HarmonyOsShardPlanner.MAX_REPORT_BYTES / 2) throw CliError("Plan exceeds 4 MiB. Select fewer Flows.")
            HarmonyOsBridgeStdout.output.apply { write(bytes); write('\n'.code); flush() }
            return 0
        } catch (e: Exception) {
            System.err.println(if (e is GitInputError || e is CliError) e.message else "Cannot plan these Flows. Check inputs and limits.")
            return 2
        }
    }
}
