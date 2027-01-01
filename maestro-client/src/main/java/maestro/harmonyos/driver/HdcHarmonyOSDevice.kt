package maestro.harmonyos.driver

import maestro.Point
import maestro.TreeNode
import maestro.ScreenRecording
import okio.Sink
import maestro.harmonyos.hdc.HdcClient
import maestro.harmonyos.hdc.HdcCommandCategory
import maestro.harmonyos.hdc.InlineDeviceFile
import maestro.harmonyos.hdc.HdcCommandException
import maestro.harmonyos.hdc.HdcException
import maestro.harmonyos.hdc.HdcTimeoutException
import maestro.harmonyos.layout.HierarchyReader
import maestro.harmonyos.layout.IdLookup
import maestro.harmonyos.layout.hasAccessibilityField
import maestro.harmonyos.layout.ArkWebLoopback
import maestro.harmonyos.layout.LoopbackLayoutChannel
import maestro.harmonyos.layout.UitestLayoutException
import org.slf4j.LoggerFactory
import maestro.utils.TempFileHandler
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID

class HarmonyOSLayoutRpcUnavailable(val reason: String) :
    HdcException("Required UITest layout RPC unavailable: $reason")

class HarmonyOSCommandException(
    message: String,
    val stdout: String,
    val stderr: String,
    val remoteExitCode: Int? = null,
    cause: Throwable? = null,
) : HdcException("$message\n${stdout.trim()}\n${stderr.trim()}".trim(), cause)

// A fallback dump needs its share of the deadline only if it can actually run.
// Strict mode allows one bounded read, never a second UI action or a fresh deadline.
internal fun layoutReadBudget(remaining: Duration, required: Boolean, concurrentShard: Boolean = false): Duration {
    if (!required) return minOf(remaining.dividedBy(2), Duration.ofSeconds(2))
    // Concurrent strict shards have no file fallback. Let the original request
    // finish under load, but never renew its deadline or resend an input.
    return minOf(remaining, Duration.ofSeconds(if (concurrentShard) 8 else 4))
}

/**
 * UITest command reference:
 * https://github.com/openharmony/testfwk_arkxtest/blob/f59296c77aac5037a9335c317af58de3a0c22ecb/uitest/server/server_main.cpp
 */
class HdcHarmonyOSDevice(
    private val deviceId: String,
    private val hdc: HdcClient = HdcClient(),
    private val layoutPort: Int? = null,
    private val arkWebPort: Int? = null,
    private val arkWebBundle: String? = null,
    private val arkWebTarget: HarmonyOSArkWebTarget? = null,
    private val automaticLayoutRpc: Boolean = false,
    private val requireLayoutRpc: Boolean = false,
    private val accessibilityLayout: Boolean = false,
    private val concurrentShard: Boolean = false,
) : HarmonyOSDevice {
    private var rpcMissingAccessibility = false
    private var idQueryUnsupported = false
    private val readCosts = HarmonyOSReadCosts()
    private var layoutChannel: LoopbackLayoutChannel? = null
    private var layoutReason = "not_connected"

    /** Last successful read on this connection, not a prediction based on a listening socket. */
    internal var lastLayout: Map<String, String>? = null
        private set

    private fun layoutRead(backend: String, reason: String, started: Long) {
        val elapsed = (System.nanoTime() - started) / 1_000_000
        if (backend == "rpc") readCosts.layout(elapsed)
        lastLayout = mapOf("backend" to backend, "reason" to reason)
        logger.info("MAESTRO_LAYOUT backend={} reason={} elapsedMs={}", backend, reason, elapsed)
    }

    internal fun hasUnconfirmedWork(): Boolean = hdc.hasUnconfirmedWork()

    internal fun logLayoutBackend() {
        val backend = when {
            layoutChannel != null -> "rpc"
            requireLayoutRpc -> "unavailable"
            else -> "hdc"
        }
        logger.info("HarmonyOS layout backend={} reason={}", backend, layoutReason)
    }
    private var displayRpcUnsupported = false
    private var reportedArkWebSource: String? = null
    private val arkWeb = arkWebPort?.let { ArkWebLoopback(it, arkWebTarget) }
    private var arkWebWindow: String? = null
    private var verifiedArkWebLayout: VerifiedArkWebLayout? = null
    private var splitFocusQueries = false

    override fun disconnect() {
        lastLayout = null
        splitFocusQueries = false
        rpcMissingAccessibility = false
        idQueryUnsupported = false
        readCosts.reset()
        layoutChannel?.close()
        layoutChannel = null
        displayRpcUnsupported = false
        reportedArkWebSource = null
        verifiedArkWebLayout = null
        arkWeb?.close()
        arkWebWindow = null
    }
    override fun connect() {
        hdc.selectDevice(deviceId)
        val timeout = Duration.ofSeconds(2)
        val forward = when {
            layoutPort != null -> if (hasLayoutForward(layoutPort, timeout)) {
                HdcClient.LayoutForward(layoutPort, "explicit_forward")
            } else HdcClient.LayoutForward(null, "explicit_forward_unavailable")
            automaticLayoutRpc -> try {
                hdc.openAutomaticUitestLayoutForward(deviceId, timeout)
            } catch (error: HdcException) {
                checkInterrupted()
                HdcClient.LayoutForward(null, "automatic_forward_failed_${error.javaClass.simpleName}")
            }
            else -> HdcClient.LayoutForward(null, "automatic_rpc_disabled")
        }
        layoutReason = forward.reason
        layoutChannel = forward.port?.let(::LoopbackLayoutChannel)
        logLayoutBackend()
        if (requireLayoutRpc && layoutChannel == null) {
            throw HarmonyOSLayoutRpcUnavailable(layoutReason)
        }
    }

    override fun isAvailable(): Boolean = deviceId in hdc.listDevices()

    override fun hasAppFocus(appId: String, timeout: Duration): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        // Read both tables in order in one HDC round trip. No user input is interpolated.
        // Each sample has its own delimiter and exit status. Never reuse a PID across polls.
        if (!splitFocusQueries) {
            val separator = "MAESTRO_FOCUS_" + UUID.randomUUID().toString().replace("-", "")
            val query = "hidumper -s WindowManagerService -a -a && printf '\\n$separator\\n' && ps -A -o PID,NAME"
            val output = try {
                executeWithReceipt(listOf("sh", "-c", query), timeout, true, HdcCommandCategory.SERVICE_QUERY)
            } catch (error: HarmonyOSCommandException) {
                // Only a confirmed rejection of the compound query permits the compatibility path.
                if (error.remoteExitCode == null || error.remoteExitCode == 0 || hasUnconfirmedWork()) throw error
                null
            }
            if (output != null) {
                val parts = output.split("\n$separator\n", limit = 3)
                if (parts.size == 2) return focusMatches(appId, parts[0], parts[1])
                if (parts.size > 2) throw HarmonyOSWindowFormatException("Ambiguous focus inventory.")
            }
            splitFocusQueries = true
            StepTransport.active()?.record("focus=separate_queries")
        }
        val windows = diagnostic(listOf("hidumper", "-s", "WindowManagerService", "-a", "-a"), remainingBudget(deadline, timeout))
        val processes = diagnostic(listOf("ps", "-A", "-o", "PID,NAME"), remainingBudget(deadline, timeout))
        return focusMatches(appId, windows, processes)
    }

    private fun focusMatches(appId: String, windows: String, processes: String): Boolean {
        val pid = HarmonyOSWindowState(windows).focusedPid() ?: return false
        val whitespace = Regex("\\s+")
        val lines = processes.trim().lineSequence()
        if (lines.first().trim().split(whitespace) != listOf("PID", "NAME")) {
            throw HarmonyOSWindowFormatException("Cannot verify foreground process table.")
        }
        val owners = lines.drop(1).map { it.trim().split(whitespace, limit = 2) }.filter { it[0] == pid }.toList()
        if (owners.size > 1 || owners.any { it.size != 2 }) {
            throw HarmonyOSWindowFormatException("Ambiguous foreground process owner.")
        }
        val owner = owners.singleOrNull()?.get(1) ?: return false
        return owner == appId || owner.startsWith("$appId:")
    }

    override fun keyboardVisible(timeout: Duration): Boolean =
        HarmonyOSWindowState(diagnostic(listOf("hidumper", "-s", "WindowManagerService", "-a", "-a"), timeout)).keyboardVisible()

    override fun flowFaults(appId: String, startMs: Long, endMs: Long, timeout: Duration): HarmonyOSFlowFaults {
        val deadline = System.nanoTime() + timeout.toNanos()
        val before = System.currentTimeMillis()
        val clockStarted = System.nanoTime()
        val deviceTime = try {
            diagnostic(listOf("date", "+%s%3N"), minOf(Duration.ofSeconds(1), timeout.dividedBy(3)))
                .trim().takeIf { it.matches(Regex("[0-9]{13}")) }?.toLongOrNull()
        } catch (_: HdcException) {
            checkInterrupted()
            null
        }
        val after = System.currentTimeMillis()
        val elapsed = Duration.ofNanos(System.nanoTime() - clockStarted).toMillis()
        val clock = if (deviceTime != null && after >= before && elapsed <= 1000 &&
            kotlin.math.abs(after - before - elapsed) <= 10
        ) HarmonyOSFaultClock(before - deviceTime - 2, after - deviceTime + 2) else null
        // Broaden the device-side query for the offset interval. The parser admits only events provably in the Flow window.
        val deviceStart = startMs - (clock?.maximumOffsetMs ?: 0)
        val deviceEnd = endMs - (clock?.minimumOffsetMs ?: 0)
        // Shell event visibility may be applied after the store reads a page. A smaller page or
        // a single publisher domain can hide a target crash that the original query would return.
        val queryStarted = System.nanoTime()
        val limit = 256
        val output = try {
            diagnostic(
                listOf("hisysevent", "-l", "-s", deviceStart.toString(), "-e", deviceEnd.toString(), "-g", "FAULT", "-m", limit.toString()),
                remainingBudget(deadline, timeout),
            )
        } finally {
            logger.info("HarmonyOS fault history clockMs={} queryMs={}",
                elapsed, Duration.ofNanos(System.nanoTime() - queryStarted).toMillis())
        }
        return parseFlowFaults(readFaultHistory(output, limit), appId, startMs, endMs, clock)
    }

    override fun displaySize(timeout: Duration): Pair<Int, Int>? {
        val channel = layoutChannel
        if (channel != null && !displayRpcUnsupported && timeout >= Duration.ofMillis(2)) {
            val deadline = System.nanoTime() + timeout.toNanos()
            try {
                return channel.displaySize(minOf(timeout.dividedBy(2), Duration.ofSeconds(2)))
            } catch (error: HdcException) {
                checkInterrupted()
                displayRpcUnsupported = true
                logger.info("UITest RPC display size unavailable ({}); using the display service", error.javaClass.simpleName)
            }
            return displaySizeFromService(remainingBudget(deadline, timeout))
        }
        return displaySizeFromService(timeout)
    }

    override fun setDisplayRotation(rotation: Int, timeout: Duration) {
        require(rotation in 0..3)
        val channel = layoutChannel
            ?: throw UnsupportedOperationException("setOrientation requires an active UITest RPC endpoint.")
        val deadline = System.nanoTime() + timeout.toNanos()
        fun budget() = minOf(Duration.ofSeconds(3), remainingBudget(deadline, timeout))
        var observed = channel.displayRotation(budget())
        if (observed == rotation) return
        hdc.externalMutation(listOf("uitest-rpc", "setDisplayRotation", rotation.toString())) {
            channel.setDisplayRotation(rotation, budget())
        }
        fun confirmationTimeout(detail: String) = HdcTimeoutException(timeout,
            "UITest could not confirm ${rotation * 90} degrees (last observed: ${observed * 90} degrees). $detail " +
                "Keep a rotatable application in the foreground.")
        fun readbackBudget(): Duration {
            checkInterrupted()
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) {
                throw confirmationTimeout("Rotation did not settle within ${timeout.toMillis()} ms.")
            }
            return Duration.ofNanos(remaining)
        }
        while (true) {
            val remaining = readbackBudget()
            observed = try {
                channel.displayRotation(minOf(Duration.ofSeconds(3), remaining))
            } catch (error: HdcTimeoutException) {
                throw confirmationTimeout(error.message.orEmpty()).also { it.addSuppressed(error) }
            }
            if (observed == rotation) return
            Thread.sleep(minOf(150, readbackBudget().toMillis() + 1))
        }
    }

    override fun addMedia(files: List<Path>, timeout: Duration) {
        if (files.isEmpty()) return
        val candidates = HarmonyOSCommandInputs.mediaCandidates(files)
        val deadline = System.nanoTime() + timeout.toNanos()
        fun budget() = remainingBudget(deadline, timeout)
        val root = execute(listOf("sh", "-c", "ls -d /mnt/data/[0-9]*/media_fuse/Photo"), budget())
            .lineSequence().map(String::trim).filter { it.matches(Regex("/mnt/data/[0-9]+/media_fuse/Photo")) }.singleOrNull()
            ?: throw HdcException("addMedia requires exactly one accessible Gallery directory.")
        fun lookup(name: String): String? {
            val output = try {
                execute(listOf("mediatool", "query", name, "-u"), budget())
            } catch (error: HarmonyOSCommandException) {
                if (error.remoteExitCode == 255 && error.stdout.trim() == "find 0 result" && error.stderr.isEmpty()) return null
                throw error
            }
            val rows = output.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
            if (rows == listOf("find 0 result")) return null
            val resource = Regex("file://media/Photo/[0-9]+/[A-Za-z0-9_.-]+/" + Regex.escape(name))
            val uri = rows.getOrNull(2)?.removeSurrounding("\"")
            if (rows.size != 3 || rows.take(2) != listOf("find 1 result", "uri") || uri == null || !uri.matches(resource)) {
                throw HdcException("Gallery did not confirm a unique URI for '$name'.")
            }
            return uri
        }
        candidates.forEach { (file, _) ->
            val name = file.fileName.toString()
            require(lookup(name) == null) { "Gallery already contains '$name'; addMedia does not overwrite it." }
        }
        var confirmed = 0
        try {
            candidates.forEach { (source, size) ->
                val name = source.fileName.toString()
                hdc.sendGalleryFile(deviceId, source, "$root/$name", size, budget())
                while (lookup(name) == null) Thread.sleep(minOf(200, budget().toMillis().coerceAtLeast(1)))
                confirmed++
            }
        } catch (error: Exception) {
            // Imported Gallery assets are deliberate outputs. Report the confirmed prefix and keep it inspectable.
            error.addSuppressed(HdcException("Gallery confirmed $confirmed of ${candidates.size} requested imports."))
            throw error
        }
    }

    private fun displaySizeFromService(timeout: Duration): Pair<Int, Int>? {
        val dump = try {
            execute(listOf("hidumper", "-s", "DisplayManagerService", "-a", "-a"), timeout)
        } catch (error: HdcTimeoutException) {
            throw error
        } catch (error: HdcException) {
            checkInterrupted()
            if (hasUnconfirmedWork()) throw error
            return null
        }
        return primaryDisplaySize(dump)
    }

    override fun startScreenRecording(out: Sink, config: HarmonyOSDriverConfig): ScreenRecording =
        HarmonyOSSystemScreenRecorder(deviceId, this, { remote, local, timeout ->
            hdc.receiveFile(deviceId, remote, local, timeout)
        }, config, hdc.recordingResources()).start(out)

    override fun confirmsVisibleId(id: String, width: Int, height: Int, timeout: Duration, mode: HarmonyOSIdQuery): Boolean {
        val channel = layoutChannel ?: return false
        if (mode == HarmonyOSIdQuery.OFF || idQueryUnsupported || rpcMissingAccessibility ||
            accessibilityLayout || arkWeb != null || !simpleHarmonyId.matches(id)) return false
        if (mode == HarmonyOSIdQuery.AUTO && !readCosts.preferId()) {
            StepTransport.active()?.record("idQuery=skipped reason=full_layout_cheaper")
            return false
        }
        val started = System.nanoTime()
        val proof = try {
            checkInterrupted()
            channel.visibleId(id, width, height, timeout)
        } catch (_: HdcException) {
            // Optional read-only API. Reopen the normal channel for layout, even under required RPC.
            checkInterrupted()
            idQueryUnsupported = true
            null
        }
        checkInterrupted()
        val elapsed = (System.nanoTime() - started) / 1_000_000
        readCosts.lookup(elapsed, proof == IdLookup.HIT)
        val outcome = proof?.name?.lowercase() ?: "unavailable"
        StepTransport.active()?.record("idQuery=$outcome elapsedMs=$elapsed")
        return proof == IdLookup.HIT
    }

    override fun hierarchy(timeout: Duration): TreeNode {
        verifiedArkWebLayout = null
        val deadline = System.nanoTime() + timeout.toNanos()
        val nativeTree = nativeHierarchy(deadline, timeout)
        val nativeReadAt = System.nanoTime()
        val target = findArkWebTarget(nativeTree) ?: return arkWebFallback(nativeTree)
        val dom = try {
            readArkWeb(target, deadline, timeout) { bounds, budget, verify -> snapshot(bounds, budget, verify) }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        } catch (error: Exception) {
            checkInterrupted()
            logger.debug("ArkWeb lookup fell back after {}", error.javaClass.simpleName)
            null
        } ?: return arkWebFallback(nativeTree)

        reportArkWebSource("DOM")
        verifiedArkWebLayout = VerifiedArkWebLayout(target, dom, nativeReadAt)
        fun merge(node: TreeNode): TreeNode = if (node === target.node) {
            node.copy(children = listOf(dom))
        } else {
            node.copy(children = node.children.map(::merge))
        }
        return merge(nativeTree)
    }

    override fun queryCss(selector: String, timeout: Duration, hierarchyNodes: List<TreeNode>): List<TreeNode> {
        if (arkWeb == null || arkWebBundle == null) {
            throw UnsupportedOperationException("CSS selectors require a configured ArkWeb debugging target.")
        }
        check(reportedArkWebSource == "DOM") { "CSS selectors require an available ArkWeb DOM hierarchy." }
        val deadline = System.nanoTime() + timeout.toNanos()
        val reused = verifiedArkWebLayout?.takeIf { it.matches(hierarchyNodes) }
        val target = reused?.target ?: findArkWebTarget(nativeHierarchy(deadline, timeout))
            ?: error("CSS query could not identify the active ArkWeb target.")
        logger.info("HarmonyOS ArkWeb CSS native layout={}", if (reused == null) "fresh" else "reused")
        check(arkWebWindow == target.node.attributes["hostWindowId"]) { "ArkWeb window changed during CSS lookup." }
        return readArkWeb(target, deadline, timeout) { bounds, budget, verify ->
            queryCss(selector, bounds, budget, verify)
        } ?: error("CSS query could not read the verified ArkWeb page.")
    }

    override fun awaitCssTapHit(selector: String, nodeId: String, point: Point, timeout: Duration) {
        val label = "ArkWeb CSS tap on '$selector'"
        val window = arkWebWindow?.takeIf { it.isNotBlank() } ?: error("$label: verified WebView window unavailable.")
        val deadline = System.nanoTime() + timeout.toNanos()
        fun currentTarget(): ArkWebView =
            findArkWebTarget(nativeHierarchy(deadline, remainingBudget(deadline, timeout)))
                ?: error("$label: native WebView unavailable.")
        fun checkPoint(target: ArkWebView, forceVerification: Boolean): String {
            check(target.node.attributes["hostWindowId"] == window) { "$label: native WebView window changed." }
            val (left, top, right, bottom) = target.bounds
            check(point.x in left until right && point.y in top until bottom) { "$label: requested point outside native WebView." }
            return readArkWeb(target, deadline, timeout) { bounds, remaining, verify ->
                tapHit(selector, nodeId, point, bounds, remaining, forceVerification, verify)
            } ?: error("$label: page or hit target unavailable.")
        }
        var target = verifiedArkWebLayout?.freshNativeTarget() ?: currentTarget()
        var pollUntil = deadline
        var obstruction: String? = null
        while (true) {
            checkInterrupted()
            if (System.nanoTime() >= pollUntil) error("$label: ${obstruction ?: "hit check timed out"}.")
            var hit = checkPoint(target, forceVerification = obstruction == null)
            if (hit == "hit" && obstruction != null) {
                // DOM polling doesn't need another native dump. Refresh the coordinate mapping once
                // the obstruction lifts, then recheck the point before allowing a physical tap.
                target = currentTarget()
                hit = checkPoint(target, forceVerification = true)
            }
            checkInterrupted()
            if (hit == "hit") {
                check(System.nanoTime() < deadline) { "$label: hit check timed out." }
                return
            }
            check(hit.startsWith("blocked by ") || hit == "no element at tap point") { "$label: $hit." }
            if (obstruction == null) {
                logger.info("{}: {}", label, hit)
                pollUntil = minOf(deadline, System.nanoTime() + Duration.ofSeconds(3).toNanos())
            }
            obstruction = hit
            val pause = minOf(Duration.ofMillis(100).toNanos(), pollUntil - System.nanoTime())
            if (pause > 0) java.util.concurrent.TimeUnit.NANOSECONDS.sleep(pause)
        }
    }

    override fun installHap(hap: HarmonyOSHap, replace: Boolean, timeout: Duration) {
        val lines = execute(listOf("bm", "dump", "-a"), timeout).lineSequence()
            .map(String::trim).filter(String::isNotEmpty).toList()
        val header = lines.firstOrNull().orEmpty()
        check((header == "All bundle names:" || header.matches(Regex("ID: [0-9]+:"))) && lines.drop(1).all {
            it.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.]*"))
        }) { "Could not confirm which bundles are installed." }
        check(replace || hap.bundleId !in lines.drop(1)) { "The target bundle is already installed. An explicit --replace is required." }
        hdc.installHap(deviceId, hap.path, replace, Duration.ofSeconds(120))
        val metadata = execute(listOf("bm", "dump", "-n", hap.bundleId), timeout)
        val version = HarmonyOSBundleMetadata.parse(metadata, hap.bundleId)?.path("versionCode")
        check(version != null && version.isIntegralNumber && version.canConvertToLong() && version.longValue() == hap.versionCode) {
            "HAP installation was acknowledged, but the installed bundle or version could not be verified."
        }
    }

    override fun setAppPermission(appId: String, permission: String, allow: Boolean, timeout: Duration) {
        val api = diagnostic(listOf("param", "get", "const.ohos.apiversion"), timeout).trim().toIntOrNull()
        if (api == null || api < 26) throw UnsupportedOperationException("App permissions require HarmonyOS API 26 or later.")
        fun readPermission(): HarmonyOSBundleMetadata.DebugPermission? {
            val output = execute(listOf("bm", "dump", "-n", appId), timeout)
            return HarmonyOSBundleMetadata.debugPermission(HarmonyOSBundleMetadata.parse(output, appId), permission)
        }
        val definition = diagnostic(listOf("atm", "dump", "-d", "-p", permission), timeout)
        if (!HarmonyOSBundleMetadata.isUserGrant(definition, permission)) {
            throw UnsupportedOperationException("Only a user_grant permission can be changed.")
        }
        val existing = readPermission()
            ?: throw UnsupportedOperationException("A debug-signed bundle must declare the requested permission.")
        val flag = if (allow) "-g" else "-c"
        val result = execute(listOf("atm", "perm", flag, "-i", existing.tokenId.toString(), "-p", permission), timeout)
        check(result.trim() == "Success") { "The device did not confirm the permission operation." }
        val current = readPermission()
        check(current == existing.copy(granted = allow)) { "The device did not verify the requested permission state." }
    }

    /** For a single native selector read. Do not reuse dimensions across reads or RPC / Web contexts. */
    internal fun layoutWithDisplay(timeout: Duration): Pair<TreeNode, Pair<Int, Int>?>? {
        if (layoutChannel != null || requireLayoutRpc || arkWeb != null || !hdc.canStreamLayout() ||
            System.getenv("MAESTRO_HARMONYOS_LAYOUT_DISPLAY_INLINE")?.trim() == "false") return null
        var size: Pair<Int, Int>? = null
        verifiedArkWebLayout = null
        val root = nativeHierarchy(System.nanoTime() + timeout.toNanos(), timeout) { dump ->
            size = primaryDisplaySize(dump)
        }
        return arkWebFallback(root) to size
    }

    private fun nativeHierarchy(
        deadline: Long,
        timeout: Duration,
        onDisplay: ((String) -> Unit)? = null,
    ): TreeNode {
        val trace = StepTransport.active()
        lastLayout = null
        val started = System.nanoTime()
        val query = trace?.query()
        var route = if (rpcMissingAccessibility) "rpc_missing_accessibility" else "direct"
        layoutChannel?.takeUnless { rpcMissingAccessibility }?.let { channel ->
            val rpcBudget = layoutReadBudget(remainingBudget(deadline, timeout), requireLayoutRpc, concurrentShard)
            if (rpcBudget >= Duration.ofMillis(1)) {
                try {
                    val tree = channel.snapshot(rpcBudget)
                    if (!accessibilityLayout || tree.hasAccessibilityField()) {
                        layoutRead("rpc", layoutReason, started)
                        trace?.record("layout=$query rpc=ok")
                        return tree
                    }
                    // Remember a missing extension only for this connection. Other RPC APIs
                    // (rotation and display size) are still usable.
                    rpcMissingAccessibility = true
                    route = "rpc_missing_accessibility"
                    logger.info("HarmonyOS layout RPC lacks accessibilityText, requiredRPC={}", requireLayoutRpc)
                    trace?.record("layout=$query rpc=missing_accessibility")
                    return@let
                } catch (error: HdcException) {
                    if (error is HdcTimeoutException) {
                        logger.info("UITest layout read timed out budgetMs={} required={}", rpcBudget.toMillis(), requireLayoutRpc)
                    }
                    disableLayoutRpc(channel, error)
                } catch (error: UitestLayoutException) {
                    disableLayoutRpc(channel, error)
                }
                route = "fallback"
                trace?.record("layout=$query rpc=failed reason=$layoutReason policy=" +
                    if (requireLayoutRpc) "required" else "fallback")
            } else route = "rpc_budget_too_small"
        }
        if (requireLayoutRpc && rpcMissingAccessibility) throw HdcException("Required UITest layout RPC lacks accessibilityText.")
        if (requireLayoutRpc) throw HdcException("Required UITest layout RPC could not read the hierarchy: $layoutReason")
        val budget = remainingBudget(deadline, timeout)
        val fallbackStarted = if (trace != null && route != "direct") System.nanoTime() else null
        return try {
            val reader = HierarchyReader(
                hdc, deviceId,
                commandTimeout = budget,
                cleanupTimeout = Duration.ofSeconds(2),
                totalTimeout = budget,
                accessibilityLayout = accessibilityLayout,
            )
            reader.read(hdc.canStreamLayout(), onDisplay).also {
                val reason = if (route == "direct" || route == "fallback") layoutReason else route
                layoutRead(if (reader.inlineTransfer) "hdc-inline" else "hdc-file", reason, started)
                trace?.record("layout=$query hdc=ok route=$route")
            }
        } catch (error: Exception) {
            trace?.record("layout=$query hdc=failed route=$route")
            throw error
        } finally {
            if (fallbackStarted != null) trace?.addTime(StepTransport.Phase.FALLBACK, System.nanoTime() - fallbackStarted)
        }
    }

    private data class ArkWebView(val node: TreeNode, val bounds: List<Int>)

    private class VerifiedArkWebLayout(val target: ArkWebView, dom: TreeNode, private val nativeReadAt: Long) {
        private val capturedAt = System.nanoTime()
        // Bounds filtering keeps the original attributes map even when it copies a node.
        private val attributes by lazy {
            dom.aggregate().mapTo(Collections.newSetFromMap(IdentityHashMap<Map<String, String>, Boolean>())) { it.attributes }
        }

        fun matches(nodes: List<TreeNode>): Boolean = nodes.isNotEmpty() &&
            System.nanoTime() - capturedAt <= Duration.ofMillis(250).toNanos() &&
            nodes.any { it.attributes in attributes }

        fun freshNativeTarget(): ArkWebView? = target.takeIf {
            System.nanoTime() - nativeReadAt <= Duration.ofMillis(250).toNanos()
        }
    }

    private fun findArkWebTarget(nativeTree: TreeNode): ArkWebView? {
        if (arkWebPort == null) return null
        val bundle = arkWebBundle ?: return null
        val webView = HarmonyOSWebHosts.read(nativeTree, bundle).matching(arkWebTarget).singleOrNull() ?: return null
        val bounds = webView.attributes["bounds"]
            ?.let { Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""").matchEntire(it) }
            ?.groupValues?.drop(1)?.map(String::toInt) ?: return null
        return ArkWebView(webView, bounds)
    }

    private fun <T> readArkWeb(
        target: ArkWebView,
        deadline: Long,
        timeout: Duration,
        read: ArkWebLoopback.(List<Int>, Duration, (Duration) -> String?) -> T?,
    ): T? {
        val port = checkNotNull(arkWebPort)
        val bundle = checkNotNull(arkWebBundle)
        val window = target.node.attributes["hostWindowId"]
        if (arkWebWindow != window) {
            arkWeb?.close()
            arkWebWindow = window
        }

        val budget = minOf(remainingBudget(deadline, timeout), Duration.ofSeconds(3))
        return checkNotNull(arkWeb).read(target.bounds, budget) { verificationBudget ->
            verifyWebProcess(bundle, port, verificationBudget)
        }
    }

    private fun verifyWebProcess(bundle: String, port: Int, budget: Duration, onPid: () -> Unit = {}): String? {
        val deadline = System.nanoTime() + budget.toNanos()
        val pid = execute(listOf("pidof", bundle), remainingBudget(deadline, budget))
        if (!pid.matches(Regex("[1-9][0-9]*"))) return null
        onPid()
        return pid.takeIf { hdc.hasArkWebForward(deviceId, port, it, remainingBudget(deadline, budget)) }
    }

    override fun inspectWeb(config: HarmonyOSDriverConfig, timeout: Duration): HarmonyOSWebCheck {
        val bundle = requireNotNull(config.arkWebBundle)
        val port = requireNotNull(config.arkWebPort)
        val target = requireNotNull(config.arkWebTarget)
        var failedAt = HarmonyOSWebCheck.PROCESS_UNVERIFIED
        // Never reuse this socket for a subsequent inspection, recorder action or playback.
        return ArkWebLoopback(port, target).use { client ->
            val verified = client.verifyDocument(minOf(timeout, Duration.ofSeconds(3))) { remaining ->
                verifyWebProcess(bundle, port, remaining) { failedAt = HarmonyOSWebCheck.FORWARD_UNVERIFIED }
                    ?.also { failedAt = HarmonyOSWebCheck.PAGE_UNVERIFIED }
            }
            if (verified) HarmonyOSWebCheck.VERIFIED else failedAt
        }
    }

    private fun arkWebFallback(nativeTree: TreeNode): TreeNode {
        arkWeb?.close()
        arkWebWindow = null
        reportArkWebSource("UITest")
        return nativeTree
    }

    private fun reportArkWebSource(source: String) {
        if (source != reportedArkWebSource) logger.info("ArkWeb hierarchy source: {}", source)
        reportedArkWebSource = source
    }

    private fun hasLayoutForward(port: Int, timeout: Duration): Boolean = try {
        hdc.hasUitestLayoutForward(deviceId, port, timeout)
    } catch (_: HdcException) {
        checkInterrupted()
        false
    }

    private fun disableLayoutRpc(channel: LoopbackLayoutChannel, error: Exception) {
        channel.close()
        layoutChannel = null
        checkInterrupted()
        layoutReason = "rpc_read_failed_${error.javaClass.simpleName}"
        logLayoutBackend()
    }

    override fun execute(arguments: List<String>, timeout: Duration): String {
        val trace = StepTransport.active()
        if (trace == null || arguments.firstOrNull() != "uitest" || arguments.getOrNull(1) != "uiInput") {
            return executeWithReceipt(arguments, timeout, false)
        }
        val action = "input=${trace.input()} kind=${HdcCommandCategory.shell(arguments)}"
        trace.record("$action hdc=requested")
        var receipt = "unknown"
        val started = System.nanoTime()
        return try {
            executeWithReceipt(arguments, timeout, false) { receipt = it }.also {
                trace.record("$action receipt=confirmed")
            }
        } catch (error: Exception) {
            trace.record("$action receipt=$receipt")
            throw error
        } finally {
            trace.addTime(StepTransport.Phase.INPUT, System.nanoTime() - started)
        }
    }

    private fun diagnostic(arguments: List<String>, timeout: Duration): String = executeWithReceipt(arguments, timeout, true)

    private fun executeWithReceipt(arguments: List<String>, timeout: Duration, readOnly: Boolean,
                                   category: HdcCommandCategory = HdcCommandCategory.shell(arguments),
                                   onStatus: ((String) -> Unit)? = null): String {
        checkInterrupted()
        require(arguments.isNotEmpty()) { "A device command is required" }
        if (arguments.first() == "aa") {
            arkWeb?.close()
            arkWebWindow = null
        }
        val marker = "MAESTRO_EXIT_${UUID.randomUUID().toString().replace("-", "")}="
        val script = arguments.joinToString(" ") { HdcClient.quoteShellArgument(it) } +
            "; __maestro_status=\$?; printf '\\n${marker}%s\\n' \"\$__maestro_status\"; exit \"\$__maestro_status\""
        var transportFailure: HdcCommandException? = null
        val result = try {
            if (readOnly) hdc.shellDiagnostic(deviceId, script, timeout, category)
            else hdc.shellFinite(deviceId, listOf("sh", "-c", script), timeout, HdcClient.finiteCommand(arguments), category)
        } catch (error: HdcCommandException) {
            // An inner exit marker alone does not confirm the journal wrapper finished.
            if (hasUnconfirmedWork()) throw error
            // HDC's text heuristic can identify a remote tool's [FAIL] output as a
            // transport error. Only this invocation's final status proves it ran.
            val confirmedStatus = remoteStatus(error.result.stdout, marker)
            if (confirmedStatus == null || error.result.exitCode != 0 &&
                (error.confirmedRemoteExitCode != confirmedStatus || error.result.exitCode != confirmedStatus)) throw error
            transportFailure = error
            error.result
        }
        checkInterrupted()
        val lines = result.stdout.trimEnd().lines()
        val status = remoteStatus(result.stdout, marker)
            ?: throw HarmonyOSCommandException(
                "Device command did not return its exit status", result.stdout, result.stderr,
            )
        val output = lines.dropLast(1).joinToString("\n").trimEnd()
        if (status != 0) onStatus?.invoke("rejected")
        if (status != 0) {
            throw HarmonyOSCommandException("Device command failed (exit $status)", output, result.stderr, status, transportFailure)
        }
        if (DEVICE_FAILURE.containsMatchIn(output) || DEVICE_FAILURE.containsMatchIn(result.stderr) ||
            (arguments.first() == "hisysevent" && result.stderr.isNotBlank())
        ) {
            throw HarmonyOSCommandException("Device command reported a failure", output, result.stderr, status, transportFailure)
        }
        // ui_input.cpp returns EXIT_SUCCESS even for an ApiCallErr. Its successful message is
        // defined as "No Error" in uitest/core/frontend_error_defines.h at the revision above.
        if (arguments.take(2) == listOf("uitest", "uiInput") &&
            (output.trim() != "No Error" || result.stderr.isNotBlank())
        ) {
            throw HarmonyOSCommandException("UITest did not confirm input success", output, result.stderr, status, transportFailure)
        }
        return output
    }

    private fun remoteStatus(stdout: String, marker: String): Int? {
        val lastLine = stdout.trimEnd().lineSequence().lastOrNull().orEmpty()
        return lastLine.takeIf { it.startsWith(marker) }?.removePrefix(marker)?.toIntOrNull()
    }

    private var scaledFramesAvailable = true

    override fun previewFrame(timeout: Duration): ByteArray {
        if (!scaledFramesAvailable) return screenshot(timeout)
        val started = System.nanoTime()
        val size = displaySize(minOf(timeout.dividedBy(3), Duration.ofSeconds(1))) ?: return screenshot(timeout)
        val scale = minOf(1.0, 960.0 / maxOf(size.first, size.second))
        val width = maxOf(2, (size.first * scale).toInt() / 2 * 2)
        val height = maxOf(2, (size.second * scale).toInt() / 2 * 2)
        return try {
            captureScreen(remainingBudget(started + timeout.toNanos(), timeout), width to height)
        } catch (error: HarmonyOSCommandException) {
            checkInterrupted()
            // Only a confirmed remote rejection permits the legacy capture backend.
            if (hasUnconfirmedWork()) throw error
            scaledFramesAvailable = false
            logger.info("Scaled frame capture unavailable; using the original screenshot backend.")
            screenshot(remainingBudget(started + timeout.toNanos(), timeout))
        }
    }

    override fun screenshot(timeout: Duration): ByteArray = captureScreen(timeout, null)

    internal fun captureScreen(
        timeout: Duration,
        dimensions: Pair<Int, Int>?,
        inline: Boolean = hdc.canStreamScreenshot(),
    ): ByteArray {
        checkInterrupted()
        require(!timeout.isZero && !timeout.isNegative) { "Screenshot timeout must be positive" }
        val deadline = System.nanoTime() + timeout.toNanos()
        val remotePath = hdc.allocateTemporaryFile("screen", "png")
        val files = TempFileHandler()
        var localDirectory: Path? = null
        var localPath: Path? = null
        var captureAttempted = false
        var failure: Throwable? = null
        try {
            val command = if (dimensions == null) listOf("uitest", "screenCap", "-p", remotePath)
                else listOf("snapshot_display", "-f", remotePath, "-w", dimensions.first.toString(),
                    "-h", dimensions.second.toString(), "-t", "png")
            captureAttempted = true
            if (inline) {
                val stream = InlineDeviceFile(remotePath)
                // Enable only with a session journal. A valid payload alone does not prove command completion.
                val result = try {
                    hdc.shellFinite(deviceId, stream.command(command), remainingBudget(deadline, timeout),
                        finite = true, category = HdcCommandCategory.SCREEN_CAPTURE)
                } catch (error: HdcCommandException) {
                    throw HdcCommandException(error.result.copy(stdout = "", stderr = ""), error.confirmedRemoteExitCode)
                }
                if (DEVICE_FAILURE.containsMatchIn(stream.diagnostics(result.stdout)) ||
                    DEVICE_FAILURE.containsMatchIn(result.stderr)) {
                    throw HdcException("Device reported a screenshot failure")
                }
                checkInterrupted()
                val bytes = stream.read(result.stdout, MAX_SCREENSHOT_BYTES)
                if (bytes != null) {
                    captureAttempted = false
                    hdc.forgetTemporaryFile(remotePath)
                    remainingBudget(deadline, timeout)
                    return bytes
                }
                // Large file or unavailable shell utilities. Receive the very same capture.
            } else {
                execute(command, remainingBudget(deadline, timeout))
            }
            localDirectory = files.createTempDirectory("maestro-harmonyos-screen-").toPath()
            localPath = localDirectory.resolve("screen.png")
            hdc.receiveFile(deviceId, remotePath, localPath, remainingBudget(deadline, timeout))
            checkInterrupted()
            if (!Files.isRegularFile(localPath, LinkOption.NOFOLLOW_LINKS)) {
                throw HdcException("HDC did not create the requested screenshot file")
            }
            val size = Files.size(localPath)
            if (size !in 1..MAX_SCREENSHOT_BYTES.toLong()) throw HdcException("Screenshot file exceeds its size limit or is empty")
            val bytes = Files.newInputStream(localPath).use { it.readNBytes(MAX_SCREENSHOT_BYTES + 1) }
            if (bytes.size.toLong() != size || Files.size(localPath) != size) {
                throw HdcException("Screenshot file changed while it was being read")
            }
            remainingBudget(deadline, timeout)
            return bytes
        } catch (error: Throwable) {
            failure = error
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw error
        } finally {
            val errors = mutableListOf<Throwable>()
            // Keep the remote file registered until its writer's completion is confirmed.
            if (captureAttempted && (failure == null || !hasUnconfirmedWork())) {
                if (Thread.currentThread().isInterrupted) {
                    errors += HdcException("Device cleanup skipped after interruption; temporary screenshot may remain at $remotePath")
                } else {
                    try {
                        // Cleanup has its own small allowance even when the capture budget expired.
                        execute(listOf("rm", "-f", remotePath), Duration.ofSeconds(2))
                        hdc.forgetTemporaryFile(remotePath)
                    } catch (error: Throwable) {
                        if (error is InterruptedException) {
                            Thread.currentThread().interrupt()
                            error.addSuppressed(HdcException("Temporary screenshot may remain at $remotePath"))
                            errors += error
                        } else {
                            errors += HdcException("Could not remove temporary screenshot $remotePath: ${error.message}", error)
                        }
                    }
                }
            }
            for (path in listOfNotNull(localPath, localDirectory)) {
                try {
                    Files.deleteIfExists(path)
                } catch (error: Exception) {
                    errors += error
                }
            }
            files.close()
            if (errors.isNotEmpty()) {
                val original = failure
                if (original != null) {
                    errors.forEach(original::addSuppressed)
                } else {
                    val cleanupFailure = errors.firstOrNull { it is InterruptedException }
                        ?: HdcException("Could not clean up temporary screenshot $remotePath")
                    errors.filter { it !== cleanupFailure }.forEach(cleanupFailure::addSuppressed)
                    throw cleanupFailure
                }
            }
        }
    }

    private fun remainingBudget(deadline: Long, timeout: Duration): Duration {
        checkInterrupted()
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) throw HdcTimeoutException(timeout)
        return Duration.ofNanos(remaining)
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("HarmonyOS operation interrupted")
    }

    private companion object {
        val logger = LoggerFactory.getLogger(HdcHarmonyOSDevice::class.java)
        const val MAX_SCREENSHOT_BYTES = 32 * 1024 * 1024
        val DEVICE_FAILURE = Regex("(?im)^\\s*(?:ScreenCap failed:|DumpLayout failed:|\\[\\s*(?:fail|error)\\s*]|error:|failed:)")
    }
}
