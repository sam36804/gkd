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
 * When still not unique, walks up ancestors adding an ancestor constraint.
 *
 * A node without vid/text/desc/id yields null: a class-only selector such as
 * `Button[clickable=true]` is unique in one snapshot far too easily and would
 * click whatever same-class node appears later on the same activity.
 */
object SnapshotRuleGenerator {

    // The selector string scanner rejects raw control characters, so every
    // control character in node text/desc must be escaped, not just quotes.
    private fun esc(value: String): String = buildString(value.length) {
        for (char in value) {
            when (char) {
                '\\' -> append("\\\\")
                '\'' -> append("\\'")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                else ->
                    if (char.code < 0x20 || char.code in 0xd800..0xdfff) {
                        append("\\u")
                        append(char.code.toString(16).padStart(4, '0'))
                    } else {
                        append(char)
                    }
            }
        }
    }

    // Selector identifiers are [A-Za-z_][A-Za-z0-9_]* only. Inner/anonymous
    // class names containing '$', leading digits or non-ASCII letters cannot
    // be written as a class selector; emitting them would produce a selector
    // that fails to compile and a rule group that silently never matches.
    private fun simpleName(name: String?): String? {
        val simple = name?.substringAfterLast('.')?.takeIf { it.isNotBlank() } ?: return null
        val first = simple.first()
        if (!(first in 'a'..'z' || first in 'A'..'Z' || first == '_')) return null
        return simple.takeIf {
            it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' }
        }
    }

    private data class Candidate(
        val selector: String,
        val predicate: (NodeInfo) -> Boolean,
        val note: String,
    )

    private fun candidates(node: NodeInfo): List<Candidate> {
        val attr = node.attr
        val cls = simpleName(attr.name)
        // The user picked a node they could see; do not let a hidden duplicate
        // satisfy the rule later. Invisible nodes get no such constraint so
        // the selector still describes the node that was actually picked.
        val visibleSuffix = if (attr.visibleToUser) "[visibleToUser=true]" else ""
        fun visibleOk(other: NodeInfo): Boolean =
            !attr.visibleToUser || other.attr.visibleToUser
        val list = mutableListOf<Candidate>()
        fun add(base: String, pred: (NodeInfo) -> Boolean, note: String) {
            list += Candidate(
                "$base$visibleSuffix",
                { pred(it) && visibleOk(it) },
                note,
            )
            if (cls != null) {
                list += Candidate(
                    "$cls$base$visibleSuffix",
                    { pred(it) && visibleOk(it) && simpleName(it.attr.name) == cls },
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
        // Not unique: constrain by an identifiable ancestor. In selector
        // syntax `A > B` means A is any ancestor of B, so uniqueness must be
        // counted over the whole ancestor chain; capping the walk would
        // report "unique" for a selector that really matches more nodes.
        val base = best ?: return null
        val baseCandidate = bestCandidate ?: return null
        var parentId = node.pid
        val visitedAncestors = mutableSetOf<Int>()
        while (parentId in tree.nodes && visitedAncestors.add(parentId)) {
            val parent = tree.nodes.getValue(parentId)
            for (pc in candidates(parent)) {
                val selector = "${pc.selector} > ${base.selector}"
                val count = all.count { candidate ->
                    if (!baseCandidate.predicate(candidate)) return@count false
                    var pid = candidate.pid
                    val visited = mutableSetOf<Int>()
                    var found = false
                    while (pid in tree.nodes && visited.add(pid)) {
                        val p = tree.nodes.getValue(pid)
                        if (pc.predicate(p)) {
                            found = true
                            break
                        }
                        pid = p.pid
                    }
                    found
                }
                if (count == 1) {
                    return GeneratedSelector(selector, 1, true, "${base.note}+父级约束")
                }
                val currentBest = best
                if (currentBest != null && count in 2 until currentBest.matchCount) {
                    best = GeneratedSelector(selector, count, false, "${base.note}+父级约束")
                }
            }
            parentId = parent.pid
        }
        return best
    }
}
