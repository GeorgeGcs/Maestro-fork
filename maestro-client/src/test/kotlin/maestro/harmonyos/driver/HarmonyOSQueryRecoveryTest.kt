package maestro.harmonyos.driver

import com.google.common.truth.Truth.assertThat
import maestro.drivers.HarmonyOSDriver
import maestro.harmonyos.hdc.HarmonyOSRecoveryJournal
import maestro.harmonyos.hdc.HdcClient
import maestro.harmonyos.hdc.HdcCommandResult
import maestro.harmonyos.hdc.HdcCommandRunner
import maestro.harmonyos.hdc.HdcException
import maestro.harmonyos.hdc.HdcTimeoutException
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import javax.imageio.ImageIO

/** Real driver, device adapter and journal; only the HDC transport is simulated. */
class HarmonyOSQueryRecoveryTest {
    @TempDir lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(strings = ["dumpLayout", "screenCap"])
    fun `timeout leaves only the original query to recover`(query: String) {
        val runner = QueryRunner(query)
        HarmonyOSRecoveryJournal.create(directory.resolve("journal.json"), TARGET, UUID.randomUUID().toString()).use { journal ->
            val hdc = HdcClient("simulated-hdc", runner).withRecoveryJournal(journal)
            val driver = HarmonyOSDriver(TARGET, hdc)
            driver.open()
            assertThat(journal.snapshot().pendingOperations).isEqualTo(0)
            val before = journal.snapshot().temporaryFiles
            runner.inject = true

            val failure = assertThrows(HdcTimeoutException::class.java) {
                if (query == "dumpLayout") driver.waitForAppToSettle(null, null, 1000)
                else driver.waitUntilScreenIsStatic(1000)
            }
            assertThat(failure).isSameInstanceAs(runner.failure)
            assertThat(failure.suppressed).isEmpty()
            assertThat(runner.cleanupAcknowledgements).isEqualTo(0)
            assertThat(journal.snapshot().temporaryFiles).isEqualTo(before + 1)
            assertThat(journal.snapshot().pendingOperations).isEqualTo(1)
            val dispatches = runner.calls
            assertThat(driver.isShutdown()).isTrue()
            assertThrows(HdcTimeoutException::class.java) { driver.inputText("completion hook") }
            assertThrows(HdcTimeoutException::class.java) { driver.takeScreenshot(Buffer(), false) }
            driver.close()
            assertThrows(HdcTimeoutException::class.java) { driver.open() }
            assertThat(runner.calls).isEqualTo(dispatches)
            journal.seal()
            assertThat(journal.snapshot().pendingOperations).isEqualTo(1)
            assertThat(journal.snapshot().issues.map { it.code }).contains("REMOTE_COMPLETION_UNCONFIRMED")
        }
    }

    @ParameterizedTest
    @CsvSource("dumpLayout, DISCONNECT", "screenCap, DISCONNECT", "dumpLayout, EMPTY", "screenCap, EMPTY",
        "screenCap, INNER_ONLY", "DisplayManagerService, DISCONNECT", "rm, DISCONNECT")
    fun `lost receipt freezes the session without a second pending command`(query: String, response: Response) {
        val runner = QueryRunner(query, response)
        HarmonyOSRecoveryJournal.create(directory.resolve("journal.json"), TARGET, UUID.randomUUID().toString()).use { journal ->
            val driver = HarmonyOSDriver(TARGET, HdcClient("simulated-hdc", runner).withRecoveryJournal(journal))
            driver.open()
            val before = journal.snapshot().temporaryFiles
            runner.inject = true
            val first = assertThrows(HdcException::class.java) {
                when (query) {
                    "dumpLayout" -> driver.contentDescriptor(false)
                    "DisplayManagerService" -> driver.deviceInfo()
                    else -> driver.takeScreenshot(Buffer(), false)
                }
            }
            assertThat(first).isNotInstanceOf(HdcTimeoutException::class.java)
            assertThat(runner.cleanupAcknowledgements).isEqualTo(0)
            val dispatches = runner.calls
            assertThat(driver.isShutdown()).isTrue()
            assertThrows(HdcException::class.java) { driver.inputText("after failure") }
            assertThrows(HdcException::class.java) { driver.takeScreenshot(Buffer(), false) }
            driver.close()
            assertThat(runner.calls).isEqualTo(dispatches)
            journal.seal()
            assertThat(journal.snapshot().pendingOperations).isEqualTo(1)
            val createdFiles = if (query == "DisplayManagerService") 0 else 1
            assertThat(journal.snapshot().temporaryFiles).isEqualTo(before + createdFiles)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["dumpLayout", "screenCap"])
    fun `acknowledged rejection dispatches cleanup and allows the next query`(query: String) {
        val runner = QueryRunner(query, Response.REJECT)
        HarmonyOSRecoveryJournal.create(directory.resolve("journal.json"), TARGET, UUID.randomUUID().toString()).use { journal ->
            val driver = HarmonyOSDriver(TARGET, HdcClient("simulated-hdc", runner).withRecoveryJournal(journal))
            driver.open()
            val before = journal.snapshot().temporaryFiles
            runner.inject = true
            assertThrows(HdcException::class.java) {
                if (query == "dumpLayout") driver.contentDescriptor(false) else driver.takeScreenshot(Buffer(), false)
            }
            assertThat(runner.cleanupAcknowledgements).isEqualTo(1)
            assertThat(journal.snapshot().pendingOperations).isEqualTo(0)
            // The journal keeps the reservation until sealing even when rm succeeds.
            assertThat(journal.snapshot().temporaryFiles).isEqualTo(before + 1)
            runner.inject = false
            driver.contentDescriptor(false)
            driver.close()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["snapshot_display", "DisplayManagerService"])
    fun `lost preview receipt cannot dispatch an unscaled fallback`(query: String) {
        val runner = QueryRunner(query, Response.DISCONNECT).apply { inject = true }
        HarmonyOSRecoveryJournal.create(directory.resolve("journal.json"), TARGET, UUID.randomUUID().toString()).use { journal ->
            val device = HdcHarmonyOSDevice(TARGET, HdcClient("simulated-hdc", runner).withRecoveryJournal(journal))
            assertThrows(HdcException::class.java) { device.previewFrame(Duration.ofSeconds(3)) }
            assertThat(runner.calls).isEqualTo(if (query == "snapshot_display") 2 else 1)
            assertThat(journal.snapshot().pendingOperations).isEqualTo(1)
        }
    }

    enum class Response { TIMEOUT, DISCONNECT, EMPTY, INNER_ONLY, REJECT }

    private class QueryRunner(private val query: String, private val response: Response = Response.TIMEOUT) : HdcCommandRunner {
        var inject = false
        var calls = 0
        var cleanupAcknowledgements = 0
        var failure: HdcTimeoutException? = null

        override fun run(command: List<String>, timeout: Duration): HdcCommandResult {
            calls++
            if (command.drop(1) == listOf("list", "targets")) return HdcCommandResult(0, "$TARGET\n", "")
            if (command.size == 7 && command.subList(3, 5) == listOf("file", "recv")) {
                val local = Path.of(command[6])
                if (command[5].endsWith(".png")) {
                    ImageIO.write(BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", local.toFile())
                } else {
                    Files.writeString(local, """{"attributes":{"text":"synthetic"},"children":[]}""")
                }
                return HdcCommandResult(0, "", "")
            }
            check(command.size == 5 && command[3] == "shell") { "Unexpected simulated HDC call" }
            val wrapper = command[4]
            val outer = checkNotNull(Regex("MAESTRO_RECOVERY_[0-9a-f]{32}=").find(wrapper)).value
            val inner = Regex("MAESTRO_EXIT_[0-9a-f]{32}=").find(wrapper)?.value
            if (inject && wrapper.contains(query)) {
                // Preserve the real journal entry; only the transport response is injected.
                when (response) {
                    Response.DISCONNECT -> return HdcCommandResult(0, "[Fail][E001005] Device not found or connected\r\n", "")
                    Response.EMPTY -> return HdcCommandResult(0, "", "")
                    Response.INNER_ONLY -> return HdcCommandResult(0, "[Fail] disconnected\n${checkNotNull(inner)}0\n", "")
                    Response.REJECT -> return HdcCommandResult(0, (inner?.let { "\n${it}1\n" } ?: "") + "\n${outer}1\n", "")
                    Response.TIMEOUT -> Unit
                }
                check(timeout > Duration.ofSeconds(10)) { "Wait window must not truncate the query budget" }
                val error = HdcTimeoutException(timeout)
                failure = error
                throw error
            }
            check(listOf("dumpLayout", "screenCap", "DisplayManagerService", "rm").any(wrapper::contains))
            if (inject && wrapper.contains("rm")) cleanupAcknowledgements++
            val out = if ("DisplayManagerService" in wrapper)
                "[SCREEN SESSION]\nDisplayId: 0\nactiveModes<id, W, H, RS>: 512, 2, 2, 60\nRotation: 0" else ""
            return HdcCommandResult(0, out + (inner?.let { "\n${it}0\n" } ?: "") + "\n${outer}0\n", "")
        }
    }

    companion object { private const val TARGET = "simulated-recovery-target" }
}
