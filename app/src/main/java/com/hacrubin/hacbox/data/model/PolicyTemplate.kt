package com.hacrubin.hacbox.data.model

import com.hacrubin.hacbox.data.db.PolicyGroupEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import java.util.concurrent.atomic.AtomicReference

/** A preview of the global preset. Subscription-owned groups and rules stay in their own scope. */
internal class PolicyTemplate(
    val revision: Long,
    val groups: List<PolicyGroupDto>,
    val previous: List<PolicyGroupEntity>,
) {
    private val aiTag = groups.firstOrNull {
        it.tag == "AI 服务" || it.tag == "AI 服務" || it.tag.equals("AI", ignoreCase = true)
    }?.tag

    fun bindRule(rule: RoutingRuleEntity): RoutingRuleEntity {
        if (aiTag == null || rule.originGroupId != 0L || !rule.ruleSets.contains("geosite-category-ai-!cn")) {
            return rule
        }
        val target = rule.outbound
        return if (
            target.equals("proxy", ignoreCase = true) ||
            target == "pg:AI 服务" || target == "pg:AI 服務" || target.equals("pg:AI", ignoreCase = true)
        ) {
            rule.copy(outbound = "pg:$aiTag")
        } else {
            rule
        }
    }

    fun allGroups(existing: List<PolicyGroupDto>): List<PolicyGroupDto> =
        existing.filter { it.originGroupId != 0L } + groups
}

/**
 * Share a preset with the VPN service for one reload only. A timeout or cancellation
 * invalidates the request before a late service callback can replace the user's groups.
 */
internal class PendingPolicyTemplate {
    private val pending = AtomicReference<PolicyTemplate?>()

    fun forRevision(revision: Long): PolicyTemplate? = pending.get()?.takeIf { it.revision == revision }

    suspend fun <T> stage(template: PolicyTemplate, reload: suspend () -> T): T {
        check(pending.compareAndSet(null, template))
        return try {
            reload()
        } finally {
            pending.compareAndSet(template, null)
        }
    }

    fun claim(template: PolicyTemplate): Boolean = pending.compareAndSet(template, null)
}
