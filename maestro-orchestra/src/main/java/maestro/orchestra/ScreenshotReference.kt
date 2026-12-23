package maestro.orchestra

import maestro.orchestra.debug.ArtifactCollector

private val screenshotExtensions = listOf(".png", ".jpg", ".jpeg", ".gif", ".bmp", ".tiff", ".wbmp", ".heic", ".heif")

fun normalizeScreenshotPath(path: String): String =
    if (screenshotExtensions.any { path.endsWith(it, ignoreCase = true) }) path else "$path.png"

fun screenshotThreshold(value: String): Double? = value.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..100.0 }

/** The CLI can validate static screenshot and recording names without constructing a collector. */
@JvmSynthetic
fun validateCommandOutputPath(path: String, commandName: String) =
    ArtifactCollector.validateCommandPath(path, commandName)
