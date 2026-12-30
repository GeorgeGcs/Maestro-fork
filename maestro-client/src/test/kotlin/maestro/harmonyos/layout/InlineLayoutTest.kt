package maestro.harmonyos.layout

import com.google.common.truth.Truth.assertThat
import maestro.harmonyos.hdc.HdcClient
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
