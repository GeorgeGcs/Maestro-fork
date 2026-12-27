package maestro.harmonyos.driver

import maestro.TreeNode

/** Native inventory only. The target bundle can be inherited, but never crosses a foreign owner. */
class HarmonyOSWebHosts private constructor(val views: List<TreeNode>, val windowIds: List<String>) {
    fun matching(target: HarmonyOSArkWebTarget?): List<TreeNode> =
        if (target == null) views else views.filter { it.attributes["resource-id"] == target.webViewId }

    companion object {
        fun read(root: TreeNode, bundle: String): HarmonyOSWebHosts {
            val views = mutableListOf<TreeNode>()
            val windows = linkedSetOf<String>()
            fun visit(node: TreeNode, inherited: String?) {
                val owner = node.attributes["bundleName"]?.takeIf(String::isNotBlank) ?: inherited
                if (owner == bundle) {
                    node.attributes["hostWindowId"]?.takeIf(String::isNotBlank)?.let(windows::add)
                    if (node.attributes["class"] == "Web") views += node
                }
                node.children.forEach { visit(it, owner) }
            }
            visit(root, null)
            return HarmonyOSWebHosts(views, windows.toList())
        }
    }
}

/** An observation at the time of inspection, never a token authorizing actions. */
enum class HarmonyOSWebCheck { VERIFIED, PROCESS_UNVERIFIED, FORWARD_UNVERIFIED, PAGE_UNVERIFIED, UNAVAILABLE }
