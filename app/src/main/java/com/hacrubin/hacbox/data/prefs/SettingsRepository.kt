package com.hacrubin.hacbox.data.prefs

import android.content.Context
import com.hacrubin.hacbox.data.model.RemoteMcpSettings
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hacrubin.hacbox.data.model.AppLanguage
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CloudSyncProvider
import com.hacrubin.hacbox.data.model.DashboardStyle
import com.hacrubin.hacbox.data.model.DomainStrategyOption
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.Ipv6Mode
import com.hacrubin.hacbox.data.model.NativeApiSettings
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ProxySortMode
import com.hacrubin.hacbox.data.model.RuleSetSource
import com.hacrubin.hacbox.data.model.ServiceMode
import com.hacrubin.hacbox.data.model.TailscaleConfig
import com.hacrubin.hacbox.data.model.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Context.hacBoxDataStore: DataStore<Preferences> by preferencesDataStore(name = "hacbox_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val REMOTE_MCP = stringPreferencesKey("remote_mcp")
        val OUTBOUND_MODE = stringPreferencesKey("outbound_mode")
        val SERVICE_MODE = stringPreferencesKey("service_mode")
        val MIXED_PORT = intPreferencesKey("mixed_port")
        val CONTROLLER_ENABLED = booleanPreferencesKey("controller_enabled")
        val CONTROLLER_HOST = stringPreferencesKey("controller_host")
        val CONTROLLER_PORT = intPreferencesKey("controller_port")
        val CONTROLLER_SECRET = stringPreferencesKey("controller_secret")
        val CONTROLLER_PANEL_URL = stringPreferencesKey("controller_panel_url")
        val NATIVE_API_ENABLED = booleanPreferencesKey("native_api_enabled")
        val NATIVE_API_PORT = intPreferencesKey("native_api_port")
        val NATIVE_API_SECRET = stringPreferencesKey("native_api_secret")
        val NATIVE_API_DASHBOARD = booleanPreferencesKey("native_api_dashboard")
        val TAILSCALE_ENABLED = booleanPreferencesKey("tailscale_enabled")
        val TAILSCALE_HOSTNAME = stringPreferencesKey("tailscale_hostname")
        val TAILSCALE_CONTROL_URL = stringPreferencesKey("tailscale_control_url")
        val TAILSCALE_AUTH_KEY = stringPreferencesKey("tailscale_auth_key")
        val TAILSCALE_EPHEMERAL = booleanPreferencesKey("tailscale_ephemeral")
        val TAILSCALE_ACCEPT_ROUTES = booleanPreferencesKey("tailscale_accept_routes")
        val TAILSCALE_EXIT_NODE = stringPreferencesKey("tailscale_exit_node")
        val TAILSCALE_EXIT_ALLOW_LAN = booleanPreferencesKey("tailscale_exit_allow_lan")
        val TAILSCALE_DETOUR_MODE = stringPreferencesKey("tailscale_detour_mode")
        val APPEND_HTTP_PROXY = booleanPreferencesKey("append_http_proxy")
        val ALLOW_LAN = booleanPreferencesKey("allow_lan")
        val STRICT_ROUTE = booleanPreferencesKey("strict_route")
        val IPV6_MODE = stringPreferencesKey("ipv6_mode")
        val TUN_IPV6_ENABLED = booleanPreferencesKey("tun_ipv6_enabled")
        val TUN_MTU = intPreferencesKey("tun_mtu")
        val TUN_STACK = stringPreferencesKey("tun_stack")
        val TUN_INET4_ADDRESS = stringPreferencesKey("tun_inet4_address")
        val TUN_INET6_ADDRESS = stringPreferencesKey("tun_inet6_address")
        val ALLOW_BYPASS_VPN = booleanPreferencesKey("allow_bypass_vpn")
        val SNIFF_ENABLED = booleanPreferencesKey("sniff_enabled")
        val RESOLVE_DESTINATION = booleanPreferencesKey("resolve_destination")
        val REMOTE_DNS = stringPreferencesKey("remote_dns")
        val REMOTE_DNS_STRATEGY = stringPreferencesKey("remote_dns_strategy")
        val DIRECT_DNS = stringPreferencesKey("direct_dns")
        val DIRECT_DNS_STRATEGY = stringPreferencesKey("direct_dns_strategy")
        val LOCAL_DNS_DOMAIN_SUFFIXES = stringPreferencesKey("local_dns_domain_suffixes")
        val SERVER_DOMAIN_STRATEGY = stringPreferencesKey("server_domain_strategy")
        val ENABLE_DNS_ROUTING = booleanPreferencesKey("enable_dns_routing")
        val ENABLE_FAKE_DNS = booleanPreferencesKey("enable_fake_dns")
        val BYPASS_LAN = booleanPreferencesKey("bypass_lan")
        val BYPASS_LAN_CIDRS = stringPreferencesKey("bypass_lan_cidrs")
        val BYPASS_LAN_IN_CORE = booleanPreferencesKey("bypass_lan_in_core")
        val RULE_SET_SOURCE = stringPreferencesKey("rule_set_source")
        val PER_APP_ENABLED = booleanPreferencesKey("per_app_enabled")
        val PER_APP_BYPASS = booleanPreferencesKey("per_app_bypass")
        val PER_APP_PACKAGES = stringSetPreferencesKey("per_app_packages")
        val PER_APP_BYPASS_PACKAGES = stringSetPreferencesKey("per_app_bypass_packages")
        val PER_APP_PROXY_PACKAGES = stringSetPreferencesKey("per_app_proxy_packages")
        val PER_APP_DUAL_MIGRATED = booleanPreferencesKey("per_app_dual_migrated")
        val URL_TEST_URL = stringPreferencesKey("url_test_url")
        val URL_TEST_CONCURRENCY = intPreferencesKey("url_test_concurrency")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val PURE_BLACK_DARK = booleanPreferencesKey("pure_black_dark")
        val SEED_COLOR_INDEX = intPreferencesKey("seed_color_index")
        val DASHBOARD_STYLE = stringPreferencesKey("dashboard_style")
        val DASHBOARD_STYLE_LANDMARK_MIGRATED = booleanPreferencesKey("dashboard_style_landmark_migrated")
        val TRAFFIC_INCLUDE_PROXY = booleanPreferencesKey("traffic_include_proxy")
        val TRAFFIC_INCLUDE_DIRECT = booleanPreferencesKey("traffic_include_direct")
        val TRAFFIC_MIN_BYTES = longPreferencesKey("traffic_min_bytes")
        val LANGUAGE = stringPreferencesKey("language")
        val SELECTED_PROFILE_ID = longPreferencesKey("selected_profile_id")
        val SELECTED_GROUP_ID = longPreferencesKey("selected_group_id")
        val ACTIVE_ROUTING_PROFILE_ID = stringPreferencesKey("active_routing_profile_id")
        val LAST_PROFILE_BY_GROUP = stringSetPreferencesKey("last_profile_by_group")
        val EXPANDED_PROFILE_GROUP_IDS = stringSetPreferencesKey("expanded_profile_group_ids")
        val PROXY_GRID_COLUMNS = intPreferencesKey("proxy_grid_columns")
        val PROXY_SORT_MODE = stringPreferencesKey("proxy_sort_mode")
        val POLICY_GROUPS_ENABLED = booleanPreferencesKey("policy_groups_enabled")
        val STRIP_GROUP_EMOJIS = booleanPreferencesKey("strip_group_emojis")
        val OVERRIDE_JSON = stringPreferencesKey("override_json")
        val PROXY_FLOATING_TEST_FAB = booleanPreferencesKey("proxy_floating_test_fab")
        val DEFAULTS_INITIALIZED = booleanPreferencesKey("defaults_initialized")
        val NAV_BAR_HAPTICS_ENABLED = booleanPreferencesKey("nav_bar_haptics_enabled")
        val AUTO_CHECK_UPDATE = booleanPreferencesKey("auto_check_update")
        val DISMISSED_UPDATE_VERSION = stringPreferencesKey("dismissed_update_version")
        val SYNC_PROVIDER = stringPreferencesKey("sync_provider")
        val SYNC_FILE_NAME = stringPreferencesKey("sync_file_name")
        val SYNC_ENCRYPTION_PASSWORD = stringPreferencesKey("sync_encryption_password")
        val SYNC_LAST_AT_MS = longPreferencesKey("sync_last_at_ms")
        val SYNC_LAST_DEVICE = stringPreferencesKey("sync_last_device")
        val LAST_APPLIED_SYNC_TX_ID = stringPreferencesKey("last_applied_sync_tx_id")
        val SYNC_MODULES = stringSetPreferencesKey("sync_modules")
        val WEBDAV_URL = stringPreferencesKey("webdav_url")
        val WEBDAV_USERNAME = stringPreferencesKey("webdav_username")
        val WEBDAV_PASSWORD = stringPreferencesKey("webdav_password")
    }

    suspend fun isDefaultsInitialized(): Boolean =
        context.hacBoxDataStore.data.first()[Keys.DEFAULTS_INITIALIZED] == true

    suspend fun markDefaultsInitialized() {
        context.hacBoxDataStore.edit { prefs ->
            prefs[Keys.DEFAULTS_INITIALIZED] = true
        }
    }

    // Auto Backup must not transfer local listeners or credentials to another device.
    // DataStore allows only one active instance for a given file in this process.
    private companion object {
        val updateMutex = Mutex()
        private var localControllers: DataStore<Preferences>? = null

        @Synchronized
        fun controllerStore(context: Context): DataStore<Preferences> {
            val file = context.noBackupFilesDir.resolve("external_controller.preferences_pb")
            return localControllers ?: PreferenceDataStoreFactory.create { file }.also { localControllers = it }
        }
    }

    private val controllerStore = controllerStore(context)

    val settingsFlow: Flow<AppSettings> = combine(
        context.hacBoxDataStore.data,
        controllerStore.data,
    ) { prefs, controller ->
        AppSettings(
            remoteMcp = controller[Keys.REMOTE_MCP]?.let {
                runCatching { Json.decodeFromString<RemoteMcpSettings>(it) }.getOrNull()
            } ?: RemoteMcpSettings(),
            outboundMode = prefs[Keys.OUTBOUND_MODE]
                ?.let { runCatching { OutboundMode.valueOf(it) }.getOrNull() }
                ?: OutboundMode.RULE,
            serviceMode = prefs[Keys.SERVICE_MODE]
                ?.let { runCatching { ServiceMode.valueOf(it) }.getOrNull() }
                ?: ServiceMode.VPN,
            mixedPort = prefs[Keys.MIXED_PORT] ?: 2080,
            externalController = ExternalControllerSettings(
                enabled = controller[Keys.CONTROLLER_ENABLED] ?: false,
                host = ExternalControllerSettings.normalizeHost(controller[Keys.CONTROLLER_HOST].orEmpty())
                    ?: ExternalControllerSettings.DEFAULT_HOST,
                port = controller[Keys.CONTROLLER_PORT] ?: 9090,
                secret = controller[Keys.CONTROLLER_SECRET].orEmpty(),
                panelUrl = controller[Keys.CONTROLLER_PANEL_URL] ?: ExternalControllerSettings.DEFAULT_PANEL,
                native = NativeApiSettings(
                    enabled = controller[Keys.NATIVE_API_ENABLED] ?: false,
                    port = controller[Keys.NATIVE_API_PORT] ?: 9091,
                    secret = controller[Keys.NATIVE_API_SECRET].orEmpty(),
                    dashboard = controller[Keys.NATIVE_API_DASHBOARD] ?: true,
                ),
            ),
            tailscale = TailscaleConfig(
                enabled = prefs[Keys.TAILSCALE_ENABLED] ?: false,
                hostname = prefs[Keys.TAILSCALE_HOSTNAME].orEmpty(),
                controlUrl = prefs[Keys.TAILSCALE_CONTROL_URL].orEmpty(),
                authKey = controller[Keys.TAILSCALE_AUTH_KEY].orEmpty(),
                ephemeral = prefs[Keys.TAILSCALE_EPHEMERAL] ?: false,
                acceptRoutes = prefs[Keys.TAILSCALE_ACCEPT_ROUTES] ?: false,
                exitNode = prefs[Keys.TAILSCALE_EXIT_NODE].orEmpty(),
                exitNodeAllowLanAccess = prefs[Keys.TAILSCALE_EXIT_ALLOW_LAN] ?: false,
                detourMode = if (prefs[Keys.TAILSCALE_DETOUR_MODE].equals("PROXY", ignoreCase = true)) {
                    "PROXY"
                } else {
                    "DIRECT"
                },
            ),
            appendHttpProxy = prefs[Keys.APPEND_HTTP_PROXY] ?: false,
            allowLan = prefs[Keys.ALLOW_LAN] ?: false,
            strictRoute = prefs[Keys.STRICT_ROUTE] ?: true,
            ipv6Mode = prefs[Keys.IPV6_MODE]
                ?.let { runCatching { Ipv6Mode.valueOf(it) }.getOrNull() }
                ?: Ipv6Mode.ENABLE,
            tunIpv6Enabled = prefs[Keys.TUN_IPV6_ENABLED] ?: true,
            tunMtu = prefs[Keys.TUN_MTU] ?: 9000,
            tunStack = prefs[Keys.TUN_STACK] ?: "gvisor",
            tunInet4Address = prefs[Keys.TUN_INET4_ADDRESS]?.trim()?.takeIf { it.isNotEmpty() }
                ?: com.hacrubin.hacbox.data.model.TunNetworkUtils.DEFAULT_TUN_INET4,
            tunInet6Address = prefs[Keys.TUN_INET6_ADDRESS]?.trim()?.takeIf { it.isNotEmpty() }
                ?: com.hacrubin.hacbox.data.model.TunNetworkUtils.DEFAULT_TUN_INET6,
            allowBypassVpn = prefs[Keys.ALLOW_BYPASS_VPN] ?: false,
            sniffEnabled = prefs[Keys.SNIFF_ENABLED] ?: true,
            resolveDestination = prefs[Keys.RESOLVE_DESTINATION] ?: false,
            bypassLan = prefs[Keys.BYPASS_LAN] ?: true,
            bypassLanCidrs = prefs[Keys.BYPASS_LAN_CIDRS]
                ?: com.hacrubin.hacbox.data.model.TunNetworkUtils.DEFAULT_BYPASS_LAN_CIDRS,
            bypassLanInCore = prefs[Keys.BYPASS_LAN_IN_CORE] ?: true,
            ruleSetSource = prefs[Keys.RULE_SET_SOURCE]
                ?.let { runCatching { RuleSetSource.valueOf(it) }.getOrNull() }
                ?: RuleSetSource.JSDELIVR_FIRST,
            remoteDns = prefs[Keys.REMOTE_DNS] ?: "https://1.1.1.1/dns-query",
            remoteDnsStrategy = prefs[Keys.REMOTE_DNS_STRATEGY]
                ?.let { runCatching { DomainStrategyOption.valueOf(it) }.getOrNull() }
                ?: DomainStrategyOption.AUTO,
            directDns = prefs[Keys.DIRECT_DNS] ?: "https://223.5.5.5/dns-query",
            directDnsStrategy = prefs[Keys.DIRECT_DNS_STRATEGY]
                ?.let { runCatching { DomainStrategyOption.valueOf(it) }.getOrNull() }
                ?: DomainStrategyOption.AUTO,
            localDnsDomainSuffixes = prefs[Keys.LOCAL_DNS_DOMAIN_SUFFIXES] ?: "",
            serverDomainStrategy = prefs[Keys.SERVER_DOMAIN_STRATEGY]
                ?.let { runCatching { DomainStrategyOption.valueOf(it) }.getOrNull() }
                ?: DomainStrategyOption.AUTO,
            enableDnsRouting = prefs[Keys.ENABLE_DNS_ROUTING] ?: true,
            enableFakeDns = prefs[Keys.ENABLE_FAKE_DNS] ?: true,
            perAppEnabled = prefs[Keys.PER_APP_ENABLED] ?: false,
            perAppBypassMode = prefs[Keys.PER_APP_BYPASS] ?: true,
            perAppPackages = run {
                val bypass = prefs[Keys.PER_APP_BYPASS] ?: true
                val dualMigrated = prefs[Keys.PER_APP_DUAL_MIGRATED] == true
                if (dualMigrated) {
                    if (bypass) prefs[Keys.PER_APP_BYPASS_PACKAGES] ?: emptySet()
                    else prefs[Keys.PER_APP_PROXY_PACKAGES] ?: emptySet()
                } else {
                    prefs[Keys.PER_APP_PACKAGES] ?: emptySet()
                }
            },
            perAppBypassPackages = run {
                val bypass = prefs[Keys.PER_APP_BYPASS] ?: true
                if (prefs[Keys.PER_APP_DUAL_MIGRATED] == true) {
                    prefs[Keys.PER_APP_BYPASS_PACKAGES] ?: emptySet()
                } else if (bypass) {
                    prefs[Keys.PER_APP_PACKAGES] ?: emptySet()
                } else {
                    emptySet()
                }
            },
            perAppProxyPackages = run {
                val bypass = prefs[Keys.PER_APP_BYPASS] ?: true
                if (prefs[Keys.PER_APP_DUAL_MIGRATED] == true) {
                    prefs[Keys.PER_APP_PROXY_PACKAGES] ?: emptySet()
                } else if (!bypass) {
                    prefs[Keys.PER_APP_PACKAGES] ?: emptySet()
                } else {
                    emptySet()
                }
            },
            urlTestUrl = prefs[Keys.URL_TEST_URL] ?: "https://www.google.com/generate_204",
            urlTestConcurrency = prefs[Keys.URL_TEST_CONCURRENCY] ?: 20,
            themeMode = prefs[Keys.THEME_MODE]
                ?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() }
                ?: ThemeMode.LIGHT,
            dynamicColor = prefs[Keys.DYNAMIC_COLOR] ?: false,
            pureBlackDark = prefs[Keys.PURE_BLACK_DARK] ?: false,
            seedColorIndex = prefs[Keys.SEED_COLOR_INDEX] ?: 0,
            dashboardStyle = if (prefs[Keys.DASHBOARD_STYLE_LANDMARK_MIGRATED] != true) {
                DashboardStyle.LANDMARK
            } else {
                prefs[Keys.DASHBOARD_STYLE]
                    ?.let { runCatching { DashboardStyle.valueOf(it) }.getOrNull() }
                    ?: DashboardStyle.LANDMARK
            },
            trafficIncludeProxy = prefs[Keys.TRAFFIC_INCLUDE_PROXY] ?: true,
            trafficIncludeDirect = prefs[Keys.TRAFFIC_INCLUDE_DIRECT] ?: true,
            trafficMinBytes = (prefs[Keys.TRAFFIC_MIN_BYTES] ?: 0L).coerceAtLeast(0L),
            language = prefs[Keys.LANGUAGE]
                ?.let { runCatching { AppLanguage.valueOf(it) }.getOrNull() }
                ?: AppLanguage.SYSTEM,
            selectedProfileId = prefs[Keys.SELECTED_PROFILE_ID] ?: -1L,
            selectedGroupId = prefs[Keys.SELECTED_GROUP_ID] ?: 1L,
            activeRoutingProfileId = prefs[Keys.ACTIVE_ROUTING_PROFILE_ID]?.trim()?.ifBlank { "default" } ?: "default",
            lastProfileByGroup = (prefs[Keys.LAST_PROFILE_BY_GROUP] ?: emptySet())
                .mapNotNull { entry ->
                    val parts = entry.split(":", limit = 2)
                    val g = parts.getOrNull(0)?.toLongOrNull()
                    val p = parts.getOrNull(1)?.toLongOrNull()
                    if (g != null && p != null && g > 0L && p > 0L) g to p else null
                }
                .toMap(),
            expandedProfileGroupIds = (prefs[Keys.EXPANDED_PROFILE_GROUP_IDS] ?: emptySet())
                .mapNotNull { it.toLongOrNull() }
                .filter { it > 0L }
                .toSet(),
            proxyGridColumns = prefs[Keys.PROXY_GRID_COLUMNS] ?: 2,
            proxySortMode = prefs[Keys.PROXY_SORT_MODE]
                ?.let { runCatching { ProxySortMode.valueOf(it) }.getOrNull() }
                ?: ProxySortMode.DEFAULT,
            policyGroupsEnabled = prefs[Keys.POLICY_GROUPS_ENABLED] ?: false,
            stripGroupEmojis = prefs[Keys.STRIP_GROUP_EMOJIS] ?: true,
            overrideJson = prefs[Keys.OVERRIDE_JSON] ?: "",
            proxyFloatingTestFab = prefs[Keys.PROXY_FLOATING_TEST_FAB] ?: false,
            navBarHapticsEnabled = prefs[Keys.NAV_BAR_HAPTICS_ENABLED] ?: false,
            autoCheckUpdate = prefs[Keys.AUTO_CHECK_UPDATE] ?: true,
            dismissedUpdateVersion = prefs[Keys.DISMISSED_UPDATE_VERSION].orEmpty(),
            syncProvider = prefs[Keys.SYNC_PROVIDER]
                ?.let { runCatching { CloudSyncProvider.valueOf(it) }.getOrNull() }
                ?: CloudSyncProvider.NONE,
            syncFileName = prefs[Keys.SYNC_FILE_NAME]?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: AppSettings.DEFAULT_SYNC_FILE_NAME,
            syncEncryptionPassword = prefs[Keys.SYNC_ENCRYPTION_PASSWORD] ?: "",
            syncLastAtMs = prefs[Keys.SYNC_LAST_AT_MS] ?: 0L,
            syncLastDevice = prefs[Keys.SYNC_LAST_DEVICE] ?: "",
            lastAppliedSyncTxId = prefs[Keys.LAST_APPLIED_SYNC_TX_ID] ?: "",
            syncModules = prefs[Keys.SYNC_MODULES]
                ?.filterTo(LinkedHashSet()) { it in AppSettings.DEFAULT_SYNC_MODULES }
                ?.takeIf { it.isNotEmpty() }
                ?: AppSettings.DEFAULT_SYNC_MODULES,
            webdavUrl = prefs[Keys.WEBDAV_URL]?.trim().orEmpty(),
            webdavUsername = prefs[Keys.WEBDAV_USERNAME] ?: "",
            webdavPassword = prefs[Keys.WEBDAV_PASSWORD] ?: "",
        )
    }

    suspend fun current(): AppSettings = settingsFlow.first()

    suspend fun update(transform: (AppSettings) -> AppSettings): Unit = updateMutex.withLock {
        val previous = current()
        writeSettingsLocked(previous, transform(previous))
    }

    /**
     * P1-04: Runs a coordinated transaction while holding DataStore's `updateMutex` so no UI or
     * MCP caller can mutate active group/profile/settings between pre-commit validation and
     * final DataStore publication.
     */
    suspend fun <T> withWriteLock(
        block: suspend (liveCurrent: AppSettings, commitLocked: suspend (AppSettings) -> Unit) -> T,
    ): T = updateMutex.withLock {
        var live = current()
        block(live) { updated ->
            writeSettingsLocked(live, updated)
            live = updated
        }
    }

    private suspend fun writeSettingsLocked(previous: AppSettings, updated: AppSettings) {
        val controller = updated.externalController
        val authKeyChanged = updated.tailscale.authKey.trim() != previous.tailscale.authKey.trim()
        if (updated.remoteMcp != previous.remoteMcp || updated.remoteMcp.enabled) {
            updated.remoteMcp.validate(updated)
        }
        if (controller != previous.externalController || authKeyChanged || updated.remoteMcp != previous.remoteMcp) {
            controllerStore.edit { prefs ->
                prefs[Keys.REMOTE_MCP] = Json.encodeToString(updated.remoteMcp)
                prefs[Keys.CONTROLLER_ENABLED] = controller.enabled
                prefs[Keys.CONTROLLER_HOST] = controller.effectiveHost
                prefs[Keys.CONTROLLER_PORT] = controller.port
                prefs[Keys.CONTROLLER_SECRET] = controller.secret
                prefs[Keys.CONTROLLER_PANEL_URL] = controller.panelUrl
                prefs[Keys.NATIVE_API_ENABLED] = controller.native.enabled
                prefs[Keys.NATIVE_API_PORT] = controller.native.port
                prefs[Keys.NATIVE_API_SECRET] = controller.native.secret
                prefs[Keys.NATIVE_API_DASHBOARD] = controller.native.dashboard
                prefs[Keys.TAILSCALE_AUTH_KEY] = updated.tailscale.authKey.trim()
            }
            if (previous.copy(
                    remoteMcp = updated.remoteMcp,
                    externalController = controller,
                    tailscale = previous.tailscale.copy(authKey = updated.tailscale.authKey.trim()),
                ) == updated
            ) {
                return
            }
        }
        context.hacBoxDataStore.edit { prefs ->
            prefs[Keys.TAILSCALE_ENABLED] = updated.tailscale.enabled
            prefs[Keys.TAILSCALE_HOSTNAME] = updated.tailscale.hostname.trim()
            prefs[Keys.TAILSCALE_CONTROL_URL] = updated.tailscale.controlUrl.trim()
            prefs[Keys.TAILSCALE_EPHEMERAL] = updated.tailscale.ephemeral
            prefs[Keys.TAILSCALE_ACCEPT_ROUTES] = updated.tailscale.acceptRoutes
            prefs[Keys.TAILSCALE_EXIT_NODE] = updated.tailscale.exitNode.trim()
            prefs[Keys.TAILSCALE_EXIT_ALLOW_LAN] = updated.tailscale.exitNodeAllowLanAccess
            prefs[Keys.TAILSCALE_DETOUR_MODE] = if (updated.tailscale.detourMode.equals("PROXY", ignoreCase = true)) {
                "PROXY"
            } else {
                "DIRECT"
            }
            prefs[Keys.OUTBOUND_MODE] = updated.outboundMode.name
            prefs[Keys.SERVICE_MODE] = updated.serviceMode.name
            prefs[Keys.MIXED_PORT] = updated.mixedPort
            prefs[Keys.APPEND_HTTP_PROXY] = updated.appendHttpProxy
            prefs[Keys.ALLOW_LAN] = updated.allowLan
            prefs[Keys.STRICT_ROUTE] = updated.strictRoute
            prefs[Keys.IPV6_MODE] = updated.ipv6Mode.name
            prefs[Keys.TUN_IPV6_ENABLED] = updated.tunIpv6Enabled
            prefs[Keys.TUN_MTU] = updated.tunMtu
            prefs[Keys.TUN_STACK] = updated.tunStack
            prefs[Keys.TUN_INET4_ADDRESS] = updated.tunInet4Address.trim().ifEmpty {
                com.hacrubin.hacbox.data.model.TunNetworkUtils.DEFAULT_TUN_INET4
            }
            prefs[Keys.TUN_INET6_ADDRESS] = updated.tunInet6Address.trim().ifEmpty {
                com.hacrubin.hacbox.data.model.TunNetworkUtils.DEFAULT_TUN_INET6
            }
            prefs[Keys.ALLOW_BYPASS_VPN] = updated.allowBypassVpn
            prefs[Keys.SNIFF_ENABLED] = updated.sniffEnabled
            prefs[Keys.RESOLVE_DESTINATION] = updated.resolveDestination
            prefs[Keys.BYPASS_LAN] = updated.bypassLan
            prefs[Keys.BYPASS_LAN_CIDRS] = updated.bypassLanCidrs.trim()
            prefs[Keys.BYPASS_LAN_IN_CORE] = updated.bypassLanInCore
            prefs[Keys.RULE_SET_SOURCE] = updated.ruleSetSource.name
            prefs[Keys.REMOTE_DNS] = updated.remoteDns
            prefs[Keys.REMOTE_DNS_STRATEGY] = updated.remoteDnsStrategy.name
            prefs[Keys.DIRECT_DNS] = updated.directDns
            prefs[Keys.DIRECT_DNS_STRATEGY] = updated.directDnsStrategy.name
            prefs[Keys.LOCAL_DNS_DOMAIN_SUFFIXES] = updated.localDnsDomainSuffixes.trim()
            prefs[Keys.SERVER_DOMAIN_STRATEGY] = updated.serverDomainStrategy.name
            prefs[Keys.ENABLE_DNS_ROUTING] = updated.enableDnsRouting
            prefs[Keys.ENABLE_FAKE_DNS] = updated.enableFakeDns
            val activePerApp = if (updated.perAppBypassMode) {
                updated.perAppBypassPackages
            } else {
                updated.perAppProxyPackages
            }
            prefs[Keys.PER_APP_ENABLED] = updated.perAppEnabled
            prefs[Keys.PER_APP_BYPASS] = updated.perAppBypassMode
            prefs[Keys.PER_APP_BYPASS_PACKAGES] = updated.perAppBypassPackages
            prefs[Keys.PER_APP_PROXY_PACKAGES] = updated.perAppProxyPackages
            prefs[Keys.PER_APP_PACKAGES] = activePerApp
            prefs[Keys.PER_APP_DUAL_MIGRATED] = true
            prefs[Keys.URL_TEST_URL] = updated.urlTestUrl
            prefs[Keys.URL_TEST_CONCURRENCY] = updated.urlTestConcurrency
            prefs[Keys.THEME_MODE] = updated.themeMode.name
            prefs[Keys.DYNAMIC_COLOR] = updated.dynamicColor
            prefs[Keys.PURE_BLACK_DARK] = updated.pureBlackDark
            prefs[Keys.SEED_COLOR_INDEX] = updated.seedColorIndex
            prefs[Keys.DASHBOARD_STYLE] = updated.dashboardStyle.name
            prefs[Keys.DASHBOARD_STYLE_LANDMARK_MIGRATED] = true
            prefs[Keys.TRAFFIC_INCLUDE_PROXY] = updated.trafficIncludeProxy
            prefs[Keys.TRAFFIC_INCLUDE_DIRECT] = updated.trafficIncludeDirect
            prefs[Keys.TRAFFIC_MIN_BYTES] = updated.trafficMinBytes.coerceAtLeast(0L)
            prefs[Keys.LANGUAGE] = updated.language.name
            prefs[Keys.SELECTED_PROFILE_ID] = updated.selectedProfileId
            prefs[Keys.SELECTED_GROUP_ID] = updated.selectedGroupId
            prefs[Keys.ACTIVE_ROUTING_PROFILE_ID] = updated.activeRoutingProfileId.trim().ifBlank { "default" }
            prefs[Keys.LAST_PROFILE_BY_GROUP] = updated.lastProfileByGroup.entries
                .filter { it.key > 0L && it.value > 0L }
                .mapTo(HashSet()) { "${it.key}:${it.value}" }
            prefs[Keys.EXPANDED_PROFILE_GROUP_IDS] = updated.expandedProfileGroupIds
                .filter { it > 0L }
                .mapTo(HashSet()) { it.toString() }
            prefs[Keys.PROXY_GRID_COLUMNS] = updated.proxyGridColumns
            prefs[Keys.PROXY_SORT_MODE] = updated.proxySortMode.name
            prefs[Keys.POLICY_GROUPS_ENABLED] = updated.policyGroupsEnabled
            prefs[Keys.STRIP_GROUP_EMOJIS] = updated.stripGroupEmojis
            prefs[Keys.OVERRIDE_JSON] = updated.overrideJson
            prefs[Keys.PROXY_FLOATING_TEST_FAB] = updated.proxyFloatingTestFab
            prefs[Keys.NAV_BAR_HAPTICS_ENABLED] = updated.navBarHapticsEnabled
            prefs[Keys.AUTO_CHECK_UPDATE] = updated.autoCheckUpdate
            prefs[Keys.DISMISSED_UPDATE_VERSION] = updated.dismissedUpdateVersion.trim()
            prefs[Keys.SYNC_PROVIDER] = updated.syncProvider.name
            prefs[Keys.SYNC_FILE_NAME] = updated.syncFileName.trim().ifEmpty { AppSettings.DEFAULT_SYNC_FILE_NAME }
            prefs[Keys.SYNC_ENCRYPTION_PASSWORD] = updated.syncEncryptionPassword
            prefs[Keys.SYNC_LAST_AT_MS] = updated.syncLastAtMs
            prefs[Keys.SYNC_LAST_DEVICE] = updated.syncLastDevice
            prefs[Keys.LAST_APPLIED_SYNC_TX_ID] = updated.lastAppliedSyncTxId
            prefs[Keys.SYNC_MODULES] = updated.syncModules
                .filterTo(LinkedHashSet()) { it in AppSettings.DEFAULT_SYNC_MODULES }
                .takeIf { it.isNotEmpty() }
                ?: AppSettings.DEFAULT_SYNC_MODULES
            prefs[Keys.WEBDAV_URL] = updated.webdavUrl.trim()
            prefs[Keys.WEBDAV_USERNAME] = updated.webdavUsername
            prefs[Keys.WEBDAV_PASSWORD] = updated.webdavPassword
        }
    }
}
