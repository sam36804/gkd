package li.gkd.app.snapshot

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import li.gkd.app.model.AttrInfo
import li.gkd.app.model.ComplexSnapshot
import li.gkd.app.model.DeviceInfo
import li.gkd.app.model.NodeInfo

class SnapshotRuleGeneratorTest {
    private fun node(
        id: Int,
        pid: Int,
        name: String = "android.widget.TextView",
        vid: String? = null,
        text: String? = null,
        desc: String? = null,
    ) = NodeInfo(
        id,
        pid,
        null,
        null,
        AttrInfo(
            null,
            vid,
            name,
            text,
            desc,
            true,
            false,
            false,
            null,
            false,
            false,
            true,
            0,
            0,
            100,
            100,
            100,
            100,
            0,
            0,
            0,
        ),
    )

    private fun tree(nodes: List<NodeInfo>) =
        SnapshotNodeTree(
            ComplexSnapshot(
                1,
                "com.example.app",
                "MainActivity",
                100,
                100,
                false,
                null,
                null,
                DeviceInfo("test", "test", "test", "test", 35, "15"),
                nodes,
            ),
        )

    @Test
    fun uniqueVidPreferred() {
        val target = node(2, 1, vid = "close_btn", text = "关闭")
        val result = SnapshotRuleGenerator.generate(tree(listOf(node(1, -1), target)), target)
        assertEquals("[vid='close_btn']", result?.selector)
        assertTrue(result!!.unique)
    }

    @Test
    fun textOnlyWhenNoVid() {
        val target = node(2, 1, text = "跳过")
        val result =
            SnapshotRuleGenerator.generate(
                tree(listOf(node(1, -1), target, node(3, 1, text = "其他"))),
                target,
            )
        assertEquals("[text='跳过']", result?.selector)
        assertTrue(result!!.unique)
    }

    @Test
    fun duplicateTextUsesParentConstraint() {
        val parentA = node(10, 1, name = "android.widget.FrameLayout", vid = "ad_container")
        val parentB = node(20, 1, name = "android.widget.FrameLayout", vid = "content")
        val target = node(11, 10, text = "关闭")
        val other = node(21, 20, text = "关闭")
        val result =
            SnapshotRuleGenerator.generate(
                tree(listOf(node(1, -1), parentA, target, parentB, other)),
                target,
            )
        assertTrue(result!!.unique, result.toString())
        assertTrue(result.selector.contains("ad_container"))
    }

    @Test
    fun duplicateWithoutParentMarkedNotUnique() {
        val target = node(2, 1, text = "关闭")
        val result =
            SnapshotRuleGenerator.generate(
                tree(listOf(node(1, -1), target, node(3, 1, text = "关闭"))),
                target,
            )
        assertFalse(result!!.unique)
        assertEquals(2, result.matchCount)
    }

    @Test
    fun noIdentityReturnsClassFallbackOrNull() {
        val target = node(2, 1, name = "")
        assertNull(SnapshotRuleGenerator.generate(tree(listOf(node(1, -1), target)), target))
    }
}
