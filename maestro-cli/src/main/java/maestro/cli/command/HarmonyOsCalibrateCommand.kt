package maestro.cli.command

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.cli.harmonyos.CalibrationProblem
import maestro.cli.harmonyos.HarmonyOsBridgeStdout
import maestro.cli.harmonyos.HarmonyOsCalibration
import maestro.orchestra.yaml.DEFAULT_SCREENSHOT_THRESHOLD
import picocli.CommandLine
import java.nio.file.Path
import java.util.concurrent.Callable

@CommandLine.Command(
    name = "harmonyos-calibrate", mixinStandardHelpOptions = true,
    description = ["Compare normal and changed PNG samples offline. All paths are relative to --root. Emits JSON."],
)
class HarmonyOsCalibrateCommand : Callable<Int> {
    @CommandLine.Option(names = ["--root"], required = true)
    private lateinit var root: Path

    @CommandLine.Option(names = ["--baseline"], required = true)
    private lateinit var baseline: Path

    @CommandLine.Option(names = ["--normal"], required = true, arity = "1", description = ["Expected to pass (repeatable)."])
    private lateinit var normal: List<Path>

    @CommandLine.Option(names = ["--changed"], required = true, arity = "1", description = ["Expected to fail (repeatable)."])
    private lateinit var changed: List<Path>

    @CommandLine.Option(names = ["--threshold"], defaultValue = DEFAULT_SCREENSHOT_THRESHOLD,
        description = ["Current threshold in percent (default: ${DEFAULT_SCREENSHOT_THRESHOLD})."])
    private lateinit var threshold: String

    @CommandLine.Option(names = ["--diffs"], description = ["Include base64-encoded PNG masks. White pixels count as changes."])
    private var diffs = false

    @CommandLine.Option(names = ["--regions"], description = ["Require the <baseline>.regions.json pixel selection."])
    private var regions = false

    override fun call(): Int {
        val mapper = jacksonObjectMapper()
        val report = try {
            HarmonyOsCalibration(root).analyze(baseline, normal, changed, threshold, diffs, regions)
        } catch (e: CalibrationProblem) {
            System.err.println(mapper.writeValueAsString(mapOf("code" to e.code, "file" to e.file, "message" to e.message)))
            return 2
        } catch (_: Exception) {
            System.err.println("""{"code":"UNREADABLE","message":"Cannot read these inputs. Check paths and permissions."}""")
            return 2
        }
        HarmonyOsBridgeStdout.output.apply {
            write(mapper.writeValueAsBytes(report))
            write('\n'.code)
            flush()
        }
        // A useful analysis can show that no threshold works. That is a report, not an I/O error.
        return 0
    }
}
