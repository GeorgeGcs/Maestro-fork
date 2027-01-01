package maestro.harmonyos.driver

import maestro.TreeNode

internal object HarmonyOSPolling {
    // Leave at least two 60 Hz frames between reads. Never reduce a user-selected short poll.
    fun delayMs(normal: Long, readNanos: Long): Long {
        if (normal <= 40L) return normal
        return (normal - readNanos.coerceAtLeast(0L) / 1_000_000).coerceAtLeast(40L)
    }

    fun ordinaryWindow(root: TreeNode, app: String?): Boolean {
        if (app.isNullOrBlank()) return false
        var ownerWindow: String? = null
        fun visit(node: TreeNode): Boolean {
            val attributes = node.attributes
            val type = attributes["class"].orEmpty()
            if (type.contains("dialog", true) || type.contains("popup", true) ||
                type.contains("sheet", true) || type.contains("menu", true) || type == "Web") return false
            when (attributes["bundleName"]) {
                app -> {
                    val window = attributes["hostWindowId"]?.takeIf { it.isNotBlank() } ?: return false
                    if (ownerWindow != null && ownerWindow != window) return false
                    ownerWindow = window
                }
                null, "", "com.ohos.sceneboard" -> Unit
                else -> return false
            }
            return node.children.all(::visit)
        }
        return visit(root) && ownerWindow != null
    }
}
