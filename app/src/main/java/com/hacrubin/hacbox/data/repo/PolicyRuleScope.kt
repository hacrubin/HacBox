package com.hacrubin.hacbox.data.repo

import com.hacrubin.hacbox.data.db.RoutingProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity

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
