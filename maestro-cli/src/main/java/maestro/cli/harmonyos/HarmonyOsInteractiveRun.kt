package maestro.cli.harmonyos

import maestro.cli.CliError
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/** Optional controls for the local process that owns this attempt. */
internal class HarmonyOsInteractiveRun(root: Path, attemptId: String) {
    private val release = root.resolve("$attemptId.released")
    private val stopFile = root.resolve("$attemptId.stop")
    private val previewFile = root.resolve("$attemptId.preview")
    private val frame = root.resolve("$attemptId.png")
    @Volatile private var lastPreview = 0L
    @Volatile
    var stopRequested: Boolean = false
        private set

    init {
        try {
            Files.createFile(root.resolve("$attemptId.interactive"))
        } catch (_: FileAlreadyExistsException) {
            throw CliError("The interactive marker for this attempt already exists. Start a new attempt with a fresh output directory.")
        }
    }

    fun markReleased() {
        try {
            Files.createFile(release)
        } catch (error: IOException) {
            logger.warn("Could not write the HarmonyOS interactive release marker. Device release is unconfirmed for the caller.", error)
        }
    }

    fun shouldStop(): Boolean {
        if (Files.isRegularFile(stopFile, LinkOption.NOFOLLOW_LINKS)) stopRequested = true
        return stopRequested
    }

    fun requestStop() { stopRequested = true }

    fun wantsPreview(): Boolean {
        val now = System.nanoTime()
        return (lastPreview == 0L || now - lastPreview >= TimeUnit.SECONDS.toNanos(2)) &&
            Files.isRegularFile(previewFile, LinkOption.NOFOLLOW_LINKS) && !shouldStop()
    }

    fun preview(bytes: ByteArray) {
        if (bytes.size > 4 * 1024 * 1024 || !wantsPreview()) return
        lastPreview = System.nanoTime()
        try {
            val staging = Files.createTempFile(frame.parent, ".preview-", ".tmp")
            try {
                Files.write(staging, bytes)
                Files.move(staging, frame, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(staging)
            }
        } catch (_: IOException) {
            // A dropped preview frame must not change a Flow's outcome.
        }
    }

    private companion object {
        val logger = LoggerFactory.getLogger(HarmonyOsInteractiveRun::class.java)
    }
}
