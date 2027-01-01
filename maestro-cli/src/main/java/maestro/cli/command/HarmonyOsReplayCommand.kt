package maestro.cli.command

import maestro.cli.App
import maestro.cli.CliError
import maestro.cli.harmonyos.HarmonyOsBridgeStdout
import maestro.cli.harmonyos.HarmonyOsReplay
import maestro.cli.harmonyos.HarmonyOsShardRunner
import maestro.cli.harmonyos.ReplaySelection
import maestro.cli.harmonyos.ShardDevices
import maestro.cli.report.ReportFormat
import maestro.cli.report.TestDebugReporter
import maestro.cli.session.HarmonyOsDevicePool
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.Parameters
import picocli.CommandLine.ParentCommand
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable

@Command(
    name = "harmonyos-replay", mixinStandardHelpOptions = true,
    description = ["Replay a fixed suite in one JVM on one --device. Send run or quit lines on stdin, or use --count."],
)
class HarmonyOsReplayCommand : Callable<Int> {
    @ParentCommand private lateinit var parent: App
    @Parameters(arity = "1..*") private lateinit var files: List<Path>
    @Option(names = ["--output"], required = true, description = ["New directory for isolated batch results."])
    private lateinit var output: Path
    @Option(names = ["--count"], description = ["Run 1..100 batches, stopping on the first failure."])
    private var count: Int? = null
    @Option(names = ["--config"]) private var config: Path? = null
    @Option(names = ["-e", "--env"]) private var env: Map<String, String> = emptyMap()

    override fun call(): Int {
        val device = parent.deviceId.orEmpty()
        if (!HarmonyOsDevicePool.validDeviceId(device) ||
            parent.platform?.equals("harmonyos", ignoreCase = true) == false) {
            throw CliError("Specify one HarmonyOS --device before harmonyos-replay.")
        }
        if (count?.let { it !in 1..100 } == true) throw CliError("--count must be in 1..100.")
        if (System.getenv("MAESTRO_HARMONYOS_INTERACTIVE") == "1") throw CliError("Stop interactive debugging before replay.")
        val root = output.toAbsolutePath().normalize()
        if (root.parent == null || Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw CliError("Choose a new --output directory.")
        }
        Files.createDirectories(root.parent)
        Files.createDirectory(root)
        TestDebugReporter.install(root.resolve("logs").toString(), false, parent.verbose)
        val selection = ReplaySelection(files.map { it.toAbsolutePath().normalize() }.toSet(),
            config?.toAbsolutePath()?.normalize())
        return HarmonyOsReplay(selection) { schedule, number ->
            val targets = ShardDevices.selected(device, 1)
            val runner = HarmonyOsShardRunner(schedule, targets, root.resolve("batch-$number"),
                env.toMap(), ReportFormat.NOOP, null, null, localReplay = true)
            runner.run()
            checkNotNull(runner.completed)
        }.serve(System.`in`, HarmonyOsBridgeStdout.output, count)
    }
}
