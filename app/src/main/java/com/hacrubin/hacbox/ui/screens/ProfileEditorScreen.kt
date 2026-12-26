package com.hacrubin.hacbox.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import com.hacrubin.hacbox.ui.components.FlCard
import com.hacrubin.hacbox.ui.components.FlagSafeText
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.PrismDialog
import com.hacrubin.hacbox.ui.components.PrismDropdownRow
import com.hacrubin.hacbox.ui.components.PrismGroupLabel
import com.hacrubin.hacbox.ui.components.PrismGroupedCard
import com.hacrubin.hacbox.ui.components.PrismHairlineDivider
import com.hacrubin.hacbox.ui.components.PrismHeaderDefaults
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.components.PrismSecondaryHeader
import com.hacrubin.hacbox.ui.components.PrismSwitchRow
import com.hacrubin.hacbox.ui.components.PrismTextField
import com.hacrubin.hacbox.ui.components.PrismTopIconButton
import com.hacrubin.hacbox.ui.components.prismPressable
import com.hacrubin.hacbox.ui.components.prismVerticalOverscroll
import com.hacrubin.hacbox.ui.i18n.LocalStrings
import com.hacrubin.hacbox.ui.theme.LocalPrismSurfaces
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource

private val TRANSPORT_OPTIONS = listOf(
    "tcp" to "TCP",
    "ws" to "WebSocket (WS)",
    "grpc" to "gRPC",
    "http" to "HTTP/2 (H2)",
    "httpupgrade" to "HTTPUpgrade",
    "xhttp" to "XHTTP (SplitHTTP)",
    "quic" to "QUIC",
)

private val OPENCONNECT_FLAVORS = listOf(
    "anyconnect" to "Cisco AnyConnect",
    "gp" to "GlobalProtect",
    "fortinet" to "Fortinet",
    "f5" to "F5",
    "pulse" to "Pulse Secure",
    "nc" to "Juniper Network Connect",
)

private val XHTTP_MODE_OPTIONS = listOf(
    "auto" to "auto",
    "packet-up" to "packet-up",
    "stream-up" to "stream-up",
    "stream-one" to "stream-one",
)

private val MUX_PROTOCOL_OPTIONS = listOf("h2mux", "smux", "yamux")
private val SOCKS_VERSION_OPTIONS = listOf("5", "4a", "4")

private fun transportDisplayLabel(raw: String): String =
    TRANSPORT_OPTIONS.firstOrNull { it.first.equals(raw, ignoreCase = true) }?.second
        ?: raw.uppercase()

@Composable
fun ProfileEditorScreen(
    initialId: Long,
    initialName: String,
    initialConfig: ProxyConfig,
    settings: AppSettings,
    allProfiles: List<com.hacrubin.hacbox.data.db.ProxyProfileEntity> = emptyList(),
    policyGroups: List<com.hacrubin.hacbox.data.model.PolicyGroupDto> = emptyList(),
    onValidateConfig: ((id: Long, name: String, config: ProxyConfig) -> Pair<String, Result<Unit>>)? = null,
    onValidateJson: (String) -> Result<Unit>,
    onSave: (id: Long, name: String, config: ProxyConfig) -> Unit,
    onBack: () -> Unit,
) {
    val strings = LocalStrings.current
    val surfaces = LocalPrismSurfaces.current
    val isEnglish = isEnglishLanguage(settings.language)

    var name by remember { mutableStateOf(initialName) }
    var protocol by remember {
        mutableStateOf(if (initialConfig.protocol == ProxyProtocol.CHAIN) ProxyProtocol.VLESS else initialConfig.protocol)
    }
    var server by remember { mutableStateOf(initialConfig.server) }
    var serverPort by remember { mutableStateOf(initialConfig.serverPort.toString()) }
    var uuid by remember { mutableStateOf(initialConfig.uuid) }
    var password by remember { mutableStateOf(initialConfig.password) }
    var username by remember { mutableStateOf(initialConfig.username) }
    var method by remember { mutableStateOf(initialConfig.method) }
    var ssPlugin by remember { mutableStateOf(initialConfig.plugin) }
    var ssPluginOpts by remember { mutableStateOf(initialConfig.pluginOpts) }
    var ssPluginMenuOpen by remember { mutableStateOf(false) }
    var ssCustomPluginMode by remember {
        mutableStateOf(
            initialConfig.plugin.isNotBlank() &&
                initialConfig.plugin.lowercase() !in setOf("obfs-local", "obfs", "simple-obfs", "v2ray-plugin", "shadow-tls", "shadowtls", "gost-plugin", "restls"),
        )
    }
    var flow by remember { mutableStateOf(initialConfig.flow) }
    var transport by remember { mutableStateOf(initialConfig.transport) }
    var transportPath by remember { mutableStateOf(initialConfig.transportPath) }
    var transportHost by remember { mutableStateOf(initialConfig.transportHost) }
    var grpcServiceName by remember { mutableStateOf(initialConfig.grpcServiceName) }
    var xhttpMode by remember { mutableStateOf(initialConfig.xhttpMode.ifBlank { "auto" }) }
    var xhttpExtra by remember { mutableStateOf(initialConfig.xhttpExtra) }
    var vlessEncryption by remember { mutableStateOf(initialConfig.vlessEncryption) }
    var wsEarlyData by remember { mutableStateOf(initialConfig.wsEarlyData.takeIf { it > 0 }?.toString().orEmpty()) }
    var wsEarlyDataHeader by remember { mutableStateOf(initialConfig.wsEarlyDataHeader) }
    var wgAmnezia by remember { mutableStateOf(initialConfig.wgAmnezia.entries.joinToString("\n") { "${it.key} = ${it.value}" }) }
    var realmUrl by remember { mutableStateOf(initialConfig.realmUrl) }
    var realmId by remember { mutableStateOf(initialConfig.realmId) }
    var realmToken by remember { mutableStateOf(initialConfig.realmToken) }
    var realmStun by remember { mutableStateOf(initialConfig.realmStun.joinToString(", ")) }
    var realmIpVersion by remember { mutableStateOf(initialConfig.realmIpVersion.takeIf { it > 0 }?.toString().orEmpty()) }
    var ocMenuOpen by remember { mutableStateOf(false) }
    var ocFlavor by remember { mutableStateOf(initialConfig.ocFlavor) }
    var ocPath by remember { mutableStateOf(initialConfig.ocPath) }
    var ocAuthGroup by remember { mutableStateOf(initialConfig.ocAuthGroup) }
    var ocCookie by remember { mutableStateOf(initialConfig.ocCookie) }
    var ocNoUdp by remember { mutableStateOf(initialConfig.ocNoUdp) }
    var ocFingerprint by remember { mutableStateOf(initialConfig.ocFingerprint) }
    var ocCa by remember { mutableStateOf(initialConfig.ocCa) }
    var ocCertificate by remember { mutableStateOf(initialConfig.ocCertificate) }
    var ocKey by remember { mutableStateOf(initialConfig.ocKey) }
    var wgPreSharedKey by remember { mutableStateOf(initialConfig.wgPreSharedKey) }
    var tlsEnabled by remember { mutableStateOf(initialConfig.tlsEnabled) }
    var sni by remember { mutableStateOf(initialConfig.sni) }
    var alpnText by remember { mutableStateOf(initialConfig.alpn.joinToString(", ")) }
    var allowInsecure by remember { mutableStateOf(initialConfig.allowInsecure) }
    var utlsFingerprint by remember { mutableStateOf(initialConfig.utlsFingerprint) }
    var realityEnabled by remember { mutableStateOf(initialConfig.realityEnabled) }
    var realityPublicKey by remember { mutableStateOf(initialConfig.realityPublicKey) }
    var realityShortId by remember { mutableStateOf(initialConfig.realityShortId) }
    var echEnabled by remember { mutableStateOf(initialConfig.echEnabled) }
    var echConfig by remember { mutableStateOf(initialConfig.echConfig) }
    var echQueryServerName by remember { mutableStateOf(initialConfig.echQueryServerName) }
    var muxEnabled by remember { mutableStateOf(initialConfig.muxEnabled) }
    var muxProtocol by remember { mutableStateOf(initialConfig.muxProtocol.ifBlank { "h2mux" }) }
    var muxMaxConnections by remember { mutableStateOf(if (initialConfig.muxMaxConnections > 0) initialConfig.muxMaxConnections.toString() else "") }
    var muxMinStreams by remember { mutableStateOf(if (initialConfig.muxMinStreams > 0) initialConfig.muxMinStreams.toString() else "") }
    var muxPadding by remember { mutableStateOf(initialConfig.muxPadding) }
    var naiveQuic by remember { mutableStateOf(initialConfig.naiveQuic) }
    var naiveUot by remember { mutableStateOf(initialConfig.naiveUot) }
    var socksVersion by remember { mutableStateOf(initialConfig.socksVersion.ifBlank { "5" }) }
    var obfsType by remember { mutableStateOf(initialConfig.obfsType) }
    var obfsPassword by remember { mutableStateOf(initialConfig.obfsPassword) }
    var upMbps by remember { mutableStateOf(if (initialConfig.upMbps > 0) initialConfig.upMbps.toString() else "") }
    var downMbps by remember { mutableStateOf(if (initialConfig.downMbps > 0) initialConfig.downMbps.toString() else "") }
    var serverPorts by remember { mutableStateOf(initialConfig.serverPorts.joinToString(", ")) }
    var hopInterval by remember { mutableStateOf(initialConfig.hopInterval) }
    var protocolVersion by remember {
        mutableStateOf(
            when (initialConfig.protocol) {
                ProxyProtocol.SHADOWTLS -> initialConfig.protocolVersion.takeIf { it in 1..3 } ?: 3
                ProxyProtocol.SNELL -> if (initialConfig.protocolVersion == 6) 6 else 4
                else -> initialConfig.protocolVersion
            },
        )
    }
    var idleCheckInterval by remember { mutableStateOf(initialConfig.idleSessionCheckInterval) }
    var idleTimeout by remember { mutableStateOf(initialConfig.idleSessionTimeout) }
    var minIdleSession by remember { mutableStateOf(if (initialConfig.minIdleSession > 0) initialConfig.minIdleSession.toString() else "") }
    var sshPrivateKey by remember { mutableStateOf(initialConfig.sshPrivateKey) }
    var sshPassphrase by remember { mutableStateOf(initialConfig.sshPrivateKeyPassphrase) }
    var snellUserKey by remember { mutableStateOf(initialConfig.snellUserKey) }
    var snellReuse by remember { mutableStateOf(initialConfig.snellReuse) }
    var snellMode by remember { mutableStateOf(initialConfig.snellMode.ifBlank { "default" }) }
    var wgPrivateKey by remember { mutableStateOf(initialConfig.wgPrivateKey) }
    var wgPeerPublicKey by remember { mutableStateOf(initialConfig.wgPeerPublicKey) }
    var wgLocalAddresses by remember { mutableStateOf(initialConfig.wgLocalAddresses.joinToString(", ")) }
    var ssrProtocol by remember { mutableStateOf(initialConfig.ssrProtocol.ifBlank { "origin" }) }
    var ssrProtocolParam by remember { mutableStateOf(initialConfig.ssrProtocolParam) }
    var ssrObfs by remember { mutableStateOf(initialConfig.ssrObfs.ifBlank { "plain" }) }
    var ssrObfsParam by remember { mutableStateOf(initialConfig.ssrObfsParam) }
    var juicityPinnedCertSha256 by remember { mutableStateOf(initialConfig.juicityPinnedCertSha256) }
    var congestionControl by remember { mutableStateOf(initialConfig.congestionControl.ifBlank { "bbr" }) }
    var mieruPortRange by remember { mutableStateOf(initialConfig.mieruPortRange) }
    var mieruTransport by remember { mutableStateOf(initialConfig.mieruTransport.ifBlank { "TCP" }) }
    var mieruMultiplexing by remember { mutableStateOf(initialConfig.mieruMultiplexing) }
    var mieruHandshakeMode by remember { mutableStateOf(initialConfig.mieruHandshakeMode) }
    var mieruMtu by remember { mutableStateOf(if (initialConfig.mieruMtu > 0) initialConfig.mieruMtu.toString() else "") }
    var trustTunnelQuic by remember { mutableStateOf(initialConfig.trustTunnelQuic) }
    var trustTunnelHealthCheck by remember { mutableStateOf(initialConfig.trustTunnelHealthCheck) }
    var masquePrivateKey by remember { mutableStateOf(initialConfig.masquePrivateKey) }
    var masquePublicKey by remember { mutableStateOf(initialConfig.masquePublicKey) }
    var masqueLocalAddresses by remember { mutableStateOf(initialConfig.masqueLocalAddresses.ifEmpty { listOf("172.16.0.2/32") }.joinToString(", ")) }
    var masqueUri by remember { mutableStateOf(initialConfig.masqueUri.ifBlank { "https://cloudflareaccess.com" }) }
    var masqueMtu by remember { mutableStateOf(if (initialConfig.masqueMtu > 0) initialConfig.masqueMtu.toString() else "1280") }
    var ovpnMode by remember { mutableStateOf(initialConfig.ovpnMode.ifBlank { "tls" }) }
    var ovpnNetwork by remember { mutableStateOf(initialConfig.ovpnNetwork.ifBlank { "udp" }) }
    var ovpnCaCert by remember { mutableStateOf(initialConfig.ovpnCaCert) }
    var ovpnClientCert by remember { mutableStateOf(initialConfig.ovpnClientCert) }
    var ovpnClientKey by remember { mutableStateOf(initialConfig.ovpnClientKey) }
    var ovpnStaticKey by remember { mutableStateOf(initialConfig.ovpnStaticKey) }
    var ovpnTlsCryptType by remember { mutableStateOf(initialConfig.ovpnTlsCryptType) }
    var ovpnTlsCryptKey by remember { mutableStateOf(initialConfig.ovpnTlsCryptKey) }
    var ovpnCipher by remember { mutableStateOf(initialConfig.ovpnCipher) }
    var ovpnAuth by remember { mutableStateOf(initialConfig.ovpnAuth) }
    var rawJson by remember { mutableStateOf(initialConfig.rawSingBoxJson) }
    var detourRef by remember { mutableStateOf(initialConfig.detourRef) }

    var protocolMenuOpen by remember { mutableStateOf(false) }
    var versionMenuOpen by remember { mutableStateOf(false) }
    var snellObfsMenuOpen by remember { mutableStateOf(false) }
    var snellModeMenuOpen by remember { mutableStateOf(false) }
    var transportMenuOpen by remember { mutableStateOf(false) }
    var xhttpModeMenuOpen by remember { mutableStateOf(false) }
    var muxProtocolMenuOpen by remember { mutableStateOf(false) }
    var socksVersionMenuOpen by remember { mutableStateOf(false) }
    var detourPickerOpen by remember { mutableStateOf(false) }
    var pickerSearch by remember { mutableStateOf("") }
    var previewJson by remember { mutableStateOf<String?>(null) }
    var validationResult by remember { mutableStateOf<String?>(null) }

    val profileById = remember(allProfiles) { allProfiles.associateBy { it.id } }
    val selectableNodes = remember(allProfiles, initialId) {
        allProfiles.filter { it.id != initialId && it.protocolEnum != ProxyProtocol.CUSTOM }
    }
    fun resolveRefLabel(ref: String): String {
        val r = ref.trim()
        if (r.isEmpty()) return if (isEnglish) "Direct" else "直连"
        if (r.startsWith("node:")) {
            val pid = r.removePrefix("node:").toLongOrNull()
            val p = pid?.let { profileById[it] }
            if (p != null) {
                return com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(p.name, settings.stripGroupEmojis)
            }
        }
        if (r.startsWith("pg:")) {
            val tag = r.removePrefix("pg:")
            return (if (isEnglish) "[Group] " else "[策略组] ") +
                com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(tag, settings.stripGroupEmojis)
        }
        return com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(r, settings.stripGroupEmojis)
    }

    val supportedAwgKeys = remember {
        setOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5")
    }

    fun parseAmneziaConf(raw: String): Map<String, String> = buildMap {
        raw.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";") || trimmed.startsWith("[")) {
                return@forEach
            }
            val eq = trimmed.indexOf('=')
            if (eq <= 0) return@forEach
            val key = trimmed.substring(0, eq).trim().lowercase()
            val value = trimmed.substring(eq + 1).trim()
            if (key in supportedAwgKeys && value.isNotEmpty()) {
                put(key, value)
            }
        }
    }

    fun assembleConfig(): ProxyConfig {
        val supportsWs = protocol in listOf(ProxyProtocol.VLESS, ProxyProtocol.VMESS, ProxyProtocol.TROJAN) &&
            transport.equals("ws", ignoreCase = true)
        return initialConfig.copy(
            protocol = protocol,
            server = server.trim(),
            serverPort = serverPort.toIntOrNull() ?: 443,
            uuid = uuid.trim(),
            password = password,
            username = username.trim(),
            method = method.trim(),
            plugin = if (protocol == ProxyProtocol.SHADOWSOCKS) ssPlugin.trim() else "",
            pluginOpts = if (protocol == ProxyProtocol.SHADOWSOCKS && ssPlugin.isNotBlank()) ssPluginOpts.trim() else "",
            flow = flow.trim(),
            vlessEncryption = if (protocol == ProxyProtocol.VLESS) vlessEncryption.trim() else "",
            wsEarlyData = if (supportsWs) (wsEarlyData.toIntOrNull() ?: 0).coerceAtLeast(0) else 0,
            wsEarlyDataHeader = if (supportsWs) wsEarlyDataHeader.trim() else "",
            wgAmnezia = if (protocol == ProxyProtocol.WIREGUARD) parseAmneziaConf(wgAmnezia) else emptyMap(),
            realmUrl = if (protocol == ProxyProtocol.HYSTERIA2) realmUrl.trim() else "",
            realmId = if (protocol == ProxyProtocol.HYSTERIA2) realmId.trim() else "",
            realmToken = if (protocol == ProxyProtocol.HYSTERIA2) realmToken.trim() else "",
            realmStun = if (protocol == ProxyProtocol.HYSTERIA2) realmStun.split(",").map { it.trim() }.filter { it.isNotEmpty() } else emptyList(),
            realmIpVersion = if (protocol == ProxyProtocol.HYSTERIA2) (realmIpVersion.toIntOrNull() ?: 0).coerceAtLeast(0) else 0,
            ocFlavor = if (protocol == ProxyProtocol.OPENCONNECT) ocFlavor.trim() else "",
            ocPath = if (protocol == ProxyProtocol.OPENCONNECT) ocPath.trim() else "",
            ocAuthGroup = if (protocol == ProxyProtocol.OPENCONNECT) ocAuthGroup.trim() else "",
            ocCookie = if (protocol == ProxyProtocol.OPENCONNECT) ocCookie.trim() else "",
            ocNoUdp = if (protocol == ProxyProtocol.OPENCONNECT) ocNoUdp else false,
            ocFingerprint = if (protocol == ProxyProtocol.OPENCONNECT) ocFingerprint.trim() else "",
            ocCa = if (protocol == ProxyProtocol.OPENCONNECT) ocCa.trim() else "",
            ocCertificate = if (protocol == ProxyProtocol.OPENCONNECT) ocCertificate.trim() else "",
            ocKey = if (protocol == ProxyProtocol.OPENCONNECT) ocKey.trim() else "",
            wgPreSharedKey = if (protocol == ProxyProtocol.WIREGUARD) wgPreSharedKey.trim() else "",
        transport = transport,
        transportPath = transportPath.trim(),
        transportHost = transportHost.trim(),
        grpcServiceName = grpcServiceName.trim(),
        xhttpMode = if (transport.equals("xhttp", true) || transport.equals("splithttp", true)) xhttpMode.trim() else "",
        xhttpExtra = if (transport.equals("xhttp", true) || transport.equals("splithttp", true)) xhttpExtra.trim() else "",
        tlsEnabled = tlsEnabled || realityEnabled || protocol in listOf(
            ProxyProtocol.NAIVE,
            ProxyProtocol.JUICITY,
            ProxyProtocol.TRUSTTUNNEL,
            ProxyProtocol.MASQUE,
        ),
        sni = sni.trim(),
        alpn = alpnText.split(",").map { it.trim() }.filter { it.isNotEmpty() },
        allowInsecure = allowInsecure,
        utlsFingerprint = utlsFingerprint.trim(),
        realityEnabled = realityEnabled,
        realityPublicKey = realityPublicKey.trim(),
        realityShortId = realityShortId.trim(),
        echEnabled = echEnabled,
        echConfig = echConfig.trim(),
        echQueryServerName = echQueryServerName.trim(),
        muxEnabled = muxEnabled,
        muxProtocol = muxProtocol.trim().ifBlank { "h2mux" },
        muxMaxConnections = muxMaxConnections.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        muxMinStreams = muxMinStreams.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        muxPadding = muxPadding,
        naiveQuic = naiveQuic,
        naiveUot = naiveUot,
        socksVersion = if (protocol == ProxyProtocol.SOCKS5) socksVersion else "",
        obfsType = obfsType.trim(),
        obfsPassword = obfsPassword,
        upMbps = upMbps.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        downMbps = downMbps.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        serverPorts = serverPorts.split(",").map { it.trim() }.filter { it.isNotEmpty() },
        hopInterval = hopInterval.trim(),
        protocolVersion = when (protocol) {
            ProxyProtocol.SHADOWTLS -> protocolVersion.takeIf { it in 1..3 } ?: 3
            ProxyProtocol.SNELL -> if (protocolVersion == 6) 6 else 4
            else -> 0
        },
        idleSessionCheckInterval = idleCheckInterval.trim(),
        idleSessionTimeout = idleTimeout.trim(),
        minIdleSession = minIdleSession.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        sshPrivateKey = sshPrivateKey.trim(),
        sshPrivateKeyPassphrase = sshPassphrase,
        snellUserKey = snellUserKey.trim(),
        snellReuse = snellReuse,
        snellMode = snellMode.trim(),
        wgPrivateKey = wgPrivateKey.trim(),
        wgPeerPublicKey = wgPeerPublicKey.trim(),
        wgLocalAddresses = wgLocalAddresses.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { listOf("10.0.0.2/32") },
        congestionControl = congestionControl.trim().ifBlank { "bbr" },
        ssrProtocol = ssrProtocol.trim(),
        ssrProtocolParam = ssrProtocolParam.trim(),
        ssrObfs = ssrObfs.trim(),
        ssrObfsParam = ssrObfsParam.trim(),
        juicityPinnedCertSha256 = juicityPinnedCertSha256.trim(),
        mieruPortRange = mieruPortRange.trim(),
        mieruTransport = mieruTransport.trim().uppercase().ifBlank { "TCP" },
        mieruMultiplexing = mieruMultiplexing.trim(),
        mieruHandshakeMode = mieruHandshakeMode.trim(),
        mieruMtu = mieruMtu.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        trustTunnelQuic = trustTunnelQuic,
        trustTunnelHealthCheck = trustTunnelHealthCheck,
        masquePrivateKey = masquePrivateKey.trim(),
        masquePublicKey = masquePublicKey.trim(),
        masqueLocalAddresses = masqueLocalAddresses.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { listOf("172.16.0.2/32") },
        masqueUri = masqueUri.trim(),
        masqueMtu = masqueMtu.toIntOrNull()?.coerceAtLeast(0) ?: 1280,
        ovpnMode = ovpnMode.trim().ifBlank { "tls" },
        ovpnNetwork = ovpnNetwork.trim().ifBlank { "udp" },
        ovpnCaCert = ovpnCaCert.trim(),
        ovpnPeerFingerprints = initialConfig.ovpnPeerFingerprints,
        ovpnClientCert = ovpnClientCert.trim(),
        ovpnClientKey = ovpnClientKey.trim(),
        ovpnStaticKey = ovpnStaticKey.trim(),
        ovpnTlsCryptType = ovpnTlsCryptType.trim(),
        ovpnTlsCryptKey = ovpnTlsCryptKey.trim(),
        ovpnKeyDirection = initialConfig.ovpnKeyDirection,
        ovpnCipher = ovpnCipher.trim(),
        ovpnDataCiphers = initialConfig.ovpnDataCiphers,
        ovpnAuth = ovpnAuth.trim(),
        ovpnLocalAddresses = initialConfig.ovpnLocalAddresses,
        ovpnMtu = initialConfig.ovpnMtu,
        rawSingBoxJson = rawJson,
        detourRef = if (protocol == ProxyProtocol.CUSTOM) "" else detourRef.trim(),
        chainHops = emptyList(),
    )
    }

    val headerHazeState = remember { HazeState() }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    val listState = rememberLazyListState()
    val headerNeedsBlur by remember(listState) { derivedStateOf { listState.canScrollBackward } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(surfaces.page),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(surfaces.page)
                .hazeSource(state = headerHazeState),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding()
                    .prismVerticalOverscroll(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = statusBarTop + PrismHeaderDefaults.ContentHeight + 10.dp,
                    bottom = navBarBottom + 36.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
            item(key = "protocol") {
                PrismGroupedCard {
                    PrismDropdownRow(
                        title = strings.protocolLabel,
                        valueText = protocol.displayName,
                        expanded = protocolMenuOpen,
                        onExpandedChange = { protocolMenuOpen = it },
                        actions = {
                            ProxyProtocol.entries.filter { it != ProxyProtocol.CHAIN }.map { p ->
                                PrismMenuAction(
                                    title = p.displayName,
                                    selected = protocol == p,
                                    onClick = {
                                        protocol = p
                                        when (p) {
                                            ProxyProtocol.SHADOWTLS -> {
                                                if (protocolVersion !in 1..3) protocolVersion = 3
                                                tlsEnabled = true
                                            }
                                            ProxyProtocol.SNELL -> {
                                                if (protocolVersion != 4 && protocolVersion != 6) protocolVersion = 4
                                            }
                                            ProxyProtocol.SSH -> {
                                                if (serverPort == "443" || serverPort.isBlank()) serverPort = "22"
                                                if (username.isBlank()) username = "root"
                                            }
                                            ProxyProtocol.ANYTLS, ProxyProtocol.HYSTERIA, ProxyProtocol.HYSTERIA2, ProxyProtocol.TUIC, ProxyProtocol.TROJAN, ProxyProtocol.NAIVE, ProxyProtocol.JUICITY, ProxyProtocol.TRUSTTUNNEL, ProxyProtocol.MASQUE -> {
                                                tlsEnabled = true
                                                if (p == ProxyProtocol.MASQUE && (serverPort == "443" || serverPort.isBlank())) {
                                                    serverPort = "2408"
                                                }
                                            }
                                            ProxyProtocol.OPENVPN -> {
                                                if (serverPort == "443" || serverPort.isBlank()) serverPort = "1194"
                                            }
                                            ProxyProtocol.SHADOWSOCKSR -> {
                                                if (method.isBlank() || method == "aes-256-gcm") method = "aes-256-cfb"
                                            }
                                            else -> Unit
                                        }
                                    },
                                )
                            }
                        },
                    )
                }
            }

            item(key = "basic") {
                FlCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
                    PrismTextField(name, { name = it }, strings.remarkLabel, label = strings.remarkLabel)
                    if (protocol == ProxyProtocol.CUSTOM) {
                        Spacer(Modifier.height(12.dp))
                        PrismTextField(
                            value = rawJson,
                            onValueChange = { rawJson = it },
                            placeholder = "{ ... }",
                            label = strings.fullSingBoxJsonLabel,
                            singleLine = false,
                            minLines = 10,
                            maxLines = 20,
                        )
                    } else {
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            PrismTextField(
                                value = server,
                                onValueChange = { server = it },
                                placeholder = "example.com",
                                label = strings.serverAddressLabel,
                                modifier = Modifier.weight(2f),
                            )
                            PrismTextField(
                                value = serverPort,
                                onValueChange = { serverPort = it },
                                placeholder = "443",
                                label = strings.portLabel,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            if (protocol != ProxyProtocol.CUSTOM && protocol != ProxyProtocol.CHAIN) {
                item(key = "credentials") {
                    Column {
                        PrismGroupLabel(strings.protocolCredentialsTitle)
                        FlCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
                            when (protocol) {
                                ProxyProtocol.VLESS -> {
                                    PrismTextField(uuid, { uuid = it }, "UUID", label = "UUID")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(flow, { flow = it }, "xtls-rprx-vision", label = "Flow")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(
                                        vlessEncryption,
                                        { vlessEncryption = it },
                                        "mlkem768x25519plus.native.1rtt.…",
                                        label = if (isEnglish) "VLESS Encryption" else "VLESS 加密",
                                    )
                                    val hasEnc = vlessEncryption.trim().let { it.isNotEmpty() && !it.equals("none", true) }
                                    val isXhttp = transport.equals("xhttp", true) || transport.equals("splithttp", true)
                                    if (hasEnc && flow.isNotBlank() && !isXhttp) {
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            text = if (isEnglish) {
                                                "VLESS Encryption + XTLS Vision is unsupported; Flow will be ignored (servers requiring Vision will reject the connection)."
                                            } else {
                                                "暂不支持 VLESS 加密与 XTLS Vision 同时启用；运行时将忽略 Flow（强制 Vision 的服务端将拒绝连接）。"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                                ProxyProtocol.VMESS -> {
                                    PrismTextField(uuid, { uuid = it }, "UUID", label = "UUID")
                                }
                                ProxyProtocol.SHADOWSOCKS -> {
                                    PrismTextField(method, { method = it }, "", label = "Method")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(password, { password = it }, "", label = "Password")
                                }
                                ProxyProtocol.TROJAN -> {
                                    PrismTextField(password, { password = it }, "Password", label = "Password")
                                }
                                ProxyProtocol.HYSTERIA2 -> {
                                    PrismTextField(password, { password = it }, "Password", label = "Password")
                                    Spacer(Modifier.height(10.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        PrismTextField(serverPorts, { serverPorts = it }, "20000:50000", label = if (isEnglish) "Port Hopping" else "端口跳跃", modifier = Modifier.weight(2f))
                                        PrismTextField(hopInterval, { hopInterval = it }, "30s", label = if (isEnglish) "Interval" else "间隔", modifier = Modifier.weight(1f))
                                    }
                                    Spacer(Modifier.height(10.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        PrismTextField(upMbps, { upMbps = it }, "0", label = "Up Mbps", modifier = Modifier.weight(1f))
                                        PrismTextField(downMbps, { downMbps = it }, "0", label = "Down Mbps", modifier = Modifier.weight(1f))
                                    }
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(obfsType, { obfsType = it }, "salamander / gecko", label = "Obfs")
                                    if (obfsType.isNotBlank()) {
                                        Spacer(Modifier.height(10.dp))
                                        PrismTextField(obfsPassword, { obfsPassword = it }, "Obfs Password", label = "Obfs Password")
                                    }
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(realmUrl, { realmUrl = it }, "https://realm.example.com", label = if (isEnglish) "Realm URL" else "Realm 地址")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(realmId, { realmId = it }, "", label = "Realm ID")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(realmToken, { realmToken = it }, "", label = "Realm Token")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(realmStun, { realmStun = it }, "stun.example.com:3478", label = if (isEnglish) "STUN Servers" else "STUN 服务器")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(realmIpVersion, { realmIpVersion = it }, "0 / 4 / 6", label = if (isEnglish) "Realm IP Version" else "Realm IP 版本")
                                }
                                ProxyProtocol.HYSTERIA -> {
                                    PrismTextField(password, { password = it }, "Auth String", label = "Auth")
                                    Spacer(Modifier.height(10.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        PrismTextField(upMbps, { upMbps = it }, "50", label = "Up Mbps", modifier = Modifier.weight(1f))
                                        PrismTextField(downMbps, { downMbps = it }, "100", label = "Down Mbps", modifier = Modifier.weight(1f))
                                    }
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(obfsPassword, { obfsPassword = it }, "XPlus Obfs", label = "Obfs")
                                    Spacer(Modifier.height(10.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        PrismTextField(serverPorts, { serverPorts = it }, "20000:50000", label = if (isEnglish) "Port Hopping" else "端口跳跃", modifier = Modifier.weight(2f))
                                        PrismTextField(hopInterval, { hopInterval = it }, "30s", label = if (isEnglish) "Interval" else "间隔", modifier = Modifier.weight(1f))
                                    }
                                }
                                ProxyProtocol.ANYTLS -> {
                                    PrismTextField(password, { password = it }, "Password", label = "Password")
                                    Spacer(Modifier.height(10.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        PrismTextField(idleCheckInterval, { idleCheckInterval = it }, "30s", label = if (isEnglish) "Idle Check" else "空闲检测", modifier = Modifier.weight(1f))
                                        PrismTextField(idleTimeout, { idleTimeout = it }, "30s", label = if (isEnglish) "Idle Timeout" else "空闲超时", modifier = Modifier.weight(1f))
                                    }
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(minIdleSession, { minIdleSession = it }, "0", label = if (isEnglish) "Min Idle Sessions" else "最小空闲会话")
                                }
                                ProxyProtocol.SHADOWTLS -> {
                                    val activeVer = protocolVersion.takeIf { it in 1..3 } ?: 3
                                    PrismDropdownRow(
                                        title = if (isEnglish) "Version" else "协议版本",
                                        valueText = "v$activeVer",
                                        expanded = versionMenuOpen,
                                        onExpandedChange = { versionMenuOpen = it },
                                        actions = {
                                            listOf(3, 2, 1).map { v ->
                                                PrismMenuAction(
                                                    title = "v$v",
                                                    selected = activeVer == v,
                                                    onClick = { protocolVersion = v },
                                                )
                                            }
                                        },
                                    )
                                    if (activeVer >= 2) {
                                        Spacer(Modifier.height(10.dp))
                                        PrismTextField(password, { password = it }, "Password", label = "Password")
                                    }
                                }
                                ProxyProtocol.SSH -> {
                                    PrismTextField(username, { username = it }, "root", label = "User")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(password, { password = it }, "Password", label = "Password")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(
                                        value = sshPrivateKey,
                                        onValueChange = { sshPrivateKey = it },
                                        placeholder = "-----BEGIN OPENSSH PRIVATE KEY-----",
                                        label = if (isEnglish) "Private Key (optional)" else "私钥 PEM（可选）",
                                        singleLine = false,
                                        minLines = 3,
                                        maxLines = 8,
                                    )
                                    if (sshPrivateKey.isNotBlank()) {
                                        Spacer(Modifier.height(10.dp))
                                        PrismTextField(sshPassphrase, { sshPassphrase = it }, "Passphrase", label = if (isEnglish) "Key Passphrase" else "私钥口令")
                                    }
                                }
                                ProxyProtocol.SNELL -> {
                                    val activeVer = if (protocolVersion == 6) 6 else 4
                                    PrismDropdownRow(
                                        title = if (isEnglish) "Version" else "协议版本",
                                        valueText = "v$activeVer",
                                        expanded = versionMenuOpen,
                                        onExpandedChange = { versionMenuOpen = it },
                                        actions = {
                                            listOf(4, 6).map { v ->
                                                PrismMenuAction(
                                                    title = "v$v",
                                                    selected = activeVer == v,
                                                    onClick = { protocolVersion = v },
                                                )
                                            }
                                        },
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(password, { password = it }, "PSK", label = "PSK")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(snellUserKey, { snellUserKey = it }, "User Key", label = if (isEnglish) "User Key (optional)" else "UserKey（可选）")
                                    if (activeVer == 4) {
                                        Spacer(Modifier.height(10.dp))
                                        val obfsCur = obfsType.lowercase().takeIf { it in listOf("none", "http", "tls") } ?: "none"
                                        PrismDropdownRow(
                                            title = "Obfs",
                                            valueText = obfsCur,
                                            expanded = snellObfsMenuOpen,
                                            onExpandedChange = { snellObfsMenuOpen = it },
                                            actions = {
                                                listOf("none", "http", "tls").map { mode ->
                                                    PrismMenuAction(
                                                        title = mode,
                                                        selected = obfsCur == mode,
                                                        onClick = { obfsType = if (mode == "none") "" else mode },
                                                    )
                                                }
                                            },
                                        )
                                        if (obfsCur != "none") {
                                            Spacer(Modifier.height(10.dp))
                                            PrismTextField(transportHost, { transportHost = it }, "bing.com", label = "Obfs Host")
                                        }
                                    } else {
                                        Spacer(Modifier.height(10.dp))
                                        val modeCur = snellMode.lowercase().takeIf { it in listOf("default", "unshaped", "unsafe-raw") } ?: "default"
                                        PrismDropdownRow(
                                            title = if (isEnglish) "Mode" else "模式",
                                            valueText = modeCur,
                                            expanded = snellModeMenuOpen,
                                            onExpandedChange = { snellModeMenuOpen = it },
                                            actions = {
                                                listOf("default", "unshaped", "unsafe-raw").map { mode ->
                                                    PrismMenuAction(
                                                        title = mode,
                                                        selected = modeCur == mode,
                                                        onClick = { snellMode = mode },
                                                    )
                                                }
                                            },
                                        )
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    PrismSwitchRow(if (isEnglish) "Reuse Connections" else "连接复用", snellReuse, { snellReuse = it })
                                }
                                ProxyProtocol.TUIC -> {
                                    PrismTextField(uuid, { uuid = it }, "UUID", label = "UUID")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(password, { password = it }, "Password", label = "Password")
                                }
                                ProxyProtocol.WIREGUARD -> {
                                    PrismTextField(wgLocalAddresses, { wgLocalAddresses = it }, "10.0.0.2/32", label = "Local Address")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(wgPrivateKey, { wgPrivateKey = it }, "Private Key", label = "Private Key")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(wgPeerPublicKey, { wgPeerPublicKey = it }, "Peer Public Key", label = "Peer Public Key")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(wgPreSharedKey, { wgPreSharedKey = it }, "", label = "Pre-Shared Key")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(
                                        value = wgAmnezia,
                                        onValueChange = { wgAmnezia = it },
                                        placeholder = "Jc = 5\nJmin = 40\nJmax = 80",
                                        label = if (isEnglish) "AmneziaWG (.conf)" else "AmneziaWG 参数 (.conf)",
                                        singleLine = false,
                                        minLines = 2,
                                        maxLines = 5,
                                    )
                                }
                                ProxyProtocol.NAIVE -> {
                                    PrismTextField(username, { username = it }, "Username", label = "Username")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(password, { password = it }, "Password", label = "Password")
                                    Spacer(Modifier.height(6.dp))
                                    PrismSwitchRow(if (isEnglish) "QUIC (HTTP/3)" else "QUIC (HTTP/3)", naiveQuic, { naiveQuic = it })
                                    PrismSwitchRow(if (isEnglish) "UDP over TCP (UoT)" else "UDP over TCP (UoT)", naiveUot, { naiveUot = it })
                                }
                                ProxyProtocol.SHADOWSOCKSR -> {
                                    PrismTextField(method, { method = it }, "aes-256-cfb / chacha20-ietf / rc4-md5", label = "Method")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(password, { password = it }, "Password", label = "Password")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ssrProtocol, { ssrProtocol = it }, "origin / auth_aes128_md5 / auth_chain_a", label = "Protocol")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ssrProtocolParam, { ssrProtocolParam = it }, "Protocol Param (optional)", label = "Protocol Param")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ssrObfs, { ssrObfs = it }, "plain / http_simple / tls1.2_ticket_auth", label = "Obfs")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ssrObfsParam, { ssrObfsParam = it }, "Obfs Param (optional)", label = "Obfs Param")
                                }
                                ProxyProtocol.JUICITY -> {
                                    PrismTextField(uuid, { uuid = it }, "UUID", label = "UUID")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(password, { password = it }, "Password", label = "Password")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(congestionControl, { congestionControl = it }, "bbr / cubic / new_reno", label = "Congestion Control")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(juicityPinnedCertSha256, { juicityPinnedCertSha256 = it }, "Pinned Cert Chain SHA256 (optional)", label = "Pinned Cert SHA256")
                                }
                                ProxyProtocol.MIERU -> {
                                    PrismTextField(username, { username = it }, "Username", label = "Username")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(password, { password = it }, "Password", label = "Password")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(mieruTransport, { mieruTransport = it }, "TCP / UDP", label = "Transport")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(mieruPortRange, { mieruPortRange = it }, "e.g. 2012-2022 (optional)", label = "Port Range")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(mieruMultiplexing, { mieruMultiplexing = it }, "MULTIPLEXING_LOW / MIDDLE / HIGH", label = "Multiplexing")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(mieruHandshakeMode, { mieruHandshakeMode = it }, "HANDSHAKE_STANDARD / NO_WAIT", label = "Handshake Mode")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(mieruMtu, { mieruMtu = it }, "1400", label = "MTU")
                                }
                                ProxyProtocol.TRUSTTUNNEL -> {
                                    PrismTextField(username, { username = it }, "Username", label = "Username")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(password, { password = it }, "Password", label = "Password")
                                    Spacer(Modifier.height(6.dp))
                                    PrismSwitchRow(if (isEnglish) "QUIC (HTTP/3)" else "QUIC (HTTP/3)", trustTunnelQuic, { trustTunnelQuic = it })
                                    PrismSwitchRow(if (isEnglish) "Health Check" else "健康检查", trustTunnelHealthCheck, { trustTunnelHealthCheck = it })
                                    if (trustTunnelQuic) {
                                        Spacer(Modifier.height(10.dp))
                                        PrismTextField(congestionControl, { congestionControl = it }, "bbr / cubic / new_reno", label = "Congestion Control")
                                    }
                                }
                                ProxyProtocol.MASQUE -> {
                                    PrismTextField(masquePrivateKey, { masquePrivateKey = it }, "ECDSA Private Key (Base64/PEM)", label = "Private Key")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(masquePublicKey, { masquePublicKey = it }, "Peer Public Key (Base64/PEM)", label = "Public Key")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(masqueLocalAddresses, { masqueLocalAddresses = it }, "172.16.0.2/32, 2606:4700:110::2/128", label = "Local Addresses")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(masqueUri, { masqueUri = it }, "https://cloudflareaccess.com", label = "CONNECT-IP URI")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(masqueMtu, { masqueMtu = it }, "1280", label = "MTU")
                                }
                                ProxyProtocol.OPENCONNECT -> {
                                    val flavor = ocFlavor.ifBlank { "anyconnect" }
                                    PrismDropdownRow(
                                        title = "OpenConnect",
                                        valueText = OPENCONNECT_FLAVORS.firstOrNull { it.first == flavor }?.second ?: flavor,
                                        expanded = ocMenuOpen,
                                        onExpandedChange = { ocMenuOpen = it },
                                        actions = {
                                            OPENCONNECT_FLAVORS.map { (key, label) ->
                                                PrismMenuAction(
                                                    title = label,
                                                    selected = key == flavor,
                                                    onClick = { ocFlavor = key },
                                                )
                                            }
                                        },
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ocPath, { ocPath = it }, "/", label = if (isEnglish) "Gateway Path" else "网关路径")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(username, { username = it }, "", label = if (isEnglish) "Username" else "用户名")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(password, { password = it }, "", label = if (isEnglish) "Password" else "密码")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ocAuthGroup, { ocAuthGroup = it }, "", label = if (isEnglish) "Auth Group" else "认证组")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ocCookie, { ocCookie = it }, "", label = "Cookie")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(sni, { sni = it }, "", label = "SNI")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ocFingerprint, { ocFingerprint = it }, "SHA256", label = if (isEnglish) "Peer Fingerprint" else "服务器指纹")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(
                                        value = ocCa,
                                        onValueChange = { ocCa = it },
                                        placeholder = "",
                                        label = "CA (PEM)",
                                        singleLine = false,
                                        minLines = 2,
                                        maxLines = 5,
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(
                                        value = ocCertificate,
                                        onValueChange = { ocCertificate = it },
                                        placeholder = "",
                                        label = if (isEnglish) "Client Certificate (PEM)" else "客户端证书 (PEM)",
                                        singleLine = false,
                                        minLines = 2,
                                        maxLines = 5,
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(
                                        value = ocKey,
                                        onValueChange = { ocKey = it },
                                        placeholder = "",
                                        label = if (isEnglish) "Client Key (PEM)" else "客户端私钥 (PEM)",
                                        singleLine = false,
                                        minLines = 2,
                                        maxLines = 5,
                                    )
                                    PrismSwitchRow(if (isEnglish) "TCP only" else "仅使用 TCP", ocNoUdp, { ocNoUdp = it })
                                    PrismSwitchRow(strings.allowInsecureCert, allowInsecure, { allowInsecure = it })
                                }
                                ProxyProtocol.OPENVPN -> {
                                    PrismTextField(ovpnNetwork, { ovpnNetwork = it }, "udp / tcp", label = "Network (udp / tcp)")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ovpnMode, { ovpnMode = it }, "tls / static_key", label = "Mode")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(username, { username = it }, "Username (optional)", label = "Username")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(password, { password = it }, "Password (optional)", label = "Password")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ovpnCaCert, { ovpnCaCert = it }, "-----BEGIN CERTIFICATE-----", label = "CA Certificate (PEM)", singleLine = false, minLines = 3, maxLines = 6)
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ovpnClientCert, { ovpnClientCert = it }, "-----BEGIN CERTIFICATE-----", label = "Client Certificate (PEM)", singleLine = false, minLines = 3, maxLines = 6)
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ovpnClientKey, { ovpnClientKey = it }, "-----BEGIN PRIVATE KEY-----", label = "Client Key (PEM)", singleLine = false, minLines = 3, maxLines = 6)
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ovpnTlsCryptType, { ovpnTlsCryptType = it }, "tls_crypt / tls_auth / tls_crypt_v2", label = "Control Wrap Type")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ovpnTlsCryptKey, { ovpnTlsCryptKey = it }, "Static Key (optional)", label = "Control Wrap Key", singleLine = false, minLines = 2, maxLines = 5)
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ovpnCipher, { ovpnCipher = it }, "AES-256-GCM (optional)", label = "Cipher")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(ovpnAuth, { ovpnAuth = it }, "SHA256 (optional)", label = "Auth Digest")
                                }
                                ProxyProtocol.SOCKS5 -> {
                                    val activeSocksVer = socksVersion.lowercase().takeIf { it in SOCKS_VERSION_OPTIONS } ?: "5"
                                    PrismDropdownRow(
                                        title = if (isEnglish) "Version" else "协议版本",
                                        valueText = "SOCKS$activeSocksVer",
                                        expanded = socksVersionMenuOpen,
                                        onExpandedChange = { socksVersionMenuOpen = it },
                                        actions = {
                                            SOCKS_VERSION_OPTIONS.map { v ->
                                                PrismMenuAction(
                                                    title = "SOCKS$v",
                                                    selected = activeSocksVer == v,
                                                    onClick = { socksVersion = v },
                                                )
                                            }
                                        },
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(username, { username = it }, "Username", label = "Username")
                                    if (activeSocksVer == "5") {
                                        Spacer(Modifier.height(10.dp))
                                        PrismTextField(password, { password = it }, "Password", label = "Password")
                                    }
                                }
                                ProxyProtocol.HTTP -> {
                                    PrismTextField(username, { username = it }, "Username", label = "Username")
                                    Spacer(Modifier.height(10.dp))
                                    PrismTextField(password, { password = it }, "Password", label = "Password")
                                }
                                ProxyProtocol.CHAIN, ProxyProtocol.CUSTOM -> Unit
                            }
                        }
                    }
                }

                if (protocol == ProxyProtocol.SHADOWSOCKS) {
                    item(key = "ss_plugin") {
                        val normalizedPlugin = when (ssPlugin.trim().lowercase()) {
                            "obfs", "simple-obfs" -> "obfs-local"
                            "shadowtls" -> "shadow-tls"
                            else -> ssPlugin.trim().lowercase()
                        }
                        val presetPlugins = listOf(
                            "" to (if (isEnglish) "None" else "无"),
                            "obfs-local" to "obfs-local",
                            "v2ray-plugin" to "v2ray-plugin",
                            "shadow-tls" to "shadow-tls",
                            "gost-plugin" to "gost-plugin",
                            "restls" to "restls",
                        )
                        val pluginValueText = when {
                            ssCustomPluginMode -> if (isEnglish) "Custom" else "自定义"
                            normalizedPlugin.isEmpty() -> if (isEnglish) "None" else "无"
                            else -> presetPlugins.firstOrNull { it.first == normalizedPlugin }?.second ?: ssPlugin
                        }
                        Column {
                            PrismGroupLabel(if (isEnglish) "Plugin" else "插件")
                            PrismGroupedCard {
                                PrismDropdownRow(
                                    title = if (isEnglish) "Plugin" else "插件类型",
                                    valueText = pluginValueText,
                                    expanded = ssPluginMenuOpen,
                                    onExpandedChange = { ssPluginMenuOpen = it },
                                    actions = {
                                        presetPlugins.map { (key, label) ->
                                            PrismMenuAction(
                                                title = label,
                                                selected = !ssCustomPluginMode && normalizedPlugin == key,
                                                onClick = {
                                                    ssCustomPluginMode = false
                                                    ssPlugin = key
                                                    if (key.isEmpty()) ssPluginOpts = ""
                                                },
                                            )
                                        } + PrismMenuAction(
                                            title = if (isEnglish) "Custom" else "自定义",
                                            selected = ssCustomPluginMode,
                                            onClick = { ssCustomPluginMode = true },
                                        )
                                    },
                                )
                                if (ssCustomPluginMode || ssPlugin.isNotBlank()) {
                                    PrismHairlineDivider()
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        if (ssCustomPluginMode) {
                                            PrismTextField(
                                                value = ssPlugin,
                                                onValueChange = { ssPlugin = it },
                                                label = if (isEnglish) "Plugin Name" else "插件名称",
                                                mono = true,
                                            )
                                        }
                                        PrismTextField(
                                            value = ssPluginOpts,
                                            onValueChange = { ssPluginOpts = it },
                                            label = if (isEnglish) "Plugin Options" else "插件参数",
                                            mono = true,
                                            singleLine = false,
                                            minLines = 2,
                                            maxLines = 4,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (protocol in listOf(ProxyProtocol.VLESS, ProxyProtocol.VMESS, ProxyProtocol.TROJAN)) {
                    item(key = "transport") {
                        Column {
                            PrismGroupLabel(strings.transportTitle)
                            PrismGroupedCard {
                                PrismDropdownRow(
                                    title = strings.transportTypeLabel,
                                    valueText = transportDisplayLabel(transport),
                                    expanded = transportMenuOpen,
                                    onExpandedChange = { transportMenuOpen = it },
                                    actions = {
                                        TRANSPORT_OPTIONS.map { (key, label) ->
                                            PrismMenuAction(
                                                title = label,
                                                selected = transport.equals(key, ignoreCase = true),
                                                onClick = { transport = key },
                                            )
                                        }
                                    },
                                )
                                val normTransport = transport.trim().lowercase()
                                if (normTransport in listOf("ws", "http", "h2", "httpupgrade")) {
                                    PrismHairlineDivider()
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        PrismTextField(transportPath, { transportPath = it }, "/ws", label = "Path")
                                        PrismTextField(transportHost, { transportHost = it }, "Host", label = "Host")
                                        if (normTransport == "ws") {
                                            PrismTextField(
                                                value = wsEarlyData,
                                                onValueChange = { next ->
                                                    val prevEd = wsEarlyData.toIntOrNull() ?: 0
                                                    val nextEd = next.toIntOrNull() ?: 0
                                                    wsEarlyData = next
                                                    if (prevEd <= 0 && nextEd > 0 && wsEarlyDataHeader.isBlank()) {
                                                        wsEarlyDataHeader = "Sec-WebSocket-Protocol"
                                                    }
                                                },
                                                placeholder = "2048",
                                                label = if (isEnglish) "Early Data (bytes)" else "早期数据 (字节)",
                                            )
                                            PrismTextField(
                                                value = wsEarlyDataHeader,
                                                onValueChange = { wsEarlyDataHeader = it },
                                                placeholder = if (isEnglish) "Sec-WebSocket-Protocol (empty = path)" else "Sec-WebSocket-Protocol（留空为路径模式）",
                                                label = if (isEnglish) "Early Data Header" else "早期数据请求头",
                                            )
                                        }
                                    }
                                } else if (normTransport == "xhttp" || normTransport == "splithttp") {
                                    PrismHairlineDivider()
                                    val activeMode = xhttpMode.lowercase().takeIf { m -> XHTTP_MODE_OPTIONS.any { it.first == m } } ?: "auto"
                                    PrismDropdownRow(
                                        title = "Mode",
                                        valueText = activeMode,
                                        expanded = xhttpModeMenuOpen,
                                        onExpandedChange = { xhttpModeMenuOpen = it },
                                        actions = {
                                            XHTTP_MODE_OPTIONS.map { (k, label) ->
                                                PrismMenuAction(
                                                    title = label,
                                                    selected = activeMode == k,
                                                    onClick = { xhttpMode = k },
                                                )
                                            }
                                        },
                                    )
                                    PrismHairlineDivider()
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        PrismTextField(transportPath, { transportPath = it }, "/xhttp", label = "Path")
                                        PrismTextField(transportHost, { transportHost = it }, "Host", label = "Host")
                                        PrismTextField(
                                            value = xhttpExtra,
                                            onValueChange = { xhttpExtra = it },
                                            placeholder = """{"xmux":{"maxConcurrency":"8-16"},"downloadSettings":{…}}""",
                                            label = if (isEnglish) "Extra JSON (optional)" else "Extra JSON（可选）",
                                            singleLine = false,
                                            minLines = 2,
                                            maxLines = 5,
                                        )
                                    }
                                } else if (normTransport == "grpc") {
                                    PrismHairlineDivider()
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        PrismTextField(grpcServiceName, { grpcServiceName = it }, "Service Name", label = "Service Name")
                                    }
                                }
                            }
                        }
                    }
                }

                if (protocol !in listOf(
                        ProxyProtocol.SHADOWSOCKS,
                        ProxyProtocol.SHADOWSOCKSR,
                        ProxyProtocol.MIERU,
                        ProxyProtocol.WIREGUARD,
                        ProxyProtocol.OPENCONNECT,
                        ProxyProtocol.OPENVPN,
                        ProxyProtocol.SOCKS5,
                        ProxyProtocol.SSH,
                        ProxyProtocol.SNELL,
                    )
                ) {
                    item(key = "tls_reality") {
                        Column {
                            PrismGroupLabel(strings.tlsRealityTitle)
                            PrismGroupedCard {
                                PrismSwitchRow(strings.enableTls, tlsEnabled, { tlsEnabled = it })
                                if (tlsEnabled || realityEnabled) {
                                    PrismHairlineDivider()
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        PrismTextField(sni, { sni = it }, "SNI", label = "SNI")
                                        val alpnHint = if (protocol == ProxyProtocol.HYSTERIA2) "h3" else "h2, http/1.1"
                                        PrismTextField(alpnText, { alpnText = it }, alpnHint, label = "ALPN")
                                        if (protocol != ProxyProtocol.HYSTERIA2) {
                                            PrismTextField(utlsFingerprint, { utlsFingerprint = it }, "chrome / firefox / safari", label = "uTLS Fingerprint")
                                        }
                                    }
                                    PrismHairlineDivider()
                                    PrismSwitchRow(strings.allowInsecureCert, allowInsecure, { allowInsecure = it })
                                    if (protocol == ProxyProtocol.VLESS || protocol == ProxyProtocol.TROJAN || protocol == ProxyProtocol.ANYTLS) {
                                        PrismHairlineDivider()
                                        PrismSwitchRow(strings.enableReality, realityEnabled, {
                                            realityEnabled = it
                                            if (it) tlsEnabled = true
                                        })
                                        if (realityEnabled) {
                                            PrismHairlineDivider()
                                            Column(
                                                modifier = Modifier.padding(16.dp),
                                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                            ) {
                                                PrismTextField(realityPublicKey, { realityPublicKey = it }, "pbk", label = "REALITY Public Key")
                                                PrismTextField(realityShortId, { realityShortId = it }, "sid", label = "REALITY Short ID")
                                            }
                                        }
                                    }
                                    PrismHairlineDivider()
                                    PrismSwitchRow(if (isEnglish) "Enable ECH" else "启用 ECH", echEnabled, { echEnabled = it })
                                    if (echEnabled) {
                                        PrismHairlineDivider()
                                        Column(
                                            modifier = Modifier.padding(16.dp),
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            PrismTextField(
                                                value = echQueryServerName,
                                                onValueChange = { echQueryServerName = it },
                                                placeholder = "cloudflare-ech.com",
                                                label = if (isEnglish) "ECH Query Server Name (optional)" else "ECH 查询域名（可选）",
                                            )
                                            PrismTextField(
                                                value = echConfig,
                                                onValueChange = { echConfig = it },
                                                placeholder = "-----BEGIN ECH CONFIGS-----",
                                                label = if (isEnglish) "ECH Config PEM (optional)" else "ECH 配置（可选）",
                                                singleLine = false,
                                                minLines = 2,
                                                maxLines = 5,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (protocol in listOf(ProxyProtocol.VLESS, ProxyProtocol.VMESS, ProxyProtocol.SHADOWSOCKS, ProxyProtocol.TROJAN)) {
                    item(key = "multiplex") {
                        Column {
                            PrismGroupLabel(if (isEnglish) "Multiplex" else "多路复用 (Multiplex)")
                            PrismGroupedCard {
                                PrismSwitchRow(if (isEnglish) "Enable Multiplex" else "启用多路复用", muxEnabled, { muxEnabled = it })
                                if (muxEnabled) {
                                    PrismHairlineDivider()
                                    val activeMux = muxProtocol.lowercase().takeIf { it in MUX_PROTOCOL_OPTIONS } ?: "h2mux"
                                    PrismDropdownRow(
                                        title = if (isEnglish) "Protocol" else "复用协议",
                                        valueText = activeMux,
                                        expanded = muxProtocolMenuOpen,
                                        onExpandedChange = { muxProtocolMenuOpen = it },
                                        actions = {
                                            MUX_PROTOCOL_OPTIONS.map { proto ->
                                                PrismMenuAction(
                                                    title = proto,
                                                    selected = activeMux == proto,
                                                    onClick = { muxProtocol = proto },
                                                )
                                            }
                                        },
                                    )
                                    PrismHairlineDivider()
                                    Row(
                                        modifier = Modifier.padding(16.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        PrismTextField(muxMaxConnections, { muxMaxConnections = it }, "4", label = if (isEnglish) "Max Conns" else "最大连接", modifier = Modifier.weight(1f))
                                        PrismTextField(muxMinStreams, { muxMinStreams = it }, "4", label = if (isEnglish) "Min Streams" else "最小流数", modifier = Modifier.weight(1f))
                                    }
                                    PrismHairlineDivider()
                                    PrismSwitchRow(if (isEnglish) "Padding" else "启用 Padding", muxPadding, { muxPadding = it })
                                }
                            }
                        }
                    }
                }

                item(key = "detour_proxy") {
                    Column {
                        PrismGroupLabel(if (isEnglish) "Dialer Proxy" else "前置代理")
                        PrismGroupedCard {
                            com.hacrubin.hacbox.ui.components.PrismSettingRow(
                                title = if (isEnglish) "Upstream" else "前置出站",
                                valueText = resolveRefLabel(detourRef),
                                onClick = {
                                    pickerSearch = ""
                                    detourPickerOpen = true
                                },
                            )
                        }
                    }
                }
            }
        }
        }

        PrismSecondaryHeader(
            title = if (initialId == 0L) strings.newNodeTitle else strings.editNodeTitle,
            hazeState = headerHazeState,
            blurAllowed = headerNeedsBlur,
            onBack = onBack,
            modifier = Modifier.align(Alignment.TopCenter),
            actions = {
                PrismTopIconButton(
                    glyph = HacGlyph.Code,
                    contentDescription = null,
                    onClick = {
                        val cfg = assembleConfig()
                        val (generated, res) = if (onValidateConfig != null && (cfg.protocol == ProxyProtocol.CHAIN || cfg.detourRef.isNotBlank())) {
                            onValidateConfig(initialId, name.trim(), cfg)
                        } else {
                            val g = SingBoxConfigBuilder.buildRuntimeConfig(cfg, settings, emptyList())
                            g to onValidateJson(g)
                        }
                        validationResult = if (res.isSuccess) {
                            strings.validSingBoxConfig
                        } else {
                            "${strings.configErrorPrefix}${res.exceptionOrNull()?.message}"
                        }
                        previewJson = generated
                    },
                )
                PrismTopIconButton(
                    glyph = HacGlyph.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    onClick = {
                        onSave(initialId, name.trim(), assembleConfig())
                    },
                )
            },
        )
    }

    if (detourPickerOpen) {
        val q = pickerSearch.trim().lowercase()
        val matchedGroups = if (settings.policyGroupsEnabled) {
            policyGroups.filter { q.isEmpty() || it.tag.lowercase().contains(q) }
        } else {
            emptyList()
        }
        val matchedNodes = selectableNodes.filter {
            q.isEmpty() || it.name.lowercase().contains(q) || it.server.lowercase().contains(q)
        }
        PrismDialog(
            title = if (isEnglish) "Upstream" else "前置出站",
            onDismiss = { detourPickerOpen = false },
            actionMode = com.hacrubin.hacbox.ui.components.PrismDialogActionMode.HEADER_CLOSE,
            scrollable = false,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PrismTextField(
                    value = pickerSearch,
                    onValueChange = { pickerSearch = it },
                    placeholder = strings.search,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (detourRef.isBlank()) {
                            MaterialTheme.colorScheme.primary.copy(alpha = if (surfaces.isDark) 0.18f else 0.11f)
                        } else {
                            surfaces.block
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .prismPressable(scaleDown = 0.98f) {
                                detourRef = ""
                                detourPickerOpen = false
                            },
                    ) {
                        Text(
                            text = if (isEnglish) "Direct" else "直连",
                            style = MaterialTheme.typography.titleSmall.copy(fontSize = 13.sp),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        )
                    }
                    matchedGroups.forEach { pg ->
                        val ref = "pg:${pg.tag}"
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (detourRef == ref) {
                                MaterialTheme.colorScheme.primary.copy(alpha = if (surfaces.isDark) 0.18f else 0.11f)
                            } else {
                                surfaces.block
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .prismPressable(scaleDown = 0.98f) {
                                    detourRef = ref
                                    detourPickerOpen = false
                                },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TinyPolicyPill(text = if (isEnglish) "GROUP" else "策略组", tone = PillTone.PRIMARY)
                                Text(
                                    text = com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(pg.tag, settings.stripGroupEmojis),
                                    style = MaterialTheme.typography.titleSmall.copy(fontSize = 13.sp),
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    matchedNodes.forEach { node ->
                        val ref = "node:${node.id}"
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (detourRef == ref) {
                                MaterialTheme.colorScheme.primary.copy(alpha = if (surfaces.isDark) 0.18f else 0.11f)
                            } else {
                                surfaces.block
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .prismPressable(scaleDown = 0.98f) {
                                    detourRef = ref
                                    detourPickerOpen = false
                                },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TinyPolicyPill(
                                    text = node.protocolEnum.shortTag,
                                    tone = if (node.protocolEnum == ProxyProtocol.CHAIN) PillTone.PRIMARY else PillTone.INSET,
                                )
                                FlagSafeText(
                                    text = com.hacrubin.hacbox.data.model.stripLeadingGroupEmoji(node.name, settings.stripGroupEmojis),
                                    style = MaterialTheme.typography.titleSmall.copy(fontSize = 13.sp),
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    previewJson?.let { jsonText ->
        PrismDialog(
            title = strings.configPreviewTitle,
            onDismiss = { previewJson = null },
            actionMode = com.hacrubin.hacbox.ui.components.PrismDialogActionMode.HEADER_CLOSE,
        ) {
            validationResult?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (it == strings.validSingBoxConfig) MaterialTheme.colorScheme.primary else Color(0xFFFF3B30),
                )
                Spacer(Modifier.height(8.dp))
            }
            Text(
                text = jsonText,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }
}
