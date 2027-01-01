package maestro.cli.harmonyos

import com.fasterxml.jackson.annotation.JsonInclude
import maestro.orchestra.measureScreenshot
import maestro.orchestra.ScreenshotRegions
import maestro.orchestra.screenshotThreshold
import maestro.utils.FileAccessScope
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageOutputStream

internal class CalibrationProblem(val code: String, val file: String? = null, message: String) :
    IllegalArgumentException(message)

internal data class CalibrationSample(
    val file: String,
    val group: String,
    val matchPercent: Double,
    val matched: Boolean,
    val differentPixels: Long,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val maskPng: ByteArray?,
)

internal data class CalibrationRange(val lowerExclusive: Double, val upperInclusive: Double)

internal data class CalibrationReport(
    val baseline: String,
    val width: Int,
    val height: Int,
    val threshold: Double,
    val samples: List<CalibrationSample>,
    val range: CalibrationRange?,
    val currentSeparates: Boolean,
    val protocol: String = "maestro.harmonyos.calibration",
    val schemaVersion: Int = 1,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val comparedPixels: Int? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val regionsSha256: String? = null,
)

/** Explicitly labelled samples from one environment. No comparison is made across sizes or crops. */
internal class HarmonyOsCalibration(root: Path) {
    private val base = root.toAbsolutePath().normalize()
    private val scope = FileAccessScope.under(base)

    fun analyze(
        baseline: Path,
        normal: List<Path>,
        changed: List<Path>,
        rawThreshold: String,
        masks: Boolean = false,
        useRegions: Boolean = false,
    ): CalibrationReport {
        val threshold = screenshotThreshold(rawThreshold)
            ?: throw CalibrationProblem("THRESHOLD", message = "Threshold must be a finite percentage between 0 and 100.")
        if (normal.isEmpty() || changed.isEmpty() || normal.size + changed.size > 16) {
            throw CalibrationProblem("SAMPLE_COUNT", message = "Provide both sample groups and no more than 16 samples in total.")
        }
        val checks = ScreenshotChecks()
        val seen = mutableListOf<Path>()
        val profile = try {
            if (useRegions || ScreenshotRegions.required()) {
                val path = scope.resolve(base, baseline.toString())
                ScreenshotRegions.load(path)
            } else null
        } catch (_: Exception) {
            throw CalibrationProblem("REGIONS", message = "Check the region definition next to the reference PNG.")
        }
        val regions = profile?.first
        val (reference, expected) = load(baseline, checks, seen, profile?.second)
        var maskBytes = 0
        fun sample(group: String, path: Path): CalibrationSample {
            val (file, actual) = load(path, checks, seen)
            try {
                if (expected.width != actual.width || expected.height != actual.height) {
                    throw CalibrationProblem("SIZE_MISMATCH", file,
                        "Expected ${expected.width}x${expected.height}, found ${actual.width}x${actual.height}.")
                }
                val result = measureScreenshot(expected, actual, threshold, masks, regions)
                val png = result.mask?.let { mask ->
                    try {
                        val bytes = ByteArrayOutputStream()
                        MemoryCacheImageOutputStream(bytes).use { check(ImageIO.write(mask, "png", it)) }
                        maskBytes += bytes.size()
                        if (maskBytes > 8 * 1024 * 1024) throw CalibrationProblem("LIMIT", file, "Difference masks exceed 8 MiB.")
                        bytes.toByteArray()
                    } finally {
                        mask.flush()
                    }
                }
                return CalibrationSample(file, group, result.matchPercent, result.matched, result.differentPixels, png)
            } finally {
                actual.flush()
            }
        }

        try {
            val good = normal.map { sample("normal", it) }
            val bad = changed.map { sample("changed", it) }
            val floor = good.minOf { it.matchPercent }
            val ceiling = bad.maxOf { it.matchPercent }
            val range = if (ceiling < floor) CalibrationRange(ceiling, floor) else null
            return CalibrationReport(reference, expected.width, expected.height, threshold, good + bad, range,
                good.all { it.matched } && bad.none { it.matched }, comparedPixels = regions?.comparedPixels,
                regionsSha256 = regions?.profileSha256)
        } finally {
            expected.flush()
        }
    }

    private fun load(path: Path, checks: ScreenshotChecks, seen: MutableList<Path>, bound: ByteArray? = null): Pair<String, BufferedImage> {
        val file = base.resolve(path).normalize()
        val real = scope.resolveOrNull(base, file.toString())
        val name = if (file.startsWith(base)) base.relativize(file).joinToString("/") else ""
        if (real == null || name.isBlank() || name.any { it.isISOControl() || it == '\\' || it == ':' }) {
            throw CalibrationProblem("OUTSIDE_ROOT", message = "Choose PNGs within the selected workspace.")
        }
        if (!Files.isRegularFile(real)) throw CalibrationProblem("UNREADABLE", name, "Missing or unreadable file.")
        if (seen.any { Files.isSameFile(it, real) }) {
            throw CalibrationProblem("DUPLICATE", name, "Use separate files for the baseline and each sample.")
        }
        seen.add(real)
        var image: BufferedImage? = null
        val verdict = try {
            checks.png(real, bound) { image = it }
        } catch (_: Exception) {
            ScreenshotChecks.Result.INVALID
        }
        return when (verdict) {
            ScreenshotChecks.Result.VALID -> name to checkNotNull(image)
            ScreenshotChecks.Result.INVALID -> throw CalibrationProblem("INVALID_PNG", name, "Expected a complete static PNG.")
            ScreenshotChecks.Result.HEADER_ONLY -> throw CalibrationProblem("LIMIT", name, "PNG size or total image budget exceeded.")
        }
    }
}
