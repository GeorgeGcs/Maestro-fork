package maestro.cli.harmonyos

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.runBlocking
import maestro.debuglog.ScopedLogCapture
import org.apache.logging.log4j.ThreadContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import maestro.cli.CliError
import maestro.cli.command.HarmonyOsHapOptions
import maestro.cli.command.PreparationRejected
import maestro.cli.command.PreparedHarmonyOsApp
import maestro.cli.model.TestExecutionSummary
import maestro.cli.report.ReportFormat
import maestro.cli.report.ReporterFactory
import maestro.cli.runner.TestSuiteInteractor
import maestro.cli.session.HarmonyOsDevicePool
import maestro.cli.session.HarmonyOsSessionSupport
import maestro.harmonyos.hdc.HdcClient
import maestro.harmonyos.driver.HarmonyOSLayoutRpcUnavailable
import maestro.orchestra.util.Env.withInjectedShellEnvVars
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A single CLI owns all appenders. Carry the capture identity across dispatcher hops and
 * restore the previous one when a pooled thread is returned to other work. */
internal class ShardLogContext(private val attempt: String) :
    ThreadContextElement<String?>, AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ShardLogContext>

    override fun updateThreadContext(context: CoroutineContext): String? =
        ThreadContext.get(ScopedLogCapture.CAPTURE_GROUP).also { ThreadContext.put(ScopedLogCapture.CAPTURE_GROUP, attempt) }

    override fun restoreThreadContext(context: CoroutineContext, oldState: String?) {
        if (oldState == null) ThreadContext.remove(ScopedLogCapture.CAPTURE_GROUP)
        else ThreadContext.put(ScopedLogCapture.CAPTURE_GROUP, oldState)
    }
}

/** A worker holds its own normal session lock until after execution. No lock probes substitute for ownership. */
internal class ShardStartGate(count: Int, private val timeoutMs: Long = 120_000, private val verify: () -> Unit = {}) {
    private val remaining = AtomicInteger(count)
    private enum class Decision { START, BATCH_NOT_STARTED, INPUT_RECHECK_FAILED, BATCH_PREPARE_TIMEOUT }
    private val decision = CompletableFuture<Decision>()

    val reason: String get() = decision.getNow(Decision.BATCH_NOT_STARTED).name

    fun abort() { decision.complete(Decision.BATCH_NOT_STARTED) }

    fun awaitReady(): Boolean {
        if (remaining.decrementAndGet() == 0 && !decision.isDone) {
            try {
                verify()
                decision.complete(Decision.START)
            } catch (e: Exception) {
                // Release the last session normally too. A rejected snapshot is not a device cleanup failure.
                decision.complete(Decision.INPUT_RECHECK_FAILED)
                if (e is InterruptedException) Thread.currentThread().interrupt()
            } catch (e: Throwable) {
                abort()
                throw e
            }
        }
        return try {
            decision.get(timeoutMs, TimeUnit.MILLISECONDS) == Decision.START
        } catch (_: java.util.concurrent.TimeoutException) {
            decision.complete(Decision.BATCH_PREPARE_TIMEOUT)
            decision.join() == Decision.START
        } catch (e: InterruptedException) {
            abort()
            Thread.currentThread().interrupt()
            throw e
        }
    }
}

internal object ShardDevices {
    fun selected(raw: String?, count: Int, hdc: HdcClient = HdcClient()): List<String> {
        if (raw == null && count == 1) return listOf(HarmonyOsSessionSupport.selectDevice(null, hdc))
        val requested = raw.orEmpty().split(',').map(String::trim)
        if (requested.size != count || requested.distinct().size != count ||
            requested.any { !HarmonyOsDevicePool.validDeviceId(it) }) {
            throw CliError("Specify exactly $count distinct HDC targets with --device, in shard order.")
        }
        val available = hdc.listDevices()
        val missing = requested.indices.filter { requested[it] !in available }
        if (missing.isNotEmpty()) throw CliError("Offline HDC target(s) for shard(s) ${missing.map { it + 1 }}.")
        return requested
    }
}

internal class HarmonyOsShardRunner(
    private val schedule: ShardSchedule,
    private val devices: List<String>,
    private val root: Path,
    private val env: Map<String, String>,
    private val format: ReportFormat,
    private val suiteName: String?,
    private val output: Path?,
    private val hapPreparation: HarmonyOsHapOptions? = null,
    private val localReplay: Boolean = false,
) {
    var completed: ShardBatch? = null
        private set
    private var preparedApp: PreparedHarmonyOsApp? = null
    private val json = jacksonObjectMapper()
    private val clock = System.nanoTime()
    private fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - clock)

    fun run(): Int {
        require(devices.size == schedule.chunks.size && devices.distinct().size == devices.size && devices.isNotEmpty())
        val plan = schedule.report
        require(plan.shards.size == devices.size)
        if (Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw CliError("Choose a new --shard-output directory.")
        if (output != null && Files.exists(output, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw CliError("Choose a new --output file.")
        if (output != null) {
            try {
                Files.createDirectories(output.parent)
            } catch (_: java.io.IOException) {
                throw CliError("Cannot prepare the parent directory for --output. No Flow was started.")
            }
        }
        Files.createDirectories(root.parent)
        Files.createDirectory(root)
        println("HarmonyOS batch: $root")
        HarmonyOsShardResults.write(root.resolve("plan.json"), plan, HarmonyOsShardPlanner.MAX_REPORT_BYTES / 2)
        hapPreparation?.let { options ->
            schedule.verifySources()
            preparedApp = try {
                options.prepare(devices, schedule.chunks.flatMap { it.sequence.flows + it.flowsToRun }, env)
            } catch (error: PreparationRejected) {
                throw CliError(error.message.orEmpty())
            }
        }
        val gate = ShardStartGate(devices.size) { schedule.verifySources() }
        val executor = Executors.newFixedThreadPool(devices.size)
        val workers = try {
            val pending = devices.indices.map { index ->
                CompletableFuture.supplyAsync({
                    try { execute(index, gate) } finally { gate.abort() }
                }, executor)
            }
            // A failed worker does not cancel a sibling during a device action or skip its teardown.
            CompletableFuture.allOf(*pending.toTypedArray()).join()
            pending.map { it.join() }
        } finally {
            gate.abort()
            executor.shutdown()
        }
        val elapsedMs = elapsed()
        val inputsMatch = workers.none { it.receipt.startMs != null } || try {
            schedule.verifySources()
            true
        } catch (_: Exception) {
            false
        }
        val (result, combined) = HarmonyOsShardResults.combine(plan, workers, elapsedMs, inputsMatch)
        val junit = root.resolve("junit.xml")
        HarmonyOsShardResults.report(combined, ReportFormat.JUNIT, suiteName, junit)
        val receipt = result.copy(junitSha256 = HarmonyOsShardResults.fileHash(junit))
        HarmonyOsShardResults.write(root.resolve("summary.json"), receipt)
        completed = receipt
        // A failed secondary export must not lose the canonical record of the completed sessions.
        if (format != ReportFormat.NOOP) {
            val destination = output ?: if (format == ReportFormat.JUNIT) junit else root.resolve("report.html")
            if (destination != junit) {
                try {
                    HarmonyOsShardResults.report(combined, format, suiteName, destination)
                } catch (_: Exception) {
                    System.err.println("Additional report could not be written. Inspect the original summary.json and junit.xml in $root.")
                    return 2
                }
            }
        }
        for (shard in result.shards) {
            val passed = shard.flows.count { it.status == "passed" }
            val problem = shard.reason?.let { " ($it)" }.orEmpty()
            println("[shard ${shard.index}] $passed/${shard.flows.size} passed, released=${shard.released}$problem")
            if (shard.reason == "INPUT_RECHECK_FAILED" || shard.reason == "INPUTS_CHANGED_DURING_RUN") {
                println("Recheck the Flow inputs and refresh the plan before running.")
            } else if (shard.reason == "LAYOUT_RPC_LISTENER_MISSING") {
                println("Prepare UITest RPC on each target or allow automatic HDC fallback.")
            }
            if (shard.status != "passed" && shard.attempt != null) {
                println("See ${shard.attempt}/result.json")
            }
        }
        println("HarmonyOS batch ${result.status} in ${result.elapsedMs} ms: ${root.resolve("summary.json")}")
        return when (result.status) { "passed" -> 0; "failed" -> 1; else -> 2 }
    }

    private fun execute(slot: Int, gate: ShardStartGate): ShardOutcome {
        val assignment = schedule.report.shards[slot]
        val device = devices[slot]
        val chunk = schedule.chunks[slot]
        val directory = root.resolve("shard-${slot + 1}")
        val runId = UUID.randomUUID().toString()
        val attemptId = UUID.randomUUID().toString()
        var attempt: String? = null
        var agent: HarmonyOsCliAgentReport? = null
        var ready: Long? = null
        var start: Long? = null
        var duration: Long? = null
        var result: TestExecutionSummary? = null
        var problem: String? = null
        var closed = false
        var failure: Exception? = null
        var failureCode: String? = null
        try {
            Files.createDirectory(directory)
            val flows = (chunk.sequence.flows + chunk.flowsToRun).mapTo(linkedSetOf()) { it.toFile() }
            val report = HarmonyOsCliAgentReport.create(
                directory.resolve("agent"), runId, attemptId, 1, device, flows,
                mapOf("environment" to (env.withInjectedShellEnvVars() - "MAESTRO_HARMONYOS_LAYOUT_RPC_EMULATORS"),
                    "shard" to slot + 1, "mode" to schedule.report.mode, "workspace" to schedule.root.toString(),
                    "assignment" to assignment),
            )
            agent = report
            if (localReplay) report.useReplayCheckpoints()
            attempt = root.relativize(report.directory).joinToString("/")
            val session = report.sessionStarted(device)
            val driverConfig = HarmonyOsSessionSupport.driverConfig().copy(concurrentShard = devices.size > 1)
            HarmonyOsSessionSupport.withSession(device, config = driverConfig) { opened ->
                preparedApp?.let { app ->
                    try {
                        app.verify(device, opened.maestro.driver as maestro.drivers.HarmonyOSDriver)
                    } catch (error: Exception) {
                        gate.abort()
                        if (error is InterruptedException || Thread.currentThread().isInterrupted) throw error
                        problem = "HAP_RECHECK_FAILED"
                        report.failed(CliError("Unable to verify the prepared application. No Flow was started."))
                        return@withSession
                    }
                }
                ready = elapsed()
                if (!gate.awaitReady()) {
                    problem = gate.reason
                    report.failed(CliError(when (problem) {
                        "INPUT_RECHECK_FAILED" -> "Could not revalidate Flow inputs. Refresh the plan. No Flow was started."
                        "BATCH_PREPARE_TIMEOUT" -> "Timed out waiting for all devices. No Flow was started."
                        else -> "At least one worker was not ready. No Flow was started."
                    }))
                    return@withSession
                }
                start = elapsed()
                try {
                    result = runBlocking(ShardLogContext(attemptId)) {
                        TestSuiteInteractor(
                            maestro = opened.maestro, device = opened.device,
                            reporter = ReporterFactory.buildReporter(ReportFormat.JUNIT, suiteName),
                            shardIndex = slot, captureSteps = format == ReportFormat.HTML_DETAILED, agentReport = report,
                        ).runTestSuite(chunk, null, env, report.directory.resolve("flows"), device)
                    }
                } catch (error: Exception) {
                    problem = "RUN_INTERRUPTED"
                    report.failed(error)
                } finally {
                    duration = elapsed() - start!!
                }
            }
            // The session callback has returned AND the durable lease is now closed.
            report.sessionClosedNormally(session)
            closed = true
            result?.let { raw ->
                val xml = report.directory.resolve("junit.xml")
                HarmonyOsShardResults.report(raw, ReportFormat.JUNIT, suiteName, xml)
                report.junit(xml)
                raw.suites.singleOrNull()?.let { HarmonyOsShardResults.recordTests(report, slot + 1, schedule.root, it, xml) }
            }
        } catch (error: Exception) {
            gate.abort()
            failure = error
            problem = when {
                closed -> "REPORT_WRITE_FAILED"
                ready != null -> "RELEASE_UNCONFIRMED"
                error is HarmonyOSLayoutRpcUnavailable && error.reason == "listener_missing" -> "LAYOUT_RPC_LISTENER_MISSING"
                error is HarmonyOSLayoutRpcUnavailable -> "LAYOUT_RPC_UNAVAILABLE"
                else -> HarmonyOsAgentProtocol.error(error).code
            }
        }
        var released = false
        if (agent != null) {
            try {
                agent.finish(result?.passed == true, failure)
                val receipt = json.readTree(agent.directory.resolve("result.json").toFile())["data"]
                val bound = receipt["deviceId"].textValue() == device && receipt["attemptId"].textValue() == attemptId &&
                    receipt["runId"].textValue() == runId
                released = closed && bound && receipt["cleanup"]["state"].textValue() == "complete" &&
                    receipt["cleanup"]["errors"].isArray && receipt["cleanup"]["errors"].isEmpty
                if (bound && receipt["status"]?.textValue() == "failed") {
                    failureCode = receipt["error"]?.get("code")?.textValue()?.takeIf { it.matches(Regex("[A-Z0-9_]{1,80}")) }
                }
                if (problem == null && receipt["status"].textValue() != if (result?.passed == true) "passed" else "failed") {
                    problem = "RESULT_UNCONFIRMED"
                }
            } catch (_: Exception) {
                problem = "REPORT_UNCONFIRMED"
            }
        }
        return HarmonyOsShardResults.outcome(
            assignment, schedule.root, result?.suites?.singleOrNull(), problem, released, attempt,
            ready, start, duration, elapsed(), failureCode,
        )
    }
}
