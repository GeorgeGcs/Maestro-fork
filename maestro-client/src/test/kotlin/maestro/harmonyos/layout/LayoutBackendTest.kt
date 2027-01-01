package maestro.harmonyos.layout

import com.google.common.truth.Truth.assertThat
import com.fasterxml.jackson.databind.ObjectMapper
import maestro.harmonyos.driver.HdcHarmonyOSDevice
import maestro.harmonyos.driver.layoutReadBudget
import maestro.harmonyos.driver.StepTransport
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import maestro.harmonyos.hdc.HdcClient
import maestro.harmonyos.hdc.HdcCommandResult
import maestro.harmonyos.hdc.HdcCommandRunner
import maestro.harmonyos.hdc.HdcException
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LayoutBackendTest {
    private val deviceId = "TEST-01"
    private val budget = Duration.ofSeconds(4)

    @Test
    fun `requires a unique forward for the selected target and the UITest endpoint`() {
        val rule = "TEST-01\ttcp:12345 localabstract:uitest_socket   [Forward]"
        assertThat(HdcClient.matchesUitestLayoutForward(rule, deviceId, 12345)).isTrue()
        for (invalid in listOf("[Empty]", rule.replace("TEST-01", "TEST-02"),
            rule.replace("uitest_socket", "another_socket"), rule.replace("[Forward]", "[Reverse]"),
            "$rule\n" + rule.replace("TEST-01", "TEST-02"))) {
            assertThat(HdcClient.matchesUitestLayoutForward(invalid, deviceId, 12345)).isFalse()
        }
    }

    @Test
    fun `a mismatched forward never connects to the loopback listener`() {
        listener().use { server ->
            val fixture = HdcFixture(server.localPort, "OTHER-DEVICE")
            val device = fixture.device()
            device.connect()
            try {
                assertThat(device.hierarchy(budget).attributes["text"]).isEqualTo("HDC")
                server.soTimeout = 100
                org.junit.jupiter.api.Assertions.assertThrows(java.net.SocketTimeoutException::class.java) { server.accept() }
            } finally { device.disconnect() }
        }
    }

    @Test
    fun `required RPC rejects a forward for another device without dumping layout`() {
        val fixture = HdcFixture(12345, "OTHER-DEVICE")
        val device = fixture.device(requireLayoutRpc = true)
        val error = assertThrows(HdcException::class.java) { device.connect() }
        assertThat(error).hasMessageThat().contains("explicit_forward_unavailable")
        assertThat(fixture.dumps).isEqualTo(0)
    }

    @Test
    fun `strict RPC uses only the unspent deadline and optional RPC still reserves the fallback`() {
        val short = Duration.ofMillis(700)
        assertThat(layoutReadBudget(short, required = true)).isEqualTo(short)
        assertThat(layoutReadBudget(short, required = true, concurrentShard = true)).isEqualTo(short)
        assertThat(layoutReadBudget(Duration.ofSeconds(15), required = true, concurrentShard = true)).isEqualTo(Duration.ofSeconds(8))
        assertThat(layoutReadBudget(Duration.ofSeconds(15), required = false, concurrentShard = true)).isEqualTo(Duration.ofSeconds(2))
        assertThat(layoutReadBudget(short, required = false)).isEqualTo(Duration.ofMillis(350))
        assertThat(layoutReadBudget(Duration.ofSeconds(15), required = true)).isEqualTo(Duration.ofSeconds(4))
        assertThat(layoutReadBudget(Duration.ofSeconds(15), required = false)).isEqualTo(Duration.ofSeconds(2))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a slow required layout can finish within the caller budget without a fallback or replay`(shard: Boolean) {
        listener().use { server ->
            val fixture = HdcFixture(server.localPort)
            val device = fixture.device(requireLayoutRpc = true, concurrentShard = shard)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val peer = executor.submit {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val input = socket.getInputStream().buffered()
                        check(String(receiveLayoutFrame(input)).contains("captureLayout"))
                        // Only a concurrent strict shard can exceed the single-device 4 s cap.
                        Thread.sleep(if (shard) 4300 else 2250)
                        socket.getOutputStream().write("""{"result":{"attributes":{"text":"Late"},"children":[]}}""".toByteArray())
                        check(input.read() == -1) { "Unexpected extra request" }
                    }
                }
                device.connect()
                val sample = device.hierarchy(if (shard) Duration.ofSeconds(8) else budget)
                assertThat(sample.attributes["text"]).isEqualTo("Late")
                assertThat(device.lastLayout?.get("backend")).isEqualTo("rpc")
                assertThat(fixture.dumps).isEqualTo(0)
                device.disconnect()
                peer.get(5, TimeUnit.SECONDS)
            } finally {
                device.disconnect()
                executor.shutdownNow()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a failed RPC read closes the socket and honors the fallback policy`(requireLayoutRpc: Boolean) {
        listener().use { server ->
            val fixture = HdcFixture(server.localPort)
            val device = fixture.device(requireLayoutRpc = requireLayoutRpc)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val peer = executor.submit {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val input = socket.getInputStream().buffered()
                        val request = receiveLayoutFrame(input)
                        check(String(request).contains("captureLayout"))
                        socket.getOutputStream().write("""{"exception":"fixture failure"}""".toByteArray())
                        check(input.read() == -1) { "Failed RPC connection was left open" }
                    }
                }
                device.connect()
                repeat(2) {
                    if (requireLayoutRpc) {
                        val error = assertThrows(HdcException::class.java) { device.hierarchy(budget) }
                        assertThat(error).hasMessageThat().contains("rpc_read_failed")
                    } else {
                        assertThat(device.hierarchy(budget).attributes["text"]).isEqualTo("HDC")
                    }
                }
                peer.get(5, TimeUnit.SECONDS)
                assertThat(fixture.dumps).isEqualTo(if (requireLayoutRpc) 0 else 2)
            } finally {
                device.disconnect()
                executor.shutdownNow()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `explicit accessibility missing from RPC is detected once per connection and respects strict RPC`(strict: Boolean) {
        listener().use { server ->
            val fixture = HdcFixture(server.localPort)
            val device = fixture.device(requireLayoutRpc = strict, extended = true)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val peer = executor.submit {
                    server.accept().use { socket ->
                        socket.soTimeout = 4000
                        val input = socket.getInputStream().buffered()
                        check(String(receiveLayoutFrame(input)).contains("captureLayout"))
                        socket.getOutputStream().write("""{"result":{"attributes":{"text":"RPC"}}}""".toByteArray())
                        check(input.read() == -1)
                    }
                }
                device.connect()
                repeat(2) {
                    if (strict) {
                        assertThat(assertThrows(HdcException::class.java) { device.hierarchy(budget) })
                            .hasMessageThat().contains("accessibilityText")
                    } else {
                        assertThat(device.hierarchy(budget).attributes["accessibilityText"]).isEqualTo("Save")
                    }
                }
                device.disconnect()
                peer.get(5, TimeUnit.SECONDS)
                assertThat(fixture.dumps).isEqualTo(if (strict) 0 else 2)
            } finally {
                device.disconnect()
                executor.shutdownNow()
            }
        }
    }

    private fun listener() = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 4000 }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `RPC disconnect retries reads only and never resends a click without a receipt`(confirmed: Boolean) {
        listener().use { server ->
            val fixture = HdcFixture(server.localPort).apply { acknowledge = confirmed }
            val device = fixture.device()
            val executor = Executors.newSingleThreadExecutor()
            val trace = StepTransport(17)
            try {
                val peer = executor.submit {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val input = socket.getInputStream().buffered()
                        check(String(receiveLayoutFrame(input)).contains("captureLayout"))
                    }
                }
                device.connect()
                runBlocking {
                    trace.observe {
                        withContext(Dispatchers.IO) {
                            assertThat(device.hierarchy(budget).attributes["text"]).isEqualTo("HDC")
                            val args = listOf("uitest", "uiInput", "click", "12345", "54321")
                            if (confirmed) device.execute(args, budget)
                            else assertThrows(maestro.harmonyos.driver.HarmonyOSCommandException::class.java) {
                                device.execute(args, budget)
                            }
                        }
                    }
                }
                peer.get(5, TimeUnit.SECONDS)
                assertThat(fixture.clicks).isEqualTo(1)
                assertThat(fixture.dumps).isEqualTo(1)
                val lines = trace.snapshot()
                assertThat(device.lastLayout?.get("backend")).isEqualTo("hdc-file")
                assertThat(device.lastLayout?.get("reason")).startsWith("rpc_read_failed_")
                assertThat(lines.first()).startsWith("step=17 layout=1 rpc=failed reason=rpc_read_failed_")
                assertThat(lines).contains("step=17 layout=1 hdc=ok route=fallback")
                assertThat(lines[lines.lastIndex - 1]).isEqualTo("step=17 input=1 kind=INPUT_TAP receipt=" + if (confirmed) "confirmed" else "unknown")
                assertThat(lines.last()).matches("step=17 metrics fallbackUs=[0-9]+ inputUs=[0-9]+")
                assertThat(lines.dropLast(1).joinToString()).doesNotContain("12345")
            } finally {
                device.disconnect()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `rotation is sent once and read back before success`() {
        listener().use { server ->
            val device = HdcFixture(server.localPort).device()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val peer = executor.submit {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val mapper = ObjectMapper()
                        fun reply(api: String, result: String, rotation: Int? = null) {
                            val request = mapper.readTree(receiveLayoutFrame(socket.getInputStream().buffered()))
                            check(request.path("params").path("api").asText() == api)
                            if (rotation != null) check(request.path("params").path("args").get(0).asInt() == rotation)
                            val id = request.path("request_id").asText()
                            socket.getOutputStream().write("""{"request_id":"$id","result":$result}""".toByteArray())
                        }
                        reply("Driver.create", "\"Driver#1\"")
                        reply("Driver.getDisplayRotation", "0")
                        reply("Driver.setDisplayRotation", "null", 1)
                        reply("Driver.getDisplayRotation", "1")
                    }
                }
                device.connect()
                device.setDisplayRotation(1, budget)
                peer.get(5, TimeUnit.SECONDS)
            } finally {
                device.disconnect()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `the verified socket serves live display dimensions and layouts`() {
        listener().use { server ->
            val device = HdcFixture(server.localPort).device()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val peer = executor.submit {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val input = socket.getInputStream().buffered()
                        val output = socket.getOutputStream()
                        fun respond(api: String, result: String) {
                            val request = String(receiveLayoutFrame(input))
                            check(request.contains(api))
                            output.write("""{"result":$result}""".toByteArray())
                        }
                        respond("Driver.create", "\"Driver#1\"")
                        respond("Driver.getDisplaySize", """{"x":1260,"y":2720}""")
                        respond("captureLayout", """{"attributes":{"text":"RPC"},"children":[]}""")
                        respond("Driver.getDisplaySize", """{"x":2720,"y":1260}""")
                    }
                }
                device.connect()
                assertThat(device.displaySize(budget)).isEqualTo(1260 to 2720)
                assertThat(device.hierarchy(budget).attributes["text"]).isEqualTo("RPC")
                assertThat(device.displaySize(budget)).isEqualTo(2720 to 1260)
                peer.get(5, TimeUnit.SECONDS)
            } finally {
                device.disconnect()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `an ID hit must be unique on the primary screen and release all temporary handles`() {
        listener().use { server ->
            val executor = Executors.newSingleThreadExecutor()
            val device = HdcFixture(server.localPort).device(requireLayoutRpc = true)
            try {
                val peer = executor.submit {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val input = socket.getInputStream().buffered()
                        val output = socket.getOutputStream()
                        val mapper = ObjectMapper()
                        fun respond(api: String, result: Any?, args: List<String>? = null) {
                            val request = mapper.readTree(receiveLayoutFrame(input))
                            val params = request["params"]
                            check(params["api"].asText() == api)
                            if (args != null) check(params["args"].map { it.asText() } == args)
                            output.write(mapper.writeValueAsBytes(mapOf("result" to result)))
                        }
                        repeat(6) { index ->
                            respond("On.id", "On#$index", listOf("open"))
                            if (index == 0) respond("Driver.create", "Driver#1")
                            val matches = when (index) {
                                0 -> null
                                1 -> listOf("Component#1", "Component#2")
                                else -> listOf("Component#3")
                            }
                            respond("Driver.findComponents", matches, listOf("On#$index"))
                            if (index >= 2) respond("Component.getId", if (index == 2) "other" else "open")
                            if (index >= 3) respond("Component.getBounds", mapOf(
                                "left" to 10, "top" to 10, "right" to if (index == 3) 800 else 30, "bottom" to 70,
                                "displayId" to if (index == 4) 1 else 0))
                            respond("BackendObjectsCleaner", null, listOf("On#$index") + matches.orEmpty())
                        }
                        respond("On.id", null)
                    }
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        check(String(receiveLayoutFrame(socket.getInputStream().buffered())).contains("captureLayout"))
                        socket.getOutputStream().write("""{"result":{"attributes":{"text":"fresh"},"children":[]}}""".toByteArray())
                    }
                }
                device.connect()
                fun lookup(id: String) = device.confirmsVisibleId(id, 400, 800, budget,
                    maestro.harmonyos.driver.HarmonyOSIdQuery.ALWAYS)
                assertThat(lookup("a.*")).isFalse()
                repeat(5) { assertThat(lookup("open")).isFalse() }
                assertThat(lookup("open")).isTrue()
                // Unknown/unsupported selector result deactivates point queries, not the required RPC channel.
                assertThat(lookup("open")).isFalse()
                assertThat(lookup("open")).isFalse()
                assertThat(device.hierarchy(budget).attributes["text"]).isEqualTo("fresh")
                assertThat(device.hasUnconfirmedWork()).isFalse()
                peer.get(5, TimeUnit.SECONDS)
            } finally {
                device.disconnect()
                executor.shutdownNow()
            }
        }
    }

    private inner class HdcFixture(private val port: Int, private val owner: String = deviceId) {
        var dumps = 0
        var clicks = 0
        var acknowledge = false

        fun device(requireLayoutRpc: Boolean = false, extended: Boolean = false, concurrentShard: Boolean = false): HdcHarmonyOSDevice {
            val runner = HdcCommandRunner { command, _ ->
                val response = when {
                    command.last().let { it.contains("uiInput") && it.contains("click") } -> {
                        clicks++
                        val marker = Regex("MAESTRO_EXIT_[a-f0-9]+=").find(command.joinToString(" "))!!.value
                        if (acknowledge) "No Error\n${marker}0\n" else "No Error"
                    }
                    command.drop(1) == listOf("list", "targets") -> deviceId
                    command.drop(1) == listOf("fport", "ls") -> "$owner tcp:$port localabstract:uitest_socket [Forward]"
                    command.last().startsWith("'uitest' 'dumpLayout'") -> {
                        check(command.last().contains("'-e' 'accessibility'") == extended)
                        dumps++; "layout saved"
                    }
                    command.getOrNull(3) == "file" && command.getOrNull(4) == "recv" -> {
                        Files.writeString(Path.of(command.last()), if (extended) """{"attributes":{"accessibilityText":"Save"}}"""
                            else """{"attributes":{"text":"HDC"},"children":[]}""")
                        "FileTransfer finish"
                    }
                    command.last().startsWith("'rm' '-f'") -> ""
                    else -> error("Unexpected HDC command: $command")
                }
                HdcCommandResult(0, response, "")
            }
            return HdcHarmonyOSDevice(deviceId, HdcClient("hdc", runner), port, requireLayoutRpc = requireLayoutRpc,
                accessibilityLayout = extended, concurrentShard = concurrentShard)
        }
    }
}
