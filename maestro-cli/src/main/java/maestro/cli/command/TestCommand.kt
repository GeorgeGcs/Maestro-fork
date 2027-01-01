/*
 *
 *  Copyright (c) 2022 mobile.dev inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *
 */

package maestro.cli.command

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import maestro.Maestro
import maestro.cli.App
import maestro.cli.CliError
import maestro.cli.DisableAnsiMixin
import maestro.cli.ShowHelpMixin
import maestro.cli.analytics.Analytics
import maestro.cli.analytics.TestRunFailedEvent
import maestro.cli.analytics.TestRunFinishedEvent
import maestro.cli.analytics.TestRunStartedEvent
import maestro.cli.analytics.WorkspaceRunFailedEvent
import maestro.cli.analytics.WorkspaceRunFinishedEvent
import maestro.cli.analytics.WorkspaceRunStartedEvent
import maestro.device.Device
import maestro.drivers.HarmonyOSDriver
import maestro.device.DeviceService
import maestro.cli.model.TestExecutionSummary
import maestro.cli.report.ReportFormat
import maestro.cli.report.ReporterFactory
import maestro.cli.report.TestDebugReporter
import maestro.cli.runner.TestRunner
import maestro.cli.runner.TestSuiteInteractor
import maestro.cli.runner.resultview.AnsiResultView
import maestro.cli.runner.resultview.PlainTextResultView
import maestro.cli.session.MaestroSessionManager
import maestro.cli.session.HarmonyOsSessionSupport
import maestro.cli.harmonyos.HarmonyOsCliAgentReport
import maestro.cli.harmonyos.AgentError
import maestro.cli.harmonyos.AgentProtocolException
import maestro.cli.harmonyos.HarmonyOsFlowCheck
import maestro.cli.harmonyos.HarmonyOsInteractiveRun
import maestro.cli.harmonyos.HarmonyOsFlowDebug
import maestro.cli.harmonyos.GitInputError
import maestro.cli.harmonyos.HarmonyOsShardPlanner
import maestro.cli.harmonyos.HarmonyOsShardRunner
import maestro.cli.harmonyos.ShardSources
import maestro.cli.harmonyos.ShardDevices
import maestro.cli.util.CiUtils
import maestro.cli.util.isPortAvailable
import maestro.cli.util.EnvUtils
import maestro.cli.util.FileUtils.isWebFlow
import maestro.cli.util.PrintUtils
import maestro.cli.insights.TestAnalysisManager
import maestro.cli.view.greenBox
import maestro.cli.view.box
import maestro.cli.view.green
import maestro.cli.api.ApiClient
import maestro.cli.auth.Auth
import maestro.cli.model.FlowStatus
import maestro.cli.view.cyan
import maestro.cli.promotion.PromotionStateManager
import maestro.orchestra.error.ValidationError
import maestro.orchestra.util.Env.withInjectedShellEnvVars
import maestro.orchestra.workspace.WorkspaceExecutionPlanner
import maestro.orchestra.workspace.WorkspaceExecutionPlanner.ExecutionPlan
import maestro.utils.isSingleFile
import okio.sink
import org.slf4j.LoggerFactory
import picocli.CommandLine
import picocli.CommandLine.Option
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import java.time.LocalDate
import java.net.ServerSocket
import java.util.concurrent.Callable
import kotlin.io.path.absolutePathString
import kotlin.math.roundToInt
import maestro.device.Platform

@CommandLine.Command(
    name = "test",
    description = ["Test a Flow or set of Flows on a local device or browser (Android, iOS, HarmonyOS, web)"],
)
class TestCommand : Callable<Int> {

    @CommandLine.ArgGroup(exclusive = false, multiplicity = "0..1")
    private var hapPreparation: HarmonyOsHapOptions? = null
    private var preparedApp: PreparedHarmonyOsApp? = null

    @CommandLine.Mixin
    var disableANSIMixin: DisableAnsiMixin? = null

    @CommandLine.Mixin
    var showHelpMixin: ShowHelpMixin? = null

    // A `val` would compile to a final field; picocli writes this field reflectively.
    @CommandLine.ParentCommand
    private var parent: App? = null

    @CommandLine.Parameters(description = ["One or more flow files or folders containing flow files"], arity = "1..*")
    private var flowFiles: Set<File> = emptySet()

    @Option(
        names = ["--config"],
        description = ["Optional YAML configuration file for the workspace. If not provided, Maestro will look for a config.yaml file in the workspace's root directory."]
    )
    private var configFile: File? = null

    @Option(
        names = ["-s", "--shards"],
        description = ["Number of parallel shards to distribute tests across"],
    )
    @Deprecated("Use --shard-split or --shard-all instead")
    private var legacyShardCount: Int? = null

    @Option(
        names = ["--shard-split"],
        description = ["Run the tests across N connected devices, splitting the tests evenly across them"],
    )
    private var shardSplit: Int? = null

    @Option(
        names = ["--shard-all"],
        description = ["Run all the tests across N connected devices"],
    )
    private var shardAll: Int? = null

    @Option(names = ["--changed-since"], description = ["HarmonyOS: test the entries affected since a local Git revision."])
    private var changedSince: String? = null

    @Option(names = ["--shard-history"], description = ["HarmonyOS: distribute work using a prior successful summary.json."])
    private var shardHistory: File? = null

    @Option(names = ["--shard-affinity"], description = ["HarmonyOS: pin Flow paths to 1-based device positions with a JSON object."])
    private var shardAffinity: File? = null

    @Option(names = ["--shard-output"], description = ["HarmonyOS: write batch results and per-device evidence in a new directory."])
    private var shardOutput: File? = null

    @Option(names = ["-c", "--continuous"])
    private var continuous: Boolean = false

    @Option(names = ["-e", "--env"])
    private var env: Map<String, String> = emptyMap()

    @Option(
        names = ["--format"],
        description = ["Test report format (default=\${DEFAULT-VALUE}): \${COMPLETION-CANDIDATES}"],
        converter = [ReportFormat.Converter::class]
    )
    private var format: ReportFormat = ReportFormat.NOOP

    @Option(
        names = ["--test-suite-name"],
        description = ["Test suite name"],
    )
    private var testSuiteName: String? = null

    @Option(names = ["--output"])
    private var output: File? = null

    @Option(
        names = ["--debug-output"],
        description = ["Configures the debug output in this path, instead of default"],
    )
    private var debugOutput: String? = null

    @Option(
        names = ["--test-output-dir"],
        description = ["Directory for this run's artifacts — manifest.json, commands.json, logs/, takeScreenshot/, and startRecording/ written directly into it (overrides the default output location)"],
    )
    private var testOutputDir: String? = null

    @Option(names = ["--harmonyos-agent-output"], description = ["Persist HarmonyOS agent v1 results and evidence under this directory"])
    private var harmonyOsAgentOutput: File? = null

    @Option(names = ["--harmonyos-run-id"])
    private var harmonyOsRunId: String? = null

    @Option(names = ["--harmonyos-attempt-id"])
    private var harmonyOsAttemptId: String? = null

    @Option(names = ["--harmonyos-attempt-no"])
    private var harmonyOsAttemptNo: Int = 1

    @Option(names = ["--harmonyos-step-trace"], description = [
        "Save extra before/after screenshots and UI trees for up to 100 visible steps. May capture sensitive data. Requires --harmonyos-agent-output.",
    ])
    private var harmonyOsStepTrace: Boolean = false

    @Option(names = ["--harmonyos-debug-port"], hidden = true)
    private var harmonyOsDebugPort: Int? = null

    private var harmonyOsAgentReport: HarmonyOsCliAgentReport? = null

    @Option(
        names = ["--flatten-debug-output"],
        description = ["All file outputs from the test case are created in the folder without subfolders or timestamps for each run. It can be used with --debug-output. Useful for CI."]
    )
    private var flattenDebugOutput: Boolean = false

    @Option(
        names = ["--include-tags"],
        description = ["List of tags that will remove the Flows that does not have the provided tags"],
        split = ",",
    )
    private var includeTags: List<String> = emptyList()

    @Option(
        names = ["--exclude-tags"],
        description = ["List of tags that will remove the Flows containing the provided tags"],
        split = ",",
    )
    private var excludeTags: List<String> = emptyList()

    @Option(
        names = ["--headless"],
        description = ["(Web only) Run the tests in headless mode"],
    )
    private var headless: Boolean = false

    @Option(
        names = ["--screen-size"],
        description = ["(Web only) Set the size of the headless browser. Use the format {Width}x{Height}. Usage is --screen-size 1920x1080"],
    )
    private var screenSize: String? = null

    @Option(
        names = ["--analyze"],
        description = ["[Beta] Enhance the test output analysis with AI Insights"],
    )
    private var analyze: Boolean = false

    @Option(names = ["--api-url"], description = ["[Beta] API base URL"])
    private var apiUrl: String = "https://api.copilot.mobile.dev"

    @Option(names = ["--api-key"], description = ["[Beta] API key"])
    private var apiKey: String? = null

    private val client: ApiClient = ApiClient(baseUrl = apiUrl)
    private val auth: Auth = Auth(client)
    private val authToken: String? = auth.getAuthToken(apiKey, triggerSignIn = false)

    @Option(
        names = ["--reinstall-driver"],
        description = ["Reinstalls driver before running the test. On iOS, reinstalls xctestrunner driver. On Android, reinstalls both driver and server apps. Set to false to skip reinstallation."],
        negatable = true,
        defaultValue = "true",
        fallbackValue = "true"
    )
    private var reinstallDriver: Boolean = true

    @Option(
        names = ["--apple-team-id"],
        description = ["The Team ID is a unique 10-character string generated by Apple that is assigned to your team's Apple account."],
        hidden = true
    )
    private var appleTeamId: String? = null

    @Option(names = ["-p", "--platform"], description = ["Select a platform: android, ios, web, harmonyos"])
    var platform: String? = null

    @Option(
        names = ["--device", "--udid"],
        description = ["Device ID to run on explicitly, can be a comma separated list of IDs: --device \"Emulator_1,Emulator_2\" "],
    )
    var deviceId: String? = null

    @Option(names = ["--driver-host-port"], hidden = true)
    var driverHostPort: Int? = null

    @CommandLine.Spec
    lateinit var commandSpec: CommandLine.Model.CommandSpec

    private val logger = LoggerFactory.getLogger(TestCommand::class.java)

    internal fun executionPlanIncludesWebFlow(plan: ExecutionPlan): Boolean {
        return plan.flowsToRun.any { it.toFile().isWebFlow() } ||
               plan.sequence.flows.any { it.toFile().isWebFlow() }
    }

    internal fun allFlowsAreWebFlow(plan: ExecutionPlan): Boolean {
        if(plan.flowsToRun.isEmpty() && plan.sequence.flows.isEmpty()) return false
        return (plan.flowsToRun.all { it.toFile().isWebFlow() } && plan.sequence.flows.all { it.toFile().isWebFlow() })
    }
  
    override fun call(): Int {
        @Suppress("DEPRECATION")
        if (harmonyOsStepTrace && (!isHarmonyOs() || harmonyOsAgentOutput == null || continuous || analyze ||
                changedSince != null || shardHistory != null || shardAffinity != null || shardOutput != null ||
                shardSplit != null || shardAll != null || legacyShardCount != null)) {
            throw CliError("--harmonyos-step-trace requires a finite, unsharded HarmonyOS test with --harmonyos-agent-output.")
        }
        if (harmonyOsDebugPort != null && (!isHarmonyOs() || harmonyOsAgentOutput == null ||
                System.getenv("MAESTRO_HARMONYOS_INTERACTIVE") != "1" || continuous || analyze ||
                flowFiles.size != 1 || !flowFiles.first().isFile)) {
            throw CliError("HarmonyOS debugging requires an interactive agent run of one saved Flow.")
        }
        if (hapPreparation != null) {
            if (!isHarmonyOs() || (deviceId ?: parent?.deviceId).isNullOrBlank() || continuous || analyze) {
                throw CliError("Preparing a HAP requires --platform harmonyos, explicit --device targets and a finite test.")
            }
            if (deviceId != null && parent?.deviceId != null && deviceId != parent?.deviceId) {
                throw CliError("Conflicting --device options. Specify the target once.")
            }
        }
        // Even read-only HDC discovery must follow the complete offline check. Keep the real
        // execution planner's eager input validation for references deferred by inspection.
        val hasBatchOption = changedSince != null || shardHistory != null || shardAffinity != null || shardOutput != null
        @Suppress("DEPRECATION")
        val collectSources = hasBatchOption || shardSplit != null || shardAll != null || legacyShardCount != null
        val sources = if (isHarmonyOs() && collectSources) ShardSources() else null
        val checkedPlan = if (isHarmonyOs()) {
            val input = flowFiles.map { it.toPath().toAbsolutePath() }.toSet()
            val check = HarmonyOsFlowCheck.checkInputs(input, includeTags, excludeTags, configFile?.toPath(), sources)
            var plan: ExecutionPlan? = null
            if (check.exitCode == 0) check.guard(input.first()) { plan = executionPlan() }
            if (check.exitCode != 0) {
                harmonyOsAgentOutput?.let { root ->
                    HarmonyOsCliAgentReport.blockedBeforeDevice(
                        root.toPath(), harmonyOsRunId, harmonyOsAttemptId, harmonyOsAttemptNo,
                        deviceId ?: parent?.deviceId, input, check,
                    )
                }
                System.err.println(check.text())
                return check.exitCode
            }
            if (check.deferred) System.err.println(check.text())
            checkNotNull(plan)
        } else null
        if (checkedPlan != null) {
            @Suppress("DEPRECATION")
            val count = HarmonyOsShardPlanner.validateCounts(shardSplit, shardAll, legacyShardCount)
            if (count > 1 || hasBatchOption) {
                return try {
                    runHarmonyBatch(checkedPlan, count, checkNotNull(sources))
                } catch (e: GitInputError) {
                    System.err.println(e.message)
                    2
                }
            }
        } else if (hasBatchOption) {
            throw CliError("--changed-since, --shard-affinity, --shard-history and --shard-output require --platform harmonyos.")
        }
        val agentRoot = harmonyOsAgentOutput ?: return executeTests(checkedPlan)
        if (!isHarmonyOs()) throw CliError("--harmonyos-agent-output requires --platform harmonyos.")
        // Resolve an automatic target through read-only discovery before registration.
        // The registered input and every later session then name the same actual device.
        var selectionFailure: Throwable? = null
        val requestedDevice = deviceId ?: parent?.deviceId
        val selectedDevice = try {
            HarmonyOsSessionSupport.selectDevice(requestedDevice)
        } catch (error: Throwable) {
            selectionFailure = error
            requestedDevice
        }
        harmonyOsAgentReport = HarmonyOsCliAgentReport.create(
            agentRoot.toPath(), harmonyOsRunId, harmonyOsAttemptId, harmonyOsAttemptNo,
            selectedDevice, flowFiles,
            mapOf("environment" to env.withInjectedShellEnvVars(), "config" to configFile?.takeIf { it.isFile }?.readText(),
                "ability" to System.getenv("MAESTRO_HARMONYOS_ABILITY"), "module" to System.getenv("MAESTRO_HARMONYOS_MODULE"),
                "includeTags" to includeTags, "excludeTags" to excludeTags, "continuous" to continuous,
                "shardSplit" to shardSplit, "shardAll" to shardAll, "analyze" to analyze,
                "format" to format.name).let { if (harmonyOsStepTrace) it + ("stepTrace" to true) else it },
        )
        val report = harmonyOsAgentReport!!
        if (System.getenv("MAESTRO_HARMONYOS_INTERACTIVE") == "1") {
            report.interactive = HarmonyOsInteractiveRun(agentRoot.toPath(), report.directory.fileName.toString())
        }
        testOutputDir = report.directory.resolve("flows").toString()
        // Keep the existing JUnit reporter and bundle layout for opt-in invocations.
        if (format == ReportFormat.NOOP) format = ReportFormat.JUNIT
        if (output == null) output = report.directory.resolve(if (format == ReportFormat.JUNIT) "junit.xml" else "report${format.fileExtension}").toFile()
        return try {
            selectionFailure?.let { throw it }
            harmonyOsDebugPort?.let { report.debugger = HarmonyOsFlowDebug.connect(it) }
            deviceId = selectedDevice
            if (continuous) throw CliError("Agent results require a finite test invocation; --continuous is not supported.")
            executeTests(checkedPlan).also { result ->
                if (format == ReportFormat.JUNIT) output?.let { report.junit(it.toPath()) }
                report.finish(result == 0)
            }
        } catch (error: Throwable) {
            try { report.finish(false, error) } catch (reportError: Throwable) {
                if (reportError !== error) error.addSuppressed(reportError)
            }
            throw error
        } finally {
            report.debugger?.close()
        }
    }

    @Suppress("DEPRECATION")
    private fun runHarmonyBatch(checkedPlan: ExecutionPlan, count: Int, sources: ShardSources): Int {
        validateHarmonyOptions()
        if (continuous || analyze || flattenDebugOutput || harmonyOsAgentOutput != null ||
            harmonyOsRunId != null || harmonyOsAttemptId != null || harmonyOsAttemptNo != 1 ||
            System.getenv("MAESTRO_HARMONYOS_INTERACTIVE") == "1") {
            throw CliError("HarmonyOS batches need a finite test with separate output per device. Remove interactive, " +
                "agent, --continuous, --analyze and --flatten-debug-output options.")
        }
        if (count > 1 && listOf("LAYOUT_RPC_PORT", "LAYOUT_RPC_DEVICE", "ARKWEB_PORT")
                .any { !System.getenv("MAESTRO_HARMONYOS_$it").isNullOrBlank() }) {
            throw CliError("Use automatic device-specific RPC and ArkWeb forwards for parallel runs.")
        }
        if (deviceId != null && parent?.deviceId != null && deviceId != parent?.deviceId) {
            throw CliError("Conflicting --device lists. Specify the ordered targets once.")
        }
        val inputs = flowFiles.map { it.toPath().toAbsolutePath().normalize() }.toSet()
        val schedule = HarmonyOsShardPlanner.plan(
            checkedPlan, inputs, shardSplit ?: legacyShardCount, shardAll, shardHistory?.toPath(), changedSince,
            includeTags, excludeTags, configFile?.toPath()?.toAbsolutePath()?.normalize(), affinity = shardAffinity?.toPath(), sources = sources,
        )
        if (schedule.report.selected == 0) {
            System.err.println("No affected Flows. No device was contacted. Use harmonyos-plan to handle empty selections in CI.")
            return 2
        }
        val destination = output?.toPath()?.toAbsolutePath()?.normalize()
        val requested = shardOutput?.toPath()?.toAbsolutePath()?.normalize()
        if (requested != null && Files.exists(requested, NOFOLLOW_LINKS)) throw CliError("Choose a new --shard-output directory.")
        if (destination != null && (Files.exists(destination, NOFOLLOW_LINKS) ||
                requested != null && (destination.startsWith(requested) || requested.startsWith(destination)))) {
            throw CliError("Choose a new --output file outside --shard-output. Each batch already includes junit.xml.")
        }
        if (requested != null && testOutputDir != null) throw CliError("Choose --shard-output or --test-output-dir, not both.")
        val targets = ShardDevices.selected(deviceId ?: parent?.deviceId, count)
        TestDebugReporter.install(debugOutput, false, parent?.verbose == true)
        TestDebugReporter.updateTestOutputDir(resolveTestOutputDir(checkedPlan))
        val root = requested ?: TestDebugReporter.getDebugOutputPath().toAbsolutePath().normalize().resolve("batch-" + UUID.randomUUID())
        val reportFormat = if (destination != null && format == ReportFormat.NOOP) ReportFormat.JUNIT else format
        return HarmonyOsShardRunner(schedule, targets, root, env, reportFormat, testSuiteName, destination, hapPreparation).run()
    }

    private fun executionPlan(): ExecutionPlan = WorkspaceExecutionPlanner.plan(
        input = flowFiles.map { it.toPath().toAbsolutePath() }.toSet(),
        includeTags = includeTags,
        excludeTags = excludeTags,
        config = configFile?.toPath()?.toAbsolutePath(),
    )

    private fun executeTests(checkedPlan: ExecutionPlan?): Int {
        TestDebugReporter.install(
            debugOutputPathAsString = debugOutput,
            flattenDebugOutput = flattenDebugOutput,
            printToConsole = parent?.verbose == true,
        )

        if (shardSplit != null && shardAll != null) {
            throw CliError("Options --shard-split and --shard-all are mutually exclusive.")
        }

        @Suppress("DEPRECATION")
        if (legacyShardCount != null) {
            PrintUtils.warn("--shards option is deprecated and will be removed in the next Maestro version. Use --shard-split or --shard-all instead.")
            shardSplit = legacyShardCount
        }

        if (configFile != null && configFile?.exists()?.not() == true) {
            throw CliError("The config file ${configFile?.absolutePath} does not exist.")
        }

        if (screenSize != null && !screenSize!!.matches(Regex("\\d+x\\d+"))) {
            throw CliError("Invalid screen size format. Please use the format {Width}x{Height}, e.g. 1920x1080.")
        }

        val executionPlan = try {
            checkedPlan ?: executionPlan()
        } catch (e: ValidationError) {
            throw CliError(e.message).also { it.initCause(e) }
        }

        val resolvedTestOutputDir = resolveTestOutputDir(executionPlan)

        // Update TestDebugReporter with the resolved test output directory
        TestDebugReporter.updateTestOutputDir(resolvedTestOutputDir)
        val debugOutputPath = TestDebugReporter.getDebugOutputPath()

        // Track test execution start
        val flowCount = executionPlan.flowsToRun.size + executionPlan.sequence.flows.size
        val platform = parent?.platform ?: "unknown"
        val deviceCount = getDeviceCount(executionPlan)

        val result = try {
            handleSessions(debugOutputPath, executionPlan)
        } catch (e: Exception) {
            // Track workspace failure for runtime errors
            if (flowCount > 1) {
                Analytics.trackEvent(WorkspaceRunFailedEvent(
                    error = e.message ?: "Unknown error occurred during workspace execution",
                    flowCount = flowCount,
                    platform = platform,
                    deviceCount = deviceCount,
                ))
            } else {
                Analytics.trackEvent(TestRunFailedEvent(
                    error = e.message ?: "Unknown error occurred during workspace execution",
                    platform = platform,
                ))
            }
            throw e
        }

        // Flush analytics events immediately after tracking the upload finished event
        Analytics.flush()

        return result
    }

    /**
     * Get the actual number of devices that will be used for test execution
     */
    private fun getDeviceCount(plan: ExecutionPlan): Int {
        val deviceIds = getDeviceIds(plan)
        return deviceIds.size
    }

    /**
     * Get the list of device IDs that will be used for test execution
     */
    private fun getDeviceIds(plan: ExecutionPlan): List<String> {
        if (isHarmonyOs()) return getHarmonyOsDeviceIds(plan)
        val includeWeb = executionPlanIncludesWebFlow(plan)
        val connectedDevices = DeviceService.listConnectedDevices(
            includeWeb = includeWeb,
            host = parent?.host,
            port = parent?.port,
        )
        val availableDevices = connectedDevices.map { it.instanceId }.toSet()
        return getPassedOptionsDeviceIds(plan)
            .filter { device -> device in availableDevices }
            .ifEmpty { availableDevices }
            .toList()
    }

    private fun isHarmonyOs(): Boolean =
        (platform ?: parent?.platform)?.let { Platform.fromString(it) } == Platform.HARMONYOS

    private fun validateHarmonyOptions() {
        HarmonyOsSessionSupport.validateOptions(
            host = parent?.host,
            port = parent?.port,
            driverHostPort = driverHostPort ?: parent?.driverHostPort,
            teamId = appleTeamId,
            isHeadless = headless,
            screenSize = screenSize,
        )
    }

    private fun getHarmonyOsDeviceIds(plan: ExecutionPlan): List<String> {
        validateHarmonyOptions()
        return HarmonyOsSessionSupport.selectTestDeviceIds(
            requestedIds = getPassedOptionsDeviceIds(plan),
            shards = shardSplit ?: shardAll ?: 1,
            includesWeb = executionPlanIncludesWebFlow(plan),
        )
    }

    private fun resolveTestOutputDir(plan: ExecutionPlan): Path? {
        // Command line flag takes precedence
        testOutputDir?.let { return File(it).toPath() }
        
        // Then check workspace config
        plan.workspaceConfig.testOutputDir?.let { return File(it).toPath() }
        
        // No test output directory configured
        return null
    }

    private fun handleSessions(debugOutputPath: Path, plan: ExecutionPlan): Int = runBlocking(Dispatchers.IO) {
        val requestedShards = shardSplit ?: shardAll ?: 1
        if (requestedShards > 1 && plan.sequence.flows.isNotEmpty()) {
            error("Cannot run sharded tests with sequential execution")
        }

        val onlySequenceFlows = plan.sequence.flows.isNotEmpty() && plan.flowsToRun.isEmpty() // An edge case
        val includeWeb = executionPlanIncludesWebFlow(plan);

        if (includeWeb) {
          PrintUtils.warn("Web support is in Beta. We would appreciate your feedback!\n")
        }

        val deviceIds = if (isHarmonyOs()) {
            val selected = getHarmonyOsDeviceIds(plan)
            hapPreparation?.let { options ->
                val report = harmonyOsAgentReport
                try {
                    preparedApp = options.prepare(selected, plan.sequence.flows + plan.flowsToRun, env,
                        checkStop = { report?.checkStop() })
                } catch (cancelled: PreparationCancelled) {
                    if (report == null) throw cancelled.original
                    report.failed(cancelled.original)
                    report.interactive?.markReleased()
                    return@runBlocking 1
                } catch (error: PreparationRejected) {
                    if (!error.cleaned || report == null) throw CliError(error.message.orEmpty()).also { it.initCause(error) }
                    // The installation has its own confirmed teardown. No test session was opened.
                    report.failed(AgentProtocolException(if (error.invalidInput)
                        AgentError("invalid_input", "HAP_INPUT_INVALID", error.message.orEmpty())
                    else AgentError("environment", "HAP_PREPARATION_FAILED", error.message.orEmpty())))
                    report.interactive?.markReleased()
                    System.err.println(error.message)
                    return@runBlocking 1
                }
            }
            selected
        } else {
            val connectedDevices = DeviceService.listConnectedDevices(
                includeWeb = includeWeb,
                host = parent?.host,
                port = parent?.port,
            )
            val availableDevicesIds = connectedDevices.map { it.instanceId }.toSet()
            getPassedOptionsDeviceIds(plan)
                .filter { device ->
                    if (device !in availableDevicesIds) {
                        throw CliError("Device $device was requested, but it is not connected.")
                    } else {
                        true
                    }
                }
                .ifEmpty {
                    val platform = platform ?: parent?.platform
                    connectedDevices
                        .filter { platform == null || it.platform == Platform.fromString(platform) }
                        .map { it.instanceId }.toSet()
                }
                .toList()
        }

        val missingDevices = requestedShards - deviceIds.size
        if (missingDevices > 0) {
            PrintUtils.warn("You have ${deviceIds.size} devices connected, which is not enough to run $requestedShards shards. Missing $missingDevices device(s).")
            throw CliError("Not enough devices connected (${deviceIds.size}) to run the requested number of shards ($requestedShards).")
        }

        val effectiveShards = when {

            onlySequenceFlows -> 1

            shardAll == null -> requestedShards.coerceAtMost(plan.flowsToRun.size)

            shardSplit == null -> requestedShards.coerceAtMost(deviceIds.size)

            else -> 1
        }

        if (shardAll == null && requestedShards > effectiveShards) {
            val reason = if (onlySequenceFlows) "ordered flows run together"
                else "only ${plan.flowsToRun.size} flows can be split"
            PrintUtils.warn("Requested $requestedShards shards, but $reason. Will use $effectiveShards instead.")
        }

        val chunkPlans = makeChunkPlans(plan, effectiveShards, onlySequenceFlows)

        val flowCount = if (onlySequenceFlows) plan.sequence.flows.size else plan.flowsToRun.size
        val message = when {
            shardAll != null -> "Will run $effectiveShards shards, with all $flowCount flows in each shard"
            shardSplit != null -> {
                val flowsPerShard = (flowCount.toFloat() / effectiveShards).roundToInt()
                val isApprox = flowCount % effectiveShards != 0
                val prefix = if (isApprox) "approx. " else ""
                "Will split $flowCount flows across $effectiveShards shards (${prefix}$flowsPerShard flows per shard)"
            }

            else -> null
        }
        message?.let { PrintUtils.info(it) }

        // Show cloud promotion message if there are more than 5 tests (at most once per day)
        if (flowCount > 5) {
            showCloudFasterResultsPromotionMessageIfNeeded()
        }

        val results = (0 until effectiveShards).map { shardIndex ->
            async(Dispatchers.IO + CoroutineName("shard-$shardIndex")) {
                runShardSuite(
                    effectiveShards = effectiveShards,
                    deviceIds = deviceIds,
                    shardIndex = shardIndex,
                    chunkPlans = chunkPlans,
                    debugOutputPath = debugOutputPath,
                )
            }
        }.awaitAll()

        val passed = results.sumOf { it.first ?: 0 }
        val total = results.sumOf { it.second ?: 0 }
        val suites = results.mapNotNull { it.third }

        // Show cloud debug promotion message if there are failures
        if (passed != total) {
            showCloudDebugPromotionMessageIfNeeded()
        }

        suites.mergeSummaries()?.saveReport()

        if (effectiveShards > 1) printShardsMessage(passed, total, suites)
        if (analyze) TestAnalysisManager(apiUrl = apiUrl, apiKey = apiKey).runAnalysis(debugOutputPath)
        if (passed == total) 0 else 1
    }

    private fun runShardSuite(
        effectiveShards: Int,
        deviceIds: List<String>,
        shardIndex: Int,
        chunkPlans: List<ExecutionPlan>,
        debugOutputPath: Path,
    ): Triple<Int?, Int?, TestExecutionSummary?> {
        val driverHostPort = if (isHarmonyOs()) null else selectPort(effectiveShards)
        val deviceId = deviceIds[shardIndex]
        harmonyOsAgentReport?.selectedDevice(deviceId)
        val executionPlan = chunkPlans[shardIndex]

        logger.info("[shard ${shardIndex + 1}] Selected device $deviceId using port $driverHostPort with execution plan $executionPlan")

        val agentSession = harmonyOsAgentReport?.sessionStarted(deviceId)
        return MaestroSessionManager.newSession(
            host = parent?.host,
            port = parent?.port,
            teamId = appleTeamId,
            driverHostPort = driverHostPort,
            deviceId = deviceId,
            platform = platform ?: parent?.platform,
            isHeadless = headless,
            screenSize = screenSize,
            reinstallDriver = reinstallDriver,
            executionPlan = executionPlan,
            harmonyOsRunId = harmonyOsRunId,
            harmonyOsAttemptId = harmonyOsAttemptId,
        ) { session ->
            val maestro = session.maestro
            val device = session.device

            val report = harmonyOsAgentReport
            val driver = maestro.driver as? HarmonyOSDriver
            val interactive = report?.interactive
            preparedApp?.let { app ->
                try {
                    app.verify(deviceId, checkNotNull(driver))
                } catch (error: Exception) {
                    if (error is InterruptedException || Thread.currentThread().isInterrupted) throw error
                    report?.failed(AgentProtocolException(AgentError("environment", "HAP_RECHECK_FAILED",
                        "Unable to verify the prepared application. No Flow was started.")))
                    System.err.println("HAP verification failed: ${error.message}")
                    return@newSession Triple(0, 1, null)
                }
            }
            if (interactive != null && driver != null) {
                driver.startFramePreview(interactive::wantsPreview, interactive::preview)
            }
            try {
                report?.checkStop()
                runOnSession(maestro, device, chunkPlans, shardIndex, debugOutputPath, deviceId, effectiveShards).also {
                    report?.checkStop()
                }
            } catch (error: CancellationException) {
                if (interactive?.stopRequested != true) throw error
                report.failed(error)
                Triple(0, 1, null)
            } finally {
                if (interactive != null && driver != null) {
                    driver.stopFramePreview()
                }
            }
        }.also {
            agentSession?.let { harmonyOsAgentReport?.sessionClosedNormally(it) }
        }
    }

    private fun runOnSession(
        maestro: Maestro,
        device: Device?,
        chunkPlans: List<ExecutionPlan>,
        shardIndex: Int,
        debugOutputPath: Path,
        deviceId: String,
        effectiveShards: Int,
    ): Triple<Int?, Int?, TestExecutionSummary?> {
        val isReplicatingSingleFile = shardAll != null && effectiveShards > 1 && flowFiles.isSingleFile
        val isMultipleFiles = flowFiles.isSingleFile.not()
        val isAskingForReport = format != ReportFormat.NOOP
        return if (isMultipleFiles || isAskingForReport || isReplicatingSingleFile) {
            if (continuous) {
                throw CommandLine.ParameterException(
                    commandSpec.commandLine(),
                    "Continuous mode is not supported when running multiple flows. (${flowFiles.joinToString(", ")})",
                )
            }
            runBlocking {
                runMultipleFlows(
                    maestro,
                    device,
                    chunkPlans,
                    shardIndex,
                    debugOutputPath,
                    deviceId,
                )
            }
        } else {
            val flowFile = flowFiles.first()
            if (continuous) {
                if (!flattenDebugOutput) {
                    TestDebugReporter.deleteOldFiles()
                }
                TestRunner.runContinuous(
                    maestro,
                    device,
                    flowFile,
                    env,
                    analyze,
                    authToken,
                    deviceId,
                )
            } else {
                runSingleFlow(maestro, device, flowFile, debugOutputPath, deviceId)
            }
        }
    }

    private fun selectPort(effectiveShards: Int): Int {
        val userPort = driverHostPort ?: parent?.driverHostPort
        if (userPort != null) {
            if (!isPortAvailable(userPort)) {
                throw CliError("Requested driver host port $userPort is not available")
            }
            return userPort
        }
        // Let the OS pick an available port. ServerSocket(0) guarantees no
        // collision — simpler than scanning a fixed range.
        return ServerSocket(0).use { it.localPort }
    }

    private fun runSingleFlow(
        maestro: Maestro,
        device: Device?,
        flowFile: File,
        debugOutputPath: Path,
        deviceId: String?,
    ): Triple<Int, Int, Nothing?> {
        val resultView =
            if (DisableAnsiMixin.ansiEnabled) {
                AnsiResultView()
            } else {
                PlainTextResultView()
            }

        val startTime = System.currentTimeMillis()
        Analytics.trackEvent(TestRunStartedEvent(
            platform = device?.platform.toString()
        ))

        val resultSingle = TestRunner.runSingle(
            maestro = maestro,
            device = device,
            flowFile = flowFile,
            env = env,
            resultView = resultView,
            debugOutputPath = debugOutputPath,
            analyze = analyze,
            apiKey = authToken,
            deviceId = deviceId,
            agentReport = harmonyOsAgentReport,
        )
        val duration = System.currentTimeMillis() - startTime

        if (resultSingle == 1) {
            printExitDebugMessage()
        }


        Analytics.trackEvent(
            TestRunFinishedEvent(
                status = if (resultSingle == 0) FlowStatus.SUCCESS else FlowStatus.ERROR,
                platform = device?.platform.toString(),
                durationMs = duration
            )
        )

        if (!flattenDebugOutput) {
            TestDebugReporter.deleteOldFiles()
        }

        val result = if (resultSingle == 0) 1 else 0
        return Triple(result, 1, null)
    }

    private suspend fun runMultipleFlows(
        maestro: Maestro,
        device: Device?,
        chunkPlans: List<ExecutionPlan>,
        shardIndex: Int,
        debugOutputPath: Path,
        deviceId: String?,
    ): Triple<Int?, Int?, TestExecutionSummary> {
        val startTime = System.currentTimeMillis()
        val totalFlowCount = chunkPlans.sumOf { it.flowsToRun.size }
        Analytics.trackEvent(WorkspaceRunStartedEvent(
            flowCount = totalFlowCount,
            platform = parent?.platform.toString(),
            deviceCount = chunkPlans.size
        ))

        val suiteResult = TestSuiteInteractor(
            maestro = maestro,
            device = device,
            shardIndex = if (chunkPlans.size == 1) null else shardIndex,
            reporter = ReporterFactory.buildReporter(format, testSuiteName),
            captureSteps = format == ReportFormat.HTML_DETAILED,
            captureFullArtifacts = analyze,
            agentReport = harmonyOsAgentReport,
        ).runTestSuite(
            executionPlan = chunkPlans[shardIndex],
            env = env,
            reportOut = null,
            debugOutputPath = debugOutputPath,
            deviceId = deviceId,
        )

        val duration = System.currentTimeMillis() - startTime


        if (!flattenDebugOutput) {
            TestDebugReporter.deleteOldFiles()
        }

        Analytics.trackEvent(
            WorkspaceRunFinishedEvent(
                flowCount = totalFlowCount,
                deviceCount = chunkPlans.size,
                platform = parent?.platform.toString(),
                durationMs = duration
            )
        )
        return Triple(suiteResult.passedCount, suiteResult.totalTests, suiteResult)
    }

    private fun makeChunkPlans(
        plan: ExecutionPlan,
        effectiveShards: Int,
        onlySequenceFlows: Boolean,
    ) = when {
        onlySequenceFlows -> listOf(plan) // We only want to run sequential flows in this case.
        shardAll != null -> (0 until effectiveShards).reversed().map { plan.copy() }
        else -> plan.flowsToRun
            .withIndex()
            .groupBy { it.index % effectiveShards }
            .map { (_, files) ->
                val flowsToRun = files.map { it.value }
                ExecutionPlan(flowsToRun, plan.sequence, plan.workspaceConfig)
            }
    }

    private fun getPassedOptionsDeviceIds(plan: ExecutionPlan): List<String> {
      val arguments = if (allFlowsAreWebFlow(plan)) {
        "chromium"
      } else deviceId ?: parent?.deviceId
      val deviceIds = arguments
        .orEmpty()
        .split(",")
        .map { it.trim() }
        .filter { it.isNotBlank() }
      return deviceIds
    }

    private fun printExitDebugMessage() {
        println()
        println("==== Debug output (logs & screenshots) ====")
        PrintUtils.message(TestDebugReporter.getDebugOutputPath().absolutePathString())
    }

    private fun printShardsMessage(passedTests: Int, totalTests: Int, shardResults: List<TestExecutionSummary>) {
        val lines = listOf("Passed: $passedTests/$totalTests") +
                shardResults.mapIndexed { _, result ->
                    "[ ${result.suites.first().deviceName} ] - ${result.passedCount ?: 0}/${result.totalTests ?: 0}"
                }
        PrintUtils.message(lines.joinToString("\n").box())
    }

    private fun TestExecutionSummary.saveReport() {
        val reporter = ReporterFactory.buildReporter(format, testSuiteName)

        format.fileExtension?.let { extension ->
            (output ?: File("report$extension")).sink()
        }?.also { sink ->
            reporter.report(this, sink)
        }
    }

    private fun List<TestExecutionSummary>.mergeSummaries(): TestExecutionSummary? = reduceOrNull { acc, summary ->
        TestExecutionSummary(
            passed = acc.passed && summary.passed,
            suites = acc.suites + summary.suites,
            passedCount = sumOf { it.passedCount ?: 0 },
            totalTests = sumOf { it.totalTests ?: 0 },
        )
    }

    private fun showCloudFasterResultsPromotionMessageIfNeeded() {
        // Don't show in CI environments
        if (CiUtils.getCiProvider() != null) {
            return
        }
        
        val promotionStateManager = PromotionStateManager()
        val today = LocalDate.now().toString()
        
        // Don't show if already shown today
        if (promotionStateManager.getLastShownDate("fasterResults") == today) {
            return
        }
        
        // Don't show if user has used cloud command within last 3 days
        if (promotionStateManager.wasCloudCommandUsedWithinDays(3)) {
            return
        }
        
        val command = "maestro cloud app_file flows_folder/"
        val message = "Get results faster by ${"executing flows in parallel".cyan()} on Maestro Cloud virtual devices. Run: \n${command.green()}"
        PrintUtils.info(message.greenBox())
        promotionStateManager.setLastShownDate("fasterResults", today)
    }

    private fun showCloudDebugPromotionMessageIfNeeded() {
        // Don't show in CI environments
        if (CiUtils.getCiProvider() != null) {
            return
        }
        
        val promotionStateManager = PromotionStateManager()
        val today = LocalDate.now().toString()

        // Don't show if already shown today
        if (promotionStateManager.getLastShownDate("debug") == today) {
          return
        }

        // Don't show if user has used cloud command within last 3 days
        if (promotionStateManager.wasCloudCommandUsedWithinDays(3)) {
          return
        }
        
        val command = "maestro cloud app_file flows_folder/"
        val message = "Debug tests faster by easy access to ${"test recordings, maestro logs, screenshots, and more".cyan()}.\n\nRun your flows on Maestro Cloud:\n${command.green()}"
        PrintUtils.info(message.greenBox())
        promotionStateManager.setLastShownDate("debug", today)
    }
}
