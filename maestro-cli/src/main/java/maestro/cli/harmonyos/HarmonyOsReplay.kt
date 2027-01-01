package maestro.cli.harmonyos

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.cli.CliError
import maestro.orchestra.workspace.WorkspaceExecutionPlanner
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Only the selection and content digests are reusable. Commands, bindings, drivers, loggers and
 * ownership must be obtained by the ordinary shard runner for each request. */
internal class ReplaySelection(private val files: Set<Path>, private val config: Path? = null) {
    private var cached: ShardSchedule? = null

    fun select(): Pair<ShardSchedule, Boolean> {
        cached?.let { previous ->
            try {
                previous.verifySources()
                return previous to true
            } catch (_: CliError) {
                // A local edit is expected during development. Recheck the complete input graph.
            } catch (_: java.io.IOException) {
                // Renamed, deleted or temporarily unreadable. Never execute the stale plan.
            }
            cached = null
        }
        val sources = ShardSources()
        val check = HarmonyOsFlowCheck.checkInputs(files, config = config, track = sources)
        var execution: WorkspaceExecutionPlanner.ExecutionPlan? = null
        if (check.exitCode == 0) check.guard(files.first()) {
            execution = WorkspaceExecutionPlanner.plan(files, emptyList(), emptyList(), config)
        }
        if (check.exitCode != 0) throw CliError(check.text())
        val schedule = HarmonyOsShardPlanner.plan(
            checkNotNull(execution), files, null, null, null, null, config = config, sources = sources,
        )
        // A directory glob can acquire new members without changing an existing file.
        val entries = schedule.report.shards.single().entries
        if (!check.deferred && files.all { Files.isRegularFile(it) } && entries.none { it.unresolved } &&
            entries.map { schedule.root.resolve(it.file) }.toSet() == files) {
            cached = schedule
        }
        return schedule to false
    }
}

/** One local caller, one explicit device, serial requests. No background queue or open device
 * session while idle. A broken reply pipe or uncertain cleanup must stop subsequent input. */
internal class HarmonyOsReplay(
    private val selection: ReplaySelection,
    private val execute: (ShardSchedule, Int) -> ShardBatch,
) {
    fun serve(input: InputStream, output: OutputStream, count: Int? = null): Int {
        val mapper = jacksonObjectMapper()
        fun reply(type: String, vararg fields: Pair<String, Any?>) {
            val event = linkedMapOf<String, Any?>(
                "protocol" to "maestro.harmonyos.replay", "schemaVersion" to 1, "event" to type,
            )
            event.putAll(fields)
            output.write(mapper.writeValueAsBytes(event))
            output.write(10)
            output.flush()
            if (output is java.io.PrintStream && output.checkError()) throw java.io.IOException("Lost replay client.")
        }

        require(count == null || count in 1..100)
        reply("ready")
        var number = 0
        var exit = 0
        var firstPlan: ShardPlan? = null
        while (count == null || number < count) {
            if (count == null) when (readRequest(input)) {
                "quit", null -> break
                "run" -> Unit
                else -> {
                    reply("rejected", "reason" to "EXPECTED_RUN_OR_QUIT")
                    return 2
                }
            }
            if (++number > 100) {
                reply("rejected", "reason" to "REQUEST_LIMIT")
                return 2
            }
            val start = System.nanoTime()
            fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            val (schedule, reused) = try {
                selection.select()
            } catch (e: Exception) {
                if (e is InterruptedException) Thread.currentThread().interrupt()
                System.err.println(if (e is CliError) e.message else "Cannot check replay inputs.")
                reply("rejected", "batch" to number, "reason" to "INVALID_INPUT")
                if (count != null || Thread.currentThread().isInterrupted) return 2
                exit = 2
                continue
            }
            if (count != null) {
                // Fixed-count runs are a single experiment. Interactive runs may intentionally edit a Flow.
                if (firstPlan != null && firstPlan != schedule.report) {
                    reply("rejected", "batch" to number, "reason" to "INPUTS_CHANGED")
                    return 2
                }
                firstPlan = schedule.report
            }
            val planningMs = elapsed()
            val result = try {
                execute(schedule, number)
            } catch (e: Exception) {
                if (e is InterruptedException) Thread.currentThread().interrupt()
                System.err.println(if (e is CliError) e.message else "Replay could not confirm the batch result.")
                reply("aborted", "batch" to number, "reason" to "RESULT_UNCONFIRMED")
                return 2
            }
            val released = result.shards.singleOrNull()?.released == true
            reply("result", "batch" to number, "planReused" to reused, "planningMs" to planningMs,
                "elapsedMs" to elapsed(), "status" to result.status, "released" to released,
                "summary" to "batch-$number/summary.json")
            if (!released || result.status !in setOf("passed", "failed")) return 2
            if (result.status == "failed") {
                if (count != null) return 1
                exit = maxOf(1, exit)
            }
        }
        return exit
    }

    private fun readRequest(input: InputStream): String? {
        val line = StringBuilder()
        // Require a complete line so that a writer dying halfway through a request cannot start a run.
        while (line.length <= 5) {
            when (val b = input.read()) {
                -1 -> return if (line.isEmpty()) null else ""
                10 -> return line.toString().removeSuffix("\r")
                else -> line.append(b.toChar())
            }
        }
        return ""
    }
}
