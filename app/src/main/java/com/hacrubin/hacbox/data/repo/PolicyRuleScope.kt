package com.hacrubin.hacbox.data.repo

import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.RoutingProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.parser.MissingRuleSetsException
import kotlinx.serialization.json.*

internal fun resolveRoutingProfileId(
    profiles: List<RoutingProfileEntity>,
    boundId: String?,
    globalId: String,
): String {
    val candidates = listOf(boundId.orEmpty().trim(), globalId.trim(), RoutingProfileEntity.DEFAULT_ID)
    return candidates.firstOrNull { id -> id.isNotEmpty() && profiles.any { it.id == id } }
        ?: profiles.firstOrNull()?.id
        ?: RoutingProfileEntity.DEFAULT_ID
}

// Imported rules belong to their subscription. Global groups share a tag across
// routing profiles, but each profile owns its own set of rule bindings.
internal fun RoutingRuleEntity.belongsToPolicyScope(originId: Long, profileId: String): Boolean =
    originGroupId == originId &&
        (originId > 0L || this.profileId.ifBlank { RoutingProfileEntity.DEFAULT_ID } == profileId)

internal fun String.isTopologyTarget(): Boolean =
    trim().startsWith("pg:", ignoreCase = true) || trim().startsWith("node:", ignoreCase = true)

// Preview and runtime must compile the final target even in a MATCH-only document.
internal fun routingTargets(
    rules: List<RoutingRuleEntity>,
    finalOutbound: String,
    mode: OutboundMode,
    overrideJson: String = "",
): List<String> = buildList {
    rules.forEach { add(it.outbound) }
    if (mode == OutboundMode.RULE && finalOutbound.isTopologyTarget()) add(finalOutbound)
    if (mode == OutboundMode.RULE && overrideJson.isNotBlank()) {
        val root = overrideObject(overrideJson)
        if ((root?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true) {
            rewriteOverrideTargets(root) { id -> add("node:$id"); null }
        }
    }
}

internal fun overrideObject(raw: String): JsonObject? =
    runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

// Match ParseMihomoRuleLine's positional grammar, preserving comments, whitespace,
// no-resolve, regexes and unknown JSON fields. A null result leaves a target alone.
internal fun rewriteOverrideTargets(root: JsonObject, replace: (Long) -> String?): JsonObject {
    var result = root
    for (field in listOf("prependRules", "appendRules")) {
        val lines = root[field] as? JsonArray ?: continue
        val next = lines.map { item ->
            val line = (item as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@map item
            val trimmed = line.trimStart()
            if (trimmed.startsWith("#") || trimmed.startsWith("{")) return@map item
            val fields = line.split(',').toMutableList()
            val kind = fields.first().trim().uppercase()
            val pos = when {
                kind == "MATCH" || kind == "FINAL" -> 1
                kind.endsWith("-REGEX") -> fields.indexOfLast { !it.trim().equals("no-resolve", true) }.coerceAtLeast(2)
                else -> 2
            }
            val target = fields.getOrNull(pos)?.trim() ?: return@map item
            if (!target.startsWith("node:", true)) return@map item
            val id = target.substring(5).trim().toLongOrNull()?.takeIf { it > 0 } ?: return@map item
            val mapped = replace(id) ?: return@map item
            fields[pos] = fields[pos].replaceFirst(target, mapped)
            JsonPrimitive(fields.joinToString(","))
        }
        if (next != lines) result = JsonObject(result + (field to JsonArray(next)))
    }
    return result
}

internal sealed class NodeRemovalBlocked(message: String) : IllegalStateException(message) {
    class Referenced(val id: Long) : NodeRemovalBlocked("Node #$id is referenced by the configuration override")
    class Changed : NodeRemovalBlocked("The node list has changed")
    class Active : NodeRemovalBlocked("Stop the proxy before removing the last node")
    class Retesting : NodeRemovalBlocked("A timed-out node is being retested")
}

internal fun checkOverrideNodeRemoval(raw: String, removed: Set<Long>) {
    if (removed.isEmpty()) return
    forEachOverrideNode(raw) { id ->
        if (id in removed) throw NodeRemovalBlocked.Referenced(id)
    }
}

internal fun forEachOverrideNode(raw: String, checkId: (Long) -> Unit) {
    if (raw.isBlank()) return
    val root = overrideObject(raw) ?: error("Invalid configuration override")
    if ((root["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return
    rewriteOverrideTargets(root) { id -> checkId(id); null }
    for (entry in root["appendNodeGroups"] as? JsonArray ?: return) {
        val group = entry as? JsonObject ?: continue
        for (item in group["memberRefs"] as? JsonArray ?: continue) {
            val ref = (item as? JsonPrimitive)?.content?.trim() ?: continue
            if (ref.startsWith("node:", true)) ref.drop(5).trim().toLongOrNull()?.let(checkId)
        }
    }
}

internal fun checkOverrideRuleSets(required: Collection<String>, available: Collection<String>) {
    if (required.isEmpty()) return
    val ready = available.mapTo(HashSet()) { it.trim().lowercase() }
    val missing = required.filterNot { it.trim().lowercase() in ready }
    if (missing.isNotEmpty()) throw MissingRuleSetsException("Missing required override rule-set(s): ${missing.joinToString()}")
}

internal fun validRoutingReorder(
    current: List<RoutingRuleEntity>,
    expected: List<RoutingRuleEntity>,
    order: List<Long>,
): Boolean = current == expected && current.size == order.size &&
    order.toSet().size == order.size && order.toSet() == current.map { it.id }.toSet()

internal fun nodeRemovalAffectsActiveRuntime(
    removedIds: Set<Long>,
    settings: AppSettings,
    activeConfig: ProxyConfig?,
    effectiveRules: List<RoutingRuleEntity>,
    defaultFinalOutbound: String,
    hasChainedOutbound: (Long) -> Boolean = { false },
): Boolean {
    if (removedIds.isEmpty() || settings.outboundMode == OutboundMode.DIRECT) return false
    if (settings.selectedProfileId in removedIds || settings.policyGroupsEnabled) return true
    if (activeConfig != null && (activeConfig.protocol == ProxyProtocol.CHAIN || activeConfig.detourRef.isNotBlank())) {
        return true
    }
    fun refAffected(raw: String): Boolean {
        val ref = raw.trim()
        if (ref.startsWith("pg:", ignoreCase = true)) return true
        val id = when {
            ref.startsWith("node:", ignoreCase = true) -> ref.substring(5).trim().toLongOrNull()
            ref.startsWith("node_", ignoreCase = true) -> ref.substring(5).trim().toLongOrNull()
            else -> null
        } ?: return false
        return id in removedIds || hasChainedOutbound(id)
    }
    if (settings.outboundMode == OutboundMode.RULE) {
        if (refAffected(defaultFinalOutbound)) return true
        if (effectiveRules.any { it.enabled && refAffected(it.outbound) }) return true
    }
    return false
}

internal fun injectedNodeIds(raw: String, tag: String, type: String): Set<Long> {
    val root = overrideObject(raw) ?: return emptySet()
    if ((root["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return emptySet()
    val groups = root["appendNodeGroups"] as? JsonArray ?: return emptySet()
    return buildSet {
        for (entry in groups) {
            val group = entry as? JsonObject ?: continue
            val target = (group["targetGroupTag"] as? JsonPrimitive)?.content?.trim()
            if (target != tag && !(target == "*" && type.equals("selector", true))) continue
            for (item in group["memberRefs"] as? JsonArray ?: continue) {
                val ref = (item as? JsonPrimitive)?.content?.trim() ?: continue
                if (ref.startsWith("node:")) ref.substring(5).toLongOrNull()?.takeIf { it > 0 }?.let(::add)
            }
        }
    }
}

// Match subscription rules by semantic content and occurrence, not database ID.
// Reinsert local rules at their previous anchors, never blindly promote to the top.
internal fun mergeSubscriptionRules(
    old: List<RoutingRuleEntity>,
    incoming: List<RoutingRuleEntity>,
): List<RoutingRuleEntity> {
    fun key(rule: RoutingRuleEntity) = rule.copy(
        id = 0, name = "", enabled = false, orderIndex = 0, profileId = "", originGroupId = 0,
    )
    val positions = mutableMapOf<RoutingRuleEntity, ArrayDeque<Int>>()
    incoming.forEachIndexed { i, rule -> positions.getOrPut(key(rule)) { ArrayDeque() }.addLast(i + 1) }
    val slots = mutableMapOf<Int, MutableList<RoutingRuleEntity>>()
    var anchor = 0
    var sawImported = false
    for (rule in old.sortedWith(compareBy({ it.orderIndex }, { it.id }))) {
        if (rule.profileId == RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID) {
            val pos = if (anchor == 0 && sawImported) incoming.size else anchor
            slots.getOrPut(pos) { mutableListOf() }.add(rule)
        } else {
            sawImported = true
            positions[key(rule)]?.removeFirstOrNull()?.let { anchor = it }
        }
    }
    return buildList {
        addAll(slots[0].orEmpty())
        incoming.forEachIndexed { i, rule ->
            add(rule)
            addAll(slots[i + 1].orEmpty())
        }
    }.mapIndexed { i, rule -> rule.copy(orderIndex = i) }
}

internal fun reservedPolicyTag(tag: String): Boolean {
    val key = tag.trim().lowercase()
    return key in setOf("", "direct", "block", "reject", "tailscale") ||
        key.startsWith("node:") || key.startsWith("pg:") ||
        (key.startsWith("node_") && (key.drop(5).toLongOrNull() ?: 0L) > 0L)
}

internal fun canonicalPolicyMembers(refs: List<String>): List<String> =
    refs.mapNotNull { raw ->
        val ref = raw.trim()
        if (ref.isEmpty()) return@mapNotNull null
        when (ref.lowercase()) {
            "direct" -> "direct"
            "reject", "block" -> "block"
            else -> ref
        }
    }.distinct()

internal fun String.referencesPolicy(tag: String): Boolean {
    val ref = trim()
    return tag.isNotBlank() && (ref == "pg:$tag" ||
        (ref == tag && !ref.equals("proxy", true) && !reservedPolicyTag(ref)))
}

internal fun String.boundToPolicy(tag: String, primary: Boolean): Boolean =
    tag.isNotBlank() && (referencesPolicy(tag) || (primary && trim().equals("proxy", true)))

data class PolicyRuleEdit(
    val expectedOutbound: String,
    val bind: Boolean,
    val wasPrimary: Boolean,
    val oldTag: String,
)

internal fun policyRuleEdits(
    rules: List<RoutingRuleEntity>,
    oldTag: String,
    primary: Boolean,
    selectedIds: Set<Long>,
): Map<Long, PolicyRuleEdit> = buildMap {
    for (rule in rules) {
        val bind = rule.id in selectedIds
        if (bind != rule.outbound.boundToPolicy(oldTag, primary)) {
            put(rule.id, PolicyRuleEdit(rule.outbound, bind, primary, oldTag))
        }
    }
}

internal fun PolicyRuleEdit.resolve(current: String, previousTag: String?, tag: String, primary: Boolean): String {
    require(current == expectedOutbound && oldTag == previousTag.orEmpty() &&
        (previousTag == null || wasPrimary == primary) && current.boundToPolicy(oldTag, primary) != bind
    ) { "Rule binding changed. Reopen the policy editor." }
    return when {
        !bind -> if (primary) "direct" else "proxy"
        primary && current.trim().equals("proxy", true) -> current
        else -> "pg:$tag"
    }
}
