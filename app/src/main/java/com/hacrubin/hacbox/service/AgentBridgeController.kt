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

    private suspend fun write(method: String, p: AgentParams): JsonObject = AgentAuditStore.writes.withLock {
        val s = repo.settings.current()
        val op = Mutation(method, p, s)
        try {
            val result = op.execute()
            if (!p.dryRun) record(AgentAction(method, p.scope, op.failures == 0, op.snapshotId), s)
            result
        } catch (failure: Exception) {
            if (!p.dryRun) record(AgentAction(method, p.scope, false, op.snapshotId), s)
            throw failure
        }
    }

    private inner class Mutation(val method: String, val p: AgentParams, val settings: AppSettings) {
        var snapshotId = ""
        var failures = 0
        private var updated = 0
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
                    requireAgentPermission(settings.remoteMcp.allowRemoteStop)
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
                "agent/routing/ruleSave", "agent/routing/ruleDelete", "agent/routing/ruleToggle" -> changeRules()
                "agent/routing/ruleMove" -> moveRule()
                "agent/nodes/select" -> selectNode()
                "agent/nodes/test" -> testNode()
                "agent/policy/test", "agent/policy/select" -> policy()
                "agent/tailscale/exitNodeSet" -> exitNode()
                "agent/ruleset/update", "agent/ruleset/updateAll" -> app.cloudSync.withRuleSetMutation(preview = p.dryRun) { updateRulesets() }
                "agent/subscription/refresh", "agent/subscription/refreshAll" -> refresh()
                "agent/rollback/apply" -> app.cloudSync.withRuleSetMutation(preview = p.dryRun) { restore() }
                else -> error("unsupported method")
            }
            return buildJsonObject {
                put("success", failures == 0)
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
                        "agent/routing/ruleSave" -> {
                            val rule = p.rule(origin, profile, (before.maxOfOrNull { it.orderIndex } ?: -1) + 1)
                            if (rule.outbound.startsWith("node:")) requireNotNull(repo.getProfile(rule.outbound.substringAfter(':').toLong()))
                            if (rule.outbound.startsWith("pg:")) {
                                val groups = repo.effectivePolicyGroupsForSub(views.activeGroup(settings)).first
                                require(groups.any { it.tag == rule.outbound.substringAfter(':') })
                            }
                            if (rule.ruleSets.isNotBlank()) {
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

        private suspend fun updateRulesets() {
            requireAgentPermission(p.scope == "admin")
            val entries = repo.getAllCustomRuleSets().associateBy { it.tag }
            val tags = (RuleSetManager.ALL_BUNDLED_TAGS + entries.keys).distinct()
                .filter { method.endsWith("All") || it == p.tag }
            require(tags.isNotEmpty())
            val before = AgentSnapshot(tags = tags, entries = tags.mapNotNull(entries::get), adminOnly = true)
            backup(before)
            if (p.dryRun) return
            app.cloudSync.refreshLocalRuleSets(
                tags.map { entries[it] ?: CustomRuleSetEntity(tag = it, sourceType = "CATALOG") },
                settings.ruleSetSource,
                awaitReload = false, // Deferred until the MCP response is sent.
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
            val before = db.withTransaction {
                AgentSnapshot(
                    settings.agentBackup(setOf("selection", "override")),
                    rules = repo.getAllRules(), policies = repo.getAllPolicyGroups(),
                    groups = repo.getAllGroups(), nodes = repo.getAllProfiles(), adminOnly = true,
                )
            }
            backup(before)
            for (group in groups) {
                if (!Libcore.agentCommitAllowed(p.ticket)) {
                    failures = groups.size - updated
                    break
                }
                val result = repo.refreshSubscriptionDetailed(group, ::authorize)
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
                    groups = saved.groups?.let { repo.getAllGroups() },
                    nodes = saved.nodes?.let { repo.getAllProfiles() },
                    tags = saved.tags,
                    entries = repo.getAllCustomRuleSets().filter { it.tag in saved.tags },
                    adminOnly = saved.adminOnly,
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
            if (saved.tags.isNotEmpty() && !p.dryRun) {
                // Rule-set snapshots are independent from settings/subscription snapshots.
                require(saved.entries.all { it.tag in saved.tags && !RuleSetManager.isBundledTag(it.tag) })
                app.cloudSync.publishLocalRuleSets(saved.tags.toSet(), awaitReload = false, authorize = ::authorize) { dir ->
                    audit.restoreFiles(id, saved, dir)
                    saved.tags.filterNot(RuleSetManager::isBundledTag).forEach { repo.deleteCustomRuleSet(it) }
                    saved.entries.forEach { repo.saveCustomRuleSet(it) }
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
                                db.groupDao().deleteAll()
                                groups.forEach { db.groupDao().insert(it) }
                                db.profileDao().insertAll(requireNotNull(saved.nodes))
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
