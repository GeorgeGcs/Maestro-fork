package maestro.cli.harmonyos

import maestro.orchestra.workspace.WorkspaceExecutionPlanner
import maestro.utils.FileAccessScope
import java.nio.file.Files
import java.nio.file.Path

/** A projection of the real planner, not an execution request. Never load code from a report. */
internal class HarmonyOsFlowImpact(root: Path) {
    data class StepEntry(
        val file: String, val ordered: Boolean, val recording: Boolean,
        val affected: Boolean, val direct: Boolean, val truncated: Boolean,
        val paths: Set<List<Map<String, Any?>>>,
    )

    data class Suite(
        val suite: String, val config: String?, val status: String,
        val reasons: Set<Map<String, Any>>, val entries: List<StepEntry>, val inputs: List<String>,
    )

    data class Report(
        val changed: List<String>, val includeTags: List<String>, val excludeTags: List<String>, val suites: List<Suite>,
        @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        val git: Map<String, String>? = null,
    ) {
        val protocol = "maestro.harmonyos.impact"
        val schemaVersion = 1
    }

    private val base = root.toAbsolutePath().normalize()
    private val scope = FileAccessScope.under(base)

    init {
        require(Files.isDirectory(base))
    }

    private fun input(path: Path): Path {
        val file = base.resolve(path).normalize()
        require(file.startsWith(base)) { "Use paths within the selected workspace." }
        scope.resolve(base, file.toString())
        return file
    }

    private fun relative(file: Path): String {
        require(file.startsWith(base))
        return base.relativize(file).joinToString("/").ifEmpty { "." }
    }

    fun plan(
        suites: List<Path>, changes: List<Path>, include: List<String> = emptyList(),
        exclude: List<String> = emptyList(), config: Path? = null,
        git: GitChanges? = null,
    ): Report {
        require(git == null || git.files == changes)
        require(suites.size in 1..32 && changes.size <= 200 && (config == null || suites.size == 1))
        val roots = suites.map(::input).distinct()
        val changed = changes.map(::input).toSet()
        val aliases = changed.filter { it.readableFile() }.mapTo(mutableSetOf()) { it.toRealPath() }
        val unavailable = changed.filterNot { it.readableFile() }
        val explicit = config?.let(::input)
        // Bound result storage across suites, independently of the per-source parser budget.
        var edgeBudget = 8192
        var entryBudget = 4096
        val groups = roots.map { directory ->
            val reader = HarmonyOsFlowSources(scope)
            val check = FlowCheckReport()
            val entries = mutableListOf<StepEntry>()
            val notes = linkedSetOf<Map<String, Any>>()
            var selectedConfig: Path? = explicit
            fun note(code: String, file: Path, line: Int? = null) {
                notes.add(buildMap {
                    put("code", code)
                    put("file", relative(if (file.startsWith(base)) file else directory))
                    if (line != null && line > 0) put("line", line)
                })
            }

            fun matches(file: Path) = file in changed || (aliases.isNotEmpty() && file.toRealPath() in aliases)
            unavailable.forEach { note("CHANGED_PATH_UNAVAILABLE", it) }
            val referenced = linkedSetOf<Path>()
            val inputs = linkedSetOf<Path>()
            val filtered = object : FlowObserver {
                override fun reference(chain: List<FlowReference>) { inputs.add(chain.last().to) }
                override fun recording() = Unit
            }
            check.guard(directory) {
                if (!Files.isDirectory(directory)) throw FlowInputProblem("INVALID_INPUT", directory, "Select a suite directory.")
                selectedConfig = explicit ?: WorkspaceExecutionPlanner.findConfigFile(directory)?.let(::input)
                selectedConfig?.let { if (it.readableFile() && matches(it)) note("CONFIG_CHANGED", it) }
                val selected = reader.select(setOf(directory), include, exclude, selectedConfig) { file ->
                    // The execution planner also loads scripts and children before filtering by tag.
                    if (!check.exhausted) check.guard(file) {
                        inputs.add(file)
                        FlowInspector(check, scope, true, reader.workspaceNames, filtered).visit(reader.read(file), file)
                    }
                }
                for (file in selected) {
                    if (check.exhausted) break
                    if (--entryBudget < 0) HarmonyOsFlowSources.limit(file, "Select fewer suites.")
                    inputs.add(file)
                    val observer = Entry(file, ::matches, referenced) { count ->
                        edgeBudget -= count
                        if (edgeBudget < 0) HarmonyOsFlowSources.limit(file, "Too many reference chains.")
                    }
                    check.guard(file) {
                        FlowInspector(check, scope, workspaceNames = reader.workspaceNames, observer = observer)
                            .visit(reader.read(file), file)
                    }
                    entries.add(observer.document(file in reader.ordered))
                }
            }
            for (issue in check.findings) {
                val code = issue.getValue("code").toString()
                // A generated screenshot is an output. It does not introduce a disk dependency.
                if (issue["severity"] == "error" || code == "DYNAMIC_REFERENCE" || code.startsWith("MISSING_")) {
                    note(code, Path.of(issue.getValue("file").toString()), issue["line"] as? Int)
                }
            }
            // Unknown non-Flow inputs can be consumed by JavaScript or the application itself.
            for (file in changed) {
                if (file !in referenced && file != selectedConfig && file.fileName.toString().substringAfterLast('.')
                        .lowercase() !in setOf("yaml", "yml")) note("UNTRACKED_INPUT", file)
            }
            inputs.addAll(referenced)
            selectedConfig?.let { inputs.add(it) }
            val status = when (check.exitCode) {
                2 -> "error"
                1 -> "blocked"
                else -> if (notes.isEmpty()) "exact" else "full"
            }
            Suite(relative(directory), selectedConfig?.let(::relative), status, notes, entries, inputs.map(::relative))
        }
        return Report(changed.map(::relative), include, exclude, groups, git?.revisions)
    }

    private inner class Entry(
        val file: Path, val matches: (Path) -> Boolean, val referenced: MutableSet<Path>,
        val countEdges: (Int) -> Unit,
    ) : FlowObserver {
        private val paths = linkedSetOf<List<Map<String, Any?>>>()
        private val direct = matches(file)
        private var truncated = false
        private var recording = false

        override fun recording() { recording = true }

        override fun reference(chain: List<FlowReference>) {
            val target = chain.last().to
            referenced.add(target)
            if (!matches(target)) return
            if (paths.size >= MAX_PATHS) {
                truncated = true
                return
            }
            countEdges(chain.size)
            paths += chain.map {
                mapOf("from" to relative(it.from), "line" to it.line, "to" to relative(it.to),
                    "kind" to it.kind, "conditional" to it.conditional)
            }
        }

        fun document(ordered: Boolean) = StepEntry(
            relative(file), ordered, recording, direct || paths.isNotEmpty(), direct, truncated, paths,
        )
    }

    private companion object {
        const val MAX_PATHS = 32
    }
}
