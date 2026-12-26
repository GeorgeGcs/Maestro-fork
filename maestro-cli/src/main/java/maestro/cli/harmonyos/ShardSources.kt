package maestro.cli.harmonyos

import maestro.cli.CliError
import maestro.orchestra.workspace.WorkspaceExecutionPlanner
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Populated by the existing offline check, once per executable entry. A skipped optional or
 * dynamic input may be fine at runtime, but cannot establish comparable timing samples. */
internal class ShardSources {
    private val references = mutableMapOf<Path, MutableSet<Path>>()
    private val unresolved = mutableSetOf<Path>()

    fun observer(entry: Path): FlowObserver = object : FlowObserver {
        private val used = references.getOrPut(entry) { linkedSetOf() }
        override fun reference(chain: List<FlowReference>) { used.add(chain.last().to) }
        override fun recording() = Unit
        override fun unresolvedInput() { unresolved.add(entry) }
    }

    fun snapshot(
        root: Path, selected: List<String>, entries: Map<String, Path>, observed: Set<String>,
        inputs: Set<Path>, config: Path?,
    ): Pair<List<ShardEntry>, Map<String, String>> {
        val watched = linkedMapOf<String, String>()
        val realRoot = root.toRealPath()
        val workspace = config ?: inputs.filter { Files.isDirectory(it) }
            .firstNotNullOfOrNull(WorkspaceExecutionPlanner::findConfigFile)
        var totalBytes = 0L
        fun remember(path: Path): String {
            val file = path.toAbsolutePath().normalize()
            if (!file.startsWith(root) || !file.toRealPath().startsWith(realRoot) || !Files.isRegularFile(file)) {
                throw CliError("Run from a common workspace containing all Flow inputs and configuration.")
            }
            val relative = root.relativize(file).joinToString("/")
            watched.getOrPut(relative) {
                totalBytes += Files.size(file)
                if (totalBytes > 512L * 1024 * 1024) throw CliError("Static batch inputs exceed 512 MiB.")
                HarmonyOsShardPlanner.digest(file)
            }
            return relative
        }
        observed.forEach { remember(root.resolve(it)) }
        val result = selected.map { name ->
            val file = entries.getValue(name)
            val entryDigest = watched.getValue(remember(file))
            val dependencies = references[file].orEmpty().mapTo(sortedSetOf(), ::remember)
            workspace?.let { dependencies.add(remember(it)) }
            val aggregate = if (dependencies.isEmpty()) null else {
                val digest = MessageDigest.getInstance("SHA-256")
                for (relative in dependencies) {
                    digest.update(relative.toByteArray(Charsets.UTF_8))
                    digest.update(0.toByte())
                    digest.update(watched.getValue(relative).toByteArray(Charsets.US_ASCII))
                }
                HexFormat.of().formatHex(digest.digest())
            }
            ShardEntry(name, entryDigest, dependenciesSha256 = aggregate, unresolved = file in unresolved)
        }
        return result to watched
    }
}
