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
        visible: Boolean = true,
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
            visible,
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
        assertEquals("[vid='close_btn'][visibleToUser=true]", result?.selector)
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
        assertEquals("[text='跳过'][visibleToUser=true]", result?.selector)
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
    fun noIdentityReturnsNull() {
        // A class-only selector would click any same-class node later.
        val target = node(2, 1, name = "android.widget.Button")
        assertNull(SnapshotRuleGenerator.generate(tree(listOf(node(1, -1), target)), target))
        val unnamed = node(2, 1, name = "")
        assertNull(SnapshotRuleGenerator.generate(tree(listOf(node(1, -1), unnamed)), unnamed))
    }

    @Test
    fun controlCharactersAreEscaped() {
        val target = node(2, 1, text = "第一行\n第二行\t'引号'")
        val result = SnapshotRuleGenerator.generate(tree(listOf(node(1, -1), target)), target)
        assertTrue(result!!.unique)
        assertFalse(result.selector.contains('\n'))
        assertFalse(result.selector.contains('\t'))
        assertTrue(result.selector.contains("\\n"))
        assertTrue(result.selector.contains("\\'"))
    }

    @Test
    fun innerClassNameIsNotEmitted() {
        val target = node(2, 1, name = "com.example.Outer\$Inner", vid = "close_btn")
        val result = SnapshotRuleGenerator.generate(tree(listOf(node(1, -1), target)), target)
        assertEquals("[vid='close_btn'][visibleToUser=true]", result?.selector)
    }

    @Test
    fun hiddenDuplicateDoesNotBreakUniqueness() {
        val target = node(2, 1, text = "关闭")
        val hidden = node(3, 1, text = "关闭", visible = false)
        val result =
            SnapshotRuleGenerator.generate(tree(listOf(node(1, -1), target, hidden)), target)
        assertTrue(result!!.unique, result.toString())
    }

    @Test
    fun deepAncestorDuplicateIsNotUnique() {
        // `A > B` matches any ancestor, however deep. The other duplicate
        // sits more than six levels below an identical container, so a
        // depth-capped count would wrongly report this selector unique.
        val boxA = node(10, 1, name = "android.widget.FrameLayout", vid = "box")
        val target = node(11, 10, text = "关闭")
        val boxB = node(20, 1, name = "android.widget.FrameLayout", vid = "box")
        val chain = (21..27).map { id -> node(id, id - 1, name = "android.widget.FrameLayout") }
        val other = node(28, 27, text = "关闭")
        val result =
            SnapshotRuleGenerator.generate(
                tree(listOf(node(1, -1), boxA, target, boxB) + chain + other),
                target,
            )
        assertFalse(result!!.unique, result.toString())
        assertEquals(2, result.matchCount)
    }
}
