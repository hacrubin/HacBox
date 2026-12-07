package com.hacrubin.hacbox.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.hacrubin.hacbox.data.model.GroupType
import com.hacrubin.hacbox.data.model.ProxyProtocol

@Entity(tableName = "proxy_groups")
data class ProxyGroupEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val type: String = GroupType.MANUAL.name,
    val subscriptionUrl: String = "",
    val userAgent: String = "",
    val uploadBytes: Long = -1L,
    val downloadBytes: Long = -1L,
    val totalBytes: Long = -1L,
    val expireTimestampMs: Long = -1L,
    val lastUpdatedMs: Long = 0L,
    val orderIndex: Int = 0,
    val autoUpdate: Boolean = false,
    val autoUpdateIntervalHours: Int = 24,
    val importMode: String = "NODES_ONLY", // "NODES_ONLY" | "FULL_CONFIG"
    val hostsJson: String = "",
) {
    val groupType: GroupType
        get() = runCatching { GroupType.valueOf(type) }.getOrDefault(GroupType.MANUAL)
}

@Entity(
    tableName = "proxy_profiles",
    foreignKeys = [
        ForeignKey(
            entity = ProxyGroupEntity::class,
            parentColumns = ["id"],
            childColumns = ["groupId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["groupId"])],
)
data class ProxyProfileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val groupId: Long,
    val name: String,
    val protocol: String = ProxyProtocol.VLESS.name,
    val server: String = "",
    val serverPort: Int = 443,
    val configJson: String = "{}",
    val latencyMs: Int = -1, // -1 = untested, 0 = failed/timeout, >0 = ms
    val uplinkBytes: Long = 0L,
    val downlinkBytes: Long = 0L,
    val orderIndex: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    val protocolEnum: ProxyProtocol
        get() = runCatching { ProxyProtocol.valueOf(protocol) }.getOrDefault(ProxyProtocol.VLESS)
}

@Entity(tableName = "routing_rules")
data class RoutingRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val enabled: Boolean = true,
    val orderIndex: Int = 0,
    val domains: String = "",        // comma/newline separated exact domains
    val domainSuffixes: String = "", // comma/newline separated suffixes e.g. cn, baidu.com
    val domainKeywords: String = "", // comma/newline separated keywords
    val ipCidrs: String = "",        // comma/newline separated CIDRs e.g. 192.168.0.0/16
    val ports: String = "",          // comma separated ports e.g. 53, 443
    val packages: String = "",       // Android package names
    val network: String = "",        // "", "tcp", "udp"
    val outbound: String = "direct", // "proxy", "direct", "block", "pg:<tag>", "node:<id>"
    val ruleSets: String = "",       // comma separated sing-box rule-set tags e.g. geosite-cn, geoip-cn
    val originGroupId: Long = 0L,    // 0 = user/global rule; >0 = imported from FULL_CONFIG subscription
)

@Entity(
    tableName = "policy_groups",
    indices = [Index(value = ["tag", "originGroupId"], unique = true)],
)
data class PolicyGroupEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val tag: String,
    val type: String = "selector", // "selector" | "urltest" | "fallback"
    val selected: String = "",
    val memberRefsJson: String = "[]",
    val sourceGroupIdsJson: String = "[]",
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
    val originGroupId: Long = 0L,    // 0 = user/global group; >0 = imported from FULL_CONFIG subscription
)
