package maestro.cli.harmonyos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.cli.CliError
import maestro.orchestra.ApplyConfigurationCommand
import maestro.orchestra.MaestroCommand
import java.io.BufferedReader
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Path

/**
 * Private, single-run channel to the parent editor. Its one-time nonce arrives on stdin,
 * never in the command line, Flow environment, log stream or evidence directory.
 */
internal class HarmonyOsFlowDebug private constructor(private val socket: Socket) : AutoCloseable {
    private val input = socket.getInputStream().bufferedReader(Charsets.UTF_8)
    private val output = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
    private val sources = mutableMapOf<String, Int>()
    private var sequence = 0
    private var watches = emptyList<String>()

    private fun send(data: Any) {
        output.write(mapper.writeValueAsString(data))
        output.newLine()
        output.flush()
    }

    private fun receive(): JsonNode = mapper.readTree(readLineBounded(input, 8192))
        ?: throw IOException("Empty debug response")

    private fun start(token: String) {
        send(mapOf("type" to "hello", "protocol" to 1, "token" to token))
        val hello = receive()
        val names = hello.path("variables")
        if (hello.path("type").asText() != "ready" || !names.isArray || names.size() > 32 ||
            names.any { !it.isTextual || !NAME.matches(it.asText()) }) throw IOException("Invalid debug handshake")
        watches = names.map { it.asText() }.distinct()
    }

    fun source(path: String, hash: String, lines: List<Int>) {
        val id = sources.getOrPut(path) { sources.size + 1 }
        send(mapOf("type" to "source", "id" to id, "path" to path, "hash" to hash, "lines" to lines))
    }

    /** A response is good for exactly one occurrence of a command, including repeated lines. */
    fun before(stack: List<MaestroCommand>, read: (String) -> String?, stopped: () -> Boolean): Boolean {
        val current = stack.last()
        if (current.sourceInfo?.path == null || current.asCommand() is ApplyConfigurationCommand) return true
        val frames = stack.asReversed().mapNotNull { command ->
            val info = command.sourceInfo ?: return@mapNotNull null
            val path = info.path ?: return@mapNotNull null
            val sourceId = sources[Path.of(path).toAbsolutePath().normalize().toString()] ?: return false
            mapOf("source" to sourceId, "line" to info.startLine,
                "command" to (command.asCommand()?.javaClass?.simpleName ?: "Command"))
        }
        return try {
            send(mapOf("type" to "step", "seq" to ++sequence, "frames" to frames))
            awaitDecision(read, stopped)
        } catch (_: IOException) {
            // Driver commands must never run unattended after losing the editor.
            System.err.println("HarmonyOS debug connection lost. Stopping before the next command.")
            false
        }
    }

    private fun awaitDecision(read: (String) -> String?, stopped: () -> Boolean): Boolean {
        var paused = false
        while (!stopped()) {
            val reply = receive()
            if (!reply.path("seq").isInt || reply.path("seq").intValue() != sequence) return false
            when (reply.path("type").asText()) {
                "run" -> return true
                "pause" -> {
                    if (paused) return false
                    paused = true
                    val values = watches.associateWith { name ->
                        if (SENSITIVE.containsMatchIn(name)) "[redacted]"
                        else read(name)?.let { value ->
                            if (value.length > 256 || value.any { it.isISOControl() } ||
                                PRIVATE_VALUE.containsMatchIn(value)) "[redacted]" else value
                        }
                    }
                    send(mapOf("type" to "paused", "seq" to sequence, "variables" to values))
                }
                "wait" -> if (!paused) return false
                else -> return false
            }
        }
        return false
    }

    override fun close() {
        try { socket.close() } catch (_: IOException) { /* the session has already ended */ }
    }

    companion object {
        private val mapper = jacksonObjectMapper()
        private val NAME = Regex("""(?:output\.)?[A-Za-z_][A-Za-z0-9_]{0,63}""")
        private val SENSITIVE = Regex("pass|pwd|secret|token|cookie|auth|credential|key|session|pin|otp|private|^MAESTRO_", RegexOption.IGNORE_CASE)
        private val PRIVATE_VALUE = Regex("""bearer\s|-----BEGIN|eyJ[\w-]{8,}\.|^[a-z0-9_+/=-]{40,}$""", RegexOption.IGNORE_CASE)

        fun connect(port: Int, stdin: BufferedReader = System.`in`.bufferedReader(Charsets.UTF_8)): HarmonyOsFlowDebug {
            val socket = Socket()
            try {
                require(port in 1..65535)
                val token = readLineBounded(stdin, 64)
                require(token.matches(Regex("[0-9a-f]{64}")))
                socket.tcpNoDelay = true
                socket.soTimeout = 15_000
                socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
                return HarmonyOsFlowDebug(socket).also { it.start(token) }
            } catch (_: Exception) {
                runCatching { socket.close() }
                throw CliError("Unable to connect to the HarmonyOS Flow debugger. No commands were started.")
            }
        }

        private fun readLineBounded(reader: BufferedReader, limit: Int): String {
            val text = StringBuilder()
            while (text.length <= limit) {
                val ch = reader.read()
                if (ch < 0) throw IOException("Debug connection closed")
                if (ch == 10) return text.toString()
                text.append(ch.toChar())
            }
            throw IOException("Oversized debug request")
        }
    }
}
