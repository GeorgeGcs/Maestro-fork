package maestro.cli.harmonyos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import maestro.cli.session.HarmonyOsSessionSupport.DeviceLockStatus
import maestro.cli.session.HarmonyOsTouchReservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import maestro.Bounds
import maestro.Filters
import maestro.Maestro
import maestro.TreeNode
import maestro.UiElement.Companion.toUiElementOrNull
import maestro.cli.session.HarmonyOsRecoverySupport
import maestro.cli.session.HarmonyOsSessionSupport
import maestro.drivers.HarmonyOSDriver
import maestro.filterOutOfBounds
import maestro.harmonyos.driver.HarmonyOSDriverConfig
import maestro.harmonyos.layout.HarmonyOSLayoutStability
import maestro.harmonyos.hdc.HdcClient
import maestro.orchestra.MaestroCommand
import maestro.orchestra.Orchestra
import maestro.orchestra.debug.CommandOutcome
import maestro.orchestra.debug.OrchestraListener
import maestro.orchestra.yaml.YamlCommandReader
import maestro.utils.FileAccessScope

// Emitted only between native commands, once the driver has returned all completion receipts.
internal class RecorderSnapshotBoundary(code: String, message: String) : RecorderError(code, message)

internal class HarmonyOsRecorderBackend(private val hdc: HdcClient = HdcClient()) : RecorderBackend {
    override fun devices(): List<String> = hdc.listDevices()

    override fun deviceStates(): List<Map<String, String>> {
        val online = devices()
        val offline = hdc.offlineDevices()
        return (online + offline).distinct().map { device ->
            val state = if (device in offline) "offline" else {
                val observation = HarmonyOsSessionSupport.observeDevice(device)
                when (observation.status) {
                    DeviceLockStatus.AVAILABLE -> "available"
                    DeviceLockStatus.BUSY -> "busy"
                    DeviceLockStatus.RECOVERY_REQUIRED -> if (observation.touchRecovery) "touchRecovery" else "recovery"
                    DeviceLockStatus.UNKNOWN -> "unknown"
                }
            }
            mapOf("id" to device, "status" to state)
        }
    }

    override fun withTouchReservation(deviceId: String, block: (HarmonyOsTouchReservation) -> Unit) {
        val selected = HarmonyOsSessionSupport.selectDevice(deviceId, hdc)
        HarmonyOsTouchReservation.withReservation(selected, hdc, block = block)
    }

    override fun withSession(config: RecorderConfig, block: (RecorderConnection) -> Unit) {
        val selected = HarmonyOsSessionSupport.selectDevice(config.deviceId, hdc)
        Files.createDirectories(config.artifactsDir)
        val driverConfig = HarmonyOsSessionSupport.withLayoutRpc(
            HarmonyOSDriverConfig(abilityName = config.abilityName, moduleName = config.moduleName, layoutAppId = config.appId),
        )
        HarmonyOsSessionSupport.withSession(
            selected, hdc, driverConfig,
            ownerId = config.sessionId ?: UUID.randomUUID().toString(),
        ) { session -> block(HarmonyOsRecorder(session.maestro, config, webEnvironment = System.getenv())) }
    }

    override fun noteUncertainCleanup(sessionId: String) {
        HarmonyOsRecoverySupport.noteUncertainCleanup(sessionId, "The bridge could not confirm cleanup after an interrupted or failed device operation.")
    }

    override fun recover(deviceId: String, sessionId: String): Map<String, Any?> {
        val outcome = HarmonyOsRecoverySupport.recover(deviceId, sessionId, hdc)
        val errors = if (outcome.complete) emptyList() else (outcome.report["issues"] as? List<*>)?.map { raw ->
            val issue = raw as Map<*, *>
            AgentError("environment", issue["code"] as String, issue["message"] as String).toMap()
        }.orEmpty().ifEmpty { listOf(AgentError("environment", "PRECONDITION_UNKNOWN", "Resource recovery remains unconfirmed.").toMap()) }
        return mapOf(
            "deviceId" to deviceId, "sessionId" to sessionId,
            "state" to if (outcome.complete) "complete" else "unknown",
            "cleanup" to mapOf("state" to if (outcome.complete) "complete" else "unknown", "errors" to errors),
            "handoffReady" to outcome.complete, "reportPath" to outcome.reportPath.toString(), "reportSha256" to outcome.sha256,
            "operations" to (outcome.report["operations"] as Number).toInt(),
            "pendingOperations" to (outcome.report["pendingOperations"] as Number).toInt(),
            "temporaryFiles" to (outcome.report["temporaryFiles"] as Number).toInt(),
        )
    }
}

internal class HarmonyOsRecorder(
    private val maestro: Maestro,
    private val config: RecorderConfig,
    private val snapshotTimeoutMs: Long = 20_000,
    private val snapshotPollMs: Long = 100,
    private val agentLookupTimeoutMs: Long = 5000,
    webEnvironment: Map<String, String> = emptyMap(),
    private val nanoTime: () -> Long = System::nanoTime,
) : AgentRecorderConnection {
    init {
        require(snapshotTimeoutMs > 0 && snapshotPollMs > 0) { "Snapshot timing must be positive" }
    }
    private val mapper = jacksonObjectMapper()
    private data class Snapshot(val id: String, val root: TreeNode, val comparison: TreeNode,
        val width: Int, val height: Int, val nodes: Map<String, TreeNode>, val excludedBounds: List<Bounds>, val editor: Boolean,
        val scopeNodes: Set<String>)
    private data class ScopedHierarchy(val comparison: TreeNode, val excludedIds: Set<String>, val excludedBounds: List<Bounds>)
    private var current: Snapshot? = null
    private var watched: HarmonyOsSelectorWatch? = null

    private val driver = maestro.driver as HarmonyOSDriver
    private val webPreview = HarmonyOsWebPreview(config.appId, webEnvironment)

    // An HDC call owns its timeout and completion journal. Check the snapshot deadline at
    // command boundaries instead of interrupting the thread that is committing its receipt.
    private inner class CaptureBudget(private val stopRequested: () -> Boolean) {
        private val started = nanoTime()
        private val durations = linkedMapOf<String, Long>()
        var stage = "start"
        var reads = 0
        var changes = 0

        fun remaining(): Duration {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Recorder snapshot interrupted during $stage")
            if (stopRequested()) throw RecorderSnapshotBoundary("CANCELLED", "Snapshot stopped during $stage.")
            val left = Duration.ofMillis(snapshotTimeoutMs).minusNanos(nanoTime() - started)
            if (left.isNegative || left.isZero) throw RecorderSnapshotBoundary("UNSTABLE_PAGE",
                "Snapshot exceeded the ${snapshotTimeoutMs} ms budget during $stage ($reads hierarchy reads, $changes changes). Refresh the page.")
            return left
        }

        fun <T> measure(name: String, read: (Duration) -> T): T {
            stage = name
            val left = remaining()
            val begin = nanoTime()
            try {
                val result = read(left)
                remaining()
                return result
            } finally {
                durations[name] = (durations[name] ?: 0L) + (nanoTime() - begin)
            }
        }

        fun describe() = "stage=$stage reads=$reads changes=$changes elapsedMs=${(nanoTime() - started) / 1_000_000} " +
            durations.entries.joinToString(" ") { (phase, nanos) -> "${phase}Ms=${nanos / 1_000_000}" }
    }

    override fun snapshot(stopRequested: () -> Boolean): Any = snapshot(stopRequested, preview = false)

    // The editor matches four text fields. Keep the published agent.snapshot v1/v2 shape unchanged.
    override fun previewSnapshot(): Any = snapshot({ false }, preview = true)

    private fun snapshot(stopRequested: () -> Boolean, preview: Boolean): Any {
        current = null
        val budget = CaptureBudget(stopRequested)
        try {
            return captureSnapshot(budget, preview)
        } catch (error: Exception) {
            System.err.println("MAESTRO_RECORDER_SNAPSHOT_FAILED ${budget.describe()} cause=${error.javaClass.simpleName}")
            throw error
        }
    }

    private fun captureSnapshot(budget: CaptureBudget, preview: Boolean): Any {
        val (width, height) = driver.recorderDisplaySize
        fun hierarchy(phase: String): TreeNode = budget.measure(phase) { timeout ->
            budget.reads++
            val root = driver.contentDescriptor(timeout)
            // Match ViewHierarchy.from's clipping, using one session coordinate space for all three samples.
            root.filterOutOfBounds(width, height) ?: root
        }
        var before = hierarchy("initialHierarchy")
        var scoped = scope(before)
        while (true) {
            budget.measure("settleWait") { left ->
                val sleep = minOf(Duration.ofMillis(snapshotPollMs), left)
                try {
                    TimeUnit.NANOSECONDS.sleep(sleep.toNanos())
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw error
                }
            }
            before = hierarchy("settleHierarchy")
            val next = scope(before)
            if (next.comparison == scoped.comparison) {
                scoped = next
                break
            }
            budget.changes++
            scoped = next
        }
        val screen = budget.measure("screenshot", driver::recorderScreen)
        val after = hierarchy("verifyHierarchy")
        if (scoped.comparison != scope(after).comparison) throw RecorderSnapshotBoundary("UNSTABLE_PAGE", "The page changed while capturing. Refresh before selecting a control.")
        if (screen.width != width || screen.height != height) {
            throw RecorderError("ORIENTATION_CHANGED", "The screen dimensions changed. Disconnect and reconnect before recording more actions.")
        }
        budget.stage = "encode"
        val nodes = linkedMapOf<String, TreeNode>()
        val scopeNodes = mutableSetOf<String>()
        val output = mutableListOf<Map<String, Any?>>()
        fun visit(node: TreeNode, id: String, parentId: String?, parentBundle: String?, inWeb: Boolean) {
            if (id in scoped.excludedIds) return
            val web = inWeb || node.attributes["class"] == "Web"
            val bundle = node.attributes["bundleName"]?.takeIf(String::isNotBlank) ?: parentBundle
            val element = node.toUiElementOrNull()
            var parent = parentId
            if (element != null && element.bounds.width > 0 && element.bounds.height > 0) {
                nodes[id] = node
                val bounds = element.bounds
                output += mutableMapOf<String, Any?>(
                    "nodeId" to id, "parentId" to parentId,
                    "text" to node.attributes["text"].orEmpty(), "hintText" to node.attributes["hintText"].orEmpty(),
                    "resourceId" to node.attributes["resource-id"].orEmpty(), "className" to node.attributes["class"].orEmpty(),
                    "bounds" to mapOf("left" to bounds.x, "top" to bounds.y, "right" to bounds.x + bounds.width, "bottom" to bounds.y + bounds.height),
                    "enabled" to node.enabled, "clickable" to node.clickable,
                ).apply {
                    if (preview) {
                        // Suggestions may only use the selected app. Do not expose other bundle names.
                        put("inApp", bundle == config.appId)
                        if (!web && bundle == config.appId && node.attributes["visible"] != "false") scopeNodes += id
                        node.attributes["accessibilityText"]?.let { put("accessibilityText", it) }
                        node.attributes["error"]?.let { put("error", it) }
                    }
                }
                parent = id
            }
            node.children.forEachIndexed { index, child -> visit(child, "$id.$index", parent, bundle, web) }
        }
        visit(before, "0", null, null, false)
        val id = UUID.randomUUID().toString()
        val screenshot = Base64.getEncoder().encodeToString(screen.png)
        budget.remaining()
        val captured = Snapshot(id, before, scoped.comparison, screen.width, screen.height, nodes, scoped.excludedBounds, preview, scopeNodes)
        current = captured
        return mutableMapOf<String, Any>(
            "snapshotId" to id, "width" to screen.width, "height" to screen.height,
            "screenshot" to mapOf("mimeType" to "image/png", "base64" to screenshot),
            "nodes" to output,
        ).apply {
            if (preview) {
                put("selectorPreviewVersion", 1)
                put("selectorWatchVersion", 1)
                put("scopedSelectorVersion", 1)
                watched?.let { put("selectorHealth", compare(captured, it)) }
                driver.lastLayout?.let { put("layout", it) }
                webPreview.describe(before)?.let { put("webContext", it) }
            }
        }
    }

    override fun inspectWeb(snapshotId: String): Any {
        val snapshot = requireSnapshot(snapshotId)
        if (!snapshot.editor || webPreview.describe(snapshot.root)?.get("status") != "READY") {
            throw RecorderError("INVALID_PARAMS", "An explicit, unambiguous WebView binding is required.")
        }
        val fresh = driver.contentDescriptor(Duration.ofSeconds(4))
        val clipped = fresh.filterOutOfBounds(snapshot.width, snapshot.height) ?: fresh
        if (scope(clipped).comparison != snapshot.comparison) {
            throw RecorderError("STALE_SNAPSHOT", "The WebView or its window changed. Refresh before inspecting.")
        }
        return mapOf("snapshotId" to snapshotId, "status" to webPreview.check(driver))
    }

    // Inspect the exact same snapshot as an action, including non-selectable nodes that
    // might also match. Never ask the device for a second layout to populate the panel.
    private fun compare(snapshot: Snapshot, watch: HarmonyOsSelectorWatch): Map<String, Any> =
        watch.compare(snapshot.id, snapshot.root, config.appId, snapshot.nodes,
            matches(watch.field, watch.pattern, snapshot.root, watch.parentPattern))

    override fun watchSelector(parameters: JsonNode): Any {
        val snapshot = requireSnapshot(parameters.requiredText("snapshotId"))
        if (!snapshot.editor) throw RecorderError("INVALID_PARAMS", "Only editor snapshots support comparison.")
        if (parameters.has("clear")) {
            parameters.onlyFields("snapshotId", "clear")
            if (!parameters["clear"].isBoolean || !parameters["clear"].asBoolean()) {
                throw RecorderError("INVALID_PARAMS", "Expected clear=true.")
            }
            watched = null
            return mapOf("snapshotId" to snapshot.id, "cleared" to true)
        }
        parameters.onlyFields("snapshotId", "nodeId", "selectorSource", "parentNodeId")
        val path = parameters.requiredText("nodeId")
        val node = snapshot.nodes[path] ?: throw RecorderError("INVALID_PARAMS", "Unknown node in this snapshot.")
        val source = parameters.requiredText("selectorSource")
        // Rebuild the exact literal in the CLI. Never accept a caller-supplied regex or YAML.
        val choice = selected(snapshot, path, node, source, parameters)
        val watch = HarmonyOsSelectorWatch.start(choice.field, source, choice.pattern, snapshot.root,
            config.appId, node, choice.parentPattern)
        val result = compare(snapshot, watch)
        watched = watch
        return result
    }

    override fun previewSelector(snapshotId: String, nodeId: String): Any {
        val snapshot = requireSnapshot(snapshotId)
        if (!snapshot.editor) throw RecorderError("INVALID_PARAMS", "Only editor snapshots support selector previews.")
        val target = snapshot.nodes[nodeId] ?: throw RecorderError("INVALID_PARAMS", "Unknown node in this snapshot.")
        val nodes = snapshot.root.aggregate()
        val ids = java.util.IdentityHashMap<TreeNode, String>()
        snapshot.nodes.forEach { (id, node) -> ids[node] = id }
        val choices = candidates(target).map { choice ->
            val matches = matching(choice.field, choice.pattern, nodes)
            mapOf(
                "source" to choice.source, "count" to matches.size,
                "unique" to (matches.singleOrNull() === target),
                "matches" to matches.asSequence().mapNotNull(ids::get).take(200).toList(),
                "yaml" to "${choice.field}: ${literal(choice.pattern)}",
            )
        }
        return mapOf(
            "snapshotId" to snapshotId, "nodeId" to nodeId, "candidates" to choices,
            "scoped" to scoped(snapshot, nodeId, target).map {
                mapOf("source" to it.source, "parentNodeId" to it.parentNodeId)
            },
            "accessibility" to driver.accessibilityLayout,
        )
    }

    override fun action(parameters: JsonNode): Any = runBlocking {
        // Build and validate all user parameters before a device query or a side effect.
        val action = prepare(parameters)
        val command = try {
            action()
        } catch (error: Exception) {
            current = null
            throw error
        }
        current = null
        val directory = config.artifactsDir.resolve("action-${UUID.randomUUID()}")
        Files.createDirectory(directory)
        val commands = YamlCommandReader.readSingleCommand(directory.resolve("action.yaml"), config.appId, command)
        val orchestra = Orchestra(
            maestro, artifactsDir = directory, scope = FileAccessScope.under(directory),
            lookupTimeoutMs = 5000, captureFullArtifacts = true,
        )
        val result = orchestra.runFlow(commands)
        if (!result.success) throw RecorderError("ACTION_FAILED", "The action failed; no YAML step was recorded. See $directory")
        mapOf("yaml" to command.lineSequence().mapIndexed { index, line -> if (index == 0) "- $line" else "  $line" }.joinToString("\n"),
            "artifactsDir" to directory.toString())
    }

    /** One registered attempt executes once. A caller retries by registering a new attempt. */
    override fun executeAgentAction(parameters: JsonNode, attempt: AgentAttempt): Unit = runBlocking {
        val steps = linkedMapOf<Int, String>()
        val active = IdentityHashMap<MaestroCommand, ArrayDeque<String>>()
        val failed = linkedSetOf<String>()
        var executionFailure: Throwable? = null
        var reportingFailure: Throwable? = null
        var bundle: Path? = null
        var startingStep: String? = null
        val executionJob = currentCoroutineContext().job
        val cancellationBinding = attempt.bindCancellation {
            executionJob.cancel(CancellationException("Agent cancellation requested."))
        }
        try {
            attempt.checkCancelled()
            val action = prepare(parameters)
            val command = action()
            attempt.checkCancelled()
            current = null
            val yaml = command.lineSequence().mapIndexed { index, line -> if (index == 0) "- $line" else "  $line" }.joinToString("\n")
            val flow = attempt.directory.resolve("flow.yaml")
            Files.writeString(flow, "appId: ${literal(config.appId)}\n---\n$yaml\n")
            attempt.setFlow(flow)
            val commands = YamlCommandReader.readSingleCommand(flow, config.appId, command)
            val artifacts = Files.createDirectory(attempt.directory.resolve("execution"))
            bundle = artifacts
            val listener = object : OrchestraListener {
                override fun onCommandStart(cmd: MaestroCommand, sequenceNumber: Int, depth: Int) {
                    val id = startingStep ?: return
                    startingStep = null
                    steps[sequenceNumber] = id
                    active.getOrPut(cmd) { ArrayDeque() }.addLast(id)
                }

                override fun onCommandFinished(cmd: MaestroCommand, outcome: CommandOutcome, startedAt: Long, finishedAt: Long) {
                    val id = active[cmd]?.removeLastOrNull() ?: return
                    try {
                        when (outcome) {
                            CommandOutcome.Completed -> attempt.finishStep(id, "passed")
                            CommandOutcome.Skipped, CommandOutcome.Warned -> attempt.finishStep(id, "skipped")
                            is CommandOutcome.Failed -> {
                                val cancelledAt = attempt.cancellationRequestedAtMillis
                                val observedFailure = if (cancelledAt != null && finishedAt >= cancelledAt)
                                    cancellationFailure(outcome.error)
                                else outcome.error
                                executionFailure = observedFailure
                                failed += id
                                val error = HarmonyOsAgentProtocol.error(observedFailure)
                                attempt.finishStep(id, if (error.kind == "cancelled") "cancelled" else "failed", error)
                            }
                        }
                    } catch (error: Throwable) {
                        reportingFailure = error
                        throw error
                    }
                }
            }
            val result = Orchestra(maestro, artifactsDir = artifacts, scope = FileAccessScope.under(attempt.directory),
                lookupTimeoutMs = agentLookupTimeoutMs, captureFullArtifacts = true, listeners = listOf(listener),
                onCommandStart = { _, cmd ->
                    reportingFailure?.let { throw it }
                    val name = cmd.asCommand()?.javaClass?.simpleName ?: "UnknownCommand"
                    val mutating = name !in setOf("ApplyConfigurationCommand", "DefineVariablesCommand", "AssertConditionCommand",
                        "AssertVisibleCommand", "AssertNotVisibleCommand", "TakeScreenshotCommand", "WaitForAnimationToEndCommand")
                    // This callback propagates errors. Listener exceptions are isolated by Orchestra,
                    // so cancellation and the durable dispatch record must happen here.
                    startingStep = attempt.startStep(if (cmd.sourceInfo == null) null else "flow.yaml", 0, name, mutating)
                },
                onCommandFailed = { _, _, error ->
                    if (executionFailure == null && !attempt.isCancellationRequested) executionFailure = error
                    Orchestra.ErrorResolution.FAIL
                },
            ).runFlow(commands)
            if (attempt.isCancellationRequested) {
                attempt.setCleanup("unknown")
                if (executionFailure == null) attempt.checkCancelled()
            }
            try { indexAgentEvidence(attempt, artifacts, steps, failed) }
            catch (captureError: Throwable) {
                (failed.map { it as String? }.ifEmpty { listOf(null) }).forEach { id ->
                    attempt.recordUnavailable(id, "commands", "capture_failed", "failure", HarmonyOsAgentProtocol.error(captureError))
                }
            }
            if (result.success && reportingFailure == null) attempt.finishSuccess()
            else attempt.finishFailure(result.terminalFailure ?: executionFailure ?: result.debugOutput.exception
                ?: reportingFailure
                ?: AgentProtocolException(AgentError("transport", "EXECUTOR_LOST", "Orchestra returned no successful outcome or failure cause.")))
        } catch (error: Throwable) {
            val primaryError = executionFailure ?: if (attempt.isCancellationRequested)
                cancellationFailure(error) else error
            val classified = HarmonyOsAgentProtocol.error(primaryError)
            active.values.flatMap { it.toList() }.forEach { id ->
                failed += id
                attempt.finishStep(id, if (classified.kind == "cancelled") "cancelled" else "failed", classified)
            }
            bundle?.let { artifacts ->
                try { indexAgentEvidence(attempt, artifacts, steps, failed) }
                catch (captureError: Throwable) {
                    failed.forEach { id -> attempt.recordUnavailable(id, "commands", "capture_failed", "failure", HarmonyOsAgentProtocol.error(captureError)) }
                }
            }
            if (attempt.isCancellationRequested && attempt.hasStarted) attempt.setCleanup("unknown")
            attempt.finishFailure(primaryError)
        } finally {
            cancellationBinding.close()
            current = null
        }
    }

    private fun cancellationFailure(observed: Throwable) = AgentProtocolException(AgentError(
        "cancelled", "CANCELLED", "Agent cancellation requested.",
        mapOf("observedError" to HarmonyOsAgentProtocol.error(observed).toMap()),
    )).apply { initCause(observed) }

    /** Reads the executor's emitted artifact references; never repeats a device operation. */
    private fun indexAgentEvidence(attempt: AgentAttempt, bundle: Path, steps: Map<Int, String>, failed: Set<String>) {
        val captured = mutableMapOf<String, MutableSet<String>>()
        val commands = bundle.resolve("commands.json")
        if (Files.isRegularFile(commands)) {
            mapper.readTree(commands.toFile()).forEach { item ->
                val metadata = item.path("metadata")
                val id = steps[metadata.path("sequenceNumber").asInt()] ?: return@forEach
                val finishedAt = metadata.path("timestamp").asLong() + metadata.path("duration").asLong()
                metadata.path("artifacts").forEach artifact@ { artifact ->
                    val kind = evidenceKind(artifact.path("type").asText()) ?: return@artifact
                    val path = bundle.resolve(artifact.path("path").asText()).normalize()
                    val capturedAt = if (Files.isRegularFile(path)) Files.getLastModifiedTime(path).toInstant() else Instant.now()
                    val phase = if (kind == "screenshot" && capturedAt.toEpochMilli() < finishedAt) "before"
                        else if (id in failed) "failure" else "after"
                    attempt.recordFile(id, kind, path, phase, capturedAt)
                    if (Files.isRegularFile(path)) captured.getOrPut(id) { mutableSetOf() } += kind
                }
            }
        }
        val manifest = bundle.resolve("manifest.json")
        if (Files.isRegularFile(manifest)) {
            attempt.recordManifest(manifest)
            mapper.readTree(manifest.toFile()).path("entries").filter { it.path("count").isMissingNode || it.path("count").isNull }
                .forEach { artifact ->
                    val kind = evidenceKind(artifact.path("kind").asText()) ?: return@forEach
                    if (kind !in setOf("log", "commands", "video")) return@forEach
                    val path = bundle.resolve(artifact.path("relativePath").asText()).normalize()
                    val time = if (Files.isRegularFile(path)) Files.getLastModifiedTime(path).toInstant() else Instant.now()
                    attempt.recordFile(null, kind, path, "after", time)
                    failed.forEach { id ->
                        attempt.recordFile(id, kind, path, "failure", time)
                        if (Files.isRegularFile(path)) captured.getOrPut(id) { mutableSetOf() } += kind
                    }
                }
        }
        failed.forEach { id -> listOf("screenshot", "hierarchy", "log", "commands").filter { it !in captured[id].orEmpty() }
            .forEach { attempt.recordUnavailable(id, it, "missing", "failure") } }
    }

    private fun evidenceKind(kind: String): String? = when (kind) {
        "SCREENSHOT", "TAKE_SCREENSHOT", "SCREENSHOT_DIFF" -> "screenshot"
        "SCREEN_HIERARCHY" -> "hierarchy"
        "COMMAND_METADATA" -> "commands"
        "MAESTRO_LOG", "DEVICE_LOG", "CRASH_REPORT", "ANR_REPORT" -> "log"
        "SCREEN_RECORDING", "START_SCREEN_RECORDING" -> "video"
        else -> null
    }

    private fun prepare(p: JsonNode): suspend () -> String {
        return when (val type = p.requiredText("type")) {
            "launchApp", "back" -> {
                p.onlyFields("type")
                fixed(type)
            }
            "inputText" -> {
                p.onlyFields("type", "text")
                val text = p.requiredText("text", allowEmpty = true)
                fixed("inputText: ${literal(text)}")
            }
            "swipe" -> {
                p.onlyFields("type", "direction", "duration")
                val direction = p.requiredText("direction")
                if (direction !in setOf("UP", "DOWN", "LEFT", "RIGHT")) throw RecorderError("INVALID_PARAMS", "Unknown swipe direction.")
                val duration = if (p.has("duration")) p.integer("duration", 1..10000) else 600
                fixed("swipe:\n  direction: $direction\n  duration: $duration")
            }
            "takeScreenshot" -> {
                p.onlyFields("type", "name")
                val name = p.requiredText("name")
                if (!name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,79}"))) {
                    throw RecorderError("INVALID_PARAMS", "Screenshot name must use 1-80 letters, digits, underscore or hyphen and start with a letter or digit.")
                }
                fixed("takeScreenshot: ${literal(name)}")
            }
            "tapOn", "assertVisible" -> prepareSelection(type, p)
            else -> throw RecorderError("INVALID_PARAMS", "Unsupported action: $type")
        }
    }

    private fun prepareSelection(type: String, p: JsonNode): suspend () -> String {
        if (type == "assertVisible" && p.has("text")) {
            p.onlyFields("type", "text")
            val text = p.requiredText("text")
            return fixed("assertVisible:\n  text: ${literal(Pattern.quote(text))}")
        }
        val snapshotId = p.requiredText("snapshotId")
        if (p.has("point")) {
            if (type != "tapOn") throw RecorderError("INVALID_PARAMS", "Coordinates are only supported for tapOn.")
            p.onlyFields("type", "snapshotId", "point")
            val point = p.get("point")
            point.onlyFields("x", "y")
            val x = point.integer("x", 0..Int.MAX_VALUE)
            val y = point.integer("y", 0..Int.MAX_VALUE)
            val snapshot = requireSnapshot(snapshotId)
            if (x >= snapshot.width || y >= snapshot.height) throw RecorderError("INVALID_PARAMS", "Point is outside the screenshot.")
            if (snapshot.excludedBounds.any { it.contains(x, y) }) {
                throw RecorderError("INVALID_PARAMS", "The system status bar is outside this app recording. Select a point inside the app.")
            }
            return {
                checkFresh(snapshot)
                "tapOn:\n  point: ${literal("$x,$y")}\n  retryTapIfNoChange: false"
            }
        }
        val nodeId = p.requiredText("nodeId")
        val snapshot = requireSnapshot(snapshotId)
        if (snapshot.editor) p.onlyFields("type", "snapshotId", "nodeId", "selectorSource", "parentNodeId")
        else p.onlyFields("type", "snapshotId", "nodeId")
        val node = snapshot.nodes[nodeId] ?: throw RecorderError("INVALID_PARAMS", "Unknown node in this snapshot.")
        if (type == "tapOn" && node.enabled == false) throw RecorderError("INVALID_PARAMS", "The selected node is disabled.")
        val selector = selected(snapshot, nodeId, node, p.optionalText("selectorSource"), p)
        return {
            val refreshed = checkFresh(snapshot)
            // Use the same Maestro filter as the generated YAML, including hint matching.
            val matches = matches(selector.field, selector.pattern, refreshed, selector.parentPattern)
            // checkFresh already compared the tree's structure and all selector and hit-test fields.
            // Bind the single match to the same node path, including when a Web document reissued its handles.
            val atPath = nodeId.split('.').drop(1).fold(refreshed) { parent, index -> parent.children[index.toInt()] }
            if (matches.singleOrNull() !== atPath) {
                throw RecorderError("STALE_SNAPSHOT", "The selected control changed. Refresh and select it again.")
            }
            "$type:\n  ${selector.field}: ${literal(selector.pattern)}" +
                (selector.parentPattern?.let { "\n  childOf:\n    id: ${literal(it)}" } ?: "") +
                if (type == "tapOn") "\n  retryTapIfNoChange: false" else ""
        }
    }

    private fun requireSnapshot(id: String): Snapshot = current?.takeIf { it.id == id }
        ?: throw RecorderError("STALE_SNAPSHOT", "Refresh the screenshot before selecting a control.")

    private suspend fun checkFresh(snapshot: Snapshot): TreeNode {
        requireSnapshot(snapshot.id)
        val root = maestro.viewHierarchy().root
        if (scope(root).comparison != snapshot.comparison) throw RecorderError("STALE_SNAPSHOT", "The page changed. Refresh before performing this action.")
        return root
    }

    /**
     * UITest merges the app with the system status bar. Its clock/network text can
     * change during capture. Exclude only a recognized, non-overlapping status
     * bar's descendants, retaining the window's identity, geometry and state.
     * Dialogs, keyboards, overlapping windows and unknown system content remain.
     */
    private fun scope(root: TreeNode): ScopedHierarchy {
        val appBounds = root.aggregate().filter { it.attributes["bundleName"] == config.appId }
            .mapNotNull { it.toUiElementOrNull()?.bounds }
            .filter { it.width > 0 && it.height > 0 }
        val excludedIds = linkedSetOf<String>()
        val excludedBounds = mutableListOf<Bounds>()
        fun overlaps(a: Bounds, b: Bounds): Boolean =
            a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height
        fun visit(node: TreeNode, id: String): TreeNode {
            val bounds = node.toUiElementOrNull()?.bounds
            if (appBounds.isNotEmpty() && bounds != null && bounds.width > 0 && bounds.height > 0 &&
                node.attributes["bundleName"] == "com.ohos.sceneboard" &&
                node.attributes["class"] == "WindowScene" && appBounds.none { overlaps(it, bounds) } &&
                node.aggregate().any { it.attributes["resource-id"] == "StatusBarBox" }
            ) {
                excludedIds += id
                excludedBounds += bounds
                return node.copy(children = emptyList())
            }
            return node.copy(children = node.children.mapIndexed { index, child ->
                visit(child, "$id.$index")
            })
        }
        val comparison = HarmonyOSLayoutStability.comparison(visit(root, "0"), config.appId)
        return ScopedHierarchy(comparison, excludedIds, excludedBounds)
    }

    private data class Candidate(
        val field: String, val source: String, val pattern: String,
        val parentNodeId: String? = null, val parentPattern: String? = null,
    )

    // Resolve only real ancestors in this editor snapshot. Do not synthesize indexes, accept
    // caller-supplied selector text, or fall back to a global match when the scope disappears.
    private fun scoped(snapshot: Snapshot, nodeId: String, target: TreeNode): List<Candidate> {
        if (!snapshot.editor || nodeId !in snapshot.scopeNodes) return emptyList()
        val all = snapshot.root.aggregate()
        val pending = candidates(target).filter { candidate ->
            val hits = matching(candidate.field, candidate.pattern, all)
            hits.size > 1 && hits.any { it === target }
        }.toMutableList()
        if (pending.isEmpty()) return emptyList()
        val result = mutableListOf<Candidate>()
        var path = nodeId
        repeat(12) {
            path = path.substringBeforeLast('.', "")
            if (path.isEmpty() || pending.isEmpty()) return result
            val parent = snapshot.nodes[path] ?: return@repeat
            if (path !in snapshot.scopeNodes) return result
            val id = parent.attributes["resource-id"] ?: return@repeat
            if (!containerId.matches(id) || transient.containsMatchIn(id)) return@repeat
            val pattern = Pattern.quote(id)
            if (matching("id", pattern, all).singleOrNull() !== parent) return@repeat
            val local = parent.aggregate()
            for (candidate in pending.toList()) {
                if (matching(candidate.field, candidate.pattern, local).singleOrNull() === target) {
                    result.add(candidate.copy(parentNodeId = path, parentPattern = pattern))
                    pending.remove(candidate)
                }
            }
        }
        return result
    }

    private val containerId = Regex("""[\p{L}_][\p{L}\p{N}_.:-]{0,127}""")
    private val transient = Regex("""(?i)(?:^|[.:_-])(?:[0-9a-f]{24,64}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}|1\d{12})(?:$|[.:_-])""")

    private fun matches(field: String, pattern: String, root: TreeNode, parent: String?): List<TreeNode> {
        if (parent == null) return matching(field, pattern, root.aggregate())
        val parents = matching("id", parent, root.aggregate())
        // A missing/ambiguous container is never a unique selection, even if one child still matches.
        return if (parents.size == 1) matching(field, pattern, parents.single().aggregate()) else parents
    }

    private fun selected(snapshot: Snapshot, nodeId: String, node: TreeNode, source: String?, p: JsonNode): Candidate {
        if (!p.has("parentNodeId")) return selector(node, snapshot.root.aggregate(), source)
        val container = p.requiredText("parentNodeId")
        return scoped(snapshot, nodeId, node).singleOrNull { it.source == source && it.parentNodeId == container }
            ?: throw RecorderError("AMBIGUOUS_SELECTOR", "The parent and control must uniquely match in the selected application.")
    }

    private fun candidates(node: TreeNode): List<Candidate> = buildList {
        fun offer(field: String, source: String) {
            val value = node.attributes[source] ?: return
            if (value.isBlank() || value.length > 1024 || value.any { it < ' ' || it == '\u007f' } ||
                value.contains("\${") || (field == "id" && generatedId.matches(value))) return
            val pattern = Pattern.quote(value)
            if (none { it.field == field && it.pattern == pattern }) add(Candidate(field, source, pattern))
        }
        offer("id", "resource-id")
        offer("text", "text")
        offer("text", "hintText")
        if (driver.accessibilityLayout) offer("text", "accessibilityText")
    }

    private fun selector(node: TreeNode, nodes: List<TreeNode>, source: String?): Candidate {
        for (candidate in candidates(node)) {
            if (source != null && source != candidate.source) continue
            val matches = matching(candidate.field, candidate.pattern, nodes)
            if (matches.singleOrNull() === node) return candidate
        }
        throw RecorderError("AMBIGUOUS_SELECTOR", "No unique ID or text identifies this control. Select another node or explicitly choose a coordinate tap.")
    }

    // RNOH's fallback is ComponentName(tag)@address. Numeric and qualified IDs remain valid.
    private val generatedId = Regex("""[A-Za-z_][A-Za-z0-9_.]*\([0-9]+\)@(?:0[xX])?[0-9A-Fa-f]{6,16}""")

    private fun matching(field: String, pattern: String, nodes: List<TreeNode>): List<TreeNode> {
        val matcher = Regex(pattern, Orchestra.REGEX_OPTIONS)
        return (if (field == "id") Filters.idMatches(matcher) else Filters.textMatches(matcher))(nodes)
    }

    private fun fixed(command: String): suspend () -> String = { command }

    /** Check the pinned Env.evaluateScripts escape rule without evaluating any user JavaScript. */
    private fun literal(value: String): String {
        val escaped = value.replace("\${", "\\\${")
        val unescaped = escaped.replace(Regex("""\\\$\{([^$]*)}""")) { it.value.substringAfter('\\') }
        if (unescaped != value) {
            throw RecorderError("INVALID_PARAMS", "This text contains an incomplete or nested expression that Maestro cannot preserve literally.")
        }
        return mapper.writeValueAsString(escaped)
    }
}

private fun JsonNode.integer(name: String, range: IntRange): Int {
    val value = get(name)
    if (value == null || !value.isIntegralNumber || !value.canConvertToInt() || value.intValue() !in range) {
        throw RecorderError("INVALID_PARAMS", "$name must be an integer between ${range.first} and ${range.last}.")
    }
    return value.intValue()
}
