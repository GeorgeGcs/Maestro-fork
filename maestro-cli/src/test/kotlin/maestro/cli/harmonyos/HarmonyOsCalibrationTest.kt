package maestro.cli.harmonyos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.google.common.truth.Truth.assertThat
import maestro.cli.isOfflineFlowCheck
import maestro.orchestra.yaml.YamlAssertScreenshot
import maestro.utils.TempFileHandler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

class HarmonyOsCalibrationTest {
    private val temp = TempFileHandler()
    private val root = temp.createTempDirectory("calibration-").toPath().toAbsolutePath()
    private val calibration = HarmonyOsCalibration(root)

    @AfterEach fun close() = temp.close()

    private fun image(name: String, changes: Int, w: Int = 10, h: Int = 10, rgb: Int = 0xffffff): Path {
        val file = root.resolve(name)
        Files.createDirectories(file.parent)
        val png = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        repeat(changes) { png.setRGB(it % w, it / w, rgb) }
        check(ImageIO.write(png, "png", file.toFile()))
        return root.relativize(file)
    }

    private val baseline = image("expected.png", 0)
    private val good = image("normal/saved.png", 5)
    private val bad = image("changed/saved.png", 7)

    private fun run(
        threshold: String = YamlAssertScreenshot("expected").thresholdPercentage,
        normal: List<Path> = listOf(good),
        changed: List<Path> = listOf(bad),
        masks: Boolean = false,
    ) = calibration.analyze(baseline, normal, changed, threshold, masks)

    private val profile get() = root.resolve("expected.png.regions.json")

    private fun writeProfile(include: String = "[0,0,10,1]", ignored: String = "[[0,0,3,1],[2,0,3,1]]") {
        val hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
            .digest(Files.readAllBytes(root.resolve(baseline))))
        Files.writeString(profile, """{"version":1,"imageSha256":"$hash","width":10,"height":10,
            "include":$include,"ignore":$ignored}""")
    }

    private fun selected() = calibration.analyze(baseline, listOf(good), listOf(bad), "90", masks = true, useRegions = true)

    @Test fun overlappingMasksAffectTheDenominatorTheThresholdAndTheDiffOnlyOnce() {
        writeProfile()
        val result = selected()
        assertThat(result.comparedPixels).isEqualTo(5)
        assertThat(result.regionsSha256).hasLength(64)
        assertThat(result.samples.map { it.matchPercent }).containsExactly(100.0, 60.0).inOrder()
        assertThat(result.samples.map { it.differentPixels }).containsExactly(0L, 2L).inOrder()
        val diff = ImageIO.read(checkNotNull(result.samples[1].maskPng).inputStream())
        for (y in 0..9) for (x in 0..9) {
            assertThat(diff.raster.getSample(x, y, 0)).isEqualTo(if (y == 0 && x in 5..6) 1 else 0)
        }
        assertThat(run().samples.map { it.matchPercent }).containsExactly(95.0, 93.0).inOrder()
        assertThat(run().comparedPixels).isNull()
    }

    @Test fun invalidOrStaleSelectionsCannotSilentlyPassAnAssertion() {
        fun rejected() {
            assertThat(assertThrows<CalibrationProblem> { selected() }.code).isEqualTo("REGIONS")
        }
        rejected()
        for (invalid in listOf("[0,0,11,1]", "[0,0,0,1]", "[-1,0,3,1]", "[0,0,1.2,1]", "[0,0,999999999999,1]")) {
            writeProfile(include = invalid, ignored = "[]")
            rejected()
        }
        for (invalid in listOf("[[0,0,10,1]]", "[[9,0,2,1]]", "[[0,1,5,1]]", "null",
            List(33) { "[0,0,1,1]" }.joinToString(",", "[", "]"))) {
            writeProfile(ignored = invalid)
            rejected()
        }
        writeProfile()
        val text = Files.readString(profile)
        for (invalid in listOf(text + "{}", text.replaceFirst("{", """{"version":1,"""), text + " ".repeat(8192),
            text.replaceFirst("{", """{"unk":0,"""), text.replace("10,", "9,"))) {
            Files.writeString(profile, invalid)
            rejected()
        }
        Files.writeString(profile, text)
        image("expected.png", 1)
        rejected()
    }

    @Test fun dispatchStaysOfflineEvenWithAnInvalidOption() {
        assertThat(isOfflineFlowCheck(arrayOf("harmonyos-calibrate", "--unknown"))).isTrue()
        assertThat(isOfflineFlowCheck(arrayOf("test", "--", "harmonyos-calibrate"))).isFalse()
    }

    @Test fun strictLowerAndInclusiveUpperComeFromTheWorstSamples() {
        val before = Files.readAllBytes(root.resolve(baseline))
        val result = run(normal = listOf(image("正常 样本.png", 0), good), changed = listOf(image("large.png", 99), bad))
        assertThat(result.threshold).isEqualTo(95.0)
        assertThat(result.range).isEqualTo(CalibrationRange(93.0, 95.0))
        assertThat(result.currentSeparates).isTrue()
        assertThat(result.samples.map { it.matched }).containsExactly(true, true, false, false).inOrder()
        assertThat(result.samples.map { it.differentPixels }).containsExactly(0L, 5L, 99L, 7L).inOrder()
        assertThat(run("93").currentSeparates).isFalse()
        assertThat(run("95.0001").currentSeparates).isFalse()
        assertThat(run("94").currentSeparates).isTrue()
        assertThat(run("0").samples.all { it.matched }).isTrue()
        assertThat(run("100").samples.none { it.matched }).isTrue()
        val json = jacksonObjectMapper().valueToTree<JsonNode>(result)
        assertThat(json["samples"][0].has("maskPng")).isFalse()
        assertThat(json.toString()).doesNotContain(root.fileName.toString())
        assertThat(Files.readAllBytes(root.resolve(baseline))).isEqualTo(before)
    }

    @Test fun aRoundedTieDoesNotCollapseTheIntervalOrChangeTheVerdict() {
        val a = image("a.png", 0, 1000, 100)
        val b = image("b.png", 5000, 1000, 100)
        val c = image("c.png", 5001, 1000, 100)
        val r = calibration.analyze(a, listOf(b), listOf(c), "95")
        assertThat(r.currentSeparates).isTrue()
        assertThat(r.range!!.lowerExclusive).isWithin(1E-10).of(94.999)
        assertThat(r.range.upperInclusive).isEqualTo(95.0)
        assertThat(calibration.analyze(a, listOf(b), listOf(c), r.range.lowerExclusive.toString()).currentSeparates).isFalse()
    }

    @Test fun tiedOrOverlappingSamplesHaveNoValidThreshold() {
        val tied = run(changed = listOf(image("same.png", 5)))
        assertThat(tied.range).isNull()
        assertThat(tied.currentSeparates).isFalse()
        assertThat(run(normal = listOf(bad), changed = listOf(good)).range).isNull()
    }

    @Test fun thePngMarksOnlyPixelsCountedByTheAssertion() {
        val out = run(normal = listOf(image("within-tolerance.png", 100, rgb = 0x101010)), masks = true)
        for (sample in out.samples) {
            val mask = ImageIO.read(checkNotNull(sample.maskPng).inputStream())
            assertThat(mask.width).isEqualTo(10)
            assertThat(mask.height).isEqualTo(10)
            val white = (0 until 100).filter { mask.getRGB(it % 10, it / 10) and 0xffffff != 0 }
            assertThat(white.size.toLong()).isEqualTo(sample.differentPixels)
            if (sample.group == "normal") assertThat(white).isEmpty()
            else assertThat(white).containsExactlyElementsIn((0 until 7).toList())
        }
    }

    @Test fun mismatchedSizeReportsBothDimensionsAndNeverResizes() {
        val error = assertThrows<CalibrationProblem> { run(changed = listOf(image("wrong.png", 0, 5, 20))) }
        assertThat(error.code).isEqualTo("SIZE_MISMATCH")
        assertThat(error.file).isEqualTo("wrong.png")
        assertThat(error.message).contains("10x10")
        assertThat(error.message).contains("5x20")
    }

    @Test fun duplicatedMissingOrOutOfScopeFilesAreNotValidSamples() {
        for ((file, expected) in listOf(
            baseline to "DUPLICATE", root.resolve(good) to "DUPLICATE", Path.of("changed/./saved.png") to "DUPLICATE",
            Path.of("absent.png") to "UNREADABLE", Path.of("..", "other.png") to "OUTSIDE_ROOT",
        )) {
            val error = assertThrows<CalibrationProblem> { run(changed = listOf(bad, file)) }
            assertThat(error.code).isEqualTo(expected)
        }
    }

    @Test fun emptyGroupsOversizedBatchesAndInvalidThresholdsAreRejected() {
        for (value in listOf("-1", "100.01", "NaN", "Infinity", "95%")) {
            assertThat(assertThrows<CalibrationProblem> { run(value) }.code).isEqualTo("THRESHOLD")
        }
        assertThat(assertThrows<CalibrationProblem> { run(normal = emptyList()) }.code).isEqualTo("SAMPLE_COUNT")
        assertThat(assertThrows<CalibrationProblem> { run(changed = emptyList()) }.code).isEqualTo("SAMPLE_COUNT")
        assertThat(assertThrows<CalibrationProblem> { run(changed = List(16) { bad }) }.code).isEqualTo("SAMPLE_COUNT")
    }

    @Test fun corruptTruncatedAndTrailingBytesFailEvenWhenAnImageDecoderIsLenient() {
        val bytes = Files.readAllBytes(root.resolve(bad))
        val file = root.resolve("broken.png")
        val brokenCrc = bytes.copyOf().apply { this[lastIndex] = 0 }
        for (content in listOf(byteArrayOf(0, 1), brokenCrc, bytes.copyOf(bytes.size - 1), bytes + 0.toByte())) {
            Files.write(file, content)
            assertThat(assertThrows<CalibrationProblem> { run(changed = listOf(file)) }.code).isEqualTo("INVALID_PNG")
        }
    }

    @Test fun allDecodesShareOneBudget() {
        val budget = ScreenshotChecks(remainingPixels = 150)
        val file = root.resolve(good)
        assertThat(budget.png(file) { it.flush() }).isEqualTo(ScreenshotChecks.Result.VALID)
        assertThat(budget.png(file) { error("Should not decode over budget") }).isEqualTo(ScreenshotChecks.Result.HEADER_ONLY)
        val tiny = ScreenshotChecks(remainingBytes = 10)
        assertThat(tiny.png(file) { error("Should not decode over budget") }).isEqualTo(ScreenshotChecks.Result.HEADER_ONLY)
    }
}
