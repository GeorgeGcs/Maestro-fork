package maestro.harmonyos.layout

import maestro.TreeNode
import maestro.harmonyos.hdc.HdcClient
import maestro.harmonyos.hdc.HdcCommandCategory
import maestro.harmonyos.hdc.HdcCommandException
import maestro.harmonyos.hdc.HdcCommandResult
import maestro.harmonyos.hdc.HdcException
import maestro.harmonyos.hdc.HdcTimeoutException
import maestro.utils.TempFileHandler
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Duration

/**
 * Reads a fresh dump using the OpenHarmony UITest `dumpLayout -p` interface.
 * Dump and transfer can share a deadline; cleanup has its own bounded allowance.
 */
class HierarchyReader(
    private val hdc: HdcClient,
    private val deviceId: String,
    private val parser: UitestLayoutParser = UitestLayoutParser(),
    private val commandTimeout: Duration = Duration.ofSeconds(15),
    private val cleanupTimeout: Duration = Duration.ofSeconds(2),
    private val maxLayoutBytes: Int = 8 * 1024 * 1024,
    private val totalTimeout: Duration? = null,
    private val accessibilityLayout: Boolean = false,
) {
    init {
        require(deviceId.isNotBlank()) { "A target device is required" }
        require(!commandTimeout.isNegative && !commandTimeout.isZero) { "Command timeout must be positive" }
        require(!cleanupTimeout.isNegative && !cleanupTimeout.isZero) { "Cleanup timeout must be positive" }
        require(maxLayoutBytes in 1..8 * 1024 * 1024) { "Layout limit must be between 1 byte and 8 MiB" }
        totalTimeout?.let { require(it > Duration.ZERO && it <= Duration.ofMinutes(5)) { "Total timeout must be positive and at most 5 minutes" } }
    }

    internal var inlineTransfer = false
        private set

    fun read(): TreeNode = read(hdc.canStreamLayout())

    @Synchronized
    internal fun read(inline: Boolean, onDisplay: ((String) -> Unit)? = null): TreeNode {
        inlineTransfer = false
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException("Hierarchy read interrupted before creating temporary files")
        }
        val deadline = totalTimeout?.let { System.nanoTime() + it.toNanos() }
        fun remainingBudget(): Duration {
            val remaining = deadline?.let { Duration.ofNanos(it - System.nanoTime()) } ?: return commandTimeout
            if (remaining <= Duration.ZERO) throw HdcTimeoutException(checkNotNull(totalTimeout))
            return minOf(commandTimeout, remaining)
        }
        val files = TempFileHandler()
        var localDirectory: Path? = null
        var localFile: Path? = null
        val remotePath = hdc.allocateTemporaryFile("layout", "json")
        val stream = if (inline) InlineLayout(remotePath, onDisplay != null) else null
        var dumpAttempted = false
        var failure: Throwable? = null
        try {
            checkInterrupted()
            dumpAttempted = true
            val result = try {
                if (stream == null) hdc.shell(deviceId, layoutDumpArgs(remotePath, accessibilityLayout), remainingBudget())
                else hdc.shellFinite(deviceId, stream.command(accessibilityLayout), remainingBudget(), true, HdcCommandCategory.DUMP_LAYOUT)
            } catch (error: HdcCommandException) {
                // A failed or interrupted transfer must never put encoded UI data in an error report.
                val safe = if (stream == null) error else HdcCommandException(
                    error.result.copy(stdout = stream.diagnostics(error.result.stdout)), error.confirmedRemoteExitCode,
                )
                if (!hdc.hasUnconfirmedWork()) checkExtension(safe.result, safe)
                throw safe
            }
            // Some UITest versions print usage and still return zero for an unknown flag.
            val status = if (stream == null) result else result.copy(stdout = stream.diagnostics(result.stdout))
            checkExtension(status)
            if (DUMP_FAILURE.containsMatchIn(status.stdout) || DUMP_FAILURE.containsMatchIn(result.stderr)) {
                throw HierarchyReadException("UITest failed to create the requested layout")
            }
            checkInterrupted()
            if (onDisplay != null) stream?.displayDump(result.stdout)?.let(onDisplay)
            val bytes = stream?.read(result.stdout, maxLayoutBytes)
            val json = if (bytes != null) {
                dumpAttempted = false // Both the device cleanup marker and the outer command receipt were checked.
                hdc.forgetTemporaryFile(remotePath)
                inlineTransfer = true
                decode(bytes)
            } else {
                // The same dump is still on the device. Never replay an input or run dumpLayout twice.
                localDirectory = files.createTempDirectory("maestro-harmonyos-layout-").toPath()
                localFile = localDirectory.resolve("layout.json")
                hdc.receiveFile(deviceId, remotePath, localFile, remainingBudget())
                checkInterrupted()
                readLayout(localFile)
            }
            val root = parser.parse(json)
            if (accessibilityLayout && !root.hasAccessibilityField()) {
                throw HierarchyReadException("Extended UITest layout did not expose accessibilityText. Check the device's UITest version.")
            }
            checkInterrupted()
            remainingBudget()
            return root
        } catch (error: Throwable) {
            failure = error
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw error
        } finally {
            val cleanupErrors = mutableListOf<Throwable>()
            var cleanupInterruption: InterruptedException? = null
            // A disconnected writer may still be running. Leave its registered file for
            // sealed recovery instead of creating another unconfirmed command with rm.
            if (dumpAttempted && (failure == null || !hdc.hasUnconfirmedWork())) {
                if (Thread.currentThread().isInterrupted) {
                    cleanupErrors += HierarchyReadException(
                        "Device cleanup skipped after interruption; temporary layout may remain at $remotePath",
                    )
                } else {
                    try {
                        val result = hdc.shell(deviceId, listOf("rm", "-f", remotePath), cleanupTimeout)
                        if (result.stdout.isNotBlank() || result.stderr.isNotBlank()) {
                            throw HierarchyReadException("Device cleanup returned diagnostics for $remotePath")
                        }
                        hdc.forgetTemporaryFile(remotePath)
                    } catch (error: Throwable) {
                        if (error is InterruptedException) {
                            Thread.currentThread().interrupt()
                            cleanupInterruption = error
                            cleanupErrors += HierarchyReadException(
                                "Device cleanup interrupted; temporary layout may remain at $remotePath",
                            )
                        } else {
                            cleanupErrors += HierarchyReadException("Could not remove temporary layout $remotePath", error)
                        }
                    }
                }
            }
            for (path in listOfNotNull(localFile, localDirectory)) {
                try {
                    Files.deleteIfExists(path)
                } catch (error: Exception) {
                    cleanupErrors += HierarchyReadException("Could not remove a local layout temporary file", error)
                }
            }
            // Keep upstream's lifecycle cleanup as a fallback if explicit deletion failed.
            files.close()
            if (cleanupErrors.isNotEmpty()) {
                val originalFailure = failure
                val interruption = cleanupInterruption
                if (originalFailure != null) {
                    interruption?.let(originalFailure::addSuppressed)
                    cleanupErrors.forEach(originalFailure::addSuppressed)
                } else if (interruption != null) {
                    cleanupErrors.forEach(interruption::addSuppressed)
                    throw interruption
                } else {
                    val error = HierarchyReadException("Layout was read but temporary file cleanup failed")
                    cleanupErrors.forEach(error::addSuppressed)
                    throw error
                }
            }
        }
    }

    private fun readLayout(path: Path): String {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw HierarchyReadException("HDC did not create the requested local layout file")
        }
        val size = Files.size(path)
        if (size <= 0 || size > maxLayoutBytes) {
            throw HierarchyReadException("Layout file must contain between 1 and $maxLayoutBytes bytes")
        }
        val bytes = Files.newInputStream(path).use { it.readNBytes(maxLayoutBytes + 1) }
        if (bytes.size.toLong() != size || Files.size(path) != size) {
            throw HierarchyReadException("Layout file changed while it was being read")
        }
        if (bytes.size > maxLayoutBytes) throw HierarchyReadException("Layout file exceeds $maxLayoutBytes bytes")
        return decode(bytes)
    }

    private fun decode(bytes: ByteArray): String {
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (error: CharacterCodingException) {
            throw HierarchyReadException("Layout file is not valid UTF-8", error)
        }
    }

    private fun checkExtension(result: HdcCommandResult, cause: HdcCommandException? = null) {
        if (!accessibilityLayout) return
        if (UNSUPPORTED_EXTENSION.containsMatchIn(result.stdout) || UNSUPPORTED_EXTENSION.containsMatchIn(result.stderr)) {
            throw HierarchyReadException(
                "This UITest does not support dumpLayout -e accessibility. Unset MAESTRO_HARMONYOS_ACCESSIBILITY to use the default layout.",
                cause,
            )
        }
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Hierarchy read interrupted")
    }

    private companion object {
        val DUMP_FAILURE = Regex("(?im)^\\s*DumpLayout failed:")
        val UNSUPPORTED_EXTENSION = Regex("(?im)unrecognized option|unknown option|invalid (option|attribute name)|^\\s*usage:\\s*uitest")
    }
}

internal fun layoutDumpArgs(path: String, extended: Boolean): List<String> =
    if (extended) listOf("uitest", "dumpLayout", "-e", "accessibility", "-p", path)
    else listOf("uitest", "dumpLayout", "-p", path)

internal fun TreeNode.hasAccessibilityField(): Boolean =
    attributes.containsKey("accessibilityText") || children.any { it.hasAccessibilityField() }

class HierarchyReadException(message: String, cause: Throwable? = null) : HdcException(message, cause)
