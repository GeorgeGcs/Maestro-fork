package maestro.harmonyos

import com.fasterxml.jackson.databind.ObjectMapper
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import maestro.Maestro
import maestro.MaestroException
import maestro.Point
import maestro.drivers.HarmonyOSDriver
import maestro.harmonyos.driver.HarmonyOSCommandException
import maestro.harmonyos.driver.HarmonyOSDevice
import maestro.harmonyos.driver.HarmonyOSDriverConfig
import maestro.harmonyos.driver.HdcHarmonyOSDevice
import maestro.harmonyos.hdc.HdcClient
import maestro.orchestra.MaestroCommand
import maestro.orchestra.Orchestra
import maestro.orchestra.debug.CommandOutcome
import maestro.orchestra.debug.ExecutionContext
import maestro.orchestra.debug.ExecutionEvent
import maestro.orchestra.debug.OrchestraListener
import maestro.orchestra.util.Env.withEnv
import maestro.orchestra.yaml.YamlCommandReader
import maestro.utils.FileAccessScope
import maestro.utils.TempFileHandler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import javax.imageio.ImageIO

/** Real Maestro execution with a simulated HDC device, not a simulated Driver. */
class HarmonyOSFlowIntegrationTest {
    @Test
    fun `standard YAML runs variables conditional subflow input assertions and screenshot`() {
        withFlow("flow.yaml") { flow ->
            val result = runBlocking { flow.orchestra.runFlow(flow.commands) }

            assertThat(result.success).isTrue()
            assertThat(flow.device.inputValues).containsExactly(INPUT_TEXT)
            assertThat(flow.device.tapCount).isEqualTo(3)
            assertThat(flow.device.launchedApps).containsExactly(APP_ID)
            assertThat(flow.device.stoppedApps).containsExactly(APP_ID)
            assertThat(flow.device.combinedFocusQueries).isGreaterThan(0)
            assertThat(flow.device.standaloneProcessQueries).isEqualTo(0)
            assertThat(flow.device.state).isEqualTo(SimulatedHarmonyOSDevice.State.RESULT)
            assertThat(flow.device.remoteFiles).isEmpty()

            val screenshots = Files.walk(flow.artifacts).use { paths ->
                paths.filter { it.fileName.toString() == "flow-complete.png" }.toList()
            }
            assertThat(screenshots).hasSize(1)
            val screenshot = ImageIO.read(screenshots.single().toFile())
            assertThat(screenshot.width).isEqualTo(SimulatedHarmonyOSDevice.WIDTH)
            assertThat(screenshot.height).isEqualTo(SimulatedHarmonyOSDevice.HEIGHT)
            val manifest = ObjectMapper().readTree(flow.artifacts.resolve("manifest.json").toFile())
            // The manifest registers takeScreenshot as a collection, with one entry per folder.
            val screenshotEntries = manifest["entries"].filter { it["kind"].asText() == "TAKE_SCREENSHOT" }
            assertThat(screenshotEntries).hasSize(1)
            val screenshotEntry = screenshotEntries.single()
            assertThat(screenshotEntry["count"].asInt()).isEqualTo(1)
            assertThat(flow.artifacts.resolve(screenshotEntry["relativePath"].asText()).normalize())
                .isEqualTo(screenshots.single().parent)
            val workspaceFiles = Files.walk(flow.workspace).use { paths ->
                paths.filter { Files.isRegularFile(it) }.map { it.fileName.toString() }.toList()
            }
            assertThat(workspaceFiles).containsExactlyElementsIn(RESOURCES)
        }
    }

    @Test
    fun `YAML keeps a native double tap distinct from two explicit repeated clicks`() {
        withFlow("gesture-dispatch.yaml") { flow ->
            assertThat(runBlocking { flow.orchestra.runFlow(flow.commands) }.success).isTrue()
            assertThat(flow.device.doubleTapPoints).hasSize(1)
            assertThat(flow.device.tapCount).isEqualTo(4)
            assertThat(flow.device.state).isEqualTo(SimulatedHarmonyOSDevice.State.FORM)
            assertThat(flow.device.remoteFiles).isEmpty()
        }
    }

    @Test
    fun `positive assertions with a parent reuse the original full layout`() {
        withFlow("scoped-assertions.yaml") { flow ->
            val before = flow.device.layoutCount
            assertThat(runBlocking { flow.orchestra.runFlow(flow.commands) }.success).isTrue()
            // One read serves both scoped assertions and the plain assertion after them.
            assertThat(flow.device.layoutCount - before).isEqualTo(1)
            assertThat(flow.device.remoteFiles).isEmpty()
        }
    }

    @Test
    fun `a positive assertion seeds a fresh tap check and both post tap assertions share its settled frame`() {
        withFlow("adjacent-target.yaml", deviceBackend = { identified(it) }) { flow ->
            val before = flow.device.layoutCount
            assertThat(runBlocking { flow.orchestra.runFlow(flow.commands) }.success).isTrue()
            // Assertion, real selector recheck, and two fresh post-input observations.
            assertThat(flow.device.layoutCount - before).isEqualTo(4)
            val timings = flow.transport.filter { " metrics " in it }
            assertThat(timings.count { " firstTarget=" in it }).isEqualTo(1)
            assertThat(timings.single { " firstTarget=" in it }).endsWith("firstTarget=SAME")
            assertThat(timings.single { " confirmUs=" in it })
                .matches("step=[0-9]+ metrics lookupUs=[0-9]+ confirmUs=[0-9]+ inputUs=[0-9]+ settleUs=[0-9]+")
            assertThat(flow.device.tapPoints).containsExactly(Point(200, 160))
            assertThat(flow.device.state).isEqualTo(SimulatedHarmonyOSDevice.State.FORM)
        }
    }

    @Test
    fun `new target identity falls back to confirmation before dispatch`() {
        withFlow("adjacent-target.yaml", deviceBackend = { identified(it, changeTarget = true) }) { flow ->
            val before = flow.device.layoutCount
            assertThat(runBlocking { flow.orchestra.runFlow(flow.commands) }.success).isTrue()
            // The first ID was recycled. A third layout confirms the new accessibility node.
            assertThat(flow.device.layoutCount - before).isEqualTo(5)
            assertThat(flow.device.tapPoints).containsExactly(Point(200, 160))
        }
    }

    @Test
    fun `a missing selector in the settled layout polls instead of passing stale content`() {
        withFlow("adjacent-target.yaml", deviceBackend = { identified(it, lateInput = true) }) { flow ->
            val before = flow.device.layoutCount
            assertThat(runBlocking { flow.orchestra.runFlow(flow.commands) }.success).isTrue()
            assertThat(flow.device.layoutCount - before).isEqualTo(5)
            assertThat(flow.transport.single { " firstTarget=" in it }).endsWith("firstTarget=FIRST_MISSING")
            assertThat(flow.device.tapCount).isEqualTo(1)
        }
    }

    @Test
    fun `a negative check without a match uses its real poll only`() {
        var slowLookup = false
        var reads = 0
        withFlow("scoped-assertions.yaml", deviceBackend = { backing ->
            object : HarmonyOSDevice by backing {
                override fun hierarchy(timeout: Duration): maestro.TreeNode {
                    if (slowLookup && ++reads > 1) Thread.sleep(510) // one read spans the absence probe window
                    return backing.hierarchy(timeout)
                }
            }
        }) { flow ->
            val negative = Files.writeString(flow.workspace.resolve("absent.yaml"),
                "appId: $APP_ID\n---\n- assertVisible: 欢迎\n- assertNotVisible: absent\n")
            val commands = YamlCommandReader.readCommands(negative, FileAccessScope.under(flow.workspace))
            val before = flow.device.layoutCount
            slowLookup = true
            assertThat(runBlocking { flow.orchestra.runFlow(commands) }.success).isTrue()
            assertThat(flow.device.layoutCount - before).isEqualTo(2)
        }
    }

    @Test
    fun `intervening commands and debugging do not authorize cross-step tap reuse`() {
        for (debug in listOf(false, true)) {
            withFlow("adjacent-target.yaml", deviceBackend = { identified(it) }, debug = debug) { flow ->
                val commands = if (debug) flow.commands else {
                    val file = flow.workspace.resolve("adjacent-target.yaml")
                    Files.writeString(file, Files.readString(file).replace("- tapOn:", "- evalScript: 1 + 1\n- tapOn:"))
                    YamlCommandReader.readCommands(file, FileAccessScope.under(flow.workspace)).withEnv(mapOf("APP_ID" to APP_ID))
                }
                val before = flow.device.layoutCount
                assertThat(runBlocking { flow.orchestra.runFlow(commands) }.success).isTrue()
                // Debug always reads both assertions after tapping. An intervening script
                // invalidates the earlier lookup, but leaves post-tap reuse available.
                assertThat(flow.device.layoutCount - before).isEqualTo(if (debug) 7 else 5)
                assertThat(flow.device.tapCount).isEqualTo(1)
            }
        }
    }

    private fun identified(backing: HarmonyOSDevice, changeTarget: Boolean = false, lateInput: Boolean = false) =
        object : HarmonyOSDevice by backing {
            private var homeReads = 0
            private var formReads = 0
            override fun hierarchy(timeout: Duration): maestro.TreeNode {
                val tree = backing.hierarchy(timeout)
                val home = tree.children.any { it.attributes["resource-id"] == "open-form" }
                if (home) homeReads++ else formReads++
                // The driver reads once on open. Expose one identity on the first assertion
                // and another on the subsequent selector lookup when testing replacement.
                val generation = if (changeTarget && homeReads > 2) "new" else "old"
                val nodes = tree.children.mapIndexed { i, child ->
                    child.copy(attributes = child.attributes.toMutableMap().apply {
                        put("hostWindowId", "1")
                        put("accessibilityId", "$generation-$i")
                    })
                }.filterNot { lateInput && formReads <= 2 && it.attributes["resource-id"] == "name-input" }
                return tree.copy(children = nodes)
            }
        }

    @Test
    fun `CSS queries once per lookup and an unavailable page cannot pass a negative assertion`() {
        var positiveReads = 0
        withFlow("css-assertions.yaml", deviceBackend = { backing ->
            object : HarmonyOSDevice by backing {
                override fun queryCss(selector: String, timeout: Duration, hierarchyNodes: List<maestro.TreeNode>): List<maestro.TreeNode> {
                    if (selector == ".missing") error("CSS query could not read the verified ArkWeb page.")
                    check(selector == "#open-form")
                    positiveReads++
                    return hierarchyNodes
                        .filter { it.attributes["resource-id"] == "open-form" }
                        .map { it.copy(children = emptyList()) }
                }
            }
        }) { flow ->
            val failure = assertThrows<IllegalStateException> {
                runBlocking { flow.orchestra.runFlow(flow.commands) }
            }
            assertThat(failure.message).contains("verified ArkWeb page")
            assertThat(positiveReads).isEqualTo(1)
            assertThat(flow.device.tapCount).isEqualTo(0)
        }
    }

    @Test
    fun `scrollUntilVisible waits for full visibility and taps the refreshed input bounds`() {
        withFlow("scroll-flow.yaml") { flow ->
            val result = runBlocking { flow.orchestra.runFlow(flow.commands) }

            assertThat(result.success).isTrue()
            assertThat(flow.device.observedScrollPositions).containsExactly(0, 1, 2)
            assertThat(flow.device.swipes).hasSize(2)
            flow.device.swipes.forEach { swipe ->
                assertThat(swipe.start.y).isGreaterThan(swipe.end.y)
            }
            assertThat(flow.device.tapPoints).containsExactly(Point(200, 480), Point(200, 280)).inOrder()
            assertThat(flow.device.inputTargets).containsExactly("scroll-name-input")
            assertThat(flow.device.inputValues).containsExactly(INPUT_TEXT)
            assertThat(flow.device.state).isEqualTo(SimulatedHarmonyOSDevice.State.SCROLL_FORM)
            assertThat(flow.device.remoteFiles).isEmpty()
        }
    }

    @Test
    fun `scrollUntilVisible failure prevents later taps and text input`() {
        withFlow("scroll-not-found.yaml") { flow ->
            val failure = assertThrows<MaestroException.ElementNotFound> {
                runBlocking { flow.orchestra.runFlow(flow.commands) }
            }

            assertThat(failure.message).contains("missing-scroll-target")
            assertThat(flow.device.swipes).isNotEmpty()
            assertThat(flow.device.tapPoints).containsExactly(Point(200, 480))
            assertThat(flow.device.inputValues).isEmpty()
            assertThat(flow.device.inputTargets).isEmpty()
            assertThat(flow.device.remoteFiles).isEmpty()
        }
    }

    @Test
    fun `sequential YAML subflows relaunch the app and keep input in the intended form`() {
        withFlow("sequential-flows.yaml") { flow ->
            val result = runBlocking { flow.orchestra.runFlow(flow.commands) }

            assertThat(result.success).isTrue()
            assertThat(flow.device.launchedApps).containsExactly(APP_ID, APP_ID)
            assertThat(flow.device.stoppedApps).containsExactly(APP_ID, APP_ID)
            assertThat(flow.device.inputTargets).containsExactly("name-input", "scroll-name-input").inOrder()
            assertThat(flow.device.inputValues).containsExactly(INPUT_TEXT, INPUT_TEXT)
            assertThat(flow.device.tapCount).isEqualTo(5)
            assertThat(flow.device.swipes).hasSize(2)
            val screenshots = Files.walk(flow.artifacts).use { paths ->
                paths.filter { it.fileName.toString().endsWith(".png") }.map { it.fileName.toString() }.toList()
            }
            assertThat(screenshots).containsExactly("flow-complete.png", "scroll-complete.png")
            assertThat(flow.device.remoteFiles).isEmpty()
        }
    }

    @Test
    fun `a failed YAML assertion stops later device actions`() {
        withFlow("assertion-failure.yaml") { flow ->
            val error = assertThrows<MaestroException.AssertionFailure> {
                runBlocking { flow.orchestra.runFlow(flow.commands) }
            }
            assertThat(error.hierarchyRoot.children).isNotEmpty()
            assertThat(flow.device.tapCount).isEqualTo(0)
            assertThat(flow.device.inputValues).isEmpty()
            assertThat(flow.device.remoteFiles).isEmpty()
        }
    }

    @Test
    fun `a nonzero device command status fails the flow even when host HDC exits zero`() {
        withFlow("remote-failure.yaml", SimulatedHarmonyOSDevice(rejectTap = true)) { flow ->
            val failure = assertThrows<HarmonyOSCommandException> {
                runBlocking { flow.orchestra.runFlow(flow.commands) }
            }
            assertThat(failure.remoteExitCode).isEqualTo(37)
            assertThat(flow.device.tapCount).isEqualTo(1)
            assertThat(flow.device.state).isEqualTo(SimulatedHarmonyOSDevice.State.HOME)
            assertThat(flow.device.inputValues).isEmpty()
            assertThat(flow.device.remoteFiles).isEmpty()
        }
    }

    @Test
    fun `a failed UITest response stops the flow even when both exit codes are zero`() {
        withFlow("remote-failure.yaml", SimulatedHarmonyOSDevice(tapFailureOutput = "Initialization failed.")) { flow ->
            val failure = assertThrows<HarmonyOSCommandException> {
                runBlocking { flow.orchestra.runFlow(flow.commands) }
            }
            assertThat(failure.stdout).contains("Initialization failed.")
            assertThat(flow.device.tapCount).isEqualTo(1)
            assertThat(flow.device.state).isEqualTo(SimulatedHarmonyOSDevice.State.HOME)
            assertThat(flow.device.inputValues).isEmpty()
            assertThat(flow.device.remoteFiles).isEmpty()
        }
    }

    @Test
    fun `an unsupported YAML operation fails instead of reporting success`() {
        withFlow("unsupported.yaml") { flow ->
            assertThrows<UnsupportedOperationException> {
                runBlocking { flow.orchestra.runFlow(flow.commands) }
            }
            assertThat(flow.device.tapCount).isEqualTo(0)
            assertThat(flow.device.inputValues).isEmpty()
        }
    }

    @Test
    fun `only an isolated plain positive ID can avoid loading a full hierarchy`() {
        for ((file, debug, hit) in listOf(
            Triple("positive-id.yaml", false, true), Triple("positive-id.yaml", false, false),
            Triple("positive-id.yaml", true, true), Triple("other-lookups.yaml", false, true),
            Triple("adjacent-target.yaml", false, true),
        )) {
            val ids = mutableListOf<String>()
            withFlow(file, debug = debug, pointQuery = true, deviceBackend = { base ->
                object : HarmonyOSDevice by identified(base) {
                    override fun displaySize(timeout: Duration) = 400 to 800
                    override fun confirmsVisibleId(id: String, width: Int, height: Int, timeout: Duration,
                        mode: maestro.harmonyos.driver.HarmonyOSIdQuery): Boolean {
                        ids.add(id)
                        check(width == 400 && height == 800 && timeout.toMillis() in 1..1000)
                        return hit
                    }
                }
            }) { flow ->
                val before = flow.device.layoutCount
                assertThat(runBlocking { flow.orchestra.runFlow(flow.commands) }.success).isTrue()
                if (file == "positive-id.yaml" && !debug) {
                    assertThat(ids).containsExactly("open-form")
                    assertThat(flow.device.layoutCount - before).isEqualTo(if (hit) 0 else 1)
                } else {
                    assertThat(ids).isEmpty()
                    assertThat(flow.device.layoutCount).isGreaterThan(before)
                }
            }
        }
    }

    private fun withFlow(
        filename: String,
        device: SimulatedHarmonyOSDevice = SimulatedHarmonyOSDevice(),
        deviceBackend: (HarmonyOSDevice) -> HarmonyOSDevice = { it },
        debug: Boolean = false,
        pointQuery: Boolean = false,
        block: (FlowFixture) -> Unit,
    ) {
        TempFileHandler().use { temporary ->
            val root = temporary.createTempDirectory("harmonyos-flow-").toPath()
            val workspace = Files.createDirectory(root.resolve("workspace"))
            val artifacts = Files.createDirectory(root.resolve("artifacts"))
            RESOURCES.forEach { resource ->
                checkNotNull(javaClass.getResourceAsStream("/harmonyos/$resource")).use { input ->
                    Files.copy(input, workspace.resolve(resource))
                }
            }
            val scope = FileAccessScope.under(workspace)
            val commands = YamlCommandReader.readCommands(workspace.resolve(filename), scope)
                .withEnv(mapOf("APP_ID" to APP_ID, "INPUT_TEXT" to INPUT_TEXT))
            val driver = HarmonyOSDriver(
                device = deviceBackend(HdcHarmonyOSDevice(
                    SimulatedHarmonyOSDevice.DEVICE_ID, HdcClient(executablePath = "simulated-hdc", runner = device),
                )),
                config = HarmonyOSDriverConfig(
                    abilityName = "EntryAbility",
                    commandTimeout = Duration.ofSeconds(2),
                    settleTimeout = Duration.ofMillis(250),
                    pollInterval = Duration.ofMillis(1),
                    idQuery = if (pointQuery) maestro.harmonyos.driver.HarmonyOSIdQuery.ALWAYS else maestro.harmonyos.driver.HarmonyOSIdQuery.OFF,
                ),
            )
            driver.open()
            Maestro(driver).use { maestro ->
                val transport = mutableListOf<String>()
                val recorder = object : OrchestraListener {
                    override fun onCommandExecutionFinished(
                        cmd: MaestroCommand, context: ExecutionContext, outcome: CommandOutcome,
                        startedAt: Long, finishedAt: Long, event: ExecutionEvent,
                    ) {
                        transport += event.transport
                    }
                }
                val orchestra = Orchestra(
                    listeners = listOf(recorder),
                    maestro = maestro,
                    artifactsDir = artifacts,
                    lookupTimeoutMs = if (pointQuery) 3000L else 0L,
                    optionalLookupTimeoutMs = 0L,
                    scope = scope,
                    beforeCommand = if (debug) { _, _ -> } else null,
                )
                block(FlowFixture(device, commands, orchestra, workspace, artifacts, transport))
            }
        }
    }

    private data class FlowFixture(
        val device: SimulatedHarmonyOSDevice,
        val commands: List<MaestroCommand>,
        val orchestra: Orchestra,
        val workspace: Path,
        val artifacts: Path,
        val transport: List<String>,
    )

    private companion object {
        const val APP_ID = "org.example.harmonyos.flowfixture"
        const val INPUT_TEXT = "熊猫 O'Reilly \"测试\""
        val RESOURCES = listOf(
            "flow.yaml", "enter-name.yaml", "assertion-failure.yaml", "remote-failure.yaml", "unsupported.yaml",
            "scroll-flow.yaml", "enter-scroll-name.yaml", "scroll-not-found.yaml", "sequential-flows.yaml",
            "scoped-assertions.yaml", "adjacent-target.yaml", "gesture-dispatch.yaml",
            "css-assertions.yaml", "positive-id.yaml", "other-lookups.yaml",
        )
    }
}
