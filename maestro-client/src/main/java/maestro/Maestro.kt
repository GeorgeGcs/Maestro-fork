/*
 *
 *  Copyright (c) 2022 mobile.dev inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *
 */

package maestro

import com.github.romankh3.image.comparison.ImageComparison
import maestro.UiElement.Companion.toUiElementOrNull
import maestro.device.AppCrashReport
import maestro.device.CapturedDeviceArtifact
import maestro.device.DeviceOrientation
import maestro.drivers.CdpWebDriver
import maestro.drivers.HarmonyOSDriver
import maestro.harmonyos.driver.StepTransport
import maestro.harmonyos.driver.StepTransport.TargetCheck
import maestro.harmonyos.layout.ArkWebLoopback
import maestro.utils.MaestroTimer
import maestro.utils.ScreenshotUtils
import maestro.utils.SocketUtils
import okio.Buffer
import okio.Sink
import okio.buffer
import okio.sink
import okio.use
import org.slf4j.LoggerFactory
import java.awt.image.BufferedImage
import java.io.File
import java.time.Instant
import javax.imageio.ImageIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.system.measureTimeMillis

@Suppress("unused", "MemberVisibilityCanBePrivate")
class Maestro(
    val driver: Driver,
) : AutoCloseable {

    val deviceName: String
        get() = driver.name()

    val cachedDeviceInfo by lazy {
        LOGGER.info("Getting device info")
        val deviceInfo = driver.deviceInfo()
        LOGGER.info("Got device info: $deviceInfo")
        deviceInfo
    }

    @Deprecated("This function should be removed and its usages refactored. See issue #2031")
    suspend fun deviceInfo() = runInterruptible(Dispatchers.IO) { driver.deviceInfo() }

    suspend fun startDeviceLogCapture() = runInterruptible(Dispatchers.IO) {
        driver.startDeviceLogCapture()
    }

    suspend fun stopAndCollectDeviceLogs(outputDir: File): List<CapturedDeviceArtifact> =
        runInterruptible(Dispatchers.IO) { driver.stopAndCollectDeviceLogs(outputDir) }

    suspend fun findAppCrash(appId: String, sinceEpochMs: Long): AppCrashReport? =
        runInterruptible(Dispatchers.IO) { driver.findAppCrash(appId, sinceEpochMs) }

    suspend fun collectCrashArtifacts(appId: String?, sinceEpochMs: Long, outputDir: File): List<CapturedDeviceArtifact> =
        runInterruptible(Dispatchers.IO) { driver.collectCrashArtifacts(appId, sinceEpochMs, outputDir) }

    private var screenRecordingInProgress = false

    // A scroll/swipe can leave the app decelerating past the screen-static check, so the next tap
    // must re-stabilise the element (MA-4124). Cleared by the next tap (performTap) and by launchApp;
    // it survives other commands until then.
    private var recentScroll = false

    suspend fun launchApp(
        appId: String,
        launchArguments: Map<String, Any> = emptyMap(),
        stopIfRunning: Boolean = true
    ) = runInterruptible(Dispatchers.IO) {
        LOGGER.info("Launching app $appId")

        recentScroll = false

        if (stopIfRunning) {
            LOGGER.info("Stopping $appId app during launch")
            driver.stopApp(appId)
        }
        driver.launchApp(appId, launchArguments)
    }

    suspend fun stopApp(appId: String) = runInterruptible(Dispatchers.IO) {
        LOGGER.info("Stopping app $appId")

        driver.stopApp(appId)
    }

    suspend fun killApp(appId: String) = runInterruptible(Dispatchers.IO) {
        LOGGER.info("Killing app $appId")

        driver.killApp(appId)
    }

    suspend fun clearAppState(appId: String) = runInterruptible(Dispatchers.IO) {
        LOGGER.info("Clearing app state $appId")

        driver.clearAppState(appId)
    }

    suspend fun setPermissions(appId: String, permissions: Map<String, String>) = runInterruptible(Dispatchers.IO) {
        driver.setPermissions(appId, permissions)
    }

    suspend fun clearKeychain() = runInterruptible(Dispatchers.IO) {
        LOGGER.info("Clearing keychain")

        driver.clearKeychain()
    }

    suspend fun backPress() {
        LOGGER.info("Pressing back")

        runInterruptible(Dispatchers.IO) { driver.backPress() }
        waitForAppToSettle()
    }

    suspend fun hideKeyboard() = runInterruptible(Dispatchers.IO) {
        LOGGER.info("Hiding Keyboard")

        // iOS dismisses the keyboard with real content drags that can leave the screen decelerating.
        recentScroll = true
        driver.hideKeyboard()
    }

    suspend fun isKeyboardVisible(): Boolean = runInterruptible(Dispatchers.IO) {
        driver.isKeyboardVisible()
    }

    suspend fun swipe(
        swipeDirection: SwipeDirection? = null,
        startPoint: Point? = null,
        endPoint: Point? = null,
        startRelative: String? = null,
        endRelative: String? = null,
        duration: Long,
        waitToSettleTimeoutMs: Int? = null
    ) {
        val deviceInfo = deviceInfo()

        val gestured = swipeDirection != null ||
            (startPoint != null && endPoint != null) ||
            (startRelative != null && endRelative != null)

        runInterruptible(Dispatchers.IO) {
            when {
                swipeDirection != null -> driver.swipe(swipeDirection, duration)
                startPoint != null && endPoint != null -> driver.swipe(startPoint, endPoint, duration)
                startRelative != null && endRelative != null -> {
                    val startPoints = startRelative.replace("%", "")
                        .split(",").map { it.trim().toInt() }
                    val startX = deviceInfo.widthGrid * startPoints[0] / 100
                    val startY = deviceInfo.heightGrid * startPoints[1] / 100
                    val start = Point(startX, startY)

                    val endPoints = endRelative.replace("%", "")
                        .split(",").map { it.trim().toInt() }
                    val endX = deviceInfo.widthGrid * endPoints[0] / 100
                    val endY = deviceInfo.heightGrid * endPoints[1] / 100
                    val end = Point(endX, endY)

                    driver.swipe(start, end, duration)
                }
            }
        }

        if (gestured) recentScroll = true
        waitForAppToSettle(waitToSettleTimeoutMs = waitToSettleTimeoutMs)
    }

    suspend fun swipe(swipeDirection: SwipeDirection, uiElement: UiElement, durationMs: Long, waitToSettleTimeoutMs: Int?) {
        LOGGER.info("Swiping ${swipeDirection.name} on element: $uiElement")
        swipe(swipeDirection, uiElement.bounds.center(), durationMs, waitToSettleTimeoutMs)
    }

    suspend fun swipe(swipeDirection: SwipeDirection, startPoint: Point, durationMs: Long, waitToSettleTimeoutMs: Int?) {
        LOGGER.info("Swiping ${swipeDirection.name} from point: $startPoint")
        runInterruptible(Dispatchers.IO) { driver.swipe(startPoint, swipeDirection, durationMs) }

        recentScroll = true
        waitForAppToSettle(waitToSettleTimeoutMs = waitToSettleTimeoutMs)
    }

    suspend fun swipeFromCenter(swipeDirection: SwipeDirection, durationMs: Long, waitToSettleTimeoutMs: Int?) {
        val deviceInfo = deviceInfo()

        LOGGER.info("Swiping ${swipeDirection.name} from center")
        val center = Point(x = deviceInfo.widthGrid / 2, y = deviceInfo.heightGrid / 2)
        runInterruptible(Dispatchers.IO) { driver.swipe(center, swipeDirection, durationMs) }
        recentScroll = true
        waitForAppToSettle(waitToSettleTimeoutMs = waitToSettleTimeoutMs)
    }

    suspend fun scrollVertical() {
        LOGGER.info("Scrolling vertically")

        runInterruptible(Dispatchers.IO) { driver.scrollVertical() }
        recentScroll = true
        waitForAppToSettle()
    }

    /** Keep the checked forward local to this CSS step, including lookups dispatched to IO threads. */
    suspend fun <T> withCssTapScope(selector: String?, action: suspend () -> T): T {
        if (selector == null || driver !is HarmonyOSDriver) return action()
        return withContext(ArkWebLoopback.cssTapScope.asContextElement(Any())) { action() }
    }

    suspend fun tap(
        element: UiElement,
        initialHierarchy: ViewHierarchy,
        retryIfNoChange: Boolean = false,
        waitUntilVisible: Boolean = false,
        longPress: Boolean = false,
        appId: String? = null,
        tapRepeat: TapRepeat? = null,
        waitToSettleTimeoutMs: Int? = null,
        cssSelector: String? = null,
        relativeTapPoint: Point? = null,
        previousHierarchy: ViewHierarchy? = null,
        onHarmonySettled: ((ViewHierarchy) -> Unit)? = null,
    ) {
        LOGGER.info("Tapping on element: ${tapRepeat ?: ""} $element")

        val checkedTap: ((Point, Boolean, Boolean) -> Unit)? = if (cssSelector != null && driver is maestro.drivers.HarmonyOSDriver) {
            val nodeId = checkNotNull(element.treeNode.attributes["arkweb-node-id"]) {
                "Cannot verify the ArkWeb target for CSS selector $cssSelector."
            }
            fun(point: Point, hold: Boolean, doubleTap: Boolean) {
                driver.tapArkWebTarget(cssSelector, nodeId, point, hold, doubleTap)
            }
        } else null
        if (relativeTapPoint != null) {
            performTap(relativeTapPoint.x, relativeTapPoint.y, retryIfNoChange, longPress,
                tapRepeat = tapRepeat, waitToSettleTimeoutMs = waitToSettleTimeoutMs, checkedTap = checkedTap)
            return
        }

        val (hierarchyBeforeTap, refreshedElement) = StepTransport.measure(StepTransport.Phase.CONFIRM) {
            var settleFrom = initialHierarchy
            val confirmedTarget = if (driver is maestro.drivers.HarmonyOSDriver &&
                !retryIfNoChange && !waitUntilVisible && !longPress && tapRepeat == null && waitToSettleTimeoutMs == null &&
                hasHarmonyTargetIdentity(element.treeNode) && harmonyHit(initialHierarchy, element) != null &&
                driver.hasRecentHierarchy(initialHierarchy)
            ) {
                // The selector was just resolved on the device. An adjacent read can be the
                // *earlier* of the two observations, never the one supplying tap coordinates.
                val confirmed = previousHierarchy?.let { unchangedHarmonyTarget(element.treeNode, it, initialHierarchy) }
                if (confirmed != null) {
                    initialHierarchy to confirmed
                } else {
                    val delayMs = if (onHarmonySettled != null && !recentScroll && cssSelector == null)
                        driver.confirmationDelayMs(ELEMENT_STABILITY_POLL_INTERVAL_MS, initialHierarchy)
                    else ELEMENT_STABILITY_POLL_INTERVAL_MS
                    delay(delayMs)
                    val freshHierarchy = viewHierarchy()
                    settleFrom = freshHierarchy
                    unchangedHarmonyTarget(element.treeNode, initialHierarchy, freshHierarchy)
                        ?.let { freshHierarchy to it }
                }
            } else null
            val settledHierarchy = if (confirmedTarget == null) waitForAppToSettle(settleFrom, appId, waitToSettleTimeoutMs)
                else null

            // Scroll momentum is the one motion that routinely outlives a null settle, so re-stabilise
            // only after a scroll (MA-4124); otherwise trust the hierarchy we have (MA-4135).
            if (confirmedTarget != null) {
                LOGGER.info(
                    if (recentScroll) "Tap aimed via confirmed HarmonyOS scroll target"
                    else "Tap aimed via confirmed HarmonyOS target"
                )
                confirmedTarget
            } else if (settledHierarchy == null && recentScroll) {
                LOGGER.info("Tap aimed via stabilised hierarchy (null settle after a scroll)")
                refreshElementUntilStable(element, initialHierarchy)
            } else {
                LOGGER.info(
                    if (settledHierarchy != null) "Tap aimed via settled hierarchy"
                    else "Tap aimed via trusted pre-wait hierarchy (null settle, no recent scroll)"
                )
                val hierarchy = settledHierarchy ?: initialHierarchy
                hierarchy to hierarchy.refreshElement(element.treeNode)?.toUiElementOrNull()
            }
        }

        val center = (refreshedElement ?: element)
            .bounds
            .center()
        if (onHarmonySettled != null) StepTransport.active()?.watchFirstLayout()
        val settled = performTap(
            x = center.x,
            y = center.y,
            retryIfNoChange = retryIfNoChange,
            longPress = longPress,
            initialHierarchy = hierarchyBeforeTap,
            tapRepeat = tapRepeat,
            waitToSettleTimeoutMs = waitToSettleTimeoutMs,
            checkedTap = checkedTap,
        )

        if (driver is HarmonyOSDriver && onHarmonySettled != null && settled != null) {
            driver.visibleHierarchy(settled)?.let(onHarmonySettled)
        }

        if (waitUntilVisible) {
            val hierarchyAfterTap = viewHierarchy()

            if (hierarchyBeforeTap == hierarchyAfterTap
                && !hierarchyAfterTap.isVisible(element.treeNode)
            ) {
                LOGGER.info("Still no change in hierarchy. Wait until element is visible and try again.")

                val hierarchy = waitUntilVisible(element)

                tap(
                    element = element,
                    initialHierarchy = hierarchy,
                    retryIfNoChange = false,
                    waitUntilVisible = false,
                    longPress = longPress,
                    tapRepeat = tapRepeat,
                    cssSelector = cssSelector,
                )
            }
        }
    }

    /**
     * Re-resolves [element]'s position from fresh view-hierarchy fetches until its bounds are
     * unchanged between two consecutive fetches, falling back to the last known position if
     * they never stabilise within [ELEMENT_STABILITY_TIMEOUT_MS].
     *
     * Used when the driver cannot confirm that the screen has settled: the iOS screen-static
     * check can pass while a scroll view is still slowly decelerating, so a tap aimed with a
     * hierarchy captured during that deceleration lands where the element used to be (MA-4124).
     * For the same reason the pre-wait [initialHierarchy] is never used for the stability
     * comparison: only two consecutive fresh fetches count as stable.
     */
    private suspend fun refreshElementUntilStable(
        element: UiElement,
        initialHierarchy: ViewHierarchy,
    ): Pair<ViewHierarchy, UiElement?> {
        var lastHierarchy = initialHierarchy
        var lastElement: UiElement? = null
        val deadline = System.nanoTime() + ELEMENT_STABILITY_TIMEOUT_MS * 1_000_000

        while (System.nanoTime() < deadline) {
            val freshHierarchy = try {
                viewHierarchy()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LOGGER.warn("Failed to fetch view hierarchy while waiting for element to settle. Retrying.", e)
                delay(ELEMENT_STABILITY_POLL_INTERVAL_MS)
                continue
            }
            val freshElement = freshHierarchy.refreshElement(element.treeNode)?.toUiElementOrNull()

            when {
                freshElement == null ->
                    LOGGER.info("Element is not present in the fresh hierarchy. Waiting for it to reappear.")
                freshElement.bounds == lastElement?.bounds ->
                    return freshHierarchy to freshElement
                else -> {
                    LOGGER.info(
                        "Element is still moving (${lastElement?.bounds} -> ${freshElement.bounds}). " +
                            "Waiting for its position to settle."
                    )
                    lastHierarchy = freshHierarchy
                    lastElement = freshElement
                }
            }

            delay(ELEMENT_STABILITY_POLL_INTERVAL_MS)
        }

        LOGGER.warn(
            "Element position did not stabilise within ${ELEMENT_STABILITY_TIMEOUT_MS}ms. " +
                "Tapping last known position ${lastElement?.bounds}"
        )
        return lastHierarchy to lastElement
    }

    suspend fun tapOnRelative(
        percentX: Int,
        percentY: Int,
        retryIfNoChange: Boolean = false,
        longPress: Boolean = false,
        tapRepeat: TapRepeat? = null,
        waitToSettleTimeoutMs: Int? = null
    ) {
        val deviceInfo = runInterruptible(Dispatchers.IO) { driver.deviceInfo() }
        val x = deviceInfo.widthGrid * percentX / 100
        val y = deviceInfo.heightGrid * percentY / 100
        tap(
            x = x,
            y = y,
            retryIfNoChange = retryIfNoChange,
            longPress = longPress,
            tapRepeat = tapRepeat,
            waitToSettleTimeoutMs = waitToSettleTimeoutMs
        )
    }

    suspend fun tap(
        x: Int,
        y: Int,
        retryIfNoChange: Boolean = false,
        longPress: Boolean = false,
        tapRepeat: TapRepeat? = null,
        waitToSettleTimeoutMs: Int? = null
    ) {
        performTap(
            x = x,
            y = y,
            retryIfNoChange = retryIfNoChange,
            longPress = longPress,
            tapRepeat = tapRepeat,
            waitToSettleTimeoutMs = waitToSettleTimeoutMs
        )
    }

    private suspend fun getNumberOfRetries(retryIfNoChange: Boolean): Int {
        return if (retryIfNoChange) 2 else 1
    }

    private suspend fun performTap(
        x: Int,
        y: Int,
        retryIfNoChange: Boolean = false,
        longPress: Boolean = false,
        initialHierarchy: ViewHierarchy? = null,
        tapRepeat: TapRepeat? = null,
        waitToSettleTimeoutMs: Int? = null,
        checkedTap: ((Point, Boolean, Boolean) -> Unit)? = null,
    ): ViewHierarchy? {
        recentScroll = false // consume the scroll hint (MA-4135)

        val point = Point(x, y)
        var dispatched = false
        val dispatch: suspend () -> Unit = {
            if (dispatched && retryIfNoChange && driver is maestro.drivers.HarmonyOSDriver) {
                maestro.harmonyos.driver.StepTransport.active()?.record("tap=retry reason=no_change")
            }
            dispatched = true
            val doubleTap = driver is maestro.drivers.HarmonyOSDriver && !longPress &&
                tapRepeat?.isDoubleTapGesture == true && tapRepeat.repeat == 2
            val repeats = if (longPress || doubleTap) 1 else tapRepeat?.repeat ?: 1
            repeat(repeats) {
                val duration = measureTimeMillis {
                    runInterruptible(Dispatchers.IO) {
                        when {
                            checkedTap != null -> checkedTap(point, longPress, doubleTap)
                            doubleTap -> driver.doubleTap(point)
                            longPress -> driver.longPress(point)
                            else -> driver.tap(point)
                        }
                    }
                }
                if (repeats > 1 && tapRepeat != null) delay((tapRepeat.delay - duration).coerceAtLeast(0))
            }
        }

        if (driver is maestro.drivers.HarmonyOSDriver && !retryIfNoChange) {
            return hierarchyBasedTap(x, y, false, initialHierarchy, waitToSettleTimeoutMs, dispatch)
        }

        val capabilities = runInterruptible(Dispatchers.IO) { driver.capabilities() }

        if (Capability.FAST_HIERARCHY in capabilities) {
            hierarchyBasedTap(x, y, retryIfNoChange, initialHierarchy, waitToSettleTimeoutMs, dispatch)
        } else {
            screenshotBasedTap(x, y, retryIfNoChange, initialHierarchy, waitToSettleTimeoutMs, dispatch)
        }
        return null
    }

    private suspend fun afterTap(timeout: Int?): ViewHierarchy? =
        StepTransport.measure(StepTransport.Phase.SETTLE) { waitForAppToSettle(waitToSettleTimeoutMs = timeout) }

    private suspend fun hierarchyBasedTap(
        x: Int,
        y: Int,
        retryIfNoChange: Boolean = false,
        initialHierarchy: ViewHierarchy? = null,
        waitToSettleTimeoutMs: Int? = null,
        dispatch: suspend () -> Unit,
    ): ViewHierarchy? {
        LOGGER.info("Tapping at ($x, $y) using hierarchy based logic for wait")

        val hierarchyBeforeTap = if (retryIfNoChange) initialHierarchy ?: viewHierarchy() else null

        val retries = getNumberOfRetries(retryIfNoChange)
        repeat(retries) {
            dispatch()
            val hierarchyAfterTap = afterTap(waitToSettleTimeoutMs)

            if (hierarchyAfterTap == null || hierarchyBeforeTap != hierarchyAfterTap) {
                LOGGER.info("Something has changed in the UI judging by view hierarchy. Proceed.")
                return hierarchyAfterTap
            }
        }
        return null
    }

    private suspend fun screenshotBasedTap(
        x: Int,
        y: Int,
        retryIfNoChange: Boolean = false,
        initialHierarchy: ViewHierarchy? = null,
        waitToSettleTimeoutMs: Int? = null,
        dispatch: suspend () -> Unit,
    ) {
        LOGGER.info("Try tapping at ($x, $y) using hierarchy based logic for wait")

        val hierarchyBeforeTap = initialHierarchy ?: viewHierarchy()
        val screenshotBeforeTap: BufferedImage? = runInterruptible(Dispatchers.IO) { ScreenshotUtils.tryTakingScreenshot(driver) }

        val retries = getNumberOfRetries(retryIfNoChange)
        repeat(retries) {
            dispatch()
            val hierarchyAfterTap = afterTap(waitToSettleTimeoutMs)

            if (hierarchyBeforeTap != hierarchyAfterTap) {
                LOGGER.info("Something have changed in the UI judging by view hierarchy. Proceed.")
                return
            }

            LOGGER.info("Tapping at ($x, $y) using screenshot based logic for wait")

            val screenshotAfterTap: BufferedImage? = runInterruptible(Dispatchers.IO) { ScreenshotUtils.tryTakingScreenshot(driver) }
            if (screenshotBeforeTap != null &&
                screenshotAfterTap != null &&
                screenshotBeforeTap.width == screenshotAfterTap.width &&
                screenshotBeforeTap.height == screenshotAfterTap.height
            ) {
                val imageDiff = ImageComparison(
                    screenshotBeforeTap,
                    screenshotAfterTap
                ).compareImages().differencePercent

                if (imageDiff > SCREENSHOT_DIFF_THRESHOLD) {
                    LOGGER.info("Something have changed in the UI judging by screenshot (d=$imageDiff). Proceed.")
                    return
                } else {
                    LOGGER.info("Screenshots are not different enough (d=$imageDiff)")
                }
            } else {
                LOGGER.info("Skipping screenshot comparison")
            }

            LOGGER.info("Nothing changed in the UI.")
        }
    }

    private suspend fun waitUntilVisible(element: UiElement): ViewHierarchy {
        var hierarchy = ViewHierarchy(TreeNode())
        repeat(10) {
            yield() // cooperative cancellation checkpoint
            hierarchy = viewHierarchy()
            if (hierarchy.isVisible(element.treeNode)) {
                LOGGER.info("Element became visible.")
                return hierarchy
            }
            LOGGER.info("Element is not visible yet. Waiting.")
            delay(1000)
        }
        return hierarchy
    }

    /** Observation only. A match never shortens the normal two-sample settlement. */
    fun compareTapTarget(first: TreeNode, settled: ViewHierarchy, filter: ElementFilter): TargetCheck {
        val device = driver as? HarmonyOSDriver ?: return TargetCheck.UNKNOWN
        val early = device.visibleHierarchy(ViewHierarchy(first)) ?: return TargetCheck.UNKNOWN
        val initial = filter(early.aggregate())
        if (initial.isEmpty()) return TargetCheck.FIRST_MISSING
        val target = initial.singleOrNull() ?: return TargetCheck.FIRST_AMBIGUOUS
        val later = filter(settled.aggregate())
        if (later.isEmpty()) return TargetCheck.FINAL_MISSING
        val latest = later.singleOrNull() ?: return TargetCheck.FINAL_AMBIGUOUS
        if (!hasHarmonyTargetIdentity(target) || !hasHarmonyTargetIdentity(latest)) return TargetCheck.UNKNOWN
        return if (unchangedHarmonyTarget(target, early, settled)?.treeNode === latest) TargetCheck.SAME
        else TargetCheck.CHANGED
    }

    suspend fun pressKey(code: KeyCode, waitForAppToSettle: Boolean = true) {
        LOGGER.info("Pressing key $code")

        runInterruptible(Dispatchers.IO) { driver.pressKey(code) }

        if (waitForAppToSettle) {
            waitForAppToSettle()
        }
    }

    suspend fun viewHierarchy(excludeKeyboardElements: Boolean = false): ViewHierarchy = runInterruptible(Dispatchers.IO) {
        currentHierarchy(excludeKeyboardElements)
    }

    private fun currentHierarchy(excludeKeyboardElements: Boolean): ViewHierarchy {
        if (driver is HarmonyOSDriver && !excludeKeyboardElements) {
            driver.readVisibleLayout()?.let { return it }
        }
        return ViewHierarchy.from(driver, excludeKeyboardElements)
    }

    suspend fun findElementWithTimeout(
        timeoutMs: Long,
        filter: ElementFilter,
        initialHierarchy: ViewHierarchy? = null
    ): FindElementResult? {
        var hierarchy = initialHierarchy ?: ViewHierarchy(TreeNode())

        val found = MaestroTimer.withTimeoutSuspend(timeoutMs) {
            hierarchy = initialHierarchy ?: runInterruptible(Dispatchers.IO) {
                currentHierarchy(false)
            }
            filter(hierarchy.aggregate()).firstOrNull()
        }

        val uiElement = found?.toUiElementOrNull() ?: return null
        if (initialHierarchy != null) {
            hierarchy = ViewHierarchy(uiElement.treeNode)
        }
        return FindElementResult(uiElement, hierarchy)
    }

    suspend fun findElementsByOnDeviceQuery(
        timeoutMs: Long,
        query: OnDeviceElementQuery,
        hierarchyNodes: List<TreeNode> = emptyList(),
    ): OnDeviceElementQueryResult? {
        suspend fun queryOnce(): OnDeviceElementQueryResult? {
            val result = runInterruptible(Dispatchers.IO) {
                val elements = when (val currentDriver = driver) {
                    is maestro.drivers.HarmonyOSDriver -> currentDriver.queryOnDeviceElements(query, hierarchyNodes)
                    else -> currentDriver.queryOnDeviceElements(query)
                }
                OnDeviceElementQueryResult(
                    elements = elements.mapNotNull { it.toUiElementOrNull() },
                )
            }
            return result.takeIf { it.elements.isNotEmpty() }
        }
        // HarmonyOS queries the verified WebView alongside each fresh hierarchy.
        // Let the enclosing element lookup poll, so a no-match uses one DOM request.
        if (driver is maestro.drivers.HarmonyOSDriver) return queryOnce()
        return MaestroTimer.withTimeoutSuspend(timeoutMs) { queryOnce() }
    }

    suspend fun allElementsMatching(filter: ElementFilter): List<TreeNode> {
        return filter(viewHierarchy().aggregate())
    }

    suspend fun waitForAppToSettle(
        initialHierarchy: ViewHierarchy? = null,
        appId: String? = null,
        waitToSettleTimeoutMs: Int? = null
    ): ViewHierarchy? = runInterruptible(Dispatchers.IO) {
        driver.waitForAppToSettle(initialHierarchy, appId, waitToSettleTimeoutMs)
    }

    suspend fun inputText(text: String) {
        LOGGER.info("Inputting text: $text")

        runInterruptible(Dispatchers.IO) { driver.inputText(text) }
        waitForAppToSettle()
    }

    suspend fun openLink(link: String, appId: String?, autoVerify: Boolean, browser: Boolean) {
        LOGGER.info("Opening link $link for app: $appId with autoVerify config as $autoVerify")

        runInterruptible(Dispatchers.IO) { driver.openLink(link, appId, autoVerify, browser) }
        waitForAppToSettle()
    }

    suspend fun addMedia(fileNames: List<String>) = runInterruptible(Dispatchers.IO) {
        val mediaFiles = fileNames.map { File(it) }
        driver.addMedia(mediaFiles)
    }

    override fun close() {
        driver.close()
    }

    @Deprecated("Use takeScreenshot(Sink, Boolean) instead")
    suspend fun takeScreenshot(outFile: File, compressed: Boolean) = runInterruptible(Dispatchers.IO) {
        LOGGER.info("Taking screenshot to a file: $outFile")

        val absoluteOutFile = outFile.absoluteFile

        if (absoluteOutFile.parentFile.exists() || absoluteOutFile.parentFile.mkdirs()) {
            outFile
                .sink()
                .buffer()
                .use {
                    ScreenshotUtils.takeScreenshot(it, compressed, driver)
                }
        } else {
            throw MaestroException.DestinationIsNotWritable(
                "Failed to create directory for screenshot: ${absoluteOutFile.parentFile}"
            )
        }
    }

    suspend fun takeScreenshot(sink: Sink, compressed: Boolean, bounds: Bounds? = null) {
        if (bounds == null) {
            LOGGER.info("Taking screenshot")
            runInterruptible(Dispatchers.IO) {
                sink
                    .buffer()
                    .use {
                        ScreenshotUtils.takeScreenshot(it, compressed, driver)
                    }
            }
        } else {
            LOGGER.info("Taking screenshot (cropped to bounds)")
            val (x, y, width, height) = bounds

            val originalImage = runInterruptible(Dispatchers.IO) {
                Buffer().apply {
                    ScreenshotUtils.takeScreenshot(this, compressed, driver)
                }.let { buffer ->
                    buffer.inputStream().use { ImageIO.read(it) }
                }
            }

            val info = cachedDeviceInfo
            val scale = if (info.heightGrid > 0) {
                info.heightPixels.toDouble() / info.heightGrid
            } else {
                1.0
            }
            val startX = (x * scale).toInt().coerceIn(0, originalImage.width)
            val startY = (y * scale).toInt().coerceIn(0, originalImage.height)
            val cropWidthPx = (width * scale).toInt()
                .coerceIn(0, originalImage.width - startX)
            val cropHeightPx = (height * scale).toInt()
                .coerceIn(0, originalImage.height - startY)

            if (cropWidthPx <= 0 || cropHeightPx <= 0) {
                throw MaestroException.AssertionFailure(
                    message = "Cannot crop screenshot: invalid dimensions (width: $cropWidthPx, height: $cropHeightPx).",
                    hierarchyRoot = viewHierarchy(excludeKeyboardElements = false).root,
                    debugMessage = "Bounds (grid units) x=$x, y=$y, width=$width, height=$height with scale=$scale produced non-positive crop size."
                )
            }

            val croppedImage = originalImage.getSubimage(
                startX, startY, cropWidthPx, cropHeightPx
            )

            sink
                .buffer()
                .use {
                    ImageIO.write(croppedImage, "png", it.outputStream())
                }
        }
    }

    /* Starts recording the screen into [out]. Returns null, and writes nothing, when a recording is already in progress on this instance. */
    suspend fun startScreenRecording(out: Sink): ScreenRecording? {
        LOGGER.info("Starting screen recording")

        if (screenRecordingInProgress) {
            LOGGER.info("Screen recording not started: Already in progress")
            return null
        }
        screenRecordingInProgress = true

        LOGGER.info("Starting screen recording")
        val screenRecording = try {
            runInterruptible(Dispatchers.IO) { driver.startScreenRecording(out) }
        } catch (e: Exception) {
            screenRecordingInProgress = false
            throw e
        }
        val startTimestamp = System.currentTimeMillis()
        return object : ScreenRecording {
            override val startedAt: Instant = screenRecording.startedAt

            override fun close() {
                LOGGER.info("Stopping screen recording")
                // Ensure minimum screen recording duration of 3 seconds.
                // This addresses an edge case where the launch command completes too quickly.
                val durationPadding = 3000 - (System.currentTimeMillis() - startTimestamp)
                if (durationPadding > 0) {
                    Thread.sleep(durationPadding)
                }
                try {
                    screenRecording.close()
                } finally {
                    // A stop that fails must not wedge every later recording on this instance.
                    screenRecordingInProgress = false
                }
            }
        }
    }

    suspend fun setLocation(latitude: String, longitude: String) = runInterruptible(Dispatchers.IO) {
        LOGGER.info("Setting location: ($latitude, $longitude)")

        driver.setLocation(latitude.toDouble(), longitude.toDouble())
    }

    suspend fun setOrientation(orientation: DeviceOrientation, waitForAppToSettle: Boolean = true) {
        LOGGER.info("Setting orientation: $orientation")

        runInterruptible(Dispatchers.IO) { driver.setOrientation(orientation) }

        if (waitForAppToSettle) {
            waitForAppToSettle()
        }
    }

    suspend fun eraseText(charactersToErase: Int) = runInterruptible(Dispatchers.IO) {
        LOGGER.info("Erasing $charactersToErase characters")

        driver.eraseText(charactersToErase)
    }

    suspend fun waitForAnimationToEnd(timeout: String?) = runInterruptible(Dispatchers.IO) {
        @Suppress("NAME_SHADOWING")
        val timeout = timeout?.toLong() ?: ANIMATION_TIMEOUT_MS
        LOGGER.info("Waiting for animation to end with timeout $timeout")

        ScreenshotUtils.waitUntilScreenIsStatic(timeout, SCREENSHOT_DIFF_THRESHOLD, driver)
    }

    suspend fun setProxy(
        host: String = SocketUtils.localIp(),
        port: Int
    ) = runInterruptible(Dispatchers.IO) {
        LOGGER.info("Setting proxy: $host:$port")

        driver.setProxy(host, port)
    }

    suspend fun resetProxy() = runInterruptible(Dispatchers.IO) {
        LOGGER.info("Resetting proxy")

        driver.resetProxy()
    }

    suspend fun isShutDown(): Boolean = runInterruptible(Dispatchers.IO) {
        driver.isShutdown()
    }

    suspend fun isAirplaneModeEnabled(): Boolean = runInterruptible(Dispatchers.IO) {
        driver.isAirplaneModeEnabled()
    }

    suspend fun setAirplaneModeState(enabled: Boolean) = runInterruptible(Dispatchers.IO) {
        driver.setAirplaneMode(enabled)
    }

    suspend fun isDarkModeEnabled(): Boolean = runInterruptible(Dispatchers.IO) {
        driver.isDarkModeEnabled()
    }

    suspend fun setDarkModeState(enabled: Boolean) = runInterruptible(Dispatchers.IO) {
        driver.setDarkMode(enabled)
    }

    suspend fun setAndroidChromeDevToolsEnabled(enabled: Boolean) = runInterruptible(Dispatchers.IO) {
        driver.setAndroidChromeDevToolsEnabled(enabled)
    }

    companion object {

        private val LOGGER = LoggerFactory.getLogger(Maestro::class.java)

        private const val SCREENSHOT_DIFF_THRESHOLD = 0.005 // 0.5%
        private const val ANIMATION_TIMEOUT_MS: Long = 15000
        // Mirrors IOSDriver.SCREEN_SETTLE_TIMEOUT_MS (3000ms): the element-stability wait
        // stands in for the settle confirmation the iOS driver could not give, so keep the
        // two budgets aligned when tuning either.
        private fun hasHarmonyTargetIdentity(node: TreeNode) =
            !node.attributes["hostWindowId"].isNullOrBlank() && !node.attributes["accessibilityId"].isNullOrBlank()

        private fun harmonyHit(hierarchy: ViewHierarchy, element: UiElement): TreeNode? {
            if (element.treeNode.enabled != true) return null
            val center = element.bounds.center()
            val hit = hierarchy.getElementAt(hierarchy.root, center.x, center.y) ?: return null
            // A named container can be hit through an icon or label inside the same window.
            return hit.takeIf {
                it.enabled != false && it.attributes["hostWindowId"] == element.treeNode.attributes["hostWindowId"] &&
                    element.treeNode.aggregate().any { node -> node === it }
            }
        }

        internal fun unchangedHarmonyTarget(
            target: TreeNode,
            before: ViewHierarchy,
            after: ViewHierarchy,
        ): UiElement? {
            if (!hasHarmonyTargetIdentity(target)) return null
            val window = target.attributes["hostWindowId"]
            val id = target.attributes["accessibilityId"]
            val beforeNodes = before.aggregate()
            val afterNodes = after.aggregate()
            fun windows(nodes: List<TreeNode>) = nodes.mapNotNull { it.attributes["hostWindowId"] }.distinct()
            if (windows(beforeNodes) != windows(afterNodes)) return null

            fun findTarget(nodes: List<TreeNode>) = nodes.singleOrNull {
                it.attributes["hostWindowId"] == window && it.attributes["accessibilityId"] == id
            }?.takeIf { it.attributes == target.attributes }?.toUiElementOrNull()

            val initial = findTarget(beforeNodes) ?: return null
            val latest = findTarget(afterNodes) ?: return null
            val initialHit = harmonyHit(before, initial) ?: return null
            val latestHit = harmonyHit(after, latest) ?: return null
            return latest.takeIf { initialHit.attributes == latestHit.attributes }
        }

        private const val ELEMENT_STABILITY_TIMEOUT_MS: Long = 3000
        private const val ELEMENT_STABILITY_POLL_INTERVAL_MS: Long = 100

        fun ios(driver: Driver, openDriver: Boolean = true): Maestro {
            if (openDriver) {
                driver.open()
            }
            return Maestro(driver)
        }

        fun android(driver: Driver, openDriver: Boolean = true): Maestro {
            if (openDriver) {
                driver.open()
            }
            return Maestro(driver)
        }

        fun web(
            isStudio: Boolean,
            isHeadless: Boolean,
            screenSize: String?,
        ): Maestro {
            // Check that JRE is at least 11
            val version = System.getProperty("java.version")
            if (version.startsWith("1.")) {
                val majorVersion = version.substring(2, 3).toInt()
                if (majorVersion < 11) {
                    throw MaestroException.UnsupportedJavaVersion(
                        "Maestro Web requires Java 11 or later. Current version: $version"
                    )
                }
            }

            val driver = CdpWebDriver(
                isStudio = isStudio,
                isHeadless = isHeadless,
                screenSize = screenSize,
            )
            driver.open()
            return Maestro(driver)
        }
    }
}
