package com.hacrubin.hacbox.data.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

@Serializable
enum class ProxyProtocol(val displayName: String, val shortTag: String) {
    VLESS("VLESS", "VLESS"),
    VMESS("VMess", "VMess"),
    SHADOWSOCKS("Shadowsocks", "SS"),
    TROJAN("Trojan", "Trojan"),
    HYSTERIA2("Hysteria2", "HY2"),
    HYSTERIA("Hysteria", "HY1"),
    TUIC("TUIC", "TUIC"),
    ANYTLS("AnyTLS", "AnyTLS"),
    SHADOWTLS("ShadowTLS", "STLS"),
    SSH("SSH", "SSH"),
    SNELL("Snell", "Snell"),
    WIREGUARD("WireGuard", "WG"),
    NAIVE("NaiveProxy", "Naive"),
    SHADOWSOCKSR("ShadowsocksR", "SSR"),
    JUICITY("Juicity", "Juicity"),
    MIERU("Mieru", "Mieru"),
    TRUSTTUNNEL("TrustTunnel", "TT"),
    MASQUE("MASQUE", "MASQUE"),
    OPENVPN("OpenVPN", "OVPN"),
    OPENCONNECT("OpenConnect", "OC"),
    SOCKS5("SOCKS", "SOCKS"),
    HTTP("HTTP", "HTTP"),
    CHAIN("Chain", "CHAIN"),
    CUSTOM("Custom sing-box", "JSON"),
}

@Immutable
@Serializable
data class ProxyConfig(
    val protocol: ProxyProtocol = ProxyProtocol.VLESS,
    val server: String = "",
    val serverPort: Int = 443,
    // Auth & Protocol-specific
    val uuid: String = "",
    val password: String = "",
    val username: String = "",
    val method: String = "aes-256-gcm",
    val alterId: Int = 0,
    val security: String = "auto",
    val flow: String = "",
    val packetEncoding: String = "xudp",
    // Shadowsocks plugin
    val plugin: String = "",
    val pluginOpts: String = "",
    val ssUotVersion: Int = 0,
    val tcpOnly: Boolean = false,
    // Transport (tcp / ws / grpc / http / httpupgrade / xhttp / quic)
    val transport: String = "tcp",
    val transportHeaders: Map<String, List<String>> = emptyMap(),
    val httpMethod: String = "",
    val transportPath: String = "",
    val transportHost: String = "",
    val grpcServiceName: String = "",
    val xhttpMode: String = "",
    val xhttpExtra: String = "",
    val vlessEncryption: String = "",
    val wsEarlyData: Int = 0,
    val wsEarlyDataHeader: String = "",
    val wgAmnezia: Map<String, String> = emptyMap(),
    val realmUrl: String = "",
    val realmId: String = "",
    val realmToken: String = "",
    val realmStun: List<String> = emptyList(),
    val realmIpVersion: Int = 0,
    val ocFlavor: String = "",
    val ocPath: String = "",
    val ocAuthGroup: String = "",
    val ocCookie: String = "",
    val ocNoUdp: Boolean = false,
    val ocFingerprint: String = "",
    val ocCa: String = "",
    val ocCertificate: String = "",
    val ocKey: String = "",
    // TLS / Reality / uTLS / ECH
    val tlsEnabled: Boolean = false,
    val sni: String = "",
    val alpn: List<String> = emptyList(),
    val allowInsecure: Boolean = false,
    val tlsCertificate: String = "",
    val utlsFingerprint: String = "",
    val realityEnabled: Boolean = false,
    val realityPublicKey: String = "",
    val realityShortId: String = "",
    val echEnabled: Boolean = false,
    val echConfig: String = "",
    val echQueryServerName: String = "",
    // Multiplex (h2mux / smux / yamux)
    val muxEnabled: Boolean = false,
    val muxProtocol: String = "h2mux",
    val muxMaxConnections: Int = 0,
    val muxMinStreams: Int = 0,
    val muxMaxStreams: Int = 0,
    val muxPadding: Boolean = false,
    // NaiveProxy
    val naiveQuic: Boolean = false,
    val naiveUot: Boolean = false,
    val naiveUotVersion: Int = 0,
    val naiveInsecureConcurrency: Int = 0,
    // SOCKS version ("5" | "4a" | "4")
    val socksVersion: String = "",
    // Hysteria2 / Hysteria v1 (for Hy2, 0 omits up_mbps/down_mbps for adaptive BBR; Hy1 defaults to 50/100)
    val upMbps: Int = 0,
    val downMbps: Int = 0,
    val obfsType: String = "",
    val obfsPassword: String = "",
    val serverPorts: List<String> = emptyList(),
    val hopInterval: String = "",
    // AnyTLS
    val idleSessionCheckInterval: String = "",
    val idleSessionTimeout: String = "",
    val minIdleSession: Int = 0,
    // ShadowTLS (1/2/3) & Snell (4/6)
    val protocolVersion: Int = 0,
    // SSH
    val sshPrivateKey: String = "",
    val sshPrivateKeyPassphrase: String = "",
    val sshHostKey: List<String> = emptyList(),
    val sshClientVersion: String = "",
    // Snell
    val snellUserKey: String = "",
    val snellReuse: Boolean = false,
    val snellMode: String = "",
    // TUIC
    val congestionControl: String = "bbr",
    val udpRelayMode: String = "native",
    val zeroRttHandshake: Boolean = false,
    // WireGuard
    val wgPrivateKey: String = "",
    val wgPeerPublicKey: String = "",
    val wgPreSharedKey: String = "",
    val wgLocalAddresses: List<String> = listOf("10.0.0.2/32"),
    val wgReserved: List<Int> = emptyList(),
    val wgMtu: Int = 1280,
    // ShadowsocksR (SSR)
    val ssrProtocol: String = "",
    val ssrProtocolParam: String = "",
    val ssrObfs: String = "",
    val ssrObfsParam: String = "",
    // Juicity
    val juicityPinnedCertSha256: String = "",
    // Mieru
    val mieruPortRange: String = "",
    val mieruTransport: String = "",
    val mieruMultiplexing: String = "",
    val mieruHandshakeMode: String = "",
    val mieruTrafficPattern: String = "",
    val mieruMtu: Int = 0,
    val mieruDialerProtocol: String = "",
    val mieruDialerHost: String = "",
    val mieruDialerPort: Int = 0,
    val mieruDialerUdpAssociate: Boolean = false,
    val mieruDialerUsername: String = "",
    val mieruDialerPassword: String = "",
    // TrustTunnel
    val trustTunnelQuic: Boolean = false,
    val trustTunnelHealthCheck: Boolean = false,
    // MASQUE (RFC 9484 CONNECT-IP)
    val masquePrivateKey: String = "",
    val masquePublicKey: String = "",
    val masqueLocalAddresses: List<String> = emptyList(),
    val masqueUri: String = "",
    val masqueMtu: Int = 0,
    val masqueNetwork: String = "",
    // OpenVPN (pure-Go openvpn-client endpoint)
    val ovpnMode: String = "",
    val ovpnNetwork: String = "",
    val ovpnCaCert: String = "",
    val ovpnPeerFingerprints: List<String> = emptyList(),
    val ovpnClientCert: String = "",
    val ovpnClientKey: String = "",
    val ovpnStaticKey: String = "",
    val ovpnTlsCryptType: String = "",
    val ovpnTlsCryptKey: String = "",
    val ovpnKeyDirection: String = "",
    val ovpnCipher: String = "",
    val ovpnDataCiphers: List<String> = emptyList(),
    val ovpnAuth: String = "",
    val ovpnLocalAddresses: List<String> = emptyList(),
    val ovpnMtu: Int = 0,
    // Optional per-node entry DNS server extracted from Clash `dns.nameserver-policy`
    val serverDns: String = "",
    val serverDnsFallbacks: List<String> = emptyList(),
    // Custom sing-box full JSON config
    val rawSingBoxJson: String = "",
    // Phase 1: Per-node upstream proxy (Clash dialer-proxy compatible) and multi-hop CHAIN profiles
    val detourRef: String = "",
    val chainHops: List<String> = emptyList(),
    // Subscription provenance (provider name + pre-deduplication node name) for stable refresh identity
    val sourceProvider: String = "",
    val sourceName: String = "",
)

@Serializable
enum class GroupType {
    MANUAL,
    SUBSCRIPTION,
}

@Serializable
enum class OutboundMode(val label: String) {
    RULE("Rule"),
    GLOBAL("Global"),
    DIRECT("Direct"),
}

@Serializable
enum class ServiceMode(val label: String) {
    VPN("VPN (TUN)"),
    PROXY_ONLY("Proxy Only"),
}

@Serializable
enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    LIGHT("Light"),
    DARK("Dark"),
}

@Serializable
enum class AppLanguage(val nativeLabel: String) {
    SYSTEM("System"),
    ZH_CN("简体中文"),
    ZH_TW("繁體中文"),
    EN("English"),
}

@Serializable
enum class Ipv6Mode(val dnsStrategy: String) {
    DISABLE("ipv4_only"),
    ENABLE("prefer_ipv4"),
    PREFER("prefer_ipv6"),
    ONLY("ipv6_only"),
}

@Serializable
enum class DomainStrategyOption(val singBoxValue: String) {
    AUTO(""),
    PREFER_IPV4("prefer_ipv4"),
    PREFER_IPV6("prefer_ipv6"),
    IPV4_ONLY("ipv4_only"),
    IPV6_ONLY("ipv6_only"),
}

@Serializable
enum class RuleSetSource {
    JSDELIVR_FIRST,
    GITHUB_FIRST,
}

@Serializable
enum class ProxySortMode {
    DEFAULT,
    LATENCY_ASC,
    NAME_ASC,
}

@Serializable
enum class DashboardStyle {
    CLASSIC,
    LANDMARK,
    FOCUS,
    COMPACT,
}

/**
 * Strips leading emoji, regional indicator flags, and separator symbols for clean Prism display.
 * Always keep the underlying raw tag untouched for sing-box routing, hot-switching, and CloudSync.
 */
fun stripLeadingGroupEmoji(raw: String, enabled: Boolean = true): String {
    val s = raw.trim()
    if (!enabled || s.isEmpty()) return s
    var i = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        val isIgnorable = Character.isWhitespace(cp) ||
            cp == 0xFE0F || cp == 0xFE0E || cp == 0x200D ||
            cp == '|'.code || cp == '｜'.code || cp == '-'.code ||
            cp == '–'.code || cp == '—'.code || cp == '•'.code || cp == '·'.code ||
            cp in 0x1F1E6..0x1F1FF ||
            cp in 0x1F300..0x1FAFF ||
            cp in 0x2600..0x27BF ||
            cp in 0x2300..0x23FF ||
            cp in 0x2B00..0x2BFF
        if (isIgnorable) {
            i += Character.charCount(cp)
        } else {
            break
        }
    }
    return s.substring(i).trim().ifEmpty { s }
}

@Serializable
enum class CloudSyncProvider {
    NONE,
    WEBDAV,
}

@Immutable
@Serializable
data class TailscaleConfig(
    val enabled: Boolean = false,
    val hostname: String = "",
    val controlUrl: String = "",
    val authKey: String = "",
    val ephemeral: Boolean = false,
    val acceptRoutes: Boolean = false,
    val exitNode: String = "",
    val exitNodeAllowLanAccess: Boolean = false,
    val detourMode: String = "DIRECT", // DIRECT | PROXY
)

@Serializable
data class TailscalePeerStatus(
    val stableId: String = "",
    val hostName: String = "",
    val dnsName: String = "",
    val os: String = "",
    val tailscaleIps: List<String> = emptyList(),
    val online: Boolean = false,
    val exitNode: Boolean = false,
    val exitNodeOption: Boolean = false,
    val expired: Boolean = false,
    val active: Boolean = false,
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val lastSeen: Long = 0L,
    val keyExpiry: Long = 0L,
)

@Serializable
data class TailscaleStatusSnapshot(
    val running: Boolean = false,
    val endpointActive: Boolean = false,
    val backendState: String = "",
    val authUrl: String = "",
    val networkName: String = "",
    val magicDnsSuffix: String = "",
    val keyAuth: Boolean = false,
    val self: TailscalePeerStatus? = null,
    val exitNode: TailscalePeerStatus? = null,
    val peers: List<TailscalePeerStatus> = emptyList(),
    val error: String = "",
)

@Serializable
data class TailscalePingResult(
    val latencyMs: Double = 0.0,
    val isDirect: Boolean = false,
    val endpoint: String = "",
    val peerRelay: String = "",
    val derpRegionId: Int = 0,
    val derpRegionCode: String = "",
    val error: String = "",
)

@Serializable
data class RemoteMcpSettings(
    val local: Boolean = false,
    val tailnet: Boolean = false,
    val funnel: Boolean = false,
    val localPort: Int = 19890,
    val tailnetPort: Int = 443,
    val funnelPort: Int = 8443,
    val permission: String = "readonly",
    val writeLeaseLevel: String = "control",
    val writeLeaseUntilMs: Long = 0L,
    val allowRemoteStop: Boolean = false,
    val notifyOnWrite: Boolean = true,
) {
    val enabled: Boolean get() = local || tailnet || funnel
    val loopbackPort: Int? get() = localPort.takeIf { local }

    fun validate(settings: AppSettings) {
        val controller = settings.externalController
        require(permission in setOf("readonly", "control", "admin"))
        require(writeLeaseLevel == "control" && writeLeaseUntilMs >= 0)
        require(localPort in 1024..65535)
        if (local) {
            require(localPort != settings.mixedPort)
            require(!controller.enabled || localPort != controller.port)
            require(!controller.native.enabled || localPort != controller.native.port)
        }
        val ports = setOf(443, 8443, 10000)
        require(tailnetPort in ports && funnelPort in ports)
        require(!tailnet || !funnel || tailnetPort != funnelPort)
    }
}

data class AppSettings(
    val outboundMode: OutboundMode = OutboundMode.RULE,
    val serviceMode: ServiceMode = ServiceMode.VPN,
    val mixedPort: Int = 2080,
    val externalController: ExternalControllerSettings = ExternalControllerSettings(),
    val tailscale: TailscaleConfig = TailscaleConfig(),
    val appendHttpProxy: Boolean = false,
    val allowLan: Boolean = false,
    val strictRoute: Boolean = true,
    val ipv6Mode: Ipv6Mode = Ipv6Mode.ENABLE,
    val tunIpv6Enabled: Boolean = true,
    val tunMtu: Int = 9000,
    val tunStack: String = "gvisor",
    val tunInet4Address: String = TunNetworkUtils.DEFAULT_TUN_INET4,
    val tunInet6Address: String = TunNetworkUtils.DEFAULT_TUN_INET6,
    val allowBypassVpn: Boolean = false,
    val sniffEnabled: Boolean = true,
    val resolveDestination: Boolean = false,
    val bypassLan: Boolean = true,
    val bypassLanCidrs: String = TunNetworkUtils.DEFAULT_BYPASS_LAN_CIDRS,
    val bypassLanInCore: Boolean = true,
    val ruleSetSource: RuleSetSource = RuleSetSource.JSDELIVR_FIRST,
    val remoteDns: String = "https://1.1.1.1/dns-query",
    val remoteDnsStrategy: DomainStrategyOption = DomainStrategyOption.AUTO,
    val directDns: String = "https://223.5.5.5/dns-query",
    val directDnsStrategy: DomainStrategyOption = DomainStrategyOption.AUTO,
    val localDnsDomainSuffixes: String = "",
    val serverDomainStrategy: DomainStrategyOption = DomainStrategyOption.AUTO,
    val enableDnsRouting: Boolean = true,
    val enableFakeDns: Boolean = true,
    val perAppEnabled: Boolean = false,
    val perAppBypassMode: Boolean = true,
    val perAppPackages: Set<String> = emptySet(),
    val perAppBypassPackages: Set<String> = emptySet(),
    val perAppProxyPackages: Set<String> = emptySet(),
    val urlTestUrl: String = "https://www.google.com/generate_204",
    val urlTestConcurrency: Int = 20,
    val themeMode: ThemeMode = ThemeMode.LIGHT,
    val dynamicColor: Boolean = false,
    val pureBlackDark: Boolean = false,
    val seedColorIndex: Int = 0,
    val dashboardStyle: DashboardStyle = DashboardStyle.LANDMARK,
    val trafficIncludeProxy: Boolean = true,
    val trafficIncludeDirect: Boolean = true,
    val trafficMinBytes: Long = 0L,
    val language: AppLanguage = AppLanguage.SYSTEM,
    val selectedProfileId: Long = -1L,
    val selectedGroupId: Long = 1L,
    val activeRoutingProfileId: String = "default",
    val lastProfileByGroup: Map<Long, Long> = emptyMap(),
    val expandedProfileGroupIds: Set<Long> = emptySet(),
    val proxyGridColumns: Int = 2,
    val proxySortMode: ProxySortMode = ProxySortMode.DEFAULT,
    val policyGroupsEnabled: Boolean = false,
    val stripGroupEmojis: Boolean = true,
    val overrideJson: String = "",
    val proxyFloatingTestFab: Boolean = false,
    val navBarHapticsEnabled: Boolean = false,
    val autoCheckUpdate: Boolean = true,
    val dismissedUpdateVersion: String = "",
    // Cross-platform WebDAV cloud sync (local credentials excluded from synced payload)
    val syncProvider: CloudSyncProvider = CloudSyncProvider.NONE,
    val syncFileName: String = DEFAULT_SYNC_FILE_NAME,
    val syncEncryptionPassword: String = "",
    val syncLastAtMs: Long = 0L,
    val syncLastDevice: String = "",
    val lastAppliedSyncTxId: String = "",
    val syncModules: Set<String> = DEFAULT_SYNC_MODULES,
    val webdavUrl: String = "",
    val webdavUsername: String = "",
    val webdavPassword: String = "",
    val remoteMcp: RemoteMcpSettings = RemoteMcpSettings(),
) {
    val ipv6Enabled: Boolean
        get() = ipv6Mode != Ipv6Mode.DISABLE

    fun withPerAppBypassMode(bypassMode: Boolean): AppSettings {
        val nextActive = if (bypassMode) perAppBypassPackages else perAppProxyPackages
        return copy(
            perAppBypassMode = bypassMode,
            perAppPackages = nextActive,
        )
    }

    fun withPerAppPackages(bypassMode: Boolean, packages: Set<String>): AppSettings =
        if (bypassMode) {
            copy(
                perAppBypassPackages = packages,
                perAppPackages = if (perAppBypassMode) packages else perAppPackages,
            )
        } else {
            copy(
                perAppProxyPackages = packages,
                perAppPackages = if (!perAppBypassMode) packages else perAppPackages,
            )
        }

    companion object {
        const val DEFAULT_SYNC_FILE_NAME = "hacbox-sync-v1.json"
        val DEFAULT_SYNC_MODULES: Set<String> = linkedSetOf(
            "subscriptions",
            "policy_groups",
            "routing",
            "custom_rulesets",
            "proxy_network",
            "per_app",
            "appearance",
        )
    }
}
