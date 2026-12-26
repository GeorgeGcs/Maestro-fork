package maestro.cli.harmonyos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.google.common.truth.Truth.assertThat
import maestro.cli.isOfflineFlowCheck
import maestro.utils.TempFileHandler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

class HarmonyOsFlowImpactTest {
    private val temp = TempFileHandler()
    private val root = temp.createTempDirectory("flow-impact-").toPath().toAbsolutePath()
    private val mapper = jacksonObjectMapper()
    private val header = "appId: example.demo\n---\n"

    @AfterEach fun close() = temp.close()

    private fun put(name: String, yaml: String) {
        val file = root.resolve(name)
        Files.createDirectories(file.parent)
        Files.writeString(file, yaml)
    }

    private fun plan(vararg changed: String, suites: List<String> = listOf("suite"), include: List<String> = emptyList()): JsonNode =
        mapper.valueToTree(HarmonyOsFlowImpact(root).plan(suites.map { Path.of(it) }, changed.map { Path.of(it) }, include))

    private fun group(vararg changed: String) = plan(*changed)["suites"][0]

    @Test fun offlineRoutingUsesTheSubcommandNotThePath() {
        assertThat(isOfflineFlowCheck(arrayOf("--platform", "harmonyos", "harmonyos-impact", "--root", ".", "--suite", "suite"))).isTrue()
        assertThat(isOfflineFlowCheck(arrayOf("harmonyos-impact", "--unknown"))).isTrue()
        assertThat(isOfflineFlowCheck(arrayOf("test", "--", "harmonyos-impact"))).isFalse()
    }

    @Test fun separateSameNamedEntriesKeepEveryCallSiteAndNoAbsolutePaths() {
        val body = "- runFlow: ../shared/left.yaml\n- runFlow: ../shared/right.yaml"
        put("suite/a.yaml", header + body)
        put("recorded/a.yaml", header + "- startRecording: demo\n" + body + "\n- stopRecording")
        put("shared/left.yaml", header + "- runFlow: find.yaml")
        put("shared/right.yaml", header + "- retry: {maxRetries: 1, file: find.yaml}")
        put("shared/find.yaml", header + "- back")
        val result = plan("shared/find.yaml", suites = listOf("suite", "recorded", "suite"))
        assertThat(result.toString()).doesNotContain(root.fileName.toString())
        val suites = result["suites"]
        assertThat(suites.size()).isEqualTo(2)
        for ((index, suite) in suites.withIndex()) {
            assertThat(suite["status"].asText()).isEqualTo("exact")
            assertThat(suite["entries"].size()).isEqualTo(1)
            val entry = suite["entries"][0]
            assertThat(entry["recording"].asBoolean()).isEqualTo(index == 1)
            assertThat(entry["file"].asText()).isEqualTo(suite["suite"].asText() + "/a.yaml")
            assertThat(entry["paths"].size()).isEqualTo(2)
            for (chain in entry["paths"]) {
                assertThat(chain[1]["to"].asText()).isEqualTo("shared/find.yaml")
                assertThat(chain[1]["line"].asInt()).isEqualTo(3)
            }
        }
    }

    @Test fun hookScriptConditionalStepAndGeneratedScreenshotAreDistinct() {
        put("suite/a.yaml", """
            appId: example.demo
            onFlowStart:
              - runScript: ../shared/init.js
            onFlowComplete:
              - runFlow: ../shared/end.yaml
            ---
            - takeScreenshot: during
            - assertScreenshot: during
            - runFlow:
                when:
                  visible: Example
                commands:
                  - runFlow: ../shared/maybe.yaml
        """.trimIndent())
        put("shared/init.js", "throw new Error('must never execute')")
        put("shared/end.yaml", header + "- back")
        put("shared/maybe.yaml", header + "- back")
        val g = group("shared/init.js", "shared/end.yaml", "shared/maybe.yaml")
        assertThat(g["status"].asText()).isEqualTo("exact")
        val refs = g["entries"][0]["paths"].map { it[0] }
        assertThat(refs.map { it["to"].asText() }).containsExactly("shared/init.js", "shared/end.yaml", "shared/maybe.yaml")
        assertThat(refs.first { it["kind"].asText() == "script" }["line"].asInt()).isEqualTo(3)
        assertThat(refs.first { it["to"].asText().endsWith("maybe.yaml") }["conditional"].asBoolean()).isTrue()
    }

    @Test fun mediaAndBaselinePathsAreRelativeToTheContainingFlow() {
        put("suite/a.yaml", header + "- runFlow: shared/child.yaml")
        put("suite/shared/child.yaml", header + "- addMedia: [seed.png]\n- assertScreenshot: golden")
        for (name in listOf("seed", "golden")) {
            ImageIO.write(BufferedImage(4, 5, BufferedImage.TYPE_INT_RGB), "png", root.resolve("suite/shared/$name.png").toFile())
        }
        val g = group("suite/shared/golden.png", "suite/shared/seed.png")
        assertThat(g["status"].asText()).isEqualTo("exact")
        assertThat(g["entries"][0]["paths"].map { it[1]["kind"].asText() }).containsExactly("screenshot", "media")
    }

    @Test fun plannerHonorsOrderAndDoesNotResurrectFilteredFlows() {
        put("suite/config.yaml", "executionOrder:\n  flowsOrder: [first]")
        put("suite/first.yaml", "appId: test\ntags: [ok]\n---\n- back")
        put("suite/skip.yaml", header + "- back")
        val g = plan("suite/first.yaml", include = listOf("ok"))["suites"][0]
        assertThat(g["entries"].size()).isEqualTo(1)
        assertThat(g["entries"][0]["direct"].asBoolean()).isTrue()
        assertThat(g["entries"][0]["ordered"].asBoolean()).isTrue()
        assertThat(group("suite/config.yaml")["status"].asText()).isEqualTo("full")
        assertThat(group("deleted.yaml")["status"].asText()).isEqualTo("full")
        assertThat(group("suite/skip.yaml")["entries"].size()).isEqualTo(2)
    }

    @Test fun unresolvedPathsAndMissingFilesNeverLookLikeNoImpact() {
        put("suite/a.yaml", header + "- runFlow: '${'$'}{CHILD}'")
        assertThat(group()["status"].asText()).isEqualTo("full")
        for (body in listOf("- runFlow: missing.yaml", "- runFlow: a.yaml", "- invalidCommand", "- runFlow: ../../other.yaml")) {
            put("suite/a.yaml", header + body)
            val result = group()
            assertThat(result["status"].asText()).isEqualTo("blocked")
            assertThat(result["reasons"].size()).isGreaterThan(0)
            assertThat(result.toString()).doesNotContain(root.fileName.toString())
        }
        assertThrows<IllegalArgumentException> { group("../outside.yaml") }
        assertThrows<IllegalArgumentException> { plan(suites = List(33) { "suite" }) }
    }

    @Test fun displayLimitDoesNotExcludeTheNextEntry() {
        put("suite/a.yaml", header + "- runFlow: shared/child.yaml\n".repeat(36))
        put("suite/b.yaml", header + "- runFlow: shared/child.yaml")
        put("suite/shared/child.yaml", header + "- back")
        val g = group("suite/shared/child.yaml")
        assertThat(g["status"].asText()).isEqualTo("exact")
        assertThat(g["entries"].map { it["paths"].size() }).containsExactly(32, 1)
        assertThat(g["entries"].count { it["truncated"].asBoolean() }).isEqualTo(1)
    }
}
