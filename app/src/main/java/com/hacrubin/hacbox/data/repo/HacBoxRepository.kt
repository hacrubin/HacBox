package com.hacrubin.hacbox.data.repo

import android.content.Context
import androidx.room.withTransaction
import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.data.db.HacBoxDatabase
import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.GroupFileExport
import com.hacrubin.hacbox.data.model.GroupType
import com.hacrubin.hacbox.data.model.GroupYamlRequest
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto
import com.hacrubin.hacbox.data.model.ParsedFullProxyDto
import com.hacrubin.hacbox.data.model.ParsedFullRuleDto
import com.hacrubin.hacbox.data.model.PolicyTemplate
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.TopologyProfileInputDto
import com.hacrubin.hacbox.data.parser.ParsedProxy
import com.hacrubin.hacbox.data.parser.ShareLinkParser
import com.hacrubin.hacbox.data.parser.SubscriptionCompat
import com.hacrubin.hacbox.data.parser.SubscriptionParser
import com.hacrubin.hacbox.data.prefs.SettingsRepository
import com.hacrubin.hacbox.service.CoreBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal fun ProxyProfileEntity.sameProbeTarget(other: ProxyProfileEntity): Boolean =
    id == other.id && groupId == other.groupId && protocol == other.protocol &&
        server == other.server && serverPort == other.serverPort && configJson == other.configJson

internal fun renamePolicyRef(ref: String, oldTag: String, newTag: String): String {
    return if (ref.referencesPolicy(oldTag)) "pg:$newTag" else ref
}

internal fun ProxyConfig.renamePolicyTarget(
    groupId: Long, owned: Set<Long>, origin: Long, oldTag: String, newTag: String,
): ProxyConfig {
    val owner = if (groupId in owned) groupId else 0L
    if (owner != origin) return this
    val detour = renamePolicyRef(detourRef, oldTag, newTag)
    val hops = chainHops.map { renamePolicyRef(it, oldTag, newTag) }
    return if (detour == detourRef && hops == chainHops) this else copy(detourRef = detour, chainHops = hops)
}

class HacBoxRepository(
    private val appContext: Context,
    private val db: HacBoxDatabase,
    val settings: SettingsRepository,
) {
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nodeTrafficMutex = Mutex()
    // Serializes cloud publication, subscription refresh and construction of the VPN snapshot.
    // Acquire before settings/file locks or Room.
    internal val configurationMutex = Mutex()
    private val nodeTrafficIds = NodeTrafficIds()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val httpClient: OkHttpClient by lazy {
        SharedHttpClients.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun subscriptionHttpClient(proxyPort: Int): OkHttpClient =
        if (proxyPort in 1024..65535) {
            httpClient.newBuilder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort)))
                .build()
        } else {
            httpClient
        }

    private val _refreshingGroupIds = MutableStateFlow<Set<Long>>(emptySet())
    val refreshingGroupIdsFlow: StateFlow<Set<Long>> = _refreshingGroupIds.asStateFlow()
    private val inFlightRefreshIds = ConcurrentHashMap.newKeySet<Long>()
    private val lastAutoUpdateAttemptMs = ConcurrentHashMap<Long, Long>()

    val groupsFlow: Flow<List<ProxyGroupEntity>> = db.groupDao().observeAll()
    val allProfilesFlow: Flow<List<ProxyProfileEntity>> = db.profileDao().observeAll()
    // Keep hot StateFlow cached while UI is subscribed (and 5s grace across screen transitions)
    // so ToolsScreen & RoutingScreen render synchronously on Frame 0, while releasing Room's
    // upstream invalidation observers once the UI goes to background.
    val rulesFlow: StateFlow<List<RoutingRuleEntity>> = db.routingRuleDao()
        .observeAll()
        .stateIn(repoScope, SharingStarted.WhileSubscribed(5_000L), emptyList())
    val routingProfilesFlow: StateFlow<List<com.hacrubin.hacbox.data.db.RoutingProfileEntity>> = db.routingProfileDao()
        .observeAll()
        .stateIn(repoScope, SharingStarted.WhileSubscribed(5_000L), emptyList())
    val policyGroupsFlow: StateFlow<List<com.hacrubin.hacbox.data.db.PolicyGroupEntity>> = db.policyGroupDao()
        .observeAll()
        .stateIn(repoScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    fun observeProfilesByGroup(groupId: Long): Flow<List<ProxyProfileEntity>> =
        db.profileDao().observeByGroup(groupId)

    suspend fun ensureDefaults() = withContext(Dispatchers.IO) {
        if (db.routingProfileDao().getById(com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID) == null) {
            db.routingProfileDao().upsert(
                com.hacrubin.hacbox.data.db.RoutingProfileEntity(
                    id = com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID,
                    name = "Default",
                    defaultOutbound = "proxy",
                    orderIndex = 0,
                    originGroupId = 0L,
                ),
            )
        }
        val initialized = settings.isDefaultsInitialized()
        if (!initialized && db.groupDao().count() == 0) {
            val defaultId = db.groupDao().insert(
                ProxyGroupEntity(
                    name = "Default",
                    type = GroupType.MANUAL.name,
                    orderIndex = 0,
                ),
            )
            settings.update { it.copy(selectedGroupId = defaultId) }
        }
        if (!initialized && db.routingRuleDao().count() == 0) {
            RuleSetManager.defaultRoutingRules().forEach { db.routingRuleDao().insert(it) }
        }
        if (!initialized) {
            settings.markDefaultsInitialized()
        }
    }

    suspend fun resetDefaultRules(profileId: String = com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID) =
        withContext(Dispatchers.IO) {
            val targetId = profileId.trim().ifBlank { com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID }
            if (targetId == com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID) {
                val existing = db.routingRuleDao().getByOriginGroup(0L)
                    .filter { it.profileId.isBlank() || it.profileId == targetId }
                existing.forEach { db.routingRuleDao().delete(it) }
            } else {
                db.routingRuleDao().deleteByProfileId(targetId)
            }
            RuleSetManager.defaultRoutingRules().forEach {
                db.routingRuleDao().insert(it.copy(profileId = targetId, originGroupId = 0L))
            }
        }

    suspend fun getAllRoutingProfiles(seedDefault: Boolean = true): List<com.hacrubin.hacbox.data.db.RoutingProfileEntity> =
        withContext(Dispatchers.IO) {
            val list = db.routingProfileDao().getAll()
            if (list.none { it.id == com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID }) {
                val def = com.hacrubin.hacbox.data.db.RoutingProfileEntity(
                    id = com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID,
                    name = "Default",
                    defaultOutbound = "proxy",
                    orderIndex = 0,
                )
                if (seedDefault) db.routingProfileDao().upsert(def)
                return@withContext listOf(def) + list
            }
            list
        }

    suspend fun saveRoutingProfile(
        profile: com.hacrubin.hacbox.data.db.RoutingProfileEntity,
        seedDefaultRulesIfNew: Boolean = false,
    ): com.hacrubin.hacbox.data.db.RoutingProfileEntity = withContext(Dispatchers.IO) {
        val cleanOutbound = if (profile.defaultOutbound.equals("direct", ignoreCase = true)) "direct" else "proxy"
        val isNew = profile.id.isBlank()
        val id = if (isNew) {
            "rp_${java.util.UUID.randomUUID().toString().replace("-", "").take(10)}"
        } else {
            profile.id.trim()
        }
        val existingCount = db.routingProfileDao().getAll().size
        val entity = profile.copy(
            id = id,
            name = profile.name.trim().ifBlank { if (id == "default") "Default" else id },
            defaultOutbound = cleanOutbound,
            orderIndex = if (isNew) existingCount else profile.orderIndex,
        )
        db.withTransaction {
            db.routingProfileDao().upsert(entity)
            if (isNew && seedDefaultRulesIfNew) {
                RuleSetManager.defaultRoutingRules().forEach {
                    db.routingRuleDao().insert(it.copy(id = 0L, profileId = entity.id, originGroupId = 0L))
                }
            }
        }
        entity
    }

    suspend fun duplicateRoutingProfile(
        sourceId: String,
        newName: String,
    ): com.hacrubin.hacbox.data.db.RoutingProfileEntity = withContext(Dispatchers.IO) {
        val src = db.routingProfileDao().getById(sourceId)
            ?: com.hacrubin.hacbox.data.db.RoutingProfileEntity(
                id = com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID,
                name = "Default",
                defaultOutbound = "proxy",
            )
        val created = saveRoutingProfile(
            com.hacrubin.hacbox.data.db.RoutingProfileEntity(
                id = "",
                name = newName.trim().ifBlank { "${src.name} Copy" },
                defaultOutbound = src.defaultOutbound,
            ),
            seedDefaultRulesIfNew = false,
        )
        val srcRules = db.routingRuleDao().getByOriginGroup(0L)
            .filter { it.profileId.ifBlank { "default" } == src.id }
        db.withTransaction {
            srcRules.forEach { r ->
                db.routingRuleDao().insert(r.copy(id = 0L, profileId = created.id, originGroupId = 0L))
            }
        }
        created
    }

    internal suspend fun deleteRoutingProfileRows(targetId: String) {
        db.routingRuleDao().deleteByProfileId(targetId)
        db.routingProfileDao().deleteById(targetId)
        db.groupDao().getAll().filter { it.routingProfileId == targetId }.forEach { grp ->
            db.groupDao().update(grp.copy(routingProfileId = ""))
        }
    }

    suspend fun deleteRoutingProfile(profileId: String) = withContext(Dispatchers.IO) {
        val targetId = profileId.trim()
        if (targetId.isEmpty() || targetId == com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID) return@withContext
        db.withTransaction { deleteRoutingProfileRows(targetId) }
        val cur = settings.current()
        if (cur.activeRoutingProfileId == targetId) {
            settings.update { it.copy(activeRoutingProfileId = com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID) }
        }
    }

    fun decodeConfig(entity: ProxyProfileEntity): ProxyConfig =
        decodeConfigOrNull(entity)
            ?: ProxyConfig(protocol = entity.protocolEnum, server = entity.server, serverPort = entity.serverPort)

    fun decodeConfigOrNull(entity: ProxyProfileEntity): ProxyConfig? =
        runCatching { json.decodeFromString<ProxyConfig>(entity.configJson) }.getOrNull()

    fun encodeConfig(config: ProxyConfig): String = json.encodeToString(config)

    suspend fun getGroup(id: Long): ProxyGroupEntity? = db.groupDao().getById(id)

    suspend fun getProfile(id: Long): ProxyProfileEntity? = db.profileDao().getById(id)

    suspend fun getProfilesInGroup(groupId: Long): List<ProxyProfileEntity> =
        db.profileDao().getByGroup(groupId)

    suspend fun getEnabledRules(): List<RoutingRuleEntity> = db.routingRuleDao().getEnabled()

    suspend fun saveProfile(
        id: Long = 0L,
        groupId: Long,
        name: String,
        config: ProxyConfig,
    ): Long = withContext(Dispatchers.IO) {
        configurationMutex.withLock {
            val effectiveGroupId = if (groupId > 0L && db.groupDao().getById(groupId) != null) {
                groupId
            } else {
                createManualGroup("Default")
            }
            val savedId = db.withTransaction {
                val existing = if (id > 0L) db.profileDao().getById(id) else null
                val entity = ProxyProfileEntity(
                    id = id,
                    groupId = effectiveGroupId,
                    name = name.ifBlank { "${config.server}:${config.serverPort}" },
                    protocol = config.protocol.name,
                    server = config.server,
                    serverPort = config.serverPort,
                    configJson = encodeConfig(config),
                    uplinkBytes = existing?.uplinkBytes ?: 0L,
                    downlinkBytes = existing?.downlinkBytes ?: 0L,
                    orderIndex = existing?.orderIndex ?: 0,
                    createdAtMs = existing?.createdAtMs ?: System.currentTimeMillis(),
                )
                db.profileDao().insert(
                    if (existing != null && existing.sameProbeTarget(entity)) entity.copy(latencyMs = existing.latencyMs)
                    else entity,
                )
            }
            if (settings.current().selectedProfileId <= 0L) {
                settings.update {
                    if (it.selectedProfileId > 0L) it
                    else it.copy(selectedProfileId = savedId, selectedGroupId = effectiveGroupId)
                }
            }
            savedId
        }
    }

    suspend fun deleteProfile(profile: ProxyProfileEntity): Boolean = removeNodes {
        val current = db.profileDao().getById(profile.id) ?: return@removeNodes
        if (!current.sameProbeTarget(profile)) throw NodeRemovalBlocked.Changed()
        db.profileDao().delete(current)
    }

    // Every destructive entry point checks the rows actually removed (including
    // cascading group deletes) before committing the transaction.
    internal suspend fun removeNodes(
        beforeChange: suspend (AppSettings) -> Unit = {},
        checkChange: suspend (AppSettings, Int) -> Unit = { _, _ -> },
        delete: suspend () -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        configurationMutex.withLock {
            settings.withWriteLock { cur, publish ->
                val (next, needsReload) = db.withTransaction {
                    beforeChange(cur)
                    val beforeProfiles = getAllProfiles()
                    val before = beforeProfiles.mapTo(HashSet()) { it.id }
                    val activeBefore = beforeProfiles.firstOrNull { it.id == cur.selectedProfileId }
                    val beforeById = beforeProfiles.associateBy { it.id }
                    delete()
                    val remaining = getAllProfiles()
                    val byId = remaining.associateBy { it.id }
                    before.removeAll(byId.keys)
                    if (cur.policyGroupsEnabled) {
                        checkOverrideNodeRemoval(cur.overrideJson, before)
                    }
                    if (before.isNotEmpty() && remaining.isEmpty() && cur.outboundMode != OutboundMode.DIRECT) {
                        if (CoreBridge.isRunning()) throw NodeRemovalBlocked.Active()
                    }
                    val groups = getAllGroups().mapTo(linkedSetOf()) { it.id }
                    val remembered = cur.lastProfileByGroup.filter { (gid, pid) ->
                        gid in groups && byId[pid]?.groupId == gid
                    }
                    val preferred = cur.selectedGroupId.takeIf { it in groups } ?: groups.firstOrNull() ?: -1L
                    val selected = byId[cur.selectedProfileId]
                        ?: pickDefaultProfile(remaining.filter { it.groupId == preferred }, remembered[preferred])
                        ?: remaining.firstOrNull()
                    val groupId = selected?.groupId ?: preferred
                    val nextSettings = cur.copy(
                        selectedProfileId = selected?.id ?: -1L,
                        selectedGroupId = groupId,
                        lastProfileByGroup = if (selected == null) remembered else remembered + (groupId to selected.id),
                        expandedProfileGroupIds = cur.expandedProfileGroupIds.intersect(groups),
                    )
                    repairDanglingNodePolicySelections(nextSettings.selectedProfileId, groupId)
                    val affectsRuntime = if (before.isEmpty() || cur.outboundMode == OutboundMode.DIRECT) {
                        false
                    } else if (cur.selectedProfileId in before || cur.policyGroupsEnabled) {
                        true
                    } else {
                        val activeGroupBefore = activeBefore?.groupId?.takeIf { it > 0L } ?: cur.selectedGroupId
                        val (effRules, effFinal) = effectiveRoutingForGroup(
                            subGroupId = activeGroupBefore,
                            policyMode = false,
                            globalProfileId = cur.activeRoutingProfileId,
                        )
                        nodeRemovalAffectsActiveRuntime(
                            removedIds = before,
                            settings = cur,
                            activeConfig = activeBefore?.let(::decodeConfig),
                            effectiveRules = effRules,
                            defaultFinalOutbound = effFinal,
                            hasChainedOutbound = { id ->
                                val cfg = beforeById[id]?.let(::decodeConfig)
                                cfg != null && (cfg.protocol == ProxyProtocol.CHAIN || cfg.detourRef.isNotBlank())
                            },
                        )
                    }
                    if (affectsRuntime && CoreBridge.isRunning()) {
                        validateCandidateConfig(appContext, nextSettings, verifyPolicy = true).getOrThrow()
                    }
                    checkChange(nextSettings, before.size)
                    nextSettings to affectsRuntime
                }
                if (next != cur) publish(next)
                needsReload
            }
        }
    }

    /**
     * Repairs any selector policy group whose persisted selection explicitly points at a deleted
     * or excluded `node:<id>` by choosing a replacement node that actually belongs to THAT group's
     * member scope (explicit node refs, sourceGroupIds, includeAllNodes, excludeRegex). Explicit
     * `direct`, `block`, `pg:*` auto groups, and still-valid node refs are left untouched.
     */
    private suspend fun repairDanglingNodePolicySelections(
        fallbackProfileId: Long,
        activeGroupId: Long = -1L,
    ) {
        val allProfiles = db.profileDao().getAll()
        if (allProfiles.isEmpty()) return
        val resolvedActiveGroupId = if (activeGroupId > 0L) activeGroupId else settings.current().selectedGroupId
        val overrideJson = settings.current().overrideJson
        val profilesById = allProfiles.associateBy { it.id }
        val nodeRefRegex = Regex(""""node:(\d+)"""")
        val groupIdRegex = Regex("""-?\d+""")
        db.policyGroupDao().getAll().forEach { entity ->
            if (!entity.type.equals("selector", ignoreCase = true)) return@forEach
            val sel = entity.selected.trim()
            val refId = when {
                sel.startsWith("node:") -> sel.removePrefix("node:").toLongOrNull()
                sel.startsWith("node_") -> sel.removePrefix("node_").toLongOrNull()
                else -> null
            } ?: return@forEach

            val eligibleIds = LinkedHashSet<Long>()
            injectedNodeIds(overrideJson, entity.tag, entity.type).filterTo(eligibleIds) { it in profilesById }
            nodeRefRegex.findAll(entity.memberRefsJson).forEach { m ->
                m.groupValues[1].toLongOrNull()?.takeIf { it > 0L && it in profilesById }?.let(eligibleIds::add)
            }
            val rawSourceIds = groupIdRegex.findAll(entity.sourceGroupIdsJson)
                .mapNotNull { it.value.toLongOrNull() }
                .toList()
            if (entity.includeAllNodes || rawSourceIds.isNotEmpty()) {
                val allowedGroups = HashSet<Long>()
                for (gid in rawSourceIds) {
                    if (gid == -1L) {
                        if (resolvedActiveGroupId > 0L) allowedGroups.add(resolvedActiveGroupId)
                    } else if (gid > 0L) {
                        allowedGroups.add(gid)
                    }
                }
                val includeRe = entity.includeRegex.trim().takeIf { it.isNotEmpty() }
                    ?.let { runCatching { Regex(it) }.getOrNull() }
                val excludeRe = entity.excludeRegex.trim().takeIf { it.isNotEmpty() }
                    ?.let { runCatching { Regex(it) }.getOrNull() }
                for (p in allProfiles) {
                    if (allowedGroups.isNotEmpty() && p.groupId !in allowedGroups) continue
                    val matchName = if (entity.originGroupId > 0L) {
                        decodeConfig(p).sourceName.ifBlank { p.name }
                    } else {
                        p.name
                    }
                    if (includeRe != null && !includeRe.containsMatchIn(matchName)) continue
                    if (excludeRe != null && excludeRe.containsMatchIn(matchName)) continue
                    eligibleIds.add(p.id)
                }
            }

            if (refId in eligibleIds) return@forEach
            val replacementId = if (fallbackProfileId > 0L && fallbackProfileId in eligibleIds) {
                fallbackProfileId
            } else {
                eligibleIds.firstOrNull()
            } ?: return@forEach
            db.policyGroupDao().update(entity.copy(selected = "node:$replacementId"))
        }
    }

    suspend fun importFromText(rawText: String, targetGroupId: Long, fallbackName: String = "Imported"): Int =
        withContext(Dispatchers.IO) {
            val parsed = SubscriptionParser.parseContent(rawText, fallbackName)
            if (parsed.isEmpty()) return@withContext 0
            val targetGroup = if (targetGroupId > 0L) db.groupDao().getById(targetGroupId) else null
            // Avoid injecting manual nodes into a subscription group (where next sync would wipe them)
            val effectiveGroupId = when {
                targetGroup != null && targetGroup.groupType == GroupType.MANUAL -> targetGroup.id
                else -> db.groupDao().getAll()
                    .firstOrNull { it.groupType == GroupType.MANUAL }?.id
                    ?: createManualGroup("Default")
            }
            insertParsedProxies(parsed, effectiveGroupId)
        }

    private suspend fun insertParsedProxies(parsed: List<ParsedProxy>, groupId: Long): Int {
        val ids = db.withTransaction { appendNodes(parsed, groupId) }
        selectFirstIfNeeded(groupId)
        return ids.size
    }

    internal suspend fun appendNodes(
        parsed: List<ParsedProxy>,
        groupId: Long,
        structured: List<ParsedFullProxyDto> = emptyList(),
    ): List<Long> {
        val offset = db.profileDao().nextOrderIndex(groupId)
        val now = System.currentTimeMillis()
        val entities = parsed.mapIndexed { idx, p ->
            ProxyProfileEntity(
                groupId = groupId,
                name = p.name,
                protocol = p.config.protocol.name,
                server = p.config.server,
                serverPort = p.config.serverPort,
                configJson = encodeConfig(p.config),
                orderIndex = offset + idx,
                createdAtMs = now + idx,
            )
        }
        val ids = db.profileDao().insertAll(entities)
        structured.forEachIndexed { index, node ->
            val ref = node.localDetourRef(ids)
            if (ref.isNotEmpty()) {
                val bound = encodeConfig(node.config.copy(detourRef = ref))
                db.profileDao().update(entities[index].copy(id = ids[index], configJson = bound))
            }
        }
        return ids
    }

    private suspend fun selectFirstIfNeeded(groupId: Long) {
        val cur = settings.current()
        if (cur.selectedProfileId > 0L) return
        val inserted = db.profileDao().getByGroup(groupId)
        val chosenId = pickDefaultProfile(inserted, cur.lastProfileByGroup[groupId])?.id
            ?: inserted.firstOrNull()?.id ?: return
        settings.update {
            if (it.selectedProfileId > 0L) it else it.copy(
                selectedProfileId = chosenId,
                selectedGroupId = groupId,
                lastProfileByGroup = it.lastProfileByGroup + (groupId to chosenId),
            )
        }
    }

    suspend fun createManualGroup(name: String): Long = withContext(Dispatchers.IO) {
        val count = db.groupDao().count()
        val id = db.groupDao().insert(
            ProxyGroupEntity(
                name = name.ifBlank { "Group ${count + 1}" },
                type = GroupType.MANUAL.name,
                orderIndex = count,
            ),
        )
        settings.update { it.copy(selectedGroupId = id) }
        id
    }

    private data class FetchedSubscription(
        val body: String,
        val profileTitleHeader: String?,
        val contentDispositionHeader: String?,
        val userInfoHeader: String?,
        val parsed: List<ParsedProxy>,
    )

    private fun looksLikeFullConfig(raw: String): Boolean {
        val trimmed = raw.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmed.startsWith("{")) {
            if (SubscriptionParser.isRoutingOnlySingBoxJson(trimmed) ||
                SubscriptionParser.isRejectedOnlySingBoxJson(trimmed)
            ) return false
            return trimmed.contains("\"outbounds\"") || trimmed.contains("\"endpoints\"")
        }
        return trimmed.contains("proxy-groups:") ||
            trimmed.contains("proxy-providers:") ||
            trimmed.contains("proxies:")
    }

    private fun normalizeImportMode(raw: String?): String =
        if (raw.equals("FULL_CONFIG", ignoreCase = true)) "FULL_CONFIG" else "NODES_ONLY"

    data class FullImportSummary(
        val groupId: Long,
        val groupName: String,
        val nodeCount: Int,
        val groupCount: Int,
        val ruleCount: Int,
        val warnings: List<String> = emptyList(),
        val activeChainOrDetourAffected: Boolean = false,
        val profileIdRemap: Map<Long, Long> = emptyMap(),
    )

    // Validate the incoming group and any active cross-subscription dependency
    // before Room commits replacement rows, policies and remapped references.
    private suspend fun validateSubscriptionCandidate(
        groupId: Long,
        remap: Map<Long, Long>,
        checkDependencies: Boolean,
    ) {
        val current = settings.current()
        val profiles = db.profileDao().getByGroup(groupId)
        val active = if (current.selectedProfileId > 0 && current.selectedProfileId !in remap) {
            db.profileDao().getById(current.selectedProfileId)
        } else {
            null
        }
        val incoming = pickDefaultProfile(profiles, remap[current.selectedProfileId])
        for (candidate in subscriptionCandidates(current, groupId, incoming, active, checkDependencies, remap)) {
            validateCandidateConfig(
                appContext,
                candidate,
                requireNodeForPreview = true,
                verifyPolicy = true,
                allowMissingOverrideNodes = true,
            ).getOrElse { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                val reason = CoreBridge.subscriptionValidationReason(err)
                error("Invalid subscription configuration ($reason). Existing profiles preserved.")
            }
        }
    }

    private suspend fun hasSubscriptionPolicies(groupId: Long): Boolean =
        db.groupDao().getById(groupId)?.let { it.hostsJson.isNotBlank() || it.finalOutbound.isNotBlank() } == true ||
            db.policyGroupDao().getByOriginGroup(groupId).isNotEmpty() ||
            db.routingRuleDao().getByOriginGroup(groupId).isNotEmpty()

    private suspend fun applyFullSubscriptionBody(
        group: ProxyGroupEntity,
        rawBody: String,
        proxyPort: Int = 0,
        userAgent: String = "",
        prevSelectedEntity: ProxyProfileEntity? = null,
        prevSelectedWasInThisGroup: Boolean = false,
        isRefresh: Boolean = false,
        verifyBeforeWrite: (suspend (Long, Int) -> Unit)? = null,
        prepared: Result<com.hacrubin.hacbox.data.model.FullSubscriptionBundleDto>? = null,
        beforeChange: suspend () -> Unit = {},
    ): FullImportSummary? {
        var groupId = group.id
        require(groupId > 0 || (groupId == 0L && !isRefresh))

        // A different User-Agent may receive just a node list. Preserve the old
        // policy document when a refresh unexpectedly changes format.
        suspend fun checkPolicyFallback() {
            if (!isRefresh) return
            check(!hasSubscriptionPolicies(groupId)) { "Subscription returned nodes without policies. Existing configuration preserved." }
        }

        val rawBundle = (prepared ?: CoreBridge.parseFullSubscription(rawBody, proxyPort, userAgent)).getOrElse { err ->
            if (isNonFullConfigFormatError(err)) {
                checkPolicyFallback()
                return null
            }
            throw IllegalStateException(err.message ?: "Full subscription validation failed", err)
        }
        if (isRefresh) verifyBeforeWrite?.invoke(groupId, 0)
        if (!rawBundle.hasFullConfig) checkPolicyFallback()
        val existingProfiles = if (isRefresh) db.profileDao().getByGroup(groupId) else emptyList()
        val bundle = rawBundle
        if (isRefresh && existingProfiles.isNotEmpty() && bundle.proxies.isEmpty()) {
            throw IllegalStateException("Subscription refresh yielded no valid proxy nodes; existing nodes preserved")
        }
        if (bundle.proxies.isEmpty() && bundle.policyGroups.isEmpty()) return null
        if (bundle.dependencyError.isNotBlank()) {
            throw IllegalStateException(bundle.dependencyError)
        }
        if (!bundle.validatedByCore) {
            validateBundleDependencies(bundle.proxies, bundle.policyGroups)?.let { reason ->
                throw IllegalStateException(reason)
            }
        }
        if (isRefresh && existingProfiles.isNotEmpty()) {
            val existingPGs = db.policyGroupDao().getByOriginGroup(groupId).map(::decodePolicyGroup)
            validateRefreshDetourStability(existingProfiles, bundle.proxies, bundle.policyGroups, existingPGs)?.let { reason ->
                throw IllegalStateException(reason)
            }
        }

        var activeChainOrDetourAffected = false
        var insertedNodes = 0
        var insertedGroups = 0
        var insertedRules = 0
        var finalProfileIdMap: Map<Long, Long> = emptyMap()
        replaceSubscriptionProfiles {
            beforeChange()
            // Keep the new group invisible until its profiles, policies and rules commit together.
            if (groupId == 0L) {
                groupId = db.groupDao().insert(group.copy(importMode = "FULL_CONFIG"))
            }
            val oldGroupProfiles = db.profileDao().getByGroup(groupId)
            val oldGroupIdSet = oldGroupProfiles.mapTo(HashSet()) { it.id }
            val prevSelectedByTag = db.policyGroupDao().getByOriginGroup(groupId).associate { it.tag to it.selected }

            db.profileDao().deleteByGroup(groupId)
            val now = System.currentTimeMillis()
            val entities = bundle.proxies.mapIndexed { idx, p ->
                val rawCfg = p.config
                val cfg = if (p.providerName.isNotBlank() && rawCfg.sourceProvider.isBlank()) {
                    rawCfg.copy(sourceProvider = p.providerName, sourceName = rawCfg.sourceName.ifBlank { p.name })
                } else {
                    rawCfg
                }
                ProxyProfileEntity(
                    groupId = groupId,
                    name = p.name.ifBlank { cfg.server.ifBlank { "Node ${idx + 1}" } },
                    protocol = cfg.protocol.name,
                    server = cfg.server,
                    serverPort = cfg.serverPort,
                    configJson = encodeConfig(cfg),
                    orderIndex = idx,
                    createdAtMs = now + idx,
                )
            }
            if (entities.isNotEmpty()) {
                db.profileDao().insertAll(entities)
            }
            val updatedProfiles = db.profileDao().getByGroup(groupId)
            insertedNodes = updatedProfiles.size
            val nameToId = LinkedHashMap<String, Long>(updatedProfiles.size)
            updatedProfiles.forEach { ap -> nameToId.putIfAbsent(ap.name, ap.id) }
            val groupTags = bundle.policyGroups.mapTo(HashSet()) { it.tag }

            // Resolve dialer-proxy / detour names to canonical node:<id> or pg:<tag> refs
            bundle.proxies.forEachIndexed { idx, bp ->
                val rawDetour = bp.dialerProxyName.trim()
                if (rawDetour.isEmpty() || idx >= updatedProfiles.size) return@forEachIndexed
                val resolvedByIdx = bp.dialerProxyIndex?.let { updatedProfiles.getOrNull(it)?.id }
                    ?.takeIf { it > 0L }?.let { "node:$it" }
                val ref = resolvedByIdx ?: normalizeImportedTargetRef(rawDetour, groupTags, nameToId)
                if (ref == "block") throw InvalidGroupDependency()
                if (ref != "proxy" && ref != "direct") {
                    val prof = updatedProfiles[idx]
                    val cfg = decodeConfig(prof).copy(detourRef = ref)
                    db.profileDao().update(prof.copy(configJson = encodeConfig(cfg)))
                }
            }

            val profileIdMap = buildProfileIdRemap(oldGroupProfiles, updatedProfiles)
            finalProfileIdMap = profileIdMap
            if (profileIdMap.isNotEmpty()) {
                remapNodeReferencesLocked(profileIdMap)
            }
            if (prevSelectedEntity != null && !prevSelectedWasInThisGroup) {
                val cfg = decodeConfig(prevSelectedEntity)
                val refs = buildList {
                    addAll(cfg.chainHops)
                    if (cfg.detourRef.isNotBlank()) add(cfg.detourRef)
                }
                activeChainOrDetourAffected = refs.any { ref ->
                    val pid = ref.trim().takeIf { it.startsWith("node:") }
                        ?.removePrefix("node:")?.toLongOrNull()
                    pid != null && pid in oldGroupIdSet
                }
            }

            val curOverrideSettings = settings.current()
            val stagedOverride = remapOverrideJson(curOverrideSettings.overrideJson, profileIdMap)
            val liveIds = db.profileDao().getAll().mapTo(HashSet()) { it.id }
            fun remapPrevSelected(raw: String): String {
                val t = raw.trim()
                val oldId = when {
                    t.startsWith("node:") -> t.removePrefix("node:").toLongOrNull()
                    t.startsWith("node_") -> t.removePrefix("node_").toLongOrNull()
                    else -> return t
                } ?: return t
                val newId = profileIdMap[oldId] ?: oldId.takeIf { it !in oldGroupIdSet && it in liveIds } ?: return ""
                return "node:$newId"
            }

            db.policyGroupDao().deleteByOriginGroup(groupId)
            val pgEntities = bundle.policyGroups.mapIndexed { idx, pg ->
                val explicitCount = (pg.members.size - pg.providerMemberIndices.size).coerceAtLeast(0)
                val refs = LinkedHashSet<String>(pg.members.size)
                pg.members.take(explicitCount).forEach { m ->
                    val r = normalizeImportedTargetRef(m, groupTags, nameToId)
                    if (r.isNotEmpty()) refs.add(r)
                }
                // Concrete provider-expanded nodes bind directly by profile ID so node names
                // matching built-in actions ("Direct", "pass") or other groups ("Other") never hijack scope.
                pg.providerMemberIndices.forEach { proxyIdx ->
                    val prof = updatedProfiles.getOrNull(proxyIdx)
                    if (prof != null && prof.id > 0L) {
                        refs.add("node:${prof.id}")
                    }
                }
                val refList = refs.toList()
                val srcIds = if (pg.includeAllNodes) listOf(groupId) else emptyList()
                val rawPrevSel = prevSelectedByTag[pg.tag]?.trim().orEmpty()
                val prevWasNodeRef = rawPrevSel.startsWith("node:") || rawPrevSel.startsWith("node_")
                val prevSel = if (rawPrevSel.isNotEmpty()) remapPrevSelected(rawPrevSel) else ""
                val explicitMatch = refList.any { ref ->
                    ref.equals(prevSel, ignoreCase = true) ||
                        (ref.startsWith("pg:") && ref.removePrefix("pg:") == prevSel) ||
                        (prevSel.startsWith("pg:") && prevSel.removePrefix("pg:") == ref)
                }
                val keepSel = when {
                    !isRefresh -> pg.initialSelection(refList)
                    prevSel.isBlank() -> ""
                    explicitMatch -> prevSel
                    prevSel.startsWith("node:") && prevSel.substring(5).toLongOrNull()?.let {
                        it in liveIds && it in injectedNodeIds(stagedOverride, pg.tag, pg.type)
                    } == true -> prevSel
                    pg.includeAllNodes && prevSel.startsWith("node:") -> {
                        val pid = prevSel.removePrefix("node:").toLongOrNull()
                        val matched = if (pid != null) updatedProfiles.firstOrNull { it.id == pid } else null
                        val dynamicMatch = when {
                            matched == null -> false
                            bundle.validatedByCore -> matched.name in pg.matchedDynamicNodes
                            else -> {
                                val rawName = decodeConfig(matched).sourceName.trim().ifEmpty { matched.name }
                                matchesGroupFilters(rawName, pg.includeRegex, pg.excludeRegex)
                            }
                        }
                        if (dynamicMatch) prevSel else ""
                    }
                    else -> ""
                }
                val finalSel = if (keepSel.isEmpty() && prevWasNodeRef && pg.type.equals("selector", ignoreCase = true)) {
                    val explicitFirstNode = refList.firstOrNull { it.startsWith("node:") }
                    val dynamicFirstNode = if (pg.includeAllNodes) {
                        updatedProfiles.firstOrNull { cand ->
                            if (bundle.validatedByCore) {
                                cand.name in pg.matchedDynamicNodes
                            } else {
                                val rawName = decodeConfig(cand).sourceName.trim().ifEmpty { cand.name }
                                matchesGroupFilters(rawName, pg.includeRegex, pg.excludeRegex)
                            }
                        }?.let { "node:${it.id}" }
                    } else {
                        null
                    }
                    explicitFirstNode ?: dynamicFirstNode ?: rawPrevSel
                } else {
                    keepSel
                }
                encodePolicyGroup(
                    com.hacrubin.hacbox.data.model.PolicyGroupDto(
                        tag = pg.tag,
                        type = pg.type,
                        selected = finalSel,
                        memberRefs = refList,
                        sourceGroupIds = srcIds,
                        includeAllNodes = pg.includeAllNodes,
                        includeRegex = pg.includeRegex,
                        excludeRegex = pg.excludeRegex,
                        url = pg.url,
                        intervalSec = if (pg.intervalSec > 0) pg.intervalSec else 600,
                        toleranceMs = if (pg.toleranceMs > 0) pg.toleranceMs else 50,
                        idleTimeoutSec = 1800,
                        hidden = pg.hidden,
                        orderIndex = idx,
                        originGroupId = groupId,
                    ),
                )
            }
            if (pgEntities.isNotEmpty()) {
                db.policyGroupDao().insertAll(pgEntities)
            }
            insertedGroups = pgEntities.size

            val previousRules = db.routingRuleDao().getByOriginGroup(groupId)
            val incomingRules = bundle.rules.mapIndexed { idx, r ->
                val target = normalizeImportedTargetRef(r.outbound, groupTags, nameToId)
                RoutingRuleEntity(
                    name = r.name.ifBlank { "Rule ${idx + 1}" },
                    enabled = r.enabled,
                    orderIndex = idx,
                    domains = r.domains,
                    domainSuffixes = r.domainSuffixes,
                    domainKeywords = r.domainKeywords,
                    ipCidrs = r.ipCidrs,
                    ports = r.ports,
                    packages = r.packages,
                    network = r.network,
                    outbound = target,
                    ruleSets = r.ruleSets,
                    originGroupId = groupId,
                    profileId = com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID,
                )
            }
            db.routingRuleDao().deleteImportedByOriginGroup(groupId)
            mergeSubscriptionRules(previousRules, incomingRules).forEach { row ->
                if (row.id > 0L) db.routingRuleDao().update(row) else db.routingRuleDao().insert(row)
            }
            insertedRules = bundle.rules.size

            val hostsJson = if (bundle.hosts.isNotEmpty()) {
                runCatching { json.encodeToString(bundle.hosts) }.getOrDefault("")
            } else {
                ""
            }
            val finalOutbound = normalizeImportedTargetRef(bundle.finalOutbound, groupTags, nameToId, isFinal = true)
            val latest = checkNotNull(db.groupDao().getById(groupId))
            db.groupDao().update(latest.copy(importMode = "FULL_CONFIG", hostsJson = hostsJson, finalOutbound = finalOutbound))
            if (isRefresh || group.groupType == GroupType.SUBSCRIPTION && verifyBeforeWrite != null) {
                validateSubscriptionCandidate(groupId, finalProfileIdMap, activeChainOrDetourAffected)
            }
            verifyBeforeWrite?.invoke(groupId, insertedNodes)
            finalProfileIdMap
        }
        publishOverrideRemap(finalProfileIdMap)
        return FullImportSummary(
            groupId = groupId,
            groupName = group.name,
            nodeCount = insertedNodes,
            groupCount = insertedGroups,
            ruleCount = insertedRules,
            warnings = bundle.warnings,
            activeChainOrDetourAffected = activeChainOrDetourAffected,
            profileIdRemap = finalProfileIdMap,
        )
    }

    suspend fun importRawFullConfig(
        name: String,
        rawContent: String,
        importMode: String = "FULL_CONFIG",
        targetGroupId: Long = 0L,
    ): Result<FullImportSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val content = SubscriptionParser.unwrapSubscription(rawContent)
            require(content.isNotBlank()) { "Config content is empty" }
            val count = db.groupDao().count()
            val resolvedName = name.trim().ifBlank { "Config ${count + 1}" }
            val newGroup = ProxyGroupEntity(
                name = resolvedName,
                type = GroupType.MANUAL.name,
                lastUpdatedMs = System.currentTimeMillis(),
                orderIndex = count,
            )
            // Only a new group can own an imported policy document. Appending to an
            // existing group must preserve its nodes, rules and subscription settings.
            val full = targetGroupId <= 0 && normalizeImportMode(importMode) == "FULL_CONFIG"
            if (full && CoreBridge.hasSubscriptionPolicies(content)) {
                val proxyPort = if (CoreBridge.isRunning()) settings.current().mixedPort.coerceIn(1024, 65535) else 0
                val summary = checkNotNull(
                    applyFullSubscriptionBody(
                        group = newGroup,
                        rawBody = content,
                        proxyPort = proxyPort,
                        userAgent = DEFAULT_SUBSCRIPTION_UA,
                    ),
                ) { "No supported proxy nodes or policy groups found" }
                selectFirstIfNeeded(summary.groupId)
                return@runCatching summary
            }

            val structured = try {
                CoreBridge.parseGroupNodes(content)
            } catch (e: Exception) {
                when (e.message) {
                    "ambiguous upstream proxy in file",
                    "upstream proxy cycle in file",
                    "node-only import requires all upstream proxies in the file" -> throw InvalidGroupDependency()
                    else -> throw e
                }
            }
            val parsed = structured.map { ParsedProxy(it.name, it.config) }
                .ifEmpty { SubscriptionParser.parseContent(content, resolvedName, nodesOnly = true) }
            require(parsed.isNotEmpty()) { "No supported proxy nodes or config found" }
            val summary = db.withTransaction {
                val group = if (targetGroupId > 0) {
                    checkNotNull(db.groupDao().getById(targetGroupId)) { "Target group no longer exists" }
                } else {
                    newGroup.copy(id = db.groupDao().insert(newGroup))
                }
                val inserted = appendNodes(parsed, group.id, structured)
                FullImportSummary(group.id, group.name, inserted.size, 0, 0)
            }
            selectFirstIfNeeded(summary.groupId)
            summary
        }
    }

    private suspend fun fetchSubscriptionWithFallback(
        url: String,
        preferredUserAgent: String,
        fallbackTitle: String,
        allowFullConfig: Boolean = false,
        requirePolicies: Boolean = false,
    ): FetchedSubscription {
        val cleanedPreferred = normalizeStoredUserAgent(preferredUserAgent)
        val primaryUa = cleanedPreferred.ifBlank { DEFAULT_SUBSCRIPTION_UA }
        val userAgents = linkedSetOf(
            primaryUa,
            DEFAULT_SUBSCRIPTION_UA,
            FALLBACK_CLASH_UA,
            FALLBACK_NEKOBOX_UA,
            FALLBACK_SINGBOX_UA,
            FALLBACK_V2RAYN_UA,
        ).toList()

        fun attemptWithClient(client: OkHttpClient): Result<FetchedSubscription> {
            val parsedHttpUrl = url.toHttpUrlOrNull()
            val hasBasicAuth = parsedHttpUrl != null &&
                (parsedHttpUrl.username.isNotEmpty() || parsedHttpUrl.password.isNotEmpty())
            val effectiveClient = if (hasBasicAuth) {
                val origScheme = parsedHttpUrl.scheme
                val origHost = parsedHttpUrl.host
                val origPort = parsedHttpUrl.port
                val authHeader = Credentials.basic(parsedHttpUrl.username, parsedHttpUrl.password, Charsets.UTF_8)
                client.newBuilder()
                    .addNetworkInterceptor { chain ->
                        val r = chain.request()
                        val sameOrigin = r.url.scheme.equals(origScheme, ignoreCase = true) &&
                            r.url.host.equals(origHost, ignoreCase = true) &&
                            r.url.port == origPort
                        if (sameOrigin && r.header("Authorization") == null) {
                            chain.proceed(r.newBuilder().header("Authorization", authHeader).build())
                        } else {
                            chain.proceed(r)
                        }
                    }
                    .build()
            } else {
                client
            }
            val cleanWireUrl = if (hasBasicAuth) {
                parsedHttpUrl.newBuilder().username("").password("").build().toString()
            } else {
                url
            }
            var lastError: Throwable? = null
            for (ua in userAgents) {
                try {
                    val req = Request.Builder()
                        .url(cleanWireUrl)
                        .header("User-Agent", ua)
                        .build()
                    effectiveClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            lastError = IllegalStateException("HTTP ${resp.code}: ${resp.message}")
                            return@use
                        }
                        val respBody = resp.body ?: run {
                            lastError = IllegalStateException("Empty subscription response")
                            return@use
                        }
                        val contentLen = respBody.contentLength()
                        if (contentLen > MAX_SUBSCRIPTION_BYTES) {
                            lastError = IllegalStateException("Subscription payload exceeds 16 MB safety limit")
                            return@use
                        }
                        val source = respBody.source()
                        if (source.request(MAX_SUBSCRIPTION_BYTES + 1L)) {
                            lastError = IllegalStateException("Subscription payload exceeds 16 MB safety limit")
                            return@use
                        }
                        val body = SubscriptionParser.unwrapSubscription(respBody.string())
                        if (requirePolicies && !CoreBridge.hasSubscriptionPolicies(body)) {
                            lastError = IllegalStateException("Subscription returned nodes without policies. Existing configuration preserved.")
                            return@use
                        }
                        val titleHeader = resp.header("profile-title") ?: resp.header("Profile-Title")
                        val cdHeader = resp.header("Content-Disposition") ?: resp.header("content-disposition")
                        val uiHeader = resp.header("Subscription-Userinfo") ?: resp.header("subscription-userinfo")
                        val resolvedTitle = fallbackTitle.ifBlank {
                            SubscriptionParser.extractSubscriptionTitle(url, titleHeader, cdHeader) ?: "Imported"
                        }
                        // Always reject routing-only sing-box JSON skeletons during network subscription fetch
                        // (both NODES_ONLY and FULL_CONFIG) so fallback User-Agents run instead of saving CUSTOM.
                        val parsed = SubscriptionParser.parseContent(body, resolvedTitle, nodesOnly = true)
                        val mayHaveProviders = allowFullConfig && "proxy-providers:" in body
                        val requiresFullParser = parsed.isEmpty() && allowFullConfig && looksLikeFullConfig(body)
                        if (!requiresFullParser && !mayHaveProviders && parsed.none { SubscriptionCompat.canSelect(it.config) }) {
                            lastError = IllegalStateException("No supported proxy nodes found in subscription response")
                            return@use
                        }
                        return Result.success(
                            FetchedSubscription(
                                body = body,
                                profileTitleHeader = titleHeader,
                                contentDispositionHeader = cdHeader,
                                userInfoHeader = uiHeader,
                                parsed = parsed,
                            ),
                        )
                    }
                } catch (ioe: IOException) {
                    // Transport/DNS/connect timeouts won't be fixed by rotating User-Agent; fail fast
                    // so proxy <-> direct fallback runs immediately instead of stalling across 6 UAs.
                    lastError = ioe
                    break
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            return Result.failure(lastError ?: IllegalStateException("Failed to fetch subscription"))
        }

        val cur = settings.current()
        val proxyPort = if (CoreBridge.isRunning() && cur.outboundMode != OutboundMode.DIRECT) {
            cur.mixedPort.coerceIn(1024, 65535)
        } else {
            0
        }
        if (proxyPort > 0) {
            val viaProxy = attemptWithClient(subscriptionHttpClient(proxyPort))
            if (viaProxy.isSuccess) return viaProxy.getOrThrow()
            val direct = attemptWithClient(httpClient)
            if (direct.isSuccess) return direct.getOrThrow()
            throw direct.exceptionOrNull() ?: viaProxy.exceptionOrNull()
                ?: IllegalStateException("Failed to fetch subscription")
        }
        return attemptWithClient(httpClient).getOrThrow()
    }

    /**
     * Fetches a subscription URL first (so failed URLs never leave empty zombie groups behind),
     * auto-derives the group title from HTTP headers/URL when [name] is blank, inserts the
     * subscription group + nodes (and scoped policy groups/rules/hosts in `FULL_CONFIG` mode),
     * and activates it only if no outbound was selected yet.
     */
    suspend fun createAndFetchSubscriptionDetailed(
        name: String,
        url: String,
        importMode: String = "NODES_ONLY",
        autoUpdate: Boolean = false,
        autoUpdateIntervalHours: Int = 24,
        userAgent: String = "",
        beforeChange: suspend () -> Unit = {},
        beforeCommit: (Long, Int) -> Unit = { _, _ -> },
    ): Result<Pair<String, Int>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val rawUrl = url.trim()
                val cleanUrl = SubscriptionParser.extractSingleSubscriptionUrl(rawUrl) ?: rawUrl
                require(cleanUrl.isNotBlank()) { "Subscription URL is empty" }
                val mode = normalizeImportMode(importMode)
                val cleanUa = normalizeStoredUserAgent(userAgent)
                val clampedHours = autoUpdateIntervalHours.coerceIn(1, 720)
                val fetched = fetchSubscriptionWithFallback(
                    url = cleanUrl,
                    preferredUserAgent = cleanUa.ifBlank { DEFAULT_SUBSCRIPTION_UA },
                    fallbackTitle = name.trim(),
                    allowFullConfig = mode == "FULL_CONFIG",
                )
                val count = db.groupDao().count()
                val resolvedName = name.trim().ifBlank {
                    SubscriptionParser.extractSubscriptionTitle(
                        url = cleanUrl,
                        profileTitleHeader = fetched.profileTitleHeader,
                        contentDispositionHeader = fetched.contentDispositionHeader,
                    ) ?: "Subscription ${count + 1}"
                }
                val userInfo = SubscriptionParser.parseUserInfoHeader(fetched.userInfoHeader)
                val group = ProxyGroupEntity(
                    name = resolvedName,
                    type = GroupType.SUBSCRIPTION.name,
                    subscriptionUrl = cleanUrl,
                    userAgent = cleanUa,
                    uploadBytes = userInfo.uploadBytes,
                    downloadBytes = userInfo.downloadBytes,
                    totalBytes = userInfo.totalBytes,
                    expireTimestampMs = userInfo.expireTimestampMs,
                    lastUpdatedMs = System.currentTimeMillis(),
                    orderIndex = count,
                    autoUpdate = autoUpdate,
                    autoUpdateIntervalHours = clampedHours,
                    importMode = mode,
                )
                val prepared = if (mode == "FULL_CONFIG") CoreBridge.parseFullSubscription(
                    fetched.body, if (CoreBridge.isRunning()) settings.current().mixedPort else 0,
                    cleanUa.ifBlank { DEFAULT_SUBSCRIPTION_UA },
                ) else null
                configurationMutex.withLock {
                    val summary = if (prepared == null) null else applyFullSubscriptionBody(
                        group = group, rawBody = fetched.body, prepared = prepared,
                        beforeChange = beforeChange, verifyBeforeWrite = { id, count -> beforeCommit(id, count) },
                    )
                    if (summary != null) {
                        selectFirstIfNeeded(summary.groupId)
                        resolvedName to summary.nodeCount
                    } else {
                        require(fetched.parsed.isNotEmpty())
                        val id = db.withTransaction {
                            beforeChange()
                            val newId = db.groupDao().insert(group)
                            appendNodes(fetched.parsed, newId)
                            validateSubscriptionCandidate(newId, emptyMap(), false)
                            beforeCommit(newId, fetched.parsed.size)
                            newId
                        }
                        selectFirstIfNeeded(id)
                        resolvedName to fetched.parsed.size
                    }
                }
            }
        }

    suspend fun createAndFetchSubscription(name: String, url: String): Result<Int> =
        createAndFetchSubscriptionDetailed(name, url).map { it.second }

    data class RefreshOutcome(
        val nodeCount: Int,
        val activeOutboundChanged: Boolean,
    )

    suspend fun refreshSubscription(group: ProxyGroupEntity): Result<Int> =
        refreshSubscriptionDetailed(group).map { it.nodeCount }

    suspend fun refreshSubscriptionDetailed(
        group: ProxyGroupEntity,
        beforeCommit: () -> Unit = {},
        beforeChange: suspend () -> Unit = {},
    ): Result<RefreshOutcome> =
        withContext(Dispatchers.IO) {
            if (!inFlightRefreshIds.add(group.id)) {
                return@withContext Result.failure(IllegalStateException("Subscription is already refreshing"))
            }
            _refreshingGroupIds.update { it + group.id }
            try {
                runCatching {
                    val currentGroup = db.groupDao().getById(group.id)
                        ?: error("Subscription group not found")
                    val subUrl = currentGroup.subscriptionUrl.trim()
                    require(subUrl.isNotBlank()) { "Subscription URL is empty" }
                    val reqUa = normalizeStoredUserAgent(currentGroup.userAgent)
                    val reqMode = normalizeImportMode(currentGroup.importMode)
                    val isFullMode = reqMode == "FULL_CONFIG"
                    val fetched = fetchSubscriptionWithFallback(
                        url = subUrl,
                        preferredUserAgent = reqUa,
                        fallbackTitle = currentGroup.name,
                        allowFullConfig = isFullMode,
                        requirePolicies = isFullMode && hasSubscriptionPolicies(currentGroup.id),
                    )
                    // Remote providers may perform further network requests. Resolve them before taking configurationMutex.
                    val previous = if (isFullMode) db.profileDao().getByGroup(currentGroup.id) else emptyList()
                    val prepared = if (isFullMode) CoreBridge.parseFullSubscription(
                        fetched.body, if (CoreBridge.isRunning()) settings.current().mixedPort else 0,
                        reqUa.ifBlank { DEFAULT_SUBSCRIPTION_UA },
                        previous.map { p ->
                            TopologyProfileInputDto(p.id, p.groupId, p.name, p.protocol, decodeConfig(p), p.orderIndex)
                        },
                    ) else null
                    suspend fun assertGroupUnchanged(): ProxyGroupEntity {
                        val latest = db.groupDao().getById(currentGroup.id)
                            ?: error("Subscription group was deleted during refresh")
                        if (latest.subscriptionUrl.trim() != subUrl ||
                            normalizeStoredUserAgent(latest.userAgent) != reqUa ||
                            normalizeImportMode(latest.importMode) != reqMode
                        ) {
                            error("Subscription settings changed during refresh; stale response discarded")
                        }
                        return latest
                    }
                    configurationMutex.withLock {
                        val verifiedGroup = assertGroupUnchanged()
                        if (prepared?.getOrNull()?.providerFetchFailures?.isNotEmpty() == true) {
                            val live = db.profileDao().getByGroup(currentGroup.id)
                            check(live.size == previous.size && live.indices.all { i ->
                                val p = live[i]
                                val old = previous[i]
                                p.id == old.id && p.name == old.name && p.configJson == old.configJson
                            }) { "Subscription nodes changed during provider refresh" }
                        }
                        val userInfo = SubscriptionParser.parseUserInfoHeader(fetched.userInfoHeader)

                        val curSettings = settings.current()
                        val prevSelectedEntity = if (curSettings.selectedProfileId > 0L) {
                            db.profileDao().getById(curSettings.selectedProfileId)
                        } else {
                            null
                        }
                        val prevSelectedWasInThisGroup = prevSelectedEntity?.groupId == currentGroup.id
                        val prevSelectedName = prevSelectedEntity?.name
                        val prevSelectedConfigJson = prevSelectedEntity?.configJson
                        val prevRememberedId = curSettings.lastProfileByGroup[currentGroup.id]

                        var insertedCount = 0
                        var updatedProfiles: List<ProxyProfileEntity> = emptyList()
                        var activeChainOrDetourAffected = false
                        var appliedFullConfig = false
                        var profileIdRemap: Map<Long, Long> = emptyMap()
                        if (isFullMode) {
                            val proxyPort = if (CoreBridge.isRunning()) curSettings.mixedPort.coerceIn(1024, 65535) else 0
                            val fullRes = applyFullSubscriptionBody(
                                group = verifiedGroup,
                                rawBody = fetched.body,
                                proxyPort = proxyPort,
                                userAgent = reqUa.ifBlank { DEFAULT_SUBSCRIPTION_UA },
                                prevSelectedEntity = prevSelectedEntity,
                                prevSelectedWasInThisGroup = prevSelectedWasInThisGroup,
                                isRefresh = true,
                                prepared = prepared, beforeChange = beforeChange,
                                verifyBeforeWrite = { _, _ -> beforeCommit(); assertGroupUnchanged() },
                            )
                            if (fullRes != null) {
                                appliedFullConfig = true
                                insertedCount = fullRes.nodeCount
                                updatedProfiles = db.profileDao().getByGroup(verifiedGroup.id)
                                activeChainOrDetourAffected = fullRes.activeChainOrDetourAffected
                                profileIdRemap = fullRes.profileIdRemap
                            }
                        }
                        if (!appliedFullConfig) {
                            require(fetched.parsed.isNotEmpty()) { "No valid proxy nodes found in subscription" }
                            replaceSubscriptionProfiles {
                                beforeCommit()
                                assertGroupUnchanged()
                                beforeChange()
                                val oldGroupProfiles = db.profileDao().getByGroup(currentGroup.id)
                                val oldGroupIdSet = oldGroupProfiles.mapTo(HashSet()) { it.id }
                                db.profileDao().deleteByGroup(currentGroup.id)
                                val now = System.currentTimeMillis()
                                val entities = fetched.parsed.mapIndexed { idx, p ->
                                    ProxyProfileEntity(
                                        groupId = currentGroup.id,
                                        name = p.name,
                                        protocol = p.config.protocol.name,
                                        server = p.config.server,
                                        serverPort = p.config.serverPort,
                                        configJson = encodeConfig(p.config),
                                        orderIndex = idx,
                                        createdAtMs = now + idx,
                                    )
                                }
                                val ids = db.profileDao().insertAll(entities)
                                insertedCount = ids.size
                                updatedProfiles = db.profileDao().getByGroup(currentGroup.id)
                                val profileIdMap = buildProfileIdRemap(oldGroupProfiles, updatedProfiles)
                                profileIdRemap = profileIdMap
                                if (profileIdMap.isNotEmpty()) {
                                    remapNodeReferencesLocked(profileIdMap)
                                }
                                if (prevSelectedEntity != null && !prevSelectedWasInThisGroup) {
                                    val cfg = decodeConfig(prevSelectedEntity)
                                    val refs = buildList {
                                        addAll(cfg.chainHops)
                                        if (cfg.detourRef.isNotBlank()) add(cfg.detourRef)
                                    }
                                    activeChainOrDetourAffected = refs.any { ref ->
                                        val pid = ref.trim().takeIf { it.startsWith("node:") }
                                            ?.removePrefix("node:")?.toLongOrNull()
                                        pid != null && pid in oldGroupIdSet
                                    }
                                }
                                validateSubscriptionCandidate(currentGroup.id, profileIdRemap, activeChainOrDetourAffected)
                                beforeCommit()
                                profileIdRemap
                            }
                            publishOverrideRemap(profileIdRemap)
                        }

                        val matchedRemembered = prevRememberedId?.let { profileIdRemap[it] }
                            ?.let { newId -> updatedProfiles.firstOrNull { it.id == newId } }
                        val matchedSelected = if (prevSelectedWasInThisGroup) {
                            prevSelectedEntity?.id?.let { profileIdRemap[it] }
                                ?.let { newId -> updatedProfiles.firstOrNull { it.id == newId } }
                                ?: pickDefaultProfile(updatedProfiles, matchedRemembered?.id)
                        } else if (curSettings.selectedProfileId <= 0L && updatedProfiles.isNotEmpty()) {
                            pickDefaultProfile(updatedProfiles, matchedRemembered?.id)
                        } else {
                            null
                        }

                        if (matchedSelected != null || matchedRemembered != null) {
                            settings.update { cur ->
                                val updatedMap = cur.lastProfileByGroup.toMutableMap()
                                val newRememberedId = matchedSelected?.id ?: matchedRemembered?.id
                                if (newRememberedId != null) {
                                    updatedMap[currentGroup.id] = newRememberedId
                                }
                                cur.copy(
                                    selectedProfileId = matchedSelected?.id ?: cur.selectedProfileId,
                                    selectedGroupId = if (matchedSelected != null) currentGroup.id else cur.selectedGroupId,
                                    lastProfileByGroup = updatedMap,
                                )
                            }
                        }
                        val postRefreshSettings = settings.current()
                        repairDanglingNodePolicySelections(
                            fallbackProfileId = postRefreshSettings.selectedProfileId,
                            activeGroupId = postRefreshSettings.selectedGroupId,
                        )

                        // Re-read latest row right before updating so concurrent edits to name/autoUpdate/URL are never lost
                        val latestGroup = db.groupDao().getById(currentGroup.id) ?: currentGroup
                        val hasFreshUserInfo = !fetched.userInfoHeader.isNullOrBlank()
                        db.groupDao().update(
                            latestGroup.copy(
                                uploadBytes = if (hasFreshUserInfo) userInfo.uploadBytes else latestGroup.uploadBytes,
                                downloadBytes = if (hasFreshUserInfo) userInfo.downloadBytes else latestGroup.downloadBytes,
                                totalBytes = if (hasFreshUserInfo) userInfo.totalBytes else latestGroup.totalBytes,
                                expireTimestampMs = if (hasFreshUserInfo) userInfo.expireTimestampMs else latestGroup.expireTimestampMs,
                                lastUpdatedMs = System.currentTimeMillis(),
                            ),
                        )
                        val activeChanged = activeChainOrDetourAffected || (
                            prevSelectedWasInThisGroup && (
                                appliedFullConfig ||
                                    matchedSelected == null ||
                                    matchedSelected.name != prevSelectedName ||
                                    matchedSelected.configJson != prevSelectedConfigJson
                                )
                            )
                        RefreshOutcome(
                            nodeCount = insertedCount,
                            activeOutboundChanged = activeChanged,
                        )
                    }
                }
            } finally {
                inFlightRefreshIds.remove(group.id)
                _refreshingGroupIds.update { it - group.id }
            }
        }

    /**
     * Checks all subscriptions with `autoUpdate = true` and refreshes any that are past their
     * configured interval (respecting failure backoff and in-flight refresh guards).
     */
    suspend fun checkAndAutoUpdateDueSubscriptions(
        onActiveOutboundChanged: () -> Unit = {},
    ): Int = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val dueGroups = db.groupDao().getAll().filter { group ->
            isGroupDueForAutoUpdate(
                group = group,
                nowMs = now,
                lastAttemptMs = lastAutoUpdateAttemptMs[group.id] ?: 0L,
            )
        }
        var refreshedCount = 0
        var shouldReloadActive = false
        for (group in dueGroups) {
            lastAutoUpdateAttemptMs[group.id] = System.currentTimeMillis()
            val res = refreshSubscriptionDetailed(group)
            res.onSuccess { outcome ->
                refreshedCount++
                if (outcome.activeOutboundChanged) {
                    shouldReloadActive = true
                }
            }
        }
        if (shouldReloadActive) {
            onActiveOutboundChanged()
        }
        refreshedCount
    }

    suspend fun deleteGroup(group: ProxyGroupEntity): Boolean = deleteGroups(listOf(group))

    internal suspend fun deleteGroupRows(current: ProxyGroupEntity) {
        db.policyGroupDao().deleteByOriginGroup(current.id)
        db.routingRuleDao().deleteByOriginGroup(current.id)
        db.groupDao().delete(current)
    }

    suspend fun deleteGroups(groupsToDelete: List<ProxyGroupEntity>): Boolean {
        val needsReload = removeNodes {
            groupsToDelete.forEach { target -> db.groupDao().getById(target.id)?.let { deleteGroupRows(it) } }
        }
        groupsToDelete.forEach { lastAutoUpdateAttemptMs.remove(it.id) }
        return needsReload
    }

    suspend fun reorderGroups(orderedIds: List<Long>) = withContext(Dispatchers.IO) {
        orderedIds.forEachIndexed { idx, id ->
            db.groupDao().updateOrder(id, idx)
        }
    }

    suspend fun reorderRoutingRules(
        expected: List<RoutingRuleEntity>, orderedIds: List<Long>,
    ): Boolean = withContext(Dispatchers.IO) {
        val first = expected.firstOrNull() ?: return@withContext false
        db.withTransaction {
            val scope = first.originGroupId
            val profile = first.profileId.ifBlank { com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID }
            val current = db.routingRuleDao().getByOriginGroup(scope)
                .filter { it.belongsToPolicyScope(scope, profile) }
            if (!validRoutingReorder(current, expected, orderedIds)) return@withTransaction false
            orderedIds.forEachIndexed { idx, id -> db.routingRuleDao().updateOrder(id, idx) }
            true
        }
    }

    suspend fun renameGroup(group: ProxyGroupEntity, newName: String) = withContext(Dispatchers.IO) {
        val trimmed = newName.trim()
        if (trimmed.isNotEmpty() && trimmed != group.name) {
            val latest = db.groupDao().getById(group.id) ?: group
            db.groupDao().update(latest.copy(name = trimmed))
        }
    }

    suspend fun updateGroupInfo(
        groupId: Long,
        name: String,
        subscriptionUrl: String,
        userAgent: String,
        autoUpdate: Boolean,
        autoUpdateIntervalHours: Int,
        importMode: String? = null,
        routingProfileId: String? = null,
    ): ProxyGroupEntity? = withContext(Dispatchers.IO) {
        val latest = db.groupDao().getById(groupId) ?: return@withContext null
        val trimmedName = name.trim().ifBlank { latest.name }
        val isSub = latest.groupType == GroupType.SUBSCRIPTION
        val cleanUrl = if (isSub) subscriptionUrl.trim().ifBlank { latest.subscriptionUrl } else latest.subscriptionUrl
        val cleanUa = if (isSub) normalizeStoredUserAgent(userAgent) else latest.userAgent
        val clampedHours = autoUpdateIntervalHours.coerceIn(1, 720)
        val nextImportMode = importMode?.let(::normalizeImportMode) ?: latest.importMode
        val nextRoutingProfileId = routingProfileId?.trim() ?: latest.routingProfileId
        val downgradedFromFull = latest.importMode.equals("FULL_CONFIG", ignoreCase = true) && nextImportMode == "NODES_ONLY"
        val updated = latest.copy(
            name = trimmedName,
            subscriptionUrl = cleanUrl,
            userAgent = cleanUa,
            autoUpdate = if (isSub) autoUpdate else false,
            autoUpdateIntervalHours = clampedHours,
            importMode = nextImportMode,
            pendingSyncRouting = latest.pendingSyncRouting && importMode == null && cleanUrl == latest.subscriptionUrl,
            hostsJson = if (downgradedFromFull) "" else latest.hostsJson,
            finalOutbound = if (downgradedFromFull) "" else latest.finalOutbound,
            routingProfileId = nextRoutingProfileId,
        )
        db.withTransaction {
            if (downgradedFromFull) {
                db.policyGroupDao().deleteByOriginGroup(groupId)
                db.routingRuleDao().deleteByOriginGroup(groupId)
            }
            db.groupDao().update(updated)
        }
        if (updated.autoUpdate) {
            // Clear backoff so newly configured auto-update evaluates cleanly
            lastAutoUpdateAttemptMs.remove(groupId)
        }
        updated
    }


    // A failed write or an interrupted probe must not leave a stale timeout
    // eligible for "delete timed out nodes". Do not clear a concurrent success.
    internal suspend fun prepareProbes(profiles: Collection<ProxyProfileEntity>) {
        val stale = profiles.filter { it.latencyMs == 0 }.map { it to -1 }
        if (stale.isNotEmpty()) db.profileDao().updateProbeLatencies(stale)
    }

    internal suspend fun updateLatencies(
        updates: List<Pair<ProxyProfileEntity, Int>>,
        canWrite: (Long) -> Boolean,
    ) {
        if (updates.isEmpty()) return
        // Check ownership AFTER reaching the front of Room's writer queue.
        // A retry may otherwise overwrite a newer task that already committed.
        db.withTransaction {
            db.profileDao().updateProbeLatencies(updates.filter { canWrite(it.first.id) })
        }
    }

    suspend fun clearGroupLatencies(groupId: Long) =
        db.profileDao().clearLatencyByGroup(groupId)

    suspend fun removeFailedInGroup(groupId: Long, testing: () -> Set<Long>): Boolean = removeNodes {
        deleteFailedRows(groupId, testing())
    }

    internal suspend fun deleteFailedRows(groupId: Long, active: Set<Long>) {
        if (active.isNotEmpty()) {
            if (db.profileDao().getByGroup(groupId).any { it.latencyMs == 0 && it.id in active }) {
                throw NodeRemovalBlocked.Retesting()
            }
        }
        db.profileDao().deleteFailedInGroup(groupId)
    }

    data class BatchExportResult(
        val links: String,
        val exported: Int,
        val skipped: Int,
    )

    data class DeduplicateResult(
        val removed: Int,
        val needsReload: Boolean,
    )

    private data class CompiledDynamicFilterGroup(
        val originGroupId: Long,
        val tag: String,
        val sourceGroupIds: Set<Long>,
        val hasSourceLimit: Boolean,
        val includeActive: Boolean,
        val includeRaw: String,
        val excludeRaw: String,
        val includeRe: Regex?,
        val excludeRe: Regex?,
        val regexInvalid: Boolean,
    )

    private fun compileDynamicFilterGroups(
        policyGroups: List<com.hacrubin.hacbox.data.model.PolicyGroupDto>,
        overrideJson: String,
    ): List<CompiledDynamicFilterGroup> {
        val effectiveGroups = if (overrideJson.isNotBlank()) {
            runCatching {
                com.hacrubin.hacbox.service.CoreBridge.applyPolicyGroupOverrides(policyGroups, overrideJson)
            }.getOrDefault(policyGroups)
        } else {
            policyGroups
        }
        val out = mutableListOf<CompiledDynamicFilterGroup>()
        for (pg in effectiveGroups) {
            val incRaw = pg.includeRegex.trim()
            val excRaw = pg.excludeRegex.trim()
            if (!(pg.includeAllNodes || pg.sourceGroupIds.isNotEmpty()) || (incRaw.isEmpty() && excRaw.isEmpty())) {
                continue
            }
            var invalid = false
            val incRe = if (incRaw.isNotEmpty()) {
                runCatching { Regex(translateGoRe2ToJvmRegex(incRaw)) }.getOrElse { invalid = true; null }
            } else {
                null
            }
            val excRe = if (excRaw.isNotEmpty()) {
                runCatching { Regex(translateGoRe2ToJvmRegex(excRaw)) }.getOrElse { invalid = true; null }
            } else {
                null
            }
            val explicitIds = pg.sourceGroupIds.filter { it > 0L }.toSet()
            out += CompiledDynamicFilterGroup(
                originGroupId = pg.originGroupId,
                tag = pg.tag,
                sourceGroupIds = explicitIds,
                hasSourceLimit = pg.sourceGroupIds.isNotEmpty(),
                includeActive = pg.sourceGroupIds.any { it == -1L },
                includeRaw = incRaw,
                excludeRaw = excRaw,
                includeRe = incRe,
                excludeRe = excRe,
                regexInvalid = invalid,
            )
        }
        out.sortWith(compareBy({ it.originGroupId }, { it.tag }, { it.includeRaw }, { it.excludeRaw }))
        return out
    }

    /**
     * Translates Go RE2 ASCII word-boundary/character-class shorthands (`\b`, `\B`, `\w`, `\W`, `\d`, `\D`)
     * to explicit ASCII equivalents so JVM/ICU fallback matches Go RE2 (`regexp/syntax`) when native
     * libcore evaluation is unavailable (e.g., pure-JVM unit tests).
     */
    private fun translateGoRe2ToJvmRegex(pattern: String): String {
        val sb = StringBuilder(pattern.length + 32)
        var inClass = false
        var inQuote = false
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            if (inQuote) {
                if (ch == '\\' && i + 1 < pattern.length && pattern[i + 1] == 'E') {
                    sb.append("\\E")
                    inQuote = false
                    i += 2
                } else {
                    sb.append(ch)
                    i++
                }
                continue
            }
            if (ch == '\\' && i + 1 < pattern.length) {
                val next = pattern[i + 1]
                if (!inClass && next == 'Q') {
                    sb.append("\\Q")
                    inQuote = true
                    i += 2
                    continue
                }
                when {
                    !inClass && next == 'b' -> {
                        sb.append("(?:(?<![A-Za-z0-9_])(?=[A-Za-z0-9_])|(?<=[A-Za-z0-9_])(?![A-Za-z0-9_]))")
                        i += 2
                        continue
                    }
                    !inClass && next == 'B' -> {
                        sb.append("(?:(?<=[A-Za-z0-9_])(?=[A-Za-z0-9_])|(?<![A-Za-z0-9_])(?![A-Za-z0-9_]))")
                        i += 2
                        continue
                    }
                    !inClass && next == 'w' -> {
                        sb.append("[A-Za-z0-9_]")
                        i += 2
                        continue
                    }
                    !inClass && next == 'W' -> {
                        sb.append("[^A-Za-z0-9_]")
                        i += 2
                        continue
                    }
                    !inClass && next == 'd' -> {
                        sb.append("[0-9]")
                        i += 2
                        continue
                    }
                    !inClass && next == 'D' -> {
                        sb.append("[^0-9]")
                        i += 2
                        continue
                    }
                    inClass && next == 'w' -> {
                        sb.append("A-Za-z0-9_")
                        i += 2
                        continue
                    }
                    inClass && next == 'd' -> {
                        sb.append("0-9")
                        i += 2
                        continue
                    }
                }
                sb.append(ch).append(next)
                i += 2
                continue
            }
            if (ch == '[' && !inClass) {
                inClass = true
                sb.append(ch)
                i++
                if (i < pattern.length && pattern[i] == '^') {
                    sb.append('^')
                    i++
                }
                if (i < pattern.length && pattern[i] == ']') {
                    sb.append(']')
                    i++
                }
                continue
            }
            if (ch == ']' && inClass) {
                inClass = false
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun dynamicFilterSignatureForProfile(
        entity: ProxyProfileEntity,
        cfg: ProxyConfig,
        groups: List<CompiledDynamicFilterGroup>,
    ): String {
        if (groups.isEmpty()) return ""
        val sb = StringBuilder()
        groups.forEachIndexed { i, dg ->
            if (dg.hasSourceLimit) {
                val inScope = entity.groupId in dg.sourceGroupIds ||
                    (dg.includeActive && (dg.originGroupId <= 0L || dg.originGroupId == entity.groupId))
                if (!inScope) return@forEachIndexed
            }
            val matchName = if (dg.originGroupId > 0L && cfg.sourceName.isNotBlank()) {
                cfg.sourceName.trim()
            } else {
                entity.name
            }
            if (dg.regexInvalid) {
                sb.append('|').append(i).append(":raw=").append(matchName)
            } else {
                val incOk = dg.includeRe?.containsMatchIn(matchName) ?: true
                val excOk = dg.excludeRe?.containsMatchIn(matchName)?.not() ?: true
                sb.append('|').append(i).append(if (incOk && excOk) ":1" else ":0")
            }
        }
        return sb.toString()
    }

    suspend fun exportGroupShareLinks(groupId: Long): BatchExportResult = withContext(Dispatchers.IO) {
        val list = if (groupId > 0L) db.profileDao().getByGroup(groupId) else db.profileDao().getAll()
        val lines = mutableListOf<String>()
        var exported = 0
        var skipped = 0
        for (entity in list) {
            val cfg = decodeConfigOrNull(entity)
            if (cfg == null ||
                cfg.protocol == ProxyProtocol.CUSTOM ||
                cfg.protocol == ProxyProtocol.CHAIN ||
                cfg.detourRef.isNotBlank()
            ) {
                skipped++
                continue
            }
            val link = ShareLinkParser.exportLink(entity.name, cfg).trim()
            if (link.isEmpty() || '\n' in link || '\r' in link) {
                skipped++
                continue
            }
            lines += link
            exported++
        }
        BatchExportResult(
            links = lines.joinToString("\n"),
            exported = exported,
            skipped = skipped,
        )
    }

    internal suspend fun exportGroupFile(groupId: Long, yaml: Boolean, includePolicies: Boolean): GroupFileExport =
        withContext(Dispatchers.IO) {
            require(groupId > 0)
            if (!yaml) {
                val result = exportGroupShareLinks(groupId)
                return@withContext GroupFileExport(result.links, result.exported, result.skipped)
            }
            val routingProfile = if (includePolicies) settings.current().activeRoutingProfileId else ""
            val (request, skipped) = db.withTransaction {
                val group = checkNotNull(db.groupDao().getById(groupId))
                val rows = db.profileDao().getByGroup(groupId)
                val profiles = rows.mapNotNull { row ->
                    val config = decodeConfigOrNull(row) ?: return@mapNotNull null
                    TopologyProfileInputDto(row.id, groupId, row.name, row.protocol, config, row.orderIndex)
                }
                val scope = group.yamlPolicyScope(includePolicies)
                val policies = when (scope) {
                    YamlPolicyScope.NONE -> emptyList()
                    YamlPolicyScope.OWNED -> db.policyGroupDao().getByOriginGroup(groupId).map(::decodePolicyGroup)
                    YamlPolicyScope.ACTIVE -> effectivePolicyGroupsForSub(groupId).first
                }
                val (rules, finalOutbound) = when (scope) {
                    YamlPolicyScope.NONE -> emptyList<RoutingRuleEntity>() to ""
                    YamlPolicyScope.OWNED -> db.routingRuleDao().getByOriginGroup(groupId) to group.finalOutbound.ifBlank { "proxy" }
                    YamlPolicyScope.ACTIVE -> effectiveRoutingForGroup(groupId, true, routingProfile)
                }
                val request = GroupYamlRequest(
                    profiles = profiles,
                    policyGroups = policies,
                    rules = rules.map { rule ->
                        ParsedFullRuleDto(
                            name = rule.name,
                            enabled = rule.enabled,
                            domains = rule.domains,
                            domainSuffixes = rule.domainSuffixes,
                            domainKeywords = rule.domainKeywords,
                            ipCidrs = rule.ipCidrs,
                            ports = rule.ports,
                            packages = rule.packages,
                            network = rule.network,
                            ruleSets = rule.ruleSets,
                            outbound = rule.outbound,
                        )
                    },
                    finalOutbound = finalOutbound,
                    hosts = if (scope == YamlPolicyScope.OWNED && group.hostsJson.isNotBlank()) {
                        json.decodeFromString<Map<String, List<String>>>(group.hostsJson)
                    } else {
                        emptyMap()
                    },
                )
                request to (rows.size - profiles.size)
            }
            val result = CoreBridge.exportGroupYaml(request)
            result.copy(skipped = result.skipped + skipped)
        }

    suspend fun deduplicateGroupProfiles(
        groupId: Long,
        beforeChange: suspend (AppSettings) -> Unit = {},
        checkChange: suspend (AppSettings, Int) -> Unit = { _, _ -> },
    ): DeduplicateResult = withContext(Dispatchers.IO) {
        configurationMutex.withLock {
            settings.withWriteLock { cur, publish ->
                deduplicateLocked(groupId, cur, publish, beforeChange, checkChange)
            }
        }
    }

    private suspend fun deduplicateLocked(
        groupId: Long,
        cur: AppSettings,
        publish: suspend (AppSettings) -> Unit,
        beforeChange: suspend (AppSettings) -> Unit,
        checkChange: suspend (AppSettings, Int) -> Unit,
    ): DeduplicateResult =
        nodeTrafficMutex.withLock {
            var removed = 0
            var needsReload = false
            var remapped = emptyMap<Long, Long>()
            var nextSelectedId = cur.selectedProfileId
            var nextGroupId = cur.selectedGroupId

            db.withTransaction {
                beforeChange(cur)
                val targetProfiles = if (groupId > 0L) {
                    db.profileDao().getByGroup(groupId)
                } else {
                    db.profileDao().getAll()
                }
                val allPolicyGroupEntities = db.policyGroupDao().getAll()
                val decodedPolicyGroups = allPolicyGroupEntities.map { decodePolicyGroup(it) }
                val decodedConfigs = LinkedHashMap<Long, ProxyConfig>(targetProfiles.size)
                for (entity in targetProfiles) {
                    val cfg = decodeConfigOrNull(entity) ?: continue
                    decodedConfigs[entity.id] = cfg
                }
                val protectedOverrideIds = unparseableOverrideProtectedNodeIds(cur.overrideJson)
                val nativeDynSigs = com.hacrubin.hacbox.service.CoreBridge.evaluateDynamicFilterSignatures(
                    profiles = targetProfiles,
                    decodedConfigs = decodedConfigs,
                    policyGroups = decodedPolicyGroups,
                    overrideJson = cur.overrideJson,
                )
                val fallbackDynGroups = if (nativeDynSigs == null) {
                    compileDynamicFilterGroups(
                        policyGroups = decodedPolicyGroups,
                        overrideJson = cur.overrideJson,
                    )
                } else {
                    emptyList()
                }
                val buckets = LinkedHashMap<Triple<Long, String, String>, MutableList<ProxyProfileEntity>>()
                for (entity in targetProfiles) {
                    val cfg = decodedConfigs[entity.id] ?: continue
                    val fp = canonicalConfigFingerprint(cfg)
                    val dynSig = if (entity.id in protectedOverrideIds) {
                        "__override_protected_${entity.id}"
                    } else {
                        nativeDynSigs?.get(entity.id)
                            ?: dynamicFilterSignatureForProfile(entity, cfg, fallbackDynGroups)
                    }
                    buckets.getOrPut(Triple(entity.groupId, fp, dynSig)) { mutableListOf() }.add(entity)
                }

                val map = LinkedHashMap<Long, Long>()
                val toDelete = mutableListOf<ProxyProfileEntity>()
                for (items in buckets.values) {
                    if (items.size <= 1) continue
                    var best = items.first()
                    for (idx in 1 until items.size) {
                        if (isBetterDedupSurvivor(items[idx], best, cur.selectedProfileId)) {
                            best = items[idx]
                        }
                    }
                    var extraUp = 0L
                    var extraDown = 0L
                    for (item in items) {
                        if (item.id == best.id) continue
                        map[item.id] = best.id
                        toDelete += item
                        extraUp += item.uplinkBytes
                        extraDown += item.downlinkBytes
                    }
                    if (extraUp > 0L || extraDown > 0L) {
                        db.profileDao().addTraffic(best.id, extraUp, extraDown)
                    }
                }

                if (map.isEmpty()) {
                    checkChange(cur, 0)
                    return@withTransaction
                }

                remapped = map
                removed = toDelete.size
                toDelete.forEach { db.profileDao().delete(it) }
                db.trafficStatsDao().remapNodeHistory(map)

                // Remap references in policy groups
                for (pg in allPolicyGroupEntities) {
                    val (nextSel, selChanged) = remapNodeRefString(pg.selected, map)
                    val parsedRefs = runCatching {
                        json.decodeFromString<List<String>>(pg.memberRefsJson)
                    }.getOrDefault(emptyList())
                    var refsChanged = false
                    val dedupRefs = LinkedHashSet<String>()
                    for (ref in parsedRefs) {
                        val (mappedRef, changed) = remapNodeRefString(ref, map)
                        if (changed) refsChanged = true
                        if (!dedupRefs.add(mappedRef)) refsChanged = true
                    }
                    if (selChanged || refsChanged) {
                        val nextRefsJson = if (refsChanged) json.encodeToString(dedupRefs.toList()) else pg.memberRefsJson
                        db.policyGroupDao().update(pg.copy(selected = nextSel, memberRefsJson = nextRefsJson))
                        needsReload = true
                    }
                }

                if (remapGroupFinalOutbounds(map)) needsReload = true

                // Remap references in routing rules
                val allRules = db.routingRuleDao().getAll()
                for (rule in allRules) {
                    val (nextOb, obChanged) = remapNodeRefString(rule.outbound, map)
                    if (obChanged) {
                        db.routingRuleDao().update(rule.copy(outbound = nextOb))
                        needsReload = true
                    }
                }

                // Remap detourRef / chainHops in surviving profiles (skipping any undecodable rows)
                val remaining = db.profileDao().getAll()
                for (prof in remaining) {
                    val cfg = decodeConfigOrNull(prof) ?: continue
                    val (nextDetour, detourChanged) = remapNodeRefString(cfg.detourRef, map)
                    var hopsChanged = false
                    val nextHops = if (cfg.chainHops.isEmpty()) {
                        cfg.chainHops
                    } else {
                        cfg.chainHops.map { hop ->
                            val (mappedHop, changed) = remapNodeRefString(hop, map)
                            if (changed) hopsChanged = true
                            mappedHop
                        }
                    }
                    if (detourChanged || hopsChanged) {
                        val updatedCfg = cfg.copy(detourRef = nextDetour, chainHops = nextHops)
                        db.profileDao().update(prof.copy(configJson = encodeConfig(updatedCfg)))
                        needsReload = true
                    }
                }

                val mappedSel = map[cur.selectedProfileId]
                if (mappedSel != null) {
                    nextSelectedId = mappedSel
                    needsReload = true
                } else if (cur.selectedProfileId > 0L && db.profileDao().getById(cur.selectedProfileId) == null) {
                    val fallback = db.profileDao().getByGroup(groupId).firstOrNull()
                        ?: db.profileDao().getAll().firstOrNull()
                    nextSelectedId = fallback?.id ?: -1L
                    nextGroupId = fallback?.groupId ?: cur.selectedGroupId
                    needsReload = true
                }

                val updatedLastByGroup = cur.lastProfileByGroup.mapValues { (_, pid) -> map[pid] ?: pid }
                val updatedOverrideJson = remapOverrideJson(cur.overrideJson, map)
                val overrideChanged = updatedOverrideJson != cur.overrideJson
                if (overrideChanged) {
                    needsReload = true
                }
                val next = cur.copy(
                    selectedProfileId = nextSelectedId,
                    selectedGroupId = nextGroupId,
                    lastProfileByGroup = updatedLastByGroup,
                    overrideJson = updatedOverrideJson,
                )
                repairDanglingNodePolicySelections(nextSelectedId, nextGroupId)
                checkChange(next, removed)
                if (next != cur) publish(next)
            }

            if (remapped.isNotEmpty()) {
                nodeTrafficIds.remap(remapped)
                if (cur.policyGroupsEnabled) {
                    needsReload = true
                }
            }
            DeduplicateResult(removed = removed, needsReload = needsReload)
        }

    internal fun canonicalConfigFingerprint(config: ProxyConfig): String {
        val rawServer = config.server.trim()
        val unwrappedServer = if (rawServer.startsWith("[") && rawServer.endsWith("]") && rawServer.length > 2) {
            rawServer.substring(1, rawServer.length - 1)
        } else {
            rawServer
        }
        val normalizedRawJson = config.rawSingBoxJson.trim().let { raw ->
            if (raw.isEmpty()) ""
            else runCatching {
                canonicalizeJsonElement(json.parseToJsonElement(raw)).toString()
            }.getOrDefault(raw)
        }
        val normalized = config.copy(
            server = unwrappedServer.lowercase(),
            method = config.method.trim().lowercase(),
            security = config.security.trim().lowercase(),
            packetEncoding = config.packetEncoding.trim().lowercase(),
            transport = config.transport.trim().lowercase().ifEmpty { "tcp" },
            transportHeaders = config.transportHeaders.toSortedMap(),
            wgAmnezia = config.wgAmnezia.toSortedMap(),
            sni = config.sni.trim().lowercase(),
            transportHost = config.transportHost.trim().lowercase(),
            utlsFingerprint = config.utlsFingerprint.trim().lowercase(),
            congestionControl = config.congestionControl.trim().lowercase(),
            udpRelayMode = config.udpRelayMode.trim().lowercase(),
            rawSingBoxJson = normalizedRawJson,
            sourceProvider = "",
            sourceName = "",
        )
        return json.encodeToString(normalized)
    }

    private fun canonicalizeJsonElement(el: JsonElement): JsonElement = when (el) {
        is JsonObject -> JsonObject(el.entries.sortedBy { it.key }.associate { it.key to canonicalizeJsonElement(it.value) })
        is JsonArray -> JsonArray(el.map { canonicalizeJsonElement(it) })
        else -> el
    }

    private fun isBetterDedupSurvivor(
        a: ProxyProfileEntity,
        b: ProxyProfileEntity,
        selectedId: Long,
    ): Boolean {
        val aSel = a.id == selectedId
        val bSel = b.id == selectedId
        if (aSel != bSel) return aSel
        val aPos = a.latencyMs > 0
        val bPos = b.latencyMs > 0
        if (aPos != bPos) return aPos
        if (aPos && bPos && a.latencyMs != b.latencyMs) return a.latencyMs < b.latencyMs
        val aTimedOut = a.latencyMs == 0
        val bTimedOut = b.latencyMs == 0
        if (aTimedOut != bTimedOut) return !aTimedOut
        if (a.orderIndex != b.orderIndex) return a.orderIndex < b.orderIndex
        return a.id < b.id
    }

    private fun remapNodeRefString(raw: String, remapped: Map<Long, Long>): Pair<String, Boolean> {
        val trimmed = raw.trim()
        val prefix = when {
            trimmed.startsWith("node:") -> "node:"
            trimmed.startsWith("node_") -> "node_"
            else -> return raw to false
        }
        val id = trimmed.removePrefix(prefix).toLongOrNull() ?: return raw to false
        val next = remapped[id] ?: return raw to false
        if (next == id) return raw to false
        return "node:$next" to true
    }

    suspend fun addTrafficToProfile(profileId: Long, up: Long, down: Long) {
        if (profileId > 0 && (up > 0 || down > 0)) {
            db.profileDao().addTraffic(profileId, up, down)
        }
    }

    suspend fun resetAllProfileTraffic() = db.profileDao().resetAllTraffic()

    fun observeAppTrafficDailySince(sinceDayKey: String) =
        db.trafficStatsDao().observeDailySince(sinceDayKey)

    fun observeNodeTrafficDailySince(sinceDayKey: String) =
        db.trafficStatsDao().observeNodesSince(sinceDayKey)

    fun observeDomainTrafficDailySince(sinceDayKey: String) =
        db.trafficStatsDao().observeDomainDailySince(sinceDayKey)

    fun observeTrafficHourlyForDay(dayKey: String) =
        db.trafficStatsDao().observeHourlyForDay(dayKey)

    fun observeHasAnyTrafficHistory() =
        db.trafficStatsDao().observeHasAnyHistory()

    // A monitor may flush the old core's last batch after the subscription
    // commits. Serialize the handoff without exposing redirects on rollback.
    internal suspend fun restoreAgentConfiguration(
        restored: List<ProxyProfileEntity>?,
        restore: suspend () -> Unit,
    ) {
        if (restored == null) {
            db.withTransaction { restore() }
            return
        }
        // Traffic samples can arrive between the commit and the deferred live reload.
        replaceSubscriptionProfiles {
            val current = getAllProfiles().groupBy { it.groupId }
            val ids = mutableMapOf<Long, Long>()
            restored.groupBy { it.groupId }.forEach { (group, nodes) ->
                ids.putAll(buildProfileIdRemap(current[group].orEmpty(), nodes))
            }
            restore()
            ids
        }
    }

    private suspend fun replaceSubscriptionProfiles(replace: suspend () -> Map<Long, Long>) {
        nodeTrafficMutex.withLock {
            val remap = db.withTransaction {
                val ids = replace()
                db.trafficStatsDao().remapNodeHistory(ids)
                ids
            }
            nodeTrafficIds.remap(remap)
        }
    }

    suspend fun beginTrafficSession(activeId: Long, compiledIds: Collection<Long>) {
        nodeTrafficMutex.withLock { nodeTrafficIds.beginSession(activeId, compiledIds) }
    }

    suspend fun recordAppTrafficDeltas(deltas: List<com.hacrubin.hacbox.data.model.AppTrafficDelta>) {
        if (deltas.isEmpty()) return
        val now = java.time.ZonedDateTime.now()
        val fmt = java.time.format.DateTimeFormatter.ISO_LOCAL_DATE
        val dayKey = now.toLocalDate().format(fmt)
        val dailyCutoff = now.toLocalDate().minusDays(89).format(fmt)
        val hourlyCutoff = now.toLocalDate().minusDays(6).format(fmt)
        nodeTrafficMutex.withLock {
            db.trafficStatsDao().recordBatch(
                dayKey = dayKey,
                hour = now.hour,
                deltas = deltas.map { d ->
                    val current = nodeTrafficIds.resolve(d.profileId)
                    if (current == d.profileId) d else d.copy(profileId = current)
                },
                dailyCutoffDayKey = dailyCutoff,
                hourlyCutoffDayKey = hourlyCutoff,
            )
        }
    }

    suspend fun recordDomainTrafficDeltas(deltas: List<com.hacrubin.hacbox.data.model.DomainTrafficDelta>) {
        if (deltas.isEmpty()) return
        val now = java.time.ZonedDateTime.now()
        val fmt = java.time.format.DateTimeFormatter.ISO_LOCAL_DATE
        val dayKey = now.toLocalDate().format(fmt)
        val dailyCutoff = now.toLocalDate().minusDays(89).format(fmt)
        db.trafficStatsDao().recordDomainBatch(
            dayKey = dayKey,
            deltas = deltas,
            dailyCutoffDayKey = dailyCutoff,
        )
    }

    suspend fun clearAllAppTraffic() = db.trafficStatsDao().clearAll()

    val customRuleSetsFlow
        get() = db.customRuleSetDao().observeAll()

    suspend fun getAllCustomRuleSets(): List<com.hacrubin.hacbox.data.db.CustomRuleSetEntity> =
        db.customRuleSetDao().getAll()

    internal suspend fun commitRuleSetEdit(txId: String, edit: suspend () -> Unit) = db.withTransaction {
        edit()
        db.syncTxDao().upsert(com.hacrubin.hacbox.data.db.SyncTxStateEntity(
            lastCommittedTxId = txId, committedAtMs = System.currentTimeMillis(),
        ))
    }

    suspend fun saveCustomRuleSet(entry: com.hacrubin.hacbox.data.db.CustomRuleSetEntity) =
        db.customRuleSetDao().upsert(entry)

    suspend fun deleteCustomRuleSet(tag: String) =
        db.customRuleSetDao().deleteByTag(tag)

    suspend fun saveRule(rule: RoutingRuleEntity) = db.routingRuleDao().insert(rule)
    suspend fun toggleRule(ruleId: Long, enabled: Boolean) = db.routingRuleDao().setEnabled(ruleId, enabled)
    suspend fun deleteRule(rule: RoutingRuleEntity) = db.routingRuleDao().delete(rule)

    suspend fun getAllGroups(): List<ProxyGroupEntity> = db.groupDao().getAll()
    suspend fun getAllProfiles(): List<ProxyProfileEntity> = db.profileDao().getAll()
    suspend fun getAllRules(): List<RoutingRuleEntity> = db.routingRuleDao().getAll()
    suspend fun getAllPolicyGroups(): List<com.hacrubin.hacbox.data.db.PolicyGroupEntity> = db.policyGroupDao().getAll()

    suspend fun effectiveOriginGroupIdForSub(subGroupId: Long): Long {
        if (subGroupId > 0L) {
            val grp = db.groupDao().getById(subGroupId)
            if (grp != null && grp.importMode.equals("FULL_CONFIG", ignoreCase = true)) {
                if (db.policyGroupDao().countByOriginGroup(subGroupId) > 0) {
                    return subGroupId
                }
            }
        }
        return 0L
    }

    internal suspend fun topologyProfiles(
        onProfile: ((ProxyProfileEntity) -> Unit)? = null,
    ): List<TopologyProfileInputDto> = db.withTransaction {
        val scoped = ownedPolicyScopes(getAllGroups())
        getAllProfiles().map { p ->
            onProfile?.invoke(p)
            TopologyProfileInputDto(p.id, p.groupId, p.name, p.protocol, decodeConfig(p), p.orderIndex,
                ownedPolicyOnly = p.groupId in scoped)
        }
    }

    suspend fun allEffectivePolicyGroups(): List<com.hacrubin.hacbox.data.model.PolicyGroupDto> {
        val fullSubIds = db.groupDao().getAll()
            .filter { it.importMode.equals("FULL_CONFIG", ignoreCase = true) }
            .mapTo(HashSet()) { it.id }
        return db.policyGroupDao().getAll()
            .filter { it.originGroupId == 0L || it.originGroupId in fullSubIds }
            .map(::decodePolicyGroup)
    }

    suspend fun effectivePolicyGroupsForSub(subGroupId: Long): Pair<List<com.hacrubin.hacbox.data.model.PolicyGroupDto>, Boolean> {
        if (subGroupId > 0L) {
            val grp = db.groupDao().getById(subGroupId)
            if (grp != null && grp.importMode.equals("FULL_CONFIG", ignoreCase = true)) {
                val owned = db.policyGroupDao().getByOriginGroup(subGroupId)
                if (owned.isNotEmpty()) {
                    return owned.map(::decodePolicyGroup) to true
                }
            }
        }
        return db.policyGroupDao().getByOriginGroup(0L).map(::decodePolicyGroup) to false
    }

    suspend fun effectiveRoutingForGroup(
        subGroupId: Long,
        policyMode: Boolean,
        globalProfileId: String,
    ): Pair<List<RoutingRuleEntity>, String> {
        val grp = if (subGroupId > 0L) db.groupDao().getById(subGroupId) else null
        if (policyMode && grp != null && grp.importMode.equals("FULL_CONFIG", ignoreCase = true)) {
            val owned = db.routingRuleDao().getByOriginGroup(subGroupId)
            if (owned.isNotEmpty() || grp.finalOutbound.isNotBlank()) {
                val ownedTags = db.policyGroupDao().getByOriginGroup(subGroupId).mapTo(hashSetOf()) { it.tag }
                val final = grp.finalOutbound.trim().ifBlank { "proxy" }
                val scopedFinal = if (final.startsWith("node:")) {
                    val targetId = final.removePrefix("node:").toLongOrNull()
                    if (targetId != null && db.profileDao().getById(targetId)?.groupId == subGroupId) final else "block"
                } else {
                    resolveOwnedTarget(final, ownedTags)
                }
                val scoped = owned.filter { it.enabled }.map { rule ->
                    rule.copy(outbound = resolveOwnedTarget(rule.outbound, ownedTags))
                }
                return scoped to scopedFinal
            }
        }
        val profiles = getAllRoutingProfiles(seedDefault = false)
        val targetId = resolveRoutingProfileId(profiles, grp?.routingProfileId, globalProfileId)
        val targetProfile = profiles.first { it.id == targetId }
        val scopedRules = db.routingRuleDao().getByOriginGroup(0L)
            .filter { r ->
                r.enabled && r.belongsToPolicyScope(0L, targetId)
            }
        val defaultOut = if (targetProfile.defaultOutbound.equals("direct", ignoreCase = true)) "direct" else "proxy"
        return scopedRules to defaultOut
    }

    suspend fun effectiveEnabledRulesForSub(subGroupId: Long): List<RoutingRuleEntity> {
        val cur = settings.current()
        return effectiveRoutingForGroup(
            subGroupId = subGroupId,
            policyMode = subGroupId > 0L,
            globalProfileId = cur.activeRoutingProfileId,
        ).first
    }

    fun decodePolicyGroup(entity: com.hacrubin.hacbox.data.db.PolicyGroupEntity): com.hacrubin.hacbox.data.model.PolicyGroupDto =
        com.hacrubin.hacbox.data.model.PolicyGroupDto(
            id = entity.id,
            tag = entity.tag,
            type = entity.type,
            selected = entity.selected,
            memberRefs = canonicalPolicyMembers(
                runCatching { json.decodeFromString<List<String>>(entity.memberRefsJson) }.getOrDefault(emptyList()),
            ),
            sourceGroupIds = runCatching { json.decodeFromString<List<Long>>(entity.sourceGroupIdsJson) }.getOrDefault(emptyList()),
            includeAllNodes = entity.includeAllNodes,
            includeRegex = entity.includeRegex,
            excludeRegex = entity.excludeRegex,
            url = entity.url,
            intervalSec = entity.intervalSec,
            toleranceMs = entity.toleranceMs,
            idleTimeoutSec = entity.idleTimeoutSec,
            interruptExistConnections = entity.interruptExistConnections,
            hidden = entity.hidden,
            orderIndex = entity.orderIndex,
            originGroupId = entity.originGroupId,
        )

    fun encodePolicyGroup(dto: com.hacrubin.hacbox.data.model.PolicyGroupDto): com.hacrubin.hacbox.data.db.PolicyGroupEntity {
        val cleanType = when (dto.type.trim().lowercase()) {
            "urltest", "fallback" -> dto.type.trim().lowercase()
            else -> "selector"
        }
        return com.hacrubin.hacbox.data.db.PolicyGroupEntity(
            id = dto.id,
            tag = dto.tag.trim(),
            type = cleanType,
            selected = dto.selected.trim(),
            memberRefsJson = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(kotlinx.serialization.serializer<String>()), canonicalPolicyMembers(dto.memberRefs)),
            sourceGroupIdsJson = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(kotlinx.serialization.serializer<Long>()), dto.sourceGroupIds),
            includeAllNodes = dto.includeAllNodes,
            includeRegex = dto.includeRegex,
            excludeRegex = dto.excludeRegex,
            url = dto.url,
            intervalSec = if (dto.intervalSec > 0) dto.intervalSec else 600,
            toleranceMs = if (dto.toleranceMs > 0) dto.toleranceMs else 50,
            idleTimeoutSec = if (dto.idleTimeoutSec > 0) dto.idleTimeoutSec else 1800,
            interruptExistConnections = dto.interruptExistConnections,
            hidden = dto.hidden,
            orderIndex = dto.orderIndex,
            originGroupId = dto.originGroupId.coerceAtLeast(0L),
        )
    }

    suspend fun savePolicyGroup(
        dto: com.hacrubin.hacbox.data.model.PolicyGroupDto,
        ruleEdits: Map<Long, PolicyRuleEdit>,
        bindingOriginId: Long,
        bindingProfileId: String,
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val tag = dto.tag.trim()
            val originId = dto.originGroupId.coerceAtLeast(0L)
            require(tag.isNotEmpty()) { "Policy group name cannot be empty" }
            var savedId = dto.id
            db.withTransaction {
                val previous = if (dto.id > 0L) requireNotNull(db.policyGroupDao().getById(dto.id)) {
                    "Policy group no longer exists"
                } else null
                require(previous?.tag == tag || !reservedPolicyTag(tag)) { "Reserved policy group name" }
                val existingByTag = db.policyGroupDao().getByTagAndOrigin(tag, originId)
                require(existingByTag == null || existingByTag.id == dto.id) { "Policy group '$tag' already exists" }
                val scopedCount = db.policyGroupDao().countByOriginGroup(originId)
                // Resolve compare-and-set against pre-rename rows. Unmentioned rules stay untouched.
                val originalRules = if (ruleEdits.isEmpty()) emptyMap() else {
                    require(originId == bindingOriginId) { "Policy scope changed" }
                    db.routingRuleDao().getByOriginGroup(bindingOriginId)
                        .filter { it.id in ruleEdits && it.belongsToPolicyScope(bindingOriginId, bindingProfileId) }
                        .associateBy { it.id }
                }
                val orderIdx = if (dto.id <= 0L && dto.orderIndex == 0 && scopedCount > 0) scopedCount else dto.orderIndex
                val entity = encodePolicyGroup(dto.copy(tag = tag, orderIndex = orderIdx, originGroupId = originId))
                savedId = if (previous == null) {
                    db.policyGroupDao().insert(entity.copy(id = 0L))
                } else {
                    require(previous.originGroupId == originId) { "Cannot change policy group origin" }
                    db.policyGroupDao().update(entity)
                    if (previous.tag != tag) {
                        fun rename(ref: String) = renamePolicyRef(ref, previous.tag, tag)
                        if (originId > 0L) {
                            val owner = db.groupDao().getById(originId)
                            if (owner != null && rename(owner.finalOutbound) != owner.finalOutbound) {
                                db.groupDao().update(owner.copy(finalOutbound = rename(owner.finalOutbound)))
                            }
                        }
                        db.policyGroupDao().getByOriginGroup(originId).forEach { other ->
                            val decoded = decodePolicyGroup(other)
                            val next = decoded.copy(selected = rename(decoded.selected), memberRefs = decoded.memberRefs.map(::rename))
                            if (next != decoded) db.policyGroupDao().update(encodePolicyGroup(next))
                        }
                        db.routingRuleDao().getByOriginGroup(originId).forEach { rule ->
                            val next = rename(rule.outbound)
                            if (next != rule.outbound) db.routingRuleDao().update(rule.copy(outbound = next))
                        }
                        val owned = ownedPolicyScopes(db.groupDao().getAll())
                        db.profileDao().getAll().forEach { row ->
                            val cfg = decodeConfigOrNull(row) ?: return@forEach
                            val next = cfg.renamePolicyTarget(row.groupId, owned, originId, previous.tag, tag)
                            if (next !== cfg) db.profileDao().update(row.copy(configJson = encodeConfig(next)))
                        }
                    }
                    previous.id
                }
                if (ruleEdits.isEmpty()) return@withTransaction
                val primary = db.policyGroupDao().getByOriginGroup(originId).firstOrNull()?.id == savedId
                for ((id, edit) in ruleEdits) {
                    val rule = requireNotNull(originalRules[id]) { "Rule scope changed. Reopen the policy editor." }
                    val next = edit.resolve(rule.outbound, previous?.tag, tag, primary)
                    if (next != rule.outbound) db.routingRuleDao().update(rule.copy(outbound = next))
                }
            }
            savedId
        }
    }

    private suspend fun remapGroupFinalOutbounds(profileIdMap: Map<Long, Long>): Boolean {
        var changed = false
        db.groupDao().getAll().forEach { group ->
            val next = remapNodeRef(group.finalOutbound, profileIdMap)
            if (next != group.finalOutbound) {
                db.groupDao().update(group.copy(finalOutbound = next))
                changed = true
            }
        }
        return changed
    }

    /**
     * Rewrites all persisted `node:<oldId>` (and optional `sourceGroupIds` group IDs) inside
     * `CHAIN` profiles, per-node `detourRef`, policy groups, and routing rules after subscription
     * refresh or CloudSync restore so references survive auto-increment ID reallocation.
     */
    private suspend fun remapNodeReferencesLocked(
        profileIdMap: Map<Long, Long>,
        groupIdMap: Map<Long, Long> = emptyMap(),
        remapRules: Boolean = true,
        remapPolicyGroups: Boolean = true,
    ) {
        fun remapRef(raw: String): String = remapNodeRef(raw, profileIdMap)

        if (profileIdMap.isNotEmpty()) {
            remapGroupFinalOutbounds(profileIdMap)
            db.profileDao().getAll().forEach { p ->
                val cfg = decodeConfig(p)
                if (cfg.chainHops.isEmpty() && cfg.detourRef.isBlank()) return@forEach
                val nextHops = cfg.chainHops.map(::remapRef)
                val nextDetour = if (cfg.detourRef.isNotBlank()) remapRef(cfg.detourRef) else cfg.detourRef
                if (nextHops != cfg.chainHops || nextDetour != cfg.detourRef) {
                    db.profileDao().insert(
                        p.copy(configJson = encodeConfig(cfg.copy(chainHops = nextHops, detourRef = nextDetour))),
                    )
                }
            }
            if (remapRules) {
                db.routingRuleDao().getAll().forEach { r ->
                    val nextOb = remapRef(r.outbound)
                    if (nextOb != r.outbound) {
                        db.routingRuleDao().update(r.copy(outbound = nextOb))
                    }
                }
            }
        }
        fun remapSelection(raw: String): String {
            val t = raw.trim()
            if (t.startsWith("node_")) {
                val oldId = t.removePrefix("node_").toLongOrNull()
                if (oldId != null && oldId > 0L) {
                    val newId = profileIdMap[oldId] ?: oldId
                    return "node:$newId"
                }
            }
            return remapRef(raw)
        }

        if (remapPolicyGroups && (profileIdMap.isNotEmpty() || groupIdMap.isNotEmpty())) {
            db.policyGroupDao().getAll().forEach { pg ->
                val decoded = decodePolicyGroup(pg)
                val nextSel = if (profileIdMap.isNotEmpty()) remapSelection(decoded.selected) else decoded.selected
                val nextMembers = if (profileIdMap.isNotEmpty()) decoded.memberRefs.map(::remapRef) else decoded.memberRefs
                val nextSources = if (groupIdMap.isNotEmpty()) {
                    decoded.sourceGroupIds.map { gid -> if (gid > 0L) groupIdMap[gid] ?: gid else gid }.distinct()
                } else {
                    decoded.sourceGroupIds
                }
                if (nextSel != decoded.selected || nextMembers != decoded.memberRefs || nextSources != decoded.sourceGroupIds) {
                    db.policyGroupDao().update(
                        encodePolicyGroup(
                            decoded.copy(
                                selected = nextSel,
                                memberRefs = nextMembers,
                                sourceGroupIds = nextSources,
                            ),
                        ),
                    )
                }
            }
        }
    }

    // DataStore does not participate in Room rollbacks. Compute the candidate
    // without publishing its node IDs until the database transaction succeeds.
    private suspend fun publishOverrideRemap(remap: Map<Long, Long>) {
        if (remap.isEmpty()) return
        settings.update { current ->
            val next = remapOverrideJson(current.overrideJson, remap)
            if (next == current.overrideJson) current else current.copy(overrideJson = next)
        }
    }

    suspend fun deletePolicyGroup(id: Long) = withContext(Dispatchers.IO) {
        db.policyGroupDao().deleteById(id)
        if (db.policyGroupDao().count() == 0) {
            settings.update { it.copy(policyGroupsEnabled = false) }
        }
    }

    suspend fun updatePolicyGroupSelection(
        groupTag: String,
        targetRef: String,
        originGroupId: Long = 0L,
    ) = withContext(Dispatchers.IO) {
        db.policyGroupDao().updateSelectedForOrigin(groupTag, targetRef, originGroupId.coerceAtLeast(0L))
    }

    internal suspend fun applyDefaultPolicyGroups(template: PolicyTemplate) = withContext(Dispatchers.IO) {
        settings.withWriteLock { live, publish ->
            db.withTransaction {
                val groups = db.policyGroupDao()
                check(groups.getByOriginGroup(0L) == template.previous) {
                    "Policy groups changed while applying the template"
                }
                groups.deleteByOriginGroup(0L)
                val entities = template.groups.mapIndexed { index, group ->
                    encodePolicyGroup(group.copy(id = 0L, orderIndex = index, originGroupId = 0L))
                }
                groups.insertAll(entities)
                val rules = db.routingRuleDao()
                rules.getByOriginGroup(0L).forEach { rule ->
                    val updated = template.bindRule(rule)
                    if (updated != rule) rules.update(updated)
                }
                publish(live.copy(policyGroupsEnabled = true))
            }
        }
    }

    /**
     * Atomically replaces groups, profiles, routing rules, and optional policy groups from a verified cloud sync snapshot.
     * Reconciles active group/profile selection so the UI never points to deleted IDs.
     */
    suspend fun replaceAllFromSync(
        groups: List<ProxyGroupEntity>,
        profiles: List<ProxyProfileEntity>,
        rules: List<RoutingRuleEntity>,
        policyGroups: List<com.hacrubin.hacbox.data.db.PolicyGroupEntity>? = null,
        routingProfiles: List<com.hacrubin.hacbox.data.db.RoutingProfileEntity>? = null,
    ) = withContext(Dispatchers.IO) {
        replaceSelectiveFromSync(
            groupsAndProfiles = groups to profiles,
            rules = rules,
            policyGroups = policyGroups,
            routingProfiles = routingProfiles,
            customRuleSets = null,
        )
    }

    data class SyncDbSnapshot(
        val groups: List<ProxyGroupEntity>,
        val profiles: List<ProxyProfileEntity>,
        val rules: List<RoutingRuleEntity>,
        val routingProfiles: List<com.hacrubin.hacbox.data.db.RoutingProfileEntity>,
        val policyGroups: List<com.hacrubin.hacbox.data.model.PolicyGroupDto>,
        val customRuleSets: List<com.hacrubin.hacbox.data.db.CustomRuleSetEntity>,
    )

    data class SyncTransactionPlan(
        val outcome: com.hacrubin.hacbox.data.sync.SelectivePullOutcome,
        val customRuleSets: List<com.hacrubin.hacbox.data.db.CustomRuleSetEntity>? = null,
        val candidateAvailableRuleSets: Set<String>? = null,
        val deferredMissingRuleSets: Set<String> = emptySet(),
        val liveSettingsBeforeCommit: AppSettings,
        val finalSettingsBuilder: (
            insertedGroupIds: List<Long>,
            insertedProfileByGroup: Map<Long, List<Long>>,
            nodeRec: com.hacrubin.hacbox.data.sync.PreservedNodeReconciliation?,
            groupRec: com.hacrubin.hacbox.data.sync.PreservedGroupReconciliation?,
        ) -> Pair<AppSettings, String?>,
    )

    data class SyncCommitResult(
        val txId: String,
        val usedGroupsForPull: List<ProxyGroupEntity>,
        val usedProfilesForPull: List<ProxyProfileEntity>,
        val appliedOutcome: com.hacrubin.hacbox.data.sync.SelectivePullOutcome,
        val insertedGroupIds: List<Long>,
        val insertedProfileByGroup: Map<Long, List<Long>>,
        val insertedGroups: List<ProxyGroupEntity>,
        val insertedProfiles: List<ProxyProfileEntity>,
        val nodeRec: com.hacrubin.hacbox.data.sync.PreservedNodeReconciliation?,
        val groupRec: com.hacrubin.hacbox.data.sync.PreservedGroupReconciliation?,
        val finalSettings: AppSettings,
        val conflictWarning: String?,
        val postDbSignature: String,
    )

    suspend fun getLastCommittedSyncTxId(): String = withContext(Dispatchers.IO) {
        db.syncTxDao().get()?.lastCommittedTxId.orEmpty()
    }

    /**
     * P2-05: Reads all sync-relevant Room tables inside one consistent database transaction so
     * concurrent subscription refreshes never produce a mixed old-profiles / new-rules push snapshot.
     */
    suspend fun readSyncSnapshot(): SyncDbSnapshot = withContext(Dispatchers.IO) {
        db.withTransaction { readSyncSnapshotLocked() }
    }

    private suspend fun readSyncSnapshotLocked(): SyncDbSnapshot = SyncDbSnapshot(
        groups = db.groupDao().getAll(),
        profiles = db.profileDao().getAll(),
        rules = db.routingRuleDao().getAll(),
        routingProfiles = db.routingProfileDao().getAll(),
        policyGroups = db.policyGroupDao().getAll().map(::decodePolicyGroup),
        customRuleSets = db.customRuleSetDao().getAll(),
    )

    private data class SelectiveRowsWriteResult(
        val previousGroups: List<ProxyGroupEntity>,
        val previousProfiles: List<ProxyProfileEntity>,
        val insertedGroupIds: List<Long>,
        val insertedProfileByGroup: Map<Long, List<Long>>,
        val insertedGroups: List<ProxyGroupEntity>,
        val insertedProfiles: List<ProxyProfileEntity>,
        val nodeRec: com.hacrubin.hacbox.data.sync.PreservedNodeReconciliation?,
        val groupRec: com.hacrubin.hacbox.data.sync.PreservedGroupReconciliation?,
    )

    private suspend fun applySelectiveSyncRowsLocked(
        groupsAndProfiles: Pair<List<ProxyGroupEntity>, List<ProxyProfileEntity>>?,
        rules: List<RoutingRuleEntity>?,
        globalRulesOnly: Boolean,
        restoredSubRuleGroupIds: Set<Long> = emptySet(),
        groupMetadataUpgrades: List<ProxyGroupEntity> = emptyList(),
        policyGroups: List<com.hacrubin.hacbox.data.db.PolicyGroupEntity>?,
        globalPolicyGroupsOnly: Boolean,
        routingProfiles: List<com.hacrubin.hacbox.data.db.RoutingProfileEntity>?,
        customRuleSets: List<com.hacrubin.hacbox.data.db.CustomRuleSetEntity>?,
    ): SelectiveRowsWriteResult {
        val insertedGroupIds = mutableListOf<Long>()
        val insertedProfileByGroup = LinkedHashMap<Long, MutableList<Long>>()
        val profileIdMap = HashMap<Long, Long>()
        val groupIdMap = HashMap<Long, Long>()

        if (routingProfiles != null) {
            db.routingProfileDao().deleteAll()
            val normalizedRps = if (routingProfiles.any { it.id == com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID }) {
                routingProfiles
            } else {
                listOf(
                    com.hacrubin.hacbox.data.db.RoutingProfileEntity(
                        id = com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID,
                        name = "Default",
                        defaultOutbound = "proxy",
                        orderIndex = 0,
                    ),
                ) + routingProfiles
            }
            db.routingProfileDao().upsertAll(normalizedRps)
        } else if (rules != null && db.routingProfileDao().getById(com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID) == null) {
            db.routingProfileDao().upsert(
                com.hacrubin.hacbox.data.db.RoutingProfileEntity(
                    id = com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID,
                    name = "Default",
                    defaultOutbound = "proxy",
                    orderIndex = 0,
                ),
            )
        }

        var previousProfiles = emptyList<ProxyProfileEntity>()
        var previousGroups = emptyList<ProxyGroupEntity>()
        val insertedGroups = mutableListOf<ProxyGroupEntity>()
        val insertedProfiles = mutableListOf<ProxyProfileEntity>()
        if (groupsAndProfiles != null) {
            previousProfiles = db.profileDao().getAll()
            previousGroups = db.groupDao().getAll()
            val (groups, profiles) = groupsAndProfiles
            db.groupDao().deleteAll()
            val effectiveGroups = if (groups.isEmpty()) {
                listOf(
                    ProxyGroupEntity(
                        id = 1L,
                        name = "Default",
                        type = GroupType.MANUAL.name,
                        orderIndex = 0,
                    ),
                )
            } else {
                groups
            }
            effectiveGroups.forEachIndexed { idx, grp ->
                val toInsert = grp.copy(orderIndex = if (grp.orderIndex >= 0) grp.orderIndex else idx)
                val newId = db.groupDao().insert(toInsert)
                if (grp.id > 0L) {
                    groupIdMap[grp.id] = newId
                }
                insertedGroupIds += newId
                insertedGroups += toInsert.copy(id = newId)
                insertedProfileByGroup.getOrPut(newId) { mutableListOf() }
            }

            val fallbackGroupId = insertedGroupIds.first()
            val mappedProfiles = profiles.mapIndexed { idx, p ->
                val resolvedGroupId = groupIdMap[p.groupId] ?: fallbackGroupId
                p.copy(
                    groupId = resolvedGroupId,
                    orderIndex = if (p.orderIndex >= 0) p.orderIndex else idx,
                )
            }
            if (mappedProfiles.isNotEmpty()) {
                val ids = db.profileDao().insertAll(mappedProfiles)
                mappedProfiles.forEachIndexed { i, p ->
                    val newPid = ids.getOrNull(i) ?: p.id
                    if (newPid > 0L) {
                        if (p.id > 0L && p.id != newPid) {
                            profileIdMap[p.id] = newPid
                        }
                        insertedProfileByGroup.getOrPut(p.groupId) { mutableListOf() }.add(newPid)
                        insertedProfiles += p.copy(id = newPid)
                    }
                }
            }
        }

        if (groupMetadataUpgrades.isNotEmpty() && groupsAndProfiles == null) {
            groupMetadataUpgrades.forEach { upgraded ->
                val cur = db.groupDao().getById(upgraded.id) ?: return@forEach
                db.groupDao().update(
                    cur.copy(
                        importMode = upgraded.importMode,
                        finalOutbound = upgraded.finalOutbound,
                        pendingSyncRouting = false,
                    ),
                )
            }
        }

        if (rules != null) {
            if (globalRulesOnly) {
                db.routingRuleDao().deleteByOriginGroup(0L)
                restoredSubRuleGroupIds.forEach { gid ->
                    if (gid > 0L) db.routingRuleDao().deleteByOriginGroup(gid)
                }
            } else {
                db.routingRuleDao().deleteAll()
            }
            // Explicit keys can collide with keys allocated for earlier id=0 rows in this batch.
            val allocateRuleIds = globalRulesOnly || rules.any { it.id <= 0L } ||
                rules.distinctBy { it.id }.size != rules.size
            rules.forEachIndexed { idx, r ->
                if (globalRulesOnly && r.originGroupId > 0L && r.originGroupId !in restoredSubRuleGroupIds) return@forEachIndexed
                val mappedOrigin = if (r.originGroupId > 0L) groupIdMap[r.originGroupId] ?: r.originGroupId else 0L
                val safeId = if (allocateRuleIds) 0L else r.id
                db.routingRuleDao().insert(
                    r.copy(
                        // Allocate fresh auto-generated primary keys during selective global-rule restore
                        // or duplicate-ID fallback so OnConflictStrategy.REPLACE can never silently overwrite rules.
                        id = safeId,
                        originGroupId = mappedOrigin,
                        orderIndex = if (r.orderIndex >= 0) r.orderIndex else idx,
                    ),
                )
            }
        }

        if (policyGroups != null) {
            if (globalPolicyGroupsOnly) {
                db.policyGroupDao().deleteByOriginGroup(0L)
            } else {
                db.policyGroupDao().deleteAll()
            }
            val filteredGroups = if (globalPolicyGroupsOnly) {
                // Only fill missing scopes of a split restore. Never replace a local subscription's groups.
                val occupied = db.policyGroupDao().getAll().mapTo(hashSetOf()) { it.originGroupId }
                policyGroups.filter { it.originGroupId == 0L || it.originGroupId !in occupied }
            } else {
                policyGroups
            }
            if (filteredGroups.isNotEmpty()) {
                db.policyGroupDao().insertAll(
                    filteredGroups.mapIndexed { idx, pg ->
                        val mappedOrigin = if (pg.originGroupId > 0L) groupIdMap[pg.originGroupId] ?: pg.originGroupId else 0L
                        pg.copy(
                            id = 0L,
                            originGroupId = mappedOrigin,
                            orderIndex = if (pg.orderIndex >= 0) pg.orderIndex else idx,
                        )
                    },
                )
            }
        }

        if (customRuleSets != null) {
            db.customRuleSetDao().deleteAll()
            if (customRuleSets.isNotEmpty()) {
                db.customRuleSetDao().upsertAll(customRuleSets)
            }
        }

        val changedGroupIds = groupIdMap.filter { (oldId, newId) -> oldId != newId }
        if (profileIdMap.isNotEmpty() || changedGroupIds.isNotEmpty()) {
            remapNodeReferencesLocked(
                profileIdMap = profileIdMap,
                groupIdMap = changedGroupIds,
                remapRules = rules != null,
                remapPolicyGroups = policyGroups != null,
            )
        }
        val groupRec = if (groupsAndProfiles != null) {
            com.hacrubin.hacbox.data.sync.CloudSyncEngine.reconcilePreservedGroupRefs(
                previousGroups = previousGroups,
                newGroups = insertedGroups,
            )
        } else {
            null
        }
        val nodeRec = if (groupsAndProfiles != null) {
            com.hacrubin.hacbox.data.sync.CloudSyncEngine.reconcilePreservedNodeRefs(
                previousProfiles = previousProfiles,
                newProfiles = insertedProfiles,
                groupRec = groupRec,
                previousGroups = previousGroups,
                newGroups = insertedGroups,
            )
        } else {
            null
        }
        if (nodeRec != null && groupRec != null && (rules == null || policyGroups == null)) {
            if (rules == null) {
                db.routingRuleDao().getAll().forEach { r ->
                    val mappedOrigin = groupRec.remapOriginGroupId(r.originGroupId)
                    if (mappedOrigin == null) {
                        // Old FULL_CONFIG subscription was removed or its group ID was reassigned to a different subscription.
                        db.routingRuleDao().delete(r)
                    } else {
                        val nextOb = nodeRec.reconcileRuleOutbound(r.outbound)
                        if (mappedOrigin != r.originGroupId || nextOb != r.outbound) {
                            db.routingRuleDao().update(r.copy(originGroupId = mappedOrigin, outbound = nextOb))
                        }
                    }
                }
            }
            if (policyGroups == null) {
                // P1-05: Recompute the full policy_groups set in memory and replace atomically
                // inside the transaction so swapping originGroupIds across two same-tag groups
                // (e.g. Auto/7 <-> Auto/9) never trips the UNIQUE(tag, originGroupId) index.
                val existingPgs = db.policyGroupDao().getAll()
                val seenKey = HashSet<Pair<String, Long>>(existingPgs.size)
                val nextPgs = ArrayList(existingPgs.take(0))
                for (pg in existingPgs) {
                    val mappedOrigin = groupRec.remapOriginGroupId(pg.originGroupId) ?: continue
                    val decoded = decodePolicyGroup(pg).copy(originGroupId = mappedOrigin)
                    val updated = nodeRec.reconcilePolicyGroup(decoded, groupRec)
                    val encoded = encodePolicyGroup(updated)
                    if (seenKey.add(encoded.tag to encoded.originGroupId)) {
                        nextPgs += encoded
                    }
                }
                if (nextPgs != existingPgs) {
                    db.policyGroupDao().deleteAll()
                    if (nextPgs.isNotEmpty()) {
                        db.policyGroupDao().insertAll(nextPgs)
                    }
                }
            }
        }
        return SelectiveRowsWriteResult(
            previousGroups = previousGroups,
            previousProfiles = previousProfiles,
            insertedGroupIds = insertedGroupIds,
            insertedProfileByGroup = insertedProfileByGroup,
            insertedGroups = insertedGroups,
            insertedProfiles = insertedProfiles,
            nodeRec = nodeRec,
            groupRec = groupRec,
        )
    }

    /**
     * P1-01, P1-02, P1-03, P1-04 & P1-05: Atomically re-reads LIVE Room groups/profiles/rule-sets
     * inside the SQLite write transaction, recomputes sync node mappings against live IDs AND live
     * settings, persists `SyncTxStateEntity(txId)` inside the SAME SQLite transaction, validates
     * required rule-sets against the EXACT final candidate settings BEFORE publishing any files or
     * committing SQLite, and invokes [beforeSqlCommit] right before SQLite commits.
     */
    suspend fun commitSelectiveSyncAtomically(
        txId: String,
        prepareInTransaction: suspend (SyncDbSnapshot) -> SyncTransactionPlan,
        beforeSqlCommit: suspend (SyncCommitResult, SyncDbSnapshot) -> Unit = { _, _ -> },
    ): SyncCommitResult = withContext(Dispatchers.IO) {
        db.withTransaction {
            val liveSnap = readSyncSnapshotLocked()
            val plan = prepareInTransaction(liveSnap)
            val outcome = plan.outcome
            val writeRes = applySelectiveSyncRowsLocked(
                groupsAndProfiles = outcome.groupsAndProfiles,
                rules = outcome.rules,
                globalRulesOnly = outcome.globalRulesOnly,
                restoredSubRuleGroupIds = outcome.restoredSubRuleGroupIds,
                groupMetadataUpgrades = outcome.groupMetadataUpgrades,
                policyGroups = outcome.policyGroups?.map(::encodePolicyGroup),
                globalPolicyGroupsOnly = outcome.globalPolicyGroupsOnly,
                routingProfiles = outcome.routingProfiles,
                customRuleSets = plan.customRuleSets,
            )
            // P1-03: Persist authoritative Room transaction commit marker inside the SAME transaction.
            db.syncTxDao().upsert(
                com.hacrubin.hacbox.data.db.SyncTxStateEntity(
                    id = com.hacrubin.hacbox.data.db.SyncTxStateEntity.SINGLETON_ID,
                    lastCommittedTxId = txId,
                    committedAtMs = outcome.settings.syncLastAtMs,
                ),
            )
            val postSnap = readSyncSnapshotLocked()
            val (finalSettings, conflictWarning) = plan.finalSettingsBuilder(
                writeRes.insertedGroupIds,
                writeRes.insertedProfileByGroup,
                writeRes.nodeRec,
                writeRes.groupRec,
            )

            // P1-01 & P1-04 (T20/T21): Validate required rule-sets using the EXACT final settings
            // that will be written to DataStore (never a stale pre-download snapshot!).
            val availableTags = plan.candidateAvailableRuleSets
            val effectiveAvailableTags = if (availableTags != null) {
                availableTags + plan.deferredMissingRuleSets
            } else {
                null
            }
            if (effectiveAvailableTags != null && finalSettings.policyGroupsEnabled) {
                try {
                    checkOverrideRuleSets(
                        CoreBridge.overrideRuleSetsIgnoringMode(finalSettings.overrideJson), effectiveAvailableTags,
                    )
                } catch (e: IllegalStateException) {
                    throw com.hacrubin.hacbox.data.sync.CloudSyncException(
                        com.hacrubin.hacbox.data.sync.CloudSyncErrorCode.INVALID_DATA,
                        e.message ?: "Missing override rule-set after cloud sync",
                    )
                }
            }
            if (effectiveAvailableTags != null && finalSettings.outboundMode == OutboundMode.RULE) {
                val activeProfile = postSnap.profiles.firstOrNull { it.id == finalSettings.selectedProfileId }
                    ?: postSnap.profiles.firstOrNull()
                val activeGroupId = activeProfile?.groupId?.takeIf { it > 0L }
                    ?: finalSettings.selectedGroupId.takeIf { it > 0L }
                    ?: postSnap.groups.firstOrNull()?.id
                    ?: 0L
                val (rawEnabledRules, finalOutbound) = effectiveRoutingForGroup(
                    subGroupId = activeGroupId,
                    policyMode = finalSettings.policyGroupsEnabled,
                    globalProfileId = finalSettings.activeRoutingProfileId,
                )
                val enabledRules = rawEnabledRules.filter {
                    it.enabled && (finalSettings.tailscale.enabled || !it.outbound.trim().equals("ts-ep", ignoreCase = true))
                }
                try {
                    com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder.validateRuleSetDependencies(
                        enabledRules = enabledRules,
                        availableRuleSets = effectiveAvailableTags,
                        finalOutbound = finalOutbound,
                    )
                } catch (e: IllegalStateException) {
                    throw com.hacrubin.hacbox.data.sync.CloudSyncException(
                        com.hacrubin.hacbox.data.sync.CloudSyncErrorCode.INVALID_DATA,
                        e.message ?: "Missing required rule-set after cloud sync",
                    )
                }
            }

            val result = SyncCommitResult(
                txId = txId,
                usedGroupsForPull = liveSnap.groups,
                usedProfilesForPull = liveSnap.profiles,
                appliedOutcome = outcome,
                insertedGroupIds = writeRes.insertedGroupIds,
                insertedProfileByGroup = writeRes.insertedProfileByGroup,
                insertedGroups = writeRes.insertedGroups,
                insertedProfiles = writeRes.insertedProfiles,
                nodeRec = writeRes.nodeRec,
                groupRec = writeRes.groupRec,
                finalSettings = finalSettings,
                conflictWarning = conflictWarning,
                postDbSignature = computeSyncDbSignature(postSnap),
            )
            beforeSqlCommit(result, postSnap)
            // Validate the real topology and file paths while SQLite and the file journal can roll back.
            if (availableTags != null || com.hacrubin.hacbox.data.sync.SyncModuleIds.PER_APP in outcome.appliedModules) {
                validateCandidateConfig(
                    appContext,
                    finalSettings,
                    verifyPolicy = true,
                    allowMissingOverrideNodes = true,
                    deferredRuleSets = plan.deferredMissingRuleSets,
                ).getOrThrow()
            }
            result
        }
    }

    /**
     * Atomically applies only the selected modular cloud sync domains while leaving
     * unselected local domains intact. Reconciles selections and ID remaps when groups/profiles change.
     */
    suspend fun replaceSelectiveFromSync(
        groupsAndProfiles: Pair<List<ProxyGroupEntity>, List<ProxyProfileEntity>>? = null,
        rules: List<RoutingRuleEntity>? = null,
        globalRulesOnly: Boolean = false,
        policyGroups: List<com.hacrubin.hacbox.data.db.PolicyGroupEntity>? = null,
        globalPolicyGroupsOnly: Boolean = false,
        routingProfiles: List<com.hacrubin.hacbox.data.db.RoutingProfileEntity>? = null,
        customRuleSets: List<com.hacrubin.hacbox.data.db.CustomRuleSetEntity>? = null,
    ) = withContext(Dispatchers.IO) {
        if (groupsAndProfiles == null && rules == null && policyGroups == null && routingProfiles == null && customRuleSets == null) {
            return@withContext
        }
        val writeRes = db.withTransaction {
            applySelectiveSyncRowsLocked(
                groupsAndProfiles = groupsAndProfiles,
                rules = rules,
                globalRulesOnly = globalRulesOnly,
                policyGroups = policyGroups,
                globalPolicyGroupsOnly = globalPolicyGroupsOnly,
                routingProfiles = routingProfiles,
                customRuleSets = customRuleSets,
            )
        }
        if (groupsAndProfiles != null) {
            val nodeRec = writeRes.nodeRec
            val groupRec = writeRes.groupRec
            settings.update { cur ->
                if (nodeRec != null && groupRec != null) {
                    val nextSelected = com.hacrubin.hacbox.data.sync.CloudSyncEngine.reconcileSelectedSettings(
                        cur = cur,
                        nodeRec = nodeRec,
                        groupRec = groupRec,
                        insertedGroupIds = writeRes.insertedGroupIds,
                        insertedProfileByGroup = writeRes.insertedProfileByGroup,
                    )
                    // P1-03: Remap confirmed override node refs and drop stale/deleted node IDs.
                    nextSelected.copy(
                        overrideJson = nodeRec.reconcileOverrideJson(nextSelected.overrideJson),
                    )
                } else {
                    cur
                }
            }
        }
    }

    companion object {
        internal fun ownedPolicyScopes(groups: List<ProxyGroupEntity>): Set<Long> =
            groups.filter { it.pendingSyncRouting || it.importMode.equals("FULL_CONFIG", true) }
                .mapTo(hashSetOf()) { it.id }

        // Never borrow a global policy with the same name while a subscription's
        // policy module is still missing. Only the runtime view is blocked.
        internal fun resolveOwnedTarget(ref: String, ownedTags: Set<String>): String {
            val target = ref.trim()
            return if (target.startsWith("pg:") && target.removePrefix("pg:") !in ownedTags) "block" else ref
        }
        private const val LEGACY_DEFAULT_UA = "HacBox/1.0 sing-box/1.14"
        private val DEFAULT_SUBSCRIPTION_UA =
            "HacBox/${BuildConfig.VERSION_NAME} (Prefer ClashMeta Format; clash-verge; mihomo)"
        private const val FALLBACK_CLASH_UA = "clash-verge/v2.0.0"
        private const val FALLBACK_NEKOBOX_UA = "NekoBox/Android/1.3.8 (Prefer ClashMeta Format)"
        private const val FALLBACK_SINGBOX_UA = "sing-box/1.14.6"
        private const val FALLBACK_V2RAYN_UA = "v2rayN/7.0"
        private const val AUTO_UPDATE_FAILURE_BACKOFF_MS = 15L * 60L * 1000L

        private fun isNonFullConfigFormatError(err: Throwable): Boolean {
            val msg = err.message.orEmpty()
            return msg.contains("not a full Clash/Mihomo YAML", ignoreCase = true) ||
                msg.contains("empty subscription content", ignoreCase = true)
        }

        /**
         * Offline JVM fallback aligned with Go 1.26's `regexp/syntax` (RE2) used when
         * [validateBundleDependencies] is invoked directly without the Go `libcore` bridge.
         * Runtime imports via `CoreBridge.parseFullSubscription` are validated directly by Go
         * (`bundle.validatedByCore == true`) and do not invoke this translator.
         */
        internal fun compileGoRe2ForJvm(pattern: String): Pair<Regex?, String?> {
            fun posixToJvm(spec: String): String? {
                val negated = spec.startsWith("^")
                val name = if (negated) spec.substring(1) else spec
                val mapped = when (name) {
                    "alnum" -> "Alnum"
                    "alpha" -> "Alpha"
                    "ascii" -> "ASCII"
                    "blank" -> "Blank"
                    "cntrl" -> "Cntrl"
                    "digit" -> "Digit"
                    "graph" -> "Graph"
                    "lower" -> "Lower"
                    "print" -> "Print"
                    "punct" -> "Punct"
                    "space" -> "Space"
                    "upper" -> "Upper"
                    "xdigit" -> "XDigit"
                    "word" -> return if (negated) "\\W" else "\\w"
                    else -> return null
                }
                return if (negated) "\\P{$mapped}" else "\\p{$mapped}"
            }

            val jvmBuilder = StringBuilder(pattern.length)
            var inClass = false
            var inQuote = false
            var i = 0
            val n = pattern.length
            while (i < n) {
                val c = pattern[i]
                if (inQuote) {
                    if (c == '\\' && i + 1 < n && pattern[i + 1] == 'E') {
                        jvmBuilder.append("\\E")
                        inQuote = false
                        i += 2
                        continue
                    }
                    jvmBuilder.append(c)
                    i++
                    continue
                }
                if (c == '\\') {
                    if (i + 1 >= n) return null to "trailing backslash"
                    val next = pattern[i + 1]
                    if (next == 'Q') {
                        jvmBuilder.append("\\Q")
                        inQuote = true
                        i += 2
                        continue
                    }
                    // Go regexp/syntax octal escapes: \0[0-7]{0,2} or \[1-7][0-7]{1,2}.
                    // A single non-zero digit (\[1-7] not followed by [0-7]), \8, \9, or \k is rejected.
                    if (next == '0' || (next in '1'..'7' && i + 2 < n && pattern[i + 2] in '0'..'7')) {
                        var value = next - '0'
                        var consumed = 2
                        while (consumed < 4 && i + consumed < n && pattern[i + consumed] in '0'..'7') {
                            value = value * 8 + (pattern[i + consumed] - '0')
                            consumed++
                        }
                        jvmBuilder.append("\\u").append(value.toString(16).padStart(4, '0'))
                        i += consumed
                        continue
                    }
                    if (!inClass) {
                        if (next in '1'..'9' || next == 'k') {
                            return null to "backreference \\$next is not supported by RE2"
                        }
                        if (next == 'Z' || next == 'G' || next == 'R' || next == 'X' || next == 'h' || next == 'H' || next == 'V' || next == 'c') {
                            return null to "escape \\$next is not supported by RE2"
                        }
                    }
                    if ((next == 'p' || next == 'P' || next == 'x') && i + 2 < n && pattern[i + 2] == '{') {
                        val close = pattern.indexOf('}', i + 3)
                        if (close < 0) return null to "unterminated \\$next{...} escape"
                        jvmBuilder.append(pattern, i, close + 1)
                        i = close + 1
                        continue
                    }
                    jvmBuilder.append('\\').append(next)
                    i += 2
                    continue
                }
                if (inClass) {
                    if (c == '[' && i + 1 < n && pattern[i + 1] == ':') {
                        val end = pattern.indexOf(":]", i + 2)
                        if (end < 0) return null to "unterminated POSIX character class"
                        val spec = pattern.substring(i + 2, end)
                        val translated = posixToJvm(spec)
                            ?: return null to "unknown POSIX character class [:$spec:]"
                        jvmBuilder.append(translated)
                        i = end + 2
                        continue
                    }
                    if (c == ']') {
                        inClass = false
                    } else if (c == '&' && i + 1 < n && pattern[i + 1] == '&') {
                        return null to "character class intersection && is not supported by RE2"
                    }
                    jvmBuilder.append(c)
                    i++
                    continue
                }
                when (c) {
                    '[' -> {
                        inClass = true
                        jvmBuilder.append('[')
                        if (i + 1 < n && pattern[i + 1] == '^') {
                            jvmBuilder.append('^')
                            i++
                        }
                        if (i + 1 < n && pattern[i + 1] == ']') {
                            jvmBuilder.append(']')
                            i++
                        }
                    }
                    '(' -> {
                        if (i + 1 < n && pattern[i + 1] == '?') {
                            if (i + 2 >= n) return null to "incomplete group (?"
                            val g = pattern[i + 2]
                            when {
                                g == ':' -> jvmBuilder.append(c)
                                (g == 'P' && i + 3 < n && pattern[i + 3] == '<') || g == '<' -> {
                                    val nameStart = if (g == 'P') i + 4 else i + 3
                                    if (nameStart < n && (pattern[nameStart] == '=' || pattern[nameStart] == '!')) {
                                        return null to "lookbehind (?<${pattern[nameStart]} is not supported by RE2"
                                    }
                                    var j = nameStart
                                    while (j < n && pattern[j] != '>') {
                                        val ch = pattern[j]
                                        if (!(ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_')) {
                                            return null to "invalid RE2 named capture group"
                                        }
                                        j++
                                    }
                                    if (j == nameStart || j >= n) {
                                        return null to "unterminated or empty RE2 named capture group"
                                    }
                                    jvmBuilder.append("(?:")
                                    i = j + 1
                                    continue
                                }
                                g in "imsU-" -> {
                                    var j = i + 2
                                    var seenMinus = false
                                    var hasFlag = false
                                    while (j < n && pattern[j] in "imsU-") {
                                        if (pattern[j] == '-') {
                                            if (seenMinus) return null to "invalid duplicate '-' in inline flags"
                                            seenMinus = true
                                        } else {
                                            hasFlag = true
                                        }
                                        j++
                                    }
                                    if (!hasFlag || pattern[j - 1] == '-' || j >= n || (pattern[j] != ':' && pattern[j] != ')')) {
                                        return null to "unsupported group flag syntax near (?${pattern.substring(i + 2, minOf(j + 1, n))}"
                                    }
                                    jvmBuilder.append(c)
                                }
                                else -> return null to "unsupported Perl/JVM group syntax (?$g is not supported by RE2"
                            }
                        } else {
                            jvmBuilder.append(c)
                        }
                    }
                    '{' -> {
                        var j = i + 1
                        var hasMin = false
                        while (j < n && pattern[j] in '0'..'9') {
                            hasMin = true
                            j++
                        }
                        if (hasMin && j < n && pattern[j] == ',') {
                            j++
                            while (j < n && pattern[j] in '0'..'9') j++
                        }
                        if (hasMin && j < n && pattern[j] == '}') {
                            if (j + 1 < n && pattern[j + 1] == '+') {
                                return null to "possessive quantifier ${pattern.substring(i, j + 1)}+ is not supported by RE2"
                            }
                            jvmBuilder.append(pattern, i, j + 1)
                            i = j + 1
                            continue
                        }
                        jvmBuilder.append(c)
                    }
                    '*', '+', '?' -> {
                        if (i + 1 < n && pattern[i + 1] == '+') {
                            return null to "possessive quantifier ${c}+ is not supported by RE2"
                        }
                        jvmBuilder.append(c)
                    }
                    else -> jvmBuilder.append(c)
                }
                i++
            }
            return runCatching { Regex(jvmBuilder.toString()) to null }
                .getOrElse { null to (it.message ?: "invalid regex") }
        }

        internal fun matchesGroupFilters(name: String, includeRegex: String, excludeRegex: String): Boolean {
            val inc = includeRegex.trim()
            if (inc.isNotEmpty()) {
                val (re, err) = compileGoRe2ForJvm(inc)
                if (err != null || re == null || !re.containsMatchIn(name)) return false
            }
            val exc = excludeRegex.trim()
            if (exc.isNotEmpty()) {
                val (re, err) = compileGoRe2ForJvm(exc)
                if (err != null || re == null || re.containsMatchIn(name)) return false
            }
            return true
        }

        private fun isBuiltinDetourTarget(raw: String): Boolean =
            when (raw.trim().uppercase()) {
                "DIRECT", "PASS" -> true
                else -> false
            }

        private fun isBuiltinGroupKeyword(raw: String): Boolean =
            when (raw.trim().uppercase()) {
                "DIRECT", "PASS", "REJECT", "REJECT-DROP", "BLOCK" -> true
                else -> false
            }

        /**
         * Validates three invariants before persisting a FULL_CONFIG bundle:
         * 1. Every non-empty policy-group includeRegex / excludeRegex compiles cleanly.
         * 2. The full explicit proxy-detour & policy-group dependency graph is acyclic (a valid
         *    sibling never masks an explicit cycle).
         * 3. Every explicit dialer-proxy / detour resolves to a concrete node, a policy group with
         *    at least one non-cyclic resolvable target, or built-in DIRECT/PASS.
         * Returns null when valid, or an error reason.
         */
        internal fun validateBundleDependencies(
            proxies: List<ParsedFullProxyDto>,
            policyGroups: List<ParsedFullPolicyGroupDto>,
        ): String? {
            if (proxies.isEmpty() && policyGroups.isEmpty()) return null
            val nodeByName = LinkedHashMap<String, ParsedFullProxyDto>(proxies.size)
            proxies.forEach { p -> nodeByName.putIfAbsent(p.name, p) }
            val groupByTag = LinkedHashMap<String, ParsedFullPolicyGroupDto>(policyGroups.size)
            val compiledInclude = HashMap<String, Regex>(policyGroups.size)
            val compiledExclude = HashMap<String, Regex>(policyGroups.size)
            for (pg in policyGroups) {
                groupByTag.putIfAbsent(pg.tag, pg)
                val rawInc = pg.includeRegex.trim()
                if (rawInc.isNotEmpty()) {
                    val (re, reason) = compileGoRe2ForJvm(rawInc)
                    if (reason != null || re == null) {
                        return "Invalid include regex in policy group \"${pg.tag}\": ${reason ?: "invalid regex"}"
                    }
                    compiledInclude[pg.tag] = re
                }
                val rawExc = pg.excludeRegex.trim()
                if (rawExc.isNotEmpty()) {
                    val (re, reason) = compileGoRe2ForJvm(rawExc)
                    if (reason != null || re == null) {
                        return "Invalid exclude regex in policy group \"${pg.tag}\": ${reason ?: "invalid regex"}"
                    }
                    compiledExclude[pg.tag] = re
                }
            }

            // Phase 1: Full 3-color DFS across ALL explicit edges (proxy -> detour, group -> explicit member).
            val color = HashMap<String, Int>(nodeByName.size + groupByTag.size)
            fun dfsCycle(vertex: String): String? {
                color[vertex] = 1
                if (vertex.startsWith("P:")) {
                    val bp = nodeByName[vertex.removePrefix("P:")]
                    val target = bp?.dialerProxyName?.trim().orEmpty()
                    if (target.isNotEmpty() && !isBuiltinDetourTarget(target)) {
                        val idxTarget = bp?.dialerProxyIndex?.let { proxies.getOrNull(it)?.name }
                        val next = when {
                            idxTarget != null -> "P:$idxTarget"
                            target.startsWith("pg:") -> {
                                val tag = target.removePrefix("pg:")
                                if (groupByTag.containsKey(tag)) "G:$tag" else ""
                            }
                            groupByTag.containsKey(target) -> "G:$target"
                            nodeByName.containsKey(target) -> "P:$target"
                            else -> ""
                        }
                        if (next.isNotEmpty()) {
                            when (color[next] ?: 0) {
                                1 -> return "Circular outbound dependency detected: $vertex -> $next"
                                0 -> dfsCycle(next)?.let { return it }
                            }
                        }
                    }
                } else if (vertex.startsWith("G:")) {
                    val pg = groupByTag[vertex.removePrefix("G:")]
                    if (pg != null) {
                        val explicitCount = (pg.members.size - pg.providerMemberIndices.size).coerceAtLeast(0)
                        for (rawMember in pg.members.take(explicitCount)) {
                            val m = rawMember.trim()
                            if (m.isEmpty() || isBuiltinGroupKeyword(m)) continue
                            val next = when {
                                m.startsWith("pg:") -> {
                                    val subTag = m.removePrefix("pg:")
                                    if (groupByTag.containsKey(subTag)) "G:$subTag" else ""
                                }
                                groupByTag.containsKey(m) -> "G:$m"
                                nodeByName.containsKey(m) -> "P:$m"
                                else -> ""
                            }
                            if (next.isNotEmpty()) {
                                when (color[next] ?: 0) {
                                    1 -> return "Circular outbound dependency detected: $vertex -> $next"
                                    0 -> dfsCycle(next)?.let { return it }
                                }
                            }
                        }
                        for (proxyIdx in pg.providerMemberIndices) {
                            val p = proxies.getOrNull(proxyIdx) ?: continue
                            val next = "P:${p.name}"
                            when (color[next] ?: 0) {
                                1 -> return "Circular outbound dependency detected: $vertex -> $next"
                                0 -> dfsCycle(next)?.let { return it }
                            }
                        }
                    }
                }
                color[vertex] = 2
                return null
            }
            for (pg in policyGroups) {
                val v = "G:${pg.tag}"
                if ((color[v] ?: 0) == 0) {
                    dfsCycle(v)?.let { return it }
                }
            }
            for (p in proxies) {
                val v = "P:${p.name}"
                if ((color[v] ?: 0) == 0) {
                    dfsCycle(v)?.let { return it }
                }
            }

            // Phase 2: Verify every explicit detour resolves to at least one concrete non-cyclic target.
            lateinit var proxyResolvesCleanly: (ParsedFullProxyDto, MutableSet<String>, MutableSet<String>) -> Boolean
            lateinit var groupHasResolvableTarget: (String, MutableSet<String>, MutableSet<String>) -> Boolean

            groupHasResolvableTarget = { tag, ancestors, blockedGroups ->
                if (!blockedGroups.add(tag)) {
                    false
                } else {
                    try {
                        val pg = groupByTag[tag]
                        if (pg == null) {
                            false
                        } else {
                            var found = false
                            val explicitCount = (pg.members.size - pg.providerMemberIndices.size).coerceAtLeast(0)
                            for (rawMember in pg.members.take(explicitCount)) {
                                val m = rawMember.trim()
                                if (m.isEmpty()) continue
                                if (isBuiltinDetourTarget(m)) {
                                    found = true
                                    break
                                }
                                if (m.startsWith("pg:")) {
                                    if (groupHasResolvableTarget(m.removePrefix("pg:"), ancestors, blockedGroups)) {
                                        found = true
                                        break
                                    }
                                    continue
                                }
                                if (groupByTag.containsKey(m)) {
                                    if (groupHasResolvableTarget(m, ancestors, blockedGroups)) {
                                        found = true
                                        break
                                    }
                                    continue
                                }
                                val memberProxy = nodeByName[m]
                                if (memberProxy != null && m !in ancestors && proxyResolvesCleanly(memberProxy, ancestors, blockedGroups)) {
                                    found = true
                                    break
                                }
                            }
                            if (!found) {
                                for (proxyIdx in pg.providerMemberIndices) {
                                    val memberProxy = proxies.getOrNull(proxyIdx) ?: continue
                                    if (memberProxy.name !in ancestors && proxyResolvesCleanly(memberProxy, ancestors, blockedGroups)) {
                                        found = true
                                        break
                                    }
                                }
                            }
                            if (!found && pg.includeAllNodes) {
                                val incRe = compiledInclude[pg.tag]
                                val excRe = compiledExclude[pg.tag]
                                for (p in proxies) {
                                    if (p.name in ancestors) continue
                                    val matchName = p.config.sourceName.trim().ifEmpty { p.name }
                                    if (incRe != null && !incRe.containsMatchIn(matchName)) continue
                                    if (excRe != null && excRe.containsMatchIn(matchName)) continue
                                    if (proxyResolvesCleanly(p, ancestors, blockedGroups)) {
                                        found = true
                                        break
                                    }
                                }
                            }
                            found
                        }
                    } finally {
                        blockedGroups.remove(tag)
                    }
                }
            }

            proxyResolvesCleanly = { bp, ancestors, blockedGroups ->
                val target = bp.dialerProxyName.trim()
                when {
                    target.isEmpty() || isBuiltinDetourTarget(target) -> true
                    bp.name in ancestors -> false
                    else -> {
                        ancestors.add(bp.name)
                        try {
                            val idxNode = bp.dialerProxyIndex?.let { proxies.getOrNull(it) }
                            when {
                                idxNode != null ->
                                    idxNode.name !in ancestors && proxyResolvesCleanly(idxNode, ancestors, blockedGroups)
                                target.startsWith("pg:") ->
                                    groupHasResolvableTarget(target.removePrefix("pg:"), ancestors, blockedGroups)
                                groupByTag.containsKey(target) ->
                                    groupHasResolvableTarget(target, ancestors, blockedGroups)
                                nodeByName.containsKey(target) ->
                                    target !in ancestors && proxyResolvesCleanly(nodeByName.getValue(target), ancestors, blockedGroups)
                                else -> false
                            }
                        } finally {
                            ancestors.remove(bp.name)
                        }
                    }
                }
            }

            for (p in proxies) {
                val target = p.dialerProxyName.trim()
                if (target.isEmpty() || isBuiltinDetourTarget(target)) continue
                val ancestors = hashSetOf(p.name)
                val idxNode = p.dialerProxyIndex?.let { proxies.getOrNull(it) }
                when {
                    idxNode != null -> {
                        if (!proxyResolvesCleanly(idxNode, ancestors, hashSetOf())) {
                            return "Unresolved detour dependency: proxy \"${p.name}\" chain through \"$target\" has no valid target"
                        }
                    }
                    target.startsWith("pg:") -> {
                        val tag = target.removePrefix("pg:")
                        if (!groupByTag.containsKey(tag)) {
                            return "Unresolved detour dependency: proxy \"${p.name}\" requires missing policy group \"$tag\""
                        }
                        if (!groupHasResolvableTarget(tag, ancestors, hashSetOf())) {
                            return "Unresolved detour dependency: proxy \"${p.name}\" requires policy group \"$tag\" with no valid members"
                        }
                    }
                    groupByTag.containsKey(target) -> {
                        if (!groupHasResolvableTarget(target, ancestors, hashSetOf())) {
                            return "Unresolved detour dependency: proxy \"${p.name}\" requires policy group \"$target\" with no valid members"
                        }
                    }
                    nodeByName.containsKey(target) -> {
                        if (!proxyResolvesCleanly(nodeByName.getValue(target), ancestors, hashSetOf())) {
                            return "Unresolved detour dependency: proxy \"${p.name}\" chain through \"$target\" has no valid target"
                        }
                    }
                    else ->
                        return "Unresolved detour dependency: proxy \"${p.name}\" requires missing outbound \"$target\""
                }
            }
            return null
        }

        private fun formatDetourSourceLabel(provider: String): String {
            val trimmed = provider.trim()
            return if (trimmed.isNotEmpty()) "provider \"$trimmed\"" else "inline config"
        }

        /**
         * Blocks a subscription refresh from silently rebinding an existing proxy's same-named
         * `dialer-proxy` / `detour` across sources (e.g. provider B -> provider A or inline when
         * B's original entry disappears) or switching between a node and a policy group.
         * First-time imports, newly added nodes, explicit name edits, and explicit `pg:`/`node:`
         * references remain permitted.
         */
        internal fun validateRefreshDetourStability(
            existingProfiles: List<ProxyProfileEntity>,
            proxies: List<ParsedFullProxyDto>,
            policyGroups: List<ParsedFullPolicyGroupDto>,
            existingPolicyGroups: List<com.hacrubin.hacbox.data.model.PolicyGroupDto> = emptyList(),
        ): String? {
            if (existingProfiles.isEmpty() || proxies.isEmpty()) return null
            val preview = proxies.mapIndexed { idx, p ->
                val rawCfg = p.config
                val cfg = if (p.providerName.isNotBlank() && rawCfg.sourceProvider.isBlank()) {
                    rawCfg.copy(sourceProvider = p.providerName, sourceName = rawCfg.sourceName.ifBlank { p.name })
                } else {
                    rawCfg
                }
                ProxyProfileEntity(
                    id = (idx + 1).toLong(),
                    groupId = existingProfiles.first().groupId,
                    name = p.name.ifBlank { cfg.server.ifBlank { "Node ${idx + 1}" } },
                    protocol = cfg.protocol.name,
                    server = cfg.server,
                    serverPort = cfg.serverPort,
                    configJson = remapJson.encodeToString(ProxyConfig.serializer(), cfg),
                    orderIndex = idx,
                )
            }
            val remap = buildProfileIdRemap(existingProfiles, preview)

            val existingById = existingProfiles.associateBy { it.id }
            val existingCfgById = existingProfiles.associate { entity ->
                entity.id to (runCatching { remapJson.decodeFromString<ProxyConfig>(entity.configJson) }.getOrNull() ?: ProxyConfig())
            }
            val groupTags = policyGroups.mapTo(HashSet()) { it.tag }
            val newNameToIdx = LinkedHashMap<String, Int>(proxies.size)
            proxies.forEachIndexed { idx, bp -> newNameToIdx.putIfAbsent(bp.name, idx) }

            if (remap.isNotEmpty()) {
                for (oldP in existingProfiles) {
                    val oldCfg = existingCfgById[oldP.id] ?: continue
                    val oldDetour = oldCfg.detourRef.trim()
                    if (oldDetour.isEmpty()) continue
                    val newSynthId = remap[oldP.id] ?: continue
                    val newIdx = (newSynthId - 1L).toInt()
                    if (newIdx !in proxies.indices) continue
                    val bp = proxies[newIdx]
                    val rawTarget = bp.dialerProxyName.trim()
                    if (rawTarget.isEmpty() ||
                        isBuiltinGroupKeyword(rawTarget) ||
                        rawTarget.startsWith("pg:") ||
                        rawTarget.startsWith("node:")
                    ) {
                        continue
                    }

                    var resolvedNodeIdx = -1
                    var resolvedGroupTag = ""
                    val explicitIdx = bp.dialerProxyIndex
                    if (explicitIdx != null && explicitIdx in proxies.indices) {
                        resolvedNodeIdx = explicitIdx
                    } else if (rawTarget in groupTags) {
                        resolvedGroupTag = rawTarget
                    } else {
                        newNameToIdx[rawTarget]?.let { resolvedNodeIdx = it }
                    }

                    if (oldDetour.startsWith("pg:")) {
                        val oldTag = oldDetour.removePrefix("pg:").trim()
                        if (oldTag.isNotEmpty() && rawTarget == oldTag && resolvedGroupTag != oldTag && resolvedNodeIdx >= 0) {
                            val targetProxy = proxies[resolvedNodeIdx]
                            val newProv = targetProxy.providerName.trim().ifEmpty { targetProxy.config.sourceProvider.trim() }
                            return "Detour dependency for proxy \"${bp.name}\" (\"$rawTarget\") shifted from policy group \"$oldTag\" to node in ${formatDetourSourceLabel(newProv)}; existing configuration preserved"
                        }
                        continue
                    }
                    if (oldDetour.startsWith("node:")) {
                        val oldTargetId = oldDetour.removePrefix("node:").trim().toLongOrNull() ?: continue
                        val oldTarget = existingById[oldTargetId] ?: continue
                        val oldTargetCfg = existingCfgById[oldTargetId] ?: continue
                        val oldTargetProv = oldTargetCfg.sourceProvider.trim()
                        val oldTargetRaw = oldTargetCfg.sourceName.trim()
                        val expectedRefName = oldTargetRaw.ifEmpty { oldTarget.name.trim() }
                        if (expectedRefName.isEmpty() || rawTarget != expectedRefName) continue
                        if (resolvedGroupTag.isNotEmpty()) {
                            return "Detour dependency for proxy \"${bp.name}\" (\"$rawTarget\") shifted from node in ${formatDetourSourceLabel(oldTargetProv)} to policy group \"$resolvedGroupTag\"; existing configuration preserved"
                        }
                        if (resolvedNodeIdx >= 0) {
                            val targetProxy = proxies[resolvedNodeIdx]
                            val newTargetProv = targetProxy.providerName.trim().ifEmpty { targetProxy.config.sourceProvider.trim() }
                            val oldTargetKnownProvenance = oldTargetProv.isNotEmpty() || oldTargetRaw.isNotEmpty()
                            if (oldTargetKnownProvenance && newTargetProv != oldTargetProv) {
                                return "Detour dependency for proxy \"${bp.name}\" (\"$rawTarget\") shifted from ${formatDetourSourceLabel(oldTargetProv)} to ${formatDetourSourceLabel(newTargetProv)}; existing configuration preserved"
                            }
                        }
                    }
                }
            }

            if (existingPolicyGroups.isNotEmpty() && policyGroups.isNotEmpty()) {
                val oldPgByTag = existingPolicyGroups.associateBy { it.tag }
                for (pg in policyGroups) {
                    val oldPg = oldPgByTag[pg.tag] ?: continue
                    val explicitCount = (pg.members.size - pg.providerMemberIndices.size).coerceAtLeast(0)
                    if (explicitCount == 0) continue
                    val oldProvsByRaw = HashMap<String, MutableSet<String>>()
                    for (ref in oldPg.memberRefs) {
                        val t = ref.trim()
                        if (!t.startsWith("node:")) continue
                        val pid = t.removePrefix("node:").trim().toLongOrNull() ?: continue
                        val oldTarget = existingById[pid] ?: continue
                        val oldTargetCfg = existingCfgById[pid] ?: continue
                        val prov = oldTargetCfg.sourceProvider.trim()
                        val raw = oldTargetCfg.sourceName.trim()
                        if (prov.isEmpty() && raw.isEmpty()) continue
                        val key = raw.ifEmpty { oldTarget.name.trim() }
                        if (key.isEmpty()) continue
                        oldProvsByRaw.getOrPut(key) { LinkedHashSet() }.add(prov)
                    }
                    if (oldProvsByRaw.isEmpty()) continue
                    for (rawMember in pg.members.take(explicitCount)) {
                        val m = rawMember.trim()
                        if (m.isEmpty() || m in groupTags || isBuiltinGroupKeyword(m) || m.startsWith("pg:") || m.startsWith("node:")) {
                            continue
                        }
                        val prevProvs = oldProvsByRaw[m] ?: continue
                        val idx = newNameToIdx[m] ?: continue
                        val targetProxy = proxies[idx]
                        val newProv = targetProxy.providerName.trim().ifEmpty { targetProxy.config.sourceProvider.trim() }
                        if (newProv !in prevProvs) {
                            val prevLabels = prevProvs.sorted().joinToString("/") { formatDetourSourceLabel(it) }
                            return "Policy group \"${pg.tag}\" explicit member \"$m\" shifted from $prevLabels to ${formatDetourSourceLabel(newProv)}; existing configuration preserved"
                        }
                    }
                }
            }
            return null
        }

        fun normalizeStoredUserAgent(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.equals(LEGACY_DEFAULT_UA, ignoreCase = true)) return ""
            val lower = trimmed.lowercase()
            if (lower.startsWith("hacbox/") &&
                lower.contains("prefer clashmeta format") &&
                lower.contains("sing-box/")
            ) {
                return ""
            }
            if (lower.contains("clash-verge/v2.2.3 mihomo/1.19 sing-box/")) {
                return ""
            }
            return trimmed
        }

        fun isGroupDueForAutoUpdate(
            group: ProxyGroupEntity,
            nowMs: Long,
            lastAttemptMs: Long = 0L,
        ): Boolean {
            if (group.groupType != GroupType.SUBSCRIPTION) return false
            if (!group.autoUpdate || group.subscriptionUrl.isBlank()) return false
            if (lastAttemptMs > 0L && nowMs - lastAttemptMs < AUTO_UPDATE_FAILURE_BACKOFF_MS) return false
            val intervalMs = group.autoUpdateIntervalHours.coerceIn(1, 720) * 3_600_000L
            return nowMs - group.lastUpdatedMs >= intervalMs
        }

        private val INFO_NODE_KEYWORDS = listOf(
            "剩余流量", "套餐到期", "过期时间", "到期时间", "重置流量",
            "官网", "网址", "防失联", "最新地址", "公告", "群组",
            "traffic", "expire", "remaining",
        )
        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "0.0.0.0", "::1", "localhost", "example.com")

        fun isLikelyInfoNode(profile: ProxyProfileEntity): Boolean {
            val host = profile.server.trim().lowercase()
            if (host in LOOPBACK_HOSTS) return true
            val name = profile.name.lowercase()
            return INFO_NODE_KEYWORDS.any { name.contains(it) }
        }

        /**
         * Smart default outbound selection when activating a subscription/group:
         * 1. Remembered last-selected node in this group (if still present)
         * 2. Fastest tested healthy (non-info) node (`latencyMs > 0`)
         * 3. First non-info, non-timed-out (`latencyMs != 0`) node
         * 4. First non-info node, falling back to `profiles.first()`
         */
        fun pickDefaultProfile(
            profiles: List<ProxyProfileEntity>,
            preferredProfileId: Long?,
        ): ProxyProfileEntity? {
            if (profiles.isEmpty()) return null

            if (preferredProfileId != null && preferredProfileId > 0L) {
                profiles.firstOrNull { it.id == preferredProfileId }?.let { return it }
            }

            val selectable = profiles.filter { profile ->
                val config = runCatching { remapJson.decodeFromString<ProxyConfig>(profile.configJson) }.getOrNull()
                config == null || SubscriptionCompat.canSelect(config)
            }.ifEmpty { profiles }
            val realNodes = selectable.filterNot { isLikelyInfoNode(it) }.ifEmpty { selectable }

            realNodes
                .filter { it.latencyMs > 0 }
                .minByOrNull { it.latencyMs }
                ?.let { return it }

            realNodes
                .firstOrNull { it.latencyMs != 0 }
                ?.let { return it }

            return realNodes.first()
        }

        internal fun subscriptionCandidates(
            current: AppSettings,
            groupId: Long,
            incoming: ProxyProfileEntity?,
            active: ProxyProfileEntity?,
            checkDependencies: Boolean,
            remap: Map<Long, Long>,
        ): List<AppSettings> {
            val overrides = remapOverrideJson(current.overrideJson, remap)
            val dependent = active?.takeIf { it.groupId != groupId && (checkDependencies || current.policyGroupsEnabled) }
            return listOfNotNull(incoming, dependent).map { profile ->
                current.copy(
                    selectedProfileId = profile.id,
                    selectedGroupId = profile.groupId,
                    outboundMode = OutboundMode.RULE,
                    overrideJson = overrides,
                )
            }
        }

        private fun remapNodeRef(raw: String, remap: Map<Long, Long>): String {
            val ref = raw.trim()
            if (!ref.startsWith("node:")) return raw
            val oldId = ref.removePrefix("node:").toLongOrNull() ?: return raw
            val newId = remap[oldId] ?: return raw
            return if (newId == oldId) raw else "node:$newId"
        }

        private val rawNodeRefPattern = Regex("""node:(\d+)""")

        /**
         * Returns any `node:<id>` IDs referenced in a non-blank overrideJson that fails JSON parsing,
         * so deduplication refuses to delete those nodes rather than leaving dangling references.
         */
        internal fun unparseableOverrideProtectedNodeIds(raw: String): Set<Long> {
            if (raw.isBlank()) return emptySet()
            val parsed = runCatching { remapJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            if (parsed != null) return emptySet()
            val out = LinkedHashSet<Long>()
            for (m in rawNodeRefPattern.findAll(raw)) {
                m.groupValues.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }?.let { out.add(it) }
            }
            return out
        }

        // Patch only node references (remapping and deduplicating order-preservingly).
        // Re-encoding a typed override would discard fields added by a newer client during sync.
        internal fun remapOverrideJson(raw: String, remap: Map<Long, Long>): String {
            if (raw.isBlank() || remap.isEmpty()) return raw
            val root = runCatching { remapJson.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return raw
            val patched = rewriteOverrideTargets(root) { id -> remap[id]?.takeIf { it != id }?.let { "node:$it" } }
            val groups = root["appendNodeGroups"] as? JsonArray ?: return if (patched == root) raw else patched.toString()
            val updated = groups.map { item ->
                val group = item as? JsonObject ?: return@map item
                val refs = group["memberRefs"] as? JsonArray ?: return@map item
                val next = mutableListOf<JsonElement>()
                val seenStrings = LinkedHashSet<String>()
                for (value in refs) {
                    if (value is JsonPrimitive && value.isString) {
                        val mapped = remapNodeRef(value.content, remap)
                        if (seenStrings.add(mapped)) {
                            next += JsonPrimitive(mapped)
                        }
                    } else {
                        next += value
                    }
                }
                if (next == refs) group else JsonObject(group + ("memberRefs" to JsonArray(next)))
            }
            if (updated == groups) return if (patched == root) raw else patched.toString()
            return JsonObject(patched + ("appendNodeGroups" to JsonArray(updated))).toString()
        }

        private val remapJson = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

        /**
         * Matches deleted subscription profile IDs to their newly inserted replacements so active
         * selection, `CHAIN` hops, per-node `detourRef`, policy-group selections/members, and
         * routing rules survive subscription refreshes without shifting across providers or accounts.
         *
         * Priority:
         * 1. Exact `(name, sourceProvider, sourceName, protocol, server, port, credFingerprint)`
         * 2. Exact `(sourceProvider, sourceName, protocol, server, port, credFingerprint)` (survives `(2)` suffix shifts)
         * 3. Unique same-provider `(protocol, server, port, credFingerprint)` (locks unchanged accounts 1:1 before source-name fallback so renumbering never swaps accounts)
         * 4. Unique `(sourceProvider, sourceName)` (same provider rotating server IP/domain)
         * 5. Unique compatible `(protocol, server, port, credFingerprint)` (legacy profiles missing provenance)
         * 6. Unambiguous `(sourceProvider, name)` (inline node rotating IP without cross-provider hijack)
         * 7. Unique compatible `(protocol, server, port)` (credential rotation + rename on non-shared host)
         */
        internal fun computeSyncDbSignature(snap: SyncDbSnapshot): String {
            val sb = StringBuilder(256)
            sb.append("G:")
            snap.groups.sortedBy { it.id }.forEach { g ->
                sb.append(g.id).append('|').append(g.name).append('|').append(g.type).append('|').append(g.subscriptionUrl).append(';')
            }
            sb.append("P:")
            snap.profiles.sortedBy { it.id }.forEach { p ->
                sb.append(p.id).append('|').append(p.groupId).append('|').append(p.name).append('|')
                    .append(p.protocol).append('|').append(p.server).append(':').append(p.serverPort).append(';')
            }
            sb.append("R:")
            snap.rules.sortedWith(compareBy<RoutingRuleEntity>({ it.originGroupId }, { it.orderIndex }, { it.name }, { it.outbound })).forEach { r ->
                sb.append(r.originGroupId).append('|').append(r.profileId).append('|').append(r.name).append('|')
                    .append(r.enabled).append('|').append(r.outbound).append('|').append(r.ruleSets).append(';')
            }
            sb.append("RP:")
            snap.routingProfiles.sortedBy { it.id }.forEach { rp ->
                sb.append(rp.id).append('|').append(rp.name).append('|').append(rp.defaultOutbound).append(';')
            }
            sb.append("PG:")
            snap.policyGroups.sortedWith(compareBy({ it.originGroupId }, { it.tag })).forEach { pg ->
                sb.append(pg.originGroupId).append('|').append(pg.tag).append('|').append(pg.selected).append('|')
                    .append(pg.memberRefs.joinToString(",")).append('|').append(pg.sourceGroupIds.joinToString(",")).append(';')
            }
            sb.append("RS:")
            snap.customRuleSets.sortedBy { it.tag.lowercase() }.forEach { rs ->
                val (st, fmt, url) = RuleSetManager.canonicalSourceTriple(rs)
                sb.append(rs.tag.lowercase()).append('|').append(st).append('|').append(fmt).append('|').append(url).append(';')
            }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(sb.toString().toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        /**
         * P1-06: Protocol-aware in-memory SHA-256 account-identity digest covering EVERY supported
         * protocol's client credentials/identity fields (including WireGuard private key & local
         * addresses, MASQUE, OpenVPN, OpenConnect, SSH, Snell, Hysteria2 obfs, Realm, Chain, Custom).
         * Gated by protocol so ProxyConfig default `wgLocalAddresses` never leaks into non-WG nodes.
         * Never logged or persisted.
         */
        internal fun accountIdentityDigest(cfg: ProxyConfig, protocolOverride: String = ""): String {
            val proto = protocolOverride.trim().uppercase().ifEmpty { cfg.protocol.name }
            val parts = ArrayList<Pair<String, String>>(12)
            fun addIfNonEmpty(key: String, value: String) {
                val t = value.trim()
                if (t.isNotEmpty()) parts += key to t
            }
            fun addSortedList(key: String, values: List<String>) {
                val norm = values.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.sorted().joinToString(",")
                if (norm.isNotEmpty()) parts += key to norm
            }
            addIfNonEmpty("uuid", cfg.uuid)
            addIfNonEmpty("pw", cfg.password)
            addIfNonEmpty("user", cfg.username)
            addIfNonEmpty("vlessEnc", cfg.vlessEncryption)
            addIfNonEmpty("obfsType", cfg.obfsType)
            addIfNonEmpty("obfsPw", cfg.obfsPassword)
            addIfNonEmpty("ssrParam", cfg.ssrProtocolParam)
            addIfNonEmpty("realmId", cfg.realmId)
            addIfNonEmpty("realmTok", cfg.realmToken)
            if (cfg.realityEnabled || cfg.realityPublicKey.isNotBlank() || cfg.realityShortId.isNotBlank()) {
                addIfNonEmpty("realityPub", cfg.realityPublicKey)
                addIfNonEmpty("realitySid", cfg.realityShortId)
            }
            addIfNonEmpty("juicityPin", cfg.juicityPinnedCertSha256)
            val detourTrim = cfg.detourRef.trim()
            if (detourTrim.isNotEmpty() && !detourTrim.startsWith("node:") && !detourTrim.startsWith("node_")) {
                addIfNonEmpty("detour", detourTrim)
            }

            val isWg = proto == ProxyProtocol.WIREGUARD.name ||
                cfg.wgPrivateKey.isNotBlank() || cfg.wgPeerPublicKey.isNotBlank() || cfg.wgPreSharedKey.isNotBlank()
            if (isWg) {
                addIfNonEmpty("wgPriv", cfg.wgPrivateKey)
                addIfNonEmpty("wgPeer", cfg.wgPeerPublicKey)
                addIfNonEmpty("wgPsk", cfg.wgPreSharedKey)
                addSortedList("wgAddr", cfg.wgLocalAddresses)
                if (cfg.wgReserved.isNotEmpty()) {
                    parts += "wgRes" to cfg.wgReserved.joinToString(",")
                }
            }
            if (proto == ProxyProtocol.MASQUE.name || cfg.masquePrivateKey.isNotBlank() || cfg.masquePublicKey.isNotBlank() || cfg.masqueUri.isNotBlank()) {
                addIfNonEmpty("masqPriv", cfg.masquePrivateKey)
                addIfNonEmpty("masqPub", cfg.masquePublicKey)
                addSortedList("masqAddr", cfg.masqueLocalAddresses)
                addIfNonEmpty("masqUri", cfg.masqueUri.trim().ifEmpty { "https://cloudflareaccess.com" })
                // Omitted transport and explicit H3 identify the same endpoint.
                when (cfg.masqueNetwork.trim().lowercase()) {
                    "h2", "http2" -> addIfNonEmpty("masqNet", "h2")
                }
            }
            if (proto == ProxyProtocol.OPENVPN.name || cfg.ovpnClientCert.isNotBlank() || cfg.ovpnClientKey.isNotBlank() || cfg.ovpnStaticKey.isNotBlank() || cfg.ovpnTlsCryptKey.isNotBlank()) {
                addIfNonEmpty("ovpnCert", cfg.ovpnClientCert)
                addIfNonEmpty("ovpnKey", cfg.ovpnClientKey)
                addIfNonEmpty("ovpnStatic", cfg.ovpnStaticKey)
                addIfNonEmpty("ovpnCrypt", cfg.ovpnTlsCryptKey)
                addIfNonEmpty("ovpnCa", cfg.ovpnCaCert)
                addSortedList("ovpnFp", cfg.ovpnPeerFingerprints)
                addSortedList("ovpnAddr", cfg.ovpnLocalAddresses)
            }
            if (proto == ProxyProtocol.OPENCONNECT.name || cfg.ocAuthGroup.isNotBlank() || cfg.ocCookie.isNotBlank() || cfg.ocCertificate.isNotBlank() || cfg.ocKey.isNotBlank()) {
                addIfNonEmpty("ocGroup", cfg.ocAuthGroup)
                addIfNonEmpty("ocCookie", cfg.ocCookie)
                addIfNonEmpty("ocCert", cfg.ocCertificate)
                addIfNonEmpty("ocKey", cfg.ocKey)
                addIfNonEmpty("ocPath", cfg.ocPath)
                addIfNonEmpty("ocFp", cfg.ocFingerprint)
            }
            if (proto == ProxyProtocol.SSH.name || cfg.sshPrivateKey.isNotBlank() || cfg.sshPrivateKeyPassphrase.isNotBlank()) {
                addIfNonEmpty("sshKey", cfg.sshPrivateKey)
                addIfNonEmpty("sshPass", cfg.sshPrivateKeyPassphrase)
                addSortedList("sshHost", cfg.sshHostKey)
            }
            if (proto == ProxyProtocol.SNELL.name || cfg.snellUserKey.isNotBlank()) {
                addIfNonEmpty("snellKey", cfg.snellUserKey)
            }
            if (proto == ProxyProtocol.SHADOWSOCKSR.name) {
                addIfNonEmpty("ssrProto", cfg.ssrProtocol)
                addIfNonEmpty("ssrObfs", cfg.ssrObfs)
                addIfNonEmpty("ssrObfsParam", cfg.ssrObfsParam)
            }
            if (proto == ProxyProtocol.MIERU.name || cfg.mieruDialerProtocol.isNotBlank() || cfg.mieruDialerHost.isNotBlank() || cfg.mieruDialerPort > 0 || cfg.mieruDialerUsername.isNotBlank() || cfg.mieruDialerPassword.isNotBlank()) {
                addIfNonEmpty("mieruRange", cfg.mieruPortRange)
                addIfNonEmpty("mieruDProto", cfg.mieruDialerProtocol.lowercase())
                addIfNonEmpty("mieruDHost", cfg.mieruDialerHost.lowercase())
                if (cfg.mieruDialerPort > 0) parts += "mieruDPort" to cfg.mieruDialerPort.toString()
                if (cfg.mieruDialerUdpAssociate) parts += "mieruDUdp" to "1"
                addIfNonEmpty("mieruDUser", cfg.mieruDialerUsername)
                addIfNonEmpty("mieruDPass", cfg.mieruDialerPassword)
            }
            if (proto == ProxyProtocol.CUSTOM.name || cfg.rawSingBoxJson.isNotBlank()) {
                addIfNonEmpty("raw", cfg.rawSingBoxJson)
            }
            if (proto == ProxyProtocol.CHAIN.name || cfg.chainHops.isNotEmpty()) {
                val hops = cfg.chainHops.mapNotNull { raw ->
                    val t = raw.trim()
                    if (t.isEmpty()) return@mapNotNull null
                    // Numeric hop IDs vary across devices/re-imports; upstream node identity
                    // is verified semantically by extractUpstreamDetourSignature + DAG check.
                    val isNumericNodeRef = when {
                        t.startsWith("node:") -> t.removePrefix("node:").toLongOrNull()?.let { it > 0L } == true
                        t.startsWith("node_") -> t.removePrefix("node_").toLongOrNull()?.let { it > 0L } == true
                        else -> false
                    }
                    if (isNumericNodeRef) "<node>" else t
                }.joinToString(",")
                if (hops.isNotEmpty()) parts += "hops" to hops
            }
            if (parts.isEmpty()) return ""
            val canonical = parts.joinToString("\u0000") { "${it.first}=${it.second}" }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(canonical.toByteArray(Charsets.UTF_8))
            return "sha256:" + digest.joinToString("") { "%02x".format(it) }
        }

        fun buildProfileIdRemap(
            oldProfiles: List<ProxyProfileEntity>,
            newProfiles: List<ProxyProfileEntity>,
        ): Map<Long, Long> {
            if (oldProfiles.isEmpty() || newProfiles.isEmpty()) return emptyMap()
            val remap = HashMap<Long, Long>(oldProfiles.size)
            val usedNewIds = HashSet<Long>(newProfiles.size)

            data class Identity(
                val entity: ProxyProfileEntity,
                val name: String,
                val provider: String,
                val sourceName: String,
                val protocol: String,
                val server: String,
                val port: Int,
                val cred: String,
            ) {
                val epKey: String get() = "$protocol\u0000$server\u0000$port"
                val epCredKey: String get() = "$epKey\u0000$cred"
                val fullKey: String get() = "$name\u0000$provider\u0000$sourceName\u0000$epCredKey"
                val provEpKey: String get() = "$provider\u0000$sourceName\u0000$epCredKey"
                val provSrcKey: String get() = "$provider\u0000$sourceName"
                val hasEndpoint: Boolean get() = server.isNotEmpty() && port > 0
            }

            fun extractIdentity(p: ProxyProfileEntity): Identity {
                val cfg = runCatching { remapJson.decodeFromString<ProxyConfig>(p.configJson) }.getOrNull()
                val cred = if (cfg != null) {
                    listOf(
                        accountIdentityDigest(cfg, p.protocol),
                        cfg.sni.trim(),
                        cfg.transportHost.trim(),
                        cfg.transportPath.trim(),
                        cfg.method.trim(),
                        cfg.vlessEncryption.trim(),
                        cfg.ocAuthGroup.trim(),
                    ).joinToString("\u0000")
                } else {
                    ""
                }
                return Identity(
                    entity = p,
                    name = p.name.trim(),
                    provider = cfg?.sourceProvider?.trim().orEmpty(),
                    sourceName = cfg?.sourceName?.trim().orEmpty(),
                    protocol = p.protocol.trim().uppercase(),
                    server = p.server.trim().lowercase(),
                    port = p.serverPort,
                    cred = cred,
                )
            }

            fun compatibleProv(a: String, b: String): Boolean = a.isEmpty() || b.isEmpty() || a == b

            val oldIds = oldProfiles.map(::extractIdentity)
            val newIds = newProfiles.map(::extractIdentity)

            val newByFull = newIds.groupBy { it.fullKey }
            val newByProvEp = newIds.filter { it.provider.isNotEmpty() || it.sourceName.isNotEmpty() }.groupBy { it.provEpKey }
            val newByProvSrc = newIds.filter { it.provider.isNotEmpty() && it.sourceName.isNotEmpty() }.groupBy { it.provSrcKey }
            val newByEpCred = newIds.filter { it.hasEndpoint }.groupBy { it.epCredKey }
            val newByName = newIds.groupBy { it.name }
            val newByEp = newIds.filter { it.hasEndpoint }.groupBy { it.epKey }

            // Tier 1: Exact full identity
            oldIds.forEach { old ->
                val hit = newByFull[old.fullKey]?.firstOrNull { it.entity.id !in usedNewIds }
                if (hit != null) {
                    remap[old.entity.id] = hit.entity.id
                    usedNewIds += hit.entity.id
                }
            }
            // Tier 2: Exact provenance + endpoint + cred
            oldIds.forEach { old ->
                if (old.entity.id in remap || !old.hasEndpoint || (old.provider.isEmpty() && old.sourceName.isEmpty())) return@forEach
                val hit = newByProvEp[old.provEpKey]?.firstOrNull { it.entity.id !in usedNewIds }
                if (hit != null) {
                    remap[old.entity.id] = hit.entity.id
                    usedNewIds += hit.entity.id
                }
            }
            // Tier 3: Same-provider exact endpoint + credential match (locks unchanged accounts 1:1
            // BEFORE source-name fallback so renumbering Seat1->Seat2 / Seat2->Seat3 never swaps accounts).
            val oldSameProvEpCredCounts = oldIds
                .filter { it.entity.id !in remap && it.hasEndpoint }
                .groupingBy { "${it.provider}\u0000${it.epCredKey}" }
                .eachCount()
            oldIds.forEach { old ->
                if (old.entity.id in remap || !old.hasEndpoint) return@forEach
                val sameProv = newByEpCred[old.epCredKey]
                    ?.filter { it.entity.id !in usedNewIds && it.provider == old.provider }
                    .orEmpty()
                val hit = when {
                    sameProv.size == 1 && oldSameProvEpCredCounts["${old.provider}\u0000${old.epCredKey}"] == 1 -> sameProv[0]
                    sameProv.size > 1 -> sameProv.firstOrNull {
                        it.name == old.name || (old.sourceName.isNotEmpty() && it.sourceName == old.sourceName)
                    }
                    else -> null
                }
                if (hit != null) {
                    remap[old.entity.id] = hit.entity.id
                    usedNewIds += hit.entity.id
                }
            }
            // Tier 4: Unique provider + original source name (handles same provider rotating server IP/domain)
            val oldProvSrcCounts = oldIds
                .filter { it.entity.id !in remap && it.provider.isNotEmpty() && it.sourceName.isNotEmpty() }
                .groupingBy { it.provSrcKey }
                .eachCount()
            oldIds.forEach { old ->
                if (old.entity.id in remap || old.provider.isEmpty() || old.sourceName.isEmpty()) return@forEach
                if (oldProvSrcCounts[old.provSrcKey] != 1) return@forEach
                val matches = newByProvSrc[old.provSrcKey]?.filter { it.entity.id !in usedNewIds }.orEmpty()
                if (matches.size == 1) {
                    remap[old.entity.id] = matches[0].entity.id
                    usedNewIds += matches[0].entity.id
                }
            }
            // Tier 5: Compatible endpoint + credential fingerprint for legacy profiles missing provenance
            val oldEpCredCounts = oldIds
                .filter { it.entity.id !in remap && it.hasEndpoint }
                .groupingBy { it.epCredKey }
                .eachCount()
            oldIds.forEach { old ->
                if (old.entity.id in remap || !old.hasEndpoint) return@forEach
                val compat = newByEpCred[old.epCredKey]
                    ?.filter { it.entity.id !in usedNewIds && compatibleProv(old.provider, it.provider) }
                    .orEmpty()
                val hit = when {
                    compat.size == 1 && oldEpCredCounts[old.epCredKey] == 1 -> compat[0]
                    compat.size > 1 -> compat.firstOrNull {
                        it.name == old.name || (old.sourceName.isNotEmpty() && it.sourceName == old.sourceName)
                    }
                    else -> null
                }
                if (hit != null) {
                    remap[old.entity.id] = hit.entity.id
                    usedNewIds += hit.entity.id
                }
            }
            // Tier 6: Unambiguous display name within exact same provenance
            val oldProvNameCounts = oldIds
                .filter { it.entity.id !in remap && it.name.isNotEmpty() }
                .groupingBy { "${it.provider}\u0000${it.name}" }
                .eachCount()
            oldIds.forEach { old ->
                if (old.entity.id in remap || old.name.isEmpty()) return@forEach
                if (oldProvNameCounts["${old.provider}\u0000${old.name}"] != 1) return@forEach
                val matches = newByName[old.name]
                    ?.filter { it.entity.id !in usedNewIds && it.provider == old.provider }
                    .orEmpty()
                if (matches.size == 1) {
                    remap[old.entity.id] = matches[0].entity.id
                    usedNewIds += matches[0].entity.id
                }
            }
            // Tier 7: Unique compatible endpoint fallback
            val oldEpCounts = oldIds
                .filter { it.entity.id !in remap && it.hasEndpoint }
                .groupingBy { it.epKey }
                .eachCount()
            oldIds.forEach { old ->
                if (old.entity.id in remap || !old.hasEndpoint) return@forEach
                if (oldEpCounts[old.epKey] != 1) return@forEach
                val matches = newByEp[old.epKey]
                    ?.filter { it.entity.id !in usedNewIds && compatibleProv(old.provider, it.provider) }
                    .orEmpty()
                if (matches.size == 1) {
                    remap[old.entity.id] = matches[0].entity.id
                    usedNewIds += matches[0].entity.id
                }
            }
            return remap
        }
    }
}
