package maestro.cli.harmonyos

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import maestro.Maestro
import maestro.cli.CliError
import maestro.cli.runner.TestSuiteInteractor
import maestro.drivers.HarmonyOSDriver
import maestro.orchestra.workspace.WorkspaceExecutionPlanner
import maestro.cli.model.FlowStatus
import maestro.cli.model.TestExecutionSummary.FlowResult
import maestro.cli.model.TestExecutionSummary.SuiteResult
import maestro.cli.report.ReportFormat
import maestro.cli.report.TestDebugReporter
import maestro.cli.util.FileUtils.toCwdRelativeOrAbsoluteString
import maestro.harmonyos.hdc.HdcClient
import maestro.harmonyos.hdc.HdcCommandResult
import maestro.harmonyos.hdc.HdcCommandRunner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class HarmonyOsShardRunnerTest {
    @TempDir lateinit var root: Path
    private val aggregate = HarmonyOsShardResults
    private val entries = listOf("first/login.yaml", "second/login.yaml").map { ShardEntry(it, "b".repeat(64)) }

    @Test fun anUnconfirmedInputBlocksBothExecutionListsBeforeTheNextYamlIsOpened() = runBlocking {
        val driver = mockk<HarmonyOSDriver>()
        every { driver.commandCompletionUnconfirmed } returns true
        val maestro = mockk<Maestro>()
        every { maestro.driver } returns driver
        // Neither entry exists. Even opening the next YAML would cause a different error.
        val plan = WorkspaceExecutionPlanner.ExecutionPlan(
            listOf(root.resolve("second.yaml")),
            WorkspaceExecutionPlanner.FlowSequence(listOf(root.resolve("first.yaml")), continueOnFailure = true),
        )
        val result = TestSuiteInteractor(maestro = maestro, reporter = mockk()).runTestSuite(
            plan, null, emptyMap(), root,
        )
        assertThat(result.passed).isFalse()
        assertThat(result.totalTests).isEqualTo(0)
        assertThat(result.suites.single().flows).isEmpty()
    }

    @Test fun requestedOrderWinsAndInvalidDevicesDoNotStartDiscovery() {
        val calls = AtomicInteger()
        val hdc = HdcClient(runner = HdcCommandRunner { command, _ ->
            calls.incrementAndGet()
            assertThat(command.takeLast(2)).containsExactly("list", "targets").inOrder()
            HdcCommandResult(0, "alpha\nbeta\nextra\n", "")
        })
        for (invalid in listOf(null, "", ",", "alpha", "alpha,alpha", "alpha, alpha ", "bad;,ok", "a,b,c")) {
            assertThrows<CliError> { ShardDevices.selected(invalid, 2, hdc) }
        }
        assertThat(calls.get()).isEqualTo(0)
        assertThat(ShardDevices.selected("beta, alpha", 2, hdc)).containsExactly("beta", "alpha").inOrder()
        assertThat(calls.get()).isEqualTo(1)
        val missing = assertThrows<CliError> { ShardDevices.selected("alpha,offline", 2, hdc) }
        assertThat(missing.message).contains("[2]")
        assertThat(missing.message).doesNotContain("offline")
    }

    @Test fun workersWaitForEverySessionAndOneFinalSourceCheck() {
        val ready = CountDownLatch(2)
        val verified = AtomicInteger()
        val gate = ShardStartGate(3) { verified.incrementAndGet() }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val a = pool.submit<Boolean> { ready.countDown(); gate.awaitReady() }
            val b = pool.submit<Boolean> { ready.countDown(); gate.awaitReady() }
            assertThat(ready.await(5, SECONDS)).isTrue()
            assertThat(a.isDone || b.isDone).isFalse()
            assertThat(verified.get()).isEqualTo(0)
            assertThat(gate.awaitReady()).isTrue()
            gate.abort() // A completed worker must not invalidate a sibling which just passed the gate.
            assertThat(a.get(5, SECONDS) && b.get(5, SECONDS)).isTrue()
            assertThat(verified.get()).isEqualTo(1)
        } finally {
            gate.abort()
            pool.shutdownNow()
        }
    }

    @Test fun abortTimeoutAndRevalidationFailureNeverStartFlows() {
        val early = ShardStartGate(2) { error("no verification on abort") }
        early.abort()
        assertThat(early.awaitReady()).isFalse()
        assertThat(early.awaitReady()).isFalse()
        val missing = ShardStartGate(2, 1) { error("late arrival") }
        assertThat(missing.awaitReady()).isFalse()
        assertThat(missing.awaitReady()).isFalse()
        assertThat(missing.reason).isEqualTo("BATCH_PREPARE_TIMEOUT")
        val modified = ShardStartGate(1) { throw CliError("input changed") }
        assertThat(modified.awaitReady()).isFalse()
        modified.abort()
        assertThat(modified.reason).isEqualTo("INPUT_RECHECK_FAILED")
        assertThat(early.reason).isEqualTo("BATCH_NOT_STARTED")
    }

    private fun execution(name: String, pass: Boolean = true, ms: Long = 44) = FlowResult(
        "login", "login.yaml", if (pass) FlowStatus.SUCCESS else FlowStatus.ERROR,
        if (pass) null else maestro.cli.model.TestExecutionSummary.Failure("failed"), ms.milliseconds,
        filePath = root.resolve(name).toCwdRelativeOrAbsoluteString(),
    )

    private fun outcome(index: Int, raw: SuiteResult?, released: Boolean = true, reason: String? = null) =
        aggregate.outcome(ShardAssignment(index, entries), root, raw, reason, released, "shard-$index/agent/example",
            50L, if (raw != null) 55L else null, if (raw != null) 120L else null, 205L)

    private val success get() = SuiteResult(true, entries.map { execution(it.file) })
    private val plan = ShardPlan("all", "all", emptyList(), null, 2, 2, listOf(ShardAssignment(1, entries), ShardAssignment(2, entries)))

    @Test fun lateSourceChangesInvalidateTheBatchWithoutDisowningRealOutcomesOrCleanup() {
        val (batch, xml) = aggregate.combine(plan, listOf(outcome(1, success), outcome(2, success)), 212, inputsMatch = false)
        assertThat(batch.status).isEqualTo("incomplete")
        for (shard in batch.shards) {
            assertThat(shard.reason).isEqualTo("INPUTS_CHANGED_DURING_RUN")
            assertThat(shard.released).isTrue()
            assertThat(shard.flows.map { it.status }).containsExactly("passed", "passed")
        }
        assertThat(xml.passed).isFalse()
        assertThat(xml.passedCount).isEqualTo(4)
        assertThat(xml.suites.all { it.failures().size == 1 }).isTrue()
        val file = root.resolve("stale.json")
        aggregate.write(file, batch)
        assertThrows<CliError> { ShardTimings.read(file) }
    }

    @Test fun mixedAndMissingResultsCannotBeReportedAsPassing() {
        for (broken in listOf(
            outcome(2, success, false), outcome(2, null, reason = "BATCH_NOT_STARTED"),
            outcome(2, success, reason = "REPORT_UNCONFIRMED"), outcome(2, success.copy(passed = false)),
            outcome(2, SuiteResult(true, listOf(execution("other/login.yaml"), execution(entries[1].file)))),
            outcome(2, SuiteResult(true, listOf(execution(entries[0].file), execution(entries[0].file)))) ,
        )) {
            val (batch, xml) = aggregate.combine(plan, listOf(outcome(1, success), broken), 211)
            assertThat(batch.status).isEqualTo("incomplete")
            assertThat(xml.passed).isFalse()
            assertThat(xml.suites[1].failures()).isNotEmpty()
        }
        val waiting = outcome(1, null, reason = "BATCH_NOT_STARTED")
        assertThat(waiting.receipt.flows.map { it.status }).containsExactly("not-run", "not-run")
        val partial = outcome(2, SuiteResult(false, listOf(execution(entries[0].file, false))))
        assertThat(partial.receipt.flows.map { it.status }).containsExactly("failed", "not-run").inOrder()
        assertThat(partial.receipt.status).isEqualTo("incomplete")
        assertThrows<IllegalArgumentException> { aggregate.combine(plan, listOf(waiting, waiting), 211) }
    }

    @Test fun identityComesFromPathsAndReplicasRemainSeparateInJUnitAndHistory() {
        val differentOrder = SuiteResult(true, listOf(execution(entries[1].file, ms = 77), execution(entries[0].file)))
        val all = listOf(outcome(1, differentOrder), outcome(2, success))
        val (batch, xml) = aggregate.combine(plan, all, 211)
        assertThat(batch.status).isEqualTo("passed")
        assertThat(batch.shards.first().flows.map { it.elapsedMs }).containsExactly(44L, 77L).inOrder()
        assertThat(xml.totalTests).isEqualTo(4)
        val junit = root.resolve("junit.xml")
        aggregate.report(xml, ReportFormat.JUNIT, "suite", junit)
        assertThrows<FileAlreadyExistsException> { aggregate.report(xml, ReportFormat.JUNIT, "suite", junit) }
        val text = Files.readString(junit)
        for (i in 1..2) for (entry in entries) assertThat(text).contains("classname=\"shard-$i/${entry.file}\"")
        val file = root.resolve("summary.json")
        aggregate.write(file, batch)
        val history = ShardTimings.read(file)
        assertThat(history).hasSize(2)
        // Both replicas contribute. The midpoint of 44 and 77 is truncated to whole milliseconds.
        assertThat(history[entries[1].file to entries[1].sha256]).isEqualTo(60L)
        assertThat(Files.readString(file)).doesNotContain(root.toString())
        val failure = SuiteResult(false, listOf(execution(entries[0].file, false), execution(entries[1].file)))
        val (failed, report) = aggregate.combine(plan, listOf(all[0], outcome(2, failure)), 214)
        assertThat(failed.status).isEqualTo("failed")
        assertThat(report.passedCount).isEqualTo(3)
        assertThat(report.totalTests).isEqualTo(4)
    }

    @Test fun sameDisplayNamesAndWindowsSeparatorsStayUnderTheirAssignedFolder() {
        val name = "a\\..\\other/name: same"
        val first = TestDebugReporter.createFlowDir(root, name, 0)
        val second = TestDebugReporter.createFlowDir(root, name, 0)
        assertThat(first.parent).isEqualTo(root)
        assertThat(second.parent).isEqualTo(root)
        assertThat(first.fileName.toString()).doesNotContain("\\")
        assertThat(first).isNotEqualTo(second)
    }
}
