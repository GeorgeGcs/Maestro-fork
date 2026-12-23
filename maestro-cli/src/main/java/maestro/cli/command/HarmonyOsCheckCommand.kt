package maestro.cli.command

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.cli.App
import maestro.cli.harmonyos.FlowCheckReport
import maestro.cli.harmonyos.HarmonyOsBridgeStdout
import maestro.cli.harmonyos.HarmonyOsFlowCheck
import picocli.CommandLine
import java.nio.file.Path
import java.util.concurrent.Callable

@CommandLine.Command(
    name = "harmonyos-check", mixinStandardHelpOptions = true,
    description = ["Check a HarmonyOS Flow or suite offline without running JavaScript or contacting a device."],
)
class HarmonyOsCheckCommand : Callable<Int> {
    private enum class Format { TEXT, JSON }

    @CommandLine.ParentCommand private var parent: App? = null
    @CommandLine.Parameters(index = "0", arity = "1", paramLabel = "<fileOrDir>") private lateinit var input: Path
    @CommandLine.Option(names = ["--format"], description = ["Output format (text or json)."])
    private var format = Format.TEXT
    @CommandLine.Option(names = ["--config"], description = ["Use this workspace YAML configuration file."])
    private var configFile: Path? = null
    @CommandLine.Option(names = ["--include-tags"], split = ",", description = ["Include Flows matching any of these comma-separated tags."])
    private var includeTags: List<String> = emptyList()
    @CommandLine.Option(names = ["--exclude-tags"], split = ",", description = ["Exclude Flows matching any of these comma-separated tags."])
    private var excludeTags: List<String> = emptyList()

    override fun call(): Int {
        val result = if (parent?.platform.equals("harmonyos", ignoreCase = true)) {
            HarmonyOsFlowCheck.checkInputs(setOf(input), includeTags, excludeTags, configFile)
        } else {
            FlowCheckReport().apply { issue("INVALID_INPUT", "Use --platform harmonyos before harmonyos-check.", input) }
        }
        val output = when (format) {
            Format.JSON -> jacksonObjectMapper().writeValueAsBytes(result.document())
            Format.TEXT -> result.text().toByteArray(Charsets.UTF_8)
        }
        HarmonyOsBridgeStdout.output.apply {
            write(output)
            write('\n'.code)
            flush()
        }
        return result.exitCode
    }
}
