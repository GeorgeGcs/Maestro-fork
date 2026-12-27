package maestro.cli.command

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.cli.CliError
import maestro.cli.session.HarmonyOsDevicePool
import maestro.drivers.HarmonyOSDriver
import maestro.orchestra.yaml.MaestroFlowParser
import maestro.utils.FileAccessScope
import picocli.CommandLine.Option
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.util.HexFormat

/** Host-only, opt-in configuration. The parser never obtains these values from Flow YAML. */
internal class HarmonyOsHapOptions {
    @Option(names = ["--harmonyos-prepare-hap"], required = true, description = ["Install a pinned local HAP before executing any Flow."])
    lateinit var hap: Path

    @Option(names = ["--harmonyos-hap-bundle"], required = true)
    lateinit var bundle: String

    @Option(names = ["--harmonyos-hap-version-code"], required = true)
    var versionCode: Long = 0

    @Option(names = ["--harmonyos-hap-sha256"], required = true)
    lateinit var sha256: String

    @Option(names = ["--harmonyos-hap-receipts"], required = true, description = ["Fresh directory for one preparation receipt per device."])
    lateinit var receipts: Path

    @Option(names = ["--harmonyos-hap-replace"], description = ["Explicitly allow replacing the installed target bundle."])
    var replace: Boolean = false

    fun prepare(
        devices: List<String>, entries: Collection<Path>, env: Map<String, String>,
        checkStop: () -> Unit = {},
        install: (HarmonyOsAppInput, String) -> HarmonyOsInstallResult = { input, target -> input.install(true) { target } },
    ): PreparedHarmonyOsApp {
        val files = try {
            validateInputs(devices, entries, env)
        } catch (error: IllegalArgumentException) {
            throw PreparationRejected(error.message.orEmpty(), cleaned = true, invalidInput = true)
        } catch (error: java.io.IOException) {
            throw PreparationRejected("Cannot read entry Flows or create the HAP receipts directory.", cleaned = true, invalidInput = true)
        }
        return prepareDevices(devices, files, checkStop, install)
    }

    private fun validateInputs(devices: List<String>, entries: Collection<Path>, env: Map<String, String>): Map<Path, String> {
        require(devices.isNotEmpty() && devices.distinct().size == devices.size && devices.all(HarmonyOsDevicePool::validDeviceId)) {
            "HAP preparation requires distinct, explicit --device targets."
        }
        require(bundle.matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z0-9_]+)+")) &&
            versionCode > 0 && sha256.matches(Regex("[0-9a-fA-F]{64}"))) {
            "Specify a valid HAP bundle, version code and SHA-256."
        }
        require(hap.isAbsolute && Files.isRegularFile(hap, NOFOLLOW_LINKS) && hap.fileName.toString().endsWith(".hap", true)) {
            "Specify the absolute path of a local .hap file."
        }
        require(entries.isNotEmpty()) { "HAP preparation requires at least one selected entry Flow." }
        val files = entries.distinct().associateWith { file ->
            val bytes = readEntry(file)
            val config = MaestroFlowParser.parseConfigOnly(file, bytes.toString(Charsets.UTF_8), FileAccessScope.everything)
            val variable = Regex("""\$\{([A-Za-z_][A-Za-z_0-9]*)}""").matchEntire(config.appId)?.groupValues?.get(1)
            val target = if (variable == null) config.appId else env[variable]?.takeUnless { variable in config.env }
            require(config.url == null && target == bundle) {
                "Every selected Flow appId must match the prepared HAP. Use a literal or an unambiguous -e binding."
            }
            digest(bytes)
        }
        require(receipts.isAbsolute && Files.notExists(receipts, NOFOLLOW_LINKS)) {
            "Choose a new absolute directory for HAP preparation receipts."
        }
        Files.createDirectories(receipts.parent)
        Files.createDirectory(receipts)
        return files
    }

    private fun prepareDevices(
        devices: List<String>, files: Map<Path, String>, checkStop: () -> Unit,
        install: (HarmonyOsAppInput, String) -> HarmonyOsInstallResult,
    ): PreparedHarmonyOsApp {
        val input = HarmonyOsAppInput(hap, bundle, sha256.lowercase(), replace, versionCode)
        val stamps = mutableMapOf<String, String>()
        // Cancellation here is outside a session. A cancellation inside install() must
        // instead preserve the installer's own cleanup evidence.
        fun checkBetweenDevices() {
            try {
                checkStop()
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw PreparationCancelled(cancelled)
            }
        }
        for ((index, device) in devices.withIndex()) {
            checkBetweenDevices()
            val result = install(input, device)
            val receipt = result.receipt
            val identity = receipt["installationId"] as? String
            val valid = result.exitCode == 0 && receipt["protocol"] == "maestro.harmonyos.app-preparation" &&
                receipt["schemaVersion"] == 1 && receipt["status"] == "installed" && receipt["cleanup"] == "complete" &&
                receipt["deviceIdSha256"] == HarmonyOsAppInput.deviceHash(device) && receipt["bundleId"] == bundle &&
                receipt["versionCode"] == versionCode && receipt["sha256"] == input.sha256 &&
                identity?.matches(Regex("[0-9a-f]{64}")) == true && "error" !in receipt
            val error = (receipt["error"] as? Map<*, *>)?.get("code") as? String
            // Do not archive HDC output, paths, device serials or arbitrary exception text.
            val saved = receipt.filterKeys { it in fields } + mapOf(
                "exitCode" to result.exitCode, "deviceIndex" to index + 1, "accepted" to valid, "errorCode" to error,
            )
            Files.write(receipts.resolve("device-${index + 1}.json"), json.writeValueAsBytes(saved), CREATE_NEW)
            if (!valid) {
                // A stage or discovery failure precedes the first device lease. Never infer
                // release from an arbitrary "notStarted" value returned by an installer.
                val beforeLease = receipt["cleanup"] == "notStarted" &&
                    error in setOf("HAP_INPUT_INVALID", "DEVICE_SELECTION_FAILED")
                val confirmed = receipt["protocol"] == "maestro.harmonyos.app-preparation" && receipt["schemaVersion"] == 1 &&
                    receipt["deviceIdSha256"] == HarmonyOsAppInput.deviceHash(device) &&
                    receipt["status"] == "failed" && result.exitCode != 0
                throw PreparationRejected(
                    "HAP preparation failed for device ${index + 1}: ${error ?: "INVALID_RECEIPT"}. No Flow was started.",
                    cleaned = confirmed && (beforeLease || receipt["cleanup"] == "complete"),
                    invalidInput = error == "HAP_INPUT_INVALID" && beforeLease,
                )
            }
            stamps[device] = checkNotNull(identity)
        }
        checkBetweenDevices()
        return PreparedHarmonyOsApp(bundle, versionCode, stamps, files)
    }

    companion object {
        private val json = jacksonObjectMapper()
        private val fields = setOf("protocol", "schemaVersion", "deviceIdSha256", "bundleId", "versionCode",
            "sha256", "status", "cleanup", "installationId")
        internal fun digest(input: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input))
        internal fun readEntry(path: Path): ByteArray {
            val limit = 8 * 1024 * 1024
            require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Expected a regular Flow entry for HAP preparation." }
            val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
            require(bytes.size <= limit) { "Entry exceeds the HAP preparation input limit." }
            return bytes
        }
    }
}

internal class PreparationCancelled(val original: java.util.concurrent.CancellationException) : RuntimeException(original)

internal class PreparationRejected(
    message: String, val cleaned: Boolean, val invalidInput: Boolean = false,
) : IllegalArgumentException(message)

internal class PreparedHarmonyOsApp(
    private val bundle: String, private val version: Long,
    private val stamps: Map<String, String>, private val files: Map<Path, String>,
) {
    fun verify(device: String, driver: HarmonyOSDriver) = verify(device, driver::installedAppIdentity)

    fun verify(device: String, read: (String, Long) -> String) {
        val stamp = stamps[device] ?: throw CliError("The selected device did not take part in HAP preparation.")
        if (read(bundle, version) != stamp) throw CliError("The target app changed after HAP preparation. No Flow was started.")
        files.forEach { (file, expected) ->
            if (HarmonyOsHapOptions.digest(HarmonyOsHapOptions.readEntry(file)) != expected) {
                throw CliError("An entry Flow changed during HAP preparation. No Flow was started.")
            }
        }
    }
}
