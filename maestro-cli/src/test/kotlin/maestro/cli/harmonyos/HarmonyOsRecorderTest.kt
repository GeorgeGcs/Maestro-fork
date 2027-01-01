package maestro.cli.harmonyos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import maestro.Maestro
import maestro.TreeNode
import maestro.drivers.HarmonyOSDriver
import maestro.harmonyos.hdc.HarmonyOSRecoveryJournal
import maestro.harmonyos.hdc.HdcClient
import maestro.harmonyos.hdc.HdcCommandResult
import maestro.harmonyos.hdc.HdcCommandRunner
import maestro.harmonyos.hdc.HdcTimeoutException
import maestro.harmonyos.layout.UitestLayoutParser
import maestro.harmonyos.driver.HarmonyOSDevice
import maestro.harmonyos.driver.HarmonyOSDriverConfig
import maestro.harmonyos.driver.HarmonyOSWebCheck
import maestro.orchestra.Orchestra
import maestro.orchestra.yaml.YamlCommandReader
import maestro.utils.FileAccessScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO

class HarmonyOsRecorderTest {
    @TempDir lateinit var directory: Path
    private val mapper = jacksonObjectMapper()

    private val webEnv = mapOf(
        "MAESTRO_HARMONYOS_ARKWEB_PORT" to "31999",
        "MAESTRO_HARMONYOS_ARKWEB_BUNDLE" to "org.example.recorder",
        "MAESTRO_HARMONYOS_ARKWEB_WEBVIEW_ID" to "second",
        "MAESTRO_HARMONYOS_ARKWEB_PAGE_URL" to "https://example.org/page?private-value",
    )

    private fun webTree(window: String = "42", second: String = "second"): TreeNode {
        fun web(id: String, bounds: String) = TreeNode(mutableMapOf("class" to "Web",
            "hostWindowId" to window, "resource-id" to id, "bounds" to bounds))
        return TreeNode(mutableMapOf("bounds" to "[0,0][80,120]", "bundleName" to "org.example.recorder"),
            listOf(web("first", "[0,0][80,50]"), web(second, "[0,50][80,100]"),
                TreeNode(mutableMapOf("bounds" to "[0,100][80,120]", "bundleName" to "org.other.app"),
                    listOf(web("second", "[0,100][80,120]")))))
    }

    @Test
    fun `web inventory is native and private until an explicit check on this snapshot`() =
        fixture(webEnvironment = webEnv) { recorder, device, _ ->
            device.queryTree = { webTree() }
            val snapshot = json(recorder.previewSnapshot())
            val info = snapshot["webContext"]
            assertThat(info["status"].asText()).isEqualTo("READY")
            assertThat(info["views"].asInt()).isEqualTo(2)
            assertThat(info["view"].asInt()).isEqualTo(2)
            assertThat(info["windows"].asInt()).isEqualTo(1)
            assertThat(info["matches"].asInt()).isEqualTo(1)
            assertThat(snapshot.toString()).doesNotContain("private-value")
            assertThat(device.webChecks).isEqualTo(0)
            val reads = device.reads
            val id = snapshot["snapshotId"].asText()
            assertThat(json(recorder.inspectWeb(id))["status"].asText()).isEqualTo("VERIFIED")
            assertThat(device.webChecks).isEqualTo(1)
            assertThat(device.reads).isEqualTo(reads + 1)
            device.queryTree = { webTree("43") }
            assertThat(assertThrows<RecorderError> { recorder.inspectWeb(id) }.code).isEqualTo("STALE_SNAPSHOT")
            assertThat(device.webChecks).isEqualTo(1)
            val agent = json(recorder.snapshot())
            assertThat(agent.has("webContext")).isFalse()
            assertThrows<RecorderError> { recorder.inspectWeb(agent["snapshotId"].asText()) }
            assertThrows<RecorderError> { recorder.inspectWeb(id) }
            assertThat(device.inputs).isEmpty()
        }

    @Test
    fun `incomplete ambiguous or unrelated web bindings never probe`() {
        fun status(options: Map<String, String>, tree: TreeNode = webTree()) =
            HarmonyOsWebPreview("org.example.recorder", options).describe(tree)?.get("status")
        assertThat(status(emptyMap())).isEqualTo("NOT_CONFIGURED")
        assertThat(status(webEnv - "MAESTRO_HARMONYOS_ARKWEB_PAGE_URL")).isEqualTo("CONFIG_INVALID")
        assertThat(status(webEnv.filterKeys { !it.endsWith("_PAGE_URL") && !it.endsWith("_WEBVIEW_ID") })).isEqualTo("TARGET_REQUIRED")
        assertThat(status(webEnv + ("MAESTRO_HARMONYOS_ARKWEB_BUNDLE" to "org.other.app"))).isEqualTo("OTHER_APP")
        assertThat(status(webEnv, webTree(""))).isEqualTo("WINDOW_UNKNOWN")
        assertThat(status(webEnv, webTree(second = "third"))).isEqualTo("NOT_FOUND")
        fixture(webEnvironment = webEnv + ("MAESTRO_HARMONYOS_ARKWEB_WEBVIEW_ID" to "first")) { recorder, device, _ ->
            device.queryTree = { webTree(second = "first") }
            val snapshot = json(recorder.previewSnapshot())
            assertThat(snapshot["webContext"]["status"].asText()).isEqualTo("AMBIGUOUS")
            val reads = device.reads
            assertThrows<RecorderError> { recorder.inspectWeb(snapshot["snapshotId"].asText()) }
            assertThat(device.webChecks).isEqualTo(0)
            assertThat(device.reads).isEqualTo(reads)
        }
    }

    @Test
    fun `snapshot provides real pixel dimensions and hierarchical selectable nodes`() = fixture { recorder, _, _ ->
        val snapshot = json(recorder.snapshot())
        assertThat(snapshot["width"].asInt()).isEqualTo(80)
        assertThat(snapshot["height"].asInt()).isEqualTo(120)
        assertThat(snapshot["screenshot"]["mimeType"].asText()).isEqualTo("image/png")
        val input = snapshot["nodes"].first { it["resourceId"].asText() == "field.[1]" }
        assertThat(input["parentId"].asText()).isEqualTo("0")
        assertThat(input["bounds"]["left"].asInt()).isEqualTo(5)
        assertThat(input["hintText"].asText()).isEqualTo("请输入姓名")
    }

    @Test
    fun `only editor nodes in the chosen app qualify for suggestions including through unbounded parents`() =
        fixture { recorder, device, _ ->
            val leaf = TreeNode(mutableMapOf("bounds" to "[5,5][75,30]", "text" to "Details"))
            fun branch(bundle: String) = TreeNode(mutableMapOf("bundleName" to bundle), listOf(leaf.copy()))
            device.queryTree = {
                TreeNode(mutableMapOf("bounds" to "[0,0][80,120]"), listOf(
                    leaf, branch("org.example.recorder"), branch("org.other.app"),
                    TreeNode(mutableMapOf("bundleName" to "org.example.recorder"), listOf(branch("org.other.app"))),
                ))
            }
            val nodes = json(recorder.previewSnapshot())["nodes"]
            assertThat(nodes.map { it["inApp"].asBoolean() }).containsExactly(false, false, true, false, false).inOrder()
            assertThat(nodes.toString()).doesNotContain("org.other.app")
            assertThat(json(recorder.snapshot())["nodes"].any { it.has("inApp") }).isFalse()
        }

    @Test
    fun `editor snapshots include other text matches without extending agent snapshots`() = fixture { recorder, device, _ ->
        device.queryTree = {
            TreeNode(mutableMapOf("bounds" to "[0,0][80,120]"), listOf(
                TreeNode(mutableMapOf("bounds" to "[5,5][75,30]", "text" to "Confirm")),
                TreeNode(mutableMapOf("bounds" to "[5,35][75,65]", "accessibilityText" to "confirm", "error" to "Check input")),
            ))
        }
        val agent = json(recorder.snapshot())["nodes"][2]
        assertThat(agent.has("accessibilityText")).isFalse()
        assertThat(agent.has("error")).isFalse()
        val snapshot = json(recorder.previewSnapshot())
        assertThat(snapshot["nodes"][2]["accessibilityText"].asText()).isEqualTo("confirm")
        assertThat(snapshot["nodes"][2]["error"].asText()).isEqualTo("Check input")
        assertThat(assertThrows<RecorderError> { recorder.action(nodeAction("tapOn", snapshot, "0.0")) }.code)
            .isEqualTo("AMBIGUOUS_SELECTOR")
        assertThat(device.commands).isEmpty()
    }

    @Test
    fun `watch uses literal Maestro matches including hidden duplicates and never sends a new device command`() =
        fixture { recorder, device, _ ->
            fun row(x: Int, label: String, id: String = "row.a") = TreeNode(mutableMapOf(
                "class" to "Button", "resource-id" to id, "text" to label, "bounds" to "[$x,5][${x+30},25]"))
            fun show(vararg children: TreeNode): JsonNode {
                device.queryTree = { TreeNode(mutableMapOf("bounds" to "[0,0][80,120]",
                    "bundleName" to "org.example.recorder"), children.toList()) }
                return json(recorder.previewSnapshot())
            }
            val initial = show(row(0, "选择"), row(40, "选择", "row.b"))
            val request = json(mapOf("snapshotId" to initial["snapshotId"], "nodeId" to "0.0", "selectorSource" to "resource-id"))
            val reads = device.reads
            val pinned = json(recorder.watchSelector(request))
            assertThat(pinned["status"].asText()).isEqualTo("UNIQUE")
            assertThat(device.reads).isEqualTo(reads)
            val new = show(row(0, "选择", "row.b"), row(40, "Select"))["selectorHealth"]
            assertThat(new["status"].asText()).isEqualTo("UNIQUE")
            assertThat(new["labelChanged"].asBoolean()).isTrue()
            assertThat(new["moved"].asBoolean()).isTrue()
            assertThat(new.toString()).doesNotContain("Select")
            assertThat(assertThrows<RecorderError> { recorder.watchSelector(request) }.code).isEqualTo("STALE_SNAPSHOT")
            // A dot is literal. ID matching is case-insensitive and also matches the short suffix.
            assertThat(show(row(0, "选择", "rowXa"))["selectorHealth"]["status"].asText()).isEqualTo("MISSING")
            // An unrelated sibling changes the path, but not the actual hit point.
            val unchanged = show(row(40, "clock", "time"), row(0, "选择"))["selectorHealth"]
            assertThat(unchanged["moved"].asBoolean()).isFalse()
            assertThat(unchanged["labelChanged"].asBoolean()).isFalse()
            val labelled = row(0, "").also { it.attributes["accessibilityText"] = "选择" }
            assertThat(show(labelled)["selectorHealth"]["labelChanged"].asBoolean()).isFalse()
            val replacedLabel = row(0, "").also { it.attributes["accessibilityText"] = "Pick" }
            assertThat(show(replacedLabel)["selectorHealth"]["labelChanged"].asBoolean()).isTrue()
            assertThat(show(row(0, "选择").copy(enabled = false))["selectorHealth"]["status"].asText()).isEqualTo("DISABLED")
            val replaced = row(0, "选择").also { it.attributes["class"] = "Text" }
            assertThat(show(replaced)["selectorHealth"]["status"].asText()).isEqualTo("CHANGED")
            val hidden = TreeNode(mutableMapOf("resource-id" to "pkg/ROW.A"), listOf(row(40, "child", "other")))
            assertThat(show(hidden)["selectorHealth"]["status"].asText()).isEqualTo("HIDDEN")
            val duplicate = show(row(0, "选择"), hidden)["selectorHealth"]
            assertThat(duplicate["status"].asText()).isEqualTo("AMBIGUOUS")
            assertThat(duplicate["count"].asInt()).isEqualTo(2)
            val covered = show(row(0, "选择"), row(0, "遮挡", "overlay"))
            assertThat(covered["selectorHealth"]["status"].asText()).isEqualTo("COVERED")
            recorder.watchSelector(json(mapOf("snapshotId" to covered["snapshotId"], "clear" to true)))
            assertThat(show(row(0, "选择")).has("selectorHealth")).isFalse()
            assertThat(device.commands.none { "uiInput" in it }).isTrue()
        }

    @Test
    fun `watch is editor only and detects a change of WebView even when the label stays unique`() =
        fixture { recorder, device, _ ->
            fun view(id: String, bundle: String) = TreeNode(mutableMapOf("bundleName" to bundle,
                "hostWindowId" to "2", "class" to "Web", "resource-id" to id, "bounds" to "[0,0][80,120]"),
                listOf(TreeNode(mutableMapOf("text" to "Confirm", "bounds" to "[1,1][50,20]"))))
            fun request(frame: JsonNode) =
                json(mapOf("snapshotId" to frame["snapshotId"], "nodeId" to "0.0", "selectorSource" to "text"))
            device.queryTree = { view("main", "org.example.recorder") }
            val agent = json(recorder.snapshot())
            assertThat(agent.has("selectorWatchVersion")).isFalse()
            assertThrows<RecorderError> { recorder.watchSelector(request(agent)) }
            recorder.watchSelector(request(json(recorder.previewSnapshot())))
            device.queryTree = { view("second", "org.example.recorder") }
            assertThat(json(recorder.previewSnapshot())["selectorHealth"]["status"].asText()).isEqualTo("WEB_CHANGED")
            device.queryTree = { view("other", "org.other.app") }
            val foreign = json(recorder.previewSnapshot())
            assertThat(foreign["selectorHealth"]["status"].asText()).isEqualTo("FOREIGN")
            assertThrows<RecorderError> { recorder.watchSelector(request(foreign)) }
            assertThat(json(recorder.snapshot()).has("selectorHealth")).isFalse()
            device.queryTree = { view("", "org.example.recorder") }
            val unbound = json(recorder.previewSnapshot())
            val unresolved = json(recorder.watchSelector(request(unbound)))
            assertThat(unresolved["status"].asText()).isEqualTo("WEB_UNKNOWN")
            assertThat(json(recorder.previewSnapshot())["selectorHealth"]["status"].asText()).isEqualTo("WEB_UNKNOWN")
        }

    @Test
    fun `preview and action agree on durable ID priority and explicit selection without another layout read`() = fixture { recorder, device, _ ->
        device.queryTree = {
            TreeNode(mutableMapOf("bounds" to "[5,5][75,30]", "resource-id" to "Button(3)@0x1234abcd",
                "text" to "Save", "hintText" to "Keep changes"))
        }
        val frame = json(recorder.previewSnapshot())
        assertThat(frame["selectorPreviewVersion"].asInt()).isEqualTo(1)
        val before = device.reads
        val choices = json(recorder.previewSelector(frame["snapshotId"].asText(), "0"))["candidates"]
        assertThat(choices.map { it["source"].asText() }).containsExactly("text", "hintText").inOrder()
        assertThat(choices[0]["matches"].single().asText()).isEqualTo("0")
        assertThat(choices[0]["unique"].asBoolean()).isTrue()
        assertThat(device.reads).isEqualTo(before)
        val input = nodeAction("tapOn", frame, "0").deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
        input.put("selectorSource", "hintText")
        val action = json(recorder.action(input))
        assertThat(action["yaml"].asText()).contains(choices[1]["yaml"].asText())
        assertThat(action["yaml"].asText()).doesNotContain("1234abcd")
        assertThat(device.commands.count { it.take(3) == listOf("uitest", "uiInput", "click") }).isEqualTo(1)
        assertThat(assertThrows<RecorderError> { recorder.previewSelector(frame["snapshotId"].asText(), "0") }.code)
            .isEqualTo("STALE_SNAPSHOT")
    }

    @Test
    fun `unbounded parent match is counted and ambiguous source cannot select another field`() = fixture { recorder, device, _ ->
        device.queryTree = {
            TreeNode(mutableMapOf("bounds" to "[0,0][80,120]"), listOf(
                TreeNode(mutableMapOf("bounds" to "[5,5][75,30]", "text" to "Save", "resource-id" to "id(123)")),
                // ViewHierarchy drops unbounded leaves but retains parents of on-screen nodes.
                TreeNode(mutableMapOf("text" to "Save"), listOf(TreeNode(mutableMapOf("bounds" to "[2,45][30,65]")))),
                TreeNode(mutableMapOf("text" to "Save")),
            ))
        }
        val frame = json(recorder.previewSnapshot())
        val choices = json(recorder.previewSelector(frame["snapshotId"].asText(), "0.0"))["candidates"]
        assertThat(choices[0]["source"].asText()).isEqualTo("resource-id")
        assertThat(choices[0]["unique"].asBoolean()).isTrue()
        assertThat(choices[1]["count"].asInt()).isEqualTo(2)
        assertThat(choices[1]["matches"].size()).isEqualTo(1)
        assertThat(choices[1]["unique"].asBoolean()).isFalse()
        val input = nodeAction("tapOn", frame, "0.0").deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
        input.put("selectorSource", "text")
        assertThat(assertThrows<RecorderError> { recorder.action(input) }.code).isEqualTo("AMBIGUOUS_SELECTOR")
        assertThat(device.commands).isEmpty()
    }

    @Test
    fun `accessibility candidates require the same extended layout profile for replay`() {
        for (extended in listOf(false, true)) fixture(accessibility = extended) { recorder, device, _ ->
            device.queryTree = {
                TreeNode(mutableMapOf("bounds" to "[5,5][75,30]", "description" to "ignored",
                    "accessibilityText" to "Save", "accessibilityId" to "777"))
            }
            val frame = json(recorder.previewSnapshot())
            val preview = json(recorder.previewSelector(frame["snapshotId"].asText(), "0"))
            assertThat(preview["accessibility"].asBoolean()).isEqualTo(extended)
            if (extended) {
                assertThat(preview["candidates"].single()["source"].asText()).isEqualTo("accessibilityText")
                val response = json(recorder.action(nodeAction("assertVisible", frame, "0")))
                assertThat(response["yaml"].asText()).contains("Save")
            } else {
                assertThat(preview["candidates"].size()).isEqualTo(0)
                assertThat(assertThrows<RecorderError> { recorder.action(nodeAction("tapOn", frame, "0")) }.code)
                    .isEqualTo("AMBIGUOUS_SELECTOR")
                assertThat(device.commands).isEmpty()
            }
        }
    }

    @Test
    fun `a repeated control uses its uniquely identified container and survives reordering`() =
        fixture { recorder, device, _ ->
            fun show(vararg ids: String): JsonNode {
                device.queryTree = {
                    TreeNode(mutableMapOf("bundleName" to "org.example.recorder", "bounds" to "[0,0][80,120]"),
                        ids.mapIndexed { index, id ->
                            val y = index * 36
                            TreeNode(mutableMapOf("resource-id" to id, "bounds" to "[0,$y][80,${y+34}]"),
                                listOf(TreeNode(mutableMapOf("bounds" to "[5,${y+4}][65,${y+29}]",
                                    "resource-id" to "order.open", "text" to "查看", "class" to "Button"))))
                        })
                }
                return json(recorder.previewSnapshot())
            }
            val initial = show("orderA", "orderB")
            assertThat(initial["scopedSelectorVersion"].asInt()).isEqualTo(1)
            fun request(frame: JsonNode, parent: String = "0.1") = mapOf("snapshotId" to frame["snapshotId"],
                "nodeId" to "0.1.0", "selectorSource" to "resource-id", "parentNodeId" to parent)
            val reads = device.reads
            val scoped = json(recorder.previewSelector(initial["snapshotId"].asText(), "0.1.0"))["scoped"]
            assertThat(scoped.map { it["source"].asText() }).containsExactly("resource-id", "text")
            assertThat(scoped.first()["parentNodeId"].asText()).isEqualTo("0.1")
            assertThat(json(recorder.watchSelector(json(request(initial))))["status"].asText()).isEqualTo("UNIQUE")
            assertThat(device.reads).isEqualTo(reads)
            val moved = show("orderB", "orderA")["selectorHealth"]
            assertThat(moved["status"].asText()).isEqualTo("UNIQUE")
            assertThat(moved["moved"].asBoolean()).isTrue()
            assertThat(show("orderA", "orderC")["selectorHealth"]["status"].asText()).isEqualTo("MISSING")
            assertThat(show("orderB", "orderB")["selectorHealth"]["status"].asText()).isEqualTo("AMBIGUOUS")
            for (type in listOf("assertVisible", "tapOn")) {
                val frame = show("orderA", "orderB")
                val action = json(request(frame) + ("type" to type))
                val result = json(recorder.action(action))
                val yaml = result["yaml"].asText()
                for (field in listOf("childOf:", "orderB", "order.open")) assertThat(yaml).contains(field)
                assertThat(yaml).doesNotContain("orderA")
            }
            assertThat(device.commands.count { it.take(3) == listOf("uitest", "uiInput", "click") }).isEqualTo(1)
            for (id in listOf("ORDERa", "tmp.1700000000000", "Button(2)@0xabcdef", "42")) {
                val frame = show("orderA", id)
                assertThat(json(recorder.previewSelector(frame["snapshotId"].asText(), "0.1.0"))["scoped"].size()).isEqualTo(0)
                assertThat(assertThrows<RecorderError> { recorder.action(json(request(frame) + ("type" to "tapOn"))) }.code)
                    .isEqualTo("AMBIGUOUS_SELECTOR")
            }
            val forged = request(show("orderA", "orderB"), "0.0")
            assertThrows<RecorderError> { recorder.action(json(forged + ("type" to "tapOn"))) }
            val agent = json(recorder.snapshot())
            assertThat(agent.has("scopedSelectorVersion")).isFalse()
            assertThrows<RecorderError> { recorder.action(json(request(agent) + ("type" to "tapOn"))) }
            assertThat(device.commands.count { it.take(3) == listOf("uitest", "uiInput", "click") }).isEqualTo(1)
        }

    @Test
    fun `hidden duplicates and unbounded web hosts do not permit a scoped selector`() =
        fixture { recorder, device, _ ->
            for (mode in listOf("child", "parent", "web", "wrongApp")) {
                val label = TreeNode(mutableMapOf("text" to "Open", "bounds" to "[4,4][45,20]"))
                val group = TreeNode(mutableMapOf("resource-id" to "orderB", "bounds" to "[2,2][60,38]"),
                    // Unbounded leaves are clipped by ViewHierarchy. An unbounded parent with a
                    // visible child remains searchable even though the editor cannot highlight it.
                    listOf(label) + if (mode == "child") listOf(TreeNode(mutableMapOf("text" to "OPEN"),
                        listOf(TreeNode(mutableMapOf("bounds" to "[46,5][55,18]"))))) else emptyList())
                device.queryTree = { TreeNode(mutableMapOf("bundleName" to "org.example.recorder",
                    "bounds" to "[0,0][80,120]"), listOf(
                    TreeNode(mutableMapOf("class" to if (mode == "web") "Web" else "Column",
                        "bundleName" to if (mode == "wrongApp") "other.example" else "org.example.recorder"), listOf(group)),
                    TreeNode(mutableMapOf("text" to "Open", "bounds" to "[4,50][45,70]",
                        "resource-id" to if (mode == "parent") "pkg/orderB" else "other"))
                )) }
                val frame = json(recorder.previewSnapshot())
                val preview = json(recorder.previewSelector(frame["snapshotId"].asText(), "0.0.0.0"))
                assertThat(preview["scoped"].size()).isEqualTo(0)
            }
        }

    @Test
    fun `node tap uses a literal unique selector and executes only once`() = fixture { recorder, device, _ ->
        val snapshot = json(recorder.snapshot())
        val result = json(recorder.action(nodeAction("tapOn", snapshot, "0.1")))
        assertThat(result["yaml"].asText()).contains("id:")
        assertThat(result["yaml"].asText()).contains("retryTapIfNoChange: false")
        assertThat(device.commands.count { it.take(3) == listOf("uitest", "uiInput", "click") }).isEqualTo(1)
        assertThat(assertThrows<RecorderError> { recorder.action(nodeAction("tapOn", snapshot, "0.1")) }.code)
            .isEqualTo("STALE_SNAPSHOT")
    }

    @Test
    fun `changed page is rejected before tapping and old coordinates cannot be used`() = fixture { recorder, device, _ ->
        val snapshot = json(recorder.snapshot())
        device.title = "Different page"
        assertThat(assertThrows<RecorderError> { recorder.action(nodeAction("tapOn", snapshot, "0.1")) }.code)
            .isEqualTo("STALE_SNAPSHOT")
        assertThat(device.commands).isEmpty()
    }

    @Test
    fun `ambiguous node needs explicit coordinate selection`() = fixture { recorder, device, _ ->
        device.duplicateId = "field.[1]"
        val snapshot = json(recorder.snapshot())
        assertThat(assertThrows<RecorderError> { recorder.action(nodeAction("tapOn", snapshot, "0.1")) }.code)
            .isEqualTo("AMBIGUOUS_SELECTOR")
        assertThat(device.commands).isEmpty()
        val response = json(recorder.action(json(mapOf("type" to "tapOn", "snapshotId" to snapshot["snapshotId"].asText(),
            "point" to mapOf("x" to 20, "y" to 50)))))
        assertThat(response["yaml"].asText()).contains("point: \"20,50\"")
        assertThat(device.commands.count { it.take(3) == listOf("uitest", "uiInput", "click") }).isEqualTo(1)
    }

    @Test
    fun `case variants are ambiguous under the Flow selector rules`() = fixture { recorder, device, _ ->
        device.duplicateId = "FIELD.[1]"
        val snapshot = json(recorder.snapshot())
        for (action in listOf("tapOn", "assertVisible")) {
            assertThat(assertThrows<RecorderError> { recorder.action(nodeAction(action, snapshot, "0.1")) }.code)
                .isEqualTo("AMBIGUOUS_SELECTOR")
        }
        assertThat(device.commands).isEmpty()
    }

    @Test
    fun `recorded input preserves Unicode quotes newlines slashes and literal expressions through actual Orchestra`() = fixture { recorder, device, maestro ->
        val texts = listOf("中文 'quoted' \"double\"", "line 1\nline 2", "C:\\work\\", "\${1+1}", "\\\${doNotExecute()}", "成本$42 😀")
        for (text in texts) {
            val response = json(recorder.action(json(mapOf("type" to "inputText", "text" to text))))
            assertThat(device.inputs.last()).isEqualTo(text)
            val replay = directory.resolve("replay-${device.inputs.size}.yaml")
            Files.writeString(replay, "appId: org.example.recorder\n---\n${response["yaml"].asText()}\n")
            val replayDir = Files.createDirectory(directory.resolve("replay-${device.inputs.size}"))
            val result = runBlocking { Orchestra(maestro, artifactsDir = replayDir, scope = FileAccessScope.under(directory))
                .runFlow(YamlCommandReader.readCommands(replay, FileAccessScope.under(directory))) }
            assertThat(result.success).isTrue()
            assertThat(device.inputs.takeLast(2)).containsExactly(text, text).inOrder()
        }
    }

    @Test
    fun `unrepresentable interpolation and invalid action parameters fail before device queries`() = fixture { recorder, device, _ ->
        val invalid = listOf(
            mapOf("type" to "inputText", "text" to "\${outer\${inner}}"),
            mapOf("type" to "inputText", "text" to "\${unfinished"),
            mapOf("type" to "inputText", "text" to "\${a\$b}"),
            mapOf("type" to "takeScreenshot", "name" to "../outside"),
            mapOf("type" to "swipe", "direction" to "UP", "duration" to -1),
            mapOf("type" to "back", "shell" to "ignored"),
        )
        val reads = device.reads
        for (params in invalid) assertThat(assertThrows<RecorderError> { recorder.action(json(params)) }.code).isEqualTo("INVALID_PARAMS")
        assertThat(device.commands).isEmpty()
        assertThat(device.reads).isEqualTo(reads)
    }

    @Test
    fun `launch back swipe assertion and screenshots run through standard YAML commands`() = fixture { recorder, device, _ ->
        val actions = listOf(mapOf("type" to "launchApp"), mapOf("type" to "back"),
            mapOf("type" to "swipe", "direction" to "UP", "duration" to 600),
            mapOf("type" to "assertVisible", "text" to "Ready"), mapOf("type" to "takeScreenshot", "name" to "recorded-page"))
        for (action in actions) {
            val response = json(recorder.action(json(action)))
            assertThat(response["yaml"].asText()).startsWith("- ")
            assertThat(Files.isDirectory(Path.of(response["artifactsDir"].asText()))).isTrue()
        }
        assertThat(device.commands.any { it.take(2) == listOf("aa", "start") }).isTrue()
        assertThat(device.commands.any { it.take(3) == listOf("uitest", "uiInput", "swipe") }).isTrue()
        assertThat(Files.walk(directory).use { paths -> paths.anyMatch { it.fileName.toString() == "recorded-page.png" } }).isTrue()
    }

    @Test
    fun `action failure is preserved and does not retry input`() = fixture { recorder, device, _ ->
        val failure = IllegalStateException("fixture command failed")
        device.failure = failure
        val error = assertThrows<Exception> { recorder.action(json(mapOf("type" to "inputText", "text" to "once"))) }
        assertThat(generateSequence(error as Throwable?) { it.cause }.any { it === failure || it.message == failure.message }).isTrue()
        assertThat(device.commands.count { it.take(3) == listOf("uitest", "uiInput", "text") }).isEqualTo(1)
    }

    @Test
    fun `rotation requires reconnect instead of using cached dimensions`() = fixture { recorder, device, _ ->
        recorder.snapshot()
        device.image = png(120, 80)
        assertThat(assertThrows<RecorderError> { recorder.snapshot() }.code).isEqualTo("ORIENTATION_CHANGED")
    }

    @Test
    fun `non overlapping recognized status bar text may change but cannot be selected or coordinate tapped`() = fixture { recorder, device, _ ->
        device.statusBar = true
        device.changeStatusOnScreenshot = true
        val snapshot = json(recorder.snapshot())
        assertThat(snapshot["nodes"].none { it["resourceId"].asText().contains("StatusBar") }).isTrue()
        assertThat(assertThrows<RecorderError> {
            recorder.action(json(mapOf("type" to "tapOn", "snapshotId" to snapshot["snapshotId"].asText(), "point" to mapOf("x" to 20, "y" to 2))))
        }.code).isEqualTo("INVALID_PARAMS")
        assertThat(device.commands).isEmpty()
        val response = json(recorder.action(nodeAction("assertVisible", snapshot, "0.0.0")))
        assertThat(response["yaml"].asText()).contains("assertVisible")
    }

    @Test
    fun `ignored status bar still participates in selector uniqueness checks`() = fixture { recorder, device, _ ->
        device.statusBar = true
        val snapshot = json(recorder.snapshot())
        device.statusText = "Ready"
        assertThat(assertThrows<RecorderError> { recorder.action(nodeAction("tapOn", snapshot, "0.0.0")) }.code)
            .isEqualTo("STALE_SNAPSHOT")
        assertThat(device.commands).isEmpty()
    }

    @Test
    fun `status bar geometry and new overlapping windows invalidate the snapshot`() {
        for (change in listOf<(Device) -> Unit>({ it.statusBounds = "[0,0][80,10]" }, { it.overlay = true })) fixture { recorder, device, _ ->
            device.statusBar = true
            val snapshot = json(recorder.snapshot())
            change(device)
            assertThat(assertThrows<RecorderError> { recorder.action(nodeAction("tapOn", snapshot, "0.0.1")) }.code)
                .isEqualTo("STALE_SNAPSHOT")
            assertThat(device.commands).isEmpty()
        }
    }

    @Test
    fun `overlapping or unrecognized system windows cannot be excluded from capture stability`() {
        for (change in listOf<(Device) -> Unit>({ it.statusBounds = "[0,0][80,10]" }, { it.statusId = "UnknownSystemContent" })) fixture { recorder, device, _ ->
            device.statusBar = true
            device.changeStatusOnScreenshot = true
            change(device)
            assertThat(assertThrows<RecorderError> { recorder.snapshot() }.code).isEqualTo("UNSTABLE_PAGE")
        }
    }

    @Test
    fun `local snapshot settles despite continuous status updates that prevent global driver stability`() = fixture { recorder, device, maestro ->
        device.statusBar = true
        device.changeStatusOnHierarchy = true
        assertThat(runBlocking { maestro.waitForAppToSettle(appId = "org.example.recorder") }).isNull()
        val snapshot = json(recorder.snapshot())
        assertThat(snapshot["nodes"].any { it["text"].asText() == "Ready" }).isTrue()
        assertThat(device.commands).isEmpty()
    }

    // Use UITest's raw attribute names so this exercises the same parser as the real device.
    private fun webLayout(read: Int, bundle: String = "org.example.recorder", hostType: String = "Web",
                          target: Map<String, String> = emptyMap(), overlay: Boolean = false): TreeNode {
        fun element(type: String, fields: Map<String, String>, vararg children: Map<String, Any>): Map<String, Any> =
            mapOf("attributes" to (mapOf("type" to type, "bounds" to "[1,5][79,110]") + fields), "children" to children.toList())
        val handles = mapOf("accessibilityId" to read.toString(), "hashcode" to "42:$read")
        val content = element("code", handles + mapOf("id" to "sample.code", "text" to "Ready", "enabled" to "true") + target)
        val webRoot = element("rootWebArea", handles + mapOf("id" to "sample.web.document"), content)
        val app = element("root", mapOf("bundleName" to bundle), element(hostType, emptyMap(), webRoot))
        val windows = if (overlay) listOf(app, element("WindowScene", mapOf("bundleName" to "system.dialog"))) else listOf(app)
        return UitestLayoutParser().parse(mapper.writeValueAsString(windows))
    }

    @Test
    fun `reissued UITest web handles preserve app snapshot and selector binding`() = fixture { recorder, device, _ ->
        device.queryTree = { webLayout(it) }
        val before = device.reads
        val snapshot = json(recorder.snapshot())
        assertThat(device.reads - before).isEqualTo(3)
        val selected = snapshot["nodes"].single { it["resourceId"].asText() == "sample.web.document" }
        val response = json(recorder.action(nodeAction("assertVisible", snapshot, selected["nodeId"].asText())))
        assertThat(response["yaml"].asText()).contains("sample.web.document")
        assertThat(device.commands).isEmpty()
    }

    @Test
    fun `changed web target or overlapping window rejects both selector and coordinate actions`() {
        val changes = listOf<Pair<Map<String, String>, Boolean>>(
            mapOf("text" to "Changed") to false, mapOf("bounds" to "[1,20][79,90]") to false,
            mapOf("id" to "new.code") to false, mapOf("enabled" to "false") to false, emptyMap<String, String>() to true)
        for ((changed, overlay) in changes) for (point in listOf(false, true)) fixture { recorder, device, _ ->
            device.queryTree = { webLayout(it) }
            val snapshot = json(recorder.snapshot())
            val selected = snapshot["nodes"].single { it["resourceId"].asText() == "sample.code" }
            device.queryTree = { webLayout(it, target = changed, overlay = overlay) }
            val action = if (point) json(mapOf("type" to "tapOn", "snapshotId" to snapshot["snapshotId"].asText(),
                "point" to mapOf("x" to 10, "y" to 20))) else nodeAction("tapOn", snapshot, selected["nodeId"].asText())
            assertThat(assertThrows<RecorderError> { recorder.action(action) }.code).isEqualTo("STALE_SNAPSHOT")
            assertThat(device.commands).isEmpty()
        }
    }

    @Test
    fun `other bundles and native trees retain their original handle checks`() {
        for ((bundle, host) in listOf("system.dialog" to "Web", "org.example.recorder" to "Stack")) fixture { recorder, device, _ ->
            device.queryTree = { webLayout(1, bundle, host) }
            val snapshot = json(recorder.snapshot())
            device.queryTree = { webLayout(2, bundle, host) }
            val selected = snapshot["nodes"].single { it["resourceId"].asText() == "sample.code" }
            assertThat(assertThrows<RecorderError> { recorder.action(nodeAction("tapOn", snapshot, selected["nodeId"].asText())) }.code)
                .isEqualTo("STALE_SNAPSHOT")
            assertThat(device.commands).isEmpty()
        }
    }

    private fun flutterLayout(
        read: Int, hostId: String = "oh_flutter_1", host: String = "XComponent", type: String = "root",
        hostHandle: Int = 13, target: Map<String, String> = emptyMap(),
    ): TreeNode {
        fun element(type: String, fields: Map<String, String>, vararg children: Map<String, Any>): Map<String, Any> =
            mapOf("attributes" to (mapOf("type" to type, "hostWindowId" to "39", "bounds" to "[1,5][79,110]") + fields),
                "children" to children.toList())
        fun handles(handle: Int) = mapOf("accessibilityId" to handle.toString(), "hashcode" to "39:$handle")
        val button = element("Button", handles(read + 1000) + mapOf("text" to "Add once", "enabled" to "true") + target)
        val surface = element(host, handles(hostHandle) + mapOf("id" to hostId), element(type, handles(read), button))
        return UitestLayoutParser().parse(mapper.writeValueAsString(
            listOf(element("root", mapOf("bundleName" to "org.example.recorder"), surface))))
    }

    @Test
    fun `flutter virtual handles may change between snapshot and text selection`() = fixture { recorder, device, _ ->
        // Keep first-use JSON mapper initialization outside the fixture's 500 ms capture budget.
        val frames = listOf(flutterLayout(1), flutterLayout(2))
        device.queryTree = { frames[it % frames.size] }
        val before = device.reads
        val snapshot = json(recorder.snapshot())
        assertThat(device.reads - before).isEqualTo(3)
        val selected = snapshot["nodes"].single { it["text"].asText() == "Add once" }
        val result = json(recorder.action(nodeAction("assertVisible", snapshot, selected["nodeId"].asText())))
        val yaml = result["yaml"].asText()
        assertThat(yaml).contains("Add once")
        assertThat(yaml.contains("oh_flutter_1")).isFalse()
        assertThat(device.commands).isEmpty()
    }

    @Test
    fun `flutter handle exception requires a known surface and the same owner`() {
        val cases = listOf<(Int) -> TreeNode>(
            { flutterLayout(it, hostId = "oh_flutter_1_extra") }, { flutterLayout(it, hostId = "canvas") },
            { flutterLayout(it, host = "Stack") }, { flutterLayout(it, type = "Column") },
            { flutterLayout(it, target = mapOf("bundleName" to "other.app")) }, { flutterLayout(it, hostHandle = it) })
        for (layout in cases) fixture { recorder, device, _ ->
            val before = layout(1)
            device.queryTree = { before }
            val snapshot = json(recorder.snapshot())
            device.queryTree = { layout(2) }
            val node = snapshot["nodes"].single { it["text"].asText() == "Add once" }
            assertThat(assertThrows<RecorderError> { recorder.action(nodeAction("tapOn", snapshot, node["nodeId"].asText())) }.code)
                .isEqualTo("STALE_SNAPSHOT")
            assertThat(device.commands).isEmpty()
        }
    }

    @Test
    fun `flutter window focus semantics and geometry are still compared before a tap`() {
        for (change in listOf("hostWindowId" to "40", "focused" to "true", "enabled" to "false",
            "accessibilityText" to "Updated", "bounds" to "[1,6][79,110]", "id" to "new", "text" to "Add again")) {
            fixture { recorder, device, _ ->
                val before = flutterLayout(1)
                device.queryTree = { before }
                val snapshot = json(recorder.snapshot())
                device.queryTree = { flutterLayout(2, target = mapOf(change)) }
                val node = snapshot["nodes"].single { it["text"].asText() == "Add once" }
                assertThat(assertThrows<RecorderError> { recorder.action(nodeAction("tapOn", snapshot, node["nodeId"].asText())) }.code)
                    .isEqualTo("STALE_SNAPSHOT")
                assertThat(device.commands).isEmpty()
            }
        }
    }

    @Test
    fun `continuous application changes exhaust the snapshot budget and discard the previous snapshot`() = fixture { recorder, device, _ ->
        val previous = json(recorder.snapshot())
        device.changeAppOnHierarchy = true
        val started = System.nanoTime()
        val failure = assertThrows<RecorderError> { recorder.snapshot() }
        assertThat(failure.code).isEqualTo("UNSTABLE_PAGE")
        assertThat(failure.message).contains("budget")
        assertThat(Duration.ofNanos(System.nanoTime() - started).toMillis()).isLessThan(3000)
        device.changeAppOnHierarchy = false
        assertThat(assertThrows<RecorderError> { recorder.action(nodeAction("tapOn", previous, "0.1")) }.code).isEqualTo("STALE_SNAPSHOT")
        assertThat(device.commands).isEmpty()
    }

    @Test
    fun `completed reads share a deadline and leave the next refresh usable on each timeout boundary`() {
        val clock = AtomicLong()
        fixture(clock::get) { recorder, device, _ ->
            val phases = listOf("initialHierarchy", "settleHierarchy", "screenshot", "verifyHierarchy")
            for ((cutoff, phase) in phases.withIndex()) {
                val previous = json(recorder.snapshot())
                val deadlines = mutableListOf<Long>()
                val calls = mutableListOf<String>()
                device.onRead = { kind, timeout ->
                    calls += kind
                    deadlines += timeout.toMillis()
                    clock.addAndGet(Duration.ofMillis(if (calls.size == cutoff + 1) 501L else 50L).toNanos())
                    assertThat(Thread.currentThread().isInterrupted).isFalse()
                }
                val failure = assertThrows<RecorderSnapshotBoundary> { recorder.snapshot() }
                assertThat(failure.code).isEqualTo("UNSTABLE_PAGE")
                assertThat(failure.message).contains(phase)
                assertThat(calls).containsExactlyElementsIn(listOf("hierarchy", "hierarchy", "screenshot", "hierarchy").take(cutoff + 1)).inOrder()
                assertThat(deadlines).containsExactlyElementsIn((0..cutoff).map { 500L - 50L * it }).inOrder()
                assertThat(assertThrows<RecorderError> { recorder.action(nodeAction("tapOn", previous, "0.1")) }.code).isEqualTo("STALE_SNAPSHOT")
                device.onRead = { _, _ -> }
            }
            assertThat(json(recorder.snapshot())["nodes"].size()).isAtLeast(1)
        }
    }

    @Test
    fun `expiry while a tracked query returns still persists receipts and allows a fresh capture`() {
        val clock = AtomicLong()
        val path = directory.resolve("recovery.json")
        val target = "fixture-device"
        HarmonyOSRecoveryJournal.create(path, target, java.util.UUID.randomUUID().toString()).use { journal ->
            var first = true
            val hdc = HdcClient("fixture-hdc", HdcCommandRunner { args, _ ->
                val ack = Regex("MAESTRO_RECOVERY_[a-f0-9]{32}=").find(args.last())!!.value
                // The runner returns after the recorder's budget. HdcClient must still commit both receipts.
                if (first) { clock.addAndGet(Duration.ofMillis(501).toNanos()); first = false }
                HdcCommandResult(0, "\n${ack}0\n", "")
            }).withRecoveryJournal(journal)
            fixture(clock::get) { recorder, device, _ ->
                device.onRead = { _, timeout -> hdc.shell(target, listOf("uitest", "dumpLayout"), timeout) }
                assertThat(assertThrows<RecorderSnapshotBoundary> { recorder.snapshot() }.code).isEqualTo("UNSTABLE_PAGE")
                recorder.snapshot()
                val saved = mapper.readTree(path.toFile())
                assertThat(saved["operations"].size()).isEqualTo(5)
                assertThat(saved["operations"].all { it["completed"].asBoolean() }).isTrue()
                assertThat(saved["hostCalls"].size()).isEqualTo(5)
                assertThat(saved["hostCalls"].all { it["returned"].asBoolean() && it["stopped"].asBoolean() }).isTrue()
            }
        }
    }

    @Test
    fun `cooperative stop waits for the current read then performs no further device work`() = fixture { recorder, device, _ ->
        val calls = mutableListOf<String>()
        var stop = false
        device.onRead = { kind, _ ->
            calls += kind
            stop = true
            assertThat(Thread.currentThread().isInterrupted).isFalse()
        }
        val stopped = assertThrows<RecorderSnapshotBoundary> { recorder.snapshot { stop } }
        assertThat(stopped.code).isEqualTo("CANCELLED")
        assertThat(calls).containsExactly("hierarchy")
        device.onRead = { _, _ -> }
        recorder.snapshot()
    }

    @Test
    fun `native command timeout without completion prevents any further device read`() = fixture { recorder, device, _ ->
        val calls = mutableListOf<String>()
        val uncertain = HdcTimeoutException(Duration.ofMillis(25))
        device.onRead = { kind, _ -> calls += kind; throw uncertain }
        repeat(2) {
            assertThat(assertThrows<HdcTimeoutException> { recorder.snapshot() }).isSameInstanceAs(uncertain)
        }
        assertThat(calls).containsExactly("hierarchy")
    }

    private fun nodeAction(type: String, snapshot: JsonNode, nodeId: String) = json(mapOf(
        "type" to type, "snapshotId" to snapshot["snapshotId"].asText(), "nodeId" to nodeId))
    private fun json(value: Any): JsonNode = mapper.valueToTree(value)

    private fun fixture(nanoTime: () -> Long = System::nanoTime, accessibility: Boolean = false,
        webEnvironment: Map<String, String> = emptyMap(), block: (HarmonyOsRecorder, Device, Maestro) -> Unit) {
        val device = Device()
        val driver = HarmonyOSDriver(device, HarmonyOSDriverConfig(abilityName = "EntryAbility", accessibilityLayout = accessibility,
            commandTimeout = Duration.ofSeconds(2), settleTimeout = Duration.ofMillis(100), pollInterval = Duration.ofMillis(1)))
        driver.open()
        Maestro(driver).use { maestro -> block(HarmonyOsRecorder(maestro,
            RecorderConfig("fixture-device", "org.example.recorder", "EntryAbility", null, directory),
            snapshotTimeoutMs = 500, snapshotPollMs = 1, nanoTime = nanoTime, webEnvironment = webEnvironment), device, maestro) }
    }

    private class Device : HarmonyOSDevice {
        var webChecks = 0
        override fun inspectWeb(config: HarmonyOSDriverConfig, timeout: Duration): HarmonyOSWebCheck {
            webChecks++
            assertThat(config.arkWebTarget?.webViewId).isEqualTo("second")
            return HarmonyOSWebCheck.VERIFIED
        }
        var title = "Ready"
        var duplicateId: String? = null
        var onRead: (String, Duration) -> Unit = { _, _ -> }
        var queryTree: ((Int) -> TreeNode)? = null
        var reads = 0
        var image = png(80, 120)
        var statusBar = false
        var statusText = "250"
        var statusId = "StatusBarBox"
        var statusBounds = "[0,0][80,4]"
        var changeStatusOnScreenshot = false
        var changeStatusOnHierarchy = false
        var changeAppOnHierarchy = false
        var overlay = false
        private var statusUpdates = 0
        var failure: Exception? = null
        val commands = mutableListOf<List<String>>()
        val inputs = mutableListOf<String>()
        override fun connect() = Unit
        override fun isAvailable() = true
        override fun screenshot(timeout: Duration): ByteArray {
            onRead("screenshot", timeout)
            if (changeStatusOnScreenshot) statusText = (++statusUpdates).toString()
            return image
        }
        override fun hierarchy(timeout: Duration): TreeNode {
            onRead("hierarchy", timeout)
            reads++
            queryTree?.let { return it(reads) }
            if (changeStatusOnHierarchy) statusText = (++statusUpdates).toString()
            if (changeAppOnHierarchy) title = "Changed $reads"
            val input = TreeNode(mutableMapOf("bounds" to "[5,35][75,65]", "resource-id" to "field.[1]", "hintText" to "请输入姓名"), enabled = true)
            val children = mutableListOf(TreeNode(mutableMapOf("bounds" to "[5,5][75,30]", "text" to title)), input)
            duplicateId?.let { id ->
                children += input.copy(attributes = input.attributes.toMutableMap().apply {
                    put("bounds", "[5,70][75,100]")
                    put("resource-id", id)
                })
            }
            if (!statusBar) return TreeNode(mutableMapOf("bounds" to "[0,0][80,120]"), children)
            val app = TreeNode(mutableMapOf("bounds" to "[0,5][80,120]", "bundleName" to "org.example.recorder"), children)
            val bar = TreeNode(mutableMapOf("bounds" to statusBounds, "bundleName" to "com.ohos.sceneboard", "class" to "WindowScene"),
                listOf(TreeNode(mutableMapOf("bounds" to statusBounds, "resource-id" to statusId),
                    listOf(TreeNode(mutableMapOf("bounds" to statusBounds, "text" to statusText))))))
            val windows = mutableListOf(app, bar)
            if (overlay) windows += TreeNode(mutableMapOf("bounds" to "[0,10][80,110]", "bundleName" to "org.example.permissions", "text" to "Permission dialog"))
            return TreeNode(mutableMapOf("bounds" to "[0,0][80,120]"), windows)
        }
        override fun execute(arguments: List<String>, timeout: Duration): String {
            commands += arguments
            failure?.let { throw it }
            if (arguments.take(3) == listOf("uitest", "uiInput", "text")) inputs += arguments[3]
            return when (arguments.take(2)) {
                listOf("aa", "start") -> "start ability successfully."
                listOf("aa", "force-stop") -> "force stop process successfully."
                else -> "No Error"
            }
        }
    }

    companion object {
        private fun png(width: Int, height: Int): ByteArray = ByteArrayOutputStream().use { out ->
            ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out)
            out.toByteArray()
        }
    }
}
