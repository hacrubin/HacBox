package com.hacrubin.hacbox.data.repo

import com.hacrubin.hacbox.data.db.RoutingProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.OutboundMode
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
            val pos = when (fields.first().trim().uppercase()) {
                "MATCH", "FINAL" -> 1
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
