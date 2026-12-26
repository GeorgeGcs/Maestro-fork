package maestro.cli.harmonyos

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.cli.CliError
import maestro.cli.util.FileUtils.isWebFlow
import maestro.orchestra.workspace.WorkspaceExecutionPlanner.ExecutionPlan
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

internal data class ShardEntry(
    val file: String,
    val sha256: String,
    val estimatedMs: Long? = null,
    val timed: Boolean = false,
    val pinned: Boolean = false,
    val dependenciesSha256: String? = null,
    val unresolved: Boolean = false,
) {
    fun timingKey() = if (unresolved) null else file to (sha256 + dependenciesSha256.orEmpty())
}

internal data class ShardAssignment(val index: Int, val entries: List<ShardEntry>) {
    val estimatedMs = entries.takeIf { it.isNotEmpty() && it.all { e -> e.estimatedMs != null } }
        ?.sumOf { it.estimatedMs!! }
}

/** Relative paths, without device IDs or command arguments. This is output only, never an executable manifest. */
internal data class ShardPlan(
    val mode: String,
    val selection: String,
    val reasons: List<String>,
    val git: Map<String, String>?,
    val total: Int,
    val selected: Int,
    val shards: List<ShardAssignment>,
) {
    val protocol = "maestro.harmonyos.shard-plan"
    val schemaVersion = 1
}

internal data class ShardSchedule(
    val report: ShardPlan, val chunks: List<ExecutionPlan>, val root: Path, private val watched: Map<String, String>,
) {
    fun verifySources() {
        for ((file, hash) in watched) {
            val source = root.resolve(file)
            if (!Files.isRegularFile(source) || !source.toRealPath().startsWith(root.toRealPath()) ||
                hash != HarmonyOsShardPlanner.digest(source)) {
                throw CliError("A Flow input changed after planning. Refresh the selection before running.")
            }
        }
    }
}

/** Split only at top-level Flow boundaries, after the regular workspace planner has applied tags and order. */
internal object HarmonyOsShardPlanner {
    const val MAX_SHARDS = 16
    const val MAX_ENTRIES = 4096
    const val MAX_REPORT_BYTES = 8 * 1024 * 1024

    fun validateCounts(split: Int?, all: Int?, legacy: Int? = null): Int {
        val supplied = listOfNotNull(split, all, legacy)
        if (supplied.size > 1) throw CliError("Choose exactly one of --shard-split, --shard-all or --shards.")
        val count = supplied.firstOrNull() ?: 1
        if (count !in 1..MAX_SHARDS) throw CliError("HarmonyOS shard count must be in 1..$MAX_SHARDS.")
        return count
    }

    fun plan(
        plan: ExecutionPlan,
        inputs: Set<Path>,
        split: Int?,
        all: Int?,
        history: Path?,
        since: String?,
        include: List<String> = emptyList(),
        exclude: List<String> = emptyList(),
        config: Path? = null,
        workingDirectory: Path = Path.of("").toAbsolutePath().normalize(),
        affinity: Path? = null,
        sources: ShardSources = ShardSources(),
    ): ShardSchedule {
        val count = validateCounts(split, all)
        val replicate = all != null
        if (affinity != null && (replicate || count < 2)) {
            throw CliError("--shard-affinity requires --shard-split with at least two devices.")
        }
        if (replicate && history != null) throw CliError("Use --shard-history with split assignments only.")
        val ordered = plan.sequence.flows
        if (!replicate && count > 1 && ordered.isNotEmpty()) throw CliError("Ordered Flows must run together on one device.")
        val root = when {
            inputs.all { it.startsWith(workingDirectory) } -> workingDirectory
            since != null || inputs.size != 1 -> throw CliError("Run from the common workspace directory.")
            else -> inputs.single().let { if (Files.isDirectory(it)) it else it.parent }
        }
        val original = (ordered + plan.flowsToRun).map { it.toAbsolutePath().normalize() }
        if (original.size !in 1..MAX_ENTRIES || original.distinct().size != original.size) {
            throw CliError("Expected 1..$MAX_ENTRIES distinct top-level Flows.")
        }
        if (original.any { it.toFile().isWebFlow() }) throw CliError("HarmonyOS batches require native app Flows.")
        val byName = original.associateBy { file ->
            if (!file.startsWith(root) || !file.toRealPath().startsWith(root.toRealPath())) {
                throw CliError("Each selected Flow must be inside the workspace.")
            }
            root.relativize(file).joinToString("/").also { name ->
                if (name.any { it.code < 32 || it == ':' || it == '\\' }) throw CliError("Unsupported Flow path.")
            }
        }
        if (original.map { it.toRealPath() }.distinct().size != original.size) throw CliError("Duplicate Flow paths.")
        var selection = "all"
        val reasons = linkedSetOf<String>()
        var selected = byName.keys.toList()
        val references = mutableSetOf<String>()
        val constraints = affinity?.let { ShardAffinity.read(it, byName.keys, count) }.orEmpty()
        val changes = since?.let {
            val suite = inputs.singleOrNull()?.takeIf { path -> Files.isDirectory(path) }
                ?: throw CliError("--changed-since needs one suite directory.")
            val git = HarmonyOsGitChanges.read(root, it)
            val result = HarmonyOsFlowImpact(root).plan(listOf(suite), git.files, include, exclude, config, git).suites.single()
            if (result.status !in setOf("exact", "full") || result.entries.map { e -> e.file }.toSet() != byName.keys) {
                throw CliError("Cannot reconcile the changed files with the execution plan. Check the suite and references.")
            }
            references.addAll(result.inputs)
            val hits = result.entries.filter { e -> e.affected }.mapTo(mutableSetOf()) { e -> e.file }
            reasons.addAll(result.reasons.map { r -> r.getValue("code").toString() })
            if (git.files.isEmpty()) {
                selection = "none"
                selected = emptyList()
            } else if (result.status == "full" || (hits.isNotEmpty() && (ordered.isNotEmpty() || result.config != null))) {
                selection = "full"
                if (ordered.isNotEmpty()) reasons.add("ORDERED_SUITE")
                if (result.config != null) reasons.add("CONFIGURED_SUITE")
            } else {
                selected = selected.filter { name -> name in hits }
                selection = if (selected.isEmpty()) "none" else "exact"
            }
            git
        }
        val (entries, watched) = sources.snapshot(root, selected, byName, references, inputs, config)
        if (entries.isNotEmpty() && !replicate && entries.size < count) {
            throw CliError("Cannot use $count devices to split ${entries.size} selected Flow(s). Reduce --shard-split.")
        }
        if (replicate && entries.size * count > MAX_ENTRIES) throw CliError("Too many replicated entries.")
        val timings = history?.let { ShardTimings.read(it) }.orEmpty()
        val allocations = if (entries.isEmpty()) emptyList() else distribute(entries, count, replicate, timings, constraints)
        val chunks = allocations.map { shard ->
            if (ordered.isNotEmpty()) plan
            else plan.copy(flowsToRun = shard.entries.map { byName.getValue(it.file) })
        }
        val report = ShardPlan(if (replicate) "all" else "split", selection, reasons.toList(),
            changes?.revisions, original.size, entries.size, allocations)
        return ShardSchedule(report, chunks, root, watched)
    }

    internal fun distribute(
        entries: List<ShardEntry>, count: Int, replicate: Boolean,
        timings: Map<Pair<String, String>, Long>,
        constraints: Map<String, Int> = emptyMap(),
    ): List<ShardAssignment> {
        require(entries.isNotEmpty() && count in 1..MAX_SHARDS && (replicate || count <= entries.size))
        if (replicate) return List(count) { ShardAssignment(it + 1, entries) }
        val known = entries.mapNotNull { it.timingKey()?.let(timings::get) }.sorted()
        val estimate = ShardTimings.median(known)
        val weighted = entries.map { entry ->
            val time = entry.timingKey()?.let(timings::get)
            entry.copy(estimatedMs = time ?: estimate, timed = time != null, pinned = entry.file in constraints)
        }
        val cost = LongArray(count)
        val assigned = IntArray(entries.size) { -1 }
        fun place(i: Int, target: Int) {
            assigned[i] = target
            cost[target] += (weighted[i].estimatedMs ?: 1).coerceAtLeast(1)
        }
        // Reserve device-specific work first. Balance the remainder by measured time, or count in its absence.
        for (i in entries.indices) {
            constraints[entries[i].file]?.let { place(i, it - 1) }
        }
        val free = entries.indices.filter { assigned[it] == -1 }
        val order = if (estimate == null) free else free.sortedByDescending { weighted[it].estimatedMs }
        for (i in order) place(i, cost.indices.minBy { cost[it] })
        if (cost.any { it == 0L }) {
            throw CliError("Device assignments leave an empty shard. Check --shard-affinity and the selected Flows.")
        }
        return List(count) { id -> ShardAssignment(id + 1, weighted.filterIndexed { i, _ -> assigned[i] == id }) }
    }

    internal fun digest(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { stream ->
            val buffer = ByteArray(64 * 1024)
            var bytes = 0L
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                bytes += count
                if (bytes > 512L * 1024 * 1024) throw CliError("A batch input exceeds 512 MiB.")
                digest.update(buffer, 0, count)
            }
        }
        return java.util.HexFormat.of().formatHex(digest.digest())
    }
}

/** Bind existing Flow paths to the caller's 1-based target order. No devices or commands in this file. */
internal object ShardAffinity {
    private val mapper = jacksonObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private const val LIMIT = 512 * 1024

    fun read(file: Path, names: Set<String>, count: Int): Map<String, Int> = try {
        require(Files.isRegularFile(file, NOFOLLOW_LINKS))
        val bytes = Files.newInputStream(file).use { it.readNBytes(LIMIT + 1) }
        require(bytes.size <= LIMIT)
        val data = mapper.readTree(bytes)
        require(data.isObject && data.size() in 1..names.size)
        data.fields().asSequence().associate { (path, slot) ->
            require(path in names && slot.isInt && slot.intValue() in 1..count)
            path to slot.intValue()
        }
    } catch (_: Exception) {
        throw CliError("Invalid --shard-affinity. Map exact Flow paths from harmonyos-plan to device positions 1..$count.")
    }
}

/** Never interpret paths in a prior run as filesystem inputs. Only match current (path, digest) pairs. */
internal object ShardTimings {
    private val mapper = jacksonObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private val hash = Regex("[0-9a-f]{64}")

    fun median(sorted: List<Long>): Long? {
        if (sorted.isEmpty()) return null
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle]
        else sorted[middle - 1] + (sorted[middle] - sorted[middle - 1]) / 2
    }

    fun read(file: Path): Map<Pair<String, String>, Long> = try {
        require(Files.isRegularFile(file, NOFOLLOW_LINKS))
        val bytes = Files.newInputStream(file).use { it.readNBytes(HarmonyOsShardPlanner.MAX_REPORT_BYTES + 1) }
        require(bytes.size <= HarmonyOsShardPlanner.MAX_REPORT_BYTES)
        val data = mapper.readTree(bytes)
        require(data["protocol"]?.textValue() == "maestro.harmonyos.shard-result" &&
            data["schemaVersion"]?.isInt == true && data["schemaVersion"].intValue() == 1 &&
            data["status"]?.textValue() == "passed")
        val shards = data["shards"]
        val plan = data["plan"]
        require(plan["protocol"]?.textValue() == "maestro.harmonyos.shard-plan" && plan["schemaVersion"]?.isInt == true &&
            plan["schemaVersion"].intValue() == 1 && plan["mode"].textValue() in setOf("all", "split"))
        require(shards.isArray && shards.size() in 1..HarmonyOsShardPlanner.MAX_SHARDS &&
            plan["shards"].isArray && plan["shards"].size() == shards.size())
        require(plan["total"].isInt && plan["total"].intValue() in 1..HarmonyOsShardPlanner.MAX_ENTRIES &&
            plan["selected"].isInt && plan["selected"].intValue() in 1..plan["total"].intValue() &&
            plan["selection"].textValue() in setOf("all", "exact", "full") &&
            (plan["selection"].textValue() == "exact" || plan["selected"] == plan["total"]))
        val samples = mutableMapOf<Pair<String, String>, MutableList<Long>>()
        val identities = mutableMapOf<String, String>()
        val unresolved = mutableSetOf<Pair<String, String>>()
        var visited = 0
        shards.forEachIndexed { index, shard ->
            val allocation = plan["shards"][index]
            require(shard["index"].isInt && allocation["index"].isInt &&
                shard["index"].intValue() == index + 1 && allocation["index"].intValue() == index + 1 &&
                shard["released"].isBoolean && !shard.hasNonNull("reason") &&
                shard["status"].textValue() == "passed" && shard["released"].booleanValue() &&
                shard["flows"].isArray && shard["flows"].size() > 0 && allocation["entries"].isArray &&
                shard["flows"].size() == allocation["entries"].size())
            val names = mutableSetOf<String>()
            shard["flows"].forEachIndexed { i, flow ->
                val expected = allocation["entries"][i]
                val first = expected["sha256"].textValue()
                val child = expected["dependenciesSha256"]?.takeUnless { it.isNull }
                require(hash.matches(first) && (child == null || child.isTextual && hash.matches(child.textValue())))
                require(expected["unresolved"]?.isBoolean == true)
                val key = expected["file"].textValue() to (first + child?.textValue().orEmpty())
                if (expected["unresolved"].booleanValue()) unresolved.add(key)
                val elapsed = flow["elapsedMs"]
                require(++visited <= HarmonyOsShardPlanner.MAX_ENTRIES && names.add(key.first) &&
                    flow["file"].textValue() == key.first &&
                    flow["status"].textValue() == "passed" && elapsed.isIntegralNumber && elapsed.canConvertToLong() &&
                    elapsed.longValue() in 0L..86_400_000L)
                require(identities.getOrPut(key.first) { key.second } == key.second)
                samples.getOrPut(key) { mutableListOf() }.add(elapsed.longValue())
            }
        }
        val repeat = if (plan["mode"].textValue() == "all") shards.size() else 1
        require(samples.size == plan["selected"].numberValue() && samples.values.all { it.size == repeat })
        samples.filterKeys { it !in unresolved }.mapValues { (_, times) -> checkNotNull(median(times.sorted())) }
    } catch (_: Exception) {
        throw CliError("Invalid --shard-history. Use the complete summary.json of a successful, released batch.")
    }
}
