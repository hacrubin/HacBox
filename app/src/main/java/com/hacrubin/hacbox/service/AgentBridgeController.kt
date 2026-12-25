package com.hacrubin.hacbox.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import androidx.room.withTransaction
import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.MainActivity
import com.hacrubin.hacbox.R
import com.hacrubin.hacbox.data.db.CustomRuleSetEntity
import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.RoutingProfileEntity
import com.hacrubin.hacbox.data.sync.sameRuleSetSource
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.TopologyCompileRequestDto
import com.hacrubin.hacbox.data.parser.SubscriptionParser
import com.hacrubin.hacbox.data.parser.ParsedProxy
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.GroupType
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.data.repo.belongsToPolicyScope
import com.hacrubin.hacbox.data.repo.validateCandidateConfig
import com.hacrubin.hacbox.libcore.AgentHostBridge
import com.hacrubin.hacbox.libcore.Libcore
import com.hacrubin.hacbox.ui.i18n.resolveStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal class AgentBridgeController(private val app: HacBoxApp) : AgentHostBridge {
    private val repo = app.repository
    private val controller = app.coreController
    private val audit = AgentAuditStore(app.noBackupFilesDir)
    private val views = AgentViews(app, audit)
    private val readOptions = Json { ignoreUnknownKeys = true }

    override fun handleRpc(method: String, paramsJson: String): String {
        try {
            return runBlocking(Dispatchers.IO) {
                when (method) {
                    "agent/deferred/reload" -> controller.reloadIfRunning(app)
                    "agent/deferred/stop" -> if (repo.settings.current().remoteMcp.allowRemoteStop) controller.stop(app)
                    "agent/runtime/audit" -> {
                        val event = readOptions.decodeFromString<AgentParams>(paramsJson)
                        record(AgentAction(event.method, event.scope, event.success), repo.settings.current())
                    }
                    else -> {
                        val request = readOptions.decodeFromString<AgentParams>(paramsJson)
                        views.read(method, request, repo.settings.current())?.let { return@runBlocking it.toString() }
                        val strict = Json.decodeFromString<AgentParams>(paramsJson)
                        requireAgentPermission(strict.scope == "control" || strict.scope == "admin")
                        return@runBlocking write(method, strict).toString()
                    }
                }
                "{}"
            }
        } catch (failure: Exception) {
            return agentErrorJson(failure)
        }
    }

    suspend fun rollbackFromDevice(id: String) = withContext(Dispatchers.IO) {
        val result = write("agent/rollback/apply", AgentParams(scope = "device", snapshotId = id))
        if ("_reload" in result) controller.reloadIfRunning(app)
    }

    private fun record(action: AgentAction, settings: AppSettings) {
        audit.record(action)
        if (!settings.remoteMcp.notifyOnWrite || !action.success || action.scope == "device") return
        runCatching {
            val texts = resolveStrings(settings.language).mcp
            val manager = app.getSystemService(NotificationManager::class.java)
            val channel = "agent-writes"
            manager.createNotificationChannel(NotificationChannel(channel, texts.title, NotificationManager.IMPORTANCE_LOW))
            val intent = Intent(app, MainActivity::class.java).setAction(MainActivity.ACTION_AGENT_AUDIT)
            val pending = PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(
                8067,
                Notification.Builder(app, channel)
                    .setContentTitle(texts.title)
                    .setContentText(action.method.removePrefix("agent/"))
                    .setSmallIcon(R.drawable.ic_qs_tile)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setContentIntent(pending)
                    .addAction(Notification.Action.Builder(null, texts.audit, pending).build())
                    .setAutoCancel(true).build(),
            )
        }
    }

    private suspend fun write(method: String, p: AgentParams): JsonObject {
        if (method.startsWith("agent/subscription/") || method.startsWith("agent/ruleset/")) return executeWrite(method, p)
        return AgentAuditStore.writes.withLock { executeWrite(method, p) }
    }

    private suspend fun executeWrite(method: String, p: AgentParams): JsonObject {
        val s = repo.settings.current()
        val op = Mutation(method, p, s)
        return try {
            val result = op.execute()
            if (!p.dryRun) record(AgentAction(method, p.scope, op.succeeded, op.snapshotId), s)
            result
        } catch (failure: Exception) {
            if (!p.dryRun) record(AgentAction(method, p.scope, false, op.snapshotId), s)
            throw failure
        }
    }

    private inner class Mutation(val method: String, val p: AgentParams, val settings: AppSettings) {
        var snapshotId = ""
        var failures = 0
        private val warnings = mutableListOf<String>()
        private var resultId: JsonPrimitive? = null
        private var removed: Int? = null
        private var updated = 0
        val succeeded get() = updated > 0 || failures == 0
        private var reload = false
        private var stop = false
        private var queued = false
        private val db = app.database

        private fun authorize() {
            if (p.scope == "device") {
                requireAgentPermission(method == "agent/rollback/apply")
                return
            }
            if (controller.coreState.value != CoreState.RUNNING) throw AgentFailure(AgentError.CORE_STOPPED)
            requireAgentPermission(p.ticket.isNotBlank() && Libcore.agentCommitAllowed(p.ticket))
        }

        private fun backup(before: AgentSnapshot, keep: String = "") {
            authorize()
            if (p.dryRun) return
            val dir = if (before.tags.isEmpty()) null else RuleSetManager.rulesetDir(app)
            snapshotId = audit.save(method, p.scope, before, dir, keep)
            authorize()
        }

        private suspend fun replaceSettings(next: AppSettings, keys: Set<String>) {
            controller.applyAgentSettings(
                app, settings, next, p.dryRun,
                backup = { backup(AgentSnapshot(settings = settings.agentBackup(keys))) },
                authorize = ::authorize,
            )
            reload = true
        }

        suspend fun execute(): JsonObject {
            authorize()
            when (method) {
                "agent/core/stop" -> {
                    requireAgentPermission(p.scope == "admin" && settings.remoteMcp.allowRemoteStop)
                    stop = true
                }
                "agent/core/reload" -> {
                    repo.validateCandidateConfig(app, settings, requireNodeForPreview = true).checkedAgentConfig()
                    authorize()
                    reload = true
                }
                "agent/mode/set" -> replaceSettings(
                    settings.copy(outboundMode = OutboundMode.valueOf(p.mode.uppercase())), setOf("mode"),
                )
                "agent/settings/update" -> replaceSettings(settings.patchAgentSettings(p.settings), p.settings.keys)
                "agent/appProxy/update" -> replaceSettings(settings.agentApps(p), setOf("apps"))
                "agent/routing/profileSelect" -> replaceSettings(
                    settings.copy(activeRoutingProfileId = views.profile(p.profile).id), setOf("profile"),
                )
                "agent/routing/ruleEdit", "agent/routing/ruleSave", "agent/routing/ruleDelete", "agent/routing/ruleToggle" -> changeRules()
                "agent/routing/ruleMove" -> moveRule()
                "agent/nodes/select" -> selectNode()
                "agent/nodes/test" -> testNode()
                "agent/policy/test", "agent/policy/select" -> policy()
                "agent/tailscale/exitNodeSet" -> exitNode()
                "agent/ruleset/add", "agent/ruleset/delete", "agent/ruleset/update", "agent/ruleset/updateAll" -> updateRulesets()
                "agent/subscription/add" -> addSubscription()
                "agent/override/set" -> changeOverride()
                "agent/subscription/importText", "agent/groups/create", "agent/groups/delete",
                "agent/nodes/delete", "agent/nodes/removeFailed", "agent/nodes/deduplicate",
                "agent/nodes/chainSave", "agent/nodes/detourSet", "agent/policy/save", "agent/policy/delete",
                "agent/routing/profileCreate", "agent/routing/profileDelete", "agent/routing/profileBind" -> changeGraph()
                "agent/subscription/refresh", "agent/subscription/refreshAll" -> refresh()
                "agent/rollback/apply" -> app.cloudSync.withRuleSetMutation(preview = p.dryRun) { restore() }
                else -> error("unsupported method")
            }
            return buildJsonObject {
                put("success", succeeded)
                put("valid", succeeded)
                if (failures > 0 && updated > 0) {
                    put("partial", true)
                    warnings += "Some items could not be refreshed. Their previous data was retained."
                }
                put("canUndo", snapshotId.isNotBlank())
                put("wouldReload", reload)
                putJsonArray("warnings") { warnings.forEach { add(it) } }
                resultId?.let {
                    put("id", it)
                    if (method == "agent/subscription/add" || method == "agent/subscription/importText") put("groupId", it)
                }
                removed?.let { put("removed", it) }
                if (updated > 0) {
                    put("updated", updated)
                    put("failed", failures)
                }
                put("dryRun", p.dryRun)
                put("requiresReload", reload)
                if (snapshotId.isNotBlank()) put("snapshotId", snapshotId)
                if (queued) put("queued", true)
                if (!p.dryRun && reload) put("_reload", true)
                if (!p.dryRun && stop) put("_stop", true)
            }
        }

        private suspend fun changeRules() {
            try {
                db.withTransaction {
                    val (origin, profile) = views.ruleScope(settings)
                    val before = repo.getAllRules()
                    val id = when (method) {
                        "agent/routing/ruleEdit", "agent/routing/ruleSave" -> {
                            val rule = if (method.endsWith("Edit")) {
                                p.editRule(before.agentRuleInScope(p.id, origin, profile))
                            } else p.rule(origin, profile, (before.maxOfOrNull { it.orderIndex } ?: -1) + 1)
                            if (rule.outbound.startsWith("node:")) requireNotNull(repo.getProfile(rule.outbound.substringAfter(':').toLong()))
                            if (rule.outbound.startsWith("pg:")) {
                                val groups = repo.effectivePolicyGroupsForSub(views.activeGroup(settings)).first
                                require(groups.any { it.tag == rule.outbound.substringAfter(':') })
                            }
                            if (rule.ruleSets.isNotBlank() && (method.endsWith("Save") || p.matchType == "rule-set")) {
                                require(RuleSetManager.resolveRuleSetPathsReadOnly(app, listOf(rule.ruleSets), repo.getAllCustomRuleSets()).containsKey(rule.ruleSets))
                            }
                            repo.saveRule(rule)
                        }
                        else -> {
                            val old = before.agentRuleInScope(p.id, origin, profile)
                            if (method.endsWith("Delete")) repo.deleteRule(old)
                            else repo.toggleRule(old.id, requireNotNull(p.enabled))
                            old.id
                        }
                    }
                    repo.validateCandidateConfig(app, settings).checkedAgentConfig()
                    check(repo.settings.current() == settings)
                    if (p.dryRun) throw PreviewComplete()
                    backup(AgentSnapshot(ruleId = id, rules = before.filter { it.id == id }))
                }
            } catch (_: PreviewComplete) {
                // Rolling the Room transaction back also restores generated row IDs.
            }
            reload = true
        }

        private suspend fun moveRule() {
            val targetPos = requireNotNull(p.position)
            require(targetPos >= 0)
            try {
                db.withTransaction {
                    val (origin, profile) = views.ruleScope(settings)
                    val scoped = db.routingRuleDao().getByOriginGroup(origin)
                        .filter { it.belongsToPolicyScope(origin, profile) }
                        .sortedWith(compareBy({ it.orderIndex }, { it.id }))
                    val currentIdx = scoped.indexOfFirst { it.id.toString() == p.id }
                    require(currentIdx >= 0 && targetPos < scoped.size)
                    val beforeOrders = scoped.map { AgentRuleOrder(it.id, it.orderIndex) }
                    val reordered = scoped.toMutableList()
                    val moved = reordered.removeAt(currentIdx)
                    reordered.add(targetPos, moved)
                    reordered.forEachIndexed { idx, rule ->
                        db.routingRuleDao().updateOrder(rule.id, idx)
                    }
                    repo.validateCandidateConfig(app, settings).checkedAgentConfig()
                    check(repo.settings.current() == settings)
                    if (p.dryRun) throw PreviewComplete()
                    backup(AgentSnapshot(ruleOrders = beforeOrders))
                }
            } catch (_: PreviewComplete) {
                // Rolling the Room transaction back restores original orderIndex values.
            }
            reload = true
        }

        private suspend fun selection(tag: String, origin: Long): AgentSelection {
            val row = requireNotNull(db.policyGroupDao().getByTagAndOrigin(tag, origin))
            return AgentSelection(row.id, origin, tag, row.selected)
        }

        private suspend fun selectNode() {
            val target = p.id.toLongOrNull()?.let { repo.getProfile(it) }
                ?: repo.getAllProfiles().byAgentName(p.id) { it.name }
            reload = controller.selectAgentNode(app, settings, target, p.dryRun, ::authorize) { sync ->
                val previous = sync?.let { selection(it.first, it.third) }
                backup(AgentSnapshot(settings.agentBackup(setOf("selection")), selection = previous))
            }
        }

        private suspend fun testNode() {
            val group = if (p.group.isNotBlank()) views.group(p.group) else null
            if (p.id.isNotBlank()) {
                val node = requireNotNull(repo.getProfile(p.id.toLong()))
                require(group == null || group == node.groupId)
                authorize()
                if (!p.dryRun) controller.testSingleProfile(node)
            } else {
                require(if (group == null) repo.getAllProfiles().isNotEmpty() else repo.getProfilesInGroup(group).isNotEmpty())
                authorize()
                if (!p.dryRun) controller.testGroupProfiles(group)
            }
            queued = !p.dryRun
        }

        private suspend fun policy() {
        val groups = CoreBridge.getOutboundGroups()
        val group = requireNotNull(groups.singleOrNull { it.tag == p.group })
        if (method.endsWith("/test")) {
            require(hasProbeTarget(groups, group.tag))
                authorize()
                if (!p.dryRun) controller.testPolicyGroup(group.tag)
                queued = !p.dryRun
                return
            }
            val target = p.target.removePrefix("node:").toLongOrNull()?.let { "node_$it" } ?: p.target.removePrefix("pg:")
            require(group.type.equals("selector", true) && target in group.all)
            val origin = repo.effectiveOriginGroupIdForSub(views.activeGroup(settings))
            backup(AgentSnapshot(selection = selection(group.tag, origin)))
            if (!p.dryRun) controller.selectPolicyOutbound(group.tag, target, beforeCommit = ::authorize).getOrThrow()
        }

        private suspend fun exitNode() {
            val status = CoreBridge.getTailscaleStatus()
            require(status.endpointActive && status.backendState == "Running")
            val peer = if (p.id == "none") null else status.peers.single {
                it.online && it.exitNodeOption && it.stableId == p.id && it.tailscaleIps.isNotEmpty()
            }
            backup(AgentSnapshot(settings.agentBackup(setOf("exit"))))
            if (!p.dryRun) {
                controller.setTailscaleExitNode(peer?.stableId.orEmpty(), peer?.tailscaleIps?.firstOrNull().orEmpty(), ::authorize)
                    .getOrThrow()
            }
        }

        private suspend fun snapshotGroups(admin: Boolean) = repo.getAllGroups().map {
            if (admin) it else ProxyGroupEntity(
                id = it.id, name = "", routingProfileId = it.routingProfileId, finalOutbound = it.finalOutbound,
            )
        }

        private suspend fun graphSnapshot(live: AppSettings, admin: Boolean): AgentSnapshot {
            val remapsOverride = method.startsWith("agent/subscription/") || method == "agent/nodes/deduplicate"
            val keys = mutableSetOf("selection", "profile", "policyGroupsEnabled")
            if (remapsOverride) keys += "override"
            return AgentSnapshot(
                settings = live.agentBackup(keys),
                rules = repo.getAllRules(), policies = repo.getAllPolicyGroups(),
                groups = snapshotGroups(admin), nodes = repo.getAllProfiles(),
                profiles = db.routingProfileDao().getAll(), graph = true, overrideEdit = remapsOverride, adminOnly = admin,
            )
        }

        private suspend fun changeGraph() {
            val admin = method.startsWith("agent/groups/") || method.startsWith("agent/subscription/")
            requireAgentPermission(!admin || p.scope == "admin")
            var before: AgentSnapshot? = null
            suspend fun capture(live: AppSettings) {
                authorize()
                if (!p.dryRun) before = graphSnapshot(live, admin)
            }
            suspend fun finish(next: AppSettings, count: Int) {
                if (count >= 0) removed = count
                repo.validateCandidateConfig(app, next, verifyPolicy = true).checkedAgentConfig()
                if (p.dryRun) throw PreviewComplete()
                backup(requireNotNull(before))
            }
            try {
                when (method) {
                    "agent/nodes/deduplicate" -> {
                        requireNotNull(db.groupDao().getById(p.groupId))
                        repo.deduplicateGroupProfiles(p.groupId, ::capture, ::finish)
                    }
                    "agent/groups/delete", "agent/nodes/delete", "agent/nodes/removeFailed" ->
                        repo.removeNodes(::capture, ::finish) {
                            val ids = when (method) {
                                "agent/groups/delete" -> {
                                    val group = requireNotNull(db.groupDao().getById(p.groupId))
                                    val rows = repo.getProfilesInGroup(group.id)
                                    repo.deleteGroupRows(group)
                                    rows
                                }
                                "agent/nodes/removeFailed" -> {
                                    requireNotNull(db.groupDao().getById(p.groupId))
                                    val rows = repo.getProfilesInGroup(p.groupId).filter { it.latencyMs == 0 }
                                    repo.deleteFailedRows(p.groupId, controller.testingProfileIds.value)
                                    rows
                                }
                                else -> listOf(requireNotNull(repo.getProfile(p.id.toLong())).also { db.profileDao().delete(it) })
                            }.mapTo(hashSetOf()) { "node:" + it.id }
                            if (ids.isNotEmpty()) require(repo.getAllProfiles().none {
                                val config = repo.decodeConfigOrNull(it)
                                config?.detourRef in ids || config?.chainHops?.any(ids::contains) == true
                            })
                        }
                    else -> repo.configurationMutex.withLock {
                        repo.settings.withWriteLock { live, publish ->
                            db.withTransaction {
                                capture(live)
                                val next = editGraph(live)
                                finish(next, -1)
                                if (next != live) publish(next)
                            }
                        }
                    }
                }
            } catch (_: PreviewComplete) {
                // A preview unwinds Room before DataStore or traffic redirects are published.
            }
            reload = true
        }

        private suspend fun editGraph(live: AppSettings): AppSettings {
            when (method) {
                "agent/groups/create", "agent/subscription/importText" -> {
                    val importing = method.endsWith("importText")
                    require(p.groupId >= 0 && (p.groupId == 0L || p.groupName.isBlank()))
                    val name = if (importing) p.groupName.ifBlank { "Imported" } else p.name
                    require(name.isNotBlank())
                    val groupId = if (p.groupId > 0 && importing) {
                        require(db.groupDao().getById(p.groupId)?.groupType == GroupType.MANUAL)
                        p.groupId
                    } else db.groupDao().insert(ProxyGroupEntity(name = name, orderIndex = db.groupDao().count()))
                    resultId = JsonPrimitive(groupId)
                    if (importing) {
                        val text = SubscriptionParser.unwrapSubscription(p.text)
                        val structured = CoreBridge.parseGroupNodes(text)
                        val parsed = structured.map { ParsedProxy(it.name, it.config) }
                            .ifEmpty { SubscriptionParser.parseContent(text, name, nodesOnly = true) }
                        require(parsed.isNotEmpty() && parsed.none { it.config.protocol.name == "CUSTOM" })
                        val ids = repo.appendNodes(parsed, groupId, structured)
                        updated = ids.size
                        if (live.selectedProfileId <= 0) return live.copy(
                            selectedProfileId = ids.first(), selectedGroupId = groupId,
                            lastProfileByGroup = live.lastProfileByGroup + (groupId to ids.first()),
                        )
                    }
                }
                "agent/nodes/chainSave", "agent/nodes/detourSet" -> {
                    val old = if (p.id.isEmpty()) null else requireNotNull(repo.getProfile(p.id.toLong()))
                    val row = if (method.endsWith("chainSave")) {
                        requireNotNull(db.groupDao().getById(p.groupId))
                        require(p.name.isNotBlank() && p.hops.size >= 2 && (old == null || old.protocolEnum == ProxyProtocol.CHAIN))
                        p.hops.forEach { checkRef(it) }
                        val config = ProxyConfig(protocol = ProxyProtocol.CHAIN, chainHops = p.hops)
                        (old ?: ProxyProfileEntity(
                            groupId = p.groupId, name = p.name, protocol = ProxyProtocol.CHAIN.name,
                            orderIndex = db.profileDao().nextOrderIndex(p.groupId),
                        )).copy(groupId = p.groupId, name = p.name, configJson = repo.encodeConfig(config), latencyMs = -1)
                    } else {
                        require(old != null && old.protocolEnum != ProxyProtocol.CHAIN)
                        val detour = requireNotNull(p.detour)
                        if (detour.isNotEmpty()) checkRef(detour)
                        val config = requireNotNull(repo.decodeConfigOrNull(old)).copy(detourRef = detour)
                        old.copy(configJson = repo.encodeConfig(config), latencyMs = -1)
                    }
                    val id = if (old == null) db.profileDao().insert(row) else {
                        db.profileDao().update(row)
                        row.id
                    }
                    CoreBridge.compileUrlTestTopology(topology(id, row.groupId, live.policyGroupsEnabled), id, "probe")
                        .checkedAgentConfig()
                    resultId = JsonPrimitive(id)
                }
                "agent/policy/save", "agent/policy/delete" -> {
                    val old = if (p.id.isEmpty()) null else repo.decodePolicyGroup(
                        requireNotNull(db.policyGroupDao().getById(p.id.toLong())),
                    )
                    if (old != null && (method.endsWith("delete") || p.tag.trim() != old.tag) &&
                        live.policyGroupsEnabled && live.overrideJson.isNotBlank() &&
                        Libcore.agentOverrideReferencesPolicy(live.overrideJson, old.tag)
                    ) throw AgentFailure(AgentError.CONFIG_REJECTED)
                    if (method.endsWith("delete")) {
                        require(old != null && old.originGroupId == 0L)
                        val ref = "pg:" + old.tag
                        require(repo.getAllRules().none { it.outbound == ref })
                        require(repo.getAllGroups().none { it.finalOutbound == ref })
                        require(repo.getAllPolicyGroups().none { ref in repo.decodePolicyGroup(it).memberRefs })
                        require(repo.getAllProfiles().none {
                            val c = repo.decodeConfigOrNull(it)
                            c?.detourRef == ref || c?.chainHops?.contains(ref) == true
                        })
                        db.policyGroupDao().deleteById(old.id)
                        if (db.policyGroupDao().count() == 0) return live.copy(policyGroupsEnabled = false)
                    } else {
                        val group = p.policy(old ?: PolicyGroupDto())
                        val origin = group.originGroupId
                        if (origin != 0L) require(db.groupDao().getById(origin)?.importMode == "FULL_CONFIG")
                        group.sourceGroupIds.filter { it != -1L }.forEach { requireNotNull(db.groupDao().getById(it)) }
                        group.memberRefs.filterNot { it in setOf("direct", "block") }.forEach { checkRef(it) }
                        // Saving a policy via MCP must leave the editor's rule bindings untouched.
                        val id = repo.savePolicyGroup(group, emptyMap(), -1L, "").getOrThrow()
                        CoreBridge.compileTopology(topology(live.selectedProfileId, origin, true)).checkedAgentConfig()
                        resultId = JsonPrimitive(id)
                    }
                }
                "agent/routing/profileCreate" -> {
                    require(p.name.isNotBlank() && p.defaultOutbound in setOf("proxy", "direct"))
                    resultId = JsonPrimitive(repo.saveRoutingProfile(RoutingProfileEntity("", p.name, p.defaultOutbound)).id)
                }
                "agent/routing/profileBind" -> {
                    val group = requireNotNull(db.groupDao().getById(p.groupId))
                    require(group.groupType == GroupType.SUBSCRIPTION)
                    val id = if (p.profile.isBlank()) "" else views.profile(p.profile).also { require(it.originGroupId == 0L) }.id
                    db.groupDao().update(group.copy(routingProfileId = id))
                }
                "agent/routing/profileDelete" -> {
                    val profile = views.profile(p.profile)
                    require(profile.originGroupId == 0L && profile.id != RoutingProfileEntity.DEFAULT_ID)
                    repo.deleteRoutingProfileRows(profile.id)
                    if (live.activeRoutingProfileId == profile.id) return live.copy(activeRoutingProfileId = RoutingProfileEntity.DEFAULT_ID)
                }
                else -> throw IllegalArgumentException()
            }
            return live
        }

        private suspend fun checkRef(ref: String) {
            when {
                ref.startsWith("node:") -> requireNotNull(repo.getProfile(ref.substringAfter(':').toLong()))
                ref.startsWith("pg:") -> require(repo.allEffectivePolicyGroups().any { it.tag == ref.substringAfter(':') })
                else -> throw IllegalArgumentException()
            }
        }

        private suspend fun topology(id: Long, groupId: Long, enabled: Boolean) = TopologyCompileRequestDto(
            activeProfileId = id, activeGroupId = groupId, profiles = repo.topologyProfiles(),
            policyGroups = repo.effectivePolicyGroupsForSub(groupId).first,
            allPolicyGroups = repo.allEffectivePolicyGroups(), policyGroupsEnabled = enabled,
        )

        private suspend fun updateRulesets() {
            requireAgentPermission(p.scope == "admin")
            val adding = method.endsWith("/add")
            val deleting = method.endsWith("/delete")
            val entries = repo.getAllCustomRuleSets().associateBy { it.tag }
            val normTag = RuleSetManager.validateTag(p.tag)
            val tags = if (adding || deleting) {
                require(normTag != null && !RuleSetManager.isBundledTag(normTag))
                require((normTag in entries) == deleting)
                listOf(normTag)
            } else (RuleSetManager.ALL_BUNDLED_TAGS + entries.keys).distinct()
                .filter { method.endsWith("All") || it == normTag }
            require(tags.isNotEmpty())
            val targetTag = normTag ?: p.tag
            val targets = if (adding) {
                requireAgentSourceUrl(p.url)
                require(p.name.isNotBlank() && p.format in setOf("source", "binary"))
                listOf(CustomRuleSetEntity(targetTag, name = p.name, url = p.url, format = p.format, mirrorAware = false))
            } else tags.map { entries[it] ?: CustomRuleSetEntity(tag = it, sourceType = "CATALOG") }
            suspend fun capture(changed: Set<String>) {
                val current = repo.getAllCustomRuleSets().associateBy { it.tag }
                if (deleting) require(sameRuleSetSource(entries[targetTag], current[targetTag]))
                backup(AgentSnapshot(tags = changed.toList(), entries = changed.mapNotNull(current::get), adminOnly = true))
            }
            if (deleting) {
                app.cloudSync.withRuleSetMutation(preview = p.dryRun) {
                    app.cloudSync.checkRuleSetRemoval(targetTag)
                    capture(tags.toSet())
                    if (!p.dryRun) app.cloudSync.removeLocalRuleSet(targetTag, false, ::authorize)
                }
            } else if (p.dryRun) {
                warnings += "Remote rule-set contents are validated on download."
            } else {
                val saved = app.cloudSync.refreshLocalRuleSets(
                    targets, settings.ruleSetSource, awaitReload = false,
                    allowPartial = method.endsWith("All"),
                    expected = entries, beforePublish = ::capture, recordFailures = false, authorize = ::authorize,
                )
                check(saved.isNotEmpty()) { "No rule-set updates could be published" }
                if (method.endsWith("All")) {
                    updated = saved.size
                    failures = (targets.size - saved.size).coerceAtLeast(0)
                }
            }
            reload = true
        }

        private suspend fun addSubscription() {
            requireAgentPermission(p.scope == "admin")
            requireAgentSourceUrl(p.url)
            require(p.name.isNotBlank() && p.intervalHours in 1..720 && p.importMode in setOf("NODES_ONLY", "FULL_CONFIG"))
            var before: AgentSnapshot? = null
            try {
                updated = repo.createAndFetchSubscriptionDetailed(
                    p.name, p.url, p.importMode, p.autoUpdate, p.intervalHours, p.userAgent,
                    beforeChange = {
                        authorize()
                        if (!p.dryRun) before = graphSnapshot(repo.settings.current(), true)
                    },
                    beforeCommit = { groupId, count ->
                        authorize()
                        resultId = JsonPrimitive(groupId)
                        updated = count
                        if (p.dryRun) throw PreviewComplete()
                        backup(requireNotNull(before))
                    },
                ).getOrThrow().second
            } catch (_: PreviewComplete) {
                // Roll back the validated rows before publishing selection or traffic changes.
            }
            reload = true
        }

        private suspend fun changeOverride() {
            val rawPatch = "jsonMergePatch" in p.patch
            requireAgentPermission(!rawPatch || p.scope == "admin")
            val raw = patchAgentOverride(settings.overrideJson, p.patch, p.scope == "admin", Libcore::agentPatchOverrideJson)
            val next = settings.copy(overrideJson = raw)
            controller.applyAgentSettings(
                app, settings, next, p.dryRun, overrideWarnings = warnings,
                backup = {
                    backup(AgentSnapshot(settings.agentBackup(setOf("override")), overrideEdit = true, adminOnly = rawPatch))
                },
                authorize = ::authorize,
            )
            reload = true
        }

        private suspend fun refresh() {
            requireAgentPermission(p.scope == "admin")
            val groups = repo.getAllGroups().filter {
                it.groupType == GroupType.SUBSCRIPTION && it.subscriptionUrl.isNotBlank() &&
                    (method.endsWith("All") || p.groupId == it.id)
            }
            require(groups.isNotEmpty())
            if (p.dryRun) return
            for (group in groups) {
                if (!Libcore.agentCommitAllowed(p.ticket)) {
                    failures = groups.size - updated
                    break
                }
                val result = repo.refreshSubscriptionDetailed(group, ::authorize) {
                    if (snapshotId.isEmpty()) backup(graphSnapshot(repo.settings.current(), true))
                    authorize()
                }
                if (result.isSuccess) updated++ else failures++
            }
            // Each subscription commits independently. A later provider failure must not
            // leave an already committed active subscription running with obsolete IDs.
            check(updated > 0)
            reload = true
        }

        private suspend fun restore() {
            val id = p.snapshotId ?: audit.list(p.scope).first().snapshotId
            val saved = audit.load(id, p.scope)
            val next = settings.restoreAgentBackup(saved.settings)
            if (p.scope == "control" && saved.overrideEdit && settings.overrideJson != next.overrideJson) {
                fun merge(raw: String) = if (raw.isBlank()) null else Json.parseToJsonElement(raw).jsonObject["jsonMergePatch"]
                requireAgentPermission(merge(settings.overrideJson) == merge(next.overrideJson))
            }
            val before = db.withTransaction {
                AgentSnapshot(
                    settings.agentBackup(saved.settings.keys),
                    ruleId = saved.ruleId,
                    rules = saved.rules?.let { repo.getAllRules().filter { saved.ruleId == null || it.id == saved.ruleId } },
                    ruleOrders = saved.ruleOrders?.let { savedOrders ->
                        val byId = repo.getAllRules().associateBy { it.id }
                        savedOrders.map { entry ->
                            val current = requireNotNull(byId[entry.id])
                            AgentRuleOrder(current.id, current.orderIndex)
                        }
                    },
                    selection = saved.selection?.let { selection(it.tag, it.origin).also { row -> require(row.id == it.id) } },
                    policies = saved.policies?.let { repo.getAllPolicyGroups() },
                    groups = saved.groups?.let { snapshotGroups(saved.adminOnly) },
                    nodes = saved.nodes?.let { repo.getAllProfiles() },
                    tags = saved.tags,
                    entries = repo.getAllCustomRuleSets().filter { it.tag in saved.tags },
                    adminOnly = saved.adminOnly,
                    profiles = saved.profiles?.let { db.routingProfileDao().getAll() },
                    graph = saved.graph, overrideEdit = saved.overrideEdit,
                )
            }
            backup(before, keep = id)
            if ("exit" in saved.settings && controller.coreState.value == CoreState.RUNNING) {
                val status = CoreBridge.getTailscaleStatus()
                require(status.endpointActive && status.backendState == "Running")
                val exit = next.tailscale.exitNode
                val stableId = if (exit.isBlank()) "" else status.peers.single {
                    it.online && it.exitNodeOption && (exit in it.tailscaleIps || exit == it.hostName || exit == it.dnsName)
                }.stableId
                if (!p.dryRun) controller.setTailscaleExitNode(stableId, exit, ::authorize).getOrThrow()
                return
            }
            saved.tags.filterNot { RuleSetManager.isBundledTag(it) || saved.entries.any { row -> row.tag == it } }
                .forEach { app.cloudSync.checkRuleSetRemoval(it) }
            if (saved.tags.isNotEmpty() && !p.dryRun) {
                // Rule-set snapshots are independent from settings/subscription snapshots.
                require(saved.entries.all { it.tag in saved.tags && !RuleSetManager.isBundledTag(it.tag) })
                app.cloudSync.publishLocalRuleSets(saved.tags.toSet(), awaitReload = false, authorize = ::authorize) { dir ->
                    audit.restoreFiles(id, saved, dir)
                    saved.tags.filterNot(RuleSetManager::isBundledTag).forEach { repo.deleteCustomRuleSet(it) }
                    saved.entries.forEach { repo.saveCustomRuleSet(it) }
                    authorize()
                }
                reload = true
                return
            }
            try {
                repo.configurationMutex.withLock {
                    repo.settings.withWriteLock { live, publish ->
                        check(live == settings) { "Settings changed during rollback" }
                        repo.restoreAgentConfiguration(saved.nodes) {
                            saved.groups?.let { groups ->
                                val liveGroups = repo.getAllGroups().associateBy { it.id }
                                if (!saved.adminOnly) require(liveGroups.keys == groups.map { it.id }.toSet())
                                val counters = repo.getAllProfiles().associateBy { it.id }
                                db.groupDao().deleteAll()
                                groups.forEach { row ->
                                    // A Control undo can restore routing links, never an earlier subscription source.
                                    val group = if (saved.adminOnly) row else liveGroups.getValue(row.id).copy(
                                        routingProfileId = row.routingProfileId, finalOutbound = row.finalOutbound,
                                    )
                                    db.groupDao().insert(group)
                                }
                                db.profileDao().insertAll(requireNotNull(saved.nodes).map { node ->
                                    val current = counters[node.id]?.takeIf { it.groupId == node.groupId }
                                    if (current == null) node else node.copy(
                                        uplinkBytes = current.uplinkBytes, downlinkBytes = current.downlinkBytes,
                                    )
                                })
                            }
                            saved.profiles?.let {
                                db.routingProfileDao().deleteAll()
                                db.routingProfileDao().upsertAll(it)
                            }
                            saved.policies?.let {
                                db.policyGroupDao().deleteAll()
                                db.policyGroupDao().insertAll(it)
                            }
                            saved.selection?.let {
                                val current = selection(it.tag, it.origin)
                                require(current.id == it.id)
                                db.policyGroupDao().updateSelectedForOrigin(it.tag, it.selected, it.origin)
                            }
                            saved.rules?.let { rules ->
                                if (saved.ruleId == null) db.routingRuleDao().deleteAll()
                                else before.rules.orEmpty().forEach { repo.deleteRule(it) }
                                rules.forEach { repo.saveRule(it) }
                            }
                            saved.ruleOrders?.let { orders ->
                                val existing = repo.getAllRules().mapTo(HashSet()) { it.id }
                                orders.forEach { entry ->
                                    require(entry.id in existing)
                                    db.routingRuleDao().updateOrder(entry.id, entry.orderIndex)
                                }
                            }
                            saved.entries.forEach { repo.saveCustomRuleSet(it) }
                            if ("selection" in saved.settings && next.selectedProfileId > 0) {
                                requireNotNull(repo.getProfile(next.selectedProfileId))
                            }
                            if (saved.overrideEdit && !saved.graph) repo.validateCandidateConfig(
                                app, next.copy(policyGroupsEnabled = true, outboundMode = OutboundMode.RULE), verifyPolicy = true,
                                allowMissingOverrideNodes = false,
                            ).checkedAgentConfig()
                            repo.validateCandidateConfig(app, next, verifyPolicy = true).checkedAgentConfig()
                            if (p.dryRun) throw PreviewComplete()
                            authorize()
                            if (next != settings) publish(next)
                        }
                    }
                }
            } catch (_: PreviewComplete) {
                // Do not commit a preview.
            }
            reload = true
        }
    }

    private class PreviewComplete : Exception()
}
