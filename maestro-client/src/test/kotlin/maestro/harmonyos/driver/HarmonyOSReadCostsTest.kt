package maestro.harmonyos.driver

import com.google.common.truth.Truth.assertThat
import maestro.TreeNode
import org.junit.jupiter.api.Test

class HarmonyOSReadCostsTest {
    @Test fun preferTheExistingLayoutPathUnlessTwoRecentReadsCostMoreThanAQuery() {
        val costs = HarmonyOSReadCosts()
        assertThat(costs.preferId()).isFalse()
        costs.layout(800)
        assertThat(costs.preferId()).isFalse()
        costs.layout(120)
        assertThat(costs.preferId()).isFalse()
        costs.layout(300)
        costs.layout(320)
        assertThat(costs.preferId()).isTrue()
        costs.lookup(350, true)
        repeat(3) { costs.layout(400); assertThat(costs.preferId()).isFalse() }
        costs.layout(375)
        assertThat(costs.preferId()).isTrue()
        costs.lookup(80, false)
        assertThat(costs.preferId()).isFalse()
        costs.reset()
        assertThat(costs.preferId()).isFalse()
    }

    @Test fun preserveAMinimumQuietPeriodAndRespectShortCustomPolls() {
        assertThat(HarmonyOSPolling.delayMs(100, 0)).isEqualTo(100)
        assertThat(HarmonyOSPolling.delayMs(100, 27_000_000)).isEqualTo(73)
        assertThat(HarmonyOSPolling.delayMs(100, 210_000_000)).isEqualTo(40)
        assertThat(HarmonyOSPolling.delayMs(10, 210_000_000)).isEqualTo(10)
    }

    @Test fun dialogsOtherAppsAndUncertainWindowOwnershipStayOnNormalPacing() {
        fun node(type: String, window: String, bundle: String = "app") = TreeNode(mutableMapOf(
            "bundleName" to bundle, "hostWindowId" to window, "class" to type))
        fun ordinary(vararg nodes: TreeNode) = HarmonyOSPolling.ordinaryWindow(TreeNode(children = nodes.toList()), "app")
        val page = node("Column", "1")
        assertThat(ordinary(page, node("WindowScene", "4", "com.ohos.sceneboard"))).isTrue()
        assertThat(ordinary(page, node("Row", "2"))).isFalse()
        assertThat(ordinary(node("Column", ""))).isFalse()
        assertThat(ordinary(page, node("Window", "4", "other"))).isFalse()
        for (type in listOf("Menu", "AlertDialog", "Popup", "Sheet", "Web")) {
            assertThat(ordinary(page, node(type, "1"))).isFalse()
        }
    }
}
