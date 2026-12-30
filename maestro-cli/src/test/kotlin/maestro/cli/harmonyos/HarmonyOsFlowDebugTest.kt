package maestro.cli.harmonyos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.cli.CliError
import maestro.orchestra.MaestroCommand
import maestro.orchestra.SourceInfo
import maestro.orchestra.TakeScreenshotCommand
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HarmonyOsFlowDebugTest {
    private val mapper = jacksonObjectMapper()
    private val token = "a".repeat(64)
    private val path = Path.of("flow.yaml").toAbsolutePath().toString()
    private val command = MaestroCommand(TakeScreenshotCommand("shot")).copy(
        sourceInfo = SourceInfo("- takeScreenshot: shot", path, 1, 3, 2, 1, 23, 22))

    private fun session(editor: (Socket, () -> JsonNode, (String) -> Unit) -> Unit, cli: (HarmonyOsFlowDebug) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val worker = Executors.newSingleThreadExecutor()
            try {
                val result = worker.submit {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val input = socket.getInputStream().bufferedReader()
                        val output = socket.getOutputStream().bufferedWriter()
                        val read = { mapper.readTree(input.readLine()) }
                        val write = { line: String -> output.write(line + "\n"); output.flush() }
                        assertEquals(token, read().get("token").asText())
                        write("""{"type":"ready","variables":["CITY","PASSWORD","output.count","NOTE"]}""")
                        assertEquals("source", read().get("type").asText())
                        editor(socket, read, write)
                    }
                }
                HarmonyOsFlowDebug.connect(server.localPort, (token + "\n").reader().buffered()).use { channel ->
                    channel.source(path, "b".repeat(64), listOf(1))
                    cli(channel)
                }
                result.get(10, TimeUnit.SECONDS)
            } finally { worker.shutdownNow() }
        }
    }

    @Test
    fun `pause captures filtered values only on demand and a stale resume never advances another step`() {
        session({ _, read, reply ->
            val first = read()
            assertFalse(first.has("variables"))
            assertEquals(2, first.path("frames").size())
            reply("""{"type":"pause","seq":1}""")
            val paused = read()
            assertEquals("paused", paused.path("type").asText())
            val values = paused.path("variables")
            assertEquals("Paris", values.path("CITY").asText())
            assertEquals("2", values.path("output.count").asText())
            assertEquals("[redacted]", values.path("PASSWORD").asText())
            assertEquals("[redacted]", values.path("NOTE").asText())
            reply("""{"type":"wait","seq":1}""")
            reply("""{"type":"run","seq":1}""")
            assertEquals(2, read().path("seq").intValue())
            reply("""{"type":"run","seq":1}""")
        }) { channel ->
            assertTrue(channel.before(listOf(command, command), { name ->
                when (name) {
                    "CITY" -> "Paris"
                    "output.count" -> "2"
                    "NOTE" -> "Bearer abc"
                    else -> error("Sensitive binding must not be read")
                }
            }) { false })
            assertFalse(channel.before(listOf(command), { error("not paused") }) { false })
        }
    }

    @Test
    fun `editor loss and stop are fail closed and generated commands do not pause`() {
        for (close in listOf(false, true)) {
            session({ socket, read, reply ->
                read()
                reply("""{"type":"pause","seq":1}""")
                read()
                if (close) socket.close() else reply("""{"type":"stop","seq":1}""")
            }) { channel ->
                assertTrue(channel.before(listOf(command.copy(sourceInfo = null)), { null }) { false })
                assertFalse(channel.before(listOf(command), { null }) { false })
            }
        }
    }

    @Test
    fun `authentication input is bounded and never accepted without a valid nonce`() {
        assertThrows(CliError::class.java) { HarmonyOsFlowDebug.connect(1, "invalid".reader().buffered()) }
        assertThrows(CliError::class.java) { HarmonyOsFlowDebug.connect(1, "0".repeat(65).reader().buffered()) }
    }
}
