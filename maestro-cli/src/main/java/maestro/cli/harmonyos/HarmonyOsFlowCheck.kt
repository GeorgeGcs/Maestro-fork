package maestro.cli.harmonyos

import maestro.orchestra.MaestroCommand
import maestro.orchestra.SourceInfo
import maestro.orchestra.error.InvalidFlowFile
import maestro.orchestra.error.ValidationError
import maestro.orchestra.yaml.FlowCommandLimitExceeded
import maestro.orchestra.yaml.FlowParseException
import maestro.orchestra.yaml.MaestroFlowParser
import maestro.utils.FileAccessScope
import maestro.utils.PathOutsideScope
import java.nio.charset.CharacterCodingException
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.regex.PatternSyntaxException

/** Shared by the local CLI and the Java source snapshot tools. Never constructs a session or JS engine. */
object HarmonyOsFlowCheck {
    @JvmStatic
    fun check(root: Path): Map<String, Any?> = checkInputs(setOf(root)).document()

    /** The commands are for source discovery only. Missing files keep their source description. */
    @JvmStatic
    fun readCommands(file: Path, scope: FileAccessScope): List<MaestroCommand> =
        HarmonyOsFlowSources(scope).read(file)

    @JvmStatic
    @JvmOverloads
    fun inspect(
        commands: List<MaestroCommand>,
        root: Path,
        scope: FileAccessScope = FileAccessScope.everything,
    ): Map<String, Any?> {
        val report = FlowCheckReport()
        report.guard(root) { FlowInspector(report, scope).visit(commands, root.toAbsolutePath().normalize()) }
        return report.document()
    }

    internal fun checkInputs(
        input: Set<Path>,
        include: List<String> = emptyList(),
        exclude: List<String> = emptyList(),
        config: Path? = null,
        track: ShardSources? = null,
    ): FlowCheckReport {
        val roots = input.map { it.toAbsolutePath().normalize() }.toSet()
        val report = FlowCheckReport()
        val scope = FileAccessScope.everything
        val reader = HarmonyOsFlowSources(scope)
        report.guard(roots.first()) {
            fun inspectFile(file: Path, inputsOnly: Boolean) {
                if (report.exhausted) return
                // Each top-level Flow has its own generated screenshot namespace.
                report.guard(file) {
                    val observer = if (inputsOnly) null else track?.observer(file)
                    FlowInspector(report, scope, inputsOnly, reader.workspaceNames, observer).visit(reader.read(file), file)
                }
            }
            val selected = reader.select(roots, include, exclude, config?.toAbsolutePath()?.normalize()) {
                inspectFile(it, inputsOnly = true)
            }
            selected.forEach { inspectFile(it, inputsOnly = false) }
        }
        return report
    }
}

internal class FlowCheckReport {
    private val syntaxFiles = mutableSetOf<Path>()
    val screenshots = ScreenshotChecks()
    private val diagnostics = mutableListOf<Map<String, Any>>()
    val findings: List<Map<String, Any>> get() = diagnostics
    private val assets = linkedSetOf<Map<String, String>>()
    var exhausted = false
        private set

    private val status: String get() = when {
        diagnostics.any { it["code"] == "CHECK_ERROR" } -> "error"
        diagnostics.any { it["severity"] == "error" } -> "blocked"
        diagnostics.isNotEmpty() -> "deferred"
        else -> "passed"
    }

    val deferred: Boolean get() = status == "deferred"
    val firstErrorCode: String get() = diagnostics.first { it["severity"] == "error" }.getValue("code").toString()

    val exitCode: Int get() = when (status) {
        "blocked" -> 1
        "error" -> 2
        else -> 0
    }

    fun document(): Map<String, Any?> = linkedMapOf(
        "protocol" to "maestro.harmonyos.flow-check", "schemaVersion" to 1,
        "status" to status, "diagnostics" to diagnostics.toList(), "assets" to assets.toList(),
    )

    fun text(): String = buildString {
        append("HarmonyOS Flow check: $status")
        diagnostics.forEach { diagnostic ->
            append("\n").append(diagnostic["file"])
            diagnostic["line"]?.let { append(":$it") }
            diagnostic["column"]?.let { append(":$it") }
            append(" ${diagnostic["severity"]} [${diagnostic["code"]}] ${diagnostic["message"]}")
        }
    }

    fun asset(kind: String, path: Path) {
        assets.add(mapOf("kind" to kind, "path" to path.toString()))
        if (assets.size > 4096) HarmonyOsFlowSources.limit(path, "Too many static assets.")
    }

    fun issue(
        code: String,
        message: String,
        file: Path,
        source: SourceInfo? = null,
        deferred: Boolean = false,
        line: Int? = source?.startLine,
        column: Int? = source?.startColumn,
    ) {
        if (exhausted) return
        if (diagnostics.size >= 256) {
            exhausted = true
            diagnostics += mapOf("severity" to "error", "code" to "LIMIT_EXCEEDED",
                "message" to "Too many diagnostics. Resolve earlier issues or select fewer Flows.",
                "file" to file.toAbsolutePath().normalize().toString())
            return
        }
        diagnostics += buildMap {
            put("severity", if (deferred) "warning" else "error")
            put("code", code)
            put("message", message.take(2048))
            put("file", (source?.path?.let(Path::of) ?: file).toAbsolutePath().normalize().toString())
            line?.takeIf { it > 0 }?.let { put("line", it) }
            column?.takeIf { it > 0 }?.let { put("column", it) }
        }
        if (code == "LIMIT_EXCEEDED" || code == "CHECK_ERROR") exhausted = true
    }

    fun guard(file: Path, action: () -> Unit) {
        try {
            action()
        } catch (error: StackOverflowError) {
            issue("LIMIT_EXCEEDED", "YAML or command nesting exceeds the parser limit.", file)
        } catch (error: Exception) {
            val parse = generateSequence<Throwable>(error) { it.cause }.take(32).filterIsInstance<FlowParseException>().firstOrNull()
            val message = error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName
            when {
                parse != null -> syntaxFailure(parse)
                error is FlowInputProblem -> issue(error.code, message, error.file, error.info)
                error is InvalidFlowFile -> issue("INVALID_INPUT", message, error.flowPath)
                error is FlowCommandLimitExceeded -> issue("LIMIT_EXCEEDED", message, error.path?.let(Path::of) ?: file)
                error is PathOutsideScope -> issue("PATH_OUTSIDE_SCOPE", message, file)
                error is NoSuchFileException || error is ValidationError || error is InvalidPathException ||
                    error is CharacterCodingException || error is PatternSyntaxException -> issue("INVALID_INPUT", message, file)
                else -> issue("CHECK_ERROR", "Unable to inspect the Flow (${error.javaClass.simpleName}).", file)
            }
        }
    }

    private fun syntaxFailure(parse: FlowParseException) {
        if (!syntaxFiles.add(parse.contentPath.toAbsolutePath().normalize())) return
        val details = MaestroFlowParser.inspectionProblems(parse)
        if (details.isEmpty()) {
            issue("FLOW_SYNTAX", "${parse.title}. ${parse.errorMessage.lineSequence().firstOrNull().orEmpty()}",
                parse.contentPath, line = parse.location.lineNr, column = parse.location.columnNr)
            return
        }
        for (problem in details) {
            if (exhausted) break
            val message = if (problem.message.isEmpty()) problem.title else "${problem.title}: ${problem.message}"
            issue("FLOW_SYNTAX", message, problem.file, line = problem.line, column = problem.column)
        }
    }
}
