package maestro.cli.session

import maestro.cli.harmonyos.AgentError
import maestro.cli.harmonyos.AgentProtocolException
import maestro.harmonyos.hdc.HdcClient
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.UUID

/**
 * VS Code owns the HDC child. Its bridge owns both host locks for the child's lifetime.
 * A dropped pipe after arm must not make an unobserved device-side recording reusable.
 */
internal class HarmonyOsTouchReservation private constructor(
    private val deviceId: String,
    private val directory: Path,
    private val checkIdle: () -> Unit,
) {
    val token = UUID.randomUUID().toString()
    val previous = pendingOwner(deviceId, directory)
    private var armed = false
    private var released = false

    private fun clearAfterVerification(owner: String) {
        checkIdle()
        check(pendingOwner(deviceId, directory) == owner) { "The touch reservation changed. Verify the device before reusing it." }
        Files.delete(marker(directory, deviceId))
    }

    fun arm() {
        check(!armed && !released) { "Touch recording already armed or released." }
        // The plugin archives the old owner's files before it requests a new recording.
        if (previous != null) clearAfterVerification(previous) else checkIdle()
        val bytes = ByteBuffer.wrap(contents(deviceId, token))
        FileChannel.open(marker(directory, deviceId), StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, NOFOLLOW_LINKS).use {
            while (bytes.hasRemaining()) it.write(bytes)
            it.force(true)
        }
        armed = true
    }

    fun finish() {
        check(!released)
        val owner = if (armed) token else previous
        if (owner != null) clearAfterVerification(owner)
        released = true
    }

    companion object {
        private fun marker(directory: Path, deviceId: String): Path =
            directory.resolve("${HarmonyOsSessionSupport.lockName(deviceId)}.touch.pending")

        private fun contents(deviceId: String, token: String): ByteArray =
            "touch-v1\n${HarmonyOsSessionSupport.lockName(deviceId)}\n$token\n".toByteArray(Charsets.US_ASCII)

        fun pendingOwner(deviceId: String, directory: Path): String? {
            val path = marker(directory, deviceId)
            if (Files.notExists(path, NOFOLLOW_LINKS)) return null
            require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Invalid touch marker." }
            val data = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(128) }
            val token = data.toString(Charsets.US_ASCII).lines().getOrNull(2)
            require(token != null && UUID.fromString(token).toString() == token && contents(deviceId, token).contentEquals(data)) {
                "Touch ownership could not be verified."
            }
            return token
        }

        fun requireReleased(deviceId: String, directory: Path) {
            if (pendingOwner(deviceId, directory) != null) {
                throw AgentProtocolException(AgentError("environment", "DEVICE_RECOVERY_REQUIRED",
                    "The previous touch recording has not been released. Recover it in VS Code before starting another session."))
            }
        }

        private const val GUARD = "/data/local/tmp/maestro-touch"

        private fun verifyDevice(hdc: HdcClient, deviceId: String) {
            // Read only. A process listing failure, detached target or dangling guard is not an idle device.
            val script = """
                test ! -e $GUARD && test ! -L $GUARD || exit 1
                processes=${'$'}(ps -eo args) || exit 1
                printf '%s\n' "${'$'}processes" | grep -Eq '^([^[:space:]]*/)?(timeout -s INT -k 2s 120s )?uitest uiRecord record([[:space:]]|${'$'})'
                test "${'$'}?" = 1 || exit 1
                echo MAESTRO_TOUCH_IDLE
            """.trimIndent()
            val result = hdc.shell(deviceId, listOf("sh", "-c", script), Duration.ofSeconds(6))
            check(result.stdout.trim() == "MAESTRO_TOUCH_IDLE" && result.stderr.isBlank()) { "Could not verify touch recorder cleanup." }
        }

        fun withReservation(
            deviceId: String,
            hdc: HdcClient,
            directory: Path = HarmonyOsSessionSupport.defaultLockDirectory(),
            shared: Path? = System.getenv(HarmonyOsDevicePool.STATE_DIRECTORY_ENV)?.takeIf(String::isNotBlank)?.let(Path::of),
            block: (HarmonyOsTouchReservation) -> Unit,
        ) {
            require(HarmonyOsDevicePool.validDeviceId(deviceId))
            val run = {
                HarmonyOsSessionSupport.withDeviceLock(deviceId, directory) {
                    if (HarmonyOsSessionLease.requiresRecovery(deviceId, directory)) {
                        throw AgentProtocolException(AgentError("environment", "DEVICE_RECOVERY_REQUIRED",
                            "Resolve the previous HarmonyOS session before recording touch events."))
                    }
                    block(HarmonyOsTouchReservation(deviceId, directory) { verifyDevice(hdc, deviceId) })
                }
            }
            if (shared == null) run() else HarmonyOsDevicePool.withAllocationGate(deviceId, shared, block = run)
        }
    }
}
