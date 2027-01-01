package maestro.cli.harmonyos

import maestro.MaestroException
import maestro.device.Platform
import maestro.harmonyos.driver.HarmonyOSCommandInputs
import maestro.orchestra.AddMediaCommand
import maestro.orchestra.ApplyConfigurationCommand
import maestro.orchestra.AssertConditionCommand
import maestro.orchestra.AssertScreenshotCommand
import maestro.orchestra.ScreenshotRegions
import maestro.orchestra.Command
import maestro.orchestra.CompositeCommand
import maestro.orchestra.Condition
import maestro.orchestra.EraseTextCommand
import maestro.orchestra.LaunchAppCommand
import maestro.orchestra.MaestroCommand
import maestro.orchestra.MaestroConfig
import maestro.orchestra.OpenLinkCommand
import maestro.orchestra.PressKeyCommand
import maestro.orchestra.RepeatCommand
import maestro.orchestra.RetryCommand
import maestro.orchestra.RunFlowCommand
import maestro.orchestra.RunScriptCommand
import maestro.orchestra.ScrollUntilVisibleCommand
import maestro.orchestra.SetPermissionsCommand
import maestro.orchestra.StartRecordingCommand
import maestro.orchestra.SwipeCommand
import maestro.orchestra.TakeScreenshotCommand
import maestro.orchestra.TravelCommand
import maestro.orchestra.WaitForAnimationToEndCommand
import maestro.orchestra.isTruthyConditionValue
import maestro.orchestra.normalizeScreenshotPath
import maestro.orchestra.screenshotThreshold
import maestro.orchestra.util.Env
import maestro.orchestra.util.NumericFields
import maestro.orchestra.validateCommandOutputPath
import maestro.orchestra.yaml.YamlCommandReader
import maestro.utils.FileAccessScope
import maestro.utils.PathOutsideScope
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

internal data class FlowReference(
    val from: Path, val line: Int?, val to: Path, val kind: String, val conditional: Boolean,
)

internal interface FlowObserver {
    fun reference(chain: List<FlowReference>)
    fun recording()
    fun unresolvedInput() = Unit
}

/** Inspect command models in execution order, including hooks. Never evaluate an expression
 * or infer a prohibition from a command missing in the Agent's capability list. */
internal class FlowInspector(
    private val report: FlowCheckReport,
    private val scope: FileAccessScope,
    private val inputsOnly: Boolean = false,
    private val workspaceNames: Set<Path>? = null,
    private val observer: FlowObserver? = null,
) {
    private val generated = mutableSetOf<Path>()
    private var dynamicCapture = false
    private var visited = 0

    fun visit(items: List<MaestroCommand>, file: Path) {
        val config = YamlCommandReader.getConfig(items)
        if (!inputsOnly && config != null && HarmonyOsFlowSources(scope).isWebFlow(items, file)) {
            report.issue("UNSUPPORTED_WEB_FLOW", "A Flow with a url target requires Web. Use appId for HarmonyOS.", file)
        }
        walk(items, file, Reach.ALWAYS, false, 0, config)
    }

    private fun walk(
        items: List<MaestroCommand>,
        file: Path,
        parent: Reach,
        optional: Boolean,
        depth: Int,
        config: MaestroConfig? = YamlCommandReader.getConfig(items),
        chain: List<FlowReference> = emptyList(),
    ) {
        if (depth > HarmonyOsFlowSources.MAX_DEPTH) HarmonyOsFlowSources.limit(file, "Command nesting too deep.")
        config?.onFlowStart?.let { walk(it.commands, file, parent, optional, depth + 1, chain = chain) }
        for (item in items) {
            if (report.exhausted) return
            if (++visited > HarmonyOsFlowSources.MAX_COMMANDS) HarmonyOsFlowSources.limit(file, "Too many commands.")
            val command = item.asCommand() ?: continue
            val origin = item.sourceInfo?.path?.let(Path::of)?.toAbsolutePath()?.normalize() ?: file
            val guard = when (command) {
                is RunFlowCommand -> command.condition
                is RunScriptCommand -> command.condition
                is RepeatCommand -> command.condition
                else -> null
            }
            // Orchestra tests platform and script before looking up selectors. A repeat checks
            // its condition even when zero iterations are permitted.
            val selectorReach = maxOf(parent, guard.beforeSelectors())
            val times = (command as? RepeatCommand)?.times
            val reach = when {
                selectorReach == Reach.NEVER || times?.toIntOrNull() == 0 -> Reach.NEVER
                guard?.visible != null || guard?.notVisible != null || times?.hasExpression() == true -> Reach.POSSIBLE
                else -> selectorReach
            }
            val isOptional = optional || command.optional
            val maySkip = reach != Reach.ALWAYS || isOptional
            val canRun = !inputsOnly && reach != Reach.NEVER
            fun issue(code: String, message: String, defer: Boolean = maySkip) =
                report.issue(code, message, origin, item.sourceInfo, defer)

            var childChain = chain
            fun reference(value: String, kind: String, anchor: Path = origin.parent): Path? {
                if (value.hasExpression()) {
                    observer?.unresolvedInput()
                    issue("DYNAMIC_REFERENCE", "The $kind path depends on an expression. Check it at runtime.", true)
                    return null
                }
                val path = scope.reference(anchor, value)
                if (path.readableFile()) {
                    if (observer != null) {
                        val edge = FlowReference(origin, item.sourceInfo?.startLine, path, kind, maySkip)
                        val trace = chain + edge
                        observer.reference(trace)
                        if (kind == "flow") childChain = trace
                    }
                    return path
                }
                if (kind == "screenshot" && !Files.exists(path) &&
                    ((dynamicCapture && value.endsWith(".png", ignoreCase = true)) || Path.of(value).normalize() in generated)) {
                    issue("RUNTIME_SCREENSHOT", "An earlier takeScreenshot may provide $value. Check it at runtime.", true)
                } else {
                    observer?.unresolvedInput()
                    issue("MISSING_${kind.uppercase()}", "Missing $kind file: $path.")
                }
                return null
            }

            // NumericFields scans whole objects. Drop child commands and hooks here because
            // walk visits those separately with their own locations and reachability.
            if (!inputsOnly && selectorReach != Reach.NEVER) {
                val ownFields = when (command) {
                    is ApplyConfigurationCommand, is RetryCommand -> null
                    is RunFlowCommand -> command.copy(commands = emptyList(), config = null)
                    is RepeatCommand -> command.copy(commands = emptyList())
                    else -> command
                }
                if (ownFields != null) {
                    NumericFields.staticErrors(ownFields).distinct().forEach {
                        // InvalidNumericFieldValue is a hard syntax error even on optional steps.
                        issue("INVALID_NUMERIC_FIELD", it, selectorReach != Reach.ALWAYS)
                    }
                }
            }
            val name = command.javaClass.simpleName.removeSuffix("Command").replaceFirstChar(Char::lowercaseChar)
            val unsupported = when {
                command is LaunchAppCommand && command.clearKeychain == true -> "clearKeychain"
                command is TravelCommand && command.points.isEmpty() -> null
                else -> name
            }
            if (canRun && unsupported in HarmonyOsAgentCapabilities.unsupportedCommands) {
                issue("UNSUPPORTED_COMMAND", "$unsupported is not supported by the HarmonyOS driver.")
            }

            try {
                when (command) {
                    is CompositeCommand -> {
                        val child = when (command) {
                            is RunFlowCommand -> command.sourceDescription
                            is RetryCommand -> command.sourceDescription
                            else -> null
                        }
                        val target = if (child == null) origin else reference(child, "flow") ?: continue
                        // RetryCommand.config() is null even for file-backed retry commands.
                        val nested = command.subCommands()
                        val childConfig = if (command is RetryCommand) command.config else command.config()
                        walk(nested, target, reach, isOptional, depth + 1, childConfig ?: YamlCommandReader.getConfig(nested), childChain)
                    }
                    is RunScriptCommand -> reference(command.sourceDescription, "script")
                    is AddMediaCommand -> {
                        val files = command.mediaPaths.mapNotNull { value ->
                            if (report.exhausted) return
                            val media = reference(value, "media") ?: return@mapNotNull null
                            if (!inputsOnly) {
                                report.asset("media", media)
                                if (depth == 0 && workspaceNames != null && media.fileName !in workspaceNames) {
                                    issue("MEDIA_OUTSIDE_WORKSPACE", "The file ${media.fileName} was not found in the selected workspace.")
                                }
                            }
                            media
                        }
                        if (canRun) try {
                            // Dynamic paths still contribute to the known number of arguments.
                            HarmonyOSCommandInputs.checkMediaCount(command.mediaPaths.size)
                            HarmonyOSCommandInputs.mediaCandidates(files)
                        } catch (error: IllegalArgumentException) {
                            issue("INVALID_MEDIA", error.message ?: "Invalid addMedia files.")
                        }
                    }
                    is TakeScreenshotCommand, is StartRecordingCommand -> if (canRun) {
                        if (command is StartRecordingCommand) observer?.recording()
                        val path = if (command is TakeScreenshotCommand) command.path else (command as StartRecordingCommand).path
                        if (path.hasExpression()) {
                            issue("DYNAMIC_REFERENCE", "Check the $name output path at runtime.", true)
                            if (command is TakeScreenshotCommand) dynamicCapture = true
                        } else {
                            validateCommandOutputPath(path, name)
                            // takeScreenshot appends .png even when the name already has an extension.
                            if (command is TakeScreenshotCommand) generated.add(Path.of("$path.png").normalize())
                        }
                    }
                    is AssertScreenshotCommand -> if (!inputsOnly) {
                        val threshold = command.thresholdPercentage
                        if (canRun && threshold.hasExpression()) issue("DYNAMIC_THRESHOLD", "Check thresholdPercentage at runtime.", true)
                        else if (canRun && screenshotThreshold(threshold) == null) {
                            issue("INVALID_THRESHOLD", "assertScreenshot thresholdPercentage must be a finite number from 0 to 100.")
                        }
                        val path = reference(normalizeScreenshotPath(command.path), "screenshot", command.flowPath ?: origin.parent)
                        if (path != null) {
                            report.asset("screenshot", path)
                            val required = try {
                                ScreenshotRegions.required()
                            } catch (error: IllegalArgumentException) {
                                issue("INVALID_REGIONS", error.message ?: "Invalid region mode.")
                                false
                            }
                            val profile = if (required) reference(
                                path.fileName.toString() + ScreenshotRegions.SUFFIX, "regions", path.parent,
                            )?.also { report.asset("regions", it) } else null
                            if (canRun) when (report.screenshots.inspect(path)) {
                                ScreenshotChecks.Result.VALID -> if (profile != null) {
                                    try {
                                        report.screenshots.verifyRegions(path)
                                    } catch (_: Exception) {
                                        issue("INVALID_REGIONS", "Check the bounds, digest and pixel selection in $profile.")
                                    }
                                }
                                ScreenshotChecks.Result.INVALID -> issue("INVALID_SCREENSHOT", "Cannot decode a supported reference image from $path.")
                                ScreenshotChecks.Result.HEADER_ONLY -> issue("SCREENSHOT_DEFERRED",
                                    "Read only the header of $path because the offline image budget was exceeded. Check it at runtime.", true)
                            }
                        }
                    }
                    else -> if (canRun) checkArguments(command) { code, message ->
                        issue(code, message, maySkip || code == "DYNAMIC_ARGUMENT")
                    }
                }
            } catch (error: MaestroException.InvalidCommand) {
                issue("INVALID_OUTPUT_PATH", error.message)
            } catch (error: PathOutsideScope) {
                issue("PATH_OUTSIDE_SCOPE", "Reference outside the source root: ${error.path}", false)
            } catch (error: InvalidPathException) {
                issue("INVALID_INPUT", "Invalid file path: ${error.reason}.")
            }
        }
        config?.onFlowComplete?.let { walk(it.commands, file, parent, optional, depth + 1, chain = chain) }
    }

    /** Only call value checks shared with execution. No command or driver is instantiated. */
    private fun checkArguments(command: Command, issue: (String, String) -> Unit) {
        fun timeout(raw: String?, validate: () -> Unit) {
            if (raw == null) return
            if (raw.hasExpression()) {
                issue("DYNAMIC_ARGUMENT", "Check the timeout at runtime.")
                return
            }
            try {
                validate()
            } catch (error: MaestroException.InvalidCommand) {
                issue("INVALID_TIMEOUT", error.message)
            } catch (_: NumberFormatException) {
                issue("INVALID_TIMEOUT", "Invalid waitForAnimationToEnd timeout '$raw'. Expected whole milliseconds.")
            }
        }
        fun permissions(values: Map<String, String>?) {
            if (values.isNullOrEmpty()) return
            if (values.size == 1 && values.values.singleOrNull()?.hasExpression() == true) {
                issue("DYNAMIC_ARGUMENT", "Check the permission value at runtime.")
            } else {
                HarmonyOSCommandInputs.permission(values)
            }
        }
        fun launchArguments(values: Map<String, Any?>?) {
            var dynamic = false
            values?.forEach { (key, value) ->
                // Env.evaluateScriptsIncludingKeys resolves both names and string values.
                if (value == null) throw Env.MissingValueError("launchArguments", setOf(key))
                if (key.hasExpression() || value is String && value.hasExpression()) {
                    dynamic = true
                } else {
                    HarmonyOSCommandInputs.launchArgument(key, value)
                }
            }
            if (dynamic) issue("DYNAMIC_ARGUMENT", "Check launchApp arguments at runtime.")
        }
        try {
            when (command) {
                is EraseTextCommand -> command.charactersToErase?.let(HarmonyOSCommandInputs::checkEraseCount)
                is SwipeCommand -> {
                    HarmonyOSCommandInputs.checkSwipeDuration(command.duration)
                    // Only absolute coordinate swipes supply both points before device lookup.
                    val start = command.startPoint
                    val end = command.endPoint
                    if (command.direction == null && command.startRelative == null && command.endRelative == null &&
                        start != null && end != null) {
                        HarmonyOSCommandInputs.checkSwipeEndpoints(start, end)
                    }
                }
                is PressKeyCommand -> HarmonyOSCommandInputs.keyEvent(command.code)
                is OpenLinkCommand -> {
                    if (command.autoVerify != true && command.link.hasExpression()) {
                        issue("DYNAMIC_ARGUMENT", "Check the openLink URL at runtime.")
                    } else {
                        HarmonyOSCommandInputs.openLinkArguments(command.link, command.autoVerify == true, command.browser == true)
                    }
                }
                is SetPermissionsCommand -> permissions(command.permissions)
                is LaunchAppCommand -> {
                    permissions(command.permissions)
                    launchArguments(command.launchArguments)
                }
                is AssertConditionCommand -> timeout(command.timeout) { command.timeoutMs() }
                is ScrollUntilVisibleCommand -> timeout(command.timeout) { command.normalizedTimeout() }
                is WaitForAnimationToEndCommand -> timeout(command.timeout) { command.normalizedTimeout() }
                else -> Unit
            }
        } catch (error: UnsupportedOperationException) {
            issue("UNSUPPORTED_COMMAND", error.message ?: "Unsupported HarmonyOS command arguments.")
        } catch (error: IllegalArgumentException) {
            issue("INVALID_ARGUMENT", error.message ?: "Invalid command arguments.")
        }
    }

    private enum class Reach { ALWAYS, POSSIBLE, NEVER }

    /** The literal tests follow Orchestra.evaluateCondition. Script expressions and device
     * visibility checks stay unknown, regardless of the current host environment. */
    private fun Condition?.beforeSelectors(): Reach {
        if (this == null) return Reach.ALWAYS
        if (platform != null && platform != Platform.HARMONYOS) return Reach.NEVER
        scriptCondition?.let {
            if (it.hasExpression()) return Reach.POSSIBLE
            if (!isTruthyConditionValue(it)) return Reach.NEVER
        }
        return Reach.ALWAYS
    }
}
