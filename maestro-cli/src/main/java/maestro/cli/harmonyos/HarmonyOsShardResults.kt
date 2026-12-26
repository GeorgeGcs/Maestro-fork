package maestro.cli.harmonyos

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.cli.CliError
import maestro.cli.model.FlowStatus
import maestro.cli.model.TestExecutionSummary
import maestro.cli.model.TestExecutionSummary.Failure
import maestro.cli.model.TestExecutionSummary.FlowResult
import maestro.cli.model.TestExecutionSummary.SuiteResult
import maestro.cli.report.ReportFormat
import maestro.cli.report.ReporterFactory
import maestro.cli.util.FileUtils.toCwdRelativeOrAbsoluteString
import okio.sink
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

internal data class AssignedFlow(val file: String, val status: String, val elapsedMs: Long?)

internal data class ShardReceipt(
    val index: Int,
    val status: String,
    val reason: String?,
    val released: Boolean,
    val attempt: String?,
    val readyMs: Long?,
    val startMs: Long?,
    val runMs: Long?,
    val finishedMs: Long,
    val flows: List<AssignedFlow>,
)

internal data class ShardOutcome(val receipt: ShardReceipt, val suite: SuiteResult)

internal data class ShardBatch(
    val plan: ShardPlan,
    val status: String,
    val elapsedMs: Long,
    val shards: List<ShardReceipt>,
    val junitSha256: String? = null,
) {
    val protocol = "maestro.harmonyos.shard-result"
    val schemaVersion = 1
}

internal object HarmonyOsShardResults {
    private val json = jacksonObjectMapper()

    /** Keep a plan even on interruption. Only an atomically published final summary can establish a result. */
    fun write(path: Path, value: Any, limit: Int = HarmonyOsShardPlanner.MAX_REPORT_BYTES) {
        val bytes = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(value)
        if (bytes.size >= limit) throw CliError("Shard report too large. Select fewer Flows.")
        val partial = path.resolveSibling(path.fileName.toString() + ".partial")
        Files.write(partial, bytes, StandardOpenOption.CREATE_NEW)
        Files.move(partial, path, StandardCopyOption.ATOMIC_MOVE)
    }

    fun report(summary: TestExecutionSummary, format: ReportFormat, suiteName: String?, output: Path) {
        Files.newOutputStream(output, StandardOpenOption.CREATE_NEW).sink().use {
            ReporterFactory.buildReporter(format, suiteName).report(summary, it)
        }
    }

    fun fileHash(path: Path): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            java.security.DigestInputStream(input, digest).transferTo(java.io.OutputStream.nullOutputStream())
        }
        return java.util.HexFormat.of().formatHex(digest.digest())
    }

    // Keep the observed tests with the native JUnit bytes. A later edit of the outer summary
    // cannot move an assertion failure to another Flow or change its time without detection.
    fun recordTests(report: HarmonyOsCliAgentReport, shard: Int, root: Path, suite: SuiteResult, junit: Path) {
        val cases = suite.flows.map { flow ->
            val source = flow.filePath?.let { Path.of(it).toAbsolutePath().normalize() }
            val file = source?.takeIf { it.startsWith(root) }?.let { root.relativize(it).joinToString("/") }
            mapOf("file" to file, "status" to flow.status.name, "elapsedMs" to flow.duration?.inWholeMilliseconds)
        }
        write(report.directory.resolve("shard-manifest.json"), mapOf(
            "schemaVersion" to 1, "shard" to shard,
            "entries" to listOf(mapOf("relativePath" to "junit.xml", "sizeBytes" to Files.size(junit), "sha256" to fileHash(junit))),
            "tests" to cases,
        ))
        report.recordShardManifest()
    }

    // Never fabricate passing Flow results for missing workers or unconfirmed cleanup.
    fun outcome(
        assignment: ShardAssignment, root: Path, raw: SuiteResult?, reason: String?, released: Boolean,
        attempt: String?, readyMs: Long?, startMs: Long?, runMs: Long?, finishedMs: Long, failureCode: String? = null,
    ): ShardOutcome {
        val name = "shard-${assignment.index}"
        val byIdentity = assignment.entries.associateBy { root.resolve(it.file).toCwdRelativeOrAbsoluteString() }
        val observed = raw?.flows.orEmpty().associateBy { it.filePath }
        val bound = raw != null && observed.keys.all { it != null && it in byIdentity } && observed.size == raw.flows.size &&
            observed.isNotEmpty() &&
            raw.flows.all { it.status in setOf(FlowStatus.SUCCESS, FlowStatus.ERROR) } &&
            raw.passed == raw.flows.all { it.status == FlowStatus.SUCCESS }
        val valid = bound && observed.size == assignment.entries.size
        val issue = when {
            reason != null -> reason
            !released -> "RELEASE_UNCONFIRMED"
            !valid -> "RESULT_INCOMPLETE"
            else -> null
        }
        val status = when {
            issue != null -> "incomplete"
            raw?.passed == true -> "passed"
            else -> "failed"
        }
        val entries = assignment.entries.map { input ->
            val result = observed[root.resolve(input.file).toCwdRelativeOrAbsoluteString()]?.takeIf { bound }
            val state = when {
                result == null && (startMs == null || bound) -> "not-run"
                result == null -> "unknown"
                result.status == FlowStatus.SUCCESS -> "passed"
                else -> "failed"
            }
            AssignedFlow(input.file, state, result?.duration?.inWholeMilliseconds)
        }
        val reasonCode = issue ?: failureCode.takeIf { status == "failed" }
        val receipt = ShardReceipt(assignment.index, status, reasonCode, released, attempt, readyMs, startMs, runMs, finishedMs, entries)
        val flows = if (bound) raw!!.flows.map { flow ->
            val path = byIdentity.getValue(checkNotNull(flow.filePath)).file
            // Same display names and all-device copies must remain distinct to JUnit consumers.
            flow.copy(filePath = path, properties = flow.properties.orEmpty() +
                mapOf("junitClassname" to "$name/$path", "junitId" to "$name/$path"))
        } else emptyList()
        val diagnostic = if (issue == null) emptyList() else listOf(
            FlowResult("$name execution", null, FlowStatus.ERROR, Failure(issue)),
        )
        val suite = SuiteResult(status == "passed", flows + diagnostic, raw?.duration, raw?.startTime, name)
        return ShardOutcome(receipt, suite)
    }

    fun combine(
        plan: ShardPlan, workers: List<ShardOutcome>, elapsedMs: Long, inputsMatch: Boolean = true,
    ): Pair<ShardBatch, TestExecutionSummary> {
        require(workers.isNotEmpty() && workers.size == plan.shards.size)
        // Keep the observed outcomes and handoff state. A changed input invalidates the batch
        // comparison even if all assertions on the versions actually executed happened to pass.
        val final = if (inputsMatch) workers else workers.map { worker ->
            if (worker.receipt.status == "incomplete") return@map worker
            val code = "INPUTS_CHANGED_DURING_RUN"
            val diagnostic = FlowResult("shard-${worker.receipt.index} inputs", null, FlowStatus.ERROR, Failure(code))
            worker.copy(
                receipt = worker.receipt.copy(status = "incomplete", reason = code),
                suite = worker.suite.copy(passed = false, flows = worker.suite.flows + diagnostic),
            )
        }
        val receipts = final.map { it.receipt }
        receipts.forEachIndexed { i, result ->
            require(result.index == i + 1 && result.flows.map { it.file } == plan.shards[i].entries.map { it.file })
        }
        val status = when {
            receipts.any { !it.released || it.status !in setOf("passed", "failed") } -> "incomplete"
            receipts.all { it.status == "passed" && it.flows.all { f -> f.status == "passed" } } -> "passed"
            else -> "failed"
        }
        val results = final.map { it.suite }
        val cases = results.flatMap { it.flows }
        return ShardBatch(plan, status, elapsedMs, receipts) to TestExecutionSummary(
            status == "passed", results, cases.count { it.status == FlowStatus.SUCCESS }, cases.size,
        )
    }
}
