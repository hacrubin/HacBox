package com.hacrubin.hacbox.data.repo

import androidx.room.withTransaction
import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.data.db.HacBoxDatabase
import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.GroupType
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.parser.ParsedProxy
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
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class HacBoxRepository(
    private val db: HacBoxDatabase,
    val settings: SettingsRepository,
) {
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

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
    // Keep hot StateFlow cached in RAM so ToolsScreen & RoutingScreen render full rules
    // synchronously on Frame 0 with zero cold-query empty flash during page push transitions.
    val rulesFlow: StateFlow<List<RoutingRuleEntity>> = db.routingRuleDao()
        .observeAll()
        .stateIn(repoScope, SharingStarted.Eagerly, emptyList())
    val policyGroupsFlow: StateFlow<List<com.hacrubin.hacbox.data.db.PolicyGroupEntity>> = db.policyGroupDao()
        .observeAll()
        .stateIn(repoScope, SharingStarted.Eagerly, emptyList())

    fun observeProfilesByGroup(groupId: Long): Flow<List<ProxyProfileEntity>> =
        db.profileDao().observeByGroup(groupId)

    suspend fun ensureDefaults() = withContext(Dispatchers.IO) {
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

    suspend fun resetDefaultRules() = withContext(Dispatchers.IO) {
        db.routingRuleDao().deleteByOriginGroup(0L)
        RuleSetManager.defaultRoutingRules().forEach { db.routingRuleDao().insert(it) }
    }

    fun decodeConfig(entity: ProxyProfileEntity): ProxyConfig =
        runCatching { json.decodeFromString<ProxyConfig>(entity.configJson) }
            .getOrDefault(ProxyConfig(protocol = entity.protocolEnum, server = entity.server, serverPort = entity.serverPort))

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
        val existing = if (id > 0L) db.profileDao().getById(id) else null
        val effectiveGroupId = if (groupId > 0L && db.groupDao().getById(groupId) != null) {
            groupId
        } else {
            createManualGroup("Default")
        }
        val entity = ProxyProfileEntity(
            id = id,
            groupId = effectiveGroupId,
            name = name.ifBlank { "${config.server}:${config.serverPort}" },
            protocol = config.protocol.name,
            server = config.server,
            serverPort = config.serverPort,
            configJson = encodeConfig(config),
            latencyMs = existing?.latencyMs ?: -1,
            uplinkBytes = existing?.uplinkBytes ?: 0L,
            downlinkBytes = existing?.downlinkBytes ?: 0L,
            orderIndex = existing?.orderIndex ?: 0,
            createdAtMs = existing?.createdAtMs ?: System.currentTimeMillis(),
        )
        val savedId = db.profileDao().insert(entity)
        val cur = settings.current()
        if (cur.selectedProfileId <= 0L) {
            settings.update { it.copy(selectedProfileId = savedId, selectedGroupId = effectiveGroupId) }
        }
        savedId
    }

    suspend fun deleteProfile(profile: ProxyProfileEntity) = withContext(Dispatchers.IO) {
        db.profileDao().delete(profile)
        val cur = settings.current()
        if (cur.selectedProfileId == profile.id) {
            val next = db.profileDao().getByGroup(profile.groupId).firstOrNull()
            settings.update { it.copy(selectedProfileId = next?.id ?: -1L) }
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
        val now = System.currentTimeMillis()
        val entities = parsed.mapIndexed { idx, p ->
            ProxyProfileEntity(
                groupId = groupId,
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
        val cur = settings.current()
        if (cur.selectedProfileId <= 0L && ids.isNotEmpty()) {
            val inserted = db.profileDao().getByGroup(groupId)
            val chosen = pickDefaultProfile(inserted, cur.lastProfileByGroup[groupId])
            val chosenId = chosen?.id ?: ids.first()
            settings.update {
                it.copy(
                    selectedProfileId = chosenId,
                    selectedGroupId = groupId,
                    lastProfileByGroup = it.lastProfileByGroup + (groupId to chosenId),
                )
            }
        }
        return ids.size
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
            if (SubscriptionParser.isRoutingOnlySingBoxJson(trimmed)) return false
            return trimmed.contains("\"outbounds\"") || trimmed.contains("\"endpoints\"")
        }
        return trimmed.contains("proxy-groups:") ||
            trimmed.contains("proxy-providers:") ||
            trimmed.contains("proxies:")
    }

    private fun normalizeImportMode(raw: String?): String =
        if (raw.equals("FULL_CONFIG", ignoreCase = true)) "FULL_CONFIG" else "NODES_ONLY"

    private fun normalizeTargetRef(
        raw: String,
        groupTags: Set<String>,
        nodeNameToId: Map<String, Long>,
    ): String {
        val t = raw.trim()
        if (t.isEmpty()) return "proxy"
        return when (t.uppercase()) {
            "DIRECT", "PASS" -> "direct"
            "REJECT", "REJECT-DROP", "BLOCK" -> "block"
            else -> when {
                t.startsWith("pg:") || t.startsWith("node:") -> t
                t in groupTags -> "pg:$t"
                else -> nodeNameToId[t]?.takeIf { it > 0L }?.let { "node:$it" } ?: "proxy"
            }
        }
    }

    data class FullImportSummary(
        val groupId: Long,
        val groupName: String,
        val nodeCount: Int,
        val groupCount: Int,
        val ruleCount: Int,
        val warnings: List<String> = emptyList(),
        val activeChainOrDetourAffected: Boolean = false,
    )

    private suspend fun applyFullSubscriptionBody(
        groupId: Long,
        groupName: String,
        rawBody: String,
        proxyPort: Int = 0,
        userAgent: String = "",
        prevSelectedEntity: ProxyProfileEntity? = null,
        prevSelectedWasInThisGroup: Boolean = false,
        isRefresh: Boolean = false,
        verifyBeforeWrite: (suspend () -> Unit)? = null,
    ): FullImportSummary? {
        val bundle = CoreBridge.parseFullSubscription(rawBody, proxyPort, userAgent).getOrNull() ?: return null
        verifyBeforeWrite?.invoke()
        if (bundle.providerFetchFailures.isNotEmpty()) {
            val hasExisting = isRefresh && db.profileDao().getByGroup(groupId).isNotEmpty()
            if (bundle.proxies.isEmpty() || hasExisting) {
                throw IllegalStateException(
                    "Proxy provider fetch failed (${bundle.providerFetchFailures.joinToString(", ")}); existing nodes preserved",
                )
            }
        }
        if (bundle.proxies.isEmpty() && bundle.policyGroups.isEmpty()) return null

        var activeChainOrDetourAffected = false
        var insertedNodes = 0
        var insertedGroups = 0
        var insertedRules = 0
        db.withTransaction {
            val oldGroupProfiles = db.profileDao().getByGroup(groupId)
            val oldGroupIdSet = oldGroupProfiles.mapTo(HashSet()) { it.id }
            val prevSelectedByTag = db.policyGroupDao().getByOriginGroup(groupId).associate { it.tag to it.selected }

            db.profileDao().deleteByGroup(groupId)
            val now = System.currentTimeMillis()
            val entities = bundle.proxies.mapIndexed { idx, p ->
                val cfg = p.config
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
                val ref = normalizeTargetRef(rawDetour, groupTags, nameToId)
                if (ref != "proxy" && ref != "direct" && ref != "block") {
                    val prof = updatedProfiles[idx]
                    val cfg = decodeConfig(prof).copy(detourRef = ref)
                    db.profileDao().update(prof.copy(configJson = encodeConfig(cfg)))
                }
            }

            val profileIdMap = buildProfileIdRemap(oldGroupProfiles, updatedProfiles)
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

            fun remapPrevSelected(raw: String): String {
                val t = raw.trim()
                if (!t.startsWith("node:")) return t
                val oldId = t.removePrefix("node:").toLongOrNull() ?: return t
                val newId = profileIdMap[oldId] ?: return ""
                return "node:$newId"
            }

            db.policyGroupDao().deleteByOriginGroup(groupId)
            val pgEntities = bundle.policyGroups.mapIndexed { idx, pg ->
                val refs = pg.members.mapNotNull { m ->
                    normalizeTargetRef(m, groupTags, nameToId).takeIf { it.isNotEmpty() }
                }
                val srcIds = if (pg.includeAllNodes || refs.isEmpty()) listOf(groupId) else emptyList()
                val prevSel = prevSelectedByTag[pg.tag]?.let(::remapPrevSelected).orEmpty()
                val keepSel = when {
                    prevSel.isBlank() -> ""
                    prevSel in refs -> prevSel
                    pg.includeAllNodes && prevSel.startsWith("node:") -> {
                        val pid = prevSel.removePrefix("node:").toLongOrNull()
                        if (pid != null && updatedProfiles.any { it.id == pid }) prevSel else ""
                    }
                    else -> ""
                }
                encodePolicyGroup(
                    com.hacrubin.hacbox.data.model.PolicyGroupDto(
                        tag = pg.tag,
                        type = pg.type,
                        selected = keepSel,
                        memberRefs = refs,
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

            db.routingRuleDao().deleteByOriginGroup(groupId)
            bundle.rules.forEachIndexed { idx, r ->
                val target = normalizeTargetRef(r.outbound, groupTags, nameToId)
                db.routingRuleDao().insert(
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
                    ),
                )
            }
            insertedRules = bundle.rules.size

            val hostsJson = if (bundle.hosts.isNotEmpty()) {
                runCatching { json.encodeToString(bundle.hosts) }.getOrDefault("")
            } else {
                ""
            }
            val latest = db.groupDao().getById(groupId)
            if (latest != null) {
                db.groupDao().update(latest.copy(importMode = "FULL_CONFIG", hostsJson = hostsJson))
            }
        }
        return FullImportSummary(
            groupId = groupId,
            groupName = groupName,
            nodeCount = insertedNodes,
            groupCount = insertedGroups,
            ruleCount = insertedRules,
            warnings = bundle.warnings,
            activeChainOrDetourAffected = activeChainOrDetourAffected,
        )
    }

    suspend fun importRawFullConfig(
        name: String,
        rawContent: String,
        importMode: String = "FULL_CONFIG",
    ): Result<FullImportSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = rawContent.trim()
            require(trimmed.isNotEmpty()) { "Config content is empty" }
            val mode = normalizeImportMode(importMode)
            val count = db.groupDao().count()
            val resolvedName = name.trim().ifBlank { "Config ${count + 1}" }
            val cur = settings.current()
            val proxyPort = if (CoreBridge.isRunning()) cur.mixedPort.coerceIn(1024, 65535) else 0

            if (mode == "FULL_CONFIG") {
                val probe = CoreBridge.parseFullSubscription(trimmed, 0, DEFAULT_SUBSCRIPTION_UA).getOrNull()
                if (probe != null && (probe.proxies.isNotEmpty() || probe.policyGroups.isNotEmpty() || probe.proxyProviders.isNotEmpty())) {
                    val gid = db.groupDao().insert(
                        ProxyGroupEntity(
                            name = resolvedName,
                            type = GroupType.MANUAL.name,
                            lastUpdatedMs = System.currentTimeMillis(),
                            orderIndex = count,
                            importMode = "FULL_CONFIG",
                        ),
                    )
                    val summary = applyFullSubscriptionBody(
                        groupId = gid,
                        groupName = resolvedName,
                        rawBody = trimmed,
                        proxyPort = proxyPort,
                        userAgent = DEFAULT_SUBSCRIPTION_UA,
                    )
                    if (summary != null) {
                        val inserted = db.profileDao().getByGroup(gid)
                        if (cur.selectedProfileId <= 0L && inserted.isNotEmpty()) {
                            val chosen = pickDefaultProfile(inserted, null) ?: inserted.first()
                            settings.update {
                                it.copy(
                                    selectedProfileId = chosen.id,
                                    selectedGroupId = gid,
                                    lastProfileByGroup = it.lastProfileByGroup + (gid to chosen.id),
                                )
                            }
                        }
                        return@runCatching summary
                    }
                    db.groupDao().getById(gid)?.let { db.groupDao().delete(it) }
                }
            }

            val parsed = SubscriptionParser.parseContent(trimmed, resolvedName)
            require(parsed.isNotEmpty()) { "No supported proxy nodes or config found" }
            val gid = db.groupDao().insert(
                ProxyGroupEntity(
                    name = resolvedName,
                    type = GroupType.MANUAL.name,
                    lastUpdatedMs = System.currentTimeMillis(),
                    orderIndex = count,
                    importMode = "NODES_ONLY",
                ),
            )
            val n = insertParsedProxies(parsed, gid)
            FullImportSummary(groupId = gid, groupName = resolvedName, nodeCount = n, groupCount = 0, ruleCount = 0)
        }
    }

    private suspend fun fetchSubscriptionWithFallback(
        url: String,
        preferredUserAgent: String,
        fallbackTitle: String,
        allowFullConfig: Boolean = false,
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
            val effectiveClient = if (hasBasicAuth && parsedHttpUrl != null) {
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
            val cleanWireUrl = if (hasBasicAuth && parsedHttpUrl != null) {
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
                        val body = respBody.string()
                        val titleHeader = resp.header("profile-title") ?: resp.header("Profile-Title")
                        val cdHeader = resp.header("Content-Disposition") ?: resp.header("content-disposition")
                        val uiHeader = resp.header("Subscription-Userinfo") ?: resp.header("subscription-userinfo")
                        val resolvedTitle = fallbackTitle.ifBlank {
                            SubscriptionParser.extractSubscriptionTitle(url, titleHeader, cdHeader) ?: "Imported"
                        }
                        // Always reject routing-only sing-box JSON skeletons during network subscription fetch
                        // (both NODES_ONLY and FULL_CONFIG) so fallback User-Agents run instead of saving CUSTOM.
                        val parsed = SubscriptionParser.parseContent(body, resolvedTitle, nodesOnly = true)
                        if (parsed.isEmpty() && !(allowFullConfig && looksLikeFullConfig(body))) {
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
                val groupId = db.groupDao().insert(group)
                val imported = try {
                    if (mode == "FULL_CONFIG") {
                        val cur = settings.current()
                        val proxyPort = if (CoreBridge.isRunning()) cur.mixedPort.coerceIn(1024, 65535) else 0
                        val summary = applyFullSubscriptionBody(
                            groupId = groupId,
                            groupName = resolvedName,
                            rawBody = fetched.body,
                            proxyPort = proxyPort,
                            userAgent = cleanUa.ifBlank { DEFAULT_SUBSCRIPTION_UA },
                            isRefresh = false,
                        )
                        if (summary != null) {
                            val inserted = db.profileDao().getByGroup(groupId)
                            if (cur.selectedProfileId <= 0L && inserted.isNotEmpty()) {
                                val chosen = pickDefaultProfile(inserted, null) ?: inserted.first()
                                settings.update {
                                    it.copy(
                                        selectedProfileId = chosen.id,
                                        selectedGroupId = groupId,
                                        lastProfileByGroup = it.lastProfileByGroup + (groupId to chosen.id),
                                    )
                                }
                            }
                            summary.nodeCount
                        } else if (fetched.parsed.isNotEmpty()) {
                            insertParsedProxies(fetched.parsed, groupId)
                        } else {
                            error("No supported proxy nodes or policy groups found")
                        }
                    } else {
                        insertParsedProxies(fetched.parsed, groupId)
                    }
                } catch (t: Throwable) {
                    db.groupDao().getById(groupId)?.let { db.groupDao().delete(it) }
                    throw t
                }
                resolvedName to imported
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

    suspend fun refreshSubscriptionDetailed(group: ProxyGroupEntity): Result<RefreshOutcome> =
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
                    )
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
                    val verifiedGroup = assertGroupUnchanged()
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
                    val prevRememberedName = if (prevRememberedId != null && prevRememberedId > 0L) {
                        db.profileDao().getById(prevRememberedId)?.name
                    } else {
                        null
                    }

                    var insertedCount = 0
                    var updatedProfiles: List<ProxyProfileEntity> = emptyList()
                    var activeChainOrDetourAffected = false
                    var appliedFullConfig = false
                    if (isFullMode) {
                        val proxyPort = if (CoreBridge.isRunning()) curSettings.mixedPort.coerceIn(1024, 65535) else 0
                        val fullRes = applyFullSubscriptionBody(
                            groupId = verifiedGroup.id,
                            groupName = verifiedGroup.name,
                            rawBody = fetched.body,
                            proxyPort = proxyPort,
                            userAgent = reqUa.ifBlank { DEFAULT_SUBSCRIPTION_UA },
                            prevSelectedEntity = prevSelectedEntity,
                            prevSelectedWasInThisGroup = prevSelectedWasInThisGroup,
                            isRefresh = true,
                            verifyBeforeWrite = { assertGroupUnchanged() },
                        )
                        if (fullRes != null) {
                            appliedFullConfig = true
                            insertedCount = fullRes.nodeCount
                            updatedProfiles = db.profileDao().getByGroup(verifiedGroup.id)
                            activeChainOrDetourAffected = fullRes.activeChainOrDetourAffected
                        }
                    }
                    if (!appliedFullConfig) {
                        val oldGroupProfiles = db.profileDao().getByGroup(currentGroup.id)
                        val oldGroupIdSet = oldGroupProfiles.mapTo(HashSet()) { it.id }
                        db.withTransaction {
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
                        }
                    }

                    val matchedRemembered = prevRememberedName?.let { n -> updatedProfiles.firstOrNull { it.name == n } }
                    val matchedSelected = if (prevSelectedWasInThisGroup) {
                        prevSelectedName?.let { n -> updatedProfiles.firstOrNull { it.name == n } }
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

    suspend fun deleteGroup(group: ProxyGroupEntity) = withContext(Dispatchers.IO) {
        lastAutoUpdateAttemptMs.remove(group.id)
        db.withTransaction {
            db.policyGroupDao().deleteByOriginGroup(group.id)
            db.routingRuleDao().deleteByOriginGroup(group.id)
            db.groupDao().delete(group)
        }
        reconcileSelectionAfterGroupDeletion()
    }

    suspend fun deleteGroups(groupsToDelete: List<ProxyGroupEntity>) = withContext(Dispatchers.IO) {
        db.withTransaction {
            groupsToDelete.forEach {
                lastAutoUpdateAttemptMs.remove(it.id)
                db.policyGroupDao().deleteByOriginGroup(it.id)
                db.routingRuleDao().deleteByOriginGroup(it.id)
                db.groupDao().delete(it)
            }
        }
        reconcileSelectionAfterGroupDeletion()
    }

    suspend fun reorderGroups(orderedIds: List<Long>) = withContext(Dispatchers.IO) {
        orderedIds.forEachIndexed { idx, id ->
            db.groupDao().updateOrder(id, idx)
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
    ): ProxyGroupEntity? = withContext(Dispatchers.IO) {
        val latest = db.groupDao().getById(groupId) ?: return@withContext null
        val trimmedName = name.trim().ifBlank { latest.name }
        val isSub = latest.groupType == GroupType.SUBSCRIPTION
        val cleanUrl = if (isSub) subscriptionUrl.trim().ifBlank { latest.subscriptionUrl } else latest.subscriptionUrl
        val cleanUa = if (isSub) normalizeStoredUserAgent(userAgent) else latest.userAgent
        val clampedHours = autoUpdateIntervalHours.coerceIn(1, 720)
        val nextImportMode = importMode?.let(::normalizeImportMode) ?: latest.importMode
        val downgradedFromFull = latest.importMode.equals("FULL_CONFIG", ignoreCase = true) && nextImportMode == "NODES_ONLY"
        val updated = latest.copy(
            name = trimmedName,
            subscriptionUrl = cleanUrl,
            userAgent = cleanUa,
            autoUpdate = if (isSub) autoUpdate else false,
            autoUpdateIntervalHours = clampedHours,
            importMode = nextImportMode,
            hostsJson = if (downgradedFromFull) "" else latest.hostsJson,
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

    private suspend fun reconcileSelectionAfterGroupDeletion() {
        val remaining = db.groupDao().getAll()
        val remainingIds = remaining.mapTo(HashSet()) { it.id }
        val cur = settings.current()
        val cleanedLastMap = cur.lastProfileByGroup.filterKeys { it in remainingIds }

        val existingSelected = if (cur.selectedProfileId > 0L) db.profileDao().getById(cur.selectedProfileId) else null
        if (existingSelected != null && existingSelected.groupId in remainingIds) {
            settings.update {
                it.copy(
                    selectedGroupId = existingSelected.groupId,
                    lastProfileByGroup = cleanedLastMap + (existingSelected.groupId to existingSelected.id),
                )
            }
            return
        }

        val newGroupId = if (cur.selectedGroupId in remainingIds) {
            cur.selectedGroupId
        } else {
            remaining.firstOrNull()?.id ?: -1L
        }
        val fallbackProfile = if (newGroupId > 0L) {
            pickDefaultProfile(db.profileDao().getByGroup(newGroupId), cleanedLastMap[newGroupId])
        } else {
            null
        }
        val finalMap = if (fallbackProfile != null && newGroupId > 0L) {
            cleanedLastMap + (newGroupId to fallbackProfile.id)
        } else {
            cleanedLastMap
        }
        settings.update {
            it.copy(
                selectedGroupId = newGroupId,
                selectedProfileId = fallbackProfile?.id ?: -1L,
                lastProfileByGroup = finalMap,
            )
        }
    }

    suspend fun updateLatency(profileId: Long, latencyMs: Int) =
        db.profileDao().updateLatency(profileId, latencyMs)

    suspend fun clearGroupLatencies(groupId: Long) =
        db.profileDao().clearLatencyByGroup(groupId)

    suspend fun removeFailedInGroup(groupId: Long) =
        db.profileDao().deleteFailedInGroup(groupId)

    suspend fun addTrafficToProfile(profileId: Long, up: Long, down: Long) {
        if (profileId > 0 && (up > 0 || down > 0)) {
            db.profileDao().addTraffic(profileId, up, down)
        }
    }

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

    suspend fun effectiveEnabledRulesForSub(subGroupId: Long): List<RoutingRuleEntity> {
        if (subGroupId > 0L) {
            val grp = db.groupDao().getById(subGroupId)
            if (grp != null && grp.importMode.equals("FULL_CONFIG", ignoreCase = true)) {
                val owned = db.routingRuleDao().getByOriginGroup(subGroupId)
                if (owned.isNotEmpty()) {
                    return owned.filter { it.enabled }
                }
            }
        }
        return db.routingRuleDao().getByOriginGroup(0L).filter { it.enabled }
    }

    fun decodePolicyGroup(entity: com.hacrubin.hacbox.data.db.PolicyGroupEntity): com.hacrubin.hacbox.data.model.PolicyGroupDto =
        com.hacrubin.hacbox.data.model.PolicyGroupDto(
            id = entity.id,
            tag = entity.tag,
            type = entity.type,
            selected = entity.selected,
            memberRefs = runCatching { json.decodeFromString<List<String>>(entity.memberRefsJson) }.getOrDefault(emptyList()),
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
            memberRefsJson = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(kotlinx.serialization.serializer<String>()), dto.memberRefs),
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
        boundRuleIds: Set<Long>? = null,
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val tag = dto.tag.trim()
            val originId = dto.originGroupId.coerceAtLeast(0L)
            require(tag.isNotEmpty()) { "Policy group name cannot be empty" }
            require(!tag.equals("direct", true) && !tag.equals("block", true)) { "Reserved policy group name" }
            val existingByTag = db.policyGroupDao().getByTagAndOrigin(tag, originId)
            require(existingByTag == null || existingByTag.id == dto.id) { "Policy group '$tag' already exists" }

            val scopedCount = db.policyGroupDao().countByOriginGroup(originId)
            var savedId = dto.id
            db.withTransaction {
                val previous = if (dto.id > 0L) db.policyGroupDao().getById(dto.id) else null
                val orderIdx = if (dto.id <= 0L && dto.orderIndex == 0 && scopedCount > 0) scopedCount else dto.orderIndex
                val entity = encodePolicyGroup(dto.copy(tag = tag, orderIndex = orderIdx, originGroupId = originId))
                savedId = if (previous == null) {
                    db.policyGroupDao().insert(entity.copy(id = 0L))
                } else {
                    db.policyGroupDao().update(entity)
                    if (previous.tag != tag) {
                        val oldRef = "pg:${previous.tag}"
                        val newRef = "pg:$tag"
                        db.policyGroupDao().getByOriginGroup(originId).forEach { other ->
                            val decoded = decodePolicyGroup(other)
                            var changed = false
                            val nextSel = if (decoded.selected == oldRef || decoded.selected == previous.tag) {
                                changed = true; newRef
                            } else {
                                decoded.selected
                            }
                            val nextMembers = decoded.memberRefs.map { r ->
                                if (r == oldRef || r == previous.tag) {
                                    changed = true; newRef
                                } else {
                                    r
                                }
                            }
                            if (changed) {
                                db.policyGroupDao().update(encodePolicyGroup(decoded.copy(selected = nextSel, memberRefs = nextMembers)))
                            }
                        }
                        db.routingRuleDao().getByOriginGroup(originId).forEach { rule ->
                            if (rule.outbound == oldRef || rule.outbound == previous.tag) {
                                db.routingRuleDao().update(rule.copy(outbound = newRef))
                            }
                        }
                    }
                    previous.id
                }
                if (boundRuleIds != null) {
                    val targetRef = "pg:$tag"
                    val oldTag = previous?.tag
                    val firstVisible = db.policyGroupDao().getByOriginGroup(originId)
                        .firstOrNull { !it.hidden }
                    val isPrimaryGroup = firstVisible != null && firstVisible.id == savedId
                    db.routingRuleDao().getByOriginGroup(originId).forEach { rule ->
                        val curOb = rule.outbound.trim()
                        val isGenericProxy = curOb.equals("proxy", ignoreCase = true)
                        val wasExplicitlyBound = curOb == targetRef || curOb == tag ||
                            (oldTag != null && (curOb == "pg:$oldTag" || curOb == oldTag))
                        val wasBound = wasExplicitlyBound || (isPrimaryGroup && isGenericProxy)
                        val shouldBind = rule.id in boundRuleIds
                        when {
                            shouldBind && isPrimaryGroup && isGenericProxy -> Unit // preserve "proxy" for Nodes-mode parity
                            shouldBind && curOb != targetRef ->
                                db.routingRuleDao().update(rule.copy(outbound = targetRef))
                            !shouldBind && wasBound ->
                                db.routingRuleDao().update(rule.copy(outbound = if (isPrimaryGroup) "direct" else "proxy"))
                        }
                    }
                }
            }
            savedId
        }
    }

    /**
     * Rewrites all persisted `node:<oldId>` (and optional `sourceGroupIds` group IDs) inside
     * `CHAIN` profiles, per-node `detourRef`, policy groups, and routing rules after subscription
     * refresh or CloudSync restore so references survive auto-increment ID reallocation.
     */
    private suspend fun remapNodeReferencesLocked(
        profileIdMap: Map<Long, Long>,
        groupIdMap: Map<Long, Long> = emptyMap(),
    ) {
        fun remapRef(raw: String): String {
            val t = raw.trim()
            if (!t.startsWith("node:")) return raw
            val oldId = t.removePrefix("node:").toLongOrNull() ?: return raw
            val newId = profileIdMap[oldId] ?: return raw
            return if (newId == oldId) raw else "node:$newId"
        }

        if (profileIdMap.isNotEmpty()) {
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
            db.routingRuleDao().getAll().forEach { r ->
                val nextOb = remapRef(r.outbound)
                if (nextOb != r.outbound) {
                    db.routingRuleDao().update(r.copy(outbound = nextOb))
                }
            }
        }
        if (profileIdMap.isNotEmpty() || groupIdMap.isNotEmpty()) {
            db.policyGroupDao().getAll().forEach { pg ->
                val decoded = decodePolicyGroup(pg)
                val nextSel = if (profileIdMap.isNotEmpty()) remapRef(decoded.selected) else decoded.selected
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
        if (profileIdMap.isNotEmpty()) {
            val rawOv = settings.current().overrideJson
            if (rawOv.isNotBlank()) {
                val parsed = runCatching {
                    json.decodeFromString<com.hacrubin.hacbox.data.model.OverrideConfigDto>(rawOv)
                }.getOrNull()
                if (parsed != null && parsed.appendNodeGroups.isNotEmpty()) {
                    var ovChanged = false
                    val nextInjects = parsed.appendNodeGroups.map { entry ->
                        val remapped = entry.memberRefs.map(::remapRef)
                        if (remapped != entry.memberRefs) ovChanged = true
                        entry.copy(memberRefs = remapped)
                    }
                    if (ovChanged) {
                        val encodedOv = json.encodeToString(parsed.copy(appendNodeGroups = nextInjects))
                        settings.update { it.copy(overrideJson = encodedOv) }
                    }
                }
            }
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

    suspend fun applyDefaultPolicyGroups(dtos: List<com.hacrubin.hacbox.data.model.PolicyGroupDto>) = withContext(Dispatchers.IO) {
        db.withTransaction {
            db.policyGroupDao().deleteByOriginGroup(0L)
            val entities = dtos.mapIndexed { idx, d ->
                encodePolicyGroup(d.copy(id = 0L, orderIndex = idx, originGroupId = 0L))
            }
            if (entities.isNotEmpty()) {
                db.policyGroupDao().insertAll(entities)
            }
            val aiTag = dtos.firstOrNull {
                it.tag == "AI 服务" || it.tag == "AI 服務" || it.tag.equals("AI", ignoreCase = true)
            }?.tag
            if (!aiTag.isNullOrBlank()) {
                db.routingRuleDao().getByOriginGroup(0L).forEach { rule ->
                    if (rule.ruleSets.contains("geosite-category-ai-!cn") &&
                        (rule.outbound.equals("proxy", ignoreCase = true) ||
                            rule.outbound == "pg:AI 服务" ||
                            rule.outbound == "pg:AI 服務" ||
                            rule.outbound.equals("pg:AI", ignoreCase = true))
                    ) {
                        db.routingRuleDao().update(rule.copy(outbound = "pg:$aiTag"))
                    }
                }
            }
        }
        settings.update { it.copy(policyGroupsEnabled = dtos.isNotEmpty()) }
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
    ) = withContext(Dispatchers.IO) {
        val insertedGroupIds = mutableListOf<Long>()
        val insertedProfileByGroup = LinkedHashMap<Long, MutableList<Long>>()

        db.withTransaction {
            db.groupDao().deleteAll()
            db.routingRuleDao().deleteAll()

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

            val groupIdMap = HashMap<Long, Long>(effectiveGroups.size)
            effectiveGroups.forEachIndexed { idx, grp ->
                val toInsert = grp.copy(orderIndex = if (grp.orderIndex >= 0) grp.orderIndex else idx)
                val newId = db.groupDao().insert(toInsert)
                if (grp.id > 0L) {
                    groupIdMap[grp.id] = newId
                }
                insertedGroupIds += newId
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
            val profileIdMap = HashMap<Long, Long>(mappedProfiles.size)
            if (mappedProfiles.isNotEmpty()) {
                val ids = db.profileDao().insertAll(mappedProfiles)
                mappedProfiles.forEachIndexed { i, p ->
                    val newPid = ids.getOrNull(i) ?: p.id
                    if (newPid > 0L) {
                        if (p.id > 0L && p.id != newPid) {
                            profileIdMap[p.id] = newPid
                        }
                        insertedProfileByGroup.getOrPut(p.groupId) { mutableListOf() }.add(newPid)
                    }
                }
            }

            rules.forEachIndexed { idx, r ->
                val mappedOrigin = if (r.originGroupId > 0L) groupIdMap[r.originGroupId] ?: r.originGroupId else 0L
                db.routingRuleDao().insert(
                    r.copy(
                        originGroupId = mappedOrigin,
                        orderIndex = if (r.orderIndex >= 0) r.orderIndex else idx,
                    ),
                )
            }

            if (policyGroups != null) {
                db.policyGroupDao().deleteAll()
                if (policyGroups.isNotEmpty()) {
                    db.policyGroupDao().insertAll(
                        policyGroups.mapIndexed { idx, pg ->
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

            val changedGroupIds = groupIdMap.filter { (oldId, newId) -> oldId != newId }
            if (profileIdMap.isNotEmpty() || changedGroupIds.isNotEmpty()) {
                remapNodeReferencesLocked(profileIdMap, changedGroupIds)
            }
        }

        val allValidProfileIds = insertedProfileByGroup.values.flatten().toSet()
        settings.update { cur ->
            val nextGroupId = if (cur.selectedGroupId in insertedGroupIds) {
                cur.selectedGroupId
            } else {
                insertedGroupIds.firstOrNull { !insertedProfileByGroup[it].isNullOrEmpty() }
                    ?: insertedGroupIds.firstOrNull()
                    ?: 1L
            }
            val nextProfileId = if (cur.selectedProfileId in allValidProfileIds) {
                cur.selectedProfileId
            } else {
                insertedProfileByGroup[nextGroupId]?.firstOrNull()
                    ?: allValidProfileIds.firstOrNull()
                    ?: -1L
            }
            cur.copy(
                selectedGroupId = nextGroupId,
                selectedProfileId = nextProfileId,
                lastProfileByGroup = cur.lastProfileByGroup.filter { (g, p) ->
                    g in insertedGroupIds && p in allValidProfileIds
                },
            )
        }
    }

    companion object {
        private const val LEGACY_DEFAULT_UA = "HacBox/1.0 sing-box/1.14"
        private val DEFAULT_SUBSCRIPTION_UA =
            "HacBox/${BuildConfig.VERSION_NAME} (Prefer ClashMeta Format; clash-verge; mihomo)"
        private const val FALLBACK_CLASH_UA = "clash-verge/v2.0.0"
        private const val FALLBACK_NEKOBOX_UA = "NekoBox/Android/1.3.8 (Prefer ClashMeta Format)"
        private const val FALLBACK_SINGBOX_UA = "sing-box/1.14.6"
        private const val FALLBACK_V2RAYN_UA = "v2rayN/7.0"
        private const val MAX_SUBSCRIPTION_BYTES = 16L * 1024L * 1024L
        private const val AUTO_UPDATE_FAILURE_BACKOFF_MS = 15L * 60L * 1000L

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

            val realNodes = profiles.filterNot { isLikelyInfoNode(it) }.ifEmpty { profiles }

            realNodes
                .filter { it.latencyMs > 0 }
                .minByOrNull { it.latencyMs }
                ?.let { return it }

            realNodes
                .firstOrNull { it.latencyMs != 0 }
                ?.let { return it }

            return realNodes.first()
        }

        /**
         * Matches deleted subscription profile IDs to their newly inserted replacements so
         * `CHAIN` hops, per-node `detourRef`, policy-group selections/members, and routing rules
         * survive subscription refreshes without degrading into dangling `node:<id>` references.
         * Priority: (1) exact `(name, protocol, server, port)`, (2) `(protocol, server, port)`, (3) `name`.
         */
        fun buildProfileIdRemap(
            oldProfiles: List<ProxyProfileEntity>,
            newProfiles: List<ProxyProfileEntity>,
        ): Map<Long, Long> {
            if (oldProfiles.isEmpty() || newProfiles.isEmpty()) return emptyMap()
            val remap = HashMap<Long, Long>(oldProfiles.size)
            val usedNewIds = HashSet<Long>(newProfiles.size)

            fun fullKey(p: ProxyProfileEntity) =
                "${p.name.trim()}\u0000${p.protocol.uppercase()}\u0000${p.server.trim().lowercase()}\u0000${p.serverPort}"
            fun endpointKey(p: ProxyProfileEntity) =
                "${p.protocol.uppercase()}\u0000${p.server.trim().lowercase()}\u0000${p.serverPort}"

            val newByFull = newProfiles.groupBy(::fullKey)
            oldProfiles.forEach { old ->
                val hit = newByFull[fullKey(old)]?.firstOrNull { it.id !in usedNewIds }
                if (hit != null) {
                    remap[old.id] = hit.id
                    usedNewIds += hit.id
                }
            }
            val newByName = newProfiles.groupBy { it.name.trim() }
            oldProfiles.forEach { old ->
                if (old.id in remap) return@forEach
                val hit = newByName[old.name.trim()]?.firstOrNull { it.id !in usedNewIds }
                if (hit != null) {
                    remap[old.id] = hit.id
                    usedNewIds += hit.id
                }
            }
            val newByEndpoint = newProfiles.groupBy(::endpointKey)
            oldProfiles.forEach { old ->
                if (old.id in remap || old.server.isBlank() || old.serverPort <= 0) return@forEach
                val hit = newByEndpoint[endpointKey(old)]?.firstOrNull { it.id !in usedNewIds }
                if (hit != null) {
                    remap[old.id] = hit.id
                    usedNewIds += hit.id
                }
            }
            return remap
        }
    }
}
