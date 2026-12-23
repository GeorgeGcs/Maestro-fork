package maestro.cli.harmonyos

import java.awt.image.RasterFormatException
import java.io.IOException
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.imageio.stream.FileImageInputStream

/** Per-report budget. Cache verdicts, never file handles or pixel buffers. */
internal class ScreenshotChecks(
    private var remainingPixels: Long = 67_108_864L,
    private var remainingBytes: Long = 128L * 1024 * 1024,
) {
    enum class Result { VALID, INVALID, HEADER_ONLY }

    private val results = mutableMapOf<Path, Result>()

    fun inspect(path: Path): Result = results.getOrPut(path) {
        // Keep opening errors (for example access denied) distinct from a corrupt image.
        FileImageInputStream(path.toFile()).use { input ->
            try {
                decode(input)
            } catch (_: IOException) {
                Result.INVALID
            } catch (_: IllegalArgumentException) {
                Result.INVALID
            } catch (_: RasterFormatException) {
                Result.INVALID
            } catch (_: IndexOutOfBoundsException) {
                Result.INVALID
            }
        }
    }

    private fun decode(input: FileImageInputStream): Result {
        val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return Result.INVALID
        try {
            reader.setInput(input, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            if (width <= 0 || height <= 0) return Result.INVALID
            val pixels = width.toLong() * height
            val bytes = input.length()
            if (pixels > 16_777_216L || pixels > remainingPixels ||
                bytes !in 0..32L * 1024 * 1024 || bytes > remainingBytes) return Result.HEADER_ONLY
            remainingPixels -= pixels
            remainingBytes -= bytes
            val first = reader.read(0) ?: return Result.INVALID
            first.flush()
            return Result.VALID
        } finally {
            reader.dispose()
        }
    }
}
