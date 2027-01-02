package li.gkd.app.snapshot

import kotlin.random.Random
import li.gkd.app.app.AppInfoRepository
import li.gkd.app.model.NodeInfo
import li.gkd.app.rule.RuleGroupPolicy
import li.gkd.app.subscription.RawSubscription
import li.gkd.app.subscription.SubscriptionEditResult
import li.gkd.app.subscription.SubscriptionRepository
import li.gkd.db.SubscriptionConfigStore
import li.gkd.db.SubscriptionIds
import li.gkd.selector.Selector
import li.gkd.selector.SelectorCompileResult
import li.gkd.selector.SelectorTypeResult
import li.gkd.selector.createDefaultSelectorTypeModel

sealed interface SnapshotRuleSaveResult {
    data object Saved : SnapshotRuleSaveResult
    data object AlreadyExists : SnapshotRuleSaveResult
    data object Updated : SnapshotRuleSaveResult

    // The rule is stored, but the local subscription, the app entry, a
    // category or a saved group switch is off, so it will not run yet.
    // Reporting plain "saved and enabled" in that state is a false success.
    data object SavedButNotEnabled : SnapshotRuleSaveResult
    data object AlreadyExistsButNotEnabled : SnapshotRuleSaveResult
    data object UpdatedButNotEnabled : SnapshotRuleSaveResult
    data class Failed(val message: String) : SnapshotRuleSaveResult
}

fun randomSnapshotRuleId(): Int = Random.nextInt(100000, 1000000)

private fun canonicalAction(action: String?): String =
    if (action == null || action == "click") "click" else action

private fun sanitizeLabel(raw: String?): String =
    raw.orEmpty()
        .map { if (it.isWhitespace() || it.code < 0x20) ' ' else it }
        .joinToString("")
        .trim()
        .replace(Regex(" +"), " ")

private fun nullsRule(
    key: Int,
    name: String,
    action: String?,
    selector: String,
    activityId: String?,
    cooldownMs: Long?,
    delayMs: Long?,
) = RawSubscription.RawAppRule(
    key = key,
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
    // 冷却：时间内只触发一次；resetMatch=app 避免应用内切页重置冷却
    actionCd = cooldownMs,
    // 延时：节点出现后等待该时长再触发，null 为立即触发
    actionDelay = delayMs,
    fastQuery = null,
    matchRoot = null,
    // FlClash 同一应用会话只触发一次，离开后由 mod9 离开监视自动暂停
    actionMaximum = if (action == "flclashStart" || action == "flclashStop") 1 else null,
    priorityTime = null,
    priorityActionMaximum = null,
    order = null,
    forcedTime = null,
    matchDelay = null,
    matchTime = null,
    resetMatch = if (cooldownMs == null) null else "app",
    snapshotUrls = null,
    excludeSnapshotUrls = null,
    exampleUrls = null,
    activityIds = activityId?.takeIf { it.isNotBlank() }?.let { listOf(it) },
    excludeActivityIds = null,
    versionCode = null,
    versionName = null,
)

/**
 * Whether [rule] in [group] already does exactly what the generated rule
 * would do. A rule that merely contains the selector among several matches,
 * targets another activity, is disabled, or carries extra gates
 * (preKeys/excludes/limits/timing) is not equivalent: treating it as
 * "already exists" would leave the user without a working rule, and
 * rewriting its cooldown would silently change a hand-written rule.
 */
private fun isEquivalentRule(
    group: RawSubscription.RawAppGroup,
    rule: RawSubscription.RawAppRule,
    selector: String,
    action: String?,
    activityIds: List<String>?,
): Boolean =
    group.valid &&
        group.enable != false &&
        group.scopeKeys.isNullOrEmpty() &&
        group.excludeActivityIds.isNullOrEmpty() &&
        group.actionMaximum == null &&
        group.actionMaximumKey == null &&
        group.matchDelay == null &&
        group.matchTime == null &&
        group.forcedTime == null &&
        group.priorityTime == null &&
        group.priorityActionMaximum == null &&
        group.fastQuery == null &&
        group.matchRoot == null &&
        group.versionCode == null &&
        group.versionName == null &&
        group.ignoreGlobalGroupMatch == null &&
        canonicalAction(rule.action) == canonicalAction(action) &&
        rule.matches == listOf(selector) &&
        rule.anyMatches.isNullOrEmpty() &&
        rule.excludeMatches.isNullOrEmpty() &&
        rule.excludeAllMatches.isNullOrEmpty() &&
        rule.preKeys.isNullOrEmpty() &&
        rule.position == null &&
        rule.swipeArg == null &&
        rule.actionCdKey == null &&
        (rule.actionMaximum == null ||
            ((action == "flclashStart" || action == "flclashStop") && rule.actionMaximum == 1)) &&
        rule.actionMaximumKey == null &&
        rule.matchDelay == null &&
        rule.matchTime == null &&
        rule.forcedTime == null &&
        rule.priorityTime == null &&
        rule.priorityActionMaximum == null &&
        rule.fastQuery == null &&
        rule.matchRoot == null &&
        rule.versionCode == null &&
        rule.versionName == null &&
        rule.excludeActivityIds.isNullOrEmpty() &&
        (rule.activityIds ?: group.activityIds) == activityIds

suspend fun saveSnapshotRule(
    tree: SnapshotNodeTree,
    node: NodeInfo,
    generated: GeneratedSelector,
    action: String?,
    preferredRuleId: Int = randomSnapshotRuleId(),
    cooldownMs: Long? = null,
    delayMs: Long? = null,
): SnapshotRuleSaveResult {
    val snapshot = tree.snapshot
    if (snapshot.appId.isBlank()) {
        return SnapshotRuleSaveResult.Failed("snapshot appId is blank")
    }
    if (action != null && action != "longClick" && action != "mediaNext" &&
        action != "flclashStart" && action != "flclashStop"
    ) {
        return SnapshotRuleSaveResult.Failed("unsupported action: $action")
    }
    if (cooldownMs != null && cooldownMs <= 0) {
        return SnapshotRuleSaveResult.Failed("cooldown must be positive")
    }
    if (delayMs != null && delayMs !in 1..3_600_000L) {
        return SnapshotRuleSaveResult.Failed("delay out of range")
    }
    // Never persist a selector that does not compile: the group would be
    // marked invalid, excluded from matching, and still reported as saved.
    when (val compiled = Selector.compile(generated.selector)) {
        is SelectorCompileResult.Failure ->
            return SnapshotRuleSaveResult.Failed(compiled.error.message ?: "invalid selector")
        is SelectorCompileResult.Success -> {
            val typed = compiled.value.validateType(createDefaultSelectorTypeModel())
            if (typed is SelectorTypeResult.Failure) {
                return SnapshotRuleSaveResult.Failed(
                    typed.error.message ?: "invalid selector"
                )
            }
        }
    }
    val label =
        sanitizeLabel(node.attr.text).takeIf { it.isNotBlank() }
            ?: sanitizeLabel(node.attr.desc).takeIf { it.isNotBlank() }
            ?: sanitizeLabel(node.attr.vid).takeIf { it.isNotBlank() }
            ?: sanitizeLabel(node.attr.name?.substringAfterLast('.')).takeIf { it.isNotBlank() }
            ?: "节点"
    val activityIds =
        snapshot.activityId?.takeIf { it.isNotBlank() }?.let { listOf(it) }
    // FlClash 启停默认 10 秒冷却防重复刷，用户选了冷却则按用户选的
    val effectiveCooldownMs =
        cooldownMs ?: if (action == "flclashStart" || action == "flclashStop") 10_000L else null
    val desiredResetMatch = if (effectiveCooldownMs == null) null else "app"
    // Saved group switches for keys that no longer exist must not be
    // inherited by a new group that happens to reuse the key.
    val configBefore =
        try {
            SubscriptionConfigStore.capture()
        } catch (e: Exception) {
            return SnapshotRuleSaveResult.Failed(e.message ?: e.toString())
        }
    val reservedConfigKeys =
        configBefore.appGroupConfigs
            .filter { it.subsId == SubscriptionIds.LOCAL && it.appId == snapshot.appId }
            .map { it.groupKey }
            .toSet()
    var alreadyExists = false
    var updated = false
    var resultGroupKey: Int? = null
    val result =
        try {
            SubscriptionRepository.editSubscription(SubscriptionIds.LOCAL) { subscription ->
                val groups = subscription.getAppGroups(snapshot.appId)
                // Only the first equivalent rule is considered/updated; other
                // rules that happen to mention the selector are left alone.
                var equivalentGroup: RawSubscription.RawAppGroup? = null
                var equivalentRuleIndex = -1
                for (group in groups) {
                    val index =
                        group.rules.indexOfFirst { rule ->
                            isEquivalentRule(
                                group,
                                rule,
                                generated.selector,
                                action,
                                activityIds,
                            )
                        }
                    if (index >= 0) {
                        equivalentGroup = group
                        equivalentRuleIndex = index
                        break
                    }
                }
                val eqGroup = equivalentGroup
                if (eqGroup != null) {
                    val rule = eqGroup.rules[equivalentRuleIndex]
                    resultGroupKey = eqGroup.key
                    val effectiveCd = rule.actionCd ?: eqGroup.actionCd
                    val effectiveDelay = rule.actionDelay ?: eqGroup.actionDelay
                    val effectiveReset = rule.resetMatch ?: eqGroup.resetMatch
                    if (
                        effectiveCd == effectiveCooldownMs &&
                            effectiveDelay == delayMs &&
                            effectiveReset == desiredResetMatch
                    ) {
                        alreadyExists = true
                        SubscriptionEditResult.Success(subscription)
                    } else {
                        updated = true
                        SubscriptionEditResult.Success(
                            subscription.copy(
                                apps =
                                    subscription.apps.map { app ->
                                        if (app.id != snapshot.appId) {
                                            app
                                        } else {
                                            app.copy(
                                                groups =
                                                    app.groups.map { group ->
                                                        if (group.key != eqGroup.key) {
                                                            group
                                                        } else {
                                                            group.copy(
                                                                rules =
                                                                    group.rules.mapIndexed {
                                                                        index,
                                                                        candidate ->
                                                                        if (
                                                                            index ==
                                                                                equivalentRuleIndex
                                                                        ) {
                                                                            candidate.copy(
                                                                                actionCd =
                                                                                    effectiveCooldownMs,
                                                                                actionDelay =
                                                                                    delayMs,
                                                                                resetMatch =
                                                                                    desiredResetMatch,
                                                                            )
                                                                        } else {
                                                                            candidate
                                                                        }
                                                                    }
                                                            )
                                                        }
                                                    }
                                            )
                                        }
                                    }
                            )
                        )
                    }
                } else {
                    // Reserve every key that is already used or referenced, so
                    // the new group cannot suddenly become another rule's
                    // scope/cooldown/prerequisite target or inherit a stale
                    // saved switch.
                    val usedIds = mutableSetOf<Int>()
                    usedIds += reservedConfigKeys
                    usedIds += subscription.globalGroups.map { it.key }
                    usedIds += subscription.categories.map { it.key }
                    groups.forEach { group ->
                        usedIds += group.key
                        usedIds += group.scopeKeys.orEmpty()
                        group.actionCdKey?.let { usedIds += it }
                        group.actionMaximumKey?.let { usedIds += it }
                        group.rules.forEach { rule ->
                            rule.key?.let { usedIds += it }
                            usedIds += rule.preKeys.orEmpty()
                            rule.actionCdKey?.let { usedIds += it }
                            rule.actionMaximumKey?.let { usedIds += it }
                        }
                    }
                    var ruleId = preferredRuleId
                    var attempts = 0
                    while (
                        (ruleId !in 100000..999999 || ruleId in usedIds) && attempts < 10000
                    ) {
                        ruleId = randomSnapshotRuleId()
                        attempts++
                    }
                    if (ruleId in usedIds) {
                        return@editSubscription SubscriptionEditResult.Rejected(
                            li.gkd.app.subscription.SubscriptionFailureReason
                                .RuleNameDuplicate,
                            listOf("rule id"),
                        )
                    }
                    resultGroupKey = ruleId
                    // Keep the hash suffix inside the length budget and make
                    // the name unique instead of failing on a name collision
                    // with an unrelated group.
                    val hash =
                        (generated.selector.hashCode() and 0xffff).toString(16).padStart(4, '0')
                    val baseName = "快照生成-${label.take(20)}-$hash"
                    val existingNames = groups.map { it.name }.toSet()
                    var groupName = baseName
                    var suffix = 2
                    while (groupName in existingNames) {
                        groupName = "$baseName-$suffix"
                        suffix++
                    }
                    val group =
                        RawSubscription.RawAppGroup(
                            key = ruleId,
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
                            activityIds = activityIds,
                            excludeActivityIds = null,
                            rules =
                                listOf(
                                    nullsRule(
                                        key = ruleId,
                                        name = label.take(48),
                                        action = action,
                                        selector = generated.selector,
                                        activityId = snapshot.activityId,
                                        cooldownMs = effectiveCooldownMs,
                                        delayMs = delayMs,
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
        is SubscriptionEditResult.Success -> {
            val enabled = isEffectivelyEnabled(snapshot.appId, resultGroupKey)
            when {
                alreadyExists ->
                    if (enabled) SnapshotRuleSaveResult.AlreadyExists
                    else SnapshotRuleSaveResult.AlreadyExistsButNotEnabled
                updated ->
                    if (enabled) SnapshotRuleSaveResult.Updated
                    else SnapshotRuleSaveResult.UpdatedButNotEnabled
                else ->
                    if (enabled) SnapshotRuleSaveResult.Saved
                    else SnapshotRuleSaveResult.SavedButNotEnabled
            }
        }
    }
}

private suspend fun isEffectivelyEnabled(appId: String, groupKey: Int?): Boolean {
    if (groupKey == null) return false
    return try {
        val config = SubscriptionConfigStore.capture()
        val subscriptionEnabled =
            config.subsItems.find { it.id == SubscriptionIds.LOCAL }?.enable ?: false
        if (!subscriptionEnabled) return false
        val appEnabled =
            config.appConfigs
                .find { it.subsId == SubscriptionIds.LOCAL && it.appId == appId }
                ?.enable
                ?: (AppInfoRepository.snapshot?.apps?.containsKey(appId) == true)
        if (!appEnabled) return false
        val subscription =
            SubscriptionRepository.snapshotFlow.value.value
                ?.subscriptions
                ?.get(SubscriptionIds.LOCAL)
                ?: return false
        val group =
            subscription.getAppGroups(appId).find { it.key == groupKey } ?: return false
        val groupConfig =
            config.appGroupConfigs.find {
                it.subsId == SubscriptionIds.LOCAL &&
                    it.appId == appId &&
                    it.groupKey == groupKey
            }
        val category = subscription.getCategory(group.name)
        val categoryConfig =
            category?.let { cat ->
                config.categoryConfigs.find {
                    it.subsId == SubscriptionIds.LOCAL && it.categoryKey == cat.key
                }
            }
        RuleGroupPolicy.getGroupEnabled(group, groupConfig, category, categoryConfig)
    } catch (e: Exception) {
        false
    }
}
