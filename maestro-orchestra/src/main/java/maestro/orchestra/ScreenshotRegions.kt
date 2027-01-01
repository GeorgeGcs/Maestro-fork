package maestro.orchestra

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.BitSet
import java.util.HexFormat

/** Coordinates are local to the reference PNG, after any cropOn. A bit can only count once. */
class ScreenshotRegions private constructor(
    val width: Int,
    val height: Int,
    val profileSha256: String,
    private val included: BitSet,
) {
    val comparedPixels = included.cardinality()
    internal fun includes(x: Int, y: Int): Boolean = included[y * width + x]

    companion object {
        const val SUFFIX = ".regions.json"
        private val mapper = ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        private val fields = setOf("version", "imageSha256", "width", "height", "include", "ignore")

        fun required(value: String? = System.getenv("MAESTRO_HARMONYOS_VISUAL_REGIONS")): Boolean =
            when (value?.trim()?.lowercase()) {
                null, "", "off" -> false
                "required" -> true
                else -> throw IllegalArgumentException("MAESTRO_HARMONYOS_VISUAL_REGIONS must be off or required.")
            }

        private fun read(path: Path, limit: Int): ByteArray {
            require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Missing regular file: ${path.fileName}" }
            val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
            require(bytes.size in 1..limit) { "File outside size limit: ${path.fileName}" }
            return bytes
        }

        private fun digest(bytes: ByteArray) =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        // Keep the winning baseline bytes and the region definition bound to each other. Never
        // open a different version of the PNG for the actual comparison after validating it.
        fun load(reference: Path): Pair<ScreenshotRegions, ByteArray> {
            val profile = read(reference.resolveSibling(reference.fileName.toString() + SUFFIX), 8192)
            val data = try {
                mapper.readTree(profile)
            } catch (_: java.io.IOException) {
                throw IllegalArgumentException("Invalid screenshot region JSON.")
            }
            require(data.isObject && data.fieldNames().asSequence().toSet() == fields &&
                data["version"].isInt && data["version"].intValue() == 1) { "Invalid screenshot region fields or version." }
            val w = integer(data["width"])
            val h = integer(data["height"])
            require(w in 1..16384 && h in 1..16384 && w.toLong() * h <= 16_777_216L) { "Image outside pixel limit." }
            val mask = BitSet(w * h)
            val box = rect(data["include"])
            require(box.right <= w && box.bottom <= h) { "Comparison area extends outside the reference." }
            fun paint(r: Rect, value: Boolean) {
                for (y in r.y until r.bottom) mask.set(y * w + r.x, y * w + r.right, value)
            }
            paint(box, true)
            val ignore = data["ignore"]
            require(ignore.isArray && ignore.size() <= 32) { "Expected up to 32 ignored rectangles." }
            for (element in ignore) {
                val r = rect(element)
                require(r.x >= box.x && r.y >= box.y && r.right <= box.right && r.bottom <= box.bottom) {
                    "Ignored rectangle extends outside the comparison area."
                }
                paint(r, false)
            }
            require(!mask.isEmpty) { "No pixels left to compare." }
            val png = read(reference, 32 * 1024 * 1024)
            val header = ByteBuffer.wrap(png)
            require(png.size >= 33 && header.long == 0x89504e470d0a1a0aUL.toLong() && header.int == 13 &&
                header.int == 0x49484452 && header.int == w && header.int == h &&
                (header.get().toInt() != 16 || w * h <= 8_388_608) && digest(png) == data["imageSha256"].textValue()) {
                "Region definition does not match the reference PNG size or SHA-256."
            }
            return ScreenshotRegions(w, h, digest(profile), mask) to png
        }

        private data class Rect(val x: Int, val y: Int, val right: Int, val bottom: Int)
        private fun integer(n: JsonNode): Int {
            require(n.isInt && n.intValue() in 0..16384) { "Expected integer pixel coordinates." }
            return n.intValue()
        }
        private fun rect(n: JsonNode): Rect {
            require(n.isArray && n.size() == 4) { "Expected [x,y,width,height]." }
            val (x, y, w, h) = n.map(::integer)
            require(w > 0 && h > 0) { "Rectangle has no area." }
            return Rect(x, y, x + w, y + h)
        }
    }
}
