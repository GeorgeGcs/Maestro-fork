package maestro.cli.harmonyos

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.google.common.truth.Truth.assertThat
import maestro.cli.CliError
import maestro.cli.isOfflineFlowCheck
import maestro.orchestra.workspace.WorkspaceExecutionPlanner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class HarmonyOsShardPlanTest {
    @TempDir lateinit var root: Path
    private val planner = HarmonyOsShardPlanner
    private val mapper = jacksonObjectMapper()

    private fun entries(size: Int) = (0 until size).map { ShardEntry("suite/$it.yaml", "a".repeat(64)) }

    @Test fun offlineRoutingIsIndependentOfWhereTheWordAppears() {
        assertThat(isOfflineFlowCheck(arrayOf("--platform", "harmonyos", "harmonyos-plan", "suite"))).isTrue()
        assertThat(isOfflineFlowCheck(arrayOf("test", "--", "harmonyos-plan"))).isFalse()
    }

    @Test fun countMustBeUnambiguousAndBounded() {
        assertThat(planner.validateCounts(null, null)).isEqualTo(1)
        assertThat(planner.validateCounts(null, null, 2)).isEqualTo(2)
        for (n in listOf(-1, 0, 17, Int.MAX_VALUE)) {
            assertThrows<CliError> { planner.validateCounts(n, null) }
            assertThrows<CliError> { planner.validateCounts(null, n) }
            assertThrows<CliError> { planner.validateCounts(null, null, n) }
        }
        assertThrows<CliError> { planner.validateCounts(1, 2) }
        assertThrows<CliError> { planner.validateCounts(1, null, 1) }
        assertThrows<CliError> { planner.validateCounts(null, 1, 1) }
    }

    @Test fun splitAndReplicationHaveDifferentDenominators() {
        val input = entries(7)
        val split = planner.distribute(input, 3, false, emptyMap())
        assertThat(split.map { it.entries.size }).containsExactly(3, 2, 2).inOrder()
        assertThat(split[0].entries).containsExactly(input[0], input[3], input[6]).inOrder()
        assertThat(split.flatMap { it.entries }).containsExactlyElementsIn(input)
        assertThat(split.all { it.estimatedMs == null }).isTrue()
        assertThat(planner.distribute(input, 3, true, emptyMap()).map { it.entries })
            .containsExactly(input, input, input)
    }

    @Test fun measuredDurationsOnlyAffectDistributionAndNeverOverrideInputOrderOnDevice() {
        val input = entries(4)
        val times = listOf(9L, 1L, 8L, 2L)
        val measured = input.mapIndexed { i, entry -> (entry.file to entry.sha256) to times[i] }.toMap()
        val result = planner.distribute(input, 2, false, measured)
        assertThat(result.map { it.estimatedMs }).containsExactly(10L, 10L)
        assertThat(result[0].entries.map { it.file }).containsExactly("suite/0.yaml", "suite/1.yaml").inOrder()
        assertThat(result[1].entries.map { it.file }).containsExactly("suite/2.yaml", "suite/3.yaml").inOrder()
        val updated = input + ShardEntry("new.yaml", "b".repeat(64))
        val next = planner.distribute(updated, 2, false, measured)
        val fresh = next.flatMap { it.entries }.single { !it.timed }
        assertThat(fresh.file).isEqualTo("new.yaml")
        assertThat(fresh.estimatedMs).isEqualTo(5L)
    }

    @Test fun deterministicAssignmentWithTiesAndDegenerateSamples() {
        for (size in 1..55) {
            val input = entries(size)
            val timed = input.associate { (it.file to it.sha256) to if (size % 2 == 0) 0L else it.file.length.toLong() }
            for (count in 1..minOf(size, 16)) {
                val result = planner.distribute(input, count, false, timed)
                assertThat(result).isEqualTo(planner.distribute(input, count, false, timed))
                assertThat(result.flatMap { it.entries }.map { it.file }).containsExactlyElementsIn(input.map { it.file })
                assertThat(result.none { it.entries.isEmpty() }).isTrue()
                for (shard in result) {
                    assertThat(shard.entries.map { input.indexOfFirst { e -> e.file == it.file } }).isInStrictOrder()
                }
            }
        }
    }

    private fun setup() {
        for (dir in listOf("alpha", "beta")) {
            Files.createDirectories(root.resolve(dir))
            Files.writeString(root.resolve("$dir/login.yaml"), "appId: demo.app\n---\n- tapOn: Button\n")
        }
        Files.writeString(root.resolve("config.yaml"), "flows:\n  - '**/*.yaml'\n")
    }

    @Test fun devicePrerequisitesOverrideTimingsButCannotAddUnknownInputsOrLeaveAnIdleDevice() {
        val input = entries(5)
        val selected = input.mapTo(linkedSetOf()) { it.file }
        val file = root.resolve("fixtures.json")
        fun read(value: String): Map<String, Int> {
            Files.writeString(file, value)
            return ShardAffinity.read(file, selected, 2)
        }
        val pinned = read("""{"suite/0.yaml":2,"suite/3.yaml":2,"suite/4.yaml":2}""")
        val expected = listOf(input[0].file, input[3].file, input[4].file)
        for (samples in listOf(emptyMap(), input.associate { (it.file to it.sha256) to 100L })) {
            val slots = planner.distribute(input, 2, false, samples, pinned)
            assertThat(slots[1].entries.map { it.file }).containsExactlyElementsIn(expected).inOrder()
            assertThat(slots[1].entries.all { it.pinned }).isTrue()
            assertThat(slots[0].entries.none { it.pinned }).isTrue()
        }
        assertThrows<CliError> { planner.distribute(input, 2, false, emptyMap(), selected.associateWith { 1 }) }
        for (bad in listOf("{}", "[]", """{"suite/0.yaml":2,"suite/0.yaml":1}""",
            """{"suite/0.yaml":3}""", """{"suite/0.yaml":0}""", """{"suite/0.yaml":"1"}""",
            """{"suite/0.yaml":1.5}""", """{"suite/0.yaml":1} {}""", """{"../suite/0.yaml":1}""",
            """{"suite/extra.yaml":1}""", """{"suite/0.yaml":true}""")) {
            assertThrows<CliError> { read(bad) }
        }
        setup()
        val native = WorkspaceExecutionPlanner.plan(setOf(root), emptyList(), emptyList(), null)
        assertThrows<CliError> { planner.plan(native, setOf(root), null, 2, null, null, workingDirectory = root, affinity = file) }
        assertThrows<CliError> { planner.plan(native, setOf(root), 1, null, null, null, workingDirectory = root, affinity = file) }
    }

    @Test fun namesAreScopedByPathAndInputsAreVerifiedAgain() {
        setup()
        val native = WorkspaceExecutionPlanner.plan(setOf(root), emptyList(), emptyList(), null)
        fun plan(count: Int) = planner.plan(native, setOf(root), count, null, null, null, workingDirectory = root)
        assertThrows<CliError> { plan(3) }
        val schedule = plan(2)
        val json = mapper.writeValueAsString(schedule.report)
        assertThat(json).doesNotContain(root.fileName.toString())
        assertThat(schedule.report.shards.flatMap { it.entries }.map { it.file })
            .containsExactly("alpha/login.yaml", "beta/login.yaml")
        assertThat(schedule.chunks.map { it.flowsToRun.single() }).containsExactlyElementsIn(native.flowsToRun)
        val ordered = native.copy(flowsToRun = emptyList(), sequence = native.sequence.copy(flows = native.flowsToRun))
        assertThrows<CliError> { planner.plan(ordered, setOf(root), 2, null, null, null, workingDirectory = root) }
        val cloned = planner.plan(ordered, setOf(root), null, 2, null, null, workingDirectory = root)
        assertThat(cloned.chunks.map { it.sequence }).containsExactly(ordered.sequence, ordered.sequence)
        schedule.verifySources()
        Files.writeString(root.resolve("beta/login.yaml"), "new")
        assertThrows<CliError> { schedule.verifySources() }
    }

    @Test fun changedChildOrConfigInvalidatesTimingsAndIsRecheckedBeforeAnyDispatch() {
        val folder = Files.createDirectories(root.resolve("tests"))
        val child = root.resolve("common.yaml")
        val script = root.resolve("setup.js")
        val config = folder.resolve("config.yaml")
        fun write(file: Path, body: String) = Files.writeString(file, "appId: org.example.app\n---\n$body\n")
        Files.writeString(script, "output.text='first';")
        Files.writeString(config, "flows:\n  - '*.yaml'\n")
        write(child, "- runScript: setup.js")
        write(folder.resolve("entry.yaml"), "- runFlow: ../common.yaml")
        write(folder.resolve("other.yaml"), "- back")
        fun schedule(): ShardSchedule {
            val inputs = setOf(folder)
            val track = ShardSources()
            val check = HarmonyOsFlowCheck.checkInputs(inputs, track = track)
            assertThat(check.exitCode).isEqualTo(0)
            val native = WorkspaceExecutionPlanner.plan(inputs, emptyList(), emptyList(), null)
            return planner.plan(native, inputs, 2, null, null, null, workingDirectory = root, sources = track)
        }
        fun keys(schedule: ShardSchedule) = schedule.report.shards.flatMap { it.entries }.associate { it.file to it.timingKey() }
        val first = schedule()
        first.verifySources()
        Files.writeString(script, "output.text='second';")
        assertThrows<CliError> { first.verifySources() }
        val second = schedule()
        assertThat(keys(first)["tests/entry.yaml"]).isNotEqualTo(keys(second)["tests/entry.yaml"])
        assertThat(keys(first)["tests/other.yaml"]).isEqualTo(keys(second)["tests/other.yaml"])
        write(child, "- back")
        assertThrows<CliError> { second.verifySources() }
        val changed = schedule()
        Files.writeString(config, "flows:\n  - '*.yaml'\n# revised\n")
        assertThrows<CliError> { changed.verifySources() }
        assertThat(keys(schedule())["tests/other.yaml"]).isNotEqualTo(keys(changed)["tests/other.yaml"])
    }

    @Test fun anUnresolvedReferenceDoesNotReuseAnOldTiming() {
        val entry = root.resolve("check.yaml")
        Files.writeString(entry, "appId: org.example.app\n---\n- assertScreenshot: \${GOLDEN}.png\n")
        val inputs = setOf(entry)
        val track = ShardSources()
        assertThat(HarmonyOsFlowCheck.checkInputs(inputs, track = track).exitCode).isEqualTo(0)
        val original = WorkspaceExecutionPlanner.plan(inputs, emptyList(), emptyList(), null)
        val schedule = planner.plan(original, inputs, 1, null, null, null, workingDirectory = root, sources = track)
        val actual = schedule.report.shards.single().entries.single()
        assertThat(actual.unresolved).isTrue()
        assertThat(actual.timingKey()).isNull()
    }

    @Test fun timingsUseTheMiddleValueOrMidpointInWholeMilliseconds() {
        assertThat(ShardTimings.median(emptyList())).isNull()
        assertThat(ShardTimings.median(listOf(1L, 10L, 40L))).isEqualTo(10L)
        assertThat(ShardTimings.median(listOf(1L, 10L, 40L, 50L))).isEqualTo(25L)
        assertThat(ShardTimings.median(listOf(1L, 2L))).isEqualTo(1L)
    }

    @Test fun aHistoryFileCannotInjectFlowsOrHideFailures() {
        val entry = entries(1).single()
        val allocation = ShardAssignment(1, listOf(entry))
        val plan = ShardPlan("split", "all", emptyList(), null, 1, 1, listOf(allocation))
        val file = root.resolve("summary.json")
        val data = mapper.writeValueAsString(mapOf(
            "protocol" to "maestro.harmonyos.shard-result", "schemaVersion" to 1, "status" to "passed", "plan" to plan,
            "shards" to listOf(mapOf("index" to 1, "status" to "passed", "released" to true,
                "flows" to listOf(mapOf("file" to entry.file, "status" to "passed", "elapsedMs" to 72)))),
        ))
        Files.writeString(file, data)
        assertThat(ShardTimings.read(file)).containsEntry(entry.file to entry.sha256, 72L)
        val updated = planner.distribute(listOf(entry.copy(sha256 = "b".repeat(64))), 1, false, ShardTimings.read(file))
        assertThat(updated.single().estimatedMs).isNull()
        listOf(
            data.replace("72", "-1"), data.replace("72", "2.5"), data.replace("true", "false"),
            data.replace("unresolved", "missing"), data.replace("\"total\":1", "\"total\":2"),
            data.replace("passed", "failed"), data.replaceFirst("0.yaml", "unseen.yaml"),
            data.replaceFirst("\"index\":1", "\"index\":1,\"index\":2"), data + " {}", "{", "{}",
        ).forEach { bad ->
            Files.writeString(file, bad)
            assertThrows<CliError> { ShardTimings.read(file) }
        }
    }
}
