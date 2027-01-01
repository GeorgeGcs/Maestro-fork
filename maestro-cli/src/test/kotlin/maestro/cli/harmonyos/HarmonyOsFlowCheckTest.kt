package maestro.cli.harmonyos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.verify
import maestro.MaestroException
import maestro.cli.App
import maestro.cli.session.HarmonyOsSessionSupport
import maestro.js.JsEngine
import maestro.orchestra.ScrollUntilVisibleCommand
import maestro.orchestra.WaitForAnimationToEndCommand
import maestro.orchestra.error.ValidationError
import maestro.orchestra.isTruthyConditionValue
import maestro.orchestra.normalizeScreenshotPath
import maestro.orchestra.screenshotThreshold
import maestro.orchestra.workspace.WorkspaceExecutionPlanner
import maestro.orchestra.yaml.FlowCommandLimitExceeded
import maestro.orchestra.yaml.MaestroFlowParser
import maestro.orchestra.yaml.YamlCommandReader
import maestro.utils.FileAccessScope
import maestro.utils.PathOutsideScope
import maestro.utils.TempFileHandler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import picocli.CommandLine
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.zip.CRC32
import javax.imageio.ImageIO

class HarmonyOsFlowCheckTest {
    private val temp = TempFileHandler()
    private val root = temp.createTempDirectory("harmony-flow-check-").toPath().toAbsolutePath().normalize()
    private val mapper = jacksonObjectMapper()
    private val header = "appId: test.example\n---\n"

    @AfterEach fun close() = temp.close()

    private fun write(name: String, contents: String): Path {
        val target = root.resolve(name)
        Files.createDirectories(target.parent)
        return Files.writeString(target, contents)
    }

    private fun flow(commands: String, name: String = "main.yaml") = write(name, header + commands.trimIndent() + "\n")

    private fun check(path: Path, expected: String): JsonNode {
        val result = mapper.valueToTree<JsonNode>(HarmonyOsFlowCheck.check(path))
        assertThat(result["protocol"].asText()).isEqualTo("maestro.harmonyos.flow-check")
        assertThat(result["schemaVersion"].asInt()).isEqualTo(1)
        assertThat(result["status"].asText()).isEqualTo(expected)
        assertThat(result["diagnostics"].any { it["severity"].asText() == "error" }).isEqualTo(expected in setOf("blocked", "error"))
        assertThat(result["diagnostics"].isEmpty).isEqualTo(expected == "passed")
        for (diagnostic in result["diagnostics"]) {
            assertThat(Path.of(diagnostic["file"].asText()).isAbsolute).isTrue()
            for (field in listOf("line", "column")) diagnostic[field]?.let { assertThat(it.asInt()).isAtLeast(1) }
        }
        return result
    }

    private fun codes(result: JsonNode) = result["diagnostics"].map { it["code"].asText() }

    @Test fun `aliases, host commands and script inputs use the actual mapper without evaluating scripts`() {
        val file = flow("""
            - hide keyboard
            - action: back
            - doubleTapOn: Login
            - inputRandomPersonName
            - runScript: throw.js
            - evalScript: '${'$'}{throw new Error("must not execute")}'
        """)
        write("throw.js", "throw new Error('must never run')")
        check(file, "passed")
        val commands = HarmonyOsFlowCheck.readCommands(file, FileAccessScope.under(root))
        assertThat(commands).isEqualTo(YamlCommandReader.readCommands(file))
        assertThat(HarmonyOsFlowCheck.inspect(commands, file)).isEqualTo(HarmonyOsFlowCheck.check(file))
    }

    @Test fun `unknown and malformed commands keep real source locations in a child`() {
        val file = flow("- runFlow: child.yaml")
        val child = flow("- assertVisble: Login", "child.yaml")
        val diagnostic = check(file, "blocked")["diagnostics"].single()
        assertThat(diagnostic["code"].asText()).isEqualTo("FLOW_SYNTAX")
        assertThat(diagnostic["file"].asText()).isEqualTo(child.toString())
        assertThat(diagnostic["line"].asInt()).isEqualTo(3)
        for (text in listOf("- back", header + "- retry: { maxRetries: -1, commands: [back] }",
            header + "- runFlow: { file: child.yml, commands: [back] }", header + "- tapOn: OK\n---\n- back")) {
            assertThat(codes(check(write("main.yaml", text), "blocked"))).contains("FLOW_SYNTAX")
        }
    }

    @Test fun `offline reports each mistyped property on the original child lines without loading dependencies`() {
        val child = write("inner/child.yaml", listOf(
            "appId: demo", "---", "- tapOn:", "    txet: '确认😄'",
            "- runScript: missing.js", "- assertVisible:", "    teext: done",
            "- runFlow: child.yaml",
        ).joinToString("\r\n"))
        val parent = flow("- runFlow: inner/child.yaml")
        val diagnostics = check(parent, "blocked")["diagnostics"].toList()
        assertThat(diagnostics.map { it["file"].asText() }).containsExactly(child.toString(), child.toString())
        assertThat(diagnostics.map { it["line"].asInt() }).containsExactly(4, 7).inOrder()
        assertThat(diagnostics.map { it["column"].asInt() }).containsExactly(5, 5)
        assertThat(diagnostics[0]["message"].asText()).startsWith("Unknown Property: txet")
        assertThat(diagnostics[1]["message"].asText()).startsWith("Unknown Property: teext")
        assertThat(diagnostics.all { it["code"].asText() == "FLOW_SYNTAX" }).isTrue()
    }

    @Test fun `a failed shared child is diagnosed once and no lower priority failure clears the block`() {
        write("one.yaml", header + "- runFlow: shared/child.yaml")
        write("two.yaml", header + "- runFlow: shared/child.yaml")
        val child = flow("- tapOn:\n    txet: Ok", "shared/child.yaml")
        val issue = check(root, "blocked")["diagnostics"].single()
        assertThat(issue["file"].asText()).isEqualTo(child.toString())
        assertThat(issue["line"].asInt()).isEqualTo(4)
    }

    @Test fun `the catalog classifies the entire schema without advertising orchestration as a device action`() {
        val catalog = mapper.valueToTree<JsonNode>(HarmonyOsAgentCapabilities.flowCatalog())
        val names = mapper.readTree(maestro.orchestra.yaml.schema.FlowCommandSchema.asJson())["commands"].map { it["name"].asText() }
        assertThat(catalog["commands"].fieldNames().asSequence().toSet()).containsExactlyElementsIn(names)
        assertThat(catalog["commands"]["runFlow"].asText()).isEqualTo("orchestrated")
        assertThat(catalog["commands"]["setPermissions"].asText()).isEqualTo("experimental")
        assertThat(catalog["permission"]["values"].map { it.asText() }).containsExactly("allow", "deny")
        val namesOfPermissions = Regex(catalog["permission"]["namePattern"].asText())
        assertThat(namesOfPermissions.matches("ohos.permission.CAMERA")).isTrue()
        assertThat(namesOfPermissions.matches("ohos.permission.any")).isFalse()
        assertThat(catalog["commands"]["assertWithAI"].asText()).isEqualTo("external")
        assertThat(catalog["pressKeys"].map { it.asText() }).containsExactly("Back", "Home", "Enter", "Backspace",
            "Tab", "Escape", "Volume Up", "Volume Down", "Power")
        assertThat(catalog["recorder"].map { it.asText() }).doesNotContain("runFlow")
    }

    @Test fun `all mandatory static references are checked including hooks and retries`() {
        val file = write("main.yml", """
            appId: test.example
            onFlowStart:
              - runScript: missing.js
            onFlowComplete:
              - assertScreenshot: missing
            ---
            - retry:
                file: sub/child.yaml
            - addMedia: [first.jpg, second.png]
        """.trimIndent())
        val child = flow("- runFlow: missing.yml", "sub/child.yaml")
        val result = check(file, "blocked")
        assertThat(codes(result)).containsExactly("MISSING_SCRIPT", "MISSING_FLOW", "MISSING_MEDIA", "MISSING_MEDIA", "MISSING_SCREENSHOT").inOrder()
        assertThat(result["diagnostics"][1]["file"].asText()).isEqualTo(child.toString())
        assertThat(result["diagnostics"][1]["message"].asText()).contains(root.resolve("sub/missing.yml").toString())
    }

    @Test fun `conditional, optional and dynamic dependencies stay deferred`() {
        val file = flow("""
            - runFlow:
                when: { visible: Login }
                file: missing.yaml
            - runScript: { file: missing.js, optional: true }
            - addMedia: { files: [missing.jpg], optional: true }
            - repeat:
                times: '${'$'}{COUNT}'
                commands:
                  - setLocation: { latitude: 1, longitude: 2 }
            - runFlow:
                optional: true
                commands:
                  - assertScreenshot: missing
            - runScript: '${'$'}{SCRIPT}'
            - runFlow: '${'$'}{CHILD}'
            - addMedia: ['${'$'}{MEDIA}']
            - assertScreenshot:
                path: '${'$'}{SCREEN}'
                thresholdPercentage: '${'$'}{LIMIT}'
        """)
        val result = check(file, "deferred")
        assertThat(codes(result)).containsExactly("MISSING_FLOW", "MISSING_SCRIPT", "MISSING_MEDIA",
            "UNSUPPORTED_COMMAND", "MISSING_SCREENSHOT", "DYNAMIC_REFERENCE", "DYNAMIC_REFERENCE",
            "DYNAMIC_REFERENCE", "DYNAMIC_THRESHOLD", "DYNAMIC_REFERENCE")
        val commands = HarmonyOsFlowCheck.readCommands(file, FileAccessScope.under(root))
        assertThat(commands[1].runFlowCommand!!.config).isNull()
        assertThat(commands[2].runScriptCommand!!.scriptDir).isNull()
        assertThat(HarmonyOsFlowCheck.inspect(commands, file)).isEqualTo(HarmonyOsFlowCheck.check(file))
    }

    @Test fun `capability table blocks only explicitly unsupported operations including aliases`() {
        val capabilities = mapper.valueToTree<JsonNode>(HarmonyOsAgentCapabilities().describe())["commands"]
        val screenshot = capabilities.single { it["name"].asText() == "assertScreenshot" }
        assertThat(screenshot["implementation"].asText()).isEqualTo("supported")
        assertThat(screenshot["interfaces"].single().asText()).isEqualTo("cli")
        assertThat(screenshot["verification"]["state"].asText()).isEqualTo("unverified")
        for (command in listOf("setLocation: { latitude: 21, longitude: 11 }", "action: clearKeychain",
            "launchApp: { clearKeychain: true }", "travel: { points: ['1,2'] }", "setAirplaneMode: enabled",
            "toggleAirplaneMode", "setDarkMode: disabled", "toggleDarkMode")) {
            val file = flow("- $command")
            assertThat(codes(check(file, "blocked"))).containsExactly("UNSUPPORTED_COMMAND")
        }
        for (command in listOf("assertDarkMode", "assertLightMode")) {
            assertThat(capabilities.single { it["name"].asText() == command }["implementation"].asText())
                .isEqualTo("experimental")
            check(flow("- $command"), "passed")
        }
        check(flow("- setLocation: { latitude: 42, longitude: 13, optional: true }"), "deferred")
    }

    @Test fun `missing baseline can only be deferred when an earlier capture could supply it`() {
        val body = """
            appId: test.example
            onFlowStart:
              - takeScreenshot: first
            onFlowComplete:
              - assertScreenshot: second
            ---
            - assertScreenshot: first.png
            - runFlow: child.yaml
        """.trimIndent()
        flow("- takeScreenshot: second", "child.yaml")
        assertThat(codes(check(write("main.yaml", body), "deferred"))).containsExactly("RUNTIME_SCREENSHOT", "RUNTIME_SCREENSHOT")
        assertThat(codes(check(flow("- assertScreenshot: first\n- takeScreenshot: first"), "blocked"))).containsExactly("MISSING_SCREENSHOT")
        check(flow("- takeScreenshot: first\n- assertScreenshot: different"), "blocked")
        check(flow("- takeScreenshot: first.png\n- assertScreenshot: first.png"), "blocked")
        check(flow("- takeScreenshot: \${NAME}\n- assertScreenshot: first"), "deferred")
        assertThat(codes(check(flow("- takeScreenshot: \${NAME}\n- assertScreenshot: first.jpg"), "blocked")))
            .containsExactly("DYNAMIC_REFERENCE", "MISSING_SCREENSHOT")
        check(flow("- takeScreenshot: first\n- assertScreenshot: first"), "deferred")
        check(flow("- assertScreenshot: first", "another.yaml"), "blocked")
        assertThat(Files.exists(root.resolve("first.png"))).isFalse()
    }

    @Test fun `numeric literal checks run exactly once at their own command including optional hooks`() {
        val file = write("main.yaml", """
            appId: demo
            onFlowStart:
              - tapOn: { point: "-33,10", optional: true }
            ---
            - launchApp
            - runFlow: sub/child.yaml
            - assertVisible: {text: Next, index: NaN}
            - scrollUntilVisible: {element: {text: Submit}, speed: 222}
            - assertScreenshot: {path: approved, cropOn: {text: Done, index: wrong}}
        """.trimIndent())
        val child = flow("""
            - retry:
                commands:
                  - tapOn: {point: "110%,33%"}
        """, "sub/child.yaml")
        ImageIO.write(BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", root.resolve("approved.png").toFile())
        val result = check(file, "blocked")
        assertThat(codes(result)).isEqualTo(List(5) { "INVALID_NUMERIC_FIELD" })
        val diagnostics = result["diagnostics"]
        assertThat(diagnostics.map { it["line"].asInt() }).containsExactly(3, 5, 7, 8, 9).inOrder()
        assertThat(diagnostics[1]["file"].asText()).isEqualTo(child.toString())
        assertThat(diagnostics.all { it["severity"].asText() == "error" }).isTrue()
        check(flow("- tapOn: {text: Next, index: '${'$'}{INDEX}'}"), "passed")
        val conditional = flow("- runFlow: {when: {visible: Login}, commands: [{tapOn: {point: 'bad'}}]}")
        assertThat(codes(check(conditional, "deferred"))).containsExactly("INVALID_NUMERIC_FIELD")
    }

    @Test fun `native artifact name rules also run before preceding device actions`() {
        for (name in listOf("takeScreenshot", "startRecording")) {
            for (path in listOf("", "  ", "reports/", "reports\\", ".", "reports/..")) {
                val result = check(flow("- tapOn: Submit\n- $name: '$path'"), "blocked")
                assertThat(codes(result)).containsExactly("INVALID_OUTPUT_PATH")
                assertThat(result["diagnostics"][0]["line"].asInt()).isEqualTo(4)
            }
            check(flow("- $name: reports/first"), "passed")
            check(flow("- $name: '${'$'}{OUTPUT}'"), "deferred")
        }
    }

    @Test fun `literal key link permission and timeout checks share runtime validation`() {
        val file = flow("""
            - tapOn: Submit
            - pressKey: Lock
            - openLink: {link: "demo://screen", autoVerify: true}
            - setPermissions: {permissions: {all: allow}}
            - launchApp: {permissions: {ohos.permission.CAMERA: allow, ohos.permission.MICROPHONE: deny}}
            - extendedWaitUntil: {visible: Confirmed, timeout: next}
            - openLink: {link: "demo://screen", browser: true}
            - openLink: /orders/
        """)
        val result = check(file, "blocked")
        assertThat(codes(result)).containsExactly("UNSUPPORTED_COMMAND", "UNSUPPORTED_COMMAND", "UNSUPPORTED_COMMAND",
            "UNSUPPORTED_COMMAND", "INVALID_TIMEOUT", "INVALID_ARGUMENT", "INVALID_ARGUMENT").inOrder()
        assertThat(result["diagnostics"].map { it["line"].asInt() }).containsExactly(4, 5, 6, 7, 8, 9, 10).inOrder()
        val scope = FileAccessScope.under(root)
        assertThat(HarmonyOsFlowCheck.inspect(HarmonyOsFlowCheck.readCommands(file, scope), file, scope))
            .isEqualTo(HarmonyOsFlowCheck.check(file))
        check(flow("""
            - pressKey: Volume Up
            - openLink: "demo://screen"
            - openLink: {link: "https://example.org", browser: true}
            - setPermissions: {permissions: {ohos.permission.CAMERA: allow}}
            - launchApp: {permissions: {ohos.permission.MICROPHONE: deny}}
            - extendedWaitUntil: {visible: Confirmed, timeout: "10_000"}
        """), "passed")
        val dynamic = flow("""
            - pressKey: {key: Lock, optional: true}
            - openLink: "${'$'}{LINK}"
            - setPermissions: {permissions: {ohos.permission.CAMERA: "${'$'}{VALUE}"}}
            - extendedWaitUntil: {visible: Confirmed, timeout: "${'$'}{TIMEOUT}"}
        """)
        assertThat(codes(check(dynamic, "deferred"))).containsExactly(
            "UNSUPPORTED_COMMAND", "DYNAMIC_ARGUMENT", "DYNAMIC_ARGUMENT", "DYNAMIC_ARGUMENT")
        check(flow("- openLink: {link: '\${LINK}', autoVerify: true}"), "blocked")
        check(flow("- runFlow: {when: {platform: iOS}, commands: [{pressKey: Lock}]}"), "passed")
    }

    @Test fun `driver rejects static launch erase and swipe arguments before earlier device actions`() {
        val file = flow("""
            - tapOn: Submit
            - launchApp: {arguments: {order: -1}}
            - eraseText: 10001
            - swipe: {direction: DOWN, duration: 0}
            - swipe: {start: "100,100", end: "100,100"}
        """)
        val result = check(file, "blocked")
        assertThat(codes(result)).isEqualTo(List(4) { "INVALID_ARGUMENT" })
        val diagnostics = result["diagnostics"]
        assertThat(diagnostics.map { it["line"].asInt() }).containsExactly(4, 5, 6, 7).inOrder()
        assertThat(diagnostics[0]["message"].asText()).contains("integer launch arguments")
        assertThat(diagnostics[1]["message"].asText()).contains("eraseText")
        assertThat(diagnostics[2]["message"].asText()).contains("duration")
        assertThat(diagnostics[3]["message"].asText()).contains("endpoints")
        val scope = FileAccessScope.under(root)
        val commands = HarmonyOsFlowCheck.readCommands(file, scope)
        assertThat(commands[2].launchAppCommand!!.launchArguments!!["order"]).isEqualTo(-1)
        assertThat(HarmonyOsFlowCheck.inspect(commands, file, scope)).isEqualTo(HarmonyOsFlowCheck.check(file))
        assertThat(commands).isEqualTo(YamlCommandReader.readCommands(file))
    }

    @Test fun `driver input checks preserve valid bounds dynamic arguments and device-dependent gestures`() {
        check(flow("""
            - launchApp: {arguments: {order: 0, max: 2147483647, active: true, empty: "", name: "熊猫"}}
            - eraseText
            - eraseText: 0
            - eraseText: 10000
            - swipe: {direction: DOWN, duration: 1}
            - swipe: {start: "100,100", end: "101,100"}
            - swipe: {start: "50%,50%", end: "51%,50%"}
            - swipe: {from: {text: Panel}, direction: UP}
        """), "passed")
        for (argument in listOf("2147483648", "'-not-an-option'")) {
            assertThat(codes(check(flow("- launchApp: {arguments: {order: $argument}}"), "blocked")))
                .containsExactly("INVALID_ARGUMENT")
        }
        val dynamic = flow("""
            - launchApp: {arguments: {"${'$'}{NAME}": 1, order: "${'$'}{ORDER}"}}
            - launchApp: {arguments: {order: -1}, optional: true}
            - runFlow: {when: {visible: Next}, commands: [{eraseText: 10001}]}
            - swipe: {direction: DOWN, duration: 0, optional: true}
        """)
        assertThat(codes(check(dynamic, "deferred"))).containsExactly(
            "DYNAMIC_ARGUMENT", "INVALID_ARGUMENT", "INVALID_ARGUMENT", "INVALID_ARGUMENT")
        check(flow("- launchApp: {arguments: {other: '\${VALUE}', order: -1}}"), "blocked")
        check(flow("- runFlow: {when: {platform: iOS}, commands: [{eraseText: 10001}]}"), "passed")
    }

    @Test fun `scroll and animation timeouts keep their command-specific runtime semantics`() {
        for (prefix in listOf("scrollUntilVisible: {element: Next, ", "waitForAnimationToEnd: {")) {
            fun command(timeout: String) = flow("- tapOn: Submit\n- ${prefix}timeout: '$timeout'}")
            assertThat(codes(check(command("next"), "blocked"))).containsExactly("INVALID_TIMEOUT")
            assertThat(codes(check(command("\${TIMEOUT}"), "deferred"))).containsExactly("DYNAMIC_ARGUMENT")
            check(command("-1"), "passed")
            check(command("10000"), "passed")
        }
        check(flow("- scrollUntilVisible: {element: Next, timeout: '10_000'}"), "passed")
        assertThat(codes(check(flow("- waitForAnimationToEnd: {timeout: '10_000'}"), "blocked")))
            .containsExactly("INVALID_TIMEOUT")
    }

    @Test fun `a scroll timeout accepted by the model must remain readable as milliseconds by the executor`() {
        val input = flow("- scrollUntilVisible: {element: Next, timeout: '10_000'}")
        val scroll = HarmonyOsFlowCheck.readCommands(input, FileAccessScope.under(root)).last().scrollUntilVisible!!
        // Exercise the model's runtime conversion without evaluating any JavaScript.
        val engine = mockk<JsEngine>()
        every { engine.evaluateScript("TIMEOUT") } returns "10_000"
        for (raw in listOf("10_000", "\${TIMEOUT}")) {
            val result = scroll.copy(timeout = raw).evaluateScripts(engine)
            assertThat(result.timeout).isEqualTo("10000")
            assertThat(result.timeout.toLong()).isEqualTo(10000L)
        }
        assertThat(scroll.copy(timeout = "+0001").evaluateScripts(engine).timeout).isEqualTo("+0001")
        assertThat(scroll.copy(timeout = "-1").evaluateScripts(engine).timeout)
            .isEqualTo(ScrollUntilVisibleCommand.DEFAULT_TIMEOUT_IN_MILLIS)
        assertThrows<MaestroException.InvalidCommand> { scroll.copy(timeout = "next").evaluateScripts(engine) }
        val animation = WaitForAnimationToEndCommand("-1").evaluateScripts(engine) as WaitForAnimationToEndCommand
        assertThat(animation.timeout).isNull()
        assertThrows<NumberFormatException> { WaitForAnimationToEndCommand("10_000").evaluateScripts(engine) }
    }

    @Test fun `media import checks use the device file rules independently for each command`() {
        for (name in listOf("first.png", "sub/FIRST.png", "report item.png", "测试.png", "audio.txt", "clip.mov")) {
            write(name, "fixture")
        }
        write("empty.png", "")
        for (paths in listOf("empty.png", "audio.txt", "report item.png", "测试.png", "first.png, sub/FIRST.png",
            List(33) { "first.png" }.joinToString())) {
            val result = check(flow("- tapOn: Submit\n- addMedia: [$paths]"), "blocked")
            assertThat(codes(result)).containsExactly("INVALID_MEDIA")
            assertThat(result["diagnostics"][0]["line"].asInt()).isEqualTo(4)
        }
        check(flow("- addMedia: [first.png, clip.mov]\n- addMedia: [sub/FIRST.png]"), "passed")
        check(flow("- addMedia: {files: [empty.png], optional: true}"), "deferred")
        check(flow("- addMedia: [first.png, '\${SECOND}']"), "deferred")
    }

    @Test fun `platform guards and zero repeats only contribute captures if they can run`() {
        for (value in listOf("", " ", "False", "undefined", "null", "0", "-0.0", "0e5")) {
            assertThat(isTruthyConditionValue(value)).isFalse()
        }
        for (value in listOf("true", "NULL", "Undefined", "1", "-1", "NaN", "anything")) {
            assertThat(isTruthyConditionValue(value)).isTrue()
        }
        val location = "{setLocation: {latitude: 1, longitude: 1}}"
        val same = flow("- runFlow: {when: {platform: HarmonyOS}, commands: [$location]}")
        assertThat(codes(check(same, "blocked"))).containsExactly("UNSUPPORTED_COMMAND")
        check(flow("- runFlow: {when: {platform: iOS}, commands: [$location]}"), "passed")
        check(flow("- runFlow: {when: {platform: HarmonyOS, visible: Next}, commands: [$location]}"), "deferred")
        for (guard in listOf("repeat: {times: 0", "runFlow: {when: {platform: iOS}", "runFlow: {when: {true: 'false'}")) {
            for (path in listOf("later", "${'$'}{NAME}")) {
                val input = "- $guard, commands: [{takeScreenshot: '$path'}]}\n- tapOn: Submit\n- assertScreenshot: later"
                assertThat(codes(check(flow(input), "blocked"))).containsExactly("MISSING_SCREENSHOT")
            }
        }
        val possible = flow("- runFlow: {when: {visible: Login}, commands: [{takeScreenshot: later}]}\n- assertScreenshot: later")
        assertThat(codes(check(possible, "deferred"))).containsExactly("RUNTIME_SCREENSHOT")
        val selector = "visible: {text: Submit, index: bad}"
        check(flow("- repeat: {times: 0, while: {platform: iOS, $selector}, commands: [back]}"), "passed")
        check(flow("- repeat: {times: 0, while: {platform: HarmonyOS, $selector}, commands: [back]}"), "blocked")
        check(flow("- runFlow: {when: {true: '\${ENABLED}', $selector}, commands: [back]}"), "deferred")
    }

    @Test fun `visual checks use the native extension rule, decoder and inclusive finite threshold`() {
        val baseline = root.resolve("approved.PNG")
        ImageIO.write(BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB), "png", baseline.toFile())
        val original = Files.readAllBytes(baseline)
        assertThat(normalizeScreenshotPath("foo")).isEqualTo("foo.png")
        assertThat(normalizeScreenshotPath("pic.JpEg")).isEqualTo("pic.JpEg")
        for (value in listOf("-1", "101", "NaN", "Infinity", "-Infinity", "nonsense")) {
            assertThat(screenshotThreshold(value)).isNull()
            val file = flow("- assertScreenshot: { path: approved.PNG, thresholdPercentage: '$value' }")
            assertThat(codes(check(file, "blocked"))).containsExactly("INVALID_THRESHOLD")
        }
        for (value in listOf("0", "95.6", "100")) {
            check(flow("- assertScreenshot: { path: approved.PNG, thresholdPercentage: '$value' }"), "passed")
        }
        assertThat(Files.readAllBytes(baseline)).isEqualTo(original)
        write("bad.png", "not an image")
        assertThat(codes(check(flow("- assertScreenshot: bad"), "blocked"))).containsExactly("INVALID_SCREENSHOT")
        val truncated = root.resolve("partial.png")
        ImageIO.write(BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), "png", truncated.toFile())
        Files.write(truncated, Files.readAllBytes(truncated).copyOf(48))
        assertThrows<IOException> { ImageIO.read(truncated.toFile()) }
        assertThat(codes(check(flow("- assertScreenshot: partial"), "blocked"))).containsExactly("INVALID_SCREENSHOT")
    }

    @Test fun `decode limits use long dimensions and cache only one verdict per path per report`() {
        val first = root.resolve("first.png")
        ImageIO.write(BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB), "png", first.toFile())
        val second = Files.copy(first, root.resolve("second.png"))
        for (checks in listOf(ScreenshotChecks(remainingPixels = 2), ScreenshotChecks(remainingBytes = Files.size(first)))) {
            assertThat(checks.inspect(first)).isEqualTo(ScreenshotChecks.Result.VALID)
            assertThat(checks.inspect(first)).isEqualTo(ScreenshotChecks.Result.VALID)
            assertThat(checks.inspect(second)).isEqualTo(ScreenshotChecks.Result.HEADER_ONLY)
        }
        // A forged IHDR can overflow a 32-bit product. Never allocate its claimed pixel buffer.
        val header = Files.readAllBytes(first)
        val buffer = ByteBuffer.wrap(header)
        buffer.putInt(16, 65_536).putInt(20, 65_536)
        buffer.putInt(29, CRC32().apply { update(header, 12, 17) }.value.toInt())
        Files.write(root.resolve("large.png"), header)
        assertThat(codes(check(flow("- assertScreenshot: large"), "deferred"))).containsExactly("SCREENSHOT_DEFERRED")
    }

    @Test fun `bounded snapshot reader keeps lexical relative input paths and deduplicates existing assets`() {
        val scope = FileAccessScope.under(root)
        val file = flow("- runFlow: sub/review.yaml\n- retry: { file: sub/review.yaml }")
        flow("- assertScreenshot: ../approved\n- addMedia: [clip.mov]", "sub/review.yaml")
        val media = write("sub/clip.mov", "fixture")
        val baseline = root.resolve("approved.png")
        ImageIO.write(BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", baseline.toFile())
        val commands = HarmonyOsFlowCheck.readCommands(file, scope)
        val child = commands[1].runFlowCommand!!.commands
        assertThat(child[2].addMediaCommand!!.mediaPaths).containsExactly("clip.mov")
        assertThat(commands[2].retryCommand!!.config).isNotNull()
        val document = HarmonyOsFlowCheck.inspect(commands, file, scope)
        assertThat(document).isEqualTo(HarmonyOsFlowCheck.check(file))
        assertThat(document["assets"]).isEqualTo(listOf(
            mapOf("kind" to "screenshot", "path" to baseline.toString()),
            mapOf("kind" to "media", "path" to media.toString()),
        ))
        assertThat(HarmonyOsFlowCheck.inspect(YamlCommandReader.readCommands(file), file)).isEqualTo(document)
        assertThrows<PathOutsideScope> { HarmonyOsFlowCheck.readCommands(flow("- runFlow: ../outside.yaml"), scope) }
        val outside = HarmonyOsFlowCheck.readCommands(flow("- assertScreenshot: ../outside"), scope)
        assertThat(HarmonyOsFlowCheck.inspect(outside, file, scope)["status"]).isEqualTo("blocked")
    }

    @Test fun `workspace selection honors globs, tags, order, config and CLI filters`() {
        val first = write("first.yaml", "appId: demo\ntags: [smoke]\n---\n- back\n")
        val next = write(".flows/next.yaml", "appId: demo\ntags: [smoke]\n---\n- launchApp\n")
        val other = write("other.yaml", "appId: demo\ntags: [other]\n---\n- setLocation: { latitude: 1, longitude: 2 }\n")
        write(".flows/draft.yaml", "broken")
        write("config.yml", """
            flows: ['*.yaml', '.flows/*.yaml', '!.flows/draft.yaml']
            excludeTags: [other]
            executionOrder:
              flowsOrder: [next]
        """.trimIndent())
        val selected = HarmonyOsFlowSources(FileAccessScope.everything).select(setOf(root), emptyList(), emptyList(), null)
        assertThat(selected).containsExactly(next, first).inOrder()
        check(root, "passed")
        val config = write("alternative.yml", "flows: ['*.yaml']")
        val report = HarmonyOsFlowCheck.checkInputs(setOf(root), include = listOf("other"), config = config)
        assertThat(report.exitCode).isEqualTo(1)
        assertThat(report.text()).contains(other.toString())
    }

    @Test fun `check command accepts the same tag lists and workspace override as test`() {
        val dir = root.resolve("suite")
        write("suite/config.yaml", "flows: ['draft.yaml']")
        write("suite/first.yaml", "appId: demo\ntags: [live]\n---\n- back\n")
        write("suite/draft.yaml", "appId: demo\ntags: [draft]\n---\n- assertScreenshot: absent\n")
        val config = write("alternative.yml", "flows: ['*.yaml']")
        fun cli(vararg args: String) = CommandLine(App()).execute(
            "--platform", "harmonyos", "harmonyos-check", *args, "--", dir.toString())
        assertThat(cli()).isEqualTo(1)
        assertThat(cli("--config", config.toString(), "--include-tags", "smoke,live")).isEqualTo(0)
        assertThat(cli("--config", config.toString(), "--exclude-tags", "preview,draft")).isEqualTo(0)
        assertThat(cli("--config", config.toString(), "--include-tags", "live,draft")).isEqualTo(1)
        assertThat(cli("--config", config.toString(), "--include-tags", "live", "--exclude-tags", "live")).isEqualTo(1)
    }

    @Test fun `tag-filtered files must parse and supply eager inputs without checking excluded actions`() {
        write("config.yaml", "includeTags: [live]")
        write("live.yaml", "appId: demo\ntags: [live]\n---\n- back\n")
        fun draft(body: String) = write("draft.yaml", "appId: demo\ntags: [draft]\n---\n$body\n")
        draft("- assertScreenshot: absent\n- setLocation: {latitude: 1, longitude: 1}\n- tapOn: {point: 'bad'}")
        check(root, "passed")
        for ((body, code) in listOf("- assertVisble: Typo" to "FLOW_SYNTAX", "- runFlow: gone.yaml" to "MISSING_FLOW",
                "- runScript: gone.js" to "MISSING_SCRIPT", "- addMedia: [gone.jpg]" to "MISSING_MEDIA")) {
            val path = draft(body)
            val result = check(root, "blocked")
            assertThat(codes(result)).containsExactly(code)
            assertThat(result["diagnostics"][0]["file"].asText()).isEqualTo(path.toString())
            assertThrows<ValidationError> { WorkspaceExecutionPlanner.plan(setOf(root), emptyList(), emptyList(), null) }
        }
    }

    @Test fun `bad execution order and malformed glob are input errors at the workspace config`() {
        flow("- back", "first.yaml")
        val config = write("config.yaml", "executionOrder:\n  flowsOrder: [absent,first]\n")
        assertThrows<IllegalStateException> { WorkspaceExecutionPlanner.plan(setOf(root), emptyList(), emptyList(), null) }
        fun verify() {
            val report = HarmonyOsFlowCheck.checkInputs(setOf(root))
            assertThat(report.exitCode).isEqualTo(1)
            assertThat(report.firstErrorCode).isEqualTo("INVALID_INPUT")
            val result = check(root, "blocked")
            assertThat(result["diagnostics"][0]["file"].asText()).isEqualTo(config.toString())
        }
        verify()
        write("config.yaml", "flows: ['[bad']")
        verify()
    }

    @Test fun `directory media checks match native workspace rules and leave single-file execution unchanged`() {
        write("approved.png", "media fixture")
        write("suite/config.yaml", "flows: ['sub/*.yaml']")
        val file = flow("- addMedia: [../../approved.png]", "suite/sub/third.yaml")
        val suite = root.resolve("suite")
        assertThrows<ValidationError> { WorkspaceExecutionPlanner.plan(setOf(suite), emptyList(), emptyList(), null) }
        assertThat(codes(check(suite, "blocked"))).containsExactly("MEDIA_OUTSIDE_WORKSPACE")
        check(file, "passed")
        // The execution planner checks for matching names elsewhere in the workspace.
        write("suite/media/approved.png", "other fixture")
        WorkspaceExecutionPlanner.plan(setOf(suite), emptyList(), emptyList(), null)
        check(suite, "passed")
    }

    @Test fun `step trace needs an agent evidence root and rejects sharding before device selection`() {
        val yaml = flow("- back")
        mockkObject(HarmonyOsSessionSupport) {
            every { HarmonyOsSessionSupport.selectDevice(any(), any()) } throws AssertionError("Unexpected HDC selection")
            for (extra in listOf(emptyArray(), arrayOf("--harmonyos-agent-output", root.resolve("agent").toString(), "--shard-split", "1"))) {
                val rc = CommandLine(App()).execute("--platform", "harmonyos", "test", "--harmonyos-step-trace",
                    *extra, "--", yaml.toString())
                assertThat(rc).isNotEqualTo(0)
            }
            verify(exactly = 0) { HarmonyOsSessionSupport.selectDevice(any(), any()) }
            assertThat(Files.exists(root.resolve("agent"))).isFalse()
        }
    }

    @Test fun `web targets are detected from url on selected entries before any device selection`() {
        val scope = FileAccessScope.under(root)
        val file = write("web.yaml", "url: about:blank\ntags: [web]\n---\n- tapOn: Submit\n")
        assertThat(codes(check(file, "blocked"))).containsExactly("UNSUPPORTED_WEB_FLOW")
        assertThat(HarmonyOsFlowCheck.inspect(HarmonyOsFlowCheck.readCommands(file, scope), file, scope))
            .isEqualTo(HarmonyOsFlowCheck.check(file))
        write("other.yaml", "appId: about:blank\ntags: [mobile]\n---\n- back\n")
        assertThat(codes(check(root, "blocked"))).containsExactly("UNSUPPORTED_WEB_FLOW")
        mockkObject(HarmonyOsSessionSupport) {
            every { HarmonyOsSessionSupport.selectDevice(any(), any()) } throws AssertionError("Unexpected HDC selection")
            assertThat(CommandLine(App()).execute("--platform", "harmonyos", "test",
                "--harmonyos-agent-output", root.resolve("agent").toString(), "--", root.toString())).isEqualTo(1)
            verify(exactly = 0) { HarmonyOsSessionSupport.selectDevice(any(), any()) }
        }
        write("config.yaml", "excludeTags: [web]")
        check(root, "passed")
        check(write("empty.yaml", "url: about:blank\n---\n[]\n"), "blocked")
    }

    @Test fun `limits prevent recursive expansion, repeated diagnostics and oversized input`() {
        val file = flow("- runFlow: sub/child.yaml")
        val child = flow("- retry: { file: ../main.yaml }", "sub/child.yaml")
        val cycle = check(file, "blocked")
        assertThat(codes(cycle)).containsExactly("FLOW_CYCLE")
        assertThat(cycle["diagnostics"][0]["file"].asText()).isEqualTo(child.toString())
        for (i in 0..65) flow(if (i == 65) "- back" else "- runFlow: ${i + 1}.yaml", "$i.yaml")
        assertThat(codes(check(root.resolve("0.yaml"), "blocked"))).contains("LIMIT_EXCEEDED")
        val diagnostics = check(flow("- assertScreenshot: absent\n".repeat(300)), "blocked")
        assertThat(codes(diagnostics).last()).isEqualTo("LIMIT_EXCEEDED")
        assertThrows<FlowCommandLimitExceeded> {
            MaestroFlowParser.parseForInspection(file, header + "- runFlow: { commands: [back, back] }", 2)
        }
        assertThat(codes(check(flow("- " + "z".repeat(100_000)), "blocked"))).containsExactly("FLOW_SYNTAX")
        assertThat(codes(check(write("large.yaml", "x".repeat(4 * 1024 * 1024 + 1)), "blocked"))).containsExactly("LIMIT_EXCEEDED")
    }

    @Test fun `only the real offline subcommand can skip CLI initialization`() {
        fun offline(vararg args: String) = maestro.cli.isOfflineFlowCheck(arrayOf(*args))
        assertThat(offline("--platform", "harmonyos", "harmonyos-check", "--format", "json", "--", "flow.yaml")).isTrue()
        assertThat(offline("harmonyos-check", "--help")).isTrue()
        assertThat(offline("--platform=harmonyos", "harmonyos-check", "--bad")).isTrue()
        assertThat(offline("--device", "harmonyos-check", "test", "sample.yaml")).isFalse()
        assertThat(offline("test", "-e", "KEY=harmonyos-check", "--", "harmonyos-check")).isFalse()
        assertThat(offline("check-syntax", "harmonyos-check")).isFalse()
    }

    @Test fun `read failures and internal faults are distinguished from bad inputs`() {
        val path = root.resolve("absent.yaml")
        check(path, "blocked")
        for (error in listOf(java.nio.file.AccessDeniedException(path.toString()), IllegalStateException("test"))) {
            val report = FlowCheckReport()
            report.guard(path) { throw error }
            assertThat(report.exitCode).isEqualTo(2)
            assertThat(report.document()["status"]).isEqualTo("error")
            assertThat(report.firstErrorCode).isEqualTo("CHECK_ERROR")
        }
    }

    @Test fun `agent rejection before discovery leaves a terminal result with no effects`() {
        val file = flow("- launchApp\n- assertScreenshot: absent")
        val output = root.resolve("agent")
        val runId = UUID.randomUUID().toString()
        val attemptId = UUID.randomUUID().toString()
        mockkObject(HarmonyOsSessionSupport) {
            every { HarmonyOsSessionSupport.selectDevice(any(), any()) } throws AssertionError("Unexpected HDC selection")
            val code = CommandLine(App()).execute("--platform", "harmonyos", "test",
                "--harmonyos-agent-output", output.toString(), "--harmonyos-run-id", runId,
                "--harmonyos-attempt-id", attemptId, file.toString())
            assertThat(code).isEqualTo(1)
            verify(exactly = 0) { HarmonyOsSessionSupport.selectDevice(any(), any()) }
        }
        val result = mapper.readTree(output.resolve("runs/$runId/$attemptId/result.json").toFile())["data"]
        assertThat(result["status"].asText()).isEqualTo("blocked")
        assertThat(result["deviceId"].asText()).isEqualTo("unselected")
        assertThat(result["startedAt"].isNull).isTrue()
        assertThat(result["cleanup"]["state"].asText()).isEqualTo("complete")
        assertThat(result["effects"].asText()).isEqualTo("none")
        assertThat(result["error"]["code"].asText()).isEqualTo("MISSING_SCREENSHOT")
    }

    @Test fun `interactive rejection writes an exclusive no-session receipt only after a durable result`() {
        val output = root.resolve("agent")
        val file = flow("- assertScreenshot: absent")
        val check = HarmonyOsFlowCheck.checkInputs(setOf(file))
        fun reject(id: String, interactive: Boolean) =
            HarmonyOsCliAgentReport.blockedBeforeDevice(output, id, id, 1, "fixture", setOf(file), check, interactive)
        val id = UUID.randomUUID().toString()
        reject(id, true)
        val result = mapper.readTree(output.resolve("runs/$id/$id/result.json").toFile())["data"]
        assertThat(result["status"].asText()).isEqualTo("blocked")
        assertThat(result["startedAt"].isNull && result["failedStepId"].isNull && result["sessionId"].isNull).isTrue()
        assertThat(result["cleanup"]["state"].asText()).isEqualTo("complete")
        assertThat(Files.readAllBytes(output.resolve("$id.not-started"))).isEqualTo(id.toByteArray(Charsets.UTF_8))
        assertThat(Files.exists(output.resolve("$id.interactive"))).isFalse()
        assertThat(Files.exists(output.resolve("$id.released"))).isFalse()
        val ordinary = UUID.randomUUID().toString()
        reject(ordinary, false)
        assertThat(Files.exists(output.resolve("$ordinary.not-started"))).isFalse()
        val taken = UUID.randomUUID().toString()
        val marker = Files.writeString(output.resolve("$taken.not-started"), "previous")
        assertThrows<FileAlreadyExistsException> { reject(taken, true) }
        assertThat(Files.readString(marker)).isEqualTo("previous")
        assertThat(Files.isRegularFile(output.resolve("runs/$taken/$taken/result.json"))).isTrue()
    }

    @Test fun `normal interactive session release never writes a no-session receipt`() {
        val output = root.resolve("agent")
        val file = flow("- back")
        val id = UUID.randomUUID().toString()
        val report = HarmonyOsCliAgentReport.create(output, id, id, 1, "fixture", setOf(file.toFile()), emptyMap())
        report.interactive = HarmonyOsInteractiveRun(output, id)
        report.sessionClosedNormally(report.sessionStarted("fixture"))
        report.finish(true)
        assertThat(Files.isRegularFile(output.resolve("$id.released"))).isTrue()
        assertThat(Files.exists(output.resolve("$id.not-started"))).isFalse()
    }
}
