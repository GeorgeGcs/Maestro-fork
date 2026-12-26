package maestro.orchestra.yaml

import com.fasterxml.jackson.annotation.JsonCreator
import maestro.orchestra.ElementSelector

const val DEFAULT_SCREENSHOT_THRESHOLD = "95"

data class YamlAssertScreenshot(
    val path: String,
    val thresholdPercentage: String = DEFAULT_SCREENSHOT_THRESHOLD,
    val cropOn: YamlElementSelectorUnion? = null,
    val label: String? = null,
    val optional: Boolean = false,
) {

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun parse(path: String): YamlAssertScreenshot {
            return YamlAssertScreenshot(
                path = path
            )
        }
    }
}
