package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.data.db.RoutingProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.libcore.Libcore
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.data.repo.belongsToPolicyScope
import com.hacrubin.hacbox.data.repo.resolveRoutingProfileId
import com.hacrubin.hacbox.data.repo.validateCandidateConfig
import kotlinx.serialization.json.*
import java.io.File

internal fun agentPolicyRow(
    group: com.hacrubin.hacbox.data.model.OutboundGroupSnapshot,
    hidden: Boolean,
): JsonObject = buildJsonObject {
    put("tag", agentLabel(group.tag))
    put("type", agentLabel(group.type))
    put("hidden", hidden)
    put("selected", agentLabel(group.selected))
    put("resolved", agentLabel(group.resolved))
    put("chain", Json.encodeToJsonElement(group.chain.map(::agentLabel)))
    put("delayMs", group.delayMs)
    put("members", Json.encodeToJsonElement(group.all.take(200).map(::agentLabel)))
}

internal fun hasProbeTarget(
    groups: List<com.hacrubin.hacbox.data.model.OutboundGroupSnapshot>,
    tag: String,
): Boolean {
    val byTag = groups.associateBy { it.tag }
    if (tag !in byTag) return false
    val seen = mutableSetOf<String>()
    val pending = ArrayDeque(listOf(tag))
    while (pending.isNotEmpty()) {
        val name = pending.removeLast()
        if (!seen.add(name)) continue
        val group = byTag[name]
        if (group != null) pending.addAll(group.all)
        else if (name.isNotBlank() && name != "direct" && name != "block") return true
    }
    return false
}

internal class AgentViews(private val app: HacBoxApp, private val audit: AgentAuditStore) {
    private val repo get() = app.repository
    private val controller get() = app.coreController

    suspend fun group(id: String): Long {
        val groups = repo.getAllGroups()
        return groups.firstOrNull { it.id.toString() == id }?.id
            ?: groups.byAgentName(id) { it.name }.id
    }

    suspend fun profile(selector: String): RoutingProfileEntity {
        val profiles = repo.getAllRoutingProfiles(seedDefault = false)
        return profiles.firstOrNull { it.id == selector }
            ?: profiles.byAgentName(selector) { it.name }
    }

    suspend fun activeGroup(s: AppSettings) = repo.getProfile(s.selectedProfileId)?.groupId ?: s.selectedGroupId

    suspend fun ruleScope(s: AppSettings): Pair<Long, String> {
        val group = repo.getGroup(activeGroup(s))
        if (s.policyGroupsEnabled && group != null && group.importMode.equals("FULL_CONFIG", true) &&
            (group.finalOutbound.isNotBlank() || app.database.routingRuleDao().getByOriginGroup(group.id).isNotEmpty())
        ) return group.id to RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID
        return 0L to resolveRoutingProfileId(repo.getAllRoutingProfiles(seedDefault = false), group?.routingProfileId, s.activeRoutingProfileId)
    }

    private suspend fun route(s: AppSettings): JsonObject {
        val config = Json.parseToJsonElement(repo.validateCandidateConfig(app, s).checkedAgentConfig()).jsonObject
        val (origin, profile) = ruleScope(s)
        val name = if (origin > 0L) repo.getGroup(origin)?.name else profile(profile).name
        fun filter(key: String, vararg fields: String) = JsonArray(config[key]?.jsonArray.orEmpty().map { row ->
            JsonObject(row.jsonObject.filterKeys { it in fields })
        })
        return buildJsonObject {
            put("outboundMode", s.outboundMode.name)
            put("profileId", if (origin > 0) origin.toString() else profile)
            put("profileName", agentLabel(name.orEmpty()))
            putJsonObject("config") {
                put("inbounds", filter("inbounds", "type", "route_exclude_address"))
                put("outbounds", filter("outbounds", "type", "tag", "default", "outbounds"))
                put("route", JsonObject(config.getValue("route").jsonObject.filterKeys { it == "final" || it == "rules" }))
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun installed(p: AgentParams): JsonArray {
        require(p.keyword.isNotBlank() && p.keyword.length <= 100)
        val pm = app.packageManager
        val matches = pm.getInstalledApplications(0).asSequence().sortedBy { it.packageName }.mapNotNull { info ->
            val pkg = agentLabel(info.packageName)
            val label = agentLabel(info.loadLabel(pm).toString())
            if (!pkg.contains(p.keyword, true) && !label.contains(p.keyword, true)) return@mapNotNull null
            buildJsonObject { put("name", label); put("packageName", pkg) }
        }
        return JsonArray(matches.drop(p.offset.coerceAtLeast(0)).take(p.limit.coerceIn(1, 50)).toList())
    }

    private fun <T> List<T>.page(p: AgentParams) = drop(p.offset.coerceAtLeast(0)).take(p.limit.coerceIn(1, 200))

    private suspend fun routing(p: AgentParams, settings: AppSettings): JsonObject {
        val (origin, profile) = if (p.profile.isNotBlank()) 0L to profile(p.profile).id else ruleScope(settings)
        val profiles = repo.getAllRoutingProfiles(seedDefault = false)
        val rules = app.database.routingRuleDao().getByOriginGroup(origin).filter { it.belongsToPolicyScope(origin, profile) }
        return buildJsonObject {
            put("profileId", agentLabel(profile))
            put("originGroupId", origin)
            putJsonArray("profiles") {
                profiles.forEach {
                    addJsonObject { put("id", agentLabel(it.id)); put("name", agentLabel(it.name)) }
                }
            }
            put("rules", JsonArray(rules.page(p).map { it.agentRuleView() }))
            put("total", rules.size)
        }
    }

    private suspend fun ruleSets(p: AgentParams): JsonArray {
        val dir = RuleSetManager.rulesetDirReadOnly(app)
        val custom = repo.getAllCustomRuleSets().associateBy { it.tag }
        val tags = (RuleSetManager.ALL_BUNDLED_TAGS + custom.keys).distinct()
        return JsonArray(tags.page(p).map { tag ->
            val entry = custom[tag]
            val isBundled = RuleSetManager.isBundledTag(tag)
            val format = if (isBundled || entry == null) "binary" else RuleSetManager.normalizeFormat(entry.format, entry.url)
            val (sizeBytes, ready) = RuleSetManager.inspectLocalFileReadOnly(app, tag, format)
            val file = File(dir, if (format == "source") "$tag.json" else "$tag.srs")
            val sourceType = when {
                isBundled -> "BUNDLED"
                entry?.sourceType.equals("CATALOG", ignoreCase = true) -> "CATALOG"
                else -> "REMOTE"
            }
            val lastUpdatedMs = entry?.lastUpdatedMs?.takeIf { it > 0L }
                ?: file.takeIf { it.exists() }?.lastModified()
                ?: 0L
            buildJsonObject {
                put("tag", ruleSetLabel(tag))
                put("sourceType", sourceType)
                put("format", format)
                put("ready", ready)
                put("sizeBytes", sizeBytes)
                put("lastUpdatedMs", lastUpdatedMs)
            }
        })
    }

    suspend fun read(method: String, p: AgentParams, s: AppSettings): JsonElement? = when (method) {
        "agent/status" -> buildJsonObject {
            put("state", controller.coreState.value.name)
            put("outboundMode", s.outboundMode.name)
            put("permission", p.scope)
            put("activeProfileId", controller.activeProfileId.value)
            put("selectedProfileId", s.selectedProfileId)
            put("selectedGroupId", s.selectedGroupId)
            put("connectedSinceMs", controller.connectedSinceMs.value)
            put("mixedPort", s.mixedPort)
            put("serviceMode", s.serviceMode.name)
            put("policyGroupsEnabled", s.policyGroupsEnabled)
            put("primaryGroup", agentLabel(controller.runtimeGroups.value.firstOrNull()?.tag.orEmpty()))
        }
        "agent/diag/trafficStats" -> {
            val since = LocalDate.now().minusDays(agentTrafficDays(p.period) - 1L).toString()
            val dao = app.database.trafficStatsDao()
            agentTrafficView(
                p, dao.observeDailySince(since).first(),
                if (p.tab == "domains") dao.observeDomainDailySince(since).first() else emptyList(),
                if (p.tab == "nodes") dao.observeNodesSince(since).first() else emptyList(),
            )
        }
        "agent/override/get" -> Json.parseToJsonElement(Libcore.agentOverrideViewJson(s.overrideJson))
        "agent/override/preview" -> {
            val warnings = mutableListOf<String>()
            val valid = repo.validateCandidateConfig(
                app, s.copy(policyGroupsEnabled = true, outboundMode = OutboundMode.RULE), verifyPolicy = true,
                overrideWarnings = warnings,
            ).isSuccess
            buildJsonObject {
                put("valid", valid)
                putJsonArray("warnings") {
                    warnings.forEach { add(it) }
                    if (!valid) add("Invalid RULE configuration or unresolved injection")
                }
            }
        }
        "agent/mode/get" -> buildJsonObject { put("outboundMode", s.outboundMode.name) }
        "agent/nodes/list" -> {
            val names = repo.getAllGroups().associate { it.id to agentLabel(it.name) }
            val nodes = if (p.group.isBlank()) repo.getAllProfiles() else repo.getProfilesInGroup(group(p.group))
            JsonArray(nodes.asSequence().filter { agentLabel(it.name).contains(p.search, true) }
                .drop(p.offset.coerceAtLeast(0)).take(p.limit.coerceIn(1, 200)).map { node ->
                    buildJsonObject {
                        put("groupName", names[node.groupId].orEmpty())
                        put("isChain", node.protocolEnum.name == "CHAIN")
                        put("hasDetour", !repo.decodeConfigOrNull(node)?.detourRef.isNullOrBlank())
                        put("id", node.id)
                        put("groupId", node.groupId)
                        put("name", agentLabel(node.name))
                        put("protocol", node.protocolEnum.name)
                        put("latencyMs", node.latencyMs)
                        put("selected", node.id == s.selectedProfileId)
                    }
                }.toList())
        }
        "agent/groups/list" -> JsonArray(repo.getAllGroups().page(p).map { group ->
            buildJsonObject {
                put("id", group.id)
                put("name", agentLabel(group.name))
                put("type", group.groupType.name)
                put("routingProfileId", agentLabel(group.routingProfileId))
                put("lastUpdatedMs", group.lastUpdatedMs)
            }
        })
        "agent/policy/list" -> {
            val runtime = CoreBridge.getOutboundGroups().associateBy { it.tag }
            val groups = repo.getAllPolicyGroups().map(repo::decodePolicyGroup)
            val effective = repo.effectivePolicyGroupsForSub(activeGroup(s)).first.associateBy { it.tag }
            val rows = groups.map { group ->
                buildJsonObject {
                    put("id", group.id)
                    put("originGroupId", group.originGroupId)
                    put("tag", agentLabel(group.tag))
                    put("hidden", group.hidden)
                    put("type", agentLabel(group.type))
                    put("members", Json.encodeToJsonElement(group.memberRefs.take(200).map(::agentLabel)))
                    if (effective[group.tag]?.id == group.id) runtime[group.tag]?.let {
                        agentPolicyRow(it, group.hidden).forEach { (k, v) -> put(k, v) }
                    }
                }
            } + runtime.values.filter { it.tag !in effective }.map { agentPolicyRow(it, false) }
            JsonArray(rows.page(p))
        }
        "agent/route/explain" -> route(s)
        "agent/routing/get" -> routing(p, s)
        "agent/ruleset/list" -> ruleSets(p)
        "agent/appProxy/installed" -> installed(p)
        "agent/appProxy/list" -> buildJsonObject {
            put("enabled", s.perAppEnabled)
            put("mode", if (s.perAppBypassMode) "bypass" else "proxy")
            put("packages", Json.encodeToJsonElement(s.perAppPackages.sorted().map(::agentLabel)))
        }
        "agent/settings/get" -> s.agentSettingsView()
        "agent/rollback/list" -> Json.encodeToJsonElement(audit.list(p.scope).take(p.limit.coerceIn(1, 20)))
        "agent/audit/list" -> Json.encodeToJsonElement(audit.audit().take(p.limit.coerceIn(1, 200)))
        else -> null
    }
}
