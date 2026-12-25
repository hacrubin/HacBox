package com.hacrubin.hacbox.data.sync

import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppLanguage
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.DomainStrategyOption
import com.hacrubin.hacbox.data.model.GroupType
import com.hacrubin.hacbox.data.model.Ipv6Mode
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.ProxySortMode
import com.hacrubin.hacbox.data.model.RuleSetSource
import com.hacrubin.hacbox.data.model.ThemeMode
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

const val SYNC_SCHEMA_VERSION = 1
const val SYNC_ENGINE_VERSION = 2
const val SYNC_KDF_PBKDF2_SHA256 = "pbkdf2-sha256"
const val SYNC_KDF_ITERATIONS = 120_000

object SyncModuleIds {
    const val SUBSCRIPTIONS = "subscriptions"
    const val POLICY_GROUPS = "policy_groups"
    const val ROUTING = "routing"
    const val CUSTOM_RULESETS = "custom_rulesets"
    const val PROXY_NETWORK = "proxy_network"
    const val PER_APP = "per_app"
    const val APPEARANCE = "appearance"

    const val SCOPE_SHARED = "shared"
    const val SCOPE_PLATFORM = "platform"

    val ALL: List<String> = listOf(
        SUBSCRIPTIONS,
        POLICY_GROUPS,
        ROUTING,
        CUSTOM_RULESETS,
        PROXY_NETWORK,
        PER_APP,
        APPEARANCE,
    )

    fun normalize(requested: Collection<String>?): List<String> {
        if (requested.isNullOrEmpty()) return ALL
        val want = requested.map { it.trim().lowercase() }.toSet()
        val ordered = ALL.filter { it in want }
        return ordered
    }
}

@OptIn(ExperimentalSerializationApi::class)
val CloudSyncJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    coerceInputValues = true
    prettyPrint = true
}

@OptIn(ExperimentalSerializationApi::class)
val CloudSyncCompactJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    coerceInputValues = true
    prettyPrint = false
}

enum class CloudSyncErrorCode {
    REMOTE_NOT_FOUND,
    PASSWORD_REQUIRED,
    DECRYPT_FAILED,
    AUTH_REQUIRED,
    NETWORK_ERROR,
    CONFLICT,
    INVALID_DATA,
}

class CloudSyncException(
    val code: CloudSyncErrorCode,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

@Serializable
data class ModuleEnvelopeDto(
    val version: Int = 1,
    val scope: String = SyncModuleIds.SCOPE_SHARED,
    val updatedAtMs: Long = 0L,
    val deviceName: String = "",
    val platform: String = "android",
    val hash: String = "",
    val itemCount: Int = 0,
    val data: JsonElement,
)

@Serializable
data class ModuleMetaDto(
    val version: Int = 1,
    val scope: String = SyncModuleIds.SCOPE_SHARED,
    val updatedAtMs: Long = 0L,
    val deviceName: String = "",
    val platform: String = "android",
    val platforms: List<String>? = null,
    val hash: String = "",
    val itemCount: Int = 0,
)

@Serializable
data class SyncRuleSetEntryDto(
    val tag: String = "",
    val name: String = "",
    val sourceType: String = "REMOTE_URL",
    val format: String = "binary",
    val url: String = "",
    val mirrorAware: Boolean = true,
    val autoUpdateIntervalHr: Int = 24,
    val fileSizeBytes: Long = 0L,
    val lastUpdatedMs: Long = 0L,
    val lastError: String = "",
    val ready: Boolean = false,
)

/**
 * Outer wire document stored on WebDAV.
 * Matches Go `core-daemon/internal/cloudsync/schema.go` Envelope byte-for-byte.
 */
@Serializable
data class SyncEnvelopeDto(
    val schemaVersion: Int = SYNC_SCHEMA_VERSION,
    val engineVersion: Int = 0,
    val encrypted: Boolean = false,
    val kdf: String? = null,
    val iterations: Int? = null,
    val salt: String? = null,
    val nonce: String? = null,
    val ciphertext: String? = null,
    val payload: SyncPayloadDto? = null,
    val updatedAtMs: Long = 0L,
    val deviceName: String = "",
    val platform: String = "android",
    val groupCount: Int = 0,
    val profileCount: Int = 0,
    val ruleCount: Int = 0,
    val moduleMetas: Map<String, ModuleMetaDto>? = null,
)

@Serializable
data class SyncRoutingProfileDto(
    val id: String = "default",
    val name: String = "Default",
    val defaultOutbound: String = "proxy",
    val orderIndex: Int = 0,
    val originGroupId: Long = 0L,
)

@Serializable
data class SyncPayloadDto(
    val schemaVersion: Int = SYNC_SCHEMA_VERSION,
    val engineVersion: Int = 0,
    val updatedAtMs: Long = 0L,
    val deviceName: String = "",
    val platform: String = "android",
    val groups: List<SyncGroupDto> = emptyList(),
    val profiles: List<SyncProfileDto> = emptyList(),
    val rules: List<SyncRoutingRuleDto> = emptyList(),
    val routingProfiles: List<SyncRoutingProfileDto> = emptyList(),
    val policyGroups: List<com.hacrubin.hacbox.data.model.PolicyGroupDto> = emptyList(),
    val customRuleSets: List<SyncRuleSetEntryDto> = emptyList(),
    val sharedSettings: SharedSettingsDto = SharedSettingsDto(),
    val platformSnapshots: Map<String, JsonElement> = emptyMap(),
    val modules: Map<String, ModuleEnvelopeDto> = emptyMap(),
)

/**
 * Matches Go `model.ProxyGroup` JSON keys exactly (`autoUpdateIntervalHr`, `expireMs`).
 */
@Serializable
data class SyncGroupDto(
    val id: Long = 0L,
    val name: String = "",
    val type: String = GroupType.MANUAL.name,
    val subscriptionUrl: String = "",
    val userAgent: String = "",
    val autoUpdate: Boolean = false,
    val autoUpdateIntervalHr: Int = 24,
    val lastUpdatedMs: Long = 0L,
    val uploadBytes: Long = -1L,
    val downloadBytes: Long = -1L,
    val totalBytes: Long = -1L,
    val expireMs: Long = -1L,
    val orderIndex: Int = 0,
    val importMode: String = "NODES_ONLY",
    val hostsJson: String = "",
    val finalOutbound: String = "",
    val routingProfileId: String = "",
)

/**
 * Matches Go `model.ProxyProfile` JSON keys exactly (`config`, `createdAt`, `txBytes`, `rxBytes`).
 */
@Serializable
data class SyncProfileDto(
    val id: Long = 0L,
    val groupId: Long = 0L,
    val name: String = "",
    val protocol: String = ProxyProtocol.VLESS.name,
    val config: ProxyConfig = ProxyConfig(),
    val latencyMs: Int = -1,
    val orderIndex: Int = 0,
    val createdAt: Long = 0L,
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
)

/**
 * Matches Go `model.RoutingRule` JSON keys exactly (including `packages` + desktop process matchers).
 */
@Serializable
data class SyncRoutingRuleDto(
    val id: Long = 0L,
    val name: String = "",
    val enabled: Boolean = true,
    val orderIndex: Int = 0,
    val domains: String = "",
    val domainSuffixes: String = "",
    val domainKeywords: String = "",
    val ipCidrs: String = "",
    val ruleSets: String = "",
    val ports: String = "",
    val packages: String = "",
    val network: String = "",
    val processNames: String = "",
    val processPaths: String = "",
    val processPathRegexes: String = "",
    val outbound: String = "direct",
    val originGroupId: Long = 0L,
    val profileId: String = "default",
    val userManaged: Boolean = false,
)

/**
 * Matches Go `cloudsync.SharedSettings` JSON keys exactly.
 */
@Serializable
data class SharedSettingsDto(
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
    val ruleSetSource: String = RuleSetSource.JSDELIVR_FIRST.name,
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
    val themeMode: String = ThemeMode.LIGHT.name,
    val pureBlackDark: Boolean = false,
    val seedColorIndex: Int = 0,
    val language: String = AppLanguage.SYSTEM.name,
    val proxySortMode: String = ProxySortMode.DEFAULT.name,
    val dashboardStyle: String = "",
    val proxyGridColumns: Int = 0,
    val policyGroupsEnabled: Boolean = false,
    val stripGroupEmojis: Boolean? = null,
    val overrideJson: String = "",
    val activeRoutingProfileId: String? = null,
)

@Serializable
data class AndroidPlatformSnapshotDto(
    val perAppEnabled: Boolean = false,
    val perAppBypassMode: Boolean = true,
    val perAppPackages: List<String> = emptyList(),
    val perAppBypassPackages: List<String>? = null,
    val perAppProxyPackages: List<String>? = null,
)

data class RemoteModuleInfo(
    val id: String,
    val scope: String,
    val version: Int = 1,
    val present: Boolean = false,
    val compatible: Boolean = false,
    val itemCount: Int = 0,
    val localCount: Int = 0,
    val updatedAtMs: Long = 0L,
    val deviceName: String = "",
    val platform: String = "",
    val changed: Boolean = false,
)

data class CloudRemoteMeta(
    val exists: Boolean,
    val encrypted: Boolean = false,
    val schemaVersion: Int = 0,
    val engineVersion: Int = 0,
    val updatedAtMs: Long = 0L,
    val deviceName: String = "",
    val platform: String = "",
    val groupCount: Int = 0,
    val profileCount: Int = 0,
    val ruleCount: Int = 0,
    val sizeBytes: Long = 0L,
    val modules: List<RemoteModuleInfo> = emptyList(),
)

data class CloudSyncPushResult(
    val meta: CloudRemoteMeta,
    val modules: List<String> = emptyList(),
)

data class CloudSyncPullResult(
    val groups: Int,
    val profiles: Int,
    val rules: Int,
    val deviceName: String,
    val platform: String,
    val updatedAtMs: Long,
    val appliedModules: List<String> = emptyList(),
    val failedRuleSets: List<String> = emptyList(),
    val conflictWarning: String? = null,
)

object CloudSyncMapper {
    private val configJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    // Keep the original subscription scope across devices. Pending recovery and
    // local measurements belong only to this device, including for legacy exports.
    internal fun exportGroup(group: ProxyGroupEntity) = toSyncGroup(group).copy(
        importMode = if (group.pendingSyncRouting) "FULL_CONFIG" else group.importMode,
        lastUpdatedMs = 0L,
        uploadBytes = -1L,
        downloadBytes = -1L,
        totalBytes = -1L,
        expireMs = -1L,
    )

    internal fun exportProfile(profile: ProxyProfileEntity) = toSyncProfile(profile).copy(
        latencyMs = -1,
        txBytes = 0L,
        rxBytes = 0L,
        createdAt = 0L,
    )

    fun toSyncGroup(entity: ProxyGroupEntity): SyncGroupDto = SyncGroupDto(
        id = entity.id,
        name = entity.name,
        type = entity.type,
        subscriptionUrl = entity.subscriptionUrl,
        userAgent = entity.userAgent,
        autoUpdate = entity.autoUpdate,
        autoUpdateIntervalHr = entity.autoUpdateIntervalHours,
        lastUpdatedMs = entity.lastUpdatedMs,
        uploadBytes = entity.uploadBytes,
        downloadBytes = entity.downloadBytes,
        totalBytes = entity.totalBytes,
        expireMs = entity.expireTimestampMs,
        orderIndex = entity.orderIndex,
        importMode = entity.importMode,
        hostsJson = entity.hostsJson,
        finalOutbound = entity.finalOutbound,
        routingProfileId = entity.routingProfileId.trim(),
    )

    fun fromSyncGroup(dto: SyncGroupDto): ProxyGroupEntity = ProxyGroupEntity(
        id = dto.id.coerceAtLeast(0L),
        name = dto.name.ifBlank { "Group" },
        type = runCatching { GroupType.valueOf(dto.type).name }.getOrDefault(GroupType.MANUAL.name),
        subscriptionUrl = dto.subscriptionUrl,
        userAgent = com.hacrubin.hacbox.data.repo.HacBoxRepository.normalizeStoredUserAgent(dto.userAgent),
        uploadBytes = dto.uploadBytes,
        downloadBytes = dto.downloadBytes,
        totalBytes = dto.totalBytes,
        expireTimestampMs = dto.expireMs,
        lastUpdatedMs = dto.lastUpdatedMs,
        orderIndex = dto.orderIndex,
        autoUpdate = dto.autoUpdate,
        autoUpdateIntervalHours = dto.autoUpdateIntervalHr.coerceIn(1, 720),
        importMode = if (dto.importMode.equals("FULL_CONFIG", ignoreCase = true)) "FULL_CONFIG" else "NODES_ONLY",
        hostsJson = dto.hostsJson,
        finalOutbound = dto.finalOutbound,
        routingProfileId = dto.routingProfileId.trim(),
    )

    fun toSyncProfile(entity: ProxyProfileEntity): SyncProfileDto {
        val cfg = runCatching {
            configJson.decodeFromString(ProxyConfig.serializer(), entity.configJson)
        }.getOrElse {
            ProxyConfig(
                protocol = entity.protocolEnum,
                server = entity.server,
                serverPort = entity.serverPort,
            )
        }
        return SyncProfileDto(
            id = entity.id,
            groupId = entity.groupId,
            name = entity.name,
            protocol = entity.protocol,
            config = cfg,
            latencyMs = entity.latencyMs,
            orderIndex = entity.orderIndex,
            createdAt = entity.createdAtMs,
            txBytes = entity.uplinkBytes,
            rxBytes = entity.downlinkBytes,
        )
    }

    fun fromSyncProfile(dto: SyncProfileDto): ProxyProfileEntity {
        val protocol = runCatching { ProxyProtocol.valueOf(dto.protocol) }
            .getOrDefault(dto.config.protocol)
        val normalizedCfg = dto.config.copy(protocol = protocol)
        return ProxyProfileEntity(
            id = dto.id.coerceAtLeast(0L),
            groupId = dto.groupId.coerceAtLeast(0L),
            name = dto.name.ifBlank { normalizedCfg.server.ifBlank { "Node" } },
            protocol = protocol.name,
            server = normalizedCfg.server,
            serverPort = normalizedCfg.serverPort,
            configJson = configJson.encodeToString(ProxyConfig.serializer(), normalizedCfg),
            latencyMs = dto.latencyMs,
            uplinkBytes = dto.txBytes,
            downlinkBytes = dto.rxBytes,
            orderIndex = dto.orderIndex,
            createdAtMs = if (dto.createdAt > 0L) dto.createdAt else System.currentTimeMillis(),
        )
    }

    fun toSyncRule(entity: RoutingRuleEntity): SyncRoutingRuleDto {
        val isManualSubRule = entity.originGroupId > 0L &&
            entity.profileId == RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID
        val syncedProfileId = if (entity.originGroupId > 0L) {
            if (isManualSubRule) RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID else ""
        } else {
            entity.profileId.ifBlank { "default" }
        }
        return SyncRoutingRuleDto(
            id = entity.id,
            name = entity.name,
            enabled = entity.enabled,
            orderIndex = entity.orderIndex,
            domains = entity.domains,
            domainSuffixes = entity.domainSuffixes,
            domainKeywords = entity.domainKeywords,
            ipCidrs = entity.ipCidrs,
            ruleSets = entity.ruleSets,
            ports = entity.ports,
            packages = entity.packages,
            network = entity.network,
            outbound = entity.outbound,
            originGroupId = entity.originGroupId,
            profileId = syncedProfileId,
            userManaged = isManualSubRule,
        )
    }

    /**
     * Converts a synced routing rule into Android's Room entity.
     * Returns null for any rule carrying desktop-only process matchers (even when combined with
     * domains/ports/CIDRs), because dropping the process constraint on Android would silently
     * broaden the rule; CloudSyncClient preserves these entries verbatim on push.
     */
    fun fromSyncRuleOrNull(dto: SyncRoutingRuleDto): RoutingRuleEntity? {
        val hasDesktopOnlyProcess = dto.processNames.isNotBlank() ||
            dto.processPaths.isNotBlank() ||
            dto.processPathRegexes.isNotBlank()
        if (hasDesktopOnlyProcess) {
            return null
        }
        val normalizedOrigin = dto.originGroupId.coerceAtLeast(0L)
        val resolvedProfileId = if (normalizedOrigin > 0L) {
            if (dto.userManaged || dto.profileId.trim() == RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID) {
                RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID
            } else {
                com.hacrubin.hacbox.data.db.RoutingProfileEntity.DEFAULT_ID
            }
        } else {
            dto.profileId.trim().ifBlank { "default" }
        }
        return RoutingRuleEntity(
            id = dto.id.coerceAtLeast(0L),
            name = dto.name.ifBlank { "Rule" },
            enabled = dto.enabled,
            orderIndex = dto.orderIndex,
            domains = dto.domains,
            domainSuffixes = dto.domainSuffixes,
            domainKeywords = dto.domainKeywords,
            ipCidrs = dto.ipCidrs,
            ports = dto.ports,
            packages = dto.packages,
            network = dto.network,
            outbound = dto.outbound.ifBlank { "direct" },
            ruleSets = dto.ruleSets,
            originGroupId = normalizedOrigin,
            profileId = resolvedProfileId,
        )
    }

    fun toSyncRoutingProfile(entity: com.hacrubin.hacbox.data.db.RoutingProfileEntity): SyncRoutingProfileDto =
        SyncRoutingProfileDto(
            id = entity.id,
            name = entity.name,
            defaultOutbound = entity.defaultOutbound,
            orderIndex = entity.orderIndex,
            originGroupId = entity.originGroupId,
        )

    fun fromSyncRoutingProfile(dto: SyncRoutingProfileDto): com.hacrubin.hacbox.data.db.RoutingProfileEntity =
        com.hacrubin.hacbox.data.db.RoutingProfileEntity(
            id = dto.id.trim().ifBlank { "default" },
            name = dto.name.trim().ifBlank { "Default" },
            defaultOutbound = if (dto.defaultOutbound.equals("direct", ignoreCase = true)) "direct" else "proxy",
            orderIndex = dto.orderIndex,
            originGroupId = dto.originGroupId.coerceAtLeast(0L),
        )

    fun toSyncRuleSetEntry(entity: com.hacrubin.hacbox.data.db.CustomRuleSetEntity): SyncRuleSetEntryDto =
        SyncRuleSetEntryDto(
            tag = entity.tag,
            name = entity.name,
            sourceType = entity.sourceType.ifBlank { "REMOTE_URL" },
            format = entity.format.ifBlank { "binary" },
            url = entity.url,
            mirrorAware = entity.mirrorAware,
            autoUpdateIntervalHr = entity.autoUpdateIntervalHours.coerceIn(1, 720),
            fileSizeBytes = entity.fileSizeBytes,
            lastUpdatedMs = entity.lastUpdatedMs,
            lastError = entity.lastError,
            ready = entity.fileSizeBytes > 0L,
        )

    fun fromSyncRuleSetEntry(dto: SyncRuleSetEntryDto): com.hacrubin.hacbox.data.db.CustomRuleSetEntity? {
        val cleanTag = com.hacrubin.hacbox.data.repo.RuleSetManager.validateTag(dto.tag) ?: return null
        if (com.hacrubin.hacbox.data.repo.RuleSetManager.isBundledTag(cleanTag)) return null
        return com.hacrubin.hacbox.data.db.CustomRuleSetEntity(
            tag = cleanTag,
            name = dto.name.trim().ifBlank { cleanTag },
            sourceType = dto.sourceType.trim().ifBlank { "REMOTE_URL" },
            format = if (dto.format.equals("source", ignoreCase = true)) "source" else "binary",
            url = dto.url.trim(),
            mirrorAware = dto.mirrorAware,
            autoUpdateIntervalHours = dto.autoUpdateIntervalHr.coerceIn(1, 720),
            fileSizeBytes = 0L,
            lastUpdatedMs = 0L,
            lastError = "",
        )
    }

    fun buildPayload(
        settings: AppSettings,
        groups: List<ProxyGroupEntity>,
        profiles: List<ProxyProfileEntity>,
        rules: List<RoutingRuleEntity>,
        deviceName: String,
        existingSnapshots: Map<String, JsonElement> = emptyMap(),
        existingDesktopOnlyRules: List<SyncRoutingRuleDto> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
        policyGroups: List<com.hacrubin.hacbox.data.model.PolicyGroupDto> = emptyList(),
        routingProfiles: List<com.hacrubin.hacbox.data.db.RoutingProfileEntity> = emptyList(),
    ): SyncPayloadDto {
        val snaps = LinkedHashMap<String, JsonElement>(existingSnapshots)
        val androidSnap = AndroidPlatformSnapshotDto(
            perAppEnabled = settings.perAppEnabled,
            perAppBypassMode = settings.perAppBypassMode,
            perAppPackages = settings.perAppPackages.sorted(),
            perAppBypassPackages = settings.perAppBypassPackages.sorted(),
            perAppProxyPackages = settings.perAppProxyPackages.sorted(),
        )
        snaps["android"] = CloudSyncCompactJson.encodeToJsonElement(androidSnap)

        // Guarantee unique positive rule IDs across local Android rules and preserved
        // desktop-only process rules so deleting one rule on Desktop never deletes another.
        val usedIds = HashSet<Long>(rules.size + existingDesktopOnlyRules.size)
        var nextFreeId = maxOf(
            rules.maxOfOrNull { it.id } ?: 0L,
            existingDesktopOnlyRules.maxOfOrNull { it.id } ?: 0L,
        ) + 1L
        val preservedDtos = existingDesktopOnlyRules.map { dto ->
            if (dto.id > 0L && usedIds.add(dto.id)) {
                dto
            } else {
                while (nextFreeId in usedIds) nextFreeId++
                val assigned = nextFreeId++
                usedIds.add(assigned)
                dto.copy(id = assigned)
            }
        }
        val localDtos = rules.map { entity ->
            val dto = toSyncRule(entity)
            if (dto.id > 0L && usedIds.add(dto.id)) {
                dto
            } else {
                while (nextFreeId in usedIds) nextFreeId++
                val assigned = nextFreeId++
                usedIds.add(assigned)
                dto.copy(id = assigned)
            }
        }
        val mergedRules = localDtos + preservedDtos
        return SyncPayloadDto(
            schemaVersion = SYNC_SCHEMA_VERSION,
            updatedAtMs = nowMs,
            deviceName = deviceName,
            platform = "android",
            groups = groups.map(::exportGroup),
            profiles = profiles.map(::exportProfile),
            rules = mergedRules,
            routingProfiles = routingProfiles.map(::toSyncRoutingProfile),
            policyGroups = policyGroups,
            sharedSettings = SharedSettingsDto(
                outboundMode = settings.outboundMode.name,
                allowLan = settings.allowLan,
                strictRoute = settings.strictRoute,
                ipv6Mode = settings.ipv6Mode.name,
                tunMtu = settings.tunMtu,
                tunStack = settings.tunStack,
                sniffEnabled = settings.sniffEnabled,
                resolveDestination = settings.resolveDestination,
                bypassLan = settings.bypassLan,
                bypassLanInCore = settings.bypassLanInCore,
                ruleSetSource = settings.ruleSetSource.name,
                remoteDns = settings.remoteDns,
                remoteDnsStrategy = settings.remoteDnsStrategy.name,
                directDns = settings.directDns,
                directDnsStrategy = settings.directDnsStrategy.name,
                localDnsDomainSuffixes = settings.localDnsDomainSuffixes,
                serverDomainStrategy = settings.serverDomainStrategy.name,
                enableDnsRouting = settings.enableDnsRouting,
                enableFakeDns = settings.enableFakeDns,
                urlTestUrl = settings.urlTestUrl,
                urlTestConcurrency = settings.urlTestConcurrency,
                themeMode = settings.themeMode.name,
                pureBlackDark = settings.pureBlackDark,
                seedColorIndex = settings.seedColorIndex,
                language = settings.language.name,
                proxySortMode = settings.proxySortMode.name,
                dashboardStyle = settings.dashboardStyle.name,
                proxyGridColumns = settings.proxyGridColumns,
                policyGroupsEnabled = settings.policyGroupsEnabled,
                stripGroupEmojis = settings.stripGroupEmojis,
                overrideJson = settings.overrideJson,
                activeRoutingProfileId = settings.activeRoutingProfileId.ifBlank { "default" },
            ),
            platformSnapshots = snaps,
        )
    }

    fun mergePayloadIntoSettings(
        local: AppSettings,
        payload: SyncPayloadDto,
        nowMs: Long = System.currentTimeMillis(),
    ): AppSettings {
        val s = payload.sharedSettings
        val androidSnap = payload.platformSnapshots["android"]?.let { el ->
            runCatching {
                CloudSyncCompactJson.decodeFromJsonElement<AndroidPlatformSnapshotDto>(el)
            }.getOrNull()
        }

        return local.copy(
            allowLan = s.allowLan,
            strictRoute = s.strictRoute,
            ipv6Mode = runCatching { Ipv6Mode.valueOf(s.ipv6Mode) }.getOrDefault(local.ipv6Mode),
            tunMtu = if (s.tunMtu in 1280..9000) s.tunMtu else local.tunMtu,
            tunStack = s.tunStack.ifBlank { local.tunStack },
            sniffEnabled = s.sniffEnabled,
            resolveDestination = s.resolveDestination,
            bypassLan = s.bypassLan,
            bypassLanInCore = s.bypassLanInCore,
            ruleSetSource = runCatching { RuleSetSource.valueOf(s.ruleSetSource) }.getOrDefault(local.ruleSetSource),
            remoteDns = s.remoteDns.ifBlank { local.remoteDns },
            remoteDnsStrategy = runCatching { DomainStrategyOption.valueOf(s.remoteDnsStrategy) }
                .getOrDefault(local.remoteDnsStrategy),
            directDns = s.directDns.ifBlank { local.directDns },
            directDnsStrategy = runCatching { DomainStrategyOption.valueOf(s.directDnsStrategy) }
                .getOrDefault(local.directDnsStrategy),
            localDnsDomainSuffixes = s.localDnsDomainSuffixes?.trim() ?: local.localDnsDomainSuffixes,
            serverDomainStrategy = runCatching { DomainStrategyOption.valueOf(s.serverDomainStrategy) }
                .getOrDefault(local.serverDomainStrategy),
            enableDnsRouting = s.enableDnsRouting,
            enableFakeDns = s.enableFakeDns,
            urlTestUrl = s.urlTestUrl.ifBlank { local.urlTestUrl },
            urlTestConcurrency = if (s.urlTestConcurrency > 0) s.urlTestConcurrency else local.urlTestConcurrency,
            themeMode = runCatching { ThemeMode.valueOf(s.themeMode) }.getOrDefault(local.themeMode),
            pureBlackDark = s.pureBlackDark,
            seedColorIndex = s.seedColorIndex,
            language = runCatching { AppLanguage.valueOf(s.language) }.getOrDefault(local.language),
            policyGroupsEnabled = if (payload.policyGroups.isNotEmpty() || s.policyGroupsEnabled) {
                s.policyGroupsEnabled
            } else {
                local.policyGroupsEnabled
            },
            stripGroupEmojis = s.stripGroupEmojis ?: local.stripGroupEmojis,
            overrideJson = s.overrideJson.ifEmpty { local.overrideJson },
            activeRoutingProfileId = s.activeRoutingProfileId?.trim()?.ifBlank { "default" } ?: local.activeRoutingProfileId,
            perAppEnabled = androidSnap?.perAppEnabled ?: local.perAppEnabled,
            perAppBypassMode = androidSnap?.perAppBypassMode ?: local.perAppBypassMode,
            perAppPackages = androidSnap?.perAppPackages?.toSet() ?: local.perAppPackages,
            perAppBypassPackages = when {
                androidSnap?.perAppBypassPackages != null -> androidSnap.perAppBypassPackages.toSet()
                androidSnap != null && androidSnap.perAppBypassMode -> androidSnap.perAppPackages.toSet()
                else -> local.perAppBypassPackages
            },
            perAppProxyPackages = when {
                androidSnap?.perAppProxyPackages != null -> androidSnap.perAppProxyPackages.toSet()
                androidSnap != null && !androidSnap.perAppBypassMode -> androidSnap.perAppPackages.toSet()
                else -> local.perAppProxyPackages
            },
            syncLastAtMs = nowMs,
            syncLastDevice = payload.deviceName,
        )
    }
}
