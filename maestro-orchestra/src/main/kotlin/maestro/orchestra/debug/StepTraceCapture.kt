package maestro.orchestra.debug

import maestro.TreeNode
import maestro.utils.TempFileHandler
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files

/** One explicit local opt-in, shared by every Flow of this attempt. Existing failure captures have their own policy. */
class StepTraceCapture internal constructor(
    private var steps: Int,
    private var bytes: Int,
    private val cancelled: () -> Boolean,
) {
    constructor(cancelled: () -> Boolean = { false }) : this(100, 32 * 1024 * 1024, cancelled)

    private val logger = LoggerFactory.getLogger(StepTraceCapture::class.java)
    private var warned = false

    internal fun stopped() = Thread.currentThread().isInterrupted || cancelled()

    @Synchronized
    internal fun begin(): Boolean {
        if (stopped()) return false
        if (steps <= 0 || bytes <= 0) {
            if (!warned) logger.warn("Step trace capture limit reached. Further commands still produce execution events.")
            warned = true
            return false
        }
        steps--
        return true
    }

    /** Check the remaining allowance before asking the device. A partial JSON is never an artifact. */
    @Synchronized
    internal fun write(collector: ArtifactCollector, metadata: CommandDebugMetadata, phase: String, root: () -> TreeNode) {
        if (stopped() || bytes <= 0) return
        val limit = minOf(4 * 1024 * 1024, bytes)
        val tree = root()
        if (stopped()) return
        val name = StepArtifactNaming.stem(metadata.sequenceNumber, metadata.command) +
            if (phase == "before") "-before.json" else ".json"
        TempFileHandler().use { temp ->
            val file = temp.createTempFile("maestro-tree-", ".json").toPath()
            Files.newOutputStream(file).use { out ->
                val bounded = object : OutputStream() {
                    var remaining = limit
                    override fun write(b: Int) {
                        if (remaining <= 0) overflow()
                        remaining--
                        out.write(b)
                    }
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (len > remaining) overflow()
                        remaining -= len
                        out.write(b, off, len)
                    }
                    fun overflow(): Nothing {
                        if (limit == bytes) bytes = 0
                        throw IOException("Step hierarchy exceeds the trace allowance.")
                    }
                }
                TestOutputWriter.bundleWriter.writeValue(bounded, tree)
            }
            collector.publishHierarchy(file, name, metadata.sequenceNumber, phase)
            bytes -= Files.size(file).toInt()
        }
    }
}
