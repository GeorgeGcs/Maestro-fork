package maestro.cli.harmonyos

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.google.common.truth.Truth.assertThat
import maestro.cli.CliError
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

class HarmonyOsReplayTest {
    @TempDir lateinit var root: Path
    private val main get() = root.resolve("entry.yaml")
    private fun write(path: Path, command: String) {
        Files.writeString(path, "appId: demo.app\n---\n- $command\n")
    }
    private fun selection(): ReplaySelection {
        write(main, "launchApp")
        return ReplaySelection(setOf(main))
    }
    private fun result(schedule: ShardSchedule, released: Boolean = true, status: String = "passed") =
        ShardBatch(schedule.report, status, 100, listOf(
            ShardReceipt(1, status, null, released, null, 1, 2, 3, 4, emptyList())
        ))
    private val output = ByteArrayOutputStream()
    private fun events() = output.toString(Charsets.UTF_8).trim().lines().map { jacksonObjectMapper().readTree(it) }

    @Test fun changesInATransitiveInputEvenWithTheSameSizeAndTimeInvalidateTheSelection() {
        val child = root.resolve("child.yaml")
        val leaf = root.resolve("leaf.yaml")
        write(main, "runFlow: child.yaml")
        write(child, "runFlow: leaf.yaml")
        write(leaf, "assertVisible: blue")
        val selection = ReplaySelection(setOf(main))
        val first = selection.select()
        assertThat(first.second).isFalse()
        assertThat(selection.select().second).isTrue()
        val time = Files.getLastModifiedTime(leaf)
        write(leaf, "assertVisible: pink")
        Files.setLastModifiedTime(leaf, time)
        val edited = selection.select()
        assertThat(edited.second).isFalse()
        assertThat(edited.first.report).isNotEqualTo(first.first.report)
        assertThat(selection.select().second).isTrue()
        Files.delete(leaf)
        assertThrows<CliError> { selection.select() }
    }

    @Test fun directoriesAreRescannedForNewMembers() {
        write(main, "launchApp")
        val selection = ReplaySelection(setOf(root))
        assertThat(selection.select().first.report.selected).isEqualTo(1)
        write(root.resolve("another.yaml"), "launchApp")
        assertThat(selection.select().first.report.selected).isEqualTo(2)
    }

    @Test fun processRequestsSeriallyAndReportOnlyAfterRelease() {
        val runs = mutableListOf<Int>()
        val replay = HarmonyOsReplay(selection()) { schedule, n ->
            runs += n
            result(schedule, status = if (n == 1) "failed" else "passed")
        }
        assertThat(replay.serve("run\r\nrun\nquit\nrun\n".byteInputStream(), output)).isEqualTo(1)
        assertThat(runs).containsExactly(1, 2).inOrder()
        assertThat(events().map { it["event"].asText() }).containsExactly("ready", "result", "result").inOrder()
        assertThat(events()[1]["planReused"].asBoolean()).isFalse()
        assertThat(events()[2]["planReused"].asBoolean()).isTrue()
        assertThat(events()[2]["summary"].asText()).isEqualTo("batch-2/summary.json")
    }

    @Test fun unconfirmedResultsOrLostOwnershipBlockFurtherRequestsEvenWithBufferedInput() {
        for (failure in 0..2) {
            var calls = 0
            val replay = HarmonyOsReplay(selection()) { schedule, _ ->
                calls++
                when (failure) {
                    0 -> result(schedule, released = false)
                    1 -> result(schedule, status = "incomplete")
                    else -> throw java.io.IOException("lost receipt")
                }
            }
            assertThat(replay.serve("run\nrun\n".byteInputStream(), output)).isEqualTo(2)
            assertThat(calls).isEqualTo(1)
        }
    }

    @Test fun doNotRunOnEofPartialInvalidOrOversizedInput() {
        for (request in listOf("", "run", "r\n", "run\r\r\n", "run ".repeat(1_000))) {
            val replay = HarmonyOsReplay(selection()) { _, _ -> error("unexpected device operation") }
            assertThat(replay.serve(request.byteInputStream(), output)).isEqualTo(if (request.isEmpty()) 0 else 2)
        }
    }

    @Test fun countStopsAtFirstFailureOrLimitAndNeverReadsStdin() {
        val replay = HarmonyOsReplay(selection()) { schedule, n ->
            result(schedule, status = if (n == 3) "failed" else "passed")
        }
        assertThat(replay.serve("quit\n".byteInputStream(), output, 2)).isEqualTo(0)
        assertThat(events()).hasSize(3)
        output.reset()
        assertThat(replay.serve("quit\n".byteInputStream(), output, 5)).isEqualTo(1)
        assertThat(events()).hasSize(4)
        assertThrows<IllegalArgumentException> { replay.serve("".byteInputStream(), output, 0) }
    }

    @Test fun validEditsReplanOnDemandButStopAFixedExperiment() {
        for (fixed in listOf(true, false)) {
            output.reset()
            val replay = HarmonyOsReplay(selection()) { schedule, n ->
                if (n == 1) write(main, "assertVisible: new")
                result(schedule)
            }
            val status = replay.serve("run\nrun\n".byteInputStream(), output, if (fixed) 2 else null)
            assertThat(status).isEqualTo(if (fixed) 2 else 0)
            if (fixed) assertThat(events().last()["reason"].asText()).isEqualTo("INPUTS_CHANGED")
            else assertThat(events().last()["planReused"].asBoolean()).isFalse()
        }
        assertThrows<IllegalArgumentException> {
            HarmonyOsReplay(selection()) { _, _ -> error("too many") }.serve("".byteInputStream(), output, 101)
        }
    }

    @Test fun invalidEditsNeverReachTheRunner() {
        val replay = HarmonyOsReplay(selection()) { schedule, n ->
            check(n == 1)
            Files.writeString(main, "not valid\n")
            result(schedule)
        }
        assertThat(replay.serve("run\nrun\n".byteInputStream(), output)).isEqualTo(2)
        assertThat(events().last()["reason"].asText()).isEqualTo("INVALID_INPUT")
    }
}
