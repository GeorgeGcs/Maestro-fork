package maestro.cli.harmonyos

import maestro.Point
import maestro.TreeNode
import maestro.UiElement.Companion.toUiElementOrNull
import maestro.ViewHierarchy

/**
 * One editor connection, one explicitly selected literal, one original baseline. No I/O.
 * Never retain a past screenshot or a TreeNode, or use a previous match to authorize an input.
 */
internal class HarmonyOsSelectorWatch private constructor(
    val field: String,
    val source: String,
    val pattern: String,
    private val original: Position,
    val parentPattern: String?,
) {
    private data class Host(val window: String?, val id: String?, val instance: String?)
    private data class Position(
        val inApp: Boolean, val host: Host?, val id: String?, val type: String?,
        val center: Point?, val caption: String?,
    )

    fun compare(
        frame: String, root: TreeNode, appId: String, visible: Map<String, TreeNode>, matches: List<TreeNode>,
    ): Map<String, Any> {
        val node = matches.singleOrNull()
        val path = if (node == null) null else visible.entries.firstOrNull { it.value === node }?.key
        val current = if (node == null) null else position(root, node, appId)
        val status = when {
            matches.isEmpty() -> "MISSING"
            matches.size > 1 -> "AMBIGUOUS"
            current == null || !current.inApp -> "FOREIGN"
            current.host != original.host -> "WEB_CHANGED"
            current.host != null && (current.host.id.isNullOrBlank() || current.host.window.isNullOrBlank()) -> "WEB_UNKNOWN"
            path == null || node == null || node.attributes["visible"] == "false" -> "HIDDEN"
            current.type != original.type || current.id != original.id -> "CHANGED"
            node.enabled == false -> "DISABLED"
            else -> {
                val center = current.center
                val hit = center?.let { ViewHierarchy(root).getElementAt(root, it.x, it.y) }
                when {
                    hit == null -> "UNKNOWN"
                    node.aggregate().none { it === hit } -> "COVERED"
                    else -> "UNIQUE"
                }
            }
        }
        val comparable = current != null && current.inApp && current.host == original.host
        return mapOf(
            "snapshotId" to frame, "source" to source, "status" to status, "count" to matches.size,
            // Node paths can change when an unrelated sibling is inserted. Only report a moved hit point.
            "moved" to (comparable && path != null && current?.center != original.center),
            "labelChanged" to (comparable && current?.caption != original.caption),
        )
    }

    companion object {
        fun start(
            field: String, source: String, pattern: String, frameRoot: TreeNode, appId: String, node: TreeNode,
            parentPattern: String? = null,
        ): HarmonyOsSelectorWatch {
            val baseline = position(frameRoot, node, appId)
            if (baseline == null || !baseline.inApp) {
                throw RecorderError("INVALID_PARAMS", "Only a control belonging to the selected application can be compared.")
            }
            return HarmonyOsSelectorWatch(field, source, pattern, baseline, parentPattern)
        }

        private fun position(root: TreeNode, target: TreeNode, appId: String): Position? {
            fun find(node: TreeNode, parent: String?, parentWeb: Host?, parentWindow: String?): Position? {
                val attributes = node.attributes
                val owner = attributes["bundleName"]?.takeIf(String::isNotBlank) ?: parent
                val window = attributes["hostWindowId"]?.takeIf(String::isNotBlank) ?: parentWindow
                val web = if (attributes["class"] == "Web") {
                    Host(window, attributes["resource-id"], attributes["accessibilityId"])
                } else parentWeb
                if (node === target) {
                    val caption = sequenceOf("text", "accessibilityText", "hintText")
                        .mapNotNull(attributes::get).firstOrNull(String::isNotBlank)?.takeIf { it.length <= 1024 }
                    return Position(owner == appId, web, attributes["resource-id"], attributes["class"],
                        node.toUiElementOrNull()?.bounds?.center(), caption)
                }
                for (child in node.children) find(child, owner, web, window)?.let { return it }
                return null
            }
            return find(root, null, null, null)
        }
    }
}
