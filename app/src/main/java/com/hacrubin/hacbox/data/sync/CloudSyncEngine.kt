package com.hacrubin.hacbox.data.sync

import com.hacrubin.hacbox.data.db.CustomRuleSetEntity
import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.RoutingProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppLanguage
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.DashboardStyle
import com.hacrubin.hacbox.data.model.DomainStrategyOption
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.Ipv6Mode
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxySortMode
import com.hacrubin.hacbox.data.model.RuleSetSource
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.data.repo.rewriteOverrideTargets
import com.hacrubin.hacbox.data.model.ThemeMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.encodeToJsonElement
import java.math.BigDecimal
import java.security.MessageDigest

@Serializable
internal data class SubscriptionsModuleData(
    val groups: List<SyncGroupDto> = emptyList(),
    val profiles: List<SyncProfileDto> = emptyList(),
)

@Serializable
internal data class PolicyGroupsModuleData(
    val policyGroups: List<PolicyGroupDto> = emptyList(),
    val policyGroupsEnabled: Boolean = false,
    val stripGroupEmojis: Boolean? = null,
)

@Serializable
internal data class RoutingModuleData(
    val routingProfiles: List<SyncRoutingProfileDto> = emptyList(),
    val rules: List<SyncRoutingRuleDto> = emptyList(),
    val activeRoutingProfileId: String = "",
    val ruleSetSource: String = "",
    // A MATCH-only subscription needs positive evidence that routing was exported for it.
    val fullConfigFinals: Map<Long, String> = emptyMap(),
)

@Serializable
internal data class CustomRuleSetsModuleData(
    val customRuleSets: List<SyncRuleSetEntryDto> = emptyList(),
)

@Serializable
internal data class ProxyNetworkModuleData(
    val outboundMode: String = OutboundMode.RULE.name,
    val allowLan: Boolean = false,
    val strictRoute: Boolean = true,
    val ipv6Mode: String = Ipv6Mode.ENABLE.name,
    val tunMtu: Int = 9000,
    val tunStack: String = "gvisor",
    val sniffEnabled: Boolean = true,
    val resolveDestination: Boolean = false,
    val bypassLan: Boolean = true,
    val bypassLanInCore: Boolean = true,
    val remoteDns: String = "https://1.1.1.1/dns-query",
    val remoteDnsStrategy: String = DomainStrategyOption.AUTO.name,
    val directDns: String = "https://223.5.5.5/dns-query",
    val directDnsStrategy: String = DomainStrategyOption.AUTO.name,
    val localDnsDomainSuffixes: String? = null,
    val serverDomainStrategy: String = DomainStrategyOption.AUTO.name,
    val enableDnsRouting: Boolean = true,
    val enableFakeDns: Boolean = true,
    val urlTestUrl: String = "https://www.google.com/generate_204",
    val urlTestConcurrency: Int = 20,
    val overrideJson: String = "",
    val legacyV1: Boolean = false,
)

@Serializable
private data class ProxyNetworkHashData(
    val outboundMode: String,
    val allowLan: Boolean,
    val strictRoute: Boolean,
    val ipv6Mode: String,
    val tunMtu: Int,
    val tunStack: String,
    val sniffEnabled: Boolean,
    val resolveDestination: Boolean,
    val bypassLan: Boolean,
    val bypassLanInCore: Boolean,
    val remoteDns: String,
    val remoteDnsStrategy: String,
    val directDns: String,
    val directDnsStrategy: String,
    val localDnsDomainSuffixes: String? = null,
    val serverDomainStrategy: String,
    val enableDnsRouting: Boolean,
    val enableFakeDns: Boolean,
    val urlTestUrl: String,
    val urlTestConcurrency: Int,
    val overrideJson: String? = null,
)

@Serializable
internal data class PerAppModuleData(
    val byPlatform: Map<String, JsonElement> = emptyMap(),
)

@Serializable
internal data class AppearanceModuleData(
    val themeMode: String = ThemeMode.LIGHT.name,
    val pureBlackDark: Boolean = false,
    val seedColorIndex: Int = 0,
    val language: String = AppLanguage.SYSTEM.name,
    val proxySortMode: String = ProxySortMode.DEFAULT.name,
    val dashboardStyle: String = "",
    val proxyGridColumns: Int = 0,
)

data class AndroidSyncState(
    val settings: AppSettings,
    val groups: List<ProxyGroupEntity>,
    val profiles: List<ProxyProfileEntity>,
    val rules: List<RoutingRuleEntity>,
    val routingProfiles: List<RoutingProfileEntity>,
    val policyGroups: List<PolicyGroupDto>,
    val customRuleSets: List<CustomRuleSetEntity>,
)

data class SelectivePullOutcome(
    val settings: AppSettings,
    val groupsAndProfiles: Pair<List<ProxyGroupEntity>, List<ProxyProfileEntity>>? = null,
    val rules: List<RoutingRuleEntity>? = null,
    val globalRulesOnly: Boolean = false,
    val restoredSubRuleGroupIds: Set<Long> = emptySet(),
    val groupMetadataUpgrades: List<ProxyGroupEntity> = emptyList(),
    val routingProfiles: List<RoutingProfileEntity>? = null,
    val policyGroups: List<PolicyGroupDto>? = null,
    val globalPolicyGroupsOnly: Boolean = false,
    val customRuleSets: List<CustomRuleSetEntity>? = null,
    val appliedModules: List<String> = emptyList(),
)

data class PreservedGroupReconciliation(
    val confirmed: Map<Long, Long>,
    val remap: Map<Long, Long>,
    val staleIds: Set<Long>,
    val validNewIds: Set<Long>,
) {
    fun remapOriginGroupId(originGroupId: Long): Long? {
        if (originGroupId <= 0L) return 0L
        return confirmed[originGroupId]
    }

    fun reconcileSourceGroupIds(sourceGroupIds: List<Long>): Pair<List<Long>, Boolean> {
        val hadExplicitPositive = sourceGroupIds.any { it > 0L }
        val hasActiveSentinel = sourceGroupIds.any { it == -1L }
        val out = LinkedHashSet<Long>(sourceGroupIds.size)
        for (gid in sourceGroupIds) {
            when {
                gid < 0L -> out += gid
                gid > 0L -> confirmed[gid]?.let { out += it }
            }
        }
        val restrictedAllLost = hadExplicitPositive && !hasActiveSentinel && out.isEmpty()
        return out.toList() to restrictedAllLost
    }
}

data class PreservedNodeReconciliation(
    val confirmed: Map<Long, Long>,
    val remap: Map<Long, Long>,
    val staleIds: Set<Long>,
    val validNewIds: Set<Long>,
) {
    private fun parseNodeId(ref: String): Long? {
        val trimmed = ref.trim()
        return when {
            trimmed.startsWith("node:") -> trimmed.removePrefix("node:").toLongOrNull()?.takeIf { it > 0L }
            trimmed.startsWith("node_") -> trimmed.removePrefix("node_").toLongOrNull()?.takeIf { it > 0L }
            else -> null
        }
    }

    fun reconcileProfileId(id: Long): Long? {
        if (id <= 0L) return null
        return confirmed[id]
    }

    fun reconcileRuleOutbound(outbound: String): String {
        val trimmed = outbound.trim()
        if (!trimmed.startsWith("node:")) return outbound
        val id = trimmed.removePrefix("node:").toLongOrNull()?.takeIf { it > 0L } ?: return outbound
        val mapped = confirmed[id] ?: return "proxy"
        return "node:$mapped"
    }

    fun reconcileFinal(ref: String): String {
        val id = parseNodeId(ref) ?: return ref
        return confirmed[id]?.let { "node:$it" } ?: "block"
    }

    fun reconcilePolicyGroup(
        pg: PolicyGroupDto,
        groupRec: PreservedGroupReconciliation? = null,
    ): PolicyGroupDto {
        val nextMembers = pg.memberRefs.mapNotNull { ref ->
            val id = parseNodeId(ref) ?: return@mapNotNull ref
            confirmed[id]?.let { "node:$it" }
        }.distinct()
        val selId = parseNodeId(pg.selected)
        val nextSelected = if (selId == null) {
            pg.selected
        } else {
            confirmed[selId]?.let { "node:$it" }.orEmpty()
        }
        val (nextSourceGroupIds, restrictedAllLost) = if (groupRec != null) {
            groupRec.reconcileSourceGroupIds(pg.sourceGroupIds)
        } else {
            pg.sourceGroupIds to false
        }
        // P1-02, P1-04 & P1-07 (T07/T24): If ANY policy group restricted to explicit subscription
        // groups loses ALL of its allowed groups, OR a manual policy group with explicit members
        // loses ALL of its explicit members (with no dynamic sources), fail closed to `"block"`
        // so `topology.Compile` never falls back to an unrelated ActiveProfileID or `"direct"`.
        val hadExplicitMembers = pg.memberRefs.any { it.trim().isNotEmpty() }
        val lostAllExplicitMembers = hadExplicitMembers && nextMembers.isEmpty() && !pg.includeAllNodes && nextSourceGroupIds.isEmpty()
        val lostRestricted = restrictedAllLost || lostAllExplicitMembers
        val nextIncludeAll = if (restrictedAllLost) false else pg.includeAllNodes
        val finalMembers = if (lostRestricted && nextMembers.isEmpty()) listOf("block") else nextMembers
        val finalSelected = if (lostRestricted && nextMembers.isEmpty()) "" else nextSelected
        return pg.copy(
            memberRefs = finalMembers,
            selected = finalSelected,
            sourceGroupIds = nextSourceGroupIds,
            includeAllNodes = nextIncludeAll,
        )
    }

    /**
     * Reconciles `node:<id>` references inside `overrideJson.appendNodeGroups[*].memberRefs`,
     * remapping confirmed nodes and dropping stale/unverified numeric IDs while preserving all
     * unknown JSON fields untouched.
     */
    fun reconcileOverrideJson(raw: String): String {
        if (raw.isBlank()) return raw
        val root = runCatching { CloudSyncCompactJson.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return raw
        val patched = rewriteOverrideTargets(root) { id -> confirmed[id]?.let { "node:$it" } ?: "REJECT" }
        val groups = root["appendNodeGroups"] as? JsonArray ?: return if (patched == root) raw else patched.toString()
        var changed = false
        val updated = groups.map { item ->
            val group = item as? JsonObject ?: return@map item
            val refs = group["memberRefs"] as? JsonArray ?: return@map item
            val next = mutableListOf<JsonElement>()
            val seenStrings = LinkedHashSet<String>()
            for (value in refs) {
                if (value is JsonPrimitive && value.isString) {
                    val id = parseNodeId(value.content)
                    if (id != null) {
                        val mapped = confirmed[id]
                        if (mapped != null) {
                            val nextRef = "node:$mapped"
                            if (seenStrings.add(nextRef)) {
                                next += JsonPrimitive(nextRef)
                            }
                            if (nextRef != value.content) changed = true
                        } else {
                            changed = true
                        }
                    } else if (seenStrings.add(value.content)) {
                        next += value
                    } else {
                        changed = true
                    }
                } else {
                    next += value
                }
            }
            if (next.size != refs.size || next != refs) {
                changed = true
                JsonObject(group + ("memberRefs" to JsonArray(next)))
            } else {
                group
            }
        }
        if (!changed) return if (patched == root) raw else patched.toString()
        return JsonObject(patched + ("appendNodeGroups" to JsonArray(updated))).toString()
    }
}

/**
 * Decoupled v2 modular Cloud Sync engine for Android.
 * Wire-compatible with Go `core-daemon/internal/cloudsync/engine.go`:
 * - Supports independent per-module push/pull across all 7 domains.
 * - Projects merged v2 state into top-level v1 fields so legacy v0.2.x clients can still restore.
 * - Normalizes v1 backups into synthetic v2 module envelopes on inspect/pull.
 * - Preserves unselected modules, unknown future v3+ modules, other OS per-app slices,
 *   and desktop-only process routing rules across partial updates.
 */
object CloudSyncEngine {
    const val ANDROID_PLATFORM = "android"

    private val profileCredJson = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private fun extractAccountSecret(p: ProxyProfileEntity): String {
        val cfg = runCatching {
            profileCredJson.decodeFromString<com.hacrubin.hacbox.data.model.ProxyConfig>(p.configJson)
        }.getOrNull() ?: return ""
        return com.hacrubin.hacbox.data.repo.HacBoxRepository.accountIdentityDigest(cfg, p.protocol)
    }

    private fun extractUpstreamDetourSignature(
        p: ProxyProfileEntity,
        profilesById: Map<Long, ProxyProfileEntity>,
    ): String {
        val cfg = runCatching {
            profileCredJson.decodeFromString<com.hacrubin.hacbox.data.model.ProxyConfig>(p.configJson)
        }.getOrNull() ?: return ""
        fun resolveRef(ref: String): String {
            val trimmed = ref.trim()
            if (trimmed.isEmpty()) return ""
            val pid = when {
                trimmed.startsWith("node:") -> trimmed.removePrefix("node:").toLongOrNull()
                trimmed.startsWith("node_") -> trimmed.removePrefix("node_").toLongOrNull()
                else -> null
            } ?: return trimmed
            val target = profilesById[pid] ?: return "missing:$pid"
            val tSec = extractAccountSecret(target)
            return "${target.protocol.trim().uppercase()}|${target.server.trim().lowercase()}:${target.serverPort}|$tSec"
        }
        val detourSig = resolveRef(cfg.detourRef)
        val hopSig = cfg.chainHops.map(::resolveRef).filter { it.isNotEmpty() }.joinToString("->")
        return listOf(detourSig, hopSig).filter { it.isNotEmpty() }.joinToString("||")
    }

    private fun extractSourceProvider(p: ProxyProfileEntity): String =
        runCatching {
            profileCredJson.decodeFromString<com.hacrubin.hacbox.data.model.ProxyConfig>(p.configJson)
                .sourceProvider.trim()
        }.getOrDefault("")

    private fun emptyNodeReconciliation(): PreservedNodeReconciliation =
        PreservedNodeReconciliation(
            confirmed = emptyMap(),
            remap = emptyMap(),
            staleIds = emptySet(),
            validNewIds = emptySet(),
        )

    private fun emptyGroupReconciliation(): PreservedGroupReconciliation =
        PreservedGroupReconciliation(
            confirmed = emptyMap(),
            remap = emptyMap(),
            staleIds = emptySet(),
            validNewIds = emptySet(),
        )

    /**
     * Reconciles preserved local `node:<id>` references using the repository's 7-tier 1-to-1
     * credential & provenance matcher (`HacBoxRepository.buildProfileIdRemap`), hardened with
     * cross-protocol, cross-account, and cross-subscription guards so generic display names
     * (e.g. "HK-01") never match across different accounts/servers/subscriptions.
     */
    fun reconcilePreservedNodeRefs(
        previousProfiles: List<ProxyProfileEntity>,
        newProfiles: List<ProxyProfileEntity>,
        groupRec: PreservedGroupReconciliation? = null,
        previousGroups: List<ProxyGroupEntity> = emptyList(),
        newGroups: List<ProxyGroupEntity> = emptyList(),
    ): PreservedNodeReconciliation {
        val rawRemap = com.hacrubin.hacbox.data.repo.HacBoxRepository.buildProfileIdRemap(
            oldProfiles = previousProfiles,
            newProfiles = newProfiles,
        )
        val oldById = previousProfiles.filter { it.id > 0L }.associateBy { it.id }
        val newById = newProfiles.filter { it.id > 0L }.associateBy { it.id }
        val oldGroupById = previousGroups.filter { it.id > 0L }.associateBy { it.id }
        val newGroupById = newGroups.filter { it.id > 0L }.associateBy { it.id }

        val confirmed = HashMap<Long, Long>(rawRemap.size)
        for ((oldId, newId) in rawRemap) {
            val oldP = oldById[oldId] ?: continue
            val newP = newById[newId] ?: continue
            val oldProto = oldP.protocol.trim().uppercase()
            val newProto = newP.protocol.trim().uppercase()
            if (oldProto.isNotEmpty() && newProto.isNotEmpty() && oldProto != newProto) {
                continue
            }
            val oldServer = oldP.server.trim().lowercase()
            val newServer = newP.server.trim().lowercase()
            val bothHaveEndpoint = oldServer.isNotEmpty() && oldP.serverPort > 0 && newServer.isNotEmpty() && newP.serverPort > 0
            val sameEndpoint = bothHaveEndpoint && oldServer == newServer && oldP.serverPort == newP.serverPort

            val oldProv = extractSourceProvider(oldP)
            val newProv = extractSourceProvider(newP)
            val sameNamedProvider = oldProv.isNotEmpty() && oldProv == newProv

            val oldGroup = oldGroupById[oldP.groupId]
            val newGroup = newGroupById[newP.groupId]
            val oldSubUrl = oldGroup?.subscriptionUrl?.trim().orEmpty()
            val newSubUrl = newGroup?.subscriptionUrl?.trim().orEmpty()
            val explicitlyDifferentSub = oldSubUrl.isNotEmpty() && newSubUrl.isNotEmpty() && oldSubUrl != newSubUrl
            val sameMatchedGroup = groupRec != null && groupRec.confirmed[oldP.groupId] == newP.groupId
            val explicitlyDifferentMatchedGroup = groupRec != null &&
                oldP.groupId > 0L && newP.groupId > 0L &&
                groupRec.confirmed[oldP.groupId] != newP.groupId
            val sameSubUrl = oldSubUrl.isNotEmpty() && oldSubUrl == newSubUrl
            // P1-03: `sourceProvider` is a local provider label (e.g. "default") that can collide
            // across distinct subscriptions; it only proves shared provenance when subscription
            // URLs and group reconciliation do not contradict it.
            val provenSameProvenance = sameSubUrl || (sameNamedProvider && !explicitlyDifferentSub && !explicitlyDifferentMatchedGroup)
            val sameName = oldP.name.trim().equals(newP.name.trim(), ignoreCase = true)

            val oldSec = extractAccountSecret(oldP)
            val newSec = extractAccountSecret(newP)
            val anySecPresent = oldSec.isNotEmpty() || newSec.isNotEmpty()
            val secMatches = anySecPresent && oldSec == newSec
            if (anySecPresent && !secMatches) {
                // P1-03, P1-04 & P1-06: Never map across different account credentials (including
                // WireGuard private key / local addresses, MASQUE, OpenVPN, SSH, Snell, etc.) if
                // subscriptions/groups explicitly differ, or without exact same name + same server/proven same subscription.
                if (explicitlyDifferentSub || explicitlyDifferentMatchedGroup || !sameName || (!sameEndpoint && !provenSameProvenance)) {
                    continue
                }
            }
            if (explicitlyDifferentSub && !anySecPresent) {
                // Unauthenticated / secret-less nodes across explicitly different subscription URLs
                // cannot prove shared account identity and must never cross-match.
                continue
            }
            val oldDetour = extractUpstreamDetourSignature(oldP, oldById)
            val newDetour = extractUpstreamDetourSignature(newP, newById)
            if (oldDetour != newDetour) continue
            if (bothHaveEndpoint && !sameEndpoint && !secMatches) {
                // Different server:port without matching account secret requires proven same group/provider
                // and must never cross explicitly different subscription URLs.
                val hasGroupInfo = groupRec != null || previousGroups.isNotEmpty() || newGroups.isNotEmpty()
                if (explicitlyDifferentSub || (!provenSameProvenance && (!hasGroupInfo || !sameMatchedGroup))) {
                    continue
                }
            }
            confirmed[oldId] = newId
        }
        // Confirm an upstream chain from its leaves. A change three hops away must
        // invalidate its dependents too. Cycles and dangling hops never become ready.
        // Resolve the ordered child IDs before consuming any CHAIN candidate.
        // Otherwise two same-name parents can steal each other's only valid match.
        data class ChainKey(
            val group: Long, val protocol: String, val name: String, val provider: String, val source: String,
            val account: String, val hops: List<Long>, val signature: String,
        )
        data class Dependencies(val links: List<Long>, val chain: ChainKey?)
        fun dependencies(p: ProxyProfileEntity, all: Map<Long, ProxyProfileEntity>): Dependencies {
            val cfg = runCatching { profileCredJson.decodeFromString<ProxyConfig>(p.configJson) }.getOrNull()
                ?: return Dependencies(emptyList(), null)
            val links = (listOf(cfg.detourRef) + cfg.chainHops).mapNotNull { ref ->
                val s = ref.trim()
                if (s.startsWith("node:") || s.startsWith("node_")) s.drop(5).toLongOrNull() else null
            }
            val chain = if (cfg.chainHops.isEmpty()) null else ChainKey(
                p.groupId, p.protocol.trim().uppercase().ifEmpty { cfg.protocol.name }, p.name.trim(),
                cfg.sourceProvider.trim(), cfg.sourceName.trim(), HacBoxRepository.accountIdentityDigest(cfg, p.protocol),
                links, extractUpstreamDetourSignature(p, all),
            )
            return Dependencies(links, chain)
        }
        val oldDeps = oldById.mapValues { dependencies(it.value, oldById) }
        val newDeps = newById.mapValues { dependencies(it.value, newById) }
        val chains = HashMap<ChainKey, Long>()
        for ((id, deps) in newDeps) {
            val key = deps.chain ?: continue
            chains[key] = if (key in chains) 0L else id
        }
        val tentative = confirmed.toMap()
        confirmed.clear()
        val used = hashSetOf<Long>()
        val dependents = HashMap<Long, MutableList<Long>>()
        val pending = HashMap<Long, Int>()
        val ready = ArrayDeque<Long>()
        for ((id, deps) in oldDeps) {
            val refs = deps.links
            pending[id] = refs.size
            if (refs.isEmpty()) ready.addLast(id)
            for (ref in refs) dependents.getOrPut(ref) { mutableListOf() }.add(id)
        }
        while (ready.isNotEmpty()) {
            val id = ready.removeFirst()
            val p = oldById.getValue(id)
            val deps = oldDeps.getValue(id)
            val refs = deps.links.map { confirmed.getValue(it) }
            val next = if (deps.chain != null) {
                val group = if (groupRec != null && p.groupId > 0) groupRec.confirmed[p.groupId] ?: continue else p.groupId
                chains[deps.chain.copy(group = group, hops = refs)] ?: continue
            } else {
                val mapped = tentative[id] ?: continue
                val target = newDeps.getValue(mapped)
                if (target.chain != null || target.links != refs) continue
                mapped
            }
            if (next <= 0 || !used.add(next)) continue
            confirmed[id] = next
            for (parent in dependents[id].orEmpty()) {
                val left = pending.getValue(parent) - 1
                pending[parent] = left
                if (left == 0) ready.addLast(parent)
            }
        }
        val remap = confirmed.filter { (oldId, newId) -> oldId != newId }
        val staleIds = oldById.keys - confirmed.keys
        return PreservedNodeReconciliation(
            confirmed = confirmed,
            remap = remap,
            staleIds = staleIds,
            validNewIds = newById.keys,
        )
    }

    /**
     * Reconciles preserved local group IDs (for `originGroupId`, `sourceGroupIds`, and
     * `lastProfileByGroup`) 1-to-1 by `(type, subscriptionUrl)` then unambiguous `(type, name)`.
     */
    fun reconcilePreservedGroupRefs(
        previousGroups: List<ProxyGroupEntity>,
        newGroups: List<ProxyGroupEntity>,
    ): PreservedGroupReconciliation {
        val newById = newGroups.filter { it.id > 0L }.associateBy { it.id }
        val usedNewIds = HashSet<Long>(newGroups.size)
        val matched = HashMap<Long, Long>(previousGroups.size)

        fun urlKey(g: ProxyGroupEntity): String? {
            val url = g.subscriptionUrl.trim()
            if (url.isEmpty()) return null
            return "${g.type.trim().uppercase()}\u0000$url"
        }
        fun nameKey(g: ProxyGroupEntity): String =
            "${g.type.trim().uppercase()}\u0000${g.name.trim().lowercase()}"

        val newByUrl = HashMap<String, MutableList<ProxyGroupEntity>>()
        val newByName = HashMap<String, MutableList<ProxyGroupEntity>>()
        for (g in newGroups) {
            if (g.id <= 0L) continue
            urlKey(g)?.let { newByUrl.getOrPut(it) { mutableListOf() }.add(g) }
            newByName.getOrPut(nameKey(g)) { mutableListOf() }.add(g)
        }

        // Tier 1: Exact subscription URL match (1-to-1)
        for (old in previousGroups) {
            if (old.id <= 0L) continue
            val uk = urlKey(old) ?: continue
            val candidates = newByUrl[uk]?.filter { it.id !in usedNewIds }.orEmpty()
            val hit = candidates.firstOrNull { it.id == old.id } ?: candidates.singleOrNull()
            if (hit != null) {
                matched[old.id] = hit.id
                usedNewIds += hit.id
            }
        }
        // Tier 2: Unambiguous (type, name) match for groups without conflicting subscription URLs
        for (old in previousGroups) {
            if (old.id <= 0L || old.id in matched) continue
            val oldUrl = old.subscriptionUrl.trim()
            val candidates = newByName[nameKey(old)]
                ?.filter { cand ->
                    cand.id !in usedNewIds &&
                        (oldUrl.isEmpty() || cand.subscriptionUrl.trim().isEmpty() || cand.subscriptionUrl.trim() == oldUrl)
                }
                .orEmpty()
            val hit = candidates.firstOrNull { it.id == old.id } ?: candidates.singleOrNull()
            if (hit != null) {
                matched[old.id] = hit.id
                usedNewIds += hit.id
            }
        }

        val remap = matched.filter { (oldId, newId) -> oldId != newId }
        val staleIds = previousGroups.mapNotNull { it.id.takeIf { id -> id > 0L } }.toSet() - matched.keys
        return PreservedGroupReconciliation(
            confirmed = matched,
            remap = remap,
            staleIds = staleIds,
            validNewIds = newById.keys,
        )
    }

    /**
     * Reconciles persisted active selection (`selectedGroupId`, `selectedProfileId`, and
     * `lastProfileByGroup`) through node & group fingerprint reconciliation so colliding numeric IDs
     * never hijack active selection to a different node.
     */
    fun reconcileSelectedSettings(
        cur: AppSettings,
        nodeRec: PreservedNodeReconciliation,
        groupRec: PreservedGroupReconciliation,
        insertedGroupIds: List<Long>,
        insertedProfileByGroup: Map<Long, List<Long>>,
    ): AppSettings {
        val profileGroupById = HashMap<Long, Long>()
        for ((gid, pids) in insertedProfileByGroup) {
            for (pid in pids) {
                profileGroupById[pid] = gid
            }
        }

        val resolvedSelectedProfile = nodeRec.reconcileProfileId(cur.selectedProfileId)
        val nextGroupId: Long
        val nextProfileId: Long
        if (resolvedSelectedProfile != null && resolvedSelectedProfile in profileGroupById) {
            nextProfileId = resolvedSelectedProfile
            nextGroupId = profileGroupById[resolvedSelectedProfile]!!
        } else {
            val preferredGroup = groupRec.remapOriginGroupId(cur.selectedGroupId)
                ?.takeIf { it in insertedGroupIds && !insertedProfileByGroup[it].isNullOrEmpty() }
            nextGroupId = preferredGroup
                ?: insertedGroupIds.firstOrNull { !insertedProfileByGroup[it].isNullOrEmpty() }
                ?: groupRec.remapOriginGroupId(cur.selectedGroupId)?.takeIf { it in insertedGroupIds }
                ?: insertedGroupIds.firstOrNull()
                ?: 1L
            nextProfileId = insertedProfileByGroup[nextGroupId]?.firstOrNull() ?: -1L
        }

        val nextLastByGroup = LinkedHashMap<Long, Long>()
        for ((oldGid, oldPid) in cur.lastProfileByGroup) {
            val mappedPid = nodeRec.reconcileProfileId(oldPid) ?: continue
            val actualGid = profileGroupById[mappedPid] ?: continue
            val mappedGid = groupRec.remapOriginGroupId(oldGid) ?: actualGid
            val targetGid = if (mappedPid in insertedProfileByGroup[mappedGid].orEmpty()) mappedGid else actualGid
            nextLastByGroup[targetGid] = mappedPid
        }
        return cur.copy(
            selectedGroupId = nextGroupId,
            selectedProfileId = nextProfileId,
            lastProfileByGroup = nextLastByGroup,
        )
    }

    private fun canonicalHash(json: String): String {
        val el = runCatching { CloudSyncCompactJson.parseToJsonElement(json) }.getOrNull()
        val canonical = if (el != null) renderCanonicalJson(el) else json
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /**
     * Cross-platform sparse key-sorted canonical JSON renderer matching Go's `canonicalHash`
     * byte-for-byte regardless of Kotlin `encodeDefaults` vs Go `omitempty` or struct field order.
     */
    private fun isCanonicalZeroOrEmpty(el: JsonElement): Boolean = when (el) {
        is JsonNull -> true
        is JsonPrimitive -> when {
            el.isString -> el.content.isEmpty()
            el.booleanOrNull != null -> el.booleanOrNull == false
            else -> runCatching { BigDecimal(el.content).compareTo(BigDecimal.ZERO) == 0 }.getOrDefault(false)
        }
        is JsonArray -> el.isEmpty()
        is JsonObject -> el.values.all(::isCanonicalZeroOrEmpty)
    }

    private fun renderCanonicalJson(el: JsonElement): String {
        val sb = StringBuilder()
        appendCanonicalJson(sb, el)
        return sb.toString()
    }

    private fun appendCanonicalJson(sb: StringBuilder, el: JsonElement) {
        when (el) {
            is JsonNull -> sb.append("null")
            is JsonPrimitive -> when {
                el.isString -> sb.append(CloudSyncCompactJson.encodeToString(JsonPrimitive.serializer(), el))
                el.booleanOrNull != null -> sb.append(if (el.booleanOrNull == true) "true" else "false")
                else -> {
                    val norm = runCatching {
                        val bd = BigDecimal(el.content).stripTrailingZeros()
                        if (bd.compareTo(BigDecimal.ZERO) == 0) "0" else bd.toPlainString()
                    }.getOrDefault(el.content)
                    sb.append(norm)
                }
            }
            is JsonArray -> {
                sb.append('[')
                el.forEachIndexed { idx, item ->
                    if (idx > 0) sb.append(',')
                    appendCanonicalJson(sb, item)
                }
                sb.append(']')
            }
            is JsonObject -> {
                sb.append('{')
                var first = true
                for (key in el.keys.sorted()) {
                    val v = el[key] ?: continue
                    if (isCanonicalZeroOrEmpty(v)) continue
                    if (!first) sb.append(',')
                    first = false
                    sb.append(CloudSyncCompactJson.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(key)))
                    sb.append(':')
                    appendCanonicalJson(sb, v)
                }
                sb.append('}')
            }
        }
    }

    private fun normalizeSubscriptionsForHash(data: SubscriptionsModuleData): SubscriptionsModuleData =
        SubscriptionsModuleData(
            groups = data.groups.map {
                it.copy(lastUpdatedMs = 0L, uploadBytes = 0L, downloadBytes = 0L, totalBytes = 0L, expireMs = 0L)
            },
            profiles = data.profiles.map {
                it.copy(latencyMs = 0, txBytes = 0L, rxBytes = 0L, createdAt = 0L)
            },
        )

    private fun normalizeRoutingForHash(data: RoutingModuleData): RoutingModuleData {
        val rps = if (data.routingProfiles.isEmpty()) {
            listOf(SyncRoutingProfileDto("default", "Default", "proxy", 0, 0L))
        } else {
            data.routingProfiles.map { rp ->
                if (rp.id == "default") rp.copy(name = "Default") else rp
            }
        }
        val activeId = data.activeRoutingProfileId.trim().ifBlank { "default" }
        // Ignore desktop-only process rules and local Room auto-increment IDs when checking equality.
        // P2-01: Normalize profileId symmetrically with Go (`""` for subscription-owned rules,
        // `"default"` for global rules with blank profileId).
        val portableRules = data.rules
            .filter { CloudSyncMapper.fromSyncRuleOrNull(it) != null }
            .map { r ->
                val normProfileId = when {
                    r.originGroupId > 0L && !r.userManaged -> ""
                    r.profileId.isBlank() -> "default"
                    else -> r.profileId
                }
                r.copy(id = 0L, profileId = normProfileId)
            }
        return data.copy(
            routingProfiles = rps,
            rules = portableRules,
            activeRoutingProfileId = activeId,
        )
    }

    private fun normalizePolicyGroupsForHash(data: PolicyGroupsModuleData): PolicyGroupsModuleData =
        data.copy(policyGroups = data.policyGroups.map { it.copy(id = 0L) })

    private fun normalizeRuleSetsForHash(entries: List<SyncRuleSetEntryDto>): CustomRuleSetsModuleData =
        CustomRuleSetsModuleData(
            customRuleSets = entries.map {
                it.copy(ready = false, fileSizeBytes = 0L, lastUpdatedMs = 0L, lastError = "")
            }.sortedBy { it.tag.lowercase() },
        )

    private val strictOverrideJson = Json {
        isLenient = false
        ignoreUnknownKeys = true
    }

    /**
     * Validates candidate settings before committing a cloud sync pull so malformed
     * override JSON or conflicting managed controller/MCP ports are rejected atomically.
     */
    fun validateCandidateSettings(candidate: AppSettings): String? {
        val rawOverride = candidate.overrideJson.trim()
        if (rawOverride.isNotEmpty()) {
            val wrapper = runCatching { strictOverrideJson.parseToJsonElement(rawOverride) as? JsonObject }.getOrNull()
                ?: return "Synced override JSON is invalid (must be a JSON object)"
            if ("jsonMergePatch" in wrapper || "enabled" in wrapper) {
                val enabledEl = wrapper["enabled"]
                if (enabledEl != null) {
                    val prim = enabledEl as? JsonPrimitive
                    if (prim == null || prim.isString || (prim.content != "true" && prim.content != "false")) {
                        return "Synced override JSON has invalid enabled flag"
                    }
                }
                val patchEl = wrapper["jsonMergePatch"]
                if (patchEl != null) {
                    val prim = patchEl as? JsonPrimitive
                    if (prim == null || !prim.isString) {
                        return "Synced override jsonMergePatch must be a JSON string"
                    }
                    val inner = prim.content.trim()
                    if (inner.isNotEmpty()) {
                        val innerObj = runCatching { strictOverrideJson.parseToJsonElement(inner) as? JsonObject }.getOrNull()
                        if (innerObj == null) {
                            return "Synced override jsonMergePatch is not a valid JSON object"
                        }
                    }
                }
            }
        }
        val conflict = ExternalControllerSettings.effectiveSettingsConflictError(
            overrideJson = candidate.overrideJson,
            policyGroupsEnabled = candidate.policyGroupsEnabled,
            mixedPort = candidate.mixedPort,
            allowLan = candidate.allowLan,
            external = candidate.externalController,
            mcpPort = candidate.remoteMcp.loopbackPort,
        )
        if (conflict != null) {
            return "Synced settings conflict with local controller/MCP ports: $conflict"
        }
        return null
    }

    private fun normalizeProxyNetworkForHash(data: ProxyNetworkModuleData): ProxyNetworkHashData =
        ProxyNetworkHashData(
            outboundMode = data.outboundMode,
            allowLan = data.allowLan,
            strictRoute = data.strictRoute,
            ipv6Mode = data.ipv6Mode,
            tunMtu = data.tunMtu,
            tunStack = data.tunStack,
            sniffEnabled = data.sniffEnabled,
            resolveDestination = data.resolveDestination,
            bypassLan = data.bypassLan,
            bypassLanInCore = data.bypassLanInCore,
            remoteDns = data.remoteDns,
            remoteDnsStrategy = data.remoteDnsStrategy,
            directDns = data.directDns,
            directDnsStrategy = data.directDnsStrategy,
            localDnsDomainSuffixes = data.localDnsDomainSuffixes?.trim()?.takeIf { it.isNotEmpty() },
            serverDomainStrategy = data.serverDomainStrategy,
            enableDnsRouting = data.enableDnsRouting,
            enableFakeDns = data.enableFakeDns,
            urlTestUrl = data.urlTestUrl,
            urlTestConcurrency = data.urlTestConcurrency,
            overrideJson = data.overrideJson.takeIf { it.isNotEmpty() },
        )

    private fun normalizeAppearanceForHash(data: AppearanceModuleData): AppearanceModuleData =
        data.copy(dashboardStyle = data.dashboardStyle.trim().lowercase())

    private fun buildLocalAndroidPerApp(settings: AppSettings): AndroidPlatformSnapshotDto =
        AndroidPlatformSnapshotDto(
            perAppEnabled = settings.perAppEnabled,
            perAppBypassMode = settings.perAppBypassMode,
            perAppPackages = settings.perAppPackages.sorted(),
            perAppBypassPackages = settings.perAppBypassPackages.sorted(),
            perAppProxyPackages = settings.perAppProxyPackages.sorted(),
        )

    private fun countAndroidPerApp(snap: AndroidPlatformSnapshotDto): Int =
        snap.perAppPackages.size

    // Pending is local recovery state. Relay the original subscription scope,
    // while bindRouting still gates activation on the corresponding rules.
    private fun subscriptionData(local: AndroidSyncState) = SubscriptionsModuleData(
        groups = local.groups.map { group ->
            val dto = CloudSyncMapper.toSyncGroup(group)
            if (group.pendingSyncRouting) dto.copy(importMode = "FULL_CONFIG") else dto
        },
        profiles = local.profiles.map(CloudSyncMapper::toSyncProfile),
    )

    private fun buildLocalModuleData(id: String, local: AndroidSyncState): Pair<Any, Int> = when (id) {
        SyncModuleIds.SUBSCRIPTIONS -> {
            val d = subscriptionData(local)
            d to d.profiles.size
        }
        SyncModuleIds.POLICY_GROUPS -> {
            val d = PolicyGroupsModuleData(
                policyGroups = local.policyGroups,
                policyGroupsEnabled = local.settings.policyGroupsEnabled,
                stripGroupEmojis = local.settings.stripGroupEmojis,
            )
            d to d.policyGroups.size
        }
        SyncModuleIds.ROUTING -> {
            val d = RoutingModuleData(
                fullConfigFinals = fullConfigFinals(local.groups),
                routingProfiles = local.routingProfiles.map(CloudSyncMapper::toSyncRoutingProfile),
                rules = local.rules.map(CloudSyncMapper::toSyncRule),
                activeRoutingProfileId = local.settings.activeRoutingProfileId.ifBlank { "default" },
                ruleSetSource = local.settings.ruleSetSource.name,
            )
            d to d.rules.size
        }
        SyncModuleIds.CUSTOM_RULESETS -> {
            val d = CustomRuleSetsModuleData(
                customRuleSets = local.customRuleSets.map(CloudSyncMapper::toSyncRuleSetEntry),
            )
            d to d.customRuleSets.size
        }
        SyncModuleIds.PROXY_NETWORK -> {
            val s = local.settings
            val d = ProxyNetworkModuleData(
                outboundMode = s.outboundMode.name,
                allowLan = s.allowLan,
                strictRoute = s.strictRoute,
                ipv6Mode = s.ipv6Mode.name,
                tunMtu = s.tunMtu,
                tunStack = s.tunStack,
                sniffEnabled = s.sniffEnabled,
                resolveDestination = s.resolveDestination,
                bypassLan = s.bypassLan,
                bypassLanInCore = s.bypassLanInCore,
                remoteDns = s.remoteDns,
                remoteDnsStrategy = s.remoteDnsStrategy.name,
                directDns = s.directDns,
                directDnsStrategy = s.directDnsStrategy.name,
                localDnsDomainSuffixes = s.localDnsDomainSuffixes.trim(),
                serverDomainStrategy = s.serverDomainStrategy.name,
                enableDnsRouting = s.enableDnsRouting,
                enableFakeDns = s.enableFakeDns,
                urlTestUrl = s.urlTestUrl,
                urlTestConcurrency = s.urlTestConcurrency,
                overrideJson = s.overrideJson,
            )
            d to 1
        }
        SyncModuleIds.PER_APP -> {
            val snap = buildLocalAndroidPerApp(local.settings)
            snap to countAndroidPerApp(snap)
        }
        SyncModuleIds.APPEARANCE -> {
            val s = local.settings
            val d = AppearanceModuleData(
                themeMode = s.themeMode.name,
                pureBlackDark = s.pureBlackDark,
                seedColorIndex = s.seedColorIndex,
                language = s.language.name,
                proxySortMode = s.proxySortMode.name,
                dashboardStyle = s.dashboardStyle.name,
                proxyGridColumns = s.proxyGridColumns,
            )
            d to 1
        }
        else -> Unit to 0
    }

    private fun hashForModule(id: String, decoded: Any): String = when (id) {
        SyncModuleIds.SUBSCRIPTIONS -> canonicalHash(
            CloudSyncCompactJson.encodeToString(
                SubscriptionsModuleData.serializer(),
                normalizeSubscriptionsForHash(decoded as SubscriptionsModuleData),
            ),
        )
        SyncModuleIds.POLICY_GROUPS -> canonicalHash(
            CloudSyncCompactJson.encodeToString(
                PolicyGroupsModuleData.serializer(),
                normalizePolicyGroupsForHash(decoded as PolicyGroupsModuleData),
            ),
        )
        SyncModuleIds.ROUTING -> canonicalHash(
            CloudSyncCompactJson.encodeToString(
                RoutingModuleData.serializer(),
                normalizeRoutingForHash(decoded as RoutingModuleData),
            ),
        )
        SyncModuleIds.CUSTOM_RULESETS -> canonicalHash(
            CloudSyncCompactJson.encodeToString(
                CustomRuleSetsModuleData.serializer(),
                normalizeRuleSetsForHash((decoded as CustomRuleSetsModuleData).customRuleSets),
            ),
        )
        SyncModuleIds.PROXY_NETWORK -> canonicalHash(
            CloudSyncCompactJson.encodeToString(
                ProxyNetworkHashData.serializer(),
                normalizeProxyNetworkForHash(decoded as ProxyNetworkModuleData),
            ),
        )
        SyncModuleIds.PER_APP -> canonicalHash(
            CloudSyncCompactJson.encodeToString(
                AndroidPlatformSnapshotDto.serializer(),
                decoded as AndroidPlatformSnapshotDto,
            ),
        )
        SyncModuleIds.APPEARANCE -> canonicalHash(
            CloudSyncCompactJson.encodeToString(
                AppearanceModuleData.serializer(),
                normalizeAppearanceForHash(decoded as AppearanceModuleData),
            ),
        )
        else -> ""
    }

    private fun localHash(id: String, local: AndroidSyncState): String {
        val (data, _) = buildLocalModuleData(id, local)
        return hashForModule(id, data)
    }

    private fun localCount(id: String, local: AndroidSyncState): Int =
        buildLocalModuleData(id, local).second

    /**
     * Normalizes any decoded SyncPayload (v1 legacy or v2 modular) into a populated Modules map
     * while preserving unknown future modules verbatim.
     */
    fun normalizePayload(payload: SyncPayloadDto?): MutableMap<String, ModuleEnvelopeDto> {
        val out = LinkedHashMap<String, ModuleEnvelopeDto>()
        if (payload == null) return out
        out.putAll(payload.modules)

        // For v2 modular backups, `modules` is authoritative (even if empty): a module absent
        // from `modules` was never uploaded and must NEVER be synthesized from v1 fields.
        if (payload.engineVersion >= SYNC_ENGINE_VERSION) {
            return out
        }

        fun synth(scope: String, count: Int, hash: String, dataEl: JsonElement): ModuleEnvelopeDto =
            ModuleEnvelopeDto(
                version = 1,
                scope = scope,
                updatedAtMs = payload.updatedAtMs,
                deviceName = payload.deviceName,
                platform = payload.platform,
                hash = hash,
                itemCount = count,
                data = dataEl,
            )

        if (SyncModuleIds.SUBSCRIPTIONS !in out) {
            val d = SubscriptionsModuleData(payload.groups, payload.profiles)
            out[SyncModuleIds.SUBSCRIPTIONS] = synth(
                SyncModuleIds.SCOPE_SHARED,
                d.profiles.size,
                hashForModule(SyncModuleIds.SUBSCRIPTIONS, d),
                CloudSyncCompactJson.encodeToJsonElement(SubscriptionsModuleData.serializer(), d),
            )
        }
        if (SyncModuleIds.POLICY_GROUPS !in out &&
            (payload.engineVersion >= SYNC_ENGINE_VERSION || payload.policyGroups.isNotEmpty() || payload.sharedSettings.policyGroupsEnabled)
        ) {
            val d = PolicyGroupsModuleData(
                policyGroups = payload.policyGroups,
                policyGroupsEnabled = payload.sharedSettings.policyGroupsEnabled,
                stripGroupEmojis = payload.sharedSettings.stripGroupEmojis,
            )
            out[SyncModuleIds.POLICY_GROUPS] = synth(
                SyncModuleIds.SCOPE_SHARED,
                d.policyGroups.size,
                hashForModule(SyncModuleIds.POLICY_GROUPS, d),
                CloudSyncCompactJson.encodeToJsonElement(PolicyGroupsModuleData.serializer(), d),
            )
        }
        if (SyncModuleIds.ROUTING !in out) {
            val d = RoutingModuleData(
                fullConfigFinals = fullConfigFinals(payload.groups.map(CloudSyncMapper::fromSyncGroup)),
                routingProfiles = payload.routingProfiles,
                rules = payload.rules,
                activeRoutingProfileId = payload.sharedSettings.activeRoutingProfileId.orEmpty(),
                ruleSetSource = payload.sharedSettings.ruleSetSource,
            )
            out[SyncModuleIds.ROUTING] = synth(
                SyncModuleIds.SCOPE_SHARED,
                d.rules.size,
                hashForModule(SyncModuleIds.ROUTING, d),
                CloudSyncCompactJson.encodeToJsonElement(RoutingModuleData.serializer(), d),
            )
        }
        if (SyncModuleIds.CUSTOM_RULESETS !in out && payload.customRuleSets.isNotEmpty()) {
            val d = CustomRuleSetsModuleData(payload.customRuleSets)
            out[SyncModuleIds.CUSTOM_RULESETS] = synth(
                SyncModuleIds.SCOPE_SHARED,
                d.customRuleSets.size,
                hashForModule(SyncModuleIds.CUSTOM_RULESETS, d),
                CloudSyncCompactJson.encodeToJsonElement(CustomRuleSetsModuleData.serializer(), d),
            )
        }
        if (SyncModuleIds.PROXY_NETWORK !in out) {
            val s = payload.sharedSettings
            val d = ProxyNetworkModuleData(
                outboundMode = s.outboundMode,
                allowLan = s.allowLan,
                strictRoute = s.strictRoute,
                ipv6Mode = s.ipv6Mode,
                tunMtu = s.tunMtu,
                tunStack = s.tunStack,
                sniffEnabled = s.sniffEnabled,
                resolveDestination = s.resolveDestination,
                bypassLan = s.bypassLan,
                bypassLanInCore = s.bypassLanInCore,
                remoteDns = s.remoteDns,
                remoteDnsStrategy = s.remoteDnsStrategy,
                directDns = s.directDns,
                directDnsStrategy = s.directDnsStrategy,
                localDnsDomainSuffixes = s.localDnsDomainSuffixes,
                serverDomainStrategy = s.serverDomainStrategy,
                enableDnsRouting = s.enableDnsRouting,
                enableFakeDns = s.enableFakeDns,
                urlTestUrl = s.urlTestUrl,
                urlTestConcurrency = s.urlTestConcurrency,
                overrideJson = s.overrideJson,
                legacyV1 = payload.engineVersion < SYNC_ENGINE_VERSION,
            )
            out[SyncModuleIds.PROXY_NETWORK] = synth(
                SyncModuleIds.SCOPE_SHARED,
                1,
                hashForModule(SyncModuleIds.PROXY_NETWORK, d),
                CloudSyncCompactJson.encodeToJsonElement(ProxyNetworkModuleData.serializer(), d),
            )
        }
        if (SyncModuleIds.PER_APP !in out && payload.platformSnapshots.isNotEmpty()) {
            val d = PerAppModuleData(byPlatform = LinkedHashMap(payload.platformSnapshots))
            val androidSnap = payload.platformSnapshots[ANDROID_PLATFORM]?.let { el ->
                runCatching { CloudSyncCompactJson.decodeFromJsonElement(AndroidPlatformSnapshotDto.serializer(), el) }.getOrNull()
            }
            out[SyncModuleIds.PER_APP] = synth(
                SyncModuleIds.SCOPE_PLATFORM,
                androidSnap?.let(::countAndroidPerApp) ?: d.byPlatform.size,
                androidSnap?.let { hashForModule(SyncModuleIds.PER_APP, it) }.orEmpty(),
                CloudSyncCompactJson.encodeToJsonElement(PerAppModuleData.serializer(), d),
            )
        }
        if (SyncModuleIds.APPEARANCE !in out) {
            val s = payload.sharedSettings
            val d = AppearanceModuleData(
                themeMode = s.themeMode,
                pureBlackDark = s.pureBlackDark,
                seedColorIndex = s.seedColorIndex,
                language = s.language,
                proxySortMode = s.proxySortMode,
                dashboardStyle = s.dashboardStyle,
                proxyGridColumns = s.proxyGridColumns,
            )
            out[SyncModuleIds.APPEARANCE] = synth(
                SyncModuleIds.SCOPE_SHARED,
                1,
                hashForModule(SyncModuleIds.APPEARANCE, d),
                CloudSyncCompactJson.encodeToJsonElement(AppearanceModuleData.serializer(), d),
            )
        }
        return out
    }

    internal fun canProjectV1(modules: Map<String, ModuleEnvelopeDto>): Boolean {
        val subs = modules[SyncModuleIds.SUBSCRIPTIONS] ?: return false
        val routing = modules[SyncModuleIds.ROUTING] ?: return false
        if (subs.version != 1 || routing.version != 1) return false
        for (id in SyncModuleIds.ALL) {
            val env = modules[id] ?: continue
            if (env.version == 1 && validateModuleStructure(id, env) != null) {
                return false
            }
        }
        return true
    }

    internal fun validateModuleStructure(
        id: String,
        env: ModuleEnvelopeDto,
        targetPlatform: String? = null,
    ): String? {
        val obj = env.data as? JsonObject ?: return "Module $id payload is not a JSON object"
        return when (id) {
            SyncModuleIds.SUBSCRIPTIONS -> {
                val groupsEl = obj["groups"]
                val profilesEl = obj["profiles"]
                if (groupsEl == null || profilesEl == null) {
                    "Subscriptions module missing required groups/profiles fields"
                } else if (groupsEl !is JsonArray && groupsEl !is JsonNull) {
                    "Subscriptions module has invalid groups field"
                } else if (profilesEl !is JsonArray && profilesEl !is JsonNull) {
                    "Subscriptions module has invalid profiles field"
                } else {
                    val pCount = (profilesEl as? JsonArray)?.size ?: 0
                    // P1-05 & P1-08 (T11): Reject negative itemCount and ANY non-zero itemCount
                    // mismatch (both empty-array truncation and non-empty truncation like 100 -> 1).
                    if (env.itemCount < 0) {
                        "Subscriptions module has negative itemCount ${env.itemCount}"
                    } else if (env.itemCount > 0 && pCount != env.itemCount) {
                        "Subscriptions module declares ${env.itemCount} nodes but contains $pCount profiles"
                    } else {
                        val decoded = runCatching {
                            CloudSyncCompactJson.decodeFromJsonElement(SubscriptionsModuleData.serializer(), env.data)
                        }.getOrNull() ?: return "Subscriptions module failed to decode"
                        val groupIds = HashSet<Long>(decoded.groups.size)
                        for (g in decoded.groups) {
                            if (g.id <= 0L || g.id == Long.MAX_VALUE || !groupIds.add(g.id)) {
                                return "Subscriptions module contains duplicate group id ${g.id}"
                            }
                        }
                        val profileIds = HashSet<Long>(decoded.profiles.size)
                        for (p in decoded.profiles) {
                            if (p.id <= 0L || p.id == Long.MAX_VALUE || !profileIds.add(p.id)) {
                                return "Subscriptions module contains duplicate profile id ${p.id}"
                            }
                            // P1-08 (T12): Any positive groupId reference MUST resolve to a declared
                            // group even when `groups` is empty.
                            if (p.groupId > 0L && p.groupId !in groupIds) {
                                return "Subscriptions module profile ${p.id} references unknown groupId ${p.groupId}"
                            }
                        }
                        null
                    }
                }
            }
            SyncModuleIds.ROUTING -> {
                val rulesEl = obj["rules"]
                if (rulesEl == null) {
                    "Routing module missing required rules field"
                } else if (rulesEl !is JsonArray && rulesEl !is JsonNull) {
                    "Routing module has invalid rules field"
                } else {
                    val rCount = (rulesEl as? JsonArray)?.size ?: 0
                    if (env.itemCount < 0) {
                        "Routing module has negative itemCount ${env.itemCount}"
                    } else if (env.itemCount > 0 && rCount != env.itemCount) {
                        "Routing module declares ${env.itemCount} items but contains $rCount rules"
                    } else {
                        val decoded = runCatching {
                            CloudSyncCompactJson.decodeFromJsonElement(RoutingModuleData.serializer(), env.data)
                        }.getOrNull() ?: return "Routing module failed to decode"
                        // P1-10A (T27): Reject duplicate positive rule IDs and duplicate routing profile IDs
                        // BEFORE Room OnConflictStrategy.REPLACE can silently overwrite rules.
                        val seenRuleIds = HashSet<Long>(decoded.rules.size)
                        for ((index, r) in decoded.rules.withIndex()) {
                            val target = ((rulesEl as? JsonArray)?.getOrNull(index) as? JsonObject)?.get("outbound") as? JsonPrimitive
                            if (target == null || !target.isString || target.content.isBlank()) {
                                return "Routing rule $index missing outbound"
                            }
                            if (r.id > 0L && (r.id == Long.MAX_VALUE || !seenRuleIds.add(r.id))) {
                                return "Routing module contains invalid or duplicate rule id ${r.id}"
                            }
                        }
                        val seenRpIds = HashSet<String>(decoded.routingProfiles.size)
                        for (rp in decoded.routingProfiles) {
                            val rpId = rp.id.trim()
                            if (rpId.isEmpty() || !seenRpIds.add(rpId)) {
                                return "Routing module contains duplicate routing profile id $rpId"
                            }
                        }
                        null
                    }
                }
            }
            SyncModuleIds.POLICY_GROUPS -> {
                val pgsEl = obj["policyGroups"]
                if (pgsEl == null) {
                    "Policy groups module missing required policyGroups field"
                } else if (pgsEl !is JsonArray && pgsEl !is JsonNull) {
                    "Policy groups module has invalid policyGroups field"
                } else {
                    val pgCount = (pgsEl as? JsonArray)?.size ?: 0
                    if (env.itemCount < 0) {
                        "Policy groups module has negative itemCount ${env.itemCount}"
                    } else if (env.itemCount > 0 && pgCount != env.itemCount) {
                        "Policy groups module declares ${env.itemCount} items but contains $pgCount policyGroups"
                    } else {
                        val decoded = runCatching {
                            CloudSyncCompactJson.decodeFromJsonElement(PolicyGroupsModuleData.serializer(), env.data)
                        }.getOrNull() ?: return "Policy groups module failed to decode"
                        // P1-10A: Enforce Room UNIQUE(tag, originGroupId) and non-empty tags before write.
                        val seenKeys = HashSet<Pair<String, Long>>(decoded.policyGroups.size)
                        val seenIds = HashSet<Long>()
                        for (pg in decoded.policyGroups) {
                            if (pg.id > 0L && (pg.id == Long.MAX_VALUE || !seenIds.add(pg.id))) {
                                return "Policy groups module contains invalid or duplicate id ${pg.id}"
                            }
                            val cleanTag = pg.tag.trim()
                            if (cleanTag.isEmpty() || cleanTag.lowercase() in setOf("block", "direct")) {
                                return "Policy groups module contains blank group tag"
                            }
                            if (!seenKeys.add(cleanTag to pg.originGroupId.coerceAtLeast(0L))) {
                                return "Policy groups module contains duplicate group ($cleanTag, origin=${pg.originGroupId})"
                            }
                        }
                        null
                    }
                }
            }
            SyncModuleIds.CUSTOM_RULESETS -> {
                val rsEl = obj["customRuleSets"]
                if (rsEl == null) {
                    "Custom rule-sets module missing required customRuleSets field"
                } else if (rsEl !is JsonArray && rsEl !is JsonNull) {
                    "Custom rule-sets module has invalid customRuleSets field"
                } else {
                    val rsCount = (rsEl as? JsonArray)?.size ?: 0
                    if (env.itemCount < 0) {
                        "Custom rule-sets module has negative itemCount ${env.itemCount}"
                    } else if (env.itemCount > 0 && rsCount != env.itemCount) {
                        "Custom rule-sets module declares ${env.itemCount} items but contains $rsCount customRuleSets"
                    } else {
                        val decoded = runCatching {
                            CloudSyncCompactJson.decodeFromJsonElement(CustomRuleSetsModuleData.serializer(), env.data)
                        }.getOrNull() ?: return "Custom rule-sets module failed to decode"
                        // P1-10B (T27): Validate EVERY element & post-mapping entity parity so invalid
                        // entries are never silently dropped by mapNotNull/distinctBy into an empty wipe.
                        val seenTags = HashSet<String>(decoded.customRuleSets.size)
                        var mappedCount = 0
                        for (rs in decoded.customRuleSets) {
                            val mapped = CloudSyncMapper.fromSyncRuleSetEntry(rs)
                                ?: return "Custom rule-sets module contains invalid or bundled tag '${rs.tag}'"
                            if (!seenTags.add(mapped.tag.lowercase())) {
                                return "Custom rule-sets module contains duplicate tag '${mapped.tag}'"
                            }
                            if (!mapped.sourceType.equals("CATALOG", ignoreCase = true) && mapped.url.isBlank()) {
                                return "Custom rule-sets module entry '${mapped.tag}' is missing source URL"
                            }
                            mappedCount++
                        }
                        if (mappedCount != decoded.customRuleSets.size) {
                            return "Custom rule-sets module mapped count mismatch"
                        }
                        null
                    }
                }
            }
            SyncModuleIds.PROXY_NETWORK -> {
                // P1-10C (T27): Reject empty `{}` proxy_network objects that would reset valid settings.
                val modeEl = obj["outboundMode"] as? JsonPrimitive
                val modeStr = modeEl?.content?.trim().orEmpty()
                val requiredFlags = listOf("strictRoute", "allowLan", "bypassLan", "bypassLanInCore", "sniffEnabled",
                    "resolveDestination", "enableDnsRouting", "enableFakeDns")
                if (requiredFlags.any { obj[it] !in listOf(JsonPrimitive(true), JsonPrimitive(false)) }) {
                    "Proxy network module missing required boolean fields"
                } else if (modeStr !in setOf("RULE", "GLOBAL", "DIRECT")) {
                    "Proxy network module missing valid outboundMode"
                } else if (runCatching {
                        CloudSyncCompactJson.decodeFromJsonElement(ProxyNetworkModuleData.serializer(), env.data)
                    }.isFailure
                ) {
                    "Proxy network module failed to decode"
                } else {
                    null
                }
            }
            SyncModuleIds.PER_APP -> {
                val byPlatform = obj["byPlatform"] as? JsonObject
                val known = setOf(ANDROID_PLATFORM, "windows", "linux", "darwin")
                if (byPlatform?.any { (platform, snapshot) ->
                        if (platform !in known) return@any false
                        if (targetPlatform != null && !platform.equals(targetPlatform, ignoreCase = true)) {
                            snapshot !is JsonObject
                        } else {
                            snapshot !is JsonObject || listOf("perAppEnabled", "perAppBypassMode").any {
                                snapshot[it] !in listOf(JsonPrimitive(true), JsonPrimitive(false))
                            }
                        }
                    } == true
                ) {
                    "Invalid per-app snapshot"
                } else if (byPlatform == null) {
                    "Per-app module missing required byPlatform object"
                } else if (runCatching {
                        CloudSyncCompactJson.decodeFromJsonElement(PerAppModuleData.serializer(), env.data)
                    }.isFailure
                ) {
                    "Per-app module failed to decode"
                } else {
                    null
                }
            }
            SyncModuleIds.APPEARANCE -> {
                val hasTheme = (obj["themeMode"] as? JsonPrimitive)?.content?.isNotBlank() == true
                val hasLang = (obj["language"] as? JsonPrimitive)?.content?.isNotBlank() == true
                if (obj.isEmpty() || (!hasTheme && !hasLang)) {
                    "Appearance module missing required themeMode/language fields"
                } else if (runCatching {
                        CloudSyncCompactJson.decodeFromJsonElement(AppearanceModuleData.serializer(), env.data)
                    }.isFailure
                ) {
                    "Appearance module failed to decode"
                } else {
                    null
                }
            }
            else -> null
        }
    }

    private fun fullConfigFinals(groups: List<ProxyGroupEntity>) = groups
        .filter { it.id > 0 && it.importMode.equals("FULL_CONFIG", true) }
        .associate { it.id to it.finalOutbound }

    private fun bindRouting(
        groups: List<ProxyGroupEntity>,
        routing: RoutingModuleData,
    ): List<ProxyGroupEntity> {
        val owned = routing.rules.filter { CloudSyncMapper.fromSyncRuleOrNull(it) != null }.mapTo(hashSetOf()) { it.originGroupId }
        // A desktop-only ruleset does not express an intentional MATCH-only route.
        val declared = routing.rules.mapTo(hashSetOf()) { it.originGroupId }
        return groups.map { g ->
            when {
                !g.importMode.equals("FULL_CONFIG", true) -> g
                g.id in routing.fullConfigFinals && (g.id in owned || g.id !in declared) -> g.copy(finalOutbound = routing.fullConfigFinals.getValue(g.id))
                g.id in owned -> g
                else -> g.copy(importMode = "NODES_ONLY", finalOutbound = "", pendingSyncRouting = true)
            }
        }
    }
    private fun decodeSubsEntitiesOrNull(env: ModuleEnvelopeDto?): Pair<List<ProxyGroupEntity>, List<ProxyProfileEntity>>? {
        if (env == null || env.version != 1) return null
        if (validateModuleStructure(SyncModuleIds.SUBSCRIPTIONS, env) != null) return null
        val d = runCatching {
            CloudSyncCompactJson.decodeFromJsonElement(SubscriptionsModuleData.serializer(), env.data)
        }.getOrNull() ?: return null
        return d.groups.map(CloudSyncMapper::fromSyncGroup) to d.profiles.map(CloudSyncMapper::fromSyncProfile)
    }

    private fun reconcileModuleEnvelope(
        id: String,
        env: ModuleEnvelopeDto,
        nodeRec: PreservedNodeReconciliation,
        groupRec: PreservedGroupReconciliation,
    ): ModuleEnvelopeDto {
        if (env.version != 1) return env
        // P1-07 (T10): Validate structural integrity BEFORE decoding or re-serializing any
        // preserved remote module so a corrupted module can never be laundered into a valid empty one.
        validateModuleStructure(id, env)?.let { err ->
            throw CloudSyncException(
                CloudSyncErrorCode.INVALID_DATA,
                "Cannot reconcile corrupted remote module $id: $err",
            )
        }
        return when (id) {
            SyncModuleIds.ROUTING -> {
                val d = runCatching {
                    CloudSyncCompactJson.decodeFromJsonElement(RoutingModuleData.serializer(), env.data)
                }.getOrElse { e ->
                    throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Failed to decode routing module: ${e.message}")
                }
                val nextRules = d.rules.mapNotNull { r ->
                    val mappedOrigin = groupRec.remapOriginGroupId(r.originGroupId) ?: return@mapNotNull null
                    r.copy(
                        originGroupId = mappedOrigin,
                        outbound = nodeRec.reconcileRuleOutbound(r.outbound),
                    )
                }
                val next = d.copy(
                    rules = nextRules,
                    fullConfigFinals = d.fullConfigFinals.mapNotNull { (gid, ref) ->
                        groupRec.confirmed[gid]?.let { it to nodeRec.reconcileFinal(ref) }
                    }.toMap(),
                )
                env.copy(
                    hash = hashForModule(id, next),
                    itemCount = next.rules.size,
                    data = CloudSyncCompactJson.encodeToJsonElement(RoutingModuleData.serializer(), next),
                )
            }
            SyncModuleIds.POLICY_GROUPS -> {
                val d = runCatching {
                    CloudSyncCompactJson.decodeFromJsonElement(PolicyGroupsModuleData.serializer(), env.data)
                }.getOrElse { e ->
                    throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Failed to decode policy_groups module: ${e.message}")
                }
                val nextGroups = d.policyGroups.mapNotNull { pg ->
                    val mappedOrigin = groupRec.remapOriginGroupId(pg.originGroupId) ?: return@mapNotNull null
                    nodeRec.reconcilePolicyGroup(pg.copy(originGroupId = mappedOrigin), groupRec)
                }
                val next = d.copy(policyGroups = nextGroups)
                env.copy(
                    hash = hashForModule(id, next),
                    itemCount = next.policyGroups.size,
                    data = CloudSyncCompactJson.encodeToJsonElement(PolicyGroupsModuleData.serializer(), next),
                )
            }
            SyncModuleIds.PROXY_NETWORK -> {
                val d = runCatching {
                    CloudSyncCompactJson.decodeFromJsonElement(ProxyNetworkModuleData.serializer(), env.data)
                }.getOrElse { e ->
                    throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Failed to decode proxy_network module: ${e.message}")
                }
                val nextOverride = nodeRec.reconcileOverrideJson(d.overrideJson)
                if (nextOverride == d.overrideJson) {
                    env
                } else {
                    val next = d.copy(overrideJson = nextOverride)
                    env.copy(
                        hash = hashForModule(id, next),
                        data = CloudSyncCompactJson.encodeToJsonElement(ProxyNetworkModuleData.serializer(), next),
                    )
                }
            }
            else -> env
        }
    }

    /**
     * Composes a v2 modular + v1 backward-compatible SyncPayload by updating ONLY `selectedModules`
     * from `local` while keeping unselected modules, unknown v3+ modules, other OS slices, and
     * desktop-only process routing rules intact.
     */
    fun composePushPayload(
        local: AndroidSyncState,
        prevRemote: SyncPayloadDto?,
        selectedModules: Collection<String>?,
        deviceName: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<SyncPayloadDto, List<String>> {
        val selected = SyncModuleIds.normalize(selectedModules)
        if (selected.isEmpty()) throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Unknown sync module selection")
        val modules = normalizePayload(prevRemote)
        val prevSubsEnv = modules[SyncModuleIds.SUBSCRIPTIONS]
        val prevSubsCorrupted = prevSubsEnv != null && prevSubsEnv.version == 1 &&
            validateModuleStructure(SyncModuleIds.SUBSCRIPTIONS, prevSubsEnv) != null
        val dependentModules = listOf(SyncModuleIds.ROUTING, SyncModuleIds.POLICY_GROUPS, SyncModuleIds.PROXY_NETWORK)
        if (prevSubsCorrupted) {
            val pushingSubs = SyncModuleIds.SUBSCRIPTIONS in selected
            if (!pushingSubs && dependentModules.any { it in selected }) {
                throw CloudSyncException(
                    CloudSyncErrorCode.INVALID_DATA,
                    "Remote subscriptions module is corrupted; cannot push dependent modules without replacing subscriptions",
                )
            }
            if (pushingSubs && dependentModules.any { it !in selected && modules[it]?.version == 1 }) {
                throw CloudSyncException(
                    CloudSyncErrorCode.INVALID_DATA,
                    "Remote subscriptions module is corrupted; include dependent modules when replacing subscriptions",
                )
            }
        }
        val prevRemoteSubs = decodeSubsEntitiesOrNull(prevSubsEnv)
        val pushed = mutableListOf<String>()

        for (id in selected) {
            val existing = modules[id]
            if (existing != null && existing.version > 1) {
                // Preserve unsupported future module versions untouched instead of downgrading to v1.
                continue
            }
            when (id) {
                SyncModuleIds.SUBSCRIPTIONS -> {
                    val d = subscriptionData(local)
                    modules[id] = ModuleEnvelopeDto(
                        version = 1,
                        scope = SyncModuleIds.SCOPE_SHARED,
                        updatedAtMs = nowMs,
                        deviceName = deviceName,
                        platform = ANDROID_PLATFORM,
                        hash = hashForModule(id, d),
                        itemCount = d.profiles.size,
                        data = CloudSyncCompactJson.encodeToJsonElement(SubscriptionsModuleData.serializer(), d),
                    )
                }
                SyncModuleIds.POLICY_GROUPS -> {
                    val d = PolicyGroupsModuleData(
                        policyGroups = local.policyGroups,
                        policyGroupsEnabled = local.settings.policyGroupsEnabled,
                        stripGroupEmojis = local.settings.stripGroupEmojis,
                    )
                    modules[id] = ModuleEnvelopeDto(
                        version = 1,
                        scope = SyncModuleIds.SCOPE_SHARED,
                        updatedAtMs = nowMs,
                        deviceName = deviceName,
                        platform = ANDROID_PLATFORM,
                        hash = hashForModule(id, d),
                        itemCount = d.policyGroups.size,
                        data = CloudSyncCompactJson.encodeToJsonElement(PolicyGroupsModuleData.serializer(), d),
                    )
                }
                SyncModuleIds.ROUTING -> {
                    // P1-01: Reconcile Android local rules and preserved Desktop-only process rules
                    // SEPARATELY according to each side's true subscription provenance BEFORE merging!
                    val existingDesktopRules = extractRemoteDesktopOnlyRules(modules[id], prevRemote)
                    val pushingSubs = SyncModuleIds.SUBSCRIPTIONS in selected &&
                        (modules[SyncModuleIds.SUBSCRIPTIONS]?.version ?: 1) <= 1
                    val localRuleDtos = local.rules.map(CloudSyncMapper::toSyncRule)
                    val (reconciledLocalDtos, reconciledDesktopDtos) = if (pushingSubs) {
                        // Cloud subscriptions will become `local`: local rules are already anchored to
                        // `local`, while preserved Desktop rules must be reconciled from prevRemoteSubs -> local.
                        val (gRec, nRec) = if (prevRemoteSubs != null) {
                            val gr = reconcilePreservedGroupRefs(prevRemoteSubs.first, local.groups)
                            val nr = reconcilePreservedNodeRefs(
                                previousProfiles = prevRemoteSubs.second,
                                newProfiles = local.profiles,
                                groupRec = gr,
                                previousGroups = prevRemoteSubs.first,
                                newGroups = local.groups,
                            )
                            gr to nr
                        } else {
                            emptyGroupReconciliation() to emptyNodeReconciliation()
                        }
                        val mappedDesktop = existingDesktopRules.mapNotNull { r ->
                            val mappedOrigin = gRec.remapOriginGroupId(r.originGroupId) ?: return@mapNotNull null
                            r.copy(
                                originGroupId = mappedOrigin,
                                outbound = nRec.reconcileRuleOutbound(r.outbound),
                            )
                        }
                        localRuleDtos to mappedDesktop
                    } else if (prevRemoteSubs != null) {
                        // Cloud subscriptions stay `prevRemoteSubs`: preserved Desktop rules are already
                        // anchored to `prevRemoteSubs`, while Android local rules map from local -> prevRemoteSubs.
                        val gr = reconcilePreservedGroupRefs(local.groups, prevRemoteSubs.first)
                        val nr = reconcilePreservedNodeRefs(
                            previousProfiles = local.profiles,
                            newProfiles = prevRemoteSubs.second,
                            groupRec = gr,
                            previousGroups = local.groups,
                            newGroups = prevRemoteSubs.first,
                        )
                        val mappedLocal = localRuleDtos.mapNotNull { r ->
                            val mappedOrigin = gr.remapOriginGroupId(r.originGroupId) ?: return@mapNotNull null
                            r.copy(
                                originGroupId = mappedOrigin,
                                outbound = nr.reconcileRuleOutbound(r.outbound),
                            )
                        }
                        mappedLocal to existingDesktopRules
                    } else {
                        localRuleDtos to existingDesktopRules
                    }
                    val mergedRules = mergeAndroidAndDesktopRules(reconciledLocalDtos, reconciledDesktopDtos)
                    val finals = fullConfigFinals(local.groups)
                    val mappedFinals = if (pushingSubs || prevRemoteSubs == null || finals.isEmpty()) {
                        finals
                    } else {
                        val gr = reconcilePreservedGroupRefs(local.groups, prevRemoteSubs.first)
                        val nr = reconcilePreservedNodeRefs(local.profiles, prevRemoteSubs.second, gr, local.groups, prevRemoteSubs.first)
                        finals.mapNotNull { (gid, ref) -> gr.confirmed[gid]?.let { it to nr.reconcileFinal(ref) } }.toMap()
                    }
                    val d = RoutingModuleData(
                        fullConfigFinals = mappedFinals,
                        routingProfiles = local.routingProfiles.map(CloudSyncMapper::toSyncRoutingProfile),
                        rules = mergedRules,
                        activeRoutingProfileId = local.settings.activeRoutingProfileId.ifBlank { "default" },
                        ruleSetSource = local.settings.ruleSetSource.name,
                    )
                    modules[id] = ModuleEnvelopeDto(
                        version = 1,
                        scope = SyncModuleIds.SCOPE_SHARED,
                        updatedAtMs = nowMs,
                        deviceName = deviceName,
                        platform = ANDROID_PLATFORM,
                        hash = hashForModule(id, d),
                        itemCount = d.rules.size,
                        data = CloudSyncCompactJson.encodeToJsonElement(RoutingModuleData.serializer(), d),
                    )
                }
                SyncModuleIds.CUSTOM_RULESETS -> {
                    val d = CustomRuleSetsModuleData(
                        customRuleSets = local.customRuleSets.map(CloudSyncMapper::toSyncRuleSetEntry),
                    )
                    modules[id] = ModuleEnvelopeDto(
                        version = 1,
                        scope = SyncModuleIds.SCOPE_SHARED,
                        updatedAtMs = nowMs,
                        deviceName = deviceName,
                        platform = ANDROID_PLATFORM,
                        hash = hashForModule(id, d),
                        itemCount = d.customRuleSets.size,
                        data = CloudSyncCompactJson.encodeToJsonElement(CustomRuleSetsModuleData.serializer(), d),
                    )
                }
                SyncModuleIds.PROXY_NETWORK -> {
                    val (data, _) = buildLocalModuleData(id, local)
                    val d = data as ProxyNetworkModuleData
                    modules[id] = ModuleEnvelopeDto(
                        version = 1,
                        scope = SyncModuleIds.SCOPE_SHARED,
                        updatedAtMs = nowMs,
                        deviceName = deviceName,
                        platform = ANDROID_PLATFORM,
                        hash = hashForModule(id, d),
                        itemCount = 1,
                        data = CloudSyncCompactJson.encodeToJsonElement(ProxyNetworkModuleData.serializer(), d),
                    )
                }
                SyncModuleIds.PER_APP -> {
                    val byPlat = LinkedHashMap<String, JsonElement>()
                    prevRemote?.platformSnapshots?.let { byPlat.putAll(it) }
                    modules[id]?.let { prevMod ->
                        runCatching {
                            CloudSyncCompactJson.decodeFromJsonElement(PerAppModuleData.serializer(), prevMod.data)
                        }.getOrNull()?.byPlatform?.let { byPlat.putAll(it) }
                    }
                    val androidSnap = buildLocalAndroidPerApp(local.settings)
                    byPlat[ANDROID_PLATFORM] = CloudSyncCompactJson.encodeToJsonElement(
                        AndroidPlatformSnapshotDto.serializer(),
                        androidSnap,
                    )
                    val d = PerAppModuleData(byPlatform = byPlat)
                    modules[id] = ModuleEnvelopeDto(
                        version = 1,
                        scope = SyncModuleIds.SCOPE_PLATFORM,
                        updatedAtMs = nowMs,
                        deviceName = deviceName,
                        platform = ANDROID_PLATFORM,
                        hash = hashForModule(id, androidSnap),
                        itemCount = countAndroidPerApp(androidSnap),
                        data = CloudSyncCompactJson.encodeToJsonElement(PerAppModuleData.serializer(), d),
                    )
                }
                SyncModuleIds.APPEARANCE -> {
                    val (data, _) = buildLocalModuleData(id, local)
                    val d = data as AppearanceModuleData
                    modules[id] = ModuleEnvelopeDto(
                        version = 1,
                        scope = SyncModuleIds.SCOPE_SHARED,
                        updatedAtMs = nowMs,
                        deviceName = deviceName,
                        platform = ANDROID_PLATFORM,
                        hash = hashForModule(id, d),
                        itemCount = 1,
                        data = CloudSyncCompactJson.encodeToJsonElement(AppearanceModuleData.serializer(), d),
                    )
                }
            }
            pushed += id
        }

        // P1-01: Keep node/group references across cloud modules internally consistent across
        // split pushes so a subsequent full pull on another device never resolves stale node IDs.
        if (SyncModuleIds.SUBSCRIPTIONS in pushed) {
            val (groupRec, nodeRec) = if (prevRemoteSubs != null) {
                val gr = reconcilePreservedGroupRefs(prevRemoteSubs.first, local.groups)
                val nr = reconcilePreservedNodeRefs(
                    previousProfiles = prevRemoteSubs.second,
                    newProfiles = local.profiles,
                    groupRec = gr,
                    previousGroups = prevRemoteSubs.first,
                    newGroups = local.groups,
                )
                gr to nr
            } else {
                emptyGroupReconciliation() to emptyNodeReconciliation()
            }
            for (depId in dependentModules) {
                if (depId in pushed) continue
                val preserved = modules[depId] ?: continue
                modules[depId] = reconcileModuleEnvelope(depId, preserved, nodeRec, groupRec)
            }
        } else if (prevRemoteSubs != null) {
            val gr = reconcilePreservedGroupRefs(local.groups, prevRemoteSubs.first)
            val nr = reconcilePreservedNodeRefs(
                previousProfiles = local.profiles,
                newProfiles = prevRemoteSubs.second,
                groupRec = gr,
                previousGroups = local.groups,
                newGroups = prevRemoteSubs.first,
            )
            for (depId in dependentModules) {
                // ROUTING already reconciled local Android vs preserved Desktop rules separately above.
                if (depId !in pushed || depId == SyncModuleIds.ROUTING) continue
                val newlyPushed = modules[depId] ?: continue
                modules[depId] = reconcileModuleEnvelope(depId, newlyPushed, nr, gr)
            }
        }

        // Project merged modular state back into canonical top-level v1 fields for full backward compatibility.
        // P1-07: Only project modules that pass structural validation, and surface decode errors explicitly.
        var projGroups = prevRemote?.groups ?: emptyList()
        var projProfiles = prevRemote?.profiles ?: emptyList()
        var projRules = prevRemote?.rules ?: emptyList()
        var projRoutingProfiles = prevRemote?.routingProfiles ?: emptyList()
        var projPolicyGroups = prevRemote?.policyGroups ?: emptyList()
        var projCustomRuleSets = prevRemote?.customRuleSets ?: emptyList()
        var projSettings = prevRemote?.sharedSettings ?: SharedSettingsDto()
        val projPlatformSnaps = LinkedHashMap<String, JsonElement>(prevRemote?.platformSnapshots.orEmpty())

        modules[SyncModuleIds.SUBSCRIPTIONS]
            ?.takeIf { it.version == 1 && validateModuleStructure(SyncModuleIds.SUBSCRIPTIONS, it) == null }
            ?.let { env ->
                val d = runCatching {
                    CloudSyncCompactJson.decodeFromJsonElement(SubscriptionsModuleData.serializer(), env.data)
                }.getOrElse { e ->
                    throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Failed to project subscriptions: ${e.message}")
                }
                projGroups = d.groups
                projProfiles = d.profiles
            }
        modules[SyncModuleIds.POLICY_GROUPS]
            ?.takeIf { it.version == 1 && validateModuleStructure(SyncModuleIds.POLICY_GROUPS, it) == null }
            ?.let { env ->
                val d = runCatching {
                    CloudSyncCompactJson.decodeFromJsonElement(PolicyGroupsModuleData.serializer(), env.data)
                }.getOrElse { e ->
                    throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Failed to project policy_groups: ${e.message}")
                }
                projPolicyGroups = d.policyGroups
                projSettings = projSettings.copy(
                    policyGroupsEnabled = d.policyGroupsEnabled,
                    stripGroupEmojis = d.stripGroupEmojis ?: projSettings.stripGroupEmojis,
                )
            }
        modules[SyncModuleIds.ROUTING]
            ?.takeIf { it.version == 1 && validateModuleStructure(SyncModuleIds.ROUTING, it) == null }
            ?.let { env ->
                val d = runCatching {
                    CloudSyncCompactJson.decodeFromJsonElement(RoutingModuleData.serializer(), env.data)
                }.getOrElse { e ->
                    throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Failed to project routing: ${e.message}")
                }
                projGroups = bindRouting(projGroups.map(CloudSyncMapper::fromSyncGroup), d).map(CloudSyncMapper::toSyncGroup)
                projRules = d.rules
                if (d.routingProfiles.isNotEmpty()) projRoutingProfiles = d.routingProfiles
                projSettings = projSettings.copy(
                    activeRoutingProfileId = d.activeRoutingProfileId.ifBlank { projSettings.activeRoutingProfileId },
                    ruleSetSource = d.ruleSetSource.ifBlank { projSettings.ruleSetSource },
                )
            } ?: run {
                // A legacy reader only sees the projection, not the module selection.
                // Do not expose a FULL_CONFIG final without its corresponding route.
                if (SyncModuleIds.SUBSCRIPTIONS in pushed) {
                    projGroups = projGroups.map { it.copy(importMode = "NODES_ONLY", finalOutbound = "") }
                }
            }
        modules[SyncModuleIds.CUSTOM_RULESETS]
            ?.takeIf { it.version == 1 && validateModuleStructure(SyncModuleIds.CUSTOM_RULESETS, it) == null }
            ?.let { env ->
                val d = runCatching {
                    CloudSyncCompactJson.decodeFromJsonElement(CustomRuleSetsModuleData.serializer(), env.data)
                }.getOrElse { e ->
                    throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Failed to project custom_rulesets: ${e.message}")
                }
                projCustomRuleSets = d.customRuleSets
            }
        modules[SyncModuleIds.PROXY_NETWORK]
            ?.takeIf { it.version == 1 && validateModuleStructure(SyncModuleIds.PROXY_NETWORK, it) == null }
            ?.let { env ->
                val d = runCatching {
                    CloudSyncCompactJson.decodeFromJsonElement(ProxyNetworkModuleData.serializer(), env.data)
                }.getOrElse { e ->
                    throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Failed to project proxy_network: ${e.message}")
                }
                projSettings = projSettings.copy(
                    outboundMode = d.outboundMode.ifBlank { projSettings.outboundMode },
                    allowLan = d.allowLan,
                    strictRoute = d.strictRoute,
                    ipv6Mode = d.ipv6Mode.ifBlank { projSettings.ipv6Mode },
                    tunMtu = if (d.tunMtu in 1280..9000) d.tunMtu else projSettings.tunMtu,
                    tunStack = d.tunStack.ifBlank { projSettings.tunStack },
                    sniffEnabled = d.sniffEnabled,
                    resolveDestination = d.resolveDestination,
                    bypassLan = d.bypassLan,
                    bypassLanInCore = d.bypassLanInCore,
                    remoteDns = d.remoteDns.ifBlank { projSettings.remoteDns },
                    remoteDnsStrategy = d.remoteDnsStrategy.ifBlank { projSettings.remoteDnsStrategy },
                    directDns = d.directDns.ifBlank { projSettings.directDns },
                    directDnsStrategy = d.directDnsStrategy.ifBlank { projSettings.directDnsStrategy },
                    localDnsDomainSuffixes = d.localDnsDomainSuffixes ?: projSettings.localDnsDomainSuffixes,
                    serverDomainStrategy = d.serverDomainStrategy.ifBlank { projSettings.serverDomainStrategy },
                    enableDnsRouting = d.enableDnsRouting,
                    enableFakeDns = d.enableFakeDns,
                    urlTestUrl = d.urlTestUrl.ifBlank { projSettings.urlTestUrl },
                    urlTestConcurrency = if (d.urlTestConcurrency > 0) d.urlTestConcurrency else projSettings.urlTestConcurrency,
                    overrideJson = if (!d.legacyV1 || d.overrideJson.isNotEmpty()) d.overrideJson else projSettings.overrideJson,
                )
            }
        modules[SyncModuleIds.PER_APP]
            ?.takeIf { it.version == 1 && validateModuleStructure(SyncModuleIds.PER_APP, it) == null }
            ?.let { env ->
                val d = runCatching {
                    CloudSyncCompactJson.decodeFromJsonElement(PerAppModuleData.serializer(), env.data)
                }.getOrElse { e ->
                    throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Failed to project per_app: ${e.message}")
                }
                projPlatformSnaps.putAll(d.byPlatform)
            }
        modules[SyncModuleIds.APPEARANCE]
            ?.takeIf { it.version == 1 && validateModuleStructure(SyncModuleIds.APPEARANCE, it) == null }
            ?.let { env ->
                val d = runCatching {
                    CloudSyncCompactJson.decodeFromJsonElement(AppearanceModuleData.serializer(), env.data)
                }.getOrElse { e ->
                    throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Failed to project appearance: ${e.message}")
                }
                projSettings = projSettings.copy(
                    themeMode = d.themeMode.ifBlank { projSettings.themeMode },
                    pureBlackDark = d.pureBlackDark,
                    seedColorIndex = d.seedColorIndex,
                    language = d.language.ifBlank { projSettings.language },
                    proxySortMode = d.proxySortMode.ifBlank { projSettings.proxySortMode },
                    dashboardStyle = d.dashboardStyle.ifBlank { projSettings.dashboardStyle },
                    proxyGridColumns = if (d.proxyGridColumns in 1..4) d.proxyGridColumns else projSettings.proxyGridColumns,
                )
            }

        val hasV1Core = canProjectV1(modules)
        val payload = SyncPayloadDto(
            schemaVersion = if (hasV1Core) SYNC_SCHEMA_VERSION else 0,
            engineVersion = SYNC_ENGINE_VERSION,
            updatedAtMs = nowMs,
            deviceName = deviceName,
            platform = ANDROID_PLATFORM,
            groups = projGroups,
            profiles = projProfiles,
            rules = projRules,
            routingProfiles = projRoutingProfiles,
            policyGroups = projPolicyGroups,
            customRuleSets = projCustomRuleSets,
            sharedSettings = projSettings,
            platformSnapshots = projPlatformSnaps,
            modules = modules,
        )
        return payload to pushed
    }

    /**
     * Selectively restores ONLY `selectedModules` from `remote` onto `local`,
     * leaving unselected local domains untouched and safely skipping non-Android per-app slices.
     */
    fun applyPullPayload(
        localSettings: AppSettings,
        remote: SyncPayloadDto,
        selectedModules: Collection<String>?,
        nowMs: Long = System.currentTimeMillis(),
        localProfiles: List<ProxyProfileEntity>? = null,
        localGroups: List<ProxyGroupEntity>? = null,
        localRules: List<RoutingRuleEntity>? = null,
    ): SelectivePullOutcome {
        val selected = SyncModuleIds.normalize(selectedModules)
        if (selected.isEmpty()) throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Unknown sync module selection")
        val modules = normalizePayload(remote)
        val subEnv = modules[SyncModuleIds.SUBSCRIPTIONS]
        val includeSubscriptions = SyncModuleIds.SUBSCRIPTIONS in selected && subEnv?.version == 1
        val includeRouting = SyncModuleIds.ROUTING in selected && modules[SyncModuleIds.ROUTING]?.version == 1

        // P1-08: Validate structural completeness of every selected v1 module BEFORE mutating
        // any database or settings state so truncated/empty `{}` payloads never wipe local data.
        for (id in selected) {
            val env = modules[id] ?: continue
            if (env.version != 1) continue
            validateModuleStructure(id, env, ANDROID_PLATFORM)?.let { err ->
                throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, err)
            }
        }

        // When pulling routing, policy_groups, or proxy_network WITHOUT subscriptions, reconcile
        // incoming remote `node:<id>` and `sourceGroupIds` references against local groups/profiles
        // using remote's read-only subscriptions module (or failing closed if absent).
        val remoteSubs = if (!includeSubscriptions) decodeSubsEntitiesOrNull(subEnv) else null
        val incomingGroupRec: PreservedGroupReconciliation? = if (!includeSubscriptions && localGroups != null) {
            if (remoteSubs != null) {
                reconcilePreservedGroupRefs(remoteSubs.first, localGroups)
            } else {
                emptyGroupReconciliation()
            }
        } else {
            null
        }
        val incomingNodeRec: PreservedNodeReconciliation? = if (!includeSubscriptions && localProfiles != null) {
            if (remoteSubs != null) {
                reconcilePreservedNodeRefs(
                    previousProfiles = remoteSubs.second,
                    newProfiles = localProfiles,
                    groupRec = incomingGroupRec,
                    previousGroups = remoteSubs.first,
                    newGroups = localGroups.orEmpty(),
                )
            } else {
                emptyNodeReconciliation()
            }
        } else {
            null
        }

        var nextSettings = localSettings
        var nextGroupsAndProfiles: Pair<List<ProxyGroupEntity>, List<ProxyProfileEntity>>? = null
        var nextRules: List<RoutingRuleEntity>? = null
        var globalRulesOnly = false
        val restoredSubRuleGroupIds = LinkedHashSet<Long>()
        val groupMetadataUpgrades = mutableListOf<ProxyGroupEntity>()
        var nextRoutingProfiles: List<RoutingProfileEntity>? = null
        var nextPolicyGroups: List<PolicyGroupDto>? = null
        var globalPolicyGroupsOnly = false
        var nextCustomRuleSets: List<CustomRuleSetEntity>? = null
        val applied = mutableListOf<String>()

        for (id in selected) {
            val env = modules[id] ?: continue
            if (env.version != 1) continue
            when (id) {
                SyncModuleIds.SUBSCRIPTIONS -> {
                    val d = CloudSyncCompactJson.decodeFromJsonElement(SubscriptionsModuleData.serializer(), env.data)
                    val decodedGroups = d.groups.map(CloudSyncMapper::fromSyncGroup)
                    val decodedProfiles = d.profiles.map(CloudSyncMapper::fromSyncProfile)
                    // P1-06 (T23): Never activate FULL_CONFIG + finalOutbound (e.g. "direct") without
                    // its attached routing rules. Preserve local FULL_CONFIG routing when refreshing
                    // an already-matched local FULL_CONFIG subscription; demote new/unmatched ones to
                    // NODES_ONLY until the `routing` module is restored.
                    val safeGroups = if (!includeRouting) {
                        val localById = localGroups.orEmpty().associateBy { it.id }
                        val localToRemote = reconcilePreservedGroupRefs(localGroups.orEmpty(), decodedGroups)
                        val localNodes = reconcilePreservedNodeRefs(localProfiles.orEmpty(), decodedProfiles, localToRemote, localGroups.orEmpty(), decodedGroups)
                        val remoteToLocal = HashMap<Long, ProxyGroupEntity>()
                        for ((oldLocalId, newRemoteId) in localToRemote.confirmed) {
                            localById[oldLocalId]?.let { remoteToLocal[newRemoteId] = it }
                        }
                        val localRuleCounts = localRules?.groupingBy { it.originGroupId }?.eachCount()
                        decodedGroups.map { g ->
                            val hasFullRouting = g.importMode.equals("FULL_CONFIG", ignoreCase = true) || g.finalOutbound.isNotBlank()
                            if (!hasFullRouting) {
                                g
                            } else {
                                val matchedLocal = remoteToLocal[g.id]
                                val localOwnsRouting = matchedLocal != null &&
                                    matchedLocal.importMode.equals("FULL_CONFIG", ignoreCase = true) &&
                                    (localRuleCounts == null || (localRuleCounts[matchedLocal.id] ?: 0) > 0 || matchedLocal.finalOutbound.isNotBlank())
                                if (localOwnsRouting) {
                                    g.copy(importMode = matchedLocal!!.importMode, finalOutbound = localNodes.reconcileFinal(matchedLocal.finalOutbound))
                                } else {
                                    g.copy(importMode = "NODES_ONLY", finalOutbound = "", pendingSyncRouting = true)
                                }
                            }
                        }
                    } else {
                        bindRouting(decodedGroups, CloudSyncCompactJson.decodeFromJsonElement(
                            RoutingModuleData.serializer(), modules.getValue(SyncModuleIds.ROUTING).data,
                        ))
                    }
                    nextGroupsAndProfiles = safeGroups to decodedProfiles
                    applied += id
                }
                SyncModuleIds.POLICY_GROUPS -> {
                    val d = CloudSyncCompactJson.decodeFromJsonElement(PolicyGroupsModuleData.serializer(), env.data)
                    val scoped = if (includeSubscriptions) {
                        d.policyGroups
                    } else {
                        val eligible = localGroups.orEmpty().filter {
                            it.pendingSyncRouting || it.importMode.equals("FULL_CONFIG", true)
                        }.mapTo(hashSetOf()) { it.id }
                        d.policyGroups.mapNotNull { pg ->
                            if (pg.originGroupId == 0L) pg else {
                                val gid = incomingGroupRec?.confirmed?.get(pg.originGroupId) ?: return@mapNotNull null
                                if (gid in eligible) pg.copy(id = 0L, originGroupId = gid) else null
                            }
                        }
                    }
                    nextPolicyGroups = if (incomingNodeRec != null || incomingGroupRec != null) {
                        val nr = incomingNodeRec ?: emptyNodeReconciliation()
                        scoped.map { nr.reconcilePolicyGroup(it, incomingGroupRec) }
                    } else {
                        scoped
                    }
                    globalPolicyGroupsOnly = !includeSubscriptions
                    nextSettings = nextSettings.copy(
                        policyGroupsEnabled = d.policyGroupsEnabled,
                        stripGroupEmojis = d.stripGroupEmojis ?: nextSettings.stripGroupEmojis,
                    )
                    applied += id
                }
                SyncModuleIds.ROUTING -> {
                    val d = CloudSyncCompactJson.decodeFromJsonElement(RoutingModuleData.serializer(), env.data)
                    val decodedRules = d.rules.mapNotNull(CloudSyncMapper::fromSyncRuleOrNull)
                    val scoped = if (includeSubscriptions) {
                        decodedRules
                    } else {
                        val out = decodedRules.filter { it.originGroupId == 0L }.toMutableList()
                        // P1-06 (T23): If a previously demoted local subscription matches a remote
                        // FULL_CONFIG subscription, restore its exclusive rules and activate
                        // FULL_CONFIG + finalOutbound together now that `routing` is being pulled!
                        if (remoteSubs != null && localGroups != null && incomingGroupRec != null) {
                            val localById = localGroups.associateBy { it.id }
                            val declared = d.rules.mapTo(hashSetOf()) { it.originGroupId }
                            for (remoteG in remoteSubs.first) {
                                val remoteIsFull = remoteG.importMode.equals("FULL_CONFIG", ignoreCase = true) || remoteG.finalOutbound.isNotBlank()
                                if (!remoteIsFull) continue
                                val localGId = incomingGroupRec.confirmed[remoteG.id] ?: continue
                                val localG = localById[localGId] ?: continue
                                if (!localG.pendingSyncRouting || localG.importMode.equals("FULL_CONFIG", ignoreCase = true)) continue
                                val subRules = decodedRules
                                    .filter { it.originGroupId == remoteG.id }
                                    .map { it.copy(id = 0L, originGroupId = localGId) }
                                if (subRules.isEmpty() && (remoteG.id !in d.fullConfigFinals || remoteG.id in declared)) continue
                                val finalRef = d.fullConfigFinals[remoteG.id] ?: remoteG.finalOutbound
                                out += subRules
                                restoredSubRuleGroupIds += localGId
                                groupMetadataUpgrades += localG.copy(
                                    importMode = "FULL_CONFIG",
                                    pendingSyncRouting = false,
                                    finalOutbound = (incomingNodeRec ?: emptyNodeReconciliation()).reconcileFinal(finalRef),
                                )
                            }
                        }
                        out
                    }
                    nextRules = if (incomingNodeRec != null) {
                        scoped.map { r -> r.copy(outbound = incomingNodeRec.reconcileRuleOutbound(r.outbound)) }
                    } else {
                        scoped
                    }
                    globalRulesOnly = !includeSubscriptions
                    if (d.routingProfiles.isNotEmpty()) {
                        nextRoutingProfiles = d.routingProfiles.map(CloudSyncMapper::fromSyncRoutingProfile)
                    }
                    nextSettings = nextSettings.copy(
                        activeRoutingProfileId = d.activeRoutingProfileId.trim().ifBlank { nextSettings.activeRoutingProfileId },
                        ruleSetSource = runCatching { RuleSetSource.valueOf(d.ruleSetSource) }
                            .getOrDefault(nextSettings.ruleSetSource),
                    )
                    applied += id
                }
                SyncModuleIds.CUSTOM_RULESETS -> {
                    val d = CloudSyncCompactJson.decodeFromJsonElement(CustomRuleSetsModuleData.serializer(), env.data)
                    nextCustomRuleSets = d.customRuleSets
                        .mapNotNull(CloudSyncMapper::fromSyncRuleSetEntry)
                        .distinctBy { it.tag.lowercase() }
                    applied += id
                }
                SyncModuleIds.PROXY_NETWORK -> {
                    val d = CloudSyncCompactJson.decodeFromJsonElement(ProxyNetworkModuleData.serializer(), env.data)
                    val nextIpv6Mode = runCatching { Ipv6Mode.valueOf(d.ipv6Mode) }.getOrDefault(nextSettings.ipv6Mode)
                    val rawOverride = if (!d.legacyV1 || d.overrideJson.isNotEmpty()) d.overrideJson else nextSettings.overrideJson
                    val nextOverride = if (!includeSubscriptions && incomingNodeRec != null && (!d.legacyV1 || d.overrideJson.isNotEmpty())) {
                        incomingNodeRec.reconcileOverrideJson(rawOverride)
                    } else {
                        rawOverride
                    }
                    nextSettings = nextSettings.copy(
                        outboundMode = runCatching { OutboundMode.valueOf(d.outboundMode) }.getOrDefault(nextSettings.outboundMode),
                        allowLan = d.allowLan,
                        strictRoute = d.strictRoute,
                        ipv6Mode = nextIpv6Mode,
                        tunIpv6Enabled = if (nextIpv6Mode == Ipv6Mode.ONLY) true else nextSettings.tunIpv6Enabled,
                        tunMtu = if (d.tunMtu in 1280..9000) d.tunMtu else nextSettings.tunMtu,
                        tunStack = d.tunStack.ifBlank { nextSettings.tunStack },
                        sniffEnabled = d.sniffEnabled,
                        resolveDestination = d.resolveDestination,
                        bypassLan = d.bypassLan,
                        bypassLanInCore = d.bypassLanInCore,
                        remoteDns = d.remoteDns.ifBlank { nextSettings.remoteDns },
                        remoteDnsStrategy = runCatching { DomainStrategyOption.valueOf(d.remoteDnsStrategy) }
                            .getOrDefault(nextSettings.remoteDnsStrategy),
                        directDns = d.directDns.ifBlank { nextSettings.directDns },
                        directDnsStrategy = runCatching { DomainStrategyOption.valueOf(d.directDnsStrategy) }
                            .getOrDefault(nextSettings.directDnsStrategy),
                        localDnsDomainSuffixes = d.localDnsDomainSuffixes?.trim() ?: nextSettings.localDnsDomainSuffixes,
                        serverDomainStrategy = runCatching { DomainStrategyOption.valueOf(d.serverDomainStrategy) }
                            .getOrDefault(nextSettings.serverDomainStrategy),
                        enableDnsRouting = d.enableDnsRouting,
                        enableFakeDns = d.enableFakeDns,
                        urlTestUrl = d.urlTestUrl.ifBlank { nextSettings.urlTestUrl },
                        urlTestConcurrency = if (d.urlTestConcurrency > 0) d.urlTestConcurrency else nextSettings.urlTestConcurrency,
                        overrideJson = nextOverride,
                    )
                    applied += id
                }
                SyncModuleIds.PER_APP -> {
                    val d = CloudSyncCompactJson.decodeFromJsonElement(PerAppModuleData.serializer(), env.data)
                    val rawAndroid = d.byPlatform[ANDROID_PLATFORM] ?: continue
                    val snap = CloudSyncCompactJson.decodeFromJsonElement(AndroidPlatformSnapshotDto.serializer(), rawAndroid)
                    nextSettings = nextSettings.copy(
                        perAppEnabled = snap.perAppEnabled,
                        perAppBypassMode = snap.perAppBypassMode,
                        perAppPackages = snap.perAppPackages.toSet(),
                        perAppBypassPackages = when {
                            snap.perAppBypassPackages != null -> snap.perAppBypassPackages.toSet()
                            snap.perAppBypassMode -> snap.perAppPackages.toSet()
                            else -> nextSettings.perAppBypassPackages
                        },
                        perAppProxyPackages = when {
                            snap.perAppProxyPackages != null -> snap.perAppProxyPackages.toSet()
                            !snap.perAppBypassMode -> snap.perAppPackages.toSet()
                            else -> nextSettings.perAppProxyPackages
                        },
                    )
                    applied += id
                }
                SyncModuleIds.APPEARANCE -> {
                    val d = CloudSyncCompactJson.decodeFromJsonElement(AppearanceModuleData.serializer(), env.data)
                    nextSettings = nextSettings.copy(
                        themeMode = runCatching { ThemeMode.valueOf(d.themeMode) }.getOrDefault(nextSettings.themeMode),
                        pureBlackDark = d.pureBlackDark,
                        seedColorIndex = d.seedColorIndex,
                        language = runCatching { AppLanguage.valueOf(d.language) }.getOrDefault(nextSettings.language),
                        proxySortMode = runCatching { ProxySortMode.valueOf(d.proxySortMode) }.getOrDefault(nextSettings.proxySortMode),
                        dashboardStyle = d.dashboardStyle.trim().takeIf { it.isNotBlank() }?.let { rawStyle ->
                            runCatching { DashboardStyle.valueOf(rawStyle.uppercase()) }.getOrNull()
                        } ?: nextSettings.dashboardStyle,
                        proxyGridColumns = if (d.proxyGridColumns in 1..4) d.proxyGridColumns else nextSettings.proxyGridColumns,
                    )
                    applied += id
                }
            }
        }

        nextSettings = nextSettings.copy(
            syncLastAtMs = nowMs,
            syncLastDevice = remote.deviceName,
        )
        return SelectivePullOutcome(
            settings = nextSettings,
            groupsAndProfiles = nextGroupsAndProfiles,
            rules = nextRules,
            globalRulesOnly = globalRulesOnly,
            restoredSubRuleGroupIds = restoredSubRuleGroupIds,
            groupMetadataUpgrades = groupMetadataUpgrades,
            routingProfiles = nextRoutingProfiles,
            policyGroups = nextPolicyGroups,
            globalPolicyGroupsOnly = globalPolicyGroupsOnly,
            customRuleSets = nextCustomRuleSets,
            appliedModules = applied,
        )
    }

    /**
     * Parses remote metadata and enriches it with per-module presence, platform compatibility,
     * local-vs-remote counts, and drift detection.
     */
    fun inspectWithLocal(
        raw: ByteArray,
        passphrase: String,
        local: AndroidSyncState,
    ): CloudRemoteMeta {
        val baseMeta = CloudSyncCrypto.parseRemoteMeta(raw)
        val rawEnv = CloudSyncCrypto.parseRawEnvelope(raw)

        val decoded = if (!baseMeta.encrypted || passphrase.trim().isNotEmpty()) {
            runCatching { CloudSyncCrypto.decodeEnvelope(raw, passphrase) }.getOrNull()
        } else {
            null
        }
        val normMods = decoded?.let { normalizePayload(it) }

        val infos = SyncModuleIds.ALL.map { id ->
            val scope = if (id == SyncModuleIds.PER_APP) SyncModuleIds.SCOPE_PLATFORM else SyncModuleIds.SCOPE_SHARED
            val lCount = localCount(id, local)
            val lHash = localHash(id, local)

            if (normMods != null) {
                val mEnv = normMods[id]
                if (mEnv != null) {
                    val (compatible, rCount, rHash, plat) = inspectDecodedModule(id, mEnv)
                    RemoteModuleInfo(
                        id = id,
                        scope = scope,
                        version = mEnv.version,
                        present = true,
                        compatible = compatible,
                        itemCount = rCount,
                        localCount = lCount,
                        updatedAtMs = mEnv.updatedAtMs,
                        deviceName = mEnv.deviceName,
                        platform = plat,
                        changed = compatible && (rHash.isEmpty() || rHash != lHash),
                    )
                } else {
                    RemoteModuleInfo(id = id, scope = scope, localCount = lCount)
                }
            } else if (rawEnv.moduleMetas != null) {
                val mm = rawEnv.moduleMetas[id]
                if (mm != null) {
                    val platMatch = mm.platform.equals(ANDROID_PLATFORM, ignoreCase = true) ||
                        mm.platforms.orEmpty().any { it.equals(ANDROID_PLATFORM, ignoreCase = true) }
                    val compatible = mm.version == 1 && (scope == SyncModuleIds.SCOPE_SHARED || platMatch)
                    RemoteModuleInfo(
                        id = id,
                        scope = scope,
                        version = mm.version,
                        present = true,
                        compatible = compatible,
                        itemCount = mm.itemCount,
                        localCount = lCount,
                        updatedAtMs = mm.updatedAtMs,
                        deviceName = mm.deviceName,
                        platform = if (scope == SyncModuleIds.SCOPE_PLATFORM && platMatch) ANDROID_PLATFORM else mm.platform,
                        changed = compatible && (mm.hash.isEmpty() || mm.hash != lHash),
                    )
                } else {
                    RemoteModuleInfo(id = id, scope = scope, localCount = lCount)
                }
            } else if (baseMeta.exists) {
                // Encrypted v1 backup without passphrase yet: mark core v1 modules present.
                val coreV1 = id in setOf(
                    SyncModuleIds.SUBSCRIPTIONS,
                    SyncModuleIds.POLICY_GROUPS,
                    SyncModuleIds.ROUTING,
                    SyncModuleIds.PROXY_NETWORK,
                    SyncModuleIds.APPEARANCE,
                )
                val present = coreV1 || id == SyncModuleIds.PER_APP
                val compatible = coreV1 || (id == SyncModuleIds.PER_APP && baseMeta.platform.equals(ANDROID_PLATFORM, ignoreCase = true))
                RemoteModuleInfo(
                    id = id,
                    scope = scope,
                    present = present,
                    compatible = compatible,
                    localCount = lCount,
                    updatedAtMs = baseMeta.updatedAtMs,
                    deviceName = baseMeta.deviceName,
                    platform = baseMeta.platform,
                    changed = compatible,
                )
            } else {
                RemoteModuleInfo(id = id, scope = scope, localCount = lCount)
            }
        }
        return baseMeta.copy(modules = infos)
    }

    private data class DecodedModuleStats(
        val compatible: Boolean,
        val count: Int,
        val normalizedHash: String,
        val platform: String,
    )

    private fun inspectDecodedModule(id: String, env: ModuleEnvelopeDto): DecodedModuleStats {
        if (env.version != 1) return DecodedModuleStats(false, 0, "", env.platform)
        if (validateModuleStructure(id, env, ANDROID_PLATFORM) != null) return DecodedModuleStats(false, 0, "", env.platform)
        return when (id) {
            SyncModuleIds.SUBSCRIPTIONS -> runCatching {
                val d = CloudSyncCompactJson.decodeFromJsonElement(SubscriptionsModuleData.serializer(), env.data)
                DecodedModuleStats(true, d.profiles.size, hashForModule(id, d), env.platform)
            }.getOrDefault(DecodedModuleStats(false, 0, "", env.platform))
            SyncModuleIds.POLICY_GROUPS -> runCatching {
                val d = CloudSyncCompactJson.decodeFromJsonElement(PolicyGroupsModuleData.serializer(), env.data)
                DecodedModuleStats(true, d.policyGroups.size, hashForModule(id, d), env.platform)
            }.getOrDefault(DecodedModuleStats(false, 0, "", env.platform))
            SyncModuleIds.ROUTING -> runCatching {
                val d = CloudSyncCompactJson.decodeFromJsonElement(RoutingModuleData.serializer(), env.data)
                val portableCount = d.rules.count { CloudSyncMapper.fromSyncRuleOrNull(it) != null }
                DecodedModuleStats(true, portableCount, hashForModule(id, d), env.platform)
            }.getOrDefault(DecodedModuleStats(false, 0, "", env.platform))
            SyncModuleIds.CUSTOM_RULESETS -> runCatching {
                val d = CloudSyncCompactJson.decodeFromJsonElement(CustomRuleSetsModuleData.serializer(), env.data)
                DecodedModuleStats(true, d.customRuleSets.size, hashForModule(id, d), env.platform)
            }.getOrDefault(DecodedModuleStats(false, 0, "", env.platform))
            SyncModuleIds.PROXY_NETWORK -> runCatching {
                val d = CloudSyncCompactJson.decodeFromJsonElement(ProxyNetworkModuleData.serializer(), env.data)
                DecodedModuleStats(true, 1, hashForModule(id, d), env.platform)
            }.getOrDefault(DecodedModuleStats(false, 0, "", env.platform))
            SyncModuleIds.PER_APP -> runCatching {
                val d = CloudSyncCompactJson.decodeFromJsonElement(PerAppModuleData.serializer(), env.data)
                val rawAndroid = d.byPlatform[ANDROID_PLATFORM]
                if (rawAndroid != null) {
                    val snap = CloudSyncCompactJson.decodeFromJsonElement(AndroidPlatformSnapshotDto.serializer(), rawAndroid)
                    DecodedModuleStats(true, countAndroidPerApp(snap), hashForModule(id, snap), ANDROID_PLATFORM)
                } else {
                    DecodedModuleStats(false, 0, "", env.platform)
                }
            }.getOrDefault(DecodedModuleStats(false, 0, "", env.platform))
            SyncModuleIds.APPEARANCE -> runCatching {
                val d = CloudSyncCompactJson.decodeFromJsonElement(AppearanceModuleData.serializer(), env.data)
                DecodedModuleStats(true, 1, hashForModule(id, d), env.platform)
            }.getOrDefault(DecodedModuleStats(false, 0, "", env.platform))
            else -> DecodedModuleStats(false, 0, "", env.platform)
        }
    }

    private fun extractRemoteDesktopOnlyRules(
        routingEnv: ModuleEnvelopeDto?,
        prevRemote: SyncPayloadDto?,
    ): List<SyncRoutingRuleDto> {
        val fromMod = routingEnv?.let { env ->
            runCatching {
                CloudSyncCompactJson.decodeFromJsonElement(RoutingModuleData.serializer(), env.data).rules
            }.getOrNull()
        }
        val source = fromMod ?: prevRemote?.rules.orEmpty()
        return source.filter { CloudSyncMapper.fromSyncRuleOrNull(it) == null }
    }

    private fun mergeAndroidAndDesktopRules(
        localRuleDtos: List<SyncRoutingRuleDto>,
        desktopOnlyRules: List<SyncRoutingRuleDto>,
    ): List<SyncRoutingRuleDto> {
        val usedIds = HashSet<Long>(localRuleDtos.size + desktopOnlyRules.size)
        var nextFreeId = maxOf(
            localRuleDtos.maxOfOrNull { it.id } ?: 0L,
            desktopOnlyRules.maxOfOrNull { it.id } ?: 0L,
        ) + 1L
        val preserved = desktopOnlyRules.map { dto ->
            if (dto.id > 0L && usedIds.add(dto.id)) {
                dto
            } else {
                while (nextFreeId in usedIds) nextFreeId++
                val assigned = nextFreeId++
                usedIds.add(assigned)
                dto.copy(id = assigned)
            }
        }
        val localAssigned = localRuleDtos.map { dto ->
            if (dto.id > 0L && usedIds.add(dto.id)) {
                dto
            } else {
                while (nextFreeId in usedIds) nextFreeId++
                val assigned = nextFreeId++
                usedIds.add(assigned)
                dto.copy(id = assigned)
            }
        }
        return localAssigned + preserved
    }
}
