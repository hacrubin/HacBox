package com.hacrubin.hacbox.data.model

import kotlinx.serialization.Serializable

enum class CoreState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
}

@Serializable
data class CoreStatsSnapshot(
    val running: Boolean = false,
    val uplinkTotal: Long = 0L,
    val downlinkTotal: Long = 0L,
    val proxyUplinkTotal: Long = 0L,
    val proxyDownlinkTotal: Long = 0L,
    val directUplinkTotal: Long = 0L,
    val directDownlinkTotal: Long = 0L,
    val activeConnections: Int = 0,
    val memoryBytes: Long = 0L,
    val goroutines: Int = 0,
    val logCount: Int = 0,
)

data class TrafficSample(
    val uplinkRate: Long = 0L,
    val downlinkRate: Long = 0L,
    val proxyUpRate: Long = 0L,
    val proxyDownRate: Long = 0L,
    val directUpRate: Long = 0L,
    val directDownRate: Long = 0L,
    val uplinkTotal: Long = 0L,
    val downlinkTotal: Long = 0L,
)

@Serializable
data class ActiveConnection(
    val id: String = "",
    val network: String = "tcp",
    val source: String = "",
    val destination: String = "",
    val domain: String = "",
    val protocol: String = "",
    val outbound: String = "",
    val rule: String = "",
    val process: String = "",
    val startTimeMs: Long = 0L,
    val upload: Long = 0L,
    val download: Long = 0L,
) {
    val displayHost: String
        get() = domain.ifBlank { destination }
}

@Serializable
data class AppTrafficDelta(
    val app: String = "",
    val profileId: Long = 0L,
    val proxyUp: Long = 0L,
    val proxyDown: Long = 0L,
    val directUp: Long = 0L,
    val directDown: Long = 0L,
)

@Serializable
data class DomainTrafficDelta(
    val domain: String = "",
    val proxyUp: Long = 0L,
    val proxyDown: Long = 0L,
    val directUp: Long = 0L,
    val directDown: Long = 0L,
)

@Serializable
data class CoreLogEntry(
    val id: Long = 0L,
    val timestampMs: Long = 0L,
    val level: Int = 4,
    val message: String = "",
) {
    val levelTag: String
        get() = when (level) {
            0, 1, 2 -> "ERROR"
            3 -> "WARN"
            4 -> "INFO"
            5 -> "DEBUG"
            else -> "TRACE"
        }
}

@Serializable
data class OutboundGroupSnapshot(
    val tag: String = "",
    val type: String = "selector",
    val selected: String = "",
    val resolved: String = "",
    val chain: List<String> = emptyList(),
    val delayMs: Int = -1,
    val selectable: Boolean = false,
    val all: List<String> = emptyList(),
    val delays: Map<String, Int> = emptyMap(),
)

@Serializable
data class PolicyGroupDto(
    val id: Long = 0L,
    val tag: String = "",
    val type: String = "selector",
    val selected: String = "",
    val memberRefs: List<String> = emptyList(),
    val sourceGroupIds: List<Long> = emptyList(),
    val includeAllNodes: Boolean = false,
    val includeRegex: String = "",
    val excludeRegex: String = "",
    val url: String = "",
    val intervalSec: Int = 600,
    val toleranceMs: Int = 50,
    val idleTimeoutSec: Int = 1800,
    val interruptExistConnections: Boolean = false,
    val hidden: Boolean = false,
    val orderIndex: Int = 0,
    val originGroupId: Long = 0L,
)

@Serializable
data class TopologyProfileInputDto(
    val id: Long,
    val groupId: Long,
    val name: String,
    val protocol: String,
    val config: ProxyConfig,
    val orderIndex: Int = 0,
    val ownedPolicyOnly: Boolean = false,
)

@Serializable
internal data class GroupYamlRequest(
    val profiles: List<TopologyProfileInputDto>,
    val policyGroups: List<PolicyGroupDto> = emptyList(),
    val rules: List<ParsedFullRuleDto> = emptyList(),
    val finalOutbound: String = "",
    val hosts: Map<String, List<String>> = emptyMap(),
)

@Serializable
internal data class GroupFileExport(
    val content: String,
    val exported: Int,
    val skipped: Int,
)

@Serializable
data class TopologyCompileRequestDto(
    val activeProfileId: Long,
    val activeGroupId: Long,
    val profiles: List<TopologyProfileInputDto>,
    val policyGroups: List<PolicyGroupDto> = emptyList(),
    val allPolicyGroups: List<PolicyGroupDto> = emptyList(),
    val policyGroupsEnabled: Boolean = false,
    val ruleOutbounds: List<String> = emptyList(),
    val serverDomainStrategy: String = "",
    val defaultUrlTestUrl: String = "",
    val outboundMode: String = "RULE",
)

@Serializable
data class TopologyCompileResultDto(
    val outbounds: List<kotlinx.serialization.json.JsonObject> = emptyList(),
    val endpoints: List<kotlinx.serialization.json.JsonObject> = emptyList(),
    val nodeDnsServers: Map<String, List<String>> = emptyMap(),
    val primaryTag: String = "proxy",
    val finalOutbound: String = "proxy",
    val ruleOutboundMap: Map<String, String> = emptyMap(),
    val tagToProfileId: Map<String, Long> = emptyMap(),
    val desiredSelections: Map<String, String> = emptyMap(),
    val defaultResolverServer: String = "dns-direct",
    val needsBlock: Boolean = false,
    val multiGroupMode: Boolean = false,
    val warnings: List<String> = emptyList(),
)

@Serializable
data class ParsedFullProxyDto(
    val name: String = "",
    val config: ProxyConfig = ProxyConfig(),
    val dialerProxyName: String = "",
    val dialerProxyIndex: Int? = null,
    val providerName: String = "",
)

@Serializable
data class ProxyProviderSpecDto(
    val name: String = "",
    val type: String = "",
    val url: String = "",
    val intervalSec: Int = 0,
    val filter: String = "",
    val excludeFilter: String = "",
    val headers: Map<String, String> = emptyMap(),
)

@Serializable
data class RuleProviderSpecDto(
    val name: String = "",
    val type: String = "",
    val behavior: String = "",
    val format: String = "",
    val url: String = "",
    val intervalSec: Int = 0,
)

@Serializable
data class ParsedFullPolicyGroupDto(
    val tag: String = "",
    val type: String = "selector",
    val members: List<String> = emptyList(),
    val providerMemberIndices: List<Int> = emptyList(),
    val useProviders: List<String> = emptyList(),
    val includeAllNodes: Boolean = false,
    val includeRegex: String = "",
    val excludeRegex: String = "",
    val matchedDynamicNodes: List<String> = emptyList(),
    val url: String = "",
    val intervalSec: Int = 0,
    val toleranceMs: Int = 0,
    val hidden: Boolean = false,
)

@Serializable
data class ParsedFullRuleDto(
    val name: String = "",
    val enabled: Boolean = true,
    val domains: String = "",
    val domainSuffixes: String = "",
    val domainKeywords: String = "",
    val ipCidrs: String = "",
    val ports: String = "",
    val packages: String = "",
    val network: String = "",
    val ruleSets: String = "",
    val outbound: String = "proxy",
)

@Serializable
data class FullSubscriptionBundleDto(
    val format: String = "",
    val proxies: List<ParsedFullProxyDto> = emptyList(),
    val proxyProviders: List<ProxyProviderSpecDto> = emptyList(),
    val policyGroups: List<ParsedFullPolicyGroupDto> = emptyList(),
    val ruleProviders: List<RuleProviderSpecDto> = emptyList(),
    val rules: List<ParsedFullRuleDto> = emptyList(),
    val hosts: Map<String, List<String>> = emptyMap(),
    val finalOutbound: String = "",
    val warnings: List<String> = emptyList(),
    val providerFetchFailures: List<String> = emptyList(),
    val validatedByCore: Boolean = false,
    val dependencyError: String = "",
) {
    val hasFullConfig: Boolean
        get() = policyGroups.isNotEmpty() || rules.isNotEmpty() || hosts.isNotEmpty() ||
            proxyProviders.isNotEmpty() || finalOutbound.isNotBlank()
}

@Serializable
data class GroupNodeAppendDto(
    val targetGroupTag: String = "*",
    val memberRefs: List<String> = emptyList(),
)

@Serializable
data class OverrideConfigDto(
    val enabled: Boolean = false,
    val prependRules: List<String> = emptyList(),
    val appendRules: List<String> = emptyList(),
    val hosts: Map<String, List<String>> = emptyMap(),
    val directDns: String = "",
    val remoteDns: String = "",
    val appendNodeGroups: List<GroupNodeAppendDto> = emptyList(),
    val jsonMergePatch: String = "",
)
