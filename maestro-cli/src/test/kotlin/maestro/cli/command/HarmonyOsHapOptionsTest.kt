package maestro.cli.command

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.cli.CliError
import maestro.harmonyos.driver.HarmonyOSBundleMetadata
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HarmonyOsHapOptionsTest {
    @TempDir lateinit var root: Path

    private fun settings(tag: String = "run") = HarmonyOsHapOptions().apply {
        hap = Files.writeString(root.resolve("counter.hap"), "test")
        receipts = root.resolve(tag)
        bundle = "org.example.counter"
        sha256 = "a".repeat(64)
        versionCode = 27L
    }

    private fun flow(target: String = "org.example.counter", name: String = "flow.yaml") =
        Files.writeString(root.resolve(name), "appId: $target\n---\n- launchApp\n")

    private fun ok(input: HarmonyOsAppInput, device: String) = HarmonyOsInstallResult(0, mapOf(
        "protocol" to "maestro.harmonyos.app-preparation", "schemaVersion" to 1,
        "deviceIdSha256" to HarmonyOsAppInput.deviceHash(device), "bundleId" to input.bundle,
        "status" to "installed", "cleanup" to "complete", "installationId" to "b".repeat(64),
        "versionCode" to input.versionCode!!, "sha256" to input.sha256,
    ))

    @Test fun `resolve a pinned parameter, create separate receipts and recheck device and entry`() {
        val options = settings()
        val entry = flow("\${APP_ID}")
        val seen = mutableListOf<String>()
        val app = options.prepare(listOf("device1", "device2"), listOf(entry), mapOf("APP_ID" to options.bundle)) { input, id ->
            assertFalse(input.replace)
            seen += id
            ok(input, id)
        }
        assertEquals(listOf("device1", "device2"), seen)
        seen.forEachIndexed { index, id ->
            val text = Files.readString(options.receipts.resolve("device-${index + 1}.json"))
            assertFalse(text.contains(id))
            val receipt = jacksonObjectMapper().readTree(text)
            assertTrue(receipt["accepted"].booleanValue())
            assertEquals(HarmonyOsAppInput.deviceHash(id), receipt["deviceIdSha256"].textValue())
            app.verify(id) { bundle, version ->
                assertEquals(options.bundle, bundle)
                assertEquals(options.versionCode, version)
                "b".repeat(64)
            }
        }
        assertThrows(CliError::class.java) { app.verify("another") { _, _ -> fail("Tried an unrelated device") } }
        assertThrows(CliError::class.java) { app.verify("device1") { _, _ -> "c".repeat(64) } }
        Files.writeString(entry, "appId: org.other\n---\n- back\n")
        assertThrows(CliError::class.java) { app.verify("device1") { _, _ -> "b".repeat(64) } }
    }

    @Test fun `reject incompatible entry and malformed bindings before a device can be modified`() {
        val options = settings()
        val entry = flow()
        for (target in listOf("org.other.app", "\${APP_ID}", "\${foo.bar}")) {
            assertThrows(IllegalArgumentException::class.java) {
                options.prepare(listOf("one"), listOf(entry, flow(target, "other.yaml")), emptyMap()) { _, _ -> fail("install") }
            }
        }
        assertFalse(Files.exists(options.receipts))
        assertThrows(IllegalArgumentException::class.java) {
            options.prepare(listOf("one", "one"), listOf(entry), emptyMap()) { _, _ -> fail("install") }
        }
        Files.createDirectory(options.receipts)
        assertThrows(IllegalArgumentException::class.java) {
            options.prepare(listOf("one"), listOf(entry), emptyMap()) { _, _ -> fail("install") }
        }
    }

    @Test fun `do not hand off a partial batch or trust the exit code alone`() {
        val entry = flow()
        val mutations = listOf("deviceIdSha256" to "other", "cleanup" to "unknown", "sha256" to "forged",
            "versionCode" to 28L, "installationId" to "", "bundleId" to "other", "status" to "failed",
            "protocol" to "different", "schemaVersion" to 2, "error" to mapOf("message" to "private"))
        for ((i, mutation) in mutations.withIndex()) {
            val options = settings("rejected$i")
            val seen = mutableListOf<String>()
            val error = assertThrows(PreparationRejected::class.java) {
                options.prepare(listOf("first", "second", "third"), listOf(entry), emptyMap()) { input, device ->
                    seen += device
                    val actual = ok(input, device)
                    if (device == "first") actual else actual.copy(receipt = actual.receipt + mutation)
                }
            }
            assertFalse(error.cleaned)
            assertEquals(listOf("first", "second"), seen)
            val text = Files.readString(options.receipts.resolve("device-2.json"))
            assertFalse(text.contains("private"))
            assertFalse(jacksonObjectMapper().readTree(text)["accepted"].booleanValue())
        }
        assertThrows(PreparationRejected::class.java) {
            settings().prepare(listOf("device"), listOf(entry), emptyMap()) { input, id -> ok(input, id).copy(exitCode = 1) }
        }
    }

    @Test fun `mismatched artifact version fails before the HDC client is used`() {
        val target = root.resolve("staged.hap")
        ZipOutputStream(Files.newOutputStream(target)).use { out ->
            out.putNextEntry(ZipEntry("module.json"))
            out.write("""{"app":{"bundleName":"org.example.counter","versionCode":3}}""".toByteArray())
            out.closeEntry()
        }
        val input = HarmonyOsAppInput(target, "org.example.counter", HarmonyOsHapOptions.digest(Files.readAllBytes(target)), false, 4)
        val result = input.install(true) { "dummy" }
        assertEquals(1, result.exitCode)
        assertEquals("notStarted", result.receipt["cleanup"])
        assertTrue(result.receipt["error"].toString().contains("versionCode"))
    }

    @Test fun `only proven pre-session and confirmed cleanup failures allow retry`() {
        val entry = flow()
        val cases = listOf(
            Triple("HAP_INPUT_INVALID", "notStarted", true),
            Triple("DEVICE_SELECTION_FAILED", "notStarted", true),
            Triple("SESSION_OPEN_FAILED", "notStarted", false),
            Triple("SESSION_CLEANUP_FAILED", "unknown", false),
            Triple("HAP_INSTALL_FAILED", "complete", true),
        )
        for ((i, test) in cases.withIndex()) {
            val (code, cleanup, clean) = test
            val error = assertThrows(PreparationRejected::class.java) {
                settings("cleanup$i").prepare(listOf("one"), listOf(entry), emptyMap()) { input, id ->
                    HarmonyOsInstallResult(1, ok(input, id).receipt + mapOf(
                        "status" to "failed", "cleanup" to cleanup, "error" to mapOf("code" to code),
                    ))
                }
            }
            assertEquals(clean, error.cleaned)
            assertEquals(code == "HAP_INPUT_INVALID", error.invalidInput)
        }
    }

    @Test fun `honour cancellation before first install and between the last receipt and the Flow`() {
        val entry = flow()
        for (stop in 0..2) {
            var calls = 0
            assertThrows(PreparationCancelled::class.java) {
                settings("stop$stop").prepare(listOf("one", "two"), listOf(entry), emptyMap(), checkStop = {
                    if (calls == stop) throw java.util.concurrent.CancellationException("stop")
                }) { input, id ->
                    calls++
                    ok(input, id)
                }
            }
            assertEquals(stop, calls)
        }
    }

    @Test fun `timestamp change invalidates a same-version reinstall and absent metadata fails closed`() {
        val bundle = "org.example.counter"
        fun stamp(metadata: String) = HarmonyOSBundleMetadata.installationId(metadata, bundle, 10)
        val record = """{"name":"$bundle","versionCode":10,"installTime":100,"updateTime":200}"""
        assertNotEquals(stamp(record), stamp(record.replace("200", "201")))
        assertNotEquals(stamp(record), stamp(record.replace("100", "102")))
        for (invalid in listOf(record.replace("100", "null"), record.replace("200", "0"),
            record.replace(":10,", ":11,"), record.replace(bundle, "org.other"), record.replace("100", "\"100\""))) {
            assertThrows(IllegalArgumentException::class.java) { stamp(invalid) }
        }
    }
}
