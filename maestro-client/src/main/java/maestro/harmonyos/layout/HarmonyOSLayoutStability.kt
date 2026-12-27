package maestro.harmonyos.layout

import maestro.TreeNode

/** A comparison view only. Never use it for selectors, coordinates, or evidence. */
object HarmonyOSLayoutStability {
    private val flutterSurface = Regex("oh_flutter_[0-9]+")

    private fun virtualRoot(parent: TreeNode?, type: String?): Boolean = when (parent?.attributes?.get("class")) {
        "Web" -> type == "rootWebArea"
        "XComponent" -> type == "root" && flutterSurface.matches(parent.attributes["resource-id"].orEmpty())
        else -> false
    }

    fun comparison(root: TreeNode, appId: String): TreeNode {
        if (appId.isBlank()) return root

        fun visit(node: TreeNode, parent: TreeNode?, parentBundle: String?, virtualParent: Boolean): TreeNode {
            val original = node.attributes
            val bundle = original["bundleName"]?.takeIf { it.isNotBlank() } ?: parentBundle
            val virtual = bundle == appId && parentBundle == appId &&
                (virtualParent || virtualRoot(parent, original["class"]))

            // UITest reissues these handles in some virtual trees even when all user-visible
            // properties stay identical. Retain the native host, owner and every hit-test field.
            val attributes = if (virtual && ("accessibilityId" in original || "hashcode" in original)) {
                original.toMutableMap().apply { remove("accessibilityId"); remove("hashcode") }
            } else original

            var children: MutableList<TreeNode>? = null
            node.children.forEachIndexed { index, child ->
                val next = visit(child, node, bundle, virtual)
                if (next !== child) {
                    val changed = children ?: node.children.toMutableList().also { children = it }
                    changed[index] = next
                }
            }
            if (children == null && attributes === original) return node
            return node.copy(attributes = attributes, children = children ?: node.children)
        }
        return visit(root, null, null, false)
    }
}
