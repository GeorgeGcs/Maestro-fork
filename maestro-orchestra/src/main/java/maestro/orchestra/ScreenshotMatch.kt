package maestro.orchestra

import com.github.romankh3.image.comparison.ImageComparison
import java.awt.image.BufferedImage
import java.io.File
import kotlin.math.pow
import kotlin.math.sqrt

/** An offline measurement uses the threshold and changed pixels of the real assertion. */
data class ScreenshotMeasurement(
    val matched: Boolean,
    val matchPercent: Double,
    val differentPixels: Long,
    val mask: BufferedImage?,
)

fun measureScreenshot(
    expected: BufferedImage,
    actual: BufferedImage,
    threshold: Double,
    includeMask: Boolean = false,
    regions: ScreenshotRegions? = null,
): ScreenshotMeasurement {
    require(threshold in 0.0..100.0)
    require(expected.width == actual.width && expected.height == actual.height)
    val mask = if (includeMask) BufferedImage(expected.width, expected.height, BufferedImage.TYPE_BYTE_BINARY) else null
    var count = 0L
    val result = ScreenshotMatch.evaluate(expected, actual, threshold, regions = regions) { x, y ->
        count++
        mask?.raster?.setSample(x, y, 0, 1)
    }
    val percent = when (result) {
        is ScreenshotMatch.Result.Match -> result.matchPercent
        is ScreenshotMatch.Result.Mismatch -> result.matchPercent
        is ScreenshotMatch.Result.SizeMismatch -> error("Inconsistent screenshot dimensions")
    }
    return ScreenshotMeasurement(result is ScreenshotMatch.Result.Match, percent, count, mask)
}

/**
 * Single source of truth for screenshot comparison: owns both the
 * pass/fail decision *and* the "current %" that gets reported back to the
 * user. Keeping these in one place prevents the historical bug where the
 * threshold was evaluated against one metric (count of pixels exceeding
 * `pixelToleranceLevel`) while the message reported a different one
 * (`ImageComparisonResult.differencePercent`, an average RGB intensity).
 *
 * The underlying library is still used to draw the diff PNG, but no longer
 * decides whether the screenshot matches.
 */
internal object ScreenshotMatch {

    const val DEFAULT_PIXEL_TOLERANCE: Double = 0.1

    sealed class Result {
        data class Match(val matchPercent: Double) : Result()
        data class Mismatch(val matchPercent: Double) : Result()
        data class SizeMismatch(
            val expectedWidth: Int,
            val expectedHeight: Int,
            val actualWidth: Int,
            val actualHeight: Int,
        ) : Result()
    }

    /**
     * Compare [actual] against [expected] and decide if it meets [thresholdPercentage].
     * On [Result.Mismatch], writes a rectangles-overlay PNG to [diffFile] as a side effect.
     */
    fun compare(
        expected: BufferedImage,
        actual: BufferedImage,
        thresholdPercentage: Double,
        diffFile: File,
        pixelToleranceLevel: Double = DEFAULT_PIXEL_TOLERANCE,
    ): Result {
        val result = evaluate(expected, actual, thresholdPercentage, pixelToleranceLevel)
        if (result !is Result.Mismatch) return result

        // Non-HarmonyOS callers keep the original rectangles-overlay renderer.
        ImageComparison(expected, actual, diffFile).apply {
            allowingPercentOfDifferentPixels = 100.0 - thresholdPercentage
            this.pixelToleranceLevel = pixelToleranceLevel
            rectangleLineWidth = 10
            minimalRectangleSize = 40
        }.compareImages()
        return result
    }

    /** Decide the assertion without allocating any output files. */
    fun evaluate(
        expected: BufferedImage,
        actual: BufferedImage,
        thresholdPercentage: Double,
        pixelToleranceLevel: Double = DEFAULT_PIXEL_TOLERANCE,
        regions: ScreenshotRegions? = null,
        onDifference: ((Int, Int) -> Unit)? = null,
    ): Result {
        if (expected.width != actual.width || expected.height != actual.height) {
            return Result.SizeMismatch(
                expectedWidth = expected.width,
                expectedHeight = expected.height,
                actualWidth = actual.width,
                actualHeight = actual.height,
            )
        }

        val matchPct = matchPercentage(expected, actual, pixelToleranceLevel, regions, onDifference)
        return if (matchPct >= thresholdPercentage) Result.Match(matchPct) else Result.Mismatch(matchPct)
    }

    /**
     * Percentage of pixels in [actual] that match [expected] within [pixelToleranceLevel],
     * using the same Euclidean color-distance rule as
     * `com.github.romankh3.image.comparison.ImageComparison`.
     */
    fun matchPercentage(
        expected: BufferedImage,
        actual: BufferedImage,
        pixelToleranceLevel: Double = DEFAULT_PIXEL_TOLERANCE,
        regions: ScreenshotRegions? = null,
        onDifference: ((Int, Int) -> Unit)? = null,
    ): Double {
        require(expected.width == actual.width && expected.height == actual.height) {
            "matchPercentage requires images of the same size: " +
                    "expected=${expected.width}x${expected.height}, " +
                    "actual=${actual.width}x${actual.height}"
        }
        val width = expected.width
        val height = expected.height
        val totalPixels = regions?.comparedPixels?.toLong() ?: (width.toLong() * height.toLong())
        if (totalPixels == 0L) return 100.0

        var differing = 0L
        forEachDifference(expected, actual, pixelToleranceLevel, regions) { x, y ->
            differing++
            onDifference?.invoke(x, y)
        }
        return 100.0 - (differing.toDouble() / totalPixels) * 100.0
    }

    /** White marks exactly the pixels counted against the threshold, even a single isolated change. */
    fun differenceMask(expected: BufferedImage, actual: BufferedImage, regions: ScreenshotRegions? = null): BufferedImage {
        require(expected.width == actual.width && expected.height == actual.height)
        val mask = BufferedImage(expected.width, expected.height, BufferedImage.TYPE_BYTE_BINARY)
        forEachDifference(expected, actual, DEFAULT_PIXEL_TOLERANCE, regions) { x, y -> mask.raster.setSample(x, y, 0, 1) }
        return mask
    }

    private inline fun forEachDifference(
        expected: BufferedImage,
        actual: BufferedImage,
        pixelToleranceLevel: Double,
        regions: ScreenshotRegions?,
        differing: (Int, Int) -> Unit,
    ) {
        require(regions == null || regions.width == expected.width && regions.height == expected.height)
        val differenceConstant = (pixelToleranceLevel * sqrt(255.0 * 255.0 * 3)).pow(2)
        for (y in 0 until expected.height) {
            for (x in 0 until expected.width) {
                if (regions != null && !regions.includes(x, y)) continue
                val e = expected.getRGB(x, y)
                val a = actual.getRGB(x, y)
                if (e == a) continue
                if (pixelToleranceLevel == 0.0) {
                    differing(x, y)
                    continue
                }
                val dr = ((a shr 16) and 0xff) - ((e shr 16) and 0xff)
                val dg = ((a shr 8) and 0xff) - ((e shr 8) and 0xff)
                val db = (a and 0xff) - (e and 0xff)
                val sqDist = (dr * dr + dg * dg + db * db).toDouble()
                if (sqDist > differenceConstant) differing(x, y)
            }
        }
    }
}
