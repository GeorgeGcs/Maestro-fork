package maestro.harmonyos.driver

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import maestro.Filters
import maestro.KeyCode
import maestro.Maestro
import maestro.Point
import maestro.ScreenRecording
import maestro.SwipeDirection
import maestro.TreeNode
import maestro.UiElement.Companion.toUiElement
import maestro.ViewHierarchy
import maestro.device.Platform
import maestro.drivers.HarmonyOSDriver
import maestro.harmonyos.hdc.HdcException
import maestro.harmonyos.hdc.HdcTimeoutException
import maestro.harmonyos.layout.ArkWebLoopback
import okio.Buffer
import okio.Sink
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.Instant
import javax.imageio.ImageIO

class HarmonyOSDriverTest {
    @Test fun `CSS tap scope follows IO lookups and ends on cancellation`() = runBlocking {
        val device = Device()
        val driver = driver(device)
        val maestro = Maestro(driver)
        val scope = ArkWebLoopback.cssTapScope
        driver.open()
        val first = maestro.withCssTapScope(".action") {
            val step = checkNotNull(scope.get())
            assertThat(withContext(Dispatchers.IO) { scope.get() }).isSameInstanceAs(step)
            device.onCssQuery = {
                assertThat(scope.get()).isSameInstanceAs(step)
                emptyList()
            }
            Filters.css(maestro, ".action")(emptyList())
            step
        }
        try {
            maestro.withCssTapScope(".action") {
                assertThat(checkNotNull(scope.get())).isNotSameInstanceAs(first)
                throw CancellationException("stop this step")
            }
        } catch (_: CancellationException) {
            assertThat(scope.get()).isNull()
        }
        maestro.withCssTapScope(null) { assertThat(scope.get()).isNull() }
        driver.close()
    }

    @Test fun `nested CSS filters share the full poll layout and never carry a match into another poll`() = runBlocking {
        val device = Device()
        val driver = driver(device)
        val maestro = Maestro(driver)
        val queries = Filters.OnDeviceQueries(maestro)
        val filter = Filters.css(queries, ".action")
        val marker = TreeNode(mutableMapOf("bounds" to "[0,0][8,8]"))
        val target = TreeNode(mutableMapOf("bounds" to "[12,20][22,30]"), children = listOf(marker))
        val hierarchy = listOf(marker, target)
        var calls = 0
        driver.open()
        try {
            driver.contentDescriptor(false)
            maestro.withCssTapScope(".action") {
                val step = checkNotNull(ArkWebLoopback.cssTapScope.get())
                device.onCssQuery = { nodes ->
                    assertThat(ArkWebLoopback.cssTapScope.get()).isSameInstanceAs(step)
                    assertThat(nodes).isSameInstanceAs(hierarchy)
                    if (++calls == 1) listOf(target.copy(children = emptyList())) else emptyList()
                }
                queries.evaluating(hierarchy) {
                    assertThat(filter(listOf(marker))).isEmpty()
                    queries.evaluating(listOf(target)) {
                        assertThat(filter(listOf(target))).containsExactly(target)
                    }
                }
                assertThat(calls).isEqualTo(1)
                queries.evaluating(hierarchy) {
                    assertThat(filter(hierarchy)).isEmpty()
                    assertThat(filter(hierarchy)).isEmpty()
                }
                assertThat(calls).isEqualTo(2)
            }
            assertThat(ArkWebLoopback.cssTapScope.get()).isNull()
        } finally {
            driver.close()
        }
    }

    @Test
    fun `native double tap keeps an explicit repeat on its own schedule`() = runBlocking {
        val device = Device()
        val driver = driver(device)
        val gesture = maestro.TapRepeat(2, 100, isDoubleTapGesture = true)
        val repeat = maestro.TapRepeat(2, 100)
        driver.open()
        try {
            val app = Maestro(driver)
            app.tap(14, 14, tapRepeat = gesture)
            app.tap(14, 14, tapRepeat = repeat)
            app.tap(14, 14, longPress = true, tapRepeat = gesture)
            assertThat(device.commands.map { it[2] }).containsExactly("doubleClick", "click", "click", "longClick").inOrder()
        } finally {
            driver.close()
        }
    }

    @Test fun `native CSS double tap requires a fresh hit test and never falls back on overlay`() {
        val device = Device()
        val driver = driver(device)
        val node = TreeNode(mutableMapOf("arkweb-node-id" to "doc-7", "bounds" to "[0,0][20,20]"))
        var checks = 0
        device.cssHit = { _, _, _ -> if (++checks == 2) error("overlay") }
        driver.open()
        try {
            fun tap() = runBlocking {
                Maestro(driver).tap(node.toUiElement(), ViewHierarchy(node), cssSelector = ".action",
                    relativeTapPoint = Point(9, 16), tapRepeat = maestro.TapRepeat(2, 100, isDoubleTapGesture = true))
            }
            tap()
            assertThrows(IllegalStateException::class.java) { tap() }
            assertThat(checks).isEqualTo(2)
            assertThat(device.commands).containsExactly(listOf("uitest", "uiInput", "doubleClick", "9", "16"))
        } finally {
            driver.close()
        }
    }

    @Test fun `CSS repeat checks the original target before each physical dispatch`() {
        val device = Device()
        val driver = driver(device)
        val point = Point(9, 16)
        val node = TreeNode(mutableMapOf("arkweb-node-id" to "doc-7", "bounds" to "[0,0][20,20]"))
        var checks = 0
        device.cssHit = { selector, nodeId, actual ->
            assertThat(selector).isEqualTo(".action")
            assertThat(nodeId).isEqualTo("doc-7")
            assertThat(actual).isEqualTo(point)
            if (++checks == 2) error("blocked by dialog")
        }
        driver.open()
        try {
            val failure = assertThrows(IllegalStateException::class.java) {
                runBlocking { Maestro(driver).tap(node.toUiElement(), ViewHierarchy(node), cssSelector = ".action",
                    relativeTapPoint = point, tapRepeat = maestro.TapRepeat(2, 0)) }
            }
            assertThat(failure.message).contains("blocked by dialog")
            assertThat(checks).isEqualTo(2)
            assertThat(device.commands).containsExactly(listOf("uitest", "uiInput", "click", "9", "16"))
        } finally {
            driver.close()
        }
    }

    @Test fun `tap target must remain unique visible enabled and in the same window`() {
        val child = TreeNode(mutableMapOf("hostWindowId" to "1", "bounds" to "[5,5][15,15]"))
        val target = TreeNode(mutableMapOf(
            "hostWindowId" to "1", "accessibilityId" to "7", "bounds" to "[0,0][20,20]",
        ), children = listOf(child), enabled = true)
        fun snapshot(vararg children: TreeNode) = ViewHierarchy(TreeNode(children = children.toList()))
        val before = snapshot(target)
        val after = snapshot(TreeNode(mutableMapOf("bounds" to "[40,40][60,60]")), target)
        assertThat(Maestro.unchangedHarmonyTarget(target, before, after)?.treeNode).isEqualTo(target)

        val moved = target.copy(attributes = (target.attributes + ("bounds" to "[20,20][40,40]")).toMutableMap())
        val duplicate = target.copy(attributes = (target.attributes + ("text" to "Another target")).toMutableMap())
        val otherWindow = target.copy(attributes = (target.attributes + ("hostWindowId" to "2")).toMutableMap())
        val coversTarget = TreeNode(mutableMapOf("hostWindowId" to "1", "bounds" to "[0,0][20,20]"))
        val addedWindow = TreeNode(mutableMapOf("hostWindowId" to "2", "bounds" to "[60,60][70,70]"))
        val changedChild = target.copy(children = listOf(child.copy(attributes = (child.attributes +
            ("text" to "New label")).toMutableMap())))
        val changedSnapshots = listOf(
            snapshot(moved), snapshot(target, duplicate), snapshot(otherWindow),
            snapshot(target, coversTarget), snapshot(target, addedWindow),
            snapshot(target.copy(enabled = false)), snapshot(changedChild),
        )
        for (changed in changedSnapshots) {
            assertThat(Maestro.unchangedHarmonyTarget(target, before, changed)).isNull()
        }
    }

    @Test fun `plain tap checks the target once after locating it`() = runBlocking {
        val device = Device().apply { size = 80 to 120 }
        val driver = driver(device)
        driver.open()
        try {
            val maestro = Maestro(driver)
            val target = TreeNode(mutableMapOf(
                "hostWindowId" to "1", "accessibilityId" to "7", "bounds" to "[4,4][24,24]",
            ), enabled = true)
            fun page(label: String) = TreeNode(children = listOf(target, TreeNode(
                mutableMapOf("text" to label, "bounds" to "[40,40][60,60]"),
            )))
            device.layout = { page("before") }
            val hierarchy = maestro.viewHierarchy()
            val beforeTap = device.layoutReads
            device.layout = { page("changed elsewhere") }

            maestro.tap(hierarchy.root.children.first().toUiElement(), hierarchy)

            assertThat(device.layoutReads - beforeTap).isEqualTo(3)
            assertThat(device.commands).containsExactly(listOf("uitest", "uiInput", "click", "14", "14"))
            assertThat(device.screenshots).isEqualTo(1) // Session probe only.
        } finally {
            driver.close()
        }
    }

    @Test
    fun `retry tap stops after a change visible only in the screenshot`() = runBlocking {
        val device = Device().apply { size = 80 to 120 }
        val driver = driver(device)
        driver.open()
        try {
            device.beforeScreenshot = {
                if (device.commands.isNotEmpty()) {
                    device.image = png(80, 120, java.awt.Color.WHITE)
                }
            }
            Maestro(driver).tap(14, 14, retryIfNoChange = true)
            assertThat(device.commands).containsExactly(listOf("uitest", "uiInput", "click", "14", "14"))
            assertThat(device.screenshots).isEqualTo(3)
        } finally {
            driver.close()
        }
    }

    @Test
    fun `retry tap repeats once when layout and pixels are unchanged`() = runBlocking {
        val device = Device().apply { size = 80 to 120 }
        val driver = driver(device)
        driver.open()
        try {
            val trace = StepTransport(7)
            trace.observe { Maestro(driver).tap(14, 14, retryIfNoChange = true) }
            val events = trace.snapshot()
            assertThat(events.dropLast(1)).containsExactly("step=7 tap=retry reason=no_change")
            assertThat(events.last()).startsWith("step=7 metrics ")
            assertThat(events.last()).contains("settleUs=")
            assertThat(events.last()).contains("screenshotUs=")
            assertThat(device.commands).containsExactly(
                listOf("uitest", "uiInput", "click", "14", "14"),
                listOf("uitest", "uiInput", "click", "14", "14"),
            )
            assertThat(device.screenshots).isEqualTo(4)
        } finally {
            driver.close()
        }
    }

    @Test
    fun `open verifies screenshot and layout then close rejects actions`() {
        val device = Device()
        val driver = driver(device)
        assertThrows(IllegalStateException::class.java) { driver.inputText("hello") }
        driver.open()
        driver.open()
        assertThat(device.connections).isEqualTo(1)
        assertThat(device.layoutReads).isEqualTo(1)
        assertThat(device.screenshots).isEqualTo(1)
        assertThat(driver.deviceInfo().platform).isEqualTo(Platform.HARMONYOS)
        assertThat(driver.deviceInfo().widthGrid).isEqualTo(80)
        assertThat(driver.deviceInfo().heightGrid).isEqualTo(120)
        driver.close()
        driver.close()
        assertThat(driver.isShutdown()).isTrue()
        assertThrows(IllegalStateException::class.java) { driver.tap(Point(1, 1)) }
        assertThat(device.commands).isEmpty()
    }

    @Test
    fun `failed open preserves original error and can be retried`() {
        val device = Device()
        val error = HdcException("UITest access denied")
        device.layout = { throw error }
        val driver = driver(device)
        assertThat(assertThrows(HdcException::class.java) { driver.open() }).isSameInstanceAs(error)
        driver.close()
        assertThrows(IllegalStateException::class.java) { driver.inputText("hello") }
        device.layout = { tree("ready") }
        driver.open()
        assertThat(driver.isShutdown()).isFalse()
    }

    @Test
    fun `screen size comes from fresh PNG rather than layout bounds`() {
        val device = Device()
        device.layout = { TreeNode(attributes = mutableMapOf("bounds" to "[0,0][1,1]")) }
        val driver = driver(device)
        driver.open()
        device.image = png(120, 80)
        val info = driver.deviceInfo()
        assertThat(info.widthPixels).isEqualTo(120)
        assertThat(info.heightPixels).isEqualTo(80)
        assertThrows(IllegalArgumentException::class.java) { driver.tap(Point(120, 0)) }
        assertThrows(IllegalArgumentException::class.java) { driver.tap(Point(0, 1)) }
        assertThrows(IllegalArgumentException::class.java) { driver.swipe(Point(1, 0), Point(30, 40), 200) }
        assertThat(device.commands).isEmpty()
    }

    @Test
    fun `malformed screenshot prevents opening the session`() {
        val device = Device().apply { image = "not a PNG".toByteArray() }
        val driver = driver(device)
        assertThrows(HdcException::class.java) { driver.open() }
        assertThat(driver.isShutdown()).isTrue()
        assertThat(device.layoutReads).isEqualTo(0)
    }

    @Test
    fun `launch requires discoverable metadata or an explicit ability`() {
        val device = Device()
        val driver = HarmonyOSDriver(device)
        driver.open()
        val missing = assertThrows(IllegalStateException::class.java) { driver.launchApp("org.example.demo", emptyMap()) }
        assertThat(missing.message).contains("MAESTRO_HARMONYOS_ABILITY")
        assertThat(device.commands).containsExactly(listOf("bm", "dump", "-n", "org.example.demo"))
        device.commands.clear()

        val configured = driver(device)
        configured.open()
        assertThrows(IllegalArgumentException::class.java) {
            configured.launchApp("org.example.demo", mapOf("valid" to "yes", "invalid" to -1))
        }
        assertThat(device.commands).isEmpty()
        configured.launchApp("org.example.demo", mapOf("name" to "熊猫", "count" to 2, "active" to true, "empty" to ""))
        assertThat(device.commands.single()).containsExactly(
            "aa", "start", "-b", "org.example.demo", "-a", "TestAbility", "-m", "entry",
            "--ps", "name", "熊猫", "--pi", "count", "2", "--pb", "active", "true", "--psn", "empty",
        ).inOrder()
    }

    @Test
    fun `launch discovers the main ability in the entry module`() {
        val device = Device()
        device.bundleMetadata = """
            org.example.demo:
            {
              "name": "org.example.demo",
              "hapModuleInfos": [
                {"moduleName":"feature","moduleType":2,"mainAbility":"FeatureAbility",
                 "abilityInfos":[{"name":"FeatureAbility"}]},
                {"moduleName":"entry","moduleType":1,"mainAbility":"MainAbility","mainElementName":"MainAbility",
                 "abilityInfos":[{"name":"MainAbility","visible":true}]}
              ]
            }
        """.trimIndent()
        val driver = HarmonyOSDriver(device)
        driver.open()
        driver.launchApp("org.example.demo", emptyMap())
        assertThat(device.commands).containsExactly(
            listOf("bm", "dump", "-n", "org.example.demo"),
            listOf("aa", "start", "-b", "org.example.demo", "-a", "MainAbility", "-m", "entry"),
        ).inOrder()

        device.commands.clear()
        device.bundleMetadata = device.bundleMetadata.replace("\"moduleType\":2", "\"moduleType\":1")
        assertThrows(IllegalStateException::class.java) { driver.launchApp("org.example.demo", emptyMap()) }
        assertThat(device.commands).containsExactly(listOf("bm", "dump", "-n", "org.example.demo"))
    }

    @Test
    fun `aa must confirm success even when transport reports successful execution`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        device.output = "The device screen is locked (10106102)"
        val error = assertThrows(HarmonyOSCommandException::class.java) {
            driver.launchApp("org.example.demo", emptyMap())
        }
        assertThat(error.stdout).contains("10106102")
        assertThat(device.commands).hasSize(1)
    }

    @Test
    fun `launch waits for stable focus and retries activation without force stop`() {
        val device = Device()
        device.focused = { device.commands.size == 2 }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(
            abilityName = "TestAbility", commandTimeout = Duration.ofMillis(200), pollInterval = Duration.ofMillis(1),
        ))
        driver.open()
        driver.launchApp("org.example.demo", emptyMap())
        val start = listOf("aa", "start", "-b", "org.example.demo", "-a", "TestAbility")
        assertThat(device.commands).containsExactly(start, start).inOrder()
        assertThat(device.focusSamples).isAtLeast(3)
    }

    @Test
    fun `a healthy focus check uses two ordinary samples and one start`() {
        val device = Device()
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(abilityName = "TestAbility", pollInterval = Duration.ofMillis(1)))
        driver.open()
        driver.launchApp("org.example.demo", emptyMap())
        assertThat(device.commands).hasSize(1)
        assertThat(device.focusBudgets).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(2))
    }

    @Test
    fun `a slow focus query gets a wider budget without replaying an acknowledged launch`() {
        val device = Device()
        device.focused = {
            val budget = device.focusBudgets.last()
            if (budget <= Duration.ofSeconds(2)) throw HdcTimeoutException(budget)
            true
        }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(abilityName = "TestAbility", pollInterval = Duration.ofMillis(1)))
        driver.open()
        driver.launchApp("org.example.demo", emptyMap())
        assertThat(device.commands).hasSize(1)
        assertThat(device.focusSamples).isEqualTo(3)
        assertThat(device.focusBudgets.first()).isEqualTo(Duration.ofSeconds(2))
        assertThat(device.focusBudgets.drop(1).all { it > Duration.ofSeconds(6) && it <= Duration.ofSeconds(12) }).isTrue()
    }

    @Test
    fun `a timed out probe cannot suppress a later confirmed negative focus check`() {
        val device = Device()
        var negativesAfterTimeout = 0
        device.focused = {
            when {
                device.focusSamples == 2 -> throw HdcTimeoutException(device.focusBudgets.last())
                device.commands.size > 1 -> true
                else -> {
                    if (device.focusSamples > 2) negativesAfterTimeout++
                    false
                }
            }
        }
        val wait = Duration.ofMillis(900)
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(
            abilityName = "TestAbility", commandTimeout = wait, pollInterval = Duration.ofMillis(5),
        ))
        driver.open()
        driver.launchApp("org.example.demo", emptyMap())
        val start = listOf("aa", "start", "-b", "org.example.demo", "-a", "TestAbility")
        assertThat(device.commands).containsExactly(start, start).inOrder()
        assertThat(negativesAfterTimeout).isAtLeast(1)
        // The midpoint is an activation checkpoint, not a deadline for an HDC subprocess.
        assertThat(device.focusBudgets.first()).isGreaterThan(wait.dividedBy(2))
        assertThat(device.focusBudgets.all { it <= wait }).isTrue()
    }

    @Test
    fun `a pre-timeout negative cannot authorize reactivation when subsequent checks fail`() {
        val device = Device()
        device.focused = {
            if (device.focusSamples == 1) false else throw HdcTimeoutException(device.focusBudgets.last())
        }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(
            abilityName = "TestAbility", commandTimeout = Duration.ofMillis(220), pollInterval = Duration.ofMillis(5),
        ))
        driver.open()
        val error = assertThrows(HarmonyOSCommandException::class.java) { driver.launchApp("org.example.demo", emptyMap()) }
        assertThat(error).hasMessageThat().contains("observed=1, timeouts=")
        assertThat(error).hasMessageThat().contains("reactivated=false")
        assertThat(device.commands).hasSize(1)
    }

    @Test
    fun `a permanently backgrounded app can be reactivated only once and still fails`() {
        val device = Device()
        device.focused = { false }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(
            abilityName = "TestAbility", commandTimeout = Duration.ofMillis(400), pollInterval = Duration.ofMillis(5),
        ))
        driver.open()
        val error = assertThrows(HarmonyOSCommandException::class.java) { driver.launchApp("org.example.demo", emptyMap()) }
        assertThat(error).hasMessageThat().contains("reactivated=true")
        val start = listOf("aa", "start", "-b", "org.example.demo", "-a", "TestAbility")
        assertThat(device.commands).containsExactly(start, start).inOrder()
    }

    @Test
    fun `unobserved foreground never replays a launch or proves success`() {
        val device = Device()
        device.focused = { throw HdcTimeoutException(device.focusBudgets.last()) }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(
            abilityName = "TestAbility", commandTimeout = Duration.ofMillis(80), pollInterval = Duration.ofMillis(2),
        ))
        driver.open()
        val error = assertThrows(HarmonyOSCommandException::class.java) { driver.launchApp("org.example.demo", emptyMap()) }
        assertThat(error).hasMessageThat().contains("Could not verify stable window focus")
        assertThat(error).hasMessageThat().contains("observed=0, timeouts=")
        assertThat(error).hasMessageThat().contains("reactivated=false, elapsedMs=")
        assertThat(device.focusSamples).isAtLeast(1)
        assertThat(device.commands).hasSize(1)
    }

    @Test
    fun `a failed probe breaks consecutive focus matches`() {
        val device = Device()
        device.focused = {
            when (device.focusSamples) {
                1, 3 -> true
                else -> throw HdcException("focus unavailable")
            }
        }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(
            abilityName = "TestAbility", commandTimeout = Duration.ofMillis(80), pollInterval = Duration.ofMillis(1),
        ))
        driver.open()
        val error = assertThrows(HarmonyOSCommandException::class.java) { driver.launchApp("org.example.demo", emptyMap()) }
        assertThat(error).hasMessageThat().contains("Could not verify stable window focus")
        assertThat(device.commands).hasSize(1)
    }

    @Test
    fun `ambiguous window ownership fails before a second activation`() {
        val device = Device()
        device.focused = { throw HarmonyOSWindowFormatException("ambiguous focused owner") }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(abilityName = "TestAbility"))
        driver.open()
        assertThrows(HarmonyOSWindowFormatException::class.java) { driver.launchApp("org.example.demo", emptyMap()) }
        assertThat(device.commands).hasSize(1)
        assertThat(device.focusSamples).isEqualTo(1)
    }

    @Test
    fun `failed foreground confirmation does not replay arguments`() {
        val device = Device()
        device.focused = { false }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(
            abilityName = "TestAbility", commandTimeout = Duration.ofMillis(30), pollInterval = Duration.ofMillis(1),
        ))
        driver.open()
        val failure = assertThrows(HarmonyOSCommandException::class.java) {
            driver.launchApp("org.example.demo", mapOf("token" to "value"))
        }
        assertThat(failure).hasMessageThat().contains("did not acquire window focus")
        assertThat(device.commands).hasSize(1)
    }

    @Test
    fun `core gestures text and stop use target device commands once`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        driver.tap(Point(10, 20))
        driver.longPress(Point(30, 40))
        driver.swipe(Point(10, 20), Point(70, 100), 500)
        driver.inputText("中文 'quotes' \"double\"; \$HOME\nnext")
        driver.backPress()
        driver.pressKey(KeyCode.ENTER)
        driver.eraseText(2)
        driver.stopApp("org.example.demo")
        assertThat(device.commands).containsExactly(
            listOf("uitest", "uiInput", "click", "10", "20"),
            listOf("uitest", "uiInput", "longClick", "30", "40"),
            listOf("uitest", "uiInput", "swipe", "10", "20", "70", "100", "200"),
            listOf("uitest", "uiInput", "text", "中文 'quotes' \"double\"; \$HOME\nnext"),
            listOf("uitest", "uiInput", "keyEvent", "Back"),
            listOf("uitest", "uiInput", "keyEvent", "2054"),
            listOf("uitest", "uiInput", "keyEvent", "2055"),
            listOf("uitest", "uiInput", "keyEvent", "2055"),
            listOf("aa", "force-stop", "org.example.demo"),
        ).inOrder()
    }

    @Test
    fun `invalid erase counts and swipe arguments are rejected before input dispatch`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        driver.eraseText(0)
        for (count in listOf(-1, 10001)) {
            assertThrows(IllegalArgumentException::class.java) { driver.eraseText(count) }
        }
        val duration = assertThrows(IllegalArgumentException::class.java) { driver.swipe(SwipeDirection.DOWN, 0) }
        assertThat(duration.message).isEqualTo("Swipe duration must be positive")
        val points = assertThrows(IllegalArgumentException::class.java) {
            driver.swipe(Point(10, 20), Point(10, 20), 500)
        }
        assertThat(points.message).isEqualTo("Swipe endpoints must differ")
        assertThat(device.commands).isEmpty()
        driver.close()
    }

    @Test
    fun `input failure is preserved without retrying side effects`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        val failure = HdcException("device disconnected after accepting input")
        device.executeFailure = failure
        assertThat(assertThrows(HdcException::class.java) { driver.inputText("hello") }).isSameInstanceAs(failure)
        assertThat(device.commands).hasSize(1)
    }

    @Test
    fun `swiping from an element near the screen edge preserves requested direction`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        driver.swipe(Point(10, 10), SwipeDirection.UP, 400)
        driver.swipe(Point(70, 110), SwipeDirection.RIGHT, 400)
        assertThat(device.commands).containsExactly(
            listOf("uitest", "uiInput", "swipe", "10", "10", "10", "1", "200"),
            listOf("uitest", "uiInput", "swipe", "70", "110", "79", "110", "200"),
        ).inOrder()
    }

    @Test
    fun `unsupported capabilities fail without changing device state`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        assertThrows(UnsupportedOperationException::class.java) { driver.isDarkModeEnabled() }
        driver.setPermissions("org.example.demo", emptyMap())
        assertThrows(UnsupportedOperationException::class.java) { driver.setPermissions("org.example.demo", mapOf("all" to "allow")) }
        driver.hideKeyboard()
        assertThrows(UnsupportedOperationException::class.java) { driver.startScreenRecording(Buffer()) }
        assertThrows(UnsupportedOperationException::class.java) { driver.contentDescriptor(true) }
        assertThat(driver.capabilities()).isEmpty()
        assertThat(device.commands).isEmpty()
    }

    @Test
    fun `clear state issues a bundle scoped command and requires positive confirmation`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        assertThrows(IllegalArgumentException::class.java) { driver.clearAppState("-n") }
        assertThat(device.commands).isEmpty()

        val dumpCommand = listOf("bm", "dump", "-n", "org.example.demo")
        val stopCommand = listOf("aa", "force-stop", "org.example.demo")
        val clearCommand = listOf("bm", "clean", "-d", "-n", "org.example.demo")
        device.bundleMetadata = """{"name":"org.example.demo","applicationInfo":{"bundleType":1,"userDataClearable":true}}"""
        assertThrows(UnsupportedOperationException::class.java) { driver.clearAppState("org.example.demo") }
        device.bundleMetadata = """{"name":"org.example.demo","applicationInfo":{"bundleType":0,"userDataClearable":false}}"""
        assertThrows(UnsupportedOperationException::class.java) { driver.clearAppState("org.example.demo") }
        device.bundleMetadata = """{"name":"another.application","applicationInfo":{"bundleType":0,"userDataClearable":true}}"""
        assertThrows(IllegalStateException::class.java) { driver.clearAppState("org.example.demo") }
        assertThat(device.commands).containsExactly(dumpCommand, dumpCommand, dumpCommand)
        device.commands.clear()

        device.bundleMetadata = """{"name":"org.example.demo","applicationInfo":{"bundleType":0,"userDataClearable":true}}"""
        device.clearOutput = "permission denied"
        val error = assertThrows(HarmonyOSCommandException::class.java) { driver.clearAppState("org.example.demo") }
        assertThat(error.stdout).contains("permission denied")
        assertThat(device.commands).containsExactly(dumpCommand, stopCommand, clearCommand).inOrder()

        device.clearOutput = "clean bundle data files successfully."
        driver.clearAppState("org.example.demo")
        assertThat(device.commands).containsExactly(dumpCommand, stopCommand, clearCommand, dumpCommand, stopCommand, clearCommand).inOrder()
    }

    @Test
    fun `open link dispatches one URI argument and validates unsupported requests before device work`() {
        val device = Device().apply { output = "start ability successfully." }
        val driver = driver(device)
        driver.open()
        assertThrows(IllegalArgumentException::class.java) { driver.openLink("relative/path", null, false, false) }
        assertThrows(IllegalArgumentException::class.java) { driver.openLink("example://link", null, false, true) }
        assertThrows(UnsupportedOperationException::class.java) { driver.openLink("https://example.com", null, true, false) }
        assertThat(device.commands).isEmpty()
        driver.openLink("example://link?x=1&y=2", "org.example.flow", false, false)
        driver.openLink("https://example.com/path", null, false, true)
        assertThat(device.commands).containsExactly(
            listOf("aa", "start", "-U", "example://link?x=1&y=2"),
            listOf("aa", "start", "-A", "ohos.want.action.viewData", "-U", "https://example.com/path"),
        ).inOrder()
    }

    @Test
    fun `recording requires explicit enablement even when backend can record`() {
        val device = Device().apply { recordingFactory = { _, _ -> Recording() } }
        val driver = driver(device)
        driver.open()
        assertThrows(UnsupportedOperationException::class.java) { driver.startScreenRecording(Buffer()) }
        assertThat(device.recordingStarts).isEqualTo(0)
        driver.close()
    }

    @Test
    fun `enabled recording delegates sink and configuration to backend`() {
        val backendRecording = Recording()
        val device = Device().apply { recordingFactory = { _, _ -> backendRecording } }
        val config = HarmonyOSDriverConfig(enableScreenRecording = true, recordingMaxDuration = Duration.ofSeconds(10))
        val driver = HarmonyOSDriver(device, config)
        val sink = Buffer()
        driver.open()

        val recording = driver.startScreenRecording(sink)

        assertThat(device.recordingStarts).isEqualTo(1)
        assertThat(device.recordingSink).isSameInstanceAs(sink)
        assertThat(device.recordingConfig).isSameInstanceAs(config)
        assertThat(recording.startedAt).isEqualTo(backendRecording.startedAt)
        recording.close()
        driver.close()
    }

    @Test
    fun `duplicate recording start is rejected before calling backend`() {
        val backendRecording = Recording()
        val device = Device().apply { recordingFactory = { _, _ -> backendRecording } }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(enableScreenRecording = true))
        driver.open()
        driver.startScreenRecording(Buffer())

        assertThrows(IllegalStateException::class.java) { driver.startScreenRecording(Buffer()) }
        assertThat(device.recordingStarts).isEqualTo(1)
        driver.close()
        assertThat(backendRecording.closeCalls).isEqualTo(1)
    }

    @Test
    fun `closing returned recording prevents driver close from stopping it again`() {
        val backendRecording = Recording()
        val device = Device().apply { recordingFactory = { _, _ -> backendRecording } }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(enableScreenRecording = true))
        driver.open()
        val recording = driver.startScreenRecording(Buffer())

        recording.close()
        driver.close()
        driver.close()

        assertThat(backendRecording.closeCalls).isEqualTo(1)
        assertThat(driver.isShutdown()).isTrue()
    }

    @Test
    fun `driver close stops an unfinished recording exactly once`() {
        val backendRecording = Recording()
        val device = Device().apply { recordingFactory = { _, _ -> backendRecording } }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(enableScreenRecording = true))
        driver.open()
        driver.startScreenRecording(Buffer())
        assertThat(backendRecording.closeCalls).isEqualTo(0)

        driver.close()
        driver.close()

        assertThat(backendRecording.closeCalls).isEqualTo(1)
        assertThat(driver.isShutdown()).isTrue()
        assertThrows(IllegalStateException::class.java) { driver.startScreenRecording(Buffer()) }
    }

    @Test
    fun `recording close failure preserves original error and shuts down driver safely`() {
        val error = HdcException("recording export failed")
        val backendRecording = Recording(closeFailure = error)
        val device = Device().apply { recordingFactory = { _, _ -> backendRecording } }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(enableScreenRecording = true))
        driver.open()
        driver.startScreenRecording(Buffer())

        assertThat(assertThrows(HdcException::class.java) { driver.close() }).isSameInstanceAs(error)
        assertThat(driver.isShutdown()).isTrue()
        assertThat(assertThrows(HdcException::class.java) { driver.close() }).isSameInstanceAs(error)
        assertThat(backendRecording.closeCalls).isEqualTo(1)
        assertThrows(IllegalStateException::class.java) { driver.inputText("after close") }
    }

    @Test
    fun `failed recording start remains unconfirmed through retries and final close`() {
        val error = HdcException("recording start failed")
        val device = Device().apply { recordingFactory = { _, _ -> throw error } }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(enableScreenRecording = true))
        driver.open()
        assertThat(assertThrows(HdcException::class.java) {
            driver.startScreenRecording(Buffer())
        }).isSameInstanceAs(error)

        val backendRecording = Recording()
        device.recordingFactory = { _, _ -> backendRecording }
        assertThat(assertThrows(HdcException::class.java) { driver.startScreenRecording(Buffer()) }).isSameInstanceAs(error)
        assertThat(device.recordingStarts).isEqualTo(1)
        assertThat(assertThrows(HdcException::class.java) { driver.close() }).isSameInstanceAs(error)
        assertThat(backendRecording.closeCalls).isEqualTo(0)
    }

    @Test
    fun `closing a failed recording handle cannot erase final driver cleanup failure`() {
        val error = HdcException("recording service stop unconfirmed")
        val backendRecording = Recording(closeFailure = error)
        val device = Device().apply { recordingFactory = { _, _ -> backendRecording } }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(enableScreenRecording = true))
        driver.open()
        val handle = driver.startScreenRecording(Buffer())

        assertThat(assertThrows(HdcException::class.java) { handle.close() }).isSameInstanceAs(error)
        handle.close()
        assertThat(assertThrows(HdcException::class.java) { driver.close() }).isSameInstanceAs(error)
        assertThat(backendRecording.closeCalls).isEqualTo(1)
        assertThat(driver.isShutdown()).isTrue()
    }

    @Test
    fun `geometry queries follow rotation without capturing frames`() {
        val device = Device().apply { size = 80 to 120 }
        val driver = driver(device)
        driver.open()
        device.size = 120 to 80
        assertThat(driver.deviceInfo().widthGrid).isEqualTo(120)
        assertThat(driver.deviceInfo().heightGrid).isEqualTo(80)
        driver.tap(Point(119, 79))
        assertThat(device.screenshots).isEqualTo(1)
        assertThat(device.commands.last()).containsExactly("uitest", "uiInput", "click", "119", "79").inOrder()
        driver.takeScreenshot(Buffer(), false)
        assertThat(device.screenshots).isEqualTo(2)
    }

    @Test
    fun `host recording captures the first frame and samples through continuous foreground work`(
        @org.junit.jupiter.api.io.TempDir directory: java.nio.file.Path,
    ) {
        val device = Device().apply { size = 80 to 120 }
        val encoder = directory.resolve("missing-video-encoder")
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(hostRecordingFfmpeg = encoder))
        driver.open()
        try {
            val recording = driver.startScreenRecording(Buffer())
            assertThat(device.screenshots).isEqualTo(2) // open and startRecording
            val sampled = java.util.concurrent.CountDownLatch(1)
            device.beforeScreenshot = { sampled.countDown() }
            val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
            while (System.nanoTime() < deadline && sampled.count > 0) {
                driver.contentDescriptor(false)
                Thread.sleep(30)
            }
            val error = assertThrows(java.io.IOException::class.java) { recording.close() }
            assertThat(error.message).contains(encoder.fileName.toString())
            assertThat(sampled.count).isEqualTo(0L)
            assertThat(device.recordingStarts).isEqualTo(0)
        } finally {
            driver.close()
        }
    }

    @Test
    fun `a timeout on the recording seed blocks more device actions and owns no recording`(
        @org.junit.jupiter.api.io.TempDir directory: java.nio.file.Path,
    ) {
        val device = Device().apply { size = 80 to 120 }
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(hostRecordingFfmpeg = directory.resolve("unused")))
        driver.open()
        try {
            val error = HdcTimeoutException(Duration.ofSeconds(3))
            device.screenshotFailure = error
            assertThat(assertThrows(HdcTimeoutException::class.java) { driver.startScreenRecording(Buffer()) })
                .isSameInstanceAs(error)
            assertThat(assertThrows(HdcTimeoutException::class.java) { driver.inputText("after") }).isSameInstanceAs(error)
            assertThat(device.commands).isEmpty()
        } finally {
            driver.close()
        }
    }

    @Test
    fun `preview can sample when the flow is idle and stops on close`() {
        val device = Device().apply { size = 80 to 120 }
        val driver = driver(device)
        driver.open()
        val preview = java.util.concurrent.CompletableFuture<ByteArray>()
        try {
            driver.startFramePreview({ !preview.isDone }) { preview.complete(it) }
            assertThat(preview.get(3, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(device.image)
        } finally {
            driver.close()
        }
        assertThat(device.screenshots).isEqualTo(2)
    }

    @Test
    fun `matching pre-tap lookup saves a sample but input invalidates it`() {
        val device = Device().apply { size = 80 to 120 }
        val driver = driver(device)
        driver.open()

        fun lookup() = ViewHierarchy.from(driver, false)
        val initial = lookup()
        val beforeSettle = device.layoutReads
        assertThat(driver.waitForAppToSettle(initial, null, 1000)).isNotNull()
        assertThat(device.layoutReads - beforeSettle).isEqualTo(1)

        val beforeTap = lookup()
        driver.tap(Point(20, 20))
        val afterTap = device.layoutReads
        assertThat(driver.waitForAppToSettle(beforeTap, null, 1000)).isNotNull()
        assertThat(device.layoutReads - afterTap).isEqualTo(2)
    }

    @Test
    fun `settling ignores reissued virtual handles only for the selected app and returns the latest raw tree`() {
        for (flutter in listOf(true, false)) {
            val device = Device()
            val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(
                layoutAppId = "org.app", pollInterval = Duration.ofMillis(1)))
            driver.open()
            val first = virtualLayout(1, "Add", flutter)
            val latest = virtualLayout(2, "Add", flutter)
            val samples = ArrayDeque(listOf(first, latest))
            device.layout = { samples.removeFirst() }
            val start = device.layoutReads
            val settled = driver.waitForAppToSettle(null, null, 1000)
            assertThat(device.layoutReads - start).isEqualTo(2)
            assertThat(settled?.root).isSameInstanceAs(latest)
            assertThat(first.aggregate().last().attributes["hashcode"]).isEqualTo("39:1")
            assertThat(settled?.root?.aggregate()?.last()?.attributes?.get("accessibilityId")).isEqualTo("2")
        }
    }

    @Test
    fun `settling waits for the new label and compares other apps strictly`() {
        for (target in listOf("org.app", "other.bundle", null)) {
            val device = Device()
            val driver = driver(device)
            driver.open()
            val visible = virtualLayout(3, "Next")
            val samples = ArrayDeque(listOf(virtualLayout(1, "Add"), virtualLayout(2, "Next"), visible, visible))
            device.layout = { samples.removeFirst() }
            val start = device.layoutReads
            val settled = driver.waitForAppToSettle(null, target, 1000)
            assertThat(settled?.root).isSameInstanceAs(visible)
            assertThat(device.layoutReads - start).isEqualTo(if (target == "org.app") 3 else 4)
        }
    }

    private fun virtualLayout(handle: Int, label: String, flutter: Boolean = true): TreeNode {
        val virtual = TreeNode(mutableMapOf("class" to if (flutter) "root" else "rootWebArea",
            "hashcode" to "39:$handle", "accessibilityId" to handle.toString(), "text" to label))
        val host = TreeNode(mutableMapOf("class" to if (flutter) "XComponent" else "Web",
            "resource-id" to if (flutter) "oh_flutter_1" else "page"), listOf(virtual))
        return TreeNode(mutableMapOf("bundleName" to "org.app"), listOf(host))
    }

    @Test
    fun `settling requires two fresh matching hierarchies`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        val samples = ArrayDeque(listOf(tree("old"), tree("new"), tree("new")))
        device.layout = { samples.removeFirst() }
        val readsBefore = device.layoutReads
        val settled = driver.waitForAppToSettle(ViewHierarchy(tree("old")), null, 1000)
        assertThat(settled?.root).isEqualTo(tree("new"))
        assertThat(device.layoutReads - readsBefore).isEqualTo(3)
    }

    @Test
    fun `unstable hierarchy times out and device failures remain errors`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        device.layout = { tree(device.layoutReads.toString()) }
        assertThat(driver.waitForAppToSettle(null, null, 20)).isNull()
        val error = HdcException("layout transport failed")
        device.layout = { throw error }
        assertThat(assertThrows(HdcException::class.java) {
            driver.waitForAppToSettle(null, null, 1000)
        }).isSameInstanceAs(error)
    }

    @Test
    fun `query timeout is terminal even when temporary file cleanup succeeded`() {
        for (screenshot in listOf(false, true)) {
            for (cleanupFailed in listOf(false, true)) {
                val device = Device()
                val driver = driver(device)
                driver.open()
                val error = HdcTimeoutException(Duration.ofSeconds(15)).apply {
                    if (cleanupFailed) addSuppressed(HdcException("remote cleanup failed"))
                }
                if (screenshot) device.screenshotFailure = error else device.layout = { throw error }
                assertThat(assertThrows(HdcTimeoutException::class.java) {
                    if (screenshot) driver.waitUntilScreenIsStatic(1000)
                    else driver.waitForAppToSettle(null, null, 1000)
                }).isSameInstanceAs(error)
                val reads = device.layoutReads + device.screenshots
                assertThat(driver.commandCompletionUnconfirmed).isTrue()
                assertThat(driver.isShutdown()).isTrue()
                assertThat(assertThrows(HdcTimeoutException::class.java) { driver.inputText("later action") }).isSameInstanceAs(error)
                assertThrows(HdcTimeoutException::class.java) { driver.takeScreenshot(Buffer(), false) }
                assertThat(device.layoutReads + device.screenshots).isEqualTo(reads)
                assertThat(device.commands).isEmpty()
                driver.close()
                assertThrows(HdcTimeoutException::class.java) { driver.open() }
                assertThat(device.connections).isEqualTo(1)
            }
        }
    }

    @Test
    fun `query timeout still allows exactly one recording close and preserves its failure`() {
        for (closeFailure in listOf(null, HdcException("recording stop unconfirmed"))) {
            val recording = Recording(closeFailure)
            val device = Device().apply { recordingFactory = { _, _ -> recording } }
            val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(enableScreenRecording = true))
            driver.open()
            driver.startScreenRecording(Buffer())
            device.layout = { throw HdcTimeoutException(Duration.ofSeconds(15)) }
            assertThrows(HdcTimeoutException::class.java) { driver.waitForAppToSettle(null, null, 1000) }
            repeat(2) {
                if (closeFailure == null) driver.close()
                else assertThat(assertThrows(HdcException::class.java) { driver.close() }).isSameInstanceAs(closeFailure)
            }
            assertThat(recording.closeCalls).isEqualTo(1)
            assertThat(driver.isShutdown()).isTrue()
        }
    }

    @Test
    fun `sampling window never becomes a tiny device command timeout`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        assertThat(driver.waitForAppToSettle(null, null, 1000)).isNotNull()
        assertThat(driver.waitUntilScreenIsStatic(1000)).isTrue()
        assertThat(device.layoutBudgets.toSet()).containsExactly(Duration.ofSeconds(15))
        assertThat(device.screenshotBudgets.toSet()).containsExactly(Duration.ofSeconds(15))
    }

    @Test
    fun `window tail shorter than current sample starts no further query`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        device.layout = { Thread.sleep(80); tree("ready") }
        device.beforeScreenshot = { Thread.sleep(80) }
        val layoutReads = device.layoutReads
        val screenReads = device.screenshots
        assertThat(driver.waitForAppToSettle(null, null, 100)).isNull()
        assertThat(driver.waitUntilScreenIsStatic(100)).isFalse()
        assertThat(device.layoutReads - layoutReads).isEqualTo(1)
        assertThat(device.screenshots - screenReads).isEqualTo(1)
        device.layout = { tree("ready") }
        device.beforeScreenshot = {}
        assertThat(driver.waitForAppToSettle(null, null, 1000)).isNotNull()
        assertThat(driver.waitUntilScreenIsStatic(1000)).isTrue()
    }

    @Test
    fun `completed query beyond window cannot report settled and does not poison session`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        device.layout = { Thread.sleep(30); tree("ready") }
        val reads = device.layoutReads
        assertThat(driver.waitForAppToSettle(null, null, 10)).isNull()
        assertThat(device.layoutReads - reads).isEqualTo(1)
        driver.inputText("still usable after confirmed completion")
        assertThat(device.commands).hasSize(1)
    }

    @Test
    fun `full command timeout during settling remains a device error`() {
        val device = Device()
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(commandTimeout = Duration.ofMillis(10)))
        driver.open()
        val error = HdcTimeoutException(Duration.ofMillis(10))
        device.layout = { throw error }
        assertThat(assertThrows(HdcTimeoutException::class.java) {
            driver.waitForAppToSettle(null, null, 1000)
        }).isSameInstanceAs(error)
        device.screenshotFailure = error
        assertThat(assertThrows(HdcTimeoutException::class.java) {
            driver.waitUntilScreenIsStatic(1000)
        }).isSameInstanceAs(error)
    }

    @Test
    fun `screen static check compares pixels and zero timeout makes no reads`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        val before = device.screenshots
        val layouts = device.layoutReads
        assertThat(driver.waitUntilScreenIsStatic(0)).isFalse()
        assertThat(driver.waitForAppToSettle(null, null, 0)).isNull()
        assertThat(device.screenshots).isEqualTo(before)
        assertThat(device.layoutReads).isEqualTo(layouts)
        assertThat(driver.waitUntilScreenIsStatic(1000)).isTrue()
        assertThat(device.screenshots - before).isEqualTo(2)
    }

    @Test
    fun `screenshot remains valid PNG and does not close caller sink`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        val buffer = Buffer()
        driver.takeScreenshot(buffer, false)
        assertThat(buffer.readByteArray()).isEqualTo(device.image)
        buffer.writeUtf8("still open")
        assertThat(buffer.readUtf8()).isEqualTo("still open")
    }

    @Test
    fun `interrupted session does not send commands`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) { driver.inputText("hello") }
            assertThat(Thread.currentThread().isInterrupted).isTrue()
            assertThat(device.commands).isEmpty()
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `keyboard dismissal sends Back once and confirms app focus`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        driver.launchApp("org.example.demo", emptyMap())
        var reads = 0
        device.keyboard = { reads++ == 0 }
        driver.hideKeyboard()
        assertThat(device.commands.count { it == listOf("uitest", "uiInput", "keyEvent", "Back") }).isEqualTo(1)
        assertThat(device.focusSamples).isAtLeast(3)
        driver.hideKeyboard()
        assertThat(device.commands.count { it == listOf("uitest", "uiInput", "keyEvent", "Back") }).isEqualTo(1)
    }

    @Test
    fun `keyboard disappearance must not hide loss of target focus`() {
        val device = Device()
        val driver = driver(device)
        driver.open()
        driver.launchApp("org.example.demo", emptyMap())
        device.focused = { false }
        var calls = 0
        device.keyboard = { calls++ == 0 }
        assertThrows(HarmonyOSCommandException::class.java) { driver.hideKeyboard() }
    }

    private fun driver(device: Device) = HarmonyOSDriver(
        device,
        HarmonyOSDriverConfig(abilityName = "TestAbility", moduleName = "entry", pollInterval = Duration.ofMillis(1)),
    )

    private class Device : HarmonyOSDevice {
        var onCssQuery: (List<TreeNode>) -> List<TreeNode> = { emptyList() }
        override fun queryCss(selector: String, timeout: Duration, hierarchyNodes: List<TreeNode>): List<TreeNode> {
            return onCssQuery(hierarchyNodes)
        }
        var connections = 0
        var layoutReads = 0
        var screenshots = 0
        var image = png(80, 120)
        var size: Pair<Int, Int>? = null
        var layout: () -> TreeNode = { tree("ready") }
        var output: String? = null
        var bundleMetadata = ""
        var clearOutput = ""
        var executeFailure: Throwable? = null
        var screenshotFailure: Throwable? = null
        var recordingFactory: ((Sink, HarmonyOSDriverConfig) -> ScreenRecording)? = null
        var recordingStarts = 0
        var recordingSink: Sink? = null
        var recordingConfig: HarmonyOSDriverConfig? = null
        val commands = mutableListOf<List<String>>()
        val layoutBudgets = mutableListOf<Duration>()
        val screenshotBudgets = mutableListOf<Duration>()
        var beforeScreenshot: () -> Unit = {}
        var focused: () -> Boolean = { true }
        var focusSamples = 0
        val focusBudgets = mutableListOf<Duration>()
        var keyboard: () -> Boolean = { false }
        var cssHit: (String, String, Point) -> Unit = { _, _, _ -> error("Unexpected CSS hit test") }
        override fun awaitCssTapHit(selector: String, nodeId: String, point: Point, timeout: Duration) =
            cssHit(selector, nodeId, point)
        override fun keyboardVisible(timeout: Duration): Boolean = keyboard()
        override fun hasAppFocus(appId: String, timeout: Duration): Boolean {
            focusSamples++
            focusBudgets += timeout
            return focused()
        }
        override fun connect() { connections++ }
        override fun isAvailable(): Boolean = true
        override fun displaySize(timeout: Duration): Pair<Int, Int>? = size
        override fun hierarchy(timeout: Duration): TreeNode { layoutReads++; layoutBudgets += timeout; return layout() }
        override fun screenshot(timeout: Duration): ByteArray {
            screenshots++
            screenshotBudgets += timeout
            beforeScreenshot()
            screenshotFailure?.let { throw it }
            return image
        }
        override fun execute(arguments: List<String>, timeout: Duration): String {
            commands += arguments
            executeFailure?.let { throw it }
            return output ?: when (arguments.take(2)) {
                listOf("bm", "dump") -> bundleMetadata
                listOf("bm", "clean") -> clearOutput
                listOf("aa", "start") -> "start ability successfully."
                listOf("aa", "force-stop") -> "force stop process successfully."
                else -> ""
            }
        }
        override fun startScreenRecording(out: Sink, config: HarmonyOSDriverConfig): ScreenRecording {
            recordingStarts++
            recordingSink = out
            recordingConfig = config
            return recordingFactory?.invoke(out, config) ?: super<HarmonyOSDevice>.startScreenRecording(out, config)
        }
    }

    private class Recording(private val closeFailure: Throwable? = null) : ScreenRecording {
        override val startedAt: Instant = Instant.parse("2026-01-01T00:00:00Z")
        var closeCalls = 0
        override fun close() {
            closeCalls++
            closeFailure?.let { throw it }
        }
    }

    companion object {
        private fun tree(text: String) = TreeNode(attributes = mutableMapOf("text" to text))

        private fun png(width: Int, height: Int, color: java.awt.Color = java.awt.Color.BLACK): ByteArray = ByteArrayOutputStream().use { out ->
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
            val graphics = image.createGraphics()
            try {
                graphics.color = color
                graphics.fillRect(0, 0, width, height)
            } finally {
                graphics.dispose()
            }
            ImageIO.write(image, "png", out)
            out.toByteArray()
        }
    }
}
