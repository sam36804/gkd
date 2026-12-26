package li.gkd.app.snapshot

import li.gkd.app.model.NodeInfo

data class GeneratedSelector(
    val selector: String,
    val matchCount: Int,
    val unique: Boolean,
    val note: String,
)

/**
 * Builds a GKD selector for [node] and validates uniqueness against the snapshot tree.
 * Preference: vid > text > desc > id, combined with class name when needed.
 * When still not unique, walks up ancestors adding a parent constraint.
 */
object SnapshotRuleGenerator {

    private fun esc(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    private fun simpleName(name: String?): String? {
        val simple = name?.substringAfterLast('.')?.takeIf { it.isNotBlank() } ?: return null
        return simple.takeIf { it.all { c -> c.isLetterOrDigit() || c == '_' || c == '$' } }
    }

    private data class Candidate(
        val selector: String,
        val predicate: (NodeInfo) -> Boolean,
        val note: String,
    )

    private fun candidates(node: NodeInfo): List<Candidate> {
        val attr = node.attr
        val cls = simpleName(attr.name)
        val list = mutableListOf<Candidate>()
        fun add(base: String, pred: (NodeInfo) -> Boolean, note: String) {
            list += Candidate(base, pred, note)
            if (cls != null) {
                list += Candidate(
                    "$cls$base",
                    { pred(it) && simpleName(it.attr.name) == cls },
                    "$note+类名",
                )
            }
        }
        attr.vid?.takeIf { it.isNotBlank() }?.let { vid ->
            add("[vid='${esc(vid)}']", { it.attr.vid == vid }, "vid")
        }
        attr.text?.takeIf { it.isNotBlank() }?.let { text ->
            add("[text='${esc(text)}']", { it.attr.text == text }, "text")
        }
        attr.desc?.takeIf { it.isNotBlank() }?.let { desc ->
            add("[desc='${esc(desc)}']", { it.attr.desc == desc }, "desc")
        }
        attr.id?.takeIf { it.isNotBlank() }?.let { id ->
            add("[id='${esc(id)}']", { it.attr.id == id }, "id")
        }
        if (attr.text?.isNotBlank() == true && attr.desc?.isNotBlank() == true) {
            val text = attr.text
            val desc = attr.desc
            add(
                "[text='${esc(text)}' && desc='${esc(desc)}']",
                { it.attr.text == text && it.attr.desc == desc },
                "text+desc",
            )
        }
        if (list.isEmpty() && cls != null) {
            list += Candidate(
                "$cls[clickable=${attr.clickable}]",
                { simpleName(it.attr.name) == cls && it.attr.clickable == attr.clickable },
                "仅类名",
            )
        }
        return list
    }

    fun generate(tree: SnapshotNodeTree, node: NodeInfo): GeneratedSelector? {
        val all = tree.snapshot.nodes
        val cands = candidates(node)
        if (cands.isEmpty()) return null
        var best: GeneratedSelector? = null
        var bestCandidate: Candidate? = null
        for (cand in cands) {
            val count = all.count(cand.predicate)
            if (count == 1) {
                return GeneratedSelector(cand.selector, 1, true, cand.note)
            }
            if (best == null || count < best.matchCount) {
                best = GeneratedSelector(cand.selector, count, false, cand.note)
                bestCandidate = cand
            }
        }
        // Not unique: constrain by nearest identifiable ancestor.
        val base = best ?: return null
        val baseCandidate = bestCandidate ?: return null
        var parentId = node.pid
        var depth = 0
        while (parentId in tree.nodes && depth < 6) {
            val parent = tree.nodes.getValue(parentId)
            for (pc in candidates(parent)) {
                val selector = "${pc.selector} > ${base.selector}"
                // Count nodes matching base whose ancestor chain contains a pc match
                // at the same relative depth as the selected node.
                val count = all.count { candidate ->
                    if (!baseCandidate.predicate(candidate)) return@count false
                    var pid = candidate.pid
                    var d = 0
                    var found = false
                    while (pid in tree.nodes && d < 6) {
                        val p = tree.nodes.getValue(pid)
                        if (pc.predicate(p)) {
                            found = true
                            break
                        }
                        pid = p.pid
                        d++
                    }
                    found
                }
                if (count == 1) {
                    return GeneratedSelector(selector, 1, true, "${base.note}+父级约束")
                }
                if (count in 2 until base.matchCount) {
                    best = GeneratedSelector(selector, count, false, "${base.note}+父级约束")
                }
            }
            parentId = parent.pid
            depth++
        }
        return best
    }
}
