package maestro.harmonyos.driver

import java.time.Duration
import java.util.UUID

/** Optional API 20+ test runner with no UI. It reads the system setting, not app resource colors. */
object HarmonyOSThemeProbe {
    const val BUNDLE = "org.harmonypanda.maestro.themeprobe"
    const val SETTING = "MAESTRO_HARMONYOS_THEME_PROBE"
    val metadataCommand: List<String> get() = listOf("bm", "dump", "-n", BUNDLE)

    fun installed(output: String): Boolean {
        val bundle = HarmonyOSBundleMetadata.parse(output, BUNDLE) ?: return false
        val info = bundle.get("applicationInfo") ?: bundle.get("appInfo") ?: return false
        return info.path("debug").takeIf { it.isBoolean }?.booleanValue() == true &&
            info.path("appProvisionType").textValue() == "debug" &&
            bundle.path("versionCode").let { it.isIntegralNumber && it.canConvertToInt() && it.intValue() == 1000000 } &&
            bundle.path("hapModuleInfos").let { modules ->
                modules.isArray && modules.any { it.path("moduleName").textValue() == "entry" }
            }
    }

    internal fun read(budget: Duration, execute: (List<String>, Duration) -> String): Boolean {
        val start = System.nanoTime()
        check(installed(execute(metadataCommand, budget))) {
            "Install the debug build of $BUNDLE on this device and verify its version."
        }
        val token = UUID.randomUUID().toString().replace("-", "")
        val left = budget.minusNanos(System.nanoTime() - start)
        check(left.toMillis() > 1000) { "Insufficient time for the system theme probe." }
        val waitMs = minOf(5000L, left.toMillis() - 500)
        val command = listOf("aa", "test", "-b", BUNDLE, "-m", "entry", "-s", "unittest", "ThemeRunner",
            "-s", "nonce", token, "-w", waitMs.toString())
        val lines = execute(command, left).lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        val prefix = "TestFinished-ResultMsg: MAESTRO_THEME_V1:$token:"
        // Do not turn an unavailable service, a stale observation or a failed test into light mode.
        check(lines.size == 3 && lines[0] == "TestFinished-ResultCode: 0" && lines[2] == "user test finished.") {
            "Could not confirm the theme test result. Check API 20+, the debug runner and aa test output."
        }
        return when (lines[1]) {
            prefix + "dark" -> true
            prefix + "light" -> false
            else -> error("The system theme reply was missing, stale or unsupported.")
        }
    }
}
