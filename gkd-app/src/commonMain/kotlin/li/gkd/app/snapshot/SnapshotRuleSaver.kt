package li.gkd.app.snapshot

import li.gkd.app.model.NodeInfo
import li.gkd.app.subscription.RawSubscription
import li.gkd.app.subscription.SubscriptionEditResult
import li.gkd.app.subscription.SubscriptionRepository
import li.gkd.db.SubscriptionIds

sealed interface SnapshotRuleSaveResult {
    data object Saved : SnapshotRuleSaveResult
    data object AlreadyExists : SnapshotRuleSaveResult
    data class Failed(val message: String) : SnapshotRuleSaveResult
}

private fun nullsRule(
    name: String,
    action: String?,
    selector: String,
    activityId: String?,
) = RawSubscription.RawAppRule(
    key = null,
    name = name,
    preKeys = null,
    action = action,
    position = null,
    swipeArg = null,
    matches = listOf(selector),
    excludeMatches = null,
    excludeAllMatches = null,
    anyMatches = null,
    actionCdKey = null,
    actionMaximumKey = null,
    actionCd = null,
    actionDelay = null,
    fastQuery = null,
    matchRoot = null,
    actionMaximum = null,
    priorityTime = null,
    priorityActionMaximum = null,
    order = null,
    forcedTime = null,
    matchDelay = null,
    matchTime = null,
    resetMatch = null,
    snapshotUrls = null,
    excludeSnapshotUrls = null,
    exampleUrls = null,
    activityIds = activityId?.takeIf { it.isNotBlank() }?.let { listOf(it) },
    excludeActivityIds = null,
    versionCode = null,
    versionName = null,
)

suspend fun saveSnapshotRule(
    tree: SnapshotNodeTree,
    node: NodeInfo,
    generated: GeneratedSelector,
    action: String?,
): SnapshotRuleSaveResult {
    val snapshot = tree.snapshot
    val label =
        node.attr.text?.takeIf { it.isNotBlank() }
            ?: node.attr.desc?.takeIf { it.isNotBlank() }
            ?: node.attr.vid?.takeIf { it.isNotBlank() }
            ?: node.attr.name?.substringAfterLast('.')
            ?: "节点"
    val groupName =
        "快照生成-$label-${(generated.selector.hashCode() and 0xffff).toString(16)}".take(48)
    var alreadyExists = false
    val result =
        try {
            SubscriptionRepository.editSubscription(SubscriptionIds.LOCAL) { subscription ->
                val existing =
                    subscription.getAppGroups(snapshot.appId).any { group ->
                        group.rules.any { rule ->
                            rule.matches?.contains(generated.selector) == true &&
                                rule.action == action
                        }
                    }
                if (existing) {
                    alreadyExists = true
                    SubscriptionEditResult.Success(subscription)
                } else {
                    val group =
                        RawSubscription.RawAppGroup(
                            key = 0,
                            name = groupName,
                            desc = "由快照节点生成（${generated.note}）",
                            enable = true,
                            scopeKeys = null,
                            actionCdKey = null,
                            actionMaximumKey = null,
                            actionCd = null,
                            actionDelay = null,
                            fastQuery = null,
                            matchRoot = null,
                            actionMaximum = null,
                            priorityTime = null,
                            priorityActionMaximum = null,
                            order = null,
                            forcedTime = null,
                            matchDelay = null,
                            matchTime = null,
                            resetMatch = null,
                            snapshotUrls = null,
                            excludeSnapshotUrls = null,
                            exampleUrls = null,
                            activityIds =
                                snapshot.activityId?.takeIf { it.isNotBlank() }
                                    ?.let { listOf(it) },
                            excludeActivityIds = null,
                            rules =
                                listOf(
                                    nullsRule(
                                        name = label,
                                        action = action,
                                        selector = generated.selector,
                                        activityId = snapshot.activityId,
                                    ),
                                ),
                            versionCode = null,
                            versionName = null,
                            ignoreGlobalGroupMatch = null,
                        )
                    subscription.editResult {
                        appendAppGroups(
                            subscription.getApp(snapshot.appId, snapshot.appInfo?.name),
                            listOf(group),
                        )
                    }
                }
            }
        } catch (e: Exception) {
            return SnapshotRuleSaveResult.Failed(e.message ?: e.toString())
        }
    return when (result) {
        is SubscriptionEditResult.Rejected ->
            SnapshotRuleSaveResult.Failed(result.errorMessage.toString())
        is SubscriptionEditResult.Success ->
            if (alreadyExists) SnapshotRuleSaveResult.AlreadyExists
            else SnapshotRuleSaveResult.Saved
    }
}
