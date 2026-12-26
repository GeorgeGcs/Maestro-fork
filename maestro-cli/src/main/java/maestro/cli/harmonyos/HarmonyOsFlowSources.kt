package maestro.cli.harmonyos

import maestro.orchestra.ApplyConfigurationCommand
import maestro.orchestra.MaestroCommand
import maestro.orchestra.MaestroConfig
import maestro.orchestra.RepeatCommand
import maestro.orchestra.RetryCommand
import maestro.orchestra.RunFlowCommand
import maestro.orchestra.RunScriptCommand
import maestro.orchestra.SourceInfo
import maestro.orchestra.workspace.WorkspaceExecutionPlanner
import maestro.orchestra.yaml.MaestroFlowParser
import maestro.orchestra.yaml.YamlCommandReader
import maestro.utils.FileAccessScope
import maestro.utils.isRegularFile
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.extension

internal class FlowInputProblem(
    val code: String,
    val file: Path,
    message: String,
    val info: SourceInfo? = null,
) : IllegalArgumentException(message)

internal fun String.hasExpression() = contains("\${")

/** isRegularFile alone also returns false when access was denied. Only an absent input
 * or an entry of the wrong type can be reported as a missing dependency. */
internal fun Path.readableFile(): Boolean {
    val attributes = try {
        Files.readAttributes(this, BasicFileAttributes::class.java)
    } catch (_: NoSuchFileException) {
        return false
    } catch (_: NotDirectoryException) {
        return false
    }
    if (!attributes.isRegularFile) return false
    if (!Files.isReadable(this)) throw AccessDeniedException(toString())
    return true
}

/** Preserve the lexical path for a relocatable snapshot, including links that a caller may
 * prohibit. Check the real target against the caller's scope before accessing any file. */
internal fun FileAccessScope.reference(anchor: Path, name: String): Path {
    resolve(anchor, name)
    return anchor.resolve(name).toAbsolutePath().normalize()
}

/**
 * Read source documents through Maestro's command mapper, expanding external Flows once
 * per call site. No command is executed. Dynamic and absent references retain their names
 * so inspection can distinguish mandatory, conditional and optional dependencies.
 */
internal class HarmonyOsFlowSources(private val scope: FileAccessScope) {
    private val stack = mutableSetOf<Path>()
    private var sourceBytes = 0L
    private var documents = 0
    private var commands = 0
    var ordered: Set<Path> = emptySet()
        private set
    var workspaceNames: Set<Path>? = null
        private set

    fun select(
        input: Set<Path>, include: List<String>, exclude: List<String>, config: Path?,
        checkFilteredInputs: (Path) -> Unit = {},
    ): List<Path> {
        // Bound the planner's scan before its file filtering reads any YAML.
        var entries = 0
        var bytes = 0L
        // YamlCommandsPathValidator searches by file name across all inputs for a suite,
        // never for a single file. Index the same names during the bounded scan.
        val names = if (input.isRegularFile) null else mutableSetOf<Path>()
        fun checkSize(file: Path) {
            val size = Files.size(file)
            bytes += size
            if (size > MAX_SOURCE_SIZE || bytes > MAX_TOTAL_SIZE) limit(file, "YAML scan exceeds the input size limit.")
        }
        config?.let {
            scope.resolve(it.parent ?: it, it.toString())
            if (!it.readableFile()) throw FlowInputProblem("INVALID_INPUT", it, "Expected a workspace config file.")
            checkSize(it)
        }
        input.forEach { path ->
            path.fileName?.let { names?.add(it) }
            when {
                path.readableFile() -> checkSize(path)
                Files.isDirectory(path) -> Files.walk(path, 33).use { paths ->
                    paths.skip(1).forEach { entry ->
                        // The planner may read a linked config or header before the command mapper.
                        if (scope !== FileAccessScope.everything && (Files.isSymbolicLink(entry) ||
                            entry.extension == "yaml" || entry.extension == "yml")) {
                            scope.resolve(path, entry.toString())
                        }
                        names?.add(entry.fileName)
                        if (++entries > 50_000 || path.relativize(entry).nameCount > 32 &&
                            Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                            limit(path, "Flow directory exceeds the scan limit. Select a smaller suite.")
                        }
                        if ((entry.extension == "yaml" || entry.extension == "yml") && entry.readableFile()) checkSize(entry)
                    }
                }
                else -> throw FlowInputProblem("INVALID_INPUT", path, "Expected a readable Flow file or directory.")
            }
        }
        workspaceNames = names
        val candidates = linkedSetOf<Path>()
        val plan = WorkspaceExecutionPlanner.plan(input, include, exclude, config) { path ->
            candidates.add(path)
            val header = YamlCommandReader.readConfig(path, scope)
            MaestroConfig(appId = header.appId, name = header.name, tags = header.tags)
        }
        ordered = plan.sequence.flows.toSet()
        val selected = (plan.sequence.flows + plan.flowsToRun).toSet()
        // The execution planner reads commands before filtering by tag. Even filtered files
        // must parse and supply eager dependencies, but their actions will never run.
        (candidates - selected).forEach(checkFilteredInputs)
        return selected.toList()
    }

    fun isWebFlow(items: List<MaestroCommand>, file: Path): Boolean {
        // MaestroConfig merges url and appId. Use the native header from the in-memory
        // command source rather than guessing from the appId or re-reading a changed file.
        val yaml = items.firstNotNullOfOrNull { it.sourceInfo?.source } ?: run {
            // Empty command arrays have no SourceInfo.
            scope.resolve(file.parent ?: file, file.toString())
            source(file)
        }
        return MaestroFlowParser.parseConfigOnly(file, yaml, scope).url != null
    }

    fun read(file: Path, depth: Int = 0, caller: SourceInfo? = null): List<MaestroCommand> {
        val path = file.toAbsolutePath().normalize()
        scope.resolve(path.parent ?: path, path.toString())
        if (depth > MAX_DEPTH) limit(path, "Flow nesting exceeds $MAX_DEPTH levels.")
        val identity = path.toRealPath()
        if (!stack.add(identity)) {
            throw FlowInputProblem("FLOW_CYCLE", path, "Recursive Flow reference to $path.", caller)
        }
        return try {
            val parsed = MaestroFlowParser.parseForInspection(path, source(path), MAX_COMMANDS - commands)
            expand(parsed, path, depth)
        } finally {
            stack.remove(identity)
        }
    }

    private fun source(file: Path): String {
        if (!file.readableFile()) throw FlowInputProblem("INVALID_INPUT", file, "Expected a regular source file.")
        if (++documents > 4096 || Files.size(file) > MAX_SOURCE_SIZE) limit(file, "Too many sources or source exceeds 4 MiB.")
        val bytes = Files.newInputStream(file).use { it.readNBytes(MAX_SOURCE_SIZE + 1) }
        sourceBytes += bytes.size
        if (bytes.size > MAX_SOURCE_SIZE || sourceBytes > MAX_TOTAL_SIZE) limit(file, "Expanded sources exceed the input size limit.")
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }

    private fun expand(items: List<MaestroCommand>, file: Path, depth: Int): List<MaestroCommand> {
        if (depth > MAX_DEPTH) limit(file, "Command nesting exceeds $MAX_DEPTH levels.")
        return items.map { item ->
            if (++commands > MAX_COMMANDS) limit(file, "Too many expanded commands.")
            fun resolve(value: String): Path? {
                if (value.hasExpression()) return null
                return try {
                    scope.reference(file.parent, value).takeIf { it.readableFile() }
                } catch (error: InvalidPathException) {
                    throw FlowInputProblem("INVALID_INPUT", file, "Invalid file path: ${error.reason}.", item.sourceInfo)
                }
            }
            fun children(name: String?, inline: List<MaestroCommand>): List<MaestroCommand> {
                if (name == null) return expand(inline, file, depth + 1)
                val child = resolve(name) ?: return inline
                // The non-resolving mapper retained the runFlow/retry environment in inline.
                return inline + read(child, depth + 1, item.sourceInfo)
            }
            when (val actual = item.asCommand()) {
                is ApplyConfigurationCommand -> {
                    val config = actual.config
                    val start = config.onFlowStart?.let { it.copy(commands = expand(it.commands, file, depth + 1)) }
                    val end = config.onFlowComplete?.let { it.copy(commands = expand(it.commands, file, depth + 1)) }
                    item.copy(applyConfigurationCommand = actual.copy(config = config.copy(onFlowStart = start, onFlowComplete = end)))
                }
                is RunFlowCommand -> {
                    val nested = children(actual.sourceDescription, actual.commands)
                    item.copy(runFlowCommand = actual.copy(commands = nested, config = YamlCommandReader.getConfig(nested)))
                }
                is RetryCommand -> {
                    val nested = children(actual.sourceDescription, actual.commands)
                    item.copy(retryCommand = actual.copy(commands = nested, config = YamlCommandReader.getConfig(nested)))
                }
                is RepeatCommand -> item.copy(repeatCommand = actual.copy(commands = expand(actual.commands, file, depth + 1)))
                is RunScriptCommand -> resolve(actual.sourceDescription)?.let { path ->
                    if (path == file) throw FlowInputProblem("INVALID_INPUT", file, "A Flow cannot reference itself as a script.", item.sourceInfo)
                    item.copy(runScriptCommand = actual.copy(script = source(path), scriptDir = path.parent.toString()))
                } ?: item
                else -> item
            }
        }
    }

    companion object {
        const val MAX_DEPTH = 64
        const val MAX_COMMANDS = 100_000
        private const val MAX_SOURCE_SIZE = 4 * 1024 * 1024
        private const val MAX_TOTAL_SIZE = 32 * 1024 * 1024
        fun limit(file: Path, message: String): Nothing = throw FlowInputProblem("LIMIT_EXCEEDED", file, message)
    }
}
