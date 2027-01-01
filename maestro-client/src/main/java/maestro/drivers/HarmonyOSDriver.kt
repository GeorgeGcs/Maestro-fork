package maestro.drivers

import maestro.Capability
import maestro.DeviceInfo
import maestro.Driver
import maestro.KeyCode
import maestro.OnDeviceElementQuery
import maestro.Point
import maestro.ScreenRecording
import maestro.SwipeDirection
import maestro.TreeNode
import maestro.ViewHierarchy
import maestro.filterOutOfBounds
import maestro.device.DeviceOrientation
import maestro.device.Platform
import maestro.harmonyos.driver.HarmonyOSBundleMetadata
import maestro.harmonyos.driver.HarmonyOSCommandException
import maestro.harmonyos.driver.HarmonyOSCommandInputs
import maestro.harmonyos.driver.HarmonyOSCommandInputs.unsupported
import maestro.harmonyos.driver.HarmonyOSDevice
import maestro.harmonyos.driver.HarmonyOSDriverConfig
import maestro.harmonyos.driver.HarmonyOSFlowFaults
import maestro.harmonyos.layout.HarmonyOSLayoutStability
import maestro.harmonyos.driver.HarmonyOSHap
import maestro.harmonyos.driver.HarmonyOSHostFrameRecording
import maestro.harmonyos.driver.HarmonyOSScreenFrame
import maestro.harmonyos.driver.StepTransport
import maestro.harmonyos.driver.HarmonyOSIdQuery
import maestro.harmonyos.driver.simpleHarmonyId
import maestro.harmonyos.driver.HarmonyOSPolling
import maestro.harmonyos.driver.HarmonyOSThemeProbe
import maestro.harmonyos.driver.HarmonyOSWebCheck
import maestro.harmonyos.driver.HdcHarmonyOSDevice
import maestro.harmonyos.driver.requireIdentifier
import maestro.harmonyos.hdc.HdcClient
import maestro.harmonyos.hdc.HdcException
import maestro.harmonyos.hdc.HdcTimeoutException
import okio.Buffer
import okio.Sink
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.concurrent.withLock

/** Host driver for devices exposing the OpenHarmony UITest shell commands. */
class HarmonyOSDriver(
    private val device: HarmonyOSDevice,
    private val config: HarmonyOSDriverConfig = HarmonyOSDriverConfig(),
) : Driver {
    constructor(
        deviceId: String,
        hdc: HdcClient = HdcClient(),
        config: HarmonyOSDriverConfig = HarmonyOSDriverConfig(),
    ) : this(HdcHarmonyOSDevice(deviceId, hdc, config.layoutRpcPort.also {
        require(it == null || deviceId == config.layoutRpcDevice) { "Layout RPC target differs from the selected device" }
    }, config.arkWebPort, config.arkWebBundle, config.arkWebTarget, config.automaticLayoutRpc, config.requireLayoutRpc,
        config.accessibilityLayout, config.concurrentShard), config)

    @Volatile private var opened = false
    private var recording: ScreenRecording? = null
    private var recordingFailure: Throwable? = null
    private class FramePreview(val wantsFrame: () -> Boolean, val publish: (ByteArray) -> Unit)
    @Volatile private var preview: FramePreview? = null
    @Volatile private var hostRecording: HarmonyOSHostFrameRecording? = null
    @Volatile private var frameSampler: ScheduledExecutorService? = null
    private val pendingFrame = AtomicReference<HarmonyOSScreenFrame?>()
    private val transport = ReentrantLock(true)
    @Volatile private var lastForegroundIo = 0L
    @Volatile private var queryFailure: HdcException? = null
    private var useDisplaySize = false
    private var lastDeviceInfo: DeviceInfo? = null
    private var connectedPixels: Pair<Int, Int>? = null

    val recorderDisplaySize: Pair<Int, Int> get() = checkNotNull(connectedPixels) { "Recorder driver is disconnected" }
    private data class HierarchySample(val root: TreeNode, val startedAt: Long, val finishedAt: Long = System.nanoTime())
    private var lastHierarchy: HierarchySample? = null

    override fun name(): String = "HarmonyOS"

    val strictFaultDiagnostics: Boolean get() = config.strictFaultDiagnostics
    val accessibilityLayout: Boolean get() = config.accessibilityLayout

    fun flowFaults(appId: String, startMs: Long, endMs: Long): HarmonyOSFlowFaults? = transport.withLock {
        if (!opened || queryFailure != null) null else
            device.flowFaults(appId, startMs, endMs, minOf(config.commandTimeout, Duration.ofSeconds(15)))
    }

    @Synchronized
    override fun open() {
        queryFailure?.let { throw it }
        if (opened) return
        checkInterrupted()
        device.connect()
        try {
            val image = capture(config.commandTimeout).image
            useDisplaySize = query { device.displaySize(config.commandTimeout) } == (image.width to image.height)
            hierarchy()
            connectedPixels = image.width to image.height
            opened = true
        } catch (error: Throwable) {
            device.disconnect()
            throw error
        }
    }

    @Synchronized
    override fun close() {
        opened = false
        connectedPixels = null
        lastHierarchy = null
        lastDeviceInfo = null
        val current = recording
        recording = null
        preview = null
        val sampler = frameSampler
        frameSampler = null
        try {
            stopFrameSampler(sampler)
        } finally {
            try {
                current?.close()
            } catch (error: Throwable) {
                rememberRecordingFailure(error)
            } finally {
                pendingFrame.set(null)
                device.disconnect()
            }
        }
        recordingFailure?.let { throw it }
    }

    override fun deviceInfo(): DeviceInfo {
        requireOpen()
        // UITest coordinates and bounds are physical pixels, including system bars.
        val size = if (useDisplaySize) {
            query { device.displaySize(config.commandTimeout) }
        } else null
        val (width, height) = size ?: capture(config.commandTimeout).image.let { it.width to it.height }
        return rememberSize(width, height)
    }

    private fun rememberSize(width: Int, height: Int) =
        DeviceInfo(Platform.HARMONYOS, width, height, width, height).also { lastDeviceInfo = it }

    internal fun readVisibleLayout(): ViewHierarchy? {
        if (!useDisplaySize || device !is HdcHarmonyOSDevice) return null
        requireOpen()
        val (root, size) = query {
            val started = System.nanoTime()
            device.layoutWithDisplay(config.commandTimeout)?.also { lastHierarchy = HierarchySample(it.first, started) }
        } ?: return null
        val info = if (size == null) deviceInfo() else rememberSize(size.first, size.second)
        return ViewHierarchy(root.filterOutOfBounds(info.widthGrid, info.heightGrid) ?: root)
    }

    private var activeAppId: String? = null

    override fun launchApp(appId: String, launchArguments: Map<String, Any>) {
        requireOpen()
        requireIdentifier(appId, "Bundle name")
        val discovered = if (config.abilityName == null) {
            val output = query { device.execute(listOf("bm", "dump", "-n", appId), config.commandTimeout) }
            val bundle = HarmonyOSBundleMetadata.parse(output, appId)
            bundle?.let { HarmonyOSBundleMetadata.launchTarget(it, config.moduleName) }
                ?: throw IllegalStateException(
                    "Could not determine a unique main Ability for $appId. Set MAESTRO_HARMONYOS_ABILITY to choose one explicitly.",
                )
        } else null
        val ability = config.abilityName ?: checkNotNull(discovered).abilityName
        // https://github.com/openharmony/docs/blob/master/en/application-dev/tools/aa-tool.md
        val arguments = mutableListOf("aa", "start", "-b", appId, "-a", ability)
        (config.moduleName ?: discovered?.moduleName)?.let { arguments += listOf("-m", it) }
        launchArguments.forEach { (key, value) ->
            arguments += HarmonyOSCommandInputs.launchArgument(key, value)
        }
        val dispatch = System.nanoTime()
        aa(arguments, "start ability successfully.")
        val dispatched = System.nanoTime()
        awaitAppFocus(appId, if (launchArguments.isEmpty()) arguments else null, dispatched, dispatched - dispatch)
        activeAppId = appId
    }

    private fun awaitAppFocus(appId: String, reactivation: List<String>?, started: Long, dispatchNanos: Long) {
        val wait = minOf(config.commandTimeout, Duration.ofSeconds(12)).toNanos()
        val deadline = started + wait
        var lastFocused: Boolean? = null
        var timeouts = 0
        var readErrors = 0
        var observed = 0
        var reactivated = false
        var firstFocusedMs: Long? = null
        fun report(stable: Boolean) {
            StepTransport.active()?.record(
                "launch=focus dispatchMs=${dispatchNanos / 1_000_000} firstFocusMs=${firstFocusedMs ?: "missing"} " +
                    "waitMs=${(System.nanoTime() - started) / 1_000_000} samples=$observed timeouts=$timeouts " +
                    "readErrors=$readErrors reactivated=$reactivated stable=$stable",
            )
        }

        fun pollUntil(until: Long): Boolean {
            while (true) {
                val probeDeadline = if (timeouts == 0) until else deadline
                val remaining = Duration.ofNanos(probeDeadline - System.nanoTime())
                if (remaining <= Duration.ZERO) return false
                // Both the window table and its PID lookup share the probe budget. A slow but
                // healthy HDC connection may need more than the normal two seconds for that pair.
                val budget = if (timeouts == 0) minOf(Duration.ofSeconds(2), remaining) else remaining
                val focused = query {
                    try {
                        device.hasAppFocus(appId, budget)
                    } catch (error: maestro.harmonyos.driver.HarmonyOSWindowFormatException) {
                        throw error
                    } catch (_: HdcTimeoutException) {
                        checkInterrupted()
                        timeouts++
                        null
                    } catch (_: HdcException) {
                        checkInterrupted()
                        readErrors++
                        null
                    }
                }
                if (focused != null) observed++
                if (focused == true && firstFocusedMs == null) firstFocusedMs = (System.nanoTime() - started) / 1_000_000
                if (focused == true && lastFocused == true) {
                    report(true)
                    return true
                }
                lastFocused = focused
                if (!pause(probeDeadline)) return false
            }
        }

        if (reactivation != null) {
            if (pollUntil(started + wait / 2)) return
            // Only a completed negative observation justifies another activation. A failed
            // read says nothing about the window owner; keep observing the original launch.
            val remaining = Duration.ofNanos(deadline - System.nanoTime())
            if (lastFocused == false && remaining > Duration.ZERO) {
                aa(reactivation, "start ability successfully.", remaining)
                lastFocused = null
                reactivated = true
            }
        }
        if (pollUntil(deadline)) return
        report(false)
        val reason = if (lastFocused == false) {
            "Application $appId did not acquire window focus after aa start."
        } else {
            "Could not verify stable window focus for $appId after aa start."
        }
        val elapsedMs = Duration.ofNanos(System.nanoTime() - started).toMillis()
        throw HarmonyOSCommandException(
            "$reason Focus check: observed=$observed, timeouts=$timeouts, readErrors=$readErrors, " +
                "reactivated=$reactivated, elapsedMs=$elapsedMs.", "", "",
        )
    }

    override fun stopApp(appId: String) {
        requireOpen()
        requireIdentifier(appId, "Bundle name")
        aa(listOf("aa", "force-stop", appId), "force stop process successfully.")
        if (activeAppId == appId) activeAppId = null
    }

    override fun killApp(appId: String) = stopApp(appId)

    override fun tap(point: Point) {
        validatePoint(point, deviceInfo())
        input("click", point.x.toString(), point.y.toString())
    }

    override fun longPress(point: Point) {
        validatePoint(point, deviceInfo())
        input("longClick", point.x.toString(), point.y.toString())
    }

    internal fun doubleTap(point: Point) {
        validatePoint(point, deviceInfo())
        input("doubleClick", point.x.toString(), point.y.toString())
    }

    internal fun tapArkWebTarget(
        selector: String, nodeId: String, point: Point, longPress: Boolean, doubleTap: Boolean = false,
    ) {
        requireOpen()
        validatePoint(point, deviceInfo())
        query {
            device.awaitCssTapHit(selector, nodeId, point, config.commandTimeout)
            val gesture = when {
                longPress -> "longClick"
                doubleTap -> "doubleClick"
                else -> "click"
            }
            input(gesture, point.x.toString(), point.y.toString())
        }
    }

    override fun pressKey(code: KeyCode) {
        input("keyEvent", HarmonyOSCommandInputs.keyEvent(code))
    }

    override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode {
        requireOpen()
        if (excludeKeyboardElements) unsupported("excluding keyboard elements from the hierarchy")
        return contentDescriptor(config.commandTimeout)
    }

    fun contentDescriptor(timeout: Duration): TreeNode {
        requireOpen()
        return query {
            val started = System.nanoTime()
            device.hierarchy(minOf(timeout, config.commandTimeout)).also { lastHierarchy = HierarchySample(it, started) }
        }
    }

    /** Only useful for a positive ID-only assertion without a following consumer of the tree. */
    fun confirmsVisibleId(id: String, budgetMs: Long): Boolean {
        if (config.idQuery == HarmonyOSIdQuery.OFF || config.arkWebPort != null || config.accessibilityLayout ||
            !simpleHarmonyId.matches(id) || budgetMs < 500L || !useDisplaySize) return false
        requireOpen()
        val size = lastDeviceInfo ?: return false
        val timeout = minOf(config.commandTimeout, Duration.ofMillis(minOf(1500L, budgetMs / 3)))
        return query { device.confirmsVisibleId(id, size.widthGrid, size.heightGrid, timeout, config.idQuery) }
    }

    internal fun confirmationDelayMs(base: Long, hierarchy: ViewHierarchy): Long {
        val sample = lastHierarchy ?: return base
        if (!config.adaptiveWait || config.arkWebPort != null || config.accessibilityLayout ||
            !HarmonyOSPolling.ordinaryWindow(hierarchy.root, activeAppId ?: config.layoutAppId)) return base
        return HarmonyOSPolling.delayMs(base, sample.finishedAt - sample.startedAt).also {
            if (it < base) StepTransport.active()?.record("adaptive=confirm delayMs=$it")
        }
    }

    override fun queryOnDeviceElements(query: OnDeviceElementQuery): List<TreeNode> =
        queryOnDeviceElements(query, emptyList())

    internal fun queryOnDeviceElements(query: OnDeviceElementQuery, hierarchyNodes: List<TreeNode>): List<TreeNode> {
        requireOpen()
        return when (query) {
            is OnDeviceElementQuery.Css -> query {
                val scope = if (lastHierarchy == null) emptyList() else hierarchyNodes
                device.queryCss(query.css, config.commandTimeout, scope)
            }
        }
    }

    fun installHap(hap: HarmonyOSHap, replace: Boolean) {
        requireOpen()
        query { device.installHap(hap, replace, config.commandTimeout) }
    }

    /** The HAP digest identifies the host file. Device bundle metadata identifies this installation. */
    fun installedAppIdentity(bundle: String, version: Long): String {
        requireOpen()
        requireIdentifier(bundle, "Bundle name")
        val raw = query { device.execute(listOf("bm", "dump", "-n", bundle), config.commandTimeout) }
        return HarmonyOSBundleMetadata.installationId(raw, bundle, version)
    }

    override fun scrollVertical() = swipe(SwipeDirection.UP, 400)

    override fun swipe(start: Point, end: Point, durationMs: Long) {
        swipe(start, end, durationMs, deviceInfo())
    }

    private fun swipe(start: Point, end: Point, durationMs: Long, info: DeviceInfo) {
        validatePoint(start, info)
        validatePoint(end, info)
        HarmonyOSCommandInputs.checkSwipeDuration(durationMs)
        HarmonyOSCommandInputs.checkSwipeEndpoints(start, end)
        // UITest accepts velocity, not duration; requested duration is approximate at its limits.
        val velocity = (hypot((end.x - start.x).toDouble(), (end.y - start.y).toDouble()) * 1000 / durationMs)
            .roundToInt().coerceIn(200, 40000)
        input("swipe", start.x.toString(), start.y.toString(), end.x.toString(), end.y.toString(), velocity.toString())
    }

    override fun swipe(swipeDirection: SwipeDirection, durationMs: Long) {
        val info = deviceInfo()
        val center = Point(info.widthGrid / 2, info.heightGrid / 2)
        val (start, end) = when (swipeDirection) {
            SwipeDirection.UP -> Point(center.x, info.heightGrid * 4 / 5) to Point(center.x, info.heightGrid / 5)
            SwipeDirection.DOWN -> Point(center.x, info.heightGrid / 5) to Point(center.x, info.heightGrid * 4 / 5)
            SwipeDirection.LEFT -> Point(info.widthGrid * 4 / 5, center.y) to Point(info.widthGrid / 5, center.y)
            SwipeDirection.RIGHT -> Point(info.widthGrid / 5, center.y) to Point(info.widthGrid * 4 / 5, center.y)
        }
        swipe(start, end, durationMs, info)
    }

    override fun swipe(elementPoint: Point, direction: SwipeDirection, durationMs: Long) {
        val info = deviceInfo()
        val end = when (direction) {
            SwipeDirection.UP -> Point(elementPoint.x, maxOf(1, elementPoint.y - info.heightGrid * 3 / 5))
            SwipeDirection.DOWN -> Point(elementPoint.x, minOf(info.heightGrid - 1, elementPoint.y + info.heightGrid * 3 / 5))
            SwipeDirection.LEFT -> Point(maxOf(1, elementPoint.x - info.widthGrid * 3 / 5), elementPoint.y)
            SwipeDirection.RIGHT -> Point(minOf(info.widthGrid - 1, elementPoint.x + info.widthGrid * 3 / 5), elementPoint.y)
        }
        swipe(elementPoint, end, durationMs, info)
    }

    override fun backPress() = pressKey(KeyCode.BACK)

    override fun inputText(text: String) {
        requireOpen()
        require('\u0000' !in text) { "Input text cannot contain NUL" }
        if (text.isNotEmpty()) input("text", text)
    }

    override fun eraseText(charactersToErase: Int) {
        requireOpen()
        HarmonyOSCommandInputs.checkEraseCount(charactersToErase)
        repeat(charactersToErase) { pressKey(KeyCode.BACKSPACE) }
    }

    data class RecorderScreen(val png: ByteArray, val width: Int, val height: Int)

    fun inspectWeb(binding: HarmonyOSDriverConfig, timeout: Duration): HarmonyOSWebCheck {
        requireOpen()
        return query { device.inspectWeb(binding, minOf(config.commandTimeout, timeout)) }
    }

    fun recorderScreen(timeout: Duration): RecorderScreen {
        requireOpen()
        val screen = capture(minOf(timeout, config.commandTimeout))
        return RecorderScreen(screen.bytes, screen.image.width, screen.image.height)
    }

    override fun takeScreenshot(out: Sink, compressed: Boolean) {
        requireOpen()
        val bytes = StepTransport.measure(StepTransport.Phase.SCREENSHOT) { capture(config.commandTimeout).bytes }
        val buffer = Buffer().write(bytes)
        out.write(buffer, bytes.size.toLong())
        out.flush()
    }

    /** No I/O. A pending transport error makes this session unusable even if cleanup later succeeds. */
    val commandCompletionUnconfirmed: Boolean get() = queryFailure != null

    override fun isShutdown(): Boolean = !opened || commandCompletionUnconfirmed || !device.isAvailable()

    override fun waitUntilScreenIsStatic(timeoutMs: Long): Boolean {
        requireOpen()
        val deadline = deadline(timeoutMs)
        var previous: BufferedImage? = null
        var previousSampleNanos = 0L
        while (true) {
            if (!canSample(deadline, previousSampleNanos)) return false
            val started = System.nanoTime()
            val current = capture(config.commandTimeout).image
            previousSampleNanos = System.nanoTime() - started
            if (System.nanoTime() >= deadline) return false
            if (previous != null && imagesEqual(previous, current)) return true
            previous = current
            if (!pause(deadline)) return false
        }
    }

    val lastLayout: Map<String, String>? get() = (device as? HdcHarmonyOSDevice)?.lastLayout

    fun logLayoutBackend() {
        (device as? HdcHarmonyOSDevice)?.logLayoutBackend()
    }

    // The settling loop reads the full tree. Apply the same screen filter as a normal lookup
    // before handing its final frame back to the caller. Never install it as a pre-input sample.
    internal fun visibleHierarchy(settled: ViewHierarchy): ViewHierarchy? {
        val info = lastDeviceInfo ?: return null
        return ViewHierarchy(settled.root.filterOutOfBounds(info.widthGrid, info.heightGrid) ?: settled.root)
    }

    internal fun hasRecentHierarchy(initialHierarchy: ViewHierarchy): Boolean =
        recentHierarchyMatching(initialHierarchy) != null

    private fun recentHierarchyMatching(initialHierarchy: ViewHierarchy?): TreeNode? {
        val sample = lastHierarchy ?: return null
        val info = lastDeviceInfo ?: return null
        return sample.root.takeIf { root ->
            initialHierarchy != null &&
                System.nanoTime() - sample.finishedAt <= config.pollInterval.toNanos().coerceAtLeast(250_000_000) &&
                (root.filterOutOfBounds(info.widthGrid, info.heightGrid) ?: root) == initialHierarchy.root
        }
    }

    override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? {
        requireOpen()
        val deadline = deadline(timeoutMs?.toLong() ?: config.settleTimeout.toMillis())
        val owner = appId ?: activeAppId ?: config.layoutAppId
        var previous = recentHierarchyMatching(initialHierarchy)
        lastHierarchy = null
        var previousSampleNanos = 0L
        val adaptive = config.adaptiveWait && config.arkWebPort == null && !config.accessibilityLayout &&
            timeoutMs == null && previous == null && StepTransport.active()?.watchingTap() == true
        // Reuse a matching pre-action sample from this driver. Input invalidates the sample.
        // Post-action settling still needs two fresh samples.
        while (true) {
            if (!canSample(deadline, previousSampleNanos)) return null
            val started = System.nanoTime()
            val current = hierarchy()
            previousSampleNanos = System.nanoTime() - started
            StepTransport.active()?.sampled(current)
            if (System.nanoTime() >= deadline) return null
            if (previous == current) return ViewHierarchy(current)
            if (previous != null && owner != null) {
                val before = HarmonyOSLayoutStability.comparison(previous, owner)
                if (before == HarmonyOSLayoutStability.comparison(current, owner)) {
                    return ViewHierarchy(current)
                }
            }
            // Count read time toward the first interval only. Once movement is observed, restore
            // the full delay. The number of independent observations is unchanged.
            val delay = if (adaptive && previous == null && HarmonyOSPolling.ordinaryWindow(current, owner)) {
                val normal = config.pollInterval.toMillis()
                val waitMs = HarmonyOSPolling.delayMs(normal, previousSampleNanos)
                if (waitMs < normal) {
                    StepTransport.active()?.record("adaptive=settle delayMs=$waitMs")
                    Duration.ofMillis(waitMs)
                } else config.pollInterval
            } else config.pollInterval
            previous = current
            if (!pause(deadline, delay)) return null
        }
    }

    override fun capabilities(): List<Capability> = emptyList()

    override fun setPermissions(appId: String, permissions: Map<String, String>) {
        requireOpen()
        if (permissions.isEmpty()) return
        requireIdentifier(appId, "Bundle name")
        val permission = HarmonyOSCommandInputs.permission(permissions)
        query { device.setAppPermission(appId, permission.key, permission.value == "allow", config.commandTimeout) }
    }

    override fun clearAppState(appId: String) {
        requireOpen()
        requireIdentifier(appId, "Bundle name")
        val metadata = query { device.execute(listOf("bm", "dump", "-n", appId), config.commandTimeout) }
        when (HarmonyOSBundleMetadata.dataClearSupport(HarmonyOSBundleMetadata.parse(metadata, appId))) {
            HarmonyOSBundleMetadata.DataClearSupport.SUPPORTED -> Unit
            HarmonyOSBundleMetadata.DataClearSupport.UNSUPPORTED -> throw UnsupportedOperationException(
                "clearState requires a regular application whose user data can be cleared. Atomic services are unsupported.",
            )
            HarmonyOSBundleMetadata.DataClearSupport.UNKNOWN -> throw IllegalStateException(
                "The installed bundle did not confirm its application type and data-clear support for clearState.",
            )
        }
        lastHierarchy = null
        // Close the app before removal so a running process cannot save its previous state again.
        stopApp(appId)
        val output = query { device.execute(listOf("bm", "clean", "-d", "-n", appId), config.commandTimeout) }
        if (output.lineSequence().none { it.trim() == "clean bundle data files successfully." }) {
            throw HarmonyOSCommandException("bm did not confirm that application data was cleared", output, "")
        }
    }
    override fun clearKeychain(): Unit = unsupported("clearKeychain")
    override fun isKeyboardVisible(): Boolean {
        requireOpen()
        return query { device.keyboardVisible(config.commandTimeout) }
    }
    override fun hideKeyboard() {
        requireOpen()
        if (!isKeyboardVisible()) return
        val appId = activeAppId ?: throw IllegalStateException("Launch the target app before dismissing its keyboard.")
        if (!query { device.hasAppFocus(appId, config.commandTimeout) }) {
            throw HarmonyOSCommandException("Cannot dismiss a keyboard outside the target application $appId.", "", "")
        }
        input("keyEvent", "Back")
        val end = System.nanoTime() + config.commandTimeout.toNanos()
        while (isKeyboardVisible()) {
            if (!pause(end)) throw HarmonyOSCommandException("The keyboard remained visible after Back.", "", "")
        }
        if (!query { device.hasAppFocus(appId, config.commandTimeout) }) {
            throw HarmonyOSCommandException("The keyboard closed but $appId did not retain window focus.", "", "")
        }
    }
    override fun openLink(link: String, appId: String?, autoVerify: Boolean, browser: Boolean) {
        requireOpen()
        val arguments = HarmonyOSCommandInputs.openLinkArguments(link, autoVerify, browser)
        lastDeviceInfo = null
        aa(arguments, "start ability successfully.")
    }
    @Synchronized
    override fun startScreenRecording(out: Sink): ScreenRecording {
        requireOpen()
        if (!config.enableScreenRecording && config.hostRecordingFfmpeg == null) unsupported("screen recording without an enabled backend")
        recordingFailure?.let { throw it }
        check(recording == null) { "This driver already owns a recording" }
        val host = config.hostRecordingFfmpeg?.let {
            // Seed the timeline synchronously, including short recordings and consecutive segments.
            // Acquire before allocating the encoder queue so a failed capture leaves no writer behind.
            val first = query { device.previewFrame(frameTimeout()) }
            if (!isFrame(first)) throw HdcException("Invalid first frame for host recording.")
            HarmonyOSHostFrameRecording(
                out, it, config.recordingMaxDuration, config.recordingMaxBytes, config.recordingStopTimeout,
                deduplicateFrames = config.hostRecordingDeduplicateFrames,
            ).also { recording ->
                val frame = HarmonyOSScreenFrame(first)
                recording.offer(frame)
                if (preview != null) pendingFrame.set(frame)
            }
        }
        try {
            val current = host ?: transport.withLock { device.startScreenRecording(out, config) }
            val handle = object : ScreenRecording {
                override val startedAt = current.startedAt
                private var closed = false
                override fun close() {
                    synchronized(this@HarmonyOSDriver) {
                        if (closed) return
                        closed = true
                        // Complete any in-flight sample before sealing the current segment.
                        if (host != null) transport.withLock { hostRecording = null }
                        try {
                            if (host != null) current.close() else transport.withLock { current.close() }
                        } catch (error: Throwable) {
                            // The host encoder owns no system recording or remote media.
                            if (host == null) rememberRecordingFailure(error)
                            throw error
                        } finally {
                            if (recording === this) recording = null
                        }
                    }
                }
            }
            recording = handle
            if (host != null) {
                hostRecording = host
                startFrameSampler()
            }
            return handle
        } catch (error: Throwable) {
            if (host == null) rememberRecordingFailure(error)
            throw error
        }
    }

    @Synchronized
    fun startFramePreview(wantsFrame: () -> Boolean, publish: (ByteArray) -> Unit) {
        requireOpen()
        preview = FramePreview(wantsFrame, publish)
        startFrameSampler()
    }

    fun stopFramePreview() { preview = null }

    private fun startFrameSampler() {
        if (frameSampler != null) return
        val executor = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "maestro-harmonyos-screen-frames").apply { isDaemon = true }
        }
        frameSampler = executor
        executor.scheduleWithFixedDelay(::sampleFrame, 0, 500, TimeUnit.MILLISECONDS)
    }

    private fun stopFrameSampler(sampler: ScheduledExecutorService?) {
        if (sampler == null) return
        sampler.shutdown()
        if (!sampler.awaitTermination(5, TimeUnit.SECONDS)) {
            sampler.shutdownNow()
            check(sampler.awaitTermination(2, TimeUnit.SECONDS)) { "Screenshot sampling did not stop before device release." }
        }
    }

    private fun frameTimeout() = minOf(config.commandTimeout, Duration.ofSeconds(3))
    private fun isFrame(bytes: ByteArray) = bytes.size in 8..8 * 1024 * 1024 &&
        bytes.copyOf(8).contentEquals(PNG_SIGNATURE)

    private fun sampleFrame() {
        if (!opened || queryFailure != null) return
        val viewer = preview?.takeIf { it.wantsFrame() }
        val recorder = hostRecording?.takeIf { it.wantsFrame() }
        if (viewer == null && recorder == null) return
        // Explicit screenshots already went to the encoder while the transport was held.
        val saved = if (viewer == null) null else pendingFrame.getAndSet(null)
            ?.takeIf { System.nanoTime() - it.capturedAt <= 2_000_000_000 }
        val frame = saved ?: try {
            // Only an active, overdue recording may queue briefly behind foreground I/O.
            // The fair lock still serializes every command and lets waiting actions go first.
            if (!transport.tryLock(if (recorder?.sampleDue() == true) 500L else 0L, TimeUnit.MILLISECONDS)) return
            try {
                if (!opened || queryFailure != null) return
                val active = recorder?.takeIf { hostRecording === it && it.wantsFrame() }
                if (active == null && (viewer == null || preview !== viewer)) return
                if (System.nanoTime() - lastForegroundIo < 350_000_000 && active?.sampleDue() != true) return
                val bytes = try {
                    device.previewFrame(frameTimeout())
                } catch (error: Exception) {
                    rememberUnconfirmedQuery(error)
                    throw error
                }
                if (!isFrame(bytes)) return
                HarmonyOSScreenFrame(bytes).also { active?.offer(it) }
            } finally {
                transport.unlock()
            }
        } catch (_: HdcException) {
            return
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
        if (viewer != null && preview === viewer) viewer.publish(frame.bytes)
    }

    private companion object {
        val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    }

    private fun rememberRecordingFailure(error: Throwable) {
        val first = recordingFailure
        if (first == null) recordingFailure = error
        else if (first !== error && error !in first.suppressed) first.addSuppressed(error)
    }
    override fun setLocation(latitude: Double, longitude: Double): Unit = unsupported("setLocation")
    override fun setOrientation(orientation: DeviceOrientation) {
        requireOpen()
        lastHierarchy = null
        lastDeviceInfo = null
        val rotation = when (orientation) {
            DeviceOrientation.PORTRAIT -> 0
            DeviceOrientation.LANDSCAPE_LEFT -> 1
            DeviceOrientation.UPSIDE_DOWN -> 2
            DeviceOrientation.LANDSCAPE_RIGHT -> 3
        }
        query { device.setDisplayRotation(rotation, config.commandTimeout) }
    }
    override fun setProxy(host: String, port: Int): Unit = unsupported("setProxy")
    override fun resetProxy(): Unit = unsupported("resetProxy")
    override fun addMedia(mediaFiles: List<File>) {
        requireOpen()
        query { device.addMedia(mediaFiles.map(File::toPath), config.commandTimeout) }
    }
    override fun isAirplaneModeEnabled(): Boolean = unsupported("airplane mode detection")
    override fun setAirplaneMode(enabled: Boolean): Unit = unsupported("setAirplaneMode")
    override fun isDarkModeEnabled(): Boolean {
        requireOpen()
        if (!config.themeProbe) throw UnsupportedOperationException(
            "System theme assertions require the optional debug helper and ${HarmonyOSThemeProbe.SETTING}=true."
        )
        return query { HarmonyOSThemeProbe.read(config.commandTimeout, device::execute) }
    }
    override fun setDarkMode(enabled: Boolean): Unit = unsupported("setDarkMode")

    private fun input(vararg arguments: String) {
        requireOpen()
        lastHierarchy = null
        query { device.execute(listOf("uitest", "uiInput") + arguments, config.commandTimeout) }
    }

    private fun aa(arguments: List<String>, expectedSuccess: String, timeout: Duration = config.commandTimeout) {
        lastHierarchy = null
        val output = query { device.execute(arguments, timeout) }
        if (output.lineSequence().none { it.trim() == expectedSuccess }) {
            throw HarmonyOSCommandException("aa did not confirm success", output, "")
        }
    }

    private data class Screenshot(val bytes: ByteArray, val image: BufferedImage)

    private fun capture(timeout: Duration): Screenshot {
        return query {
            val bytes = device.screenshot(timeout)
            val image = decodeScreenshot(bytes)
            if ((preview != null || hostRecording != null) && isFrame(bytes)) {
                val frame = HarmonyOSScreenFrame(bytes)
                hostRecording?.offer(frame)
                if (preview != null) pendingFrame.set(frame)
            }
            Screenshot(bytes, image)
        }
    }

    private fun hierarchy(): TreeNode {
        return query { device.hierarchy(config.commandTimeout) }
    }

    private fun <T> query(action: () -> T): T = transport.withLock {
        queryFailure?.let { throw it }
        try {
            action()
        } catch (error: Exception) {
            rememberUnconfirmedQuery(error)
            throw error
        } finally {
            lastForegroundIo = System.nanoTime()
        }
    }

    // A disconnect can lose the completion proof even when HDC exits immediately.
    // Suppress follow-up queries and failure screenshots, but still let close() finish recordings.
    private fun rememberUnconfirmedQuery(error: Exception) {
        if (error is HdcTimeoutException) {
            queryFailure = error
        } else if (device is HdcHarmonyOSDevice && device.hasUnconfirmedWork()) {
            queryFailure = error as? HdcException ?: HdcException("Device command completion is unconfirmed", error)
        }
    }

    private fun decodeScreenshot(bytes: ByteArray): BufferedImage {
        if (bytes.size > 32 * 1024 * 1024) throw HdcException("Screenshot exceeds 32 MiB")
        MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            val readers = ImageIO.getImageReaders(input)
            if (!readers.hasNext()) throw HdcException("UITest screenshot is not a readable PNG")
            val reader = readers.next()
            try {
                if (!reader.formatName.equals("png", ignoreCase = true)) throw HdcException("UITest screenshot is not PNG")
                reader.input = input
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width <= 0 || height <= 0 || width.toLong() * height > 16_000_000) {
                    throw HdcException("Screenshot dimensions exceed the supported pixel limit")
                }
                return reader.read(0) ?: throw HdcException("UITest screenshot could not be decoded")
            } finally {
                reader.dispose()
            }
        }
    }

    private fun imagesEqual(first: BufferedImage, second: BufferedImage): Boolean {
        if (first.width != second.width || first.height != second.height) return false
        val width = first.width
        val height = first.height
        return first.getRGB(0, 0, width, height, null, 0, width)
            .contentEquals(second.getRGB(0, 0, width, height, null, 0, width))
    }

    private fun validatePoint(point: Point, info: DeviceInfo) {
        // UITest GetPoint/GetPoints reject zero as well as negative coordinates.
        require(point.x in 1 until info.widthGrid && point.y in 1 until info.heightGrid) {
            "UITest point (${point.x}, ${point.y}) must be positive and inside ${info.widthGrid} x ${info.heightGrid} screen"
        }
    }

    private fun deadline(timeoutMs: Long): Long {
        require(timeoutMs in 0..Duration.ofMinutes(5).toMillis()) { "Wait timeout must be between 0 and 5 minutes" }
        return System.nanoTime() + Duration.ofMillis(timeoutMs).toNanos()
    }

    private fun canSample(deadline: Long, previousNanos: Long): Boolean {
        checkInterrupted()
        // The window admits samples; it must not truncate a remote query to a few ms.
        // A final sample can overrun the window: its full command budget plus the
        // backend's bounded termination/cleanup still apply. Skip a tail that cannot fit even
        // the last observed sample, without inventing a device-specific threshold.
        return deadline - System.nanoTime() >= maxOf(1L, previousNanos)
    }

    private fun pause(deadline: Long, interval: Duration = config.pollInterval): Boolean {
        val nanos = minOf(interval.toNanos(), deadline - System.nanoTime())
        if (nanos <= 0) return false
        try {
            Thread.sleep(nanos / 1_000_000, (nanos % 1_000_000).toInt())
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        }
        return true
    }

    private fun requireOpen() {
        check(opened) { "HarmonyOS driver is not open" }
        checkInterrupted()
        queryFailure?.let { throw it }
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("HarmonyOS operation interrupted")
    }
}
