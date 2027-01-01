package maestro.cli.harmonyos

import maestro.orchestra.ScreenshotRegions
import java.awt.image.BufferedImage
import java.awt.image.RasterFormatException
import java.io.IOException
import java.nio.file.Path
import java.util.zip.CRC32
import javax.imageio.ImageIO
import javax.imageio.stream.FileImageInputStream
import javax.imageio.stream.ImageInputStream
import javax.imageio.stream.MemoryCacheImageInputStream

/** Per-report budget. Cache verdicts, never file handles or pixel buffers. */
internal class ScreenshotChecks(
    private var remainingPixels: Long = 67_108_864L,
    private var remainingBytes: Long = 128L * 1024 * 1024,
) {
    enum class Result { VALID, INVALID, HEADER_ONLY }

    private val results = mutableMapOf<Path, Result>()

    private val verified = mutableSetOf<Path>()

    fun verifyRegions(path: Path) {
        if (path !in verified) {
            ScreenshotRegions.load(path)
            verified.add(path)
        }
    }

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

    // The decoder alone can accept truncated PNGs and does not check all CRCs. A calibration
    // sample must be a complete static image. Use the same file descriptor for both passes.
    fun png(path: Path, bound: ByteArray? = null, accept: (BufferedImage) -> Unit): Result {
        val source = if (bound == null) FileImageInputStream(path.toFile())
        else object : MemoryCacheImageInputStream(bound.inputStream()) {
            override fun length() = bound.size.toLong()
        }
        return source.use { input ->
            if (input.length() > MAX_FILE_BYTES || input.length() > remainingBytes) return Result.HEADER_ONLY
            if (!validPng(input)) return Result.INVALID
            input.seek(0)
            decode(input, accept)
        }
    }

    private fun validPng(input: ImageInputStream): Boolean {
        if (input.length() < 57 || input.readLong() != 0x89504e470d0a1a0aUL.toLong()) return false
        val buffer = ByteArray(8192)
        val crc = CRC32()
        var image = false
        repeat(65_536) { i ->
            val length = input.readInt()
            if (length < 0 || length + 8L > input.length() - input.streamPosition) return false
            input.readFully(buffer, 0, 4)
            val type = String(buffer, 0, 4, Charsets.US_ASCII)
            if (i == 0 && (type != "IHDR" || length != 13) || i != 0 && type == "IHDR" || type == "acTL") return false
            crc.reset()
            crc.update(buffer, 0, 4)
            var left = length
            while (left > 0) {
                val count = minOf(left, buffer.size)
                input.readFully(buffer, 0, count)
                if (i == 0) {
                    val width = java.nio.ByteBuffer.wrap(buffer).int
                    val height = java.nio.ByteBuffer.wrap(buffer).getInt(4)
                    if (width !in 1..16384 || height !in 1..16384 ||
                        buffer[8].toInt() == 16 && width.toLong() * height > 8_388_608L) return false
                }
                crc.update(buffer, 0, count)
                left -= count
            }
            if (input.readInt() != crc.value.toInt()) return false
            if (type == "IDAT") image = true
            if (type == "IEND") return image && length == 0 && input.streamPosition == input.length()
        }
        return false
    }

    private fun decode(input: ImageInputStream, accept: ((BufferedImage) -> Unit)? = null): Result {
        val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return Result.INVALID
        try {
            reader.setInput(input, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            if (width <= 0 || height <= 0) return Result.INVALID
            val pixels = width.toLong() * height
            val bytes = input.length()
            if (pixels > 16_777_216L || pixels > remainingPixels ||
                bytes !in 0..MAX_FILE_BYTES || bytes > remainingBytes) return Result.HEADER_ONLY
            remainingPixels -= pixels
            remainingBytes -= bytes
            val first = reader.read(0) ?: return Result.INVALID
            if (accept == null) first.flush() else accept(first)
            return Result.VALID
        } finally {
            reader.dispose()
        }
    }
    private companion object {
        const val MAX_FILE_BYTES = 32L * 1024 * 1024
    }
}
