package maestro.cli.harmonyos

import java.time.Duration
import maestro.TreeNode
import maestro.cli.session.HarmonyOsSessionSupport
import maestro.drivers.HarmonyOSDriver
import maestro.harmonyos.driver.HarmonyOSWebHosts
import maestro.harmonyos.hdc.HdcTimeoutException

/** Use the same environment as test. Neither a Flow nor a webview message can supply a port or URL. */
internal class HarmonyOsWebPreview(private val appId: String, environment: Map<String, String>) {
    private val requested = environment.filterKeys { it.startsWith("MAESTRO_HARMONYOS_ARKWEB_") }
    private val binding = if (requested.isEmpty()) null else try {
        HarmonyOsSessionSupport.driverConfig(requested)
    } catch (_: Exception) {
        null // Never include environment values (especially a page URL) in the public reason.
    }

    fun describe(root: TreeNode): Map<String, Any>? {
        val hosts = HarmonyOSWebHosts.read(root, appId)
        if (hosts.views.isEmpty() && requested.isEmpty()) return null
        val target = binding?.arkWebTarget?.takeIf { binding.arkWebBundle == appId }
        val matches = if (target == null) emptyList() else hosts.matching(target)
        val selected = matches.singleOrNull()
        val window = hosts.windowIds.indexOf(selected?.attributes?.get("hostWindowId")) + 1
        val index = if (selected == null) 0 else hosts.views.indexOfFirst { it === selected } + 1
        val status = when {
            hosts.views.isEmpty() -> "NO_WEB"
            requested.isEmpty() -> "NOT_CONFIGURED"
            binding == null || binding.arkWebPort == null -> "CONFIG_INVALID"
            binding.arkWebBundle != appId -> "OTHER_APP"
            target == null -> "TARGET_REQUIRED"
            matches.isEmpty() -> "NOT_FOUND"
            matches.size > 1 -> "AMBIGUOUS"
            window == 0 -> "WINDOW_UNKNOWN"
            else -> "READY"
        }
        return mapOf("version" to 1, "windows" to hosts.windowIds.size, "views" to hosts.views.size,
            "matches" to matches.size, "window" to window, "view" to index, "status" to status)
    }

    fun check(driver: HarmonyOSDriver): String {
        try {
            return driver.inspectWeb(checkNotNull(binding), Duration.ofSeconds(3)).name
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        } catch (error: HdcTimeoutException) {
            throw RecorderError("DEVICE_ERROR", "HDC timed out during WebView inspection. Disconnect and check device cleanup.")
        } catch (_: Exception) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("WebView inspection interrupted.")
            return "UNAVAILABLE"
        }
    }
}
