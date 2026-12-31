package maestro.harmonyos.layout

import com.google.common.truth.Truth.assertThat
import maestro.harmonyos.driver.HdcHarmonyOSDevice
import maestro.harmonyos.hdc.HdcClient
import maestro.harmonyos.hdc.HdcException
import java.time.Duration
import maestro.harmonyos.hdc.HdcCommandException
import maestro.harmonyos.hdc.HdcCommandResult
import maestro.harmonyos.hdc.HdcCommandRunner
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat

class InlineLayoutTest {
    private val json = """{"attributes":{"text":"菜单 🚆"},"children":[]}"""
    private val bytes = json.toByteArray()
    private val encoded = Base64.getEncoder().encodeToString(bytes)
    private val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private val path = "/data/local/tmp/maestro-layout-00000000-0000-0000-0000-000000000001.json"
    private val token = "MAESTRO_LAYOUT_00000000-0000-0000-0000-000000000001"
    private fun reply(prefix: String) = "DumpLayout saved\r\n$prefix ${bytes.size} $hash\r\n$encoded\r\n\r\n$prefix done\r\n"

    @Test
    fun `a verified stream uses one dispatch and the original UTF8 layout`() {
        val calls = mutableListOf<String>()
        val reader = HierarchyReader(HdcClient("hdc", HdcCommandRunner { cmd, _ ->
            calls += cmd.last()
            val marker = Regex("MAESTRO_LAYOUT_[0-9a-f-]{36}").find(cmd.last())!!.value
            HdcCommandResult(0, reply(marker), "")
        }), "USB-TEST")
        assertThat(reader.read(true).attributes["text"]).isEqualTo("菜单 🚆")
        assertThat(reader.inlineTransfer).isTrue()
        assertThat(calls).hasSize(1)
        assertThat(calls.single()).contains("dumpLayout")
        assertThat(calls.single()).contains("rm -f")
    }

    @Test
    fun `missing tools and oversized layouts reuse the same remote file`() {
        val calls = mutableListOf<List<String>>()
        val reader = HierarchyReader(HdcClient("hdc", HdcCommandRunner { cmd, _ ->
            calls += cmd
            if ("recv" in cmd) Files.write(Path.of(cmd.last()), bytes)
            HdcCommandResult(0, "", "")
        }), "USB-TEST")
        assertThat(reader.read(true).attributes["text"]).isEqualTo("菜单 🚆")
        assertThat(reader.inlineTransfer).isFalse()
        assertThat(calls).hasSize(3)
        val remote = calls[1][5]
        assertThat(calls[0].last()).contains(remote)
        assertThat(calls[2].last()).contains(remote)
        assertThat(calls.count { "dumpLayout" in it.last() }).isEqualTo(1)
    }

    @Test
    fun `only a bounded and successful display query is used alongside one fresh layout`() {
        val stream = InlineLayout(path, display = true)
        val display = token.replace("LAYOUT", "DISPLAY")
        val ok = "screen size\r\n$display 0\r\n" + reply(token)
        assertThat(stream.command(false).last()).contains("DisplayManagerService")
        assertThat(InlineLayout(path).command(false).last()).doesNotContain("DisplayManagerService")
        assertThat(stream.displayDump(ok)?.trim()).isEqualTo("screen size")
        assertThat(stream.diagnostics(ok)).doesNotContain("screen size")
        assertThat(stream.diagnostics(ok)).doesNotContain(encoded)
        assertThat(stream.read(ok, bytes.size)).isEqualTo(bytes)
        for (bad in listOf(ok + ok, "A".repeat(100_000) + ok, ok.replace("$display 0", "$display 3"), reply(token))) {
            assertThat(stream.displayDump(bad)).isNull()
        }
    }

    @Test
    fun `verified screenshots require one capture and large files reuse that same capture`() {
        for (inline in listOf(true, false)) {
            val calls = mutableListOf<List<String>>()
            val device = HdcHarmonyOSDevice("USB-TEST", HdcClient("hdc", HdcCommandRunner { cmd, _ ->
                calls += cmd
                val script = cmd.last()
                val marker = Regex("MAESTRO_SCREEN_[0-9a-f-]{36}").find(script)?.value
                if ("recv" in cmd) Files.write(Path.of(cmd.last()), bytes)
                val cleanup = Regex("MAESTRO_EXIT_[0-9a-f]{32}=").find(script)?.value
                HdcCommandResult(0, when {
                    inline && marker != null -> reply(marker)
                    cleanup != null -> "${cleanup}0\n"
                    else -> ""
                }, "")
            }))
            assertThat(device.captureScreen(Duration.ofSeconds(2), null, true)).isEqualTo(bytes)
            assertThat(calls.count { "screenCap" in it.last() }).isEqualTo(1)
            assertThat(calls).hasSize(if (inline) 1 else 3)
            if (!inline) {
                val remote = calls[1][5]
                assertThat(calls[0].last()).contains(remote)
                assertThat(calls[2].last()).contains(remote)
            }
        }
    }

    @Test
    fun `corrupt or interrupted screenshots cannot leak or fall back to a different image`() {
        for (status in listOf(0, 123)) {
            val calls = mutableListOf<String>()
            val device = HdcHarmonyOSDevice("USB-TEST", HdcClient("hdc", HdcCommandRunner { cmd, _ ->
                calls += cmd.last()
                val marker = Regex("MAESTRO_SCREEN_[0-9a-f-]{36}").find(cmd.last())?.value
                val cleanup = Regex("MAESTRO_EXIT_[0-9a-f]{32}=").find(cmd.last())?.value
                if (marker == null) HdcCommandResult(0, "${cleanup}0\n", "")
                else HdcCommandResult(status, reply(marker).substringBefore(" done"), if (status == 0) "" else encoded)
            }))
            val error = assertThrows(HdcException::class.java) {
                device.captureScreen(Duration.ofSeconds(2), null, true)
            }
            assertThat(error.message).doesNotContain(encoded)
            assertThat(calls).hasSize(2)
            assertThat(calls.last()).contains("'rm'")
        }
    }

    @Test
    fun `a damaged stream is never accepted as file fallback`() {
        val stream = InlineLayout(path)
        val valid = reply(token)
        val wrapped = valid.replace(encoded, encoded.chunked(20).joinToString("\r\n"))
        assertThat(stream.read(wrapped, bytes.size)).isEqualTo(bytes)
        assertThat(stream.read("File only", bytes.size)).isNull()
        for (bad in listOf(valid.substringBefore("done"), valid + "diagnostic", valid.replace(hash, "0".repeat(64)),
            valid.replace(encoded, "%"+encoded.drop(1)), valid.replace(encoded, encoded.drop(4)), valid + valid)) {
            assertThrows(HierarchyReadException::class.java) { stream.read(bad, bytes.size) }
        }
        assertThrows(HierarchyReadException::class.java) { stream.read(valid, bytes.size - 1) }
        assertThrows(IllegalArgumentException::class.java) { InlineLayout("$path; echo unsafe") }
    }

    @Test
    fun `failed shell cleanup cannot expose the payload or produce a successful tree`() {
        val calls = mutableListOf<String>()
        val reader = HierarchyReader(HdcClient("hdc", HdcCommandRunner { cmd, _ ->
            calls += cmd.last()
            val marker = Regex("MAESTRO_LAYOUT_[0-9a-f-]{36}").find(cmd.last())?.value
            if (marker == null) HdcCommandResult(0, "", "")
            else HdcCommandResult(123, reply(marker).substringBefore("done"), "")
        }), "USB-TEST")
        val error = assertThrows(HdcCommandException::class.java) { reader.read(true) }
        assertThat(error.message).doesNotContain(encoded)
        assertThat(error.result.stdout).doesNotContain(encoded)
        assertThat(calls).hasSize(2)
        assertThat(calls.last()).contains("'rm'")
    }
}
