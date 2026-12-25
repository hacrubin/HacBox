package com.hacrubin.hacbox.ui.i18n

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import com.hacrubin.hacbox.data.model.AppLanguage
import com.hacrubin.hacbox.data.model.DashboardStyle
import com.hacrubin.hacbox.data.model.DomainStrategyOption
import com.hacrubin.hacbox.data.model.Ipv6Mode
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.RuleSetSource
import com.hacrubin.hacbox.data.model.ServiceMode
import com.hacrubin.hacbox.data.model.ThemeMode
import com.hacrubin.hacbox.data.repo.RuleSetManager
import java.util.Locale

@Immutable
data class McpStrings(
    val title: String,
    val off: String,
    val ready: String,
    val waiting: String,
    val httpsNeeded: String,
    val idle: String,
    val failed: String,
    val active: String,
    val requests: String,
    val loopback: String,
    val tailnet: String,
    val publicHttps: String,
    val warning: String,
    val prerequisite: String,
    val enable: String,
    val port: String,
    val permission: String,
    val reader: String,
    val control: String,
    val admin: String,
    val lease: String,
    val leaseHour: String,
    val revoke: String,
    val allowStop: String,
    val notify: String,
    val client: String,
    val transport: String,
    val copyUrl: String,
    val copyToken: String,
    val copyConfig: String,
    val help: String,
    val rotateToken: String,
    val rotatePath: String,
    val confirmRotate: String,
    val rotate: String,
    val audit: String,
    val snapshots: String,
    val restore: String,
    val confirmRestore: String,
    val empty: String,
    val success: String,
    val rejected: String,
    val failure: String,
    val transportsSection: String,
    val permissionsSection: String,
    val securitySection: String,
    val tempLeaseLabel: String,
    val tempLeaseOff: String,
    val tempLease15m: String,
    val tempLease60m: String,
    val statusRunning: (Int) -> String,
    val statusReady: String,
    val auditSearchHint: String,
    val auditFilterAll: String,
    val auditClearTitle: String,
    val auditClearHint: String,
    val auditClearDone: String,
    val auditRetentionHint: String,
    val loadMoreRemaining: (Int) -> String,
    val showAllCount: (Int) -> String,
    val collapseLabel: String,
)

@Immutable
interface HacBoxStrings {
    val mcp: McpStrings
    // Navigation tabs
    val tabDashboard: String
    val tabProxies: String
    val tabProfiles: String
    val tabTools: String
    // Common
    val save: String
    val cancel: String
    val close: String
    val delete: String
    val edit: String
    val copy: String
    val clear: String
    val search: String
    val back: String
    val timeout: String
    val never: String
    val copiedToClipboard: String
    val clipboardEmpty: String
    val vpnPermissionDenied: String
    // Modes & enums
    val modeRule: String
    val modeGlobal: String
    val modeDirect: String
    val serviceVpn: String
    val serviceProxyOnly: String
    val themeSystem: String
    val themeLight: String
    val themeDark: String
    val langSystem: String
    // Dashboard
    val statusConnected: String
    val statusConnecting: String
    val statusStopping: String
    val statusStandby: String
    val tapToStartTunnel: String
    val networkSpeed: String
    val outboundMode: String
    val currentOutbound: String
    val noNodeSelectedHint: String
    val sessionTraffic: String
    val connections: String
    val tapToInspect: String
    val coreMemory: String
    val goroutinesSuffix: String
    val localProxy: String
    val lanExposed: String
    val localOnly: String
    // Proxies
    val proxiesTitle: String
    val nodesCount: (Int) -> String
    val filterNodesPlaceholder: String
    val noNodesYet: String
    val noNodesHint: String
    val importFromClipboard: String
    val importLocalFile: String
    val importFileToGroup: String
    val exportTxtFile: String
    val exportYamlFile: String
    val importMenuTitle: String
    val exportMenuTitle: String
    val documentPickerUnavailable: String
    val groupFileTooLarge: String
    val groupFileInvalid: String
    val groupFileDependency: String
    val groupImportFailed: String
    val groupExportFailed: String
    val groupYamlUnsupportedRule: String
    val groupFileImported: (Int, Int, Int) -> String
    val groupFileExported: (Int, Int) -> String
    val sortMenuTitle: String
    val nodeManageMenuTitle: String
    val sortByLatency: String
    val sortByName: String
    val defaultOrder: String
    val exportAllNodes: String
    val exportedAllNodes: (Int, Int) -> String
    val exportNoNodes: String
    val deduplicateNodes: String
    val deduplicatedNodes: (Int) -> String
    val clearTestResults: String
    val deleteTimedOutNodes: String
    val testLatency: String
    val editProfile: String
    val copyShareLink: String
    val importedNodes: (Int) -> String
    val noValidNodesInClipboard: String
    // Profiles
    val profilesTitle: String
    val profilesSubtitle: String
    val clipboardBtn: String
    val subscriptionTag: String
    val localGroupTag: String
    val updatedPrefix: String
    val expirePrefix: String
    val addSubscriptionTitle: String
    val newLocalGroupTitle: String
    val subscriptionTab: String
    val localGroupTab: String
    val nameLabel: String
    val subUrlLabel: String
    val fetchAndAdd: String
    val createBtn: String
    val groupCreated: String
    val manageProfiles: String
    val manageAndSortTitle: String
    val selectAll: String
    val selectedCountLabel: (Int) -> String
    val done: String
    val rename: String
    val editSubscriptionTitle: String
    val editGroupTitle: String
    val autoUpdateTitle: String
    val autoUpdateIntervalLabel: String
    val autoUpdateIntervalHint: String
    val autoUpdateBadge: (Int) -> String
    val customUserAgentLabel: String
    val defaultUaPlaceholder: String
    val defaultOption: String
    val groupSavedMsg: String
    val updateSubscription: String
    val copySubLink: String
    val usedLabel: String
    val remainingLabel: String
    val unlimitedTraffic: String
    val activeProfileBadge: String
    val neverExpire: String
    val deleteSelected: (Int) -> String
    val noProfilesYet: String
    val noProfilesHint: String
    val accentColorNames: List<String>
    val followSystemColor: String
    val standardDark: String
    val pureBlackOption: String
    val subscriptionAdded: (Int) -> String
    val subscriptionAddedNamed: (String, Int) -> String
    val importingSubscription: String
    val importingScannedSubscription: String
    val subscriptionUpdated: (String, Int) -> String
    val subscriptionFailed: (String) -> String
    // Tools
    val toolsTitle: String
    val toolsSubtitle: String
    val activeConnectionsTitle: String
    val activeConnectionsSub: (Int) -> String
    val coreLogsTitle: String
    val coreLogsSub: (Int) -> String
    val singBoxDashboardTitle: String
    val sbDashRunningTag: String
    val sbDashDegradedTag: String
    val sbDashStoppedTag: String
    val sbDashOffTitle: String
    val sbDashOffDesc: String
    val sbDashStoppedTitle: String
    val sbDashStoppedDesc: String
    val sbDashMissingTitle: String
    val sbDashMissingDesc: String
    val sbDashInactiveTitle: String
    val sbDashInactiveDesc: String
    val sbDashTimeoutDesc: String
    val sbDashNoWebViewDesc: String
    val sbDashOldWebViewTitle: String
    val sbDashOldWebViewDesc: (Int, Int) -> String
    val sbDashUpdateWebView: String
    val sbDashOpenAnyway: String
    val sbDashLoading: String
    val sbDashRetry: String
    val sbDashOpenSettings: String
    val sbDashConnect: String
    val sbDashReload: String
    val sbDashHttpError: (Int) -> String
    val sbDashUnreachable: (Int, String) -> String
    val routingRulesTitle: String
    val routingRulesSub: (Int, String) -> String
    val perAppProxyTitle: String
    val perAppDisabledSub: String
    val perAppBypassSub: (Int) -> String
    val perAppAllowSub: (Int) -> String
    val settingsAppearanceTitle: String
    val settingsAppearanceSub: String
    val appVersionTitle: String
    val coreRuntimeTitle: String
    // Connections
    val connectionsWithCount: (Int) -> String
    val filterConnectionsPlaceholder: String
    val noActiveConnections: String
    val rulePrefix: String
    // Logs
    val coreLogsPageTitle: String
    val levelAll: String
    val noLogOutput: String
    // Routing
    val routingRulesPageTitle: String
    val unnamedRule: String
    val noMatchCriteria: String
    val newRoutingRule: String
    val editRoutingRule: String
    val ruleNameLabel: String
    val domainSuffixesLabel: String
    val exactDomainsLabel: String
    val domainKeywordsLabel: String
    val ipCidrsLabel: String
    val ruleSetsLabel: String
    val portsLabel: String
    val networkAny: String
    val outboundDirectLabel: String
    val outboundProxyLabel: String
    val outboundBlockLabel: String
    val updateRuleSets: String
    val updatingRuleSets: String
    val ruleSetsUpdated: (Int) -> String
    val ruleSetsUpdateFailed: (String) -> String
    val routingOrderChanged: String
    val nodeOverrideInUse: (Long) -> String
    val nodeListChanged: String
    val stopBeforeLastNode: String
    val nodeRetestPending: String
    val probeStoreFailed: (String) -> String
    val probeTaskFailed: (String) -> String
    val resetDefaultRules: String
    val defaultRulesRestored: String
    val deleteRuleConfirmTitle: String
    val deleteRuleConfirmDesc: (String) -> String
    val presetPrivateTitle: String
    val presetBlockAdsTitle: String
    val presetBlockQuicTitle: String
    val presetTelegramTitle: String
    val presetAiTitle: String
    val presetCnDomainsTitle: String
    val presetNonCnDomainsTitle: String
    val presetCnIpsTitle: String
    // Per-App
    val perAppPageTitle: String
    val enablePerAppRouting: String
    val appsSelectedCount: (Int) -> String
    val bypassSelected: String
    val proxySelectedOnly: String
    val systemApps: String
    val searchAppsPlaceholder: String
    val appListPermTitle: String
    val appListPermDesc: String
    val appListPermRequestBtn: String
    val appListPermSettingsBtn: String
    val appListPermLaterBtn: String
    // Editor
    val newNodeTitle: String
    val editNodeTitle: String
    val remarkLabel: String
    val protocolLabel: String
    val serverAddressLabel: String
    val portLabel: String
    val protocolCredentialsTitle: String
    val transportTitle: String
    val transportTypeLabel: String
    val tlsRealityTitle: String
    val enableTls: String
    val allowInsecureCert: String
    val enableReality: String
    val fullSingBoxJsonLabel: String
    val configPreviewTitle: String
    val validSingBoxConfig: String
    val configErrorPrefix: String
    // Settings
    val settingsTitle: String
    val appearanceSection: String
    val languageLabel: String
    val navBarHapticsTitle: String
    val ignoreBatteryOptimizationTitle: String
    val ignoreBatteryOptimizationSub: String
    val batteryOptimizationEnabled: String
    val batteryOptimizationDisabled: String
    val batterySettingsUnavailable: String
    val proxyFloatingTestFabTitle: String
    val dynamicColorTitle: String
    val dynamicColorSub: String
    val pureBlackTitle: String
    val pureBlackSub: String
    val themeAccentLabel: String
    val coreTunnelSection: String
    val inboundSection: String
    val routeSection: String
    val dnsSection: String
    val urlTestSection: String
    val serviceModeLabelTitle: String
    val mixedProxyPort: String
    val controllerTitle: String
    val controllerAddress: String
    val controllerHost: String
    val controllerPort: String
    val controllerPanel: String
    val controllerNativePanel: String
    val controllerOpen: String
    val controllerSaveAndOpen: String
    val controllerSaveAndCopy: String
    val controllerSavedPendingStart: String
    val controllerSecret: String
    val controllerGenerate: String
    val controllerShow: String
    val controllerHide: String
    val controllerCopy: String
    val controllerCopyAddress: String
    val controllerCopyLocalAddress: String
    val controllerEmpty: String
    val controllerNone: String
    val controllerOpenError: String
    val controllerHostError: String
    val controllerHostUnavailable: String
    val controllerNonLoopbackHint: String
    val controllerPortError: String
    val controllerConflict: String
    val controllerBusy: String
    val controllerUrlError: String
    val controllerSameUrl: String
    val controllerSecretError: String
    val appendHttpProxyTitle: String
    val strictRouteTitle: String
    val tunMtuLabel: String
    val tunStackLabel: String
    val allowLanTitle: String
    val allowLanSub: String
    val enableIpv6Title: String
    val enableIpv6Sub: String
    val ipv6ModeLabel: String
    val ipv6Disable: String
    val ipv6Enable: String
    val ipv6Prefer: String
    val ipv6Only: String
    val trafficSniffTitle: String
    val trafficSniffSub: String
    val resolveDestinationTitle: String
    val bypassLanTitle: String
    val bypassLanSub: String
    val bypassLanInCoreTitle: String
    val ruleSetSourceLabel: String
    val ruleSetSourceJsDelivr: String
    val ruleSetSourceGithub: String
    val dnsUrlTestSection: String
    val remoteDnsLabel: String
    val remoteDnsStrategyLabel: String
    val directDnsLabel: String
    val directDnsStrategyLabel: String
    val localDnsSuffixesLabel: String
    val localDnsSuffixesPlaceholder: String
    val localDnsSuffixesNotSet: String
    val serverDomainStrategyLabel: String
    val enableDnsRoutingTitle: String
    val enableFakeDnsTitle: String
    val strategyAuto: String
    val strategyPreferIpv4: String
    val strategyPreferIpv6: String
    val strategyIpv4Only: String
    val strategyIpv6Only: String
    val urlTestEndpointLabel: String
    val testConcurrencyLabel: String
    val workersSuffix: (Int) -> String
    val aboutSection: String
    val aboutSubtitle: String
    // Updates & Core
    val updateCenterTitle: String
    val checkUpdatesShort: String
    val updateTabApp: String
    val updateTabCore: String
    val checkNowBtn: String
    val checkingUpdates: String
    val upToDateTitle: String
    val newVersionAvailable: (String) -> String
    val currentVersionLabel: String
    val latestVersionLabel: String
    val packageSizeLabel: String
    val releaseNotesLabel: String
    val downloadAndInstallBtn: String
    val installDownloadedBtn: String
    val downloadingUpdate: String
    val downloadCancelled: String
    val updatePause: String
    val updateResume: String
    val updatePaused: String
    val updateReady: String
    val updateVerifying: String
    val updateRetry: String
    val updateViaProxy: String
    val updateViaDirect: String
    val updateNeverChecked: String
    val updateLastChecked: String
    val updateTestDownload: String
    val updateTestReady: String
    val installPermissionHint: String
    val sha256Verified: String
    val openGithubReleases: String
    val coreUpdateCardTitle: String
    val ruleSetHotUpdateTitle: String
    val updateRuleSetsNowBtn: String
    val directModeLockedHint: String
    val egressDetecting: String
    val egressTapToRetry: String
    val ipTypeResidential: String
    val ipTypeBusiness: String
    val ipTypeEducation: String
    val ipTypeDatacenter: String
    val ipQualityPrefix: String
    val ipQualityExcellent: String
    val ipQualityGood: String
    val ipQualityFair: String
    val ipQualityRisk: String
    val orgLabel: String
    val egressLocationLabel: String
    val egressSourceLabel: String
    val egressFullIpLabel: String
    // Cross-Platform Cloud Sync
    val cloudSyncTitle: String
    val cloudSyncSubtitle: String
    val cloudSyncProviderSection: String
    val cloudSyncProviderNone: String
    val cloudSyncProviderWebDav: String
    val cloudSyncStatusSection: String
    val cloudSyncLastSyncLabel: String
    val cloudSyncNeverSynced: String
    val cloudSyncRemoteSnapshotLabel: String
    val cloudSyncRemoteEmpty: String
    val cloudSyncEncryptedBadge: String
    val cloudSyncPlainBadge: String
    val cloudSyncTestBtn: String
    val cloudSyncInspectBtn: String
    val cloudSyncPushBtn: String
    val cloudSyncPullBtn: String
    val cloudSyncPushSuccess: (Int, Int, Int) -> String
    val cloudSyncPullSuccess: (Int, Int, Int) -> String
    val cloudSyncTestOk: String
    val cloudSyncPullConfirmTitle: String
    val cloudSyncPullConfirmBody: String
    val cloudSyncWebDavSection: String
    val cloudSyncWebDavUrlLabel: String
    val cloudSyncWebDavUserLabel: String
    val cloudSyncWebDavPassLabel: String
    val cloudSyncSecuritySection: String
    val cloudSyncPassphraseLabel: String
    val cloudSyncPassphraseSet: String
    val cloudSyncPassphraseNotSet: String
    val cloudSyncFileNameLabel: String
    val cloudSyncScopeHint: String
    // QR Scanner
    val scanQrCode: String
    val qrScannerTitle: String
    val qrScannerHint: String
    val pickQrFromGallery: String
    val qrDecodingImage: String
    val qrNoCodeFound: String
    val qrNoValidNodes: String
    val qrCameraPermissionTitle: String
    val qrCameraPermissionBody: String
    val qrGrantCameraPermission: String
    val qrOpenSettings: String
    val qrFlashlight: String
    // Confirm dialogs, Traffic stats, Local proxy quick dialog, Shortcuts, Startup update prompt
    val deleteRuleConfirmHint: String
    val trafficStatsTitle: String
    val trafficSessionTitle: String
    val trafficTotalLabel: String
    val trafficDownloadLabel: String
    val trafficUploadLabel: String
    val trafficProxySplitLabel: String
    val trafficDirectSplitLabel: String
    val trafficLiveThroughputTitle: String
    val trafficNodeHistoryTitle: String
    val trafficNodeHistoryEmpty: String
    val trafficResetHistoryBtn: String
    val trafficResetConfirmTitle: String
    val trafficResetConfirmHint: String
    val trafficResetDone: String
    val trafficTopConnectionsTitle: String
    val trafficViewAllConnections: (Int) -> String
    val trafficRangeDay: String
    val trafficRangeWeek: String
    val trafficRangeMonth: String
    val trafficRankHeader: String
    val trafficTabApps: String
    val trafficTabDomains: String
    val trafficTabNodes: String
    val trafficNodeScopeHint: String
    val trafficOtherApps: String
    val trafficAppEmpty: String
    val trafficDomainEmpty: String
    val trafficClearAllTitle: String
    val trafficClearAllHint: String
    val trafficClearAllDone: String
    // Routing Profiles (路由方案)
    val routingProfileLabel: String
    val routingProfileDefaultName: String
    val routingProfileFollowGlobal: String
    val routingProfileManageTitle: String
    val routingProfileNewTitle: String
    val routingProfileEditTitle: String
    val routingProfileDuplicate: String
    val routingProfileDefaultOutbound: String
    val routingProfileDeleteTitle: String
    val routingProfileDeleteHint: String
    val routingProfileRuleCount: (Int) -> String
    val subRoutingProfileLabel: String
    // Per-app routing (Issue #5) & Custom Rule-Sets
    val ruleAppsSection: String
    val ruleSelectApps: String
    val ruleSelectedAppsCount: (Int) -> String
    val ruleNoAppsSelected: String
    val ruleManualPackagesLabel: String
    val ruleAppBypassWarning: String
    val ruleRemoveFromBypass: String
    val connRouteViaTitle: String
    val connRouteByApp: String
    val connRouteByDomain: String
    val connRouteTargetLabel: String
    val connRouteAdded: (String) -> String
    val ruleSetsManagerTitle: String
    val ruleSetsInstalledSection: String
    val ruleSetsCatalogSection: String
    val ruleSetsAddCustom: String
    val ruleSetsBundledTag: String
    val ruleSetsReadyTag: String
    val ruleSetsMissingTag: String
    val ruleSetsDownloadBtn: String
    val ruleSetsDownloaded: (String) -> String
    val ruleSetsDeleted: (String) -> String
    val ruleSetsCustomTagLabel: String
    val ruleSetsCustomNameLabel: String
    val ruleSetsCustomUrlLabel: String
    val ruleSetsCustomFormatLabel: String
    val ruleSetsDeleteTitle: String
    val ruleSetsDeleteHint: String
    val localProxyDialogTitle: String
    val localProxyAddressLabel: String
    val localProxyCopyHttp: String
    val localProxyCopySocks: String
    val localProxySaved: String
    val shortcutStartProxy: String
    val shortcutStopProxy: String
    val shortcutProxyStarted: String
    val shortcutProxyStopped: String
    val shortcutScanQr: String
    val shortcutConnections: String
    val autoCheckUpdateTitle: String
    val updatePromptTitle: String
    val updatePromptReadyTitle: String
    val updatePromptLater: String
    val updatePromptSkip: String
    val updatePromptAction: String
    val updatePromptInstallAction: String
    val updatePromptNoNotes: String
    val dashboardStyleTitle: String
    val dashboardStyleClassic: String
    val dashboardStyleLandmark: String
    val dashboardStyleFocus: String
    val dashboardStyleCompact: String
    val tapToConnect: String
    val tapToDisconnect: String
    val connectionsLiveLabel: String
    val connectionsIdleLabel: String
    val toolsTodayTrafficSub: String
    val toolsRuleSetsTitle: String
    val toolsRuleSetsCount: (Int) -> String
    val toolsUpdatesTitle: String
    val toolsRoutingSection: String
    val toolsServicesSection: String
    val toolsSystemSection: String
    val dashboardActionConnect: String
    val dashboardActionDisconnect: String
    val dashboardDurationLabel: String
    val dashboardIntakeLabel: String
    val dashboardProtocolLabel: String
    val dashboardNodeRowLabel: String
    val dashboardEgressRowLabel: String
    val dashboardModeRowLabel: String
    val trafficFilterProxy: String
    val trafficFilterDirect: String
    val trafficFilterMinTitle: String
    val trafficFilterUnlimited: String
    val trafficFilterCustomValue: String
    val showSystemApps: String
    // Tailscale
    val tailscaleTitle: String
    val tailscaleTabStatus: String
    val tailscaleTabSettings: String
    val tailscaleOff: String
    val tailscaleIdle: String
    val tailscaleConnecting: String
    val tailscaleNeedsLogin: String
    val tailscaleNeedsApproval: String
    val tailscaleConnected: String
    val tailscaleFailed: String
    val tailscaleEnableBtn: String
    val tailscaleEnableLabel: String
    val tailscaleEnableHint: String
    val tailscaleStartHint: String
    val tailscaleConnectingDesc: String
    val tailscaleSignInTitle: String
    val tailscaleSignInDesc: String
    val tailscaleOpenBrowserLogin: String
    val tailscaleCopyLoginLink: String
    val tailscaleApprovalTitle: String
    val tailscaleApprovalDesc: String
    val tailscaleFailedHint: String
    val tailscaleTunOffNote: String
    val tailscaleSubnetBypassNote: String
    val tailscaleExitNodeLabel: String
    val tailscaleExitNodeNone: String
    val tailscaleExitNodeNoneAvailable: String
    val tailscaleExitNodeNote: String
    val tailscaleSavedExitLabel: (String) -> String
    val tailscaleCurrentExitBadge: String
    val tailscaleExitOptionBadge: String
    val tailscaleThisDevice: String
    val tailscaleDeviceName: String
    val tailscaleMagicDnsLabel: String
    val tailscaleOnlineSection: (Int) -> String
    val tailscaleOfflineSection: (Int) -> String
    val tailscaleNoPeers: String
    val tailscaleSearchPeersHint: String
    val tailscaleNoMatchingPeers: String
    val tailscaleShowMorePeers: (Int) -> String
    val tailscaleCollapsePeers: String
    val tailscalePeerOsLabel: String
    val tailscalePeerLastSeenLabel: String
    val tailscalePeerKeyExpiryLabel: String
    val tailscalePingBtn: String
    val tailscalePinging: String
    val tailscalePingDirect: (Int) -> String
    val tailscalePingRelayed: (String, Int) -> String
    val tailscaleDetourSection: String
    val tailscaleDetourDirect: String
    val tailscaleDetourProxy: String
    val tailscaleDetourNote: String
    val tailscaleHostnameLabel: String
    val tailscaleHostnameHint: String
    val tailscaleEphemeralLabel: String
    val tailscaleRoutingSection: String
    val tailscaleAcceptRoutesLabel: String
    val tailscaleExitLanLabel: String
    val tailscaleSignInSection: String
    val tailscaleControlUrlLabel: String
    val tailscaleControlUrlHint: String
    val tailscaleControlUrlInvalid: String
    val tailscaleAuthKeyLabel: String
    val tailscaleAuthKeyHint: String
    val tailscaleSettingsSaved: String
    val tailscaleSignOutBtn: String
    val tailscaleSignOutTitle: String
    val tailscaleSignOutHint: String
    val tailscaleSignOutDone: String
    val tailscaleOutboundLabel: String
    val tailscaleNetworkSection: String
    val tailscaleAdvancedSection: String
    val tailscaleAutoValue: String
    val tailscaleOfficialServer: String
    val tailscaleConfiguredValue: String
    val tailscaleNotSetValue: String
    val tailscaleNotLoadedInConfig: String
    val tailscaleNotLoadedDesc: String
    val tailscaleUseBrowserLogin: String
    val tailscaleRetryLogin: String
    val tailscaleSwitchToProxyDetour: String
    val tailscaleAuthKeyWaitingHint: String
    val tailscaleFetchingAuthUrlHint: String
    val tailscaleDirectDetourHint: String
    val tailscaleResetLoginBtn: String
    // Modular Cloud Sync v2
    val syncModulesSection: String
    val syncDetailsSection: String
    val syncModSubscriptions: String
    val syncModPolicyGroups: String
    val syncModRouting: String
    val syncModCustomRuleSets: String
    val syncModProxyNetwork: String
    val syncModPerApp: String
    val syncModAppearance: String
    val syncBadgeChanged: String
    val syncBadgeSynced: String
    val syncBadgeIncompatible: String
    val syncBadgeAbsent: String
    val syncSelectAll: String
    val syncTestConnection: String
    val syncConnectionOk: String
    // Fine-grained TUN Settings
    val tunSettingsTitle: String
    val tunIpv6Title: String
    val tunRoutingSection: String
    val tunBypassPrivateTitle: String
    val tunPrivateCidrsTitle: String
    val tunPrivateCidrsEmpty: String
    val tunAllowBypassVpnTitle: String
    val tunAddressSection: String
    val tunInet4Title: String
    val tunInet6Title: String
    val tunMtuInvalid: String
    val tunCidrInvalid: String
    val tunInet4Invalid: String
    val tunInet6Invalid: String
    val tunResetDefaultsTitle: String
    val tunResetDefaultsHint: String
    val tunResetDefaultsConfirm: String
    val tunDefaultsRestored: String
    // Routing reorder
    val routingReorderTitle: String
    val routingReorderDone: String
    val routingReorderHint: String
    fun dashboardStyleLabel(style: DashboardStyle): String = when (style) {
        DashboardStyle.CLASSIC -> dashboardStyleClassic
        DashboardStyle.LANDMARK -> dashboardStyleLandmark
        DashboardStyle.FOCUS -> dashboardStyleFocus
        DashboardStyle.COMPACT -> dashboardStyleCompact
    }
    fun outboundModeLabel(mode: OutboundMode): String = when (mode) {
        OutboundMode.RULE -> modeRule
        OutboundMode.GLOBAL -> modeGlobal
        OutboundMode.DIRECT -> modeDirect
}

    fun serviceModeLabel(mode: ServiceMode): String = when (mode) {
        ServiceMode.VPN -> serviceVpn
        ServiceMode.PROXY_ONLY -> serviceProxyOnly
    }

    fun themeModeLabel(mode: ThemeMode): String = when (mode) {
        ThemeMode.SYSTEM -> themeSystem
        ThemeMode.LIGHT -> themeLight
        ThemeMode.DARK -> themeDark
    }

    fun languageOptionLabel(lang: AppLanguage): String = when (lang) {
        AppLanguage.SYSTEM -> langSystem
        AppLanguage.ZH_CN -> "简体中文"
        AppLanguage.ZH_TW -> "繁體中文"
        AppLanguage.EN -> "English"
    }

    fun ipv6ModeOptionLabel(mode: Ipv6Mode): String = when (mode) {
        Ipv6Mode.DISABLE -> ipv6Disable
        Ipv6Mode.ENABLE -> ipv6Enable
        Ipv6Mode.PREFER -> ipv6Prefer
        Ipv6Mode.ONLY -> ipv6Only
    }

    fun domainStrategyLabel(opt: DomainStrategyOption): String = when (opt) {
        DomainStrategyOption.AUTO -> strategyAuto
        DomainStrategyOption.PREFER_IPV4 -> strategyPreferIpv4
        DomainStrategyOption.PREFER_IPV6 -> strategyPreferIpv6
        DomainStrategyOption.IPV4_ONLY -> strategyIpv4Only
        DomainStrategyOption.IPV6_ONLY -> strategyIpv6Only
    }

    fun ruleSetSourceOptionLabel(src: RuleSetSource): String = when (src) {
        RuleSetSource.JSDELIVR_FIRST -> ruleSetSourceJsDelivr
        RuleSetSource.GITHUB_FIRST -> ruleSetSourceGithub
    }

    fun presetRuleDisplayName(rawName: String): String = when (rawName) {
        RuleSetManager.PRESET_PRIVATE -> presetPrivateTitle
        RuleSetManager.PRESET_BLOCK_ADS -> presetBlockAdsTitle
        RuleSetManager.PRESET_BLOCK_QUIC -> presetBlockQuicTitle
        RuleSetManager.PRESET_TELEGRAM -> presetTelegramTitle
        RuleSetManager.PRESET_AI -> presetAiTitle
        RuleSetManager.PRESET_CN_DOMAINS -> presetCnDomainsTitle
        RuleSetManager.PRESET_NON_CN_DOMAINS -> presetNonCnDomainsTitle
        RuleSetManager.PRESET_CN_IPS -> presetCnIpsTitle
        else -> rawName.ifBlank { unnamedRule }
    }
}

object StringsZhCn : HacBoxStrings {
    override val mcp = McpStrings(
        title = "MCP 服务",
        off = "已关闭",
        ready = "已就绪",
        waiting = "等待 Tailscale 登录及 HTTPS",
        httpsNeeded = "请在 Tailscale 控制台开启 HTTPS",
        idle = "启动核心后生效",
        failed = "未能应用，请检查端口和权限",
        active = "活跃请求",
        requests = "累计请求",
        loopback = "本机 HTTP",
        tailnet = "Tailscale 私有 HTTPS",
        publicHttps = "Funnel 公网 HTTPS",
        warning = "这会在公网开放控制入口。持有地址和令牌的人将获得所选权限，建议保持只读。",
        prerequisite = "请先连接 Tailscale 并为此设备开启 HTTPS 和 Funnel 权限。",
        enable = "确认启用",
        port = "端口",
        permission = "基础权限",
        reader = "只读",
        control = "代理控制",
        admin = "高级管理",
        lease = "允许控制 15 分钟",
        leaseHour = "允许控制 1 小时",
        revoke = "立即收回写权限",
        allowStop = "允许远程停止 VPN",
        notify = "写入时通知",
        client = "客户端接入",
        transport = "连接方式",
        copyUrl = "复制 MCP 地址",
        copyToken = "复制 Bearer 令牌",
        copyConfig = "复制客户端 JSON",
        help = "支持 Streamable HTTP 的客户端填入 MCP 地址并使用 Bearer 令牌认证。",
        rotateToken = "轮换令牌",
        rotatePath = "轮换 Funnel 路径",
        confirmRotate = "旧值将立即失效，请更新已连接的客户端。",
        rotate = "轮换",
        audit = "操作审计",
        snapshots = "配置快照",
        restore = "回滚",
        confirmRestore = "将恢复此操作之前的配置。运行中的核心可能会重新加载。",
        empty = "暂无记录",
        success = "已完成",
        rejected = "已拒绝",
        failure = "操作未完成",
        transportsSection = "传输方式",
        permissionsSection = "权限与安全",
        securitySection = "审计与凭据",
        tempLeaseLabel = "临时写权限",
        tempLeaseOff = "关闭",
        tempLease15m = "15 分钟",
        tempLease60m = "1 小时",
        statusRunning = { n -> if (n > 0) "运行中  $n 活跃请求" else "运行中" },
        statusReady = "已开启",
        auditSearchHint = "搜索操作或权限…",
        auditFilterAll = "全部",
        auditClearTitle = "清空审计记录？",
        auditClearHint = "将清除历史操作日志，不会删除配置回滚快照。",
        auditClearDone = "已清空审计记录",
        auditRetentionHint = "自动保留最近 500 条记录",
        loadMoreRemaining = { n -> "加载更多（剩余 $n 条）" },
        showAllCount = { n -> "展开全部（共 $n 条）" },
        collapseLabel = "收起",
    )
    override val tabDashboard = "仪表盘"
    override val tabProxies = "代理"
    override val tabProfiles = "配置"
    override val tabTools = "工具"
    override val save = "保存"
    override val cancel = "取消"
    override val close = "关闭"
    override val delete = "删除"
    override val edit = "编辑"
    override val copy = "复制"
    override val clear = "清空"
    override val search = "搜索"
    override val back = "返回"
    override val timeout = "超时"
    override val never = "从未"
    override val copiedToClipboard = "已复制到剪贴板"
    override val clipboardEmpty = "剪贴板为空"
    override val vpnPermissionDenied = "未授予 VPN 权限"
    override val modeRule = "规则"
    override val modeGlobal = "全局"
    override val modeDirect = "直连"
    override val serviceVpn = "VPN (TUN)"
    override val serviceProxyOnly = "仅本地代理"
    override val themeSystem = "跟随系统"
    override val themeLight = "浅色"
    override val themeDark = "深色"
    override val langSystem = "跟随系统"
    override val statusConnected = "已连接"
    override val statusConnecting = "正在连接…"
    override val statusStopping = "正在断开…"
    override val statusStandby = "未连接"
    override val tapToStartTunnel = "点击右侧按钮启动隧道"
    override val networkSpeed = "实时速率"
    override val outboundMode = "出站模式"
    override val currentOutbound = "当前出站"
    override val noNodeSelectedHint = "尚未选择节点，点击前往导入或添加"
    override val sessionTraffic = "本次流量"
    override val connections = "活跃连接"
    override val tapToInspect = "点击查看详情"
    override val coreMemory = "核心内存"
    override val goroutinesSuffix = "协程"
    override val localProxy = "本地代理"
    override val lanExposed = "允许局域网"
    override val localOnly = "仅本机 127.0.0.1"
    override val proxiesTitle = "代理"
    override val nodesCount: (Int) -> String = { "$it 个节点" }
    override val filterNodesPlaceholder = "搜索节点…"
    override val noNodesYet = "暂无节点"
    override val noNodesHint = "在配置页导入订阅或添加节点"
    override val importFromClipboard = "从剪贴板导入"
    override val importLocalFile = "从本地文件导入"
    override val importFileToGroup = "从文件导入"
    override val exportTxtFile = "导出为 TXT"
    override val exportYamlFile = "导出为 YAML"
    override val importMenuTitle = "导入"
    override val exportMenuTitle = "导出"
    override val documentPickerUnavailable = "找不到文件选择器"
    override val groupFileTooLarge = "文件大小不能超过 16 MiB"
    override val groupFileInvalid = "请选择非空的 UTF-8 文本文件"
    override val groupFileDependency = "无法解析节点或策略组引用，请检查依赖或将完整配置导入新分组"
    override val groupImportFailed = "导入失败，请检查文件内容和目标分组"
    override val groupExportFailed = "导出失败，请检查分组和保存位置"
    override val groupYamlUnsupportedRule = "此配置包含无法导出为 YAML 的路由条件"
    override val groupFileImported: (Int, Int, Int) -> String = { nodes, groups, rules ->
        "已导入 $nodes 个节点、$groups 个策略组、$rules 条规则"
    }
    override val groupFileExported: (Int, Int) -> String = { exported, skipped ->
        "已导出 $exported 个节点，跳过 $skipped 个"
    }
    override val sortMenuTitle = "排序方式"
    override val nodeManageMenuTitle = "节点管理"
    override val sortByLatency = "按延迟排序"
    override val sortByName = "按名称排序"
    override val defaultOrder = "默认排序"
    override val exportAllNodes = "导出本组节点"
    override val exportedAllNodes: (Int, Int) -> String = { exported, skipped ->
        if (skipped > 0) "已导出 $exported 个节点到剪贴板（跳过 $skipped 个不支持导出）"
        else "已导出 $exported 个节点到剪贴板"
    }
    override val exportNoNodes = "当前分组暂无可导出的节点"
    override val deduplicateNodes = "删除重复节点"
    override val deduplicatedNodes: (Int) -> String = { n ->
        if (n > 0) "已删除 $n 个重复节点" else "没有重复节点"
    }
    override val clearTestResults = "清除测速结果"
    override val deleteTimedOutNodes = "删除超时节点"
    override val testLatency = "延迟测试"
    override val editProfile = "编辑"
    override val copyShareLink = "复制链接"
    override val importedNodes: (Int) -> String = { "已导入 $it 个节点" }
    override val noValidNodesInClipboard = "剪贴板中未找到有效节点"
    override val profilesTitle = "配置"
    override val profilesSubtitle = ""
    override val clipboardBtn = "剪贴板"
    override val subscriptionTag = "订阅"
    override val localGroupTag = "本地"
    override val updatedPrefix = "更新于 "
    override val expirePrefix = "到期 "
    override val addSubscriptionTitle = "从 URL 添加"
    override val newLocalGroupTitle = "新建分组"
    override val subscriptionTab = "订阅链接"
    override val localGroupTab = "本地分组"
    override val nameLabel = "名称"
    override val subUrlLabel = "订阅链接"
    override val fetchAndAdd = "添加"
    override val createBtn = "创建"
    override val groupCreated = "分组已创建"
    override val manageProfiles = "管理配置"
    override val manageAndSortTitle = "管理与排序"
    override val selectAll = "全选"
    override val selectedCountLabel: (Int) -> String = { "已选 $it 项" }
    override val done = "完成"
    override val rename = "重命名"
    override val editSubscriptionTitle = "编辑订阅"
    override val editGroupTitle = "编辑分组"
    override val autoUpdateTitle = "自动更新"
    override val autoUpdateIntervalLabel = "更新间隔（小时）"
    override val autoUpdateIntervalHint = "输入 1 ~ 720 小时"
    override val autoUpdateBadge: (Int) -> String = { h ->
        if (h % 24 == 0 && h >= 24) "每${h / 24}天自动更新" else "每${h}h自动更新"
    }
    override val customUserAgentLabel = "自定义 User-Agent"
    override val defaultUaPlaceholder = "留空使用默认 UA（兼容 Clash / NekoBox）"
    override val defaultOption = "默认"
    override val groupSavedMsg = "已保存配置信息"
    override val updateSubscription = "更新订阅"
    override val copySubLink = "复制订阅链接"
    override val usedLabel = "已用 "
    override val remainingLabel = "剩余 "
    override val unlimitedTraffic = "不限流量"
    override val activeProfileBadge = "当前"
    override val neverExpire = "长期有效"
    override val deleteSelected: (Int) -> String = { "删除 ($it)" }
    override val noProfilesYet = "暂无配置"
    override val noProfilesHint = "点击右上角 + 添加订阅链接或导入节点"
    override val accentColorNames = listOf("经典蓝", "幻紫", "玫红", "珊瑚红", "暖橙", "琥珀黄", "翡翠绿", "石墨灰")
    override val followSystemColor = "跟随系统"
    override val standardDark = "标准深色"
    override val pureBlackOption = "纯黑深色"
    override val subscriptionAdded: (Int) -> String = { "已添加（$it 个节点）" }
    override val subscriptionAddedNamed: (String, Int) -> String = { name, n -> "已导入订阅「$name」（$n 个节点）" }
    override val importingSubscription = "正在从剪贴板导入订阅…"
    override val importingScannedSubscription = "正在导入扫码订阅…"
    override val subscriptionUpdated: (String, Int) -> String = { name, n -> "已更新 $name（$n 个节点）" }
    override val subscriptionFailed: (String) -> String = { "更新失败：$it" }
    override val toolsTitle = "工具"
    override val toolsSubtitle = ""
    override val activeConnectionsTitle = "连接"
    override val activeConnectionsSub: (Int) -> String = { "$it" }
    override val coreLogsTitle = "日志"
    override val coreLogsSub: (Int) -> String = { "$it" }
    override val singBoxDashboardTitle = "sing-box 仪表板"
    override val sbDashRunningTag = "已连接"
    override val sbDashDegradedTag = "未生效"
    override val sbDashStoppedTag = "未启动"
    override val sbDashOffTitle = "sing-box 仪表板未启用"
    override val sbDashOffDesc = "前往设置开启 sing-box API 与内嵌仪表板，即可查看实时流量、连接与日志。"
    override val sbDashStoppedTitle = "内核未运行"
    override val sbDashStoppedDesc = "启动代理连接后，即可自动连接本地 sing-box 仪表板。"
    override val sbDashMissingTitle = "未找到仪表板资源"
    override val sbDashMissingDesc = "当前安装包未内置仪表板静态文件，或本地解包资源不完整。"
    override val sbDashInactiveTitle = "sing-box API 未生效"
    override val sbDashInactiveDesc = "当前核心未在配置端口上提供本机 sing-box 仪表板，为保护访问密钥已暂停自动连接。"
    override val sbDashTimeoutDesc = "仪表板页面未完成初始化，可能缺少静态脚本资源，请重试或重新安装应用。"
    override val sbDashNoWebViewDesc = "系统未安装或禁用了 Android System WebView。"
    override val sbDashOldWebViewTitle = "WebView 版本较旧"
    override val sbDashOldWebViewDesc: (Int, Int) -> String = { minVer, curVer ->
        "仪表板推荐 Chromium $minVer 及以上（当前 $curVer），旧版可能导致排版异常。"
    }
    override val sbDashUpdateWebView = "更新 WebView"
    override val sbDashOpenAnyway = "仍然打开"
    override val sbDashLoading = "正在连接 sing-box 仪表板…"
    override val sbDashRetry = "重试"
    override val sbDashOpenSettings = "前往设置"
    override val sbDashConnect = "启动连接"
    override val sbDashReload = "刷新"
    override val sbDashHttpError: (Int) -> String = { "加载失败（HTTP $it）" }
    override val sbDashUnreachable: (Int, String) -> String = { port, detail ->
        "无法连接 127.0.0.1:$port：$detail"
    }
    override val routingRulesTitle = "路由"
    override val routingRulesSub: (Int, String) -> String = { count, _ -> "$count" }
    override val perAppProxyTitle = "分应用代理"
    override val perAppDisabledSub = "关闭"
    override val perAppBypassSub: (Int) -> String = { "绕过 $it" }
    override val perAppAllowSub: (Int) -> String = { "仅代理 $it" }
    override val settingsAppearanceTitle = "设置"
    override val settingsAppearanceSub = ""
    override val appVersionTitle = "软件版本"
    override val coreRuntimeTitle = "代理核心"
    override val connectionsWithCount: (Int) -> String = { "活跃连接 ($it)" }
    override val filterConnectionsPlaceholder = "按域名、应用包名或出站筛选…"
    override val noActiveConnections = "当前无活跃连接"
    override val rulePrefix = "规则："
    override val coreLogsPageTitle = "内核日志"
    override val levelAll = "全部"
    override val noLogOutput = "暂无内核日志输出"
    override val routingRulesPageTitle = "路由"
    override val unnamedRule = "未命名规则"
    override val noMatchCriteria = "暂无匹配条件"
    override val newRoutingRule = "新建路由规则"
    override val editRoutingRule = "编辑路由规则"
    override val ruleNameLabel = "规则名称"
    override val domainSuffixesLabel = "域名后缀（逗号分隔）"
    override val exactDomainsLabel = "完整域名"
    override val domainKeywordsLabel = "域名关键词"
    override val ipCidrsLabel = "IP CIDR（如 10.0.0.0/8）"
    override val ruleSetsLabel = "规则集标签（如 geosite-cn, geoip-cn）"
    override val portsLabel = "目标端口（如 443, 80）"
    override val networkAny = "全部"
    override val outboundDirectLabel = "直连"
    override val outboundProxyLabel = "代理"
    override val outboundBlockLabel = "拦截"
    override val updateRuleSets = "更新规则集"
    override val updatingRuleSets = "正在更新规则集…"
    override val ruleSetsUpdated: (Int) -> String = { "已更新 $it 个规则集" }
    override val ruleSetsUpdateFailed: (String) -> String = { "规则集更新失败：$it" }
    override val routingOrderChanged = "规则列表已变更，请重新排序"
    override val nodeOverrideInUse: (Long) -> String = { "配置覆写仍引用节点 #$it，请先移除引用" }
    override val nodeListChanged = "节点列表已更新，请重新选择"
    override val stopBeforeLastNode = "请先停止代理，再删除最后一个节点"
    override val nodeRetestPending = "正在重新测速，请等待完成后再清理超时节点"
    override val probeStoreFailed: (String) -> String = { "无法保存测速结果（$it），请重试" }
    override val probeTaskFailed: (String) -> String = { "节点测速失败（$it），请重试" }
    override val resetDefaultRules = "恢复默认规则"
    override val defaultRulesRestored = "已恢复默认路由规则"
    override val deleteRuleConfirmTitle = "删除路由规则"
    override val deleteRuleConfirmDesc: (String) -> String = { "确定要删除「$it」吗？删除后无法撤销。" }
    override val presetPrivateTitle = "局域网与私有网络直连"
    override val presetBlockAdsTitle = "拦截常见广告与追踪"
    override val presetBlockQuicTitle = "拦截 QUIC (UDP 443)"
    override val presetTelegramTitle = "Telegram 代理"
    override val presetAiTitle = "AI 服务（ChatGPT / Claude / Gemini）"
    override val presetCnDomainsTitle = "中国大陆域名直连（含抖音/小红书等）"
    override val presetNonCnDomainsTitle = "海外域名走代理"
    override val presetCnIpsTitle = "中国大陆 IP 直连"
    override val perAppPageTitle = "分应用代理"
    override val enablePerAppRouting = "启用分应用代理"
    override val appsSelectedCount: (Int) -> String = { "已选择 $it 个应用" }
    override val bypassSelected = "绕过已选应用"
    override val proxySelectedOnly = "仅代理已选应用"
    override val systemApps = "系统应用"
    override val searchAppsPlaceholder = "搜索已安装应用名称或包名…"
    override val appListPermTitle = "需要「读取应用列表」权限"
    override val appListPermDesc = "系统当前限制了读取已安装应用列表，导致无法展示第三方应用。请授予「读取应用列表」权限，或在系统应用权限设置中开启后返回。"
    override val appListPermRequestBtn = "重新请求权限"
    override val appListPermSettingsBtn = "前往系统设置"
    override val appListPermLaterBtn = "稍后"
    override val newNodeTitle = "新建节点"
    override val editNodeTitle = "编辑节点"
    override val remarkLabel = "节点备注 / 名称"
    override val protocolLabel = "代理协议"
    override val serverAddressLabel = "服务器地址"
    override val portLabel = "端口"
    override val protocolCredentialsTitle = "协议认证参数"
    override val transportTitle = "传输层设置"
    override val transportTypeLabel = "传输协议"
    override val tlsRealityTitle = "TLS 与 REALITY"
    override val enableTls = "启用 TLS"
    override val allowInsecureCert = "允许不安全证书"
    override val enableReality = "启用 REALITY"
    override val fullSingBoxJsonLabel = "完整 sing-box v1.14+ JSON 配置"
    override val configPreviewTitle = "sing-box v1.14.6 配置校验"
    override val validSingBoxConfig = "配置合法，已通过 sing-box v1.14.6 内核校验！"
    override val configErrorPrefix = "校验错误："
    override val settingsTitle = "设置"
    override val appearanceSection = "外观与语言"
    override val languageLabel = "应用语言"
    override val navBarHapticsTitle = "底栏震动反馈"
    override val ignoreBatteryOptimizationTitle = "忽略电池优化"
    override val ignoreBatteryOptimizationSub = "减少系统在息屏期间对后台网络的限制，提高代理连接稳定性，可能增加耗电量"
    override val batteryOptimizationEnabled = "已开启"
    override val batteryOptimizationDisabled = "未开启"
    override val batterySettingsUnavailable = "无法打开系统设置，请在应用信息中手动调整电池限制。"
    override val proxyFloatingTestFabTitle = "代理页悬浮测速按钮"
    override val dynamicColorTitle = "Material You 动态取色"
    override val dynamicColorSub = "跟随系统壁纸生成色板（关闭则使用 FlClash 纯白风格）"
    override val pureBlackTitle = "纯黑深色模式"
    override val pureBlackSub = "深色主题下使用 OLED 纯黑背景"
    override val themeAccentLabel = "主题强调色"
    override val coreTunnelSection = "核心与隧道"
    override val inboundSection = "入站设置"
    override val routeSection = "路由设置"
    override val dnsSection = "DNS 设置"
    override val urlTestSection = "延迟测速"
    override val serviceModeLabelTitle = "服务模式"
    override val mixedProxyPort = "Mixed 混合端口"
    override val controllerTitle = "外部控制"
    override val controllerAddress = "监听地址"
    override val controllerHost = "监听地址"
    override val controllerPort = "控制端口"
    override val controllerPanel = "面板网址"
    override val controllerNativePanel = "内嵌仪表板"
    override val controllerOpen = "打开"
    override val controllerSaveAndOpen = "保存并打开"
    override val controllerSaveAndCopy = "保存并复制"
    override val controllerSavedPendingStart = "已保存，启动核心后生效"
    override val controllerSecret = "访问密钥"
    override val controllerGenerate = "随机生成"
    override val controllerShow = "显示"
    override val controllerHide = "隐藏"
    override val controllerCopy = "复制"
    override val controllerCopyAddress = "复制地址"
    override val controllerCopyLocalAddress = "复制本机地址"
    override val controllerEmpty = "未设置"
    override val controllerNone = "不使用"
    override val controllerOpenError = "无法打开面板"
    override val controllerHostError = "请输入有效的 IPv4、IPv6 地址或 localhost"
    override val controllerHostUnavailable = "该地址不属于本机网卡，无法监听"
    override val controllerNonLoopbackHint = "该地址允许其他设备访问控制接口，请妥善保管密钥。"
    override val controllerPortError = "请输入 1024 至 65535 之间的端口"
    override val controllerConflict = "两个 API 和混合端口需使用不同端口"
    override val controllerBusy = "端口不可用，请更换端口"
    override val controllerUrlError = "请输入 HTTPS 网址或本机 HTTP 网址"
    override val controllerSameUrl = "请填写面板网址，不能使用控制端口"
    override val controllerSecretError = "请输入 8 至 128 位可见英文字符、数字或符号，不含空格"
    override val appendHttpProxyTitle = "追加 HTTP 代理到 VPN"
    override val strictRouteTitle = "严格路由 (Strict Route)"
    override val tunMtuLabel = "TUN 网卡 MTU"
    override val tunStackLabel = "TUN 协议栈"
    override val allowLanTitle = "允许来自局域网的连接"
    override val allowLanSub = "将 Mixed 代理监听在 0.0.0.0"
    override val enableIpv6Title = "启用 IPv6 路由"
    override val enableIpv6Sub = "通过 TUN 转发 IPv6 并启用双栈解析"
    override val ipv6ModeLabel = "IPv6 路由模式"
    override val ipv6Disable = "禁用"
    override val ipv6Enable = "启用"
    override val ipv6Prefer = "优先 IPv6"
    override val ipv6Only = "仅 IPv6"
    override val trafficSniffTitle = "流量探测 (Sniff)"
    override val trafficSniffSub = "嗅探 TLS/HTTP 域名以提升分流准确度"
    override val resolveDestinationTitle = "解析目标地址"
    override val bypassLanTitle = "绕过局域网"
    override val bypassLanSub = "内网网段与本地地址默认直连"
    override val bypassLanInCoreTitle = "在核心中绕过局域网"
    override val ruleSetSourceLabel = "规则集下载源"
    override val ruleSetSourceJsDelivr = "jsDelivr CDN 优先"
    override val ruleSetSourceGithub = "GitHub 直连优先"
    override val dnsUrlTestSection = "DNS 与延迟测速"
    override val remoteDnsLabel = "远程 DNS"
    override val remoteDnsStrategyLabel = "远程域名策略"
    override val directDnsLabel = "直连 DNS"
    override val directDnsStrategyLabel = "直连域名策略"
    override val localDnsSuffixesLabel = "本地物理 DNS 域名后缀"
    override val localDnsSuffixesPlaceholder = "如 corp.local, internal.example（逗号或换行分隔）"
    override val localDnsSuffixesNotSet = "未设置"
    override val serverDomainStrategyLabel = "服务器域名策略"
    override val enableDnsRoutingTitle = "启用 DNS 路由"
    override val enableFakeDnsTitle = "启用 FakeDNS (FakeIP)"
    override val strategyAuto = "自动"
    override val strategyPreferIpv4 = "优先 IPv4"
    override val strategyPreferIpv6 = "优先 IPv6"
    override val strategyIpv4Only = "仅 IPv4"
    override val strategyIpv6Only = "仅 IPv6"
    override val urlTestEndpointLabel = "测速目标 URL"
    override val testConcurrencyLabel = "批量测速并发数"
    override val workersSuffix: (Int) -> String = { "$it 并发" }
    override val aboutSection = "关于 HacBox"
    override val aboutSubtitle = "纯原生 Android 客户端（Kotlin + Jetpack Compose + sing-box）"
    override val updateCenterTitle = "软件与内核更新"
    override val checkUpdatesShort = "检查更新"
    override val updateTabApp = "软件更新"
    override val updateTabCore = "内核与规则"
    override val checkNowBtn = "检查更新"
    override val checkingUpdates = "正在检查更新…"
    override val upToDateTitle = "已是最新版本"
    override val newVersionAvailable: (String) -> String = { "发现新版本 v$it" }
    override val currentVersionLabel = "当前版本"
    override val latestVersionLabel = "最新版本"
    override val packageSizeLabel = "安装包大小"
    override val releaseNotesLabel = "更新说明"
    override val downloadAndInstallBtn = "下载更新"
    override val installDownloadedBtn = "重启并安装"
    override val downloadingUpdate = "正在下载更新…"
    override val downloadCancelled = "已取消下载"
    override val updatePause = "暂停下载"
    override val updateResume = "继续下载"
    override val updatePaused = "下载已暂停"
    override val updateReady = "更新已就绪"
    override val updateVerifying = "正在校验安装包"
    override val updateRetry = "下载中断，点击继续"
    override val updateViaProxy = "代理"
    override val updateViaDirect = "直连"
    override val updateNeverChecked = "尚未检查更新"
    override val updateLastChecked = "上次检查"
    override val updateTestDownload = "测试下载流程（Debug）"
    override val updateTestReady = "下载验证完成"
    override val installPermissionHint = "请在系统设置中允许 HacBox 安装未知来源应用后返回点击「重启并安装」"
    override val sha256Verified = "SHA-256 校验通过"
    override val openGithubReleases = "查看 GitHub Releases"
    override val coreUpdateCardTitle = "sing-box 内核"
    override val ruleSetHotUpdateTitle = "规则集热更新"
    override val updateRuleSetsNowBtn = "立即更新规则集"
    override val directModeLockedHint = "当前为直连模式，请先切回规则或全局模式后再切换出站"
    override val egressDetecting = "正在检测出口 IP…"
    override val egressTapToRetry = "出口检测失败，点此重试"
    override val ipTypeResidential = "住宅"
    override val ipTypeBusiness = "商宽"
    override val ipTypeEducation = "教育"
    override val ipTypeDatacenter = "机房"
    override val ipQualityPrefix = "质量 "
    override val ipQualityExcellent = "极佳"
    override val ipQualityGood = "优"
    override val ipQualityFair = "良"
    override val ipQualityRisk = "风险"
    override val orgLabel = "组织"
    override val egressLocationLabel = "地区"
    override val egressSourceLabel = "来源"
    override val egressFullIpLabel = "完整 IP"
    override val cloudSyncTitle = "云同步"
    override val cloudSyncSubtitle = "通过 WebDAV 在 Android、Windows 与 macOS 之间同步配置"
    override val cloudSyncProviderSection = "同步通道"
    override val cloudSyncProviderNone = "未启用"
    override val cloudSyncProviderWebDav = "WebDAV"
    override val cloudSyncStatusSection = "云端快照与操作"
    override val cloudSyncLastSyncLabel = "上次同步"
    override val cloudSyncNeverSynced = "尚未同步"
    override val cloudSyncRemoteSnapshotLabel = "云端备份"
    override val cloudSyncRemoteEmpty = "云端尚无备份文件"
    override val cloudSyncEncryptedBadge = "AES-256 已加密"
    override val cloudSyncPlainBadge = "明文 JSON"
    override val cloudSyncTestBtn = "测试连接"
    override val cloudSyncInspectBtn = "检查云端"
    override val cloudSyncPushBtn = "上传到云端"
    override val cloudSyncPullBtn = "从云端拉取"
    override val cloudSyncPushSuccess: (Int, Int, Int) -> String = { g, p, r -> "已上传到云端（$g 订阅组，$p 节点，$r 规则）" }
    override val cloudSyncPullSuccess: (Int, Int, Int) -> String = { g, p, r -> "已同步到本地（$g 订阅组，$p 节点，$r 规则）" }
    override val cloudSyncTestOk = "连接测试通过"
    override val cloudSyncPullConfirmTitle = "从云端覆盖本地配置？"
    override val cloudSyncPullConfirmBody = "将使用云端快照替换当前设备上的订阅组、节点、分流规则及通用设置；本机端口、同步凭证与桌面端分应用列表不会互相覆盖。"
    override val cloudSyncWebDavSection = "WebDAV 服务器配置"
    override val cloudSyncWebDavUrlLabel = "WebDAV 目录地址"
    override val cloudSyncWebDavUserLabel = "用户名"
    override val cloudSyncWebDavPassLabel = "应用密码"
    override val cloudSyncSecuritySection = "安全与文件"
    override val cloudSyncPassphraseLabel = "端到端加密口令（可选）"
    override val cloudSyncPassphraseSet = "已启用 AES-256-GCM"
    override val cloudSyncPassphraseNotSet = "未设置（明文）"
    override val cloudSyncFileNameLabel = "云端备份文件名"
    override val cloudSyncScopeHint = "同步内容：订阅组、节点、分流规则、DNS 与外观设置。Android 分应用包名与桌面端分应用列表按平台隔离保存，本机端口与同步凭证仅保存在本地。"
    override val scanQrCode = "扫码导入"
    override val qrScannerTitle = "扫码导入"
    override val qrScannerHint = "将二维码放入框内自动识别，支持订阅链接、节点链接与配置"
    override val pickQrFromGallery = "从相册选择图片"
    override val qrDecodingImage = "正在识别图片二维码..."
    override val qrNoCodeFound = "未在所选图片中识别到二维码"
    override val qrNoValidNodes = "二维码中未识别到有效订阅或节点"
    override val qrCameraPermissionTitle = "需要相机权限"
    override val qrCameraPermissionBody = "授予相机权限以扫描二维码，或直接点击下方按钮从本机相册选择图片识别。"
    override val qrGrantCameraPermission = "授予相机权限"
    override val qrOpenSettings = "前往系统设置"
    override val qrFlashlight = "手电筒"
    override val deleteRuleConfirmHint = "删除后无法撤销"
    override val trafficStatsTitle = "流量统计"
    override val trafficSessionTitle = "本次会话"
    override val trafficTotalLabel = "总流量"
    override val trafficDownloadLabel = "下载"
    override val trafficUploadLabel = "上传"
    override val trafficProxySplitLabel = "代理流量"
    override val trafficDirectSplitLabel = "直连流量"
    override val trafficLiveThroughputTitle = "实时速率"
    override val trafficNodeHistoryTitle = "节点累计流量"
    override val trafficNodeHistoryEmpty = "暂无节点流量记录，连接后自动统计"
    override val trafficResetHistoryBtn = "清空记录"
    override val trafficResetConfirmTitle = "清空节点流量记录"
    override val trafficResetConfirmHint = "仅重置各节点的累计流量统计，不影响当前会话与代理配置"
    override val trafficResetDone = "已清空节点流量记录"
    override val trafficTopConnectionsTitle = "活跃流量排行"
    override val trafficViewAllConnections: (Int) -> String = { "查看全部连接 ($it)" }
    override val trafficRangeDay = "今日"
    override val trafficRangeWeek = "近 7 天"
    override val trafficRangeMonth = "近 30 天"
    override val trafficRankHeader = "排行"
    override val trafficTabApps = "应用"
    override val trafficTabDomains = "域名"
    override val trafficTabNodes = "节点"
    override val trafficNodeScopeHint = "仅代理"
    override val trafficOtherApps = "系统与其他"
    override val trafficAppEmpty = "暂无该时段的应用流量记录"
    override val trafficDomainEmpty = "暂无该时段的域名流量记录"
    override val trafficClearAllTitle = "清空流量统计"
    override val trafficClearAllHint = "将清空已保存的应用、域名与节点历史流量统计，不影响代理配置"
    override val trafficClearAllDone = "已清空流量统计记录"
    override val routingProfileLabel = "路由方案"
    override val routingProfileDefaultName = "默认"
    override val routingProfileFollowGlobal = "跟随全局"
    override val routingProfileManageTitle = "管理路由方案"
    override val routingProfileNewTitle = "新建路由方案"
    override val routingProfileEditTitle = "编辑路由方案"
    override val routingProfileDuplicate = "复制方案"
    override val routingProfileDefaultOutbound = "未命中兜底"
    override val routingProfileDeleteTitle = "删除路由方案"
    override val routingProfileDeleteHint = "将同时删除该方案下的所有规则，绑定此方案的订阅会恢复跟随全局"
    override val routingProfileRuleCount: (Int) -> String = { "$it 条规则" }
    override val subRoutingProfileLabel = "关联路由"
    override val ruleAppsSection = "应用分流"
    override val ruleSelectApps = "选择应用"
    override val ruleSelectedAppsCount: (Int) -> String = { "已选 $it 个应用" }
    override val ruleNoAppsSelected = "未选择"
    override val ruleManualPackagesLabel = "应用包名（可选手填）"
    override val ruleAppBypassWarning = "部分已选应用当前在分应用绕过列表中，不会进入路由规则"
    override val ruleRemoveFromBypass = "移出绕过"
    override val connRouteViaTitle = "快捷分流"
    override val connRouteByApp = "按应用"
    override val connRouteByDomain = "按域名"
    override val connRouteTargetLabel = "目标出站"
    override val connRouteAdded: (String) -> String = { "已添加分流规则：$it" }
    override val ruleSetsManagerTitle = "规则集管理"
    override val ruleSetsInstalledSection = "已安装规则集"
    override val ruleSetsCatalogSection = "常用规则集目录"
    override val ruleSetsAddCustom = "添加自定义"
    override val ruleSetsBundledTag = "内置"
    override val ruleSetsReadyTag = "已就绪"
    override val ruleSetsMissingTag = "未下载"
    override val ruleSetsDownloadBtn = "下载"
    override val ruleSetsDownloaded: (String) -> String = { "已下载规则集：$it" }
    override val ruleSetsDeleted: (String) -> String = { "已删除规则集：$it" }
    override val ruleSetsCustomTagLabel = "规则集标识 (Tag)"
    override val ruleSetsCustomNameLabel = "显示名称（可选）"
    override val ruleSetsCustomUrlLabel = "远程地址 (.srs / .json)"
    override val ruleSetsCustomFormatLabel = "格式"
    override val ruleSetsDeleteTitle = "删除规则集"
    override val ruleSetsDeleteHint = "删除后本机缓存文件将被移除，已引用该标识的规则将失效"
    override val localProxyDialogTitle = "本地代理"
    override val localProxyAddressLabel = "代理地址"
    override val localProxyCopyHttp = "复制 HTTP"
    override val localProxyCopySocks = "复制 SOCKS5"
    override val localProxySaved = "本地代理设置已更新"
    override val shortcutStartProxy = "开启代理"
    override val shortcutStopProxy = "停止代理"
    override val shortcutProxyStarted = "已开启代理"
    override val shortcutProxyStopped = "已停止代理"
    override val shortcutScanQr = "扫码导入"
    override val shortcutConnections = "活跃连接"
    override val autoCheckUpdateTitle = "自动检查更新"
    override val updatePromptTitle = "发现新版本"
    override val updatePromptReadyTitle = "新版本已下载就绪"
    override val updatePromptLater = "稍后提醒"
    override val updatePromptSkip = "忽略此版本"
    override val updatePromptAction = "立即更新"
    override val updatePromptInstallAction = "立即安装"
    override val updatePromptNoNotes = "包含常规稳定性与体验优化，点击查看完整更新日志。"
    override val dashboardStyleTitle = "主页样式"
    override val dashboardStyleClassic = "经典卡片"
    override val dashboardStyleLandmark = "地标全景"
    override val dashboardStyleFocus = "沉浸聚光"
    override val dashboardStyleCompact = "极简列表"
    override val tapToConnect = "轻触连接"
    override val tapToDisconnect = "轻触断开"
    override val connectionsLiveLabel = "实时活跃"
    override val connectionsIdleLabel = "当前空闲"
    override val toolsTodayTrafficSub = "今日流量"
    override val toolsRuleSetsTitle = "规则集"
    override val toolsRuleSetsCount: (Int) -> String = { "$it 项" }
    override val toolsUpdatesTitle = "软件与内核更新"
    override val toolsRoutingSection = "路由与分流"
    override val toolsServicesSection = "网络服务"
    override val toolsSystemSection = "系统与数据"
    override val dashboardActionConnect = "连接"
    override val dashboardActionDisconnect = "断开"
    override val dashboardDurationLabel = "连接时长"
    override val dashboardIntakeLabel = "接入模式"
    override val dashboardProtocolLabel = "协议"
    override val dashboardNodeRowLabel = "节点"
    override val dashboardEgressRowLabel = "出口"
    override val dashboardModeRowLabel = "模式"
    override val trafficFilterProxy = "统计代理流量"
    override val trafficFilterDirect = "统计直连流量"
    override val trafficFilterMinTitle = "隐藏小流量"
    override val trafficFilterUnlimited = "不限"
    override val trafficFilterCustomValue = "自定义阈值"
    override val showSystemApps = "显示系统应用"
    override val tailscaleTitle = "Tailscale"
    override val tailscaleTabStatus = "状态与设备"
    override val tailscaleTabSettings = "设置"
    override val tailscaleOff = "未开启"
    override val tailscaleIdle = "启动后连接"
    override val tailscaleConnecting = "连接中"
    override val tailscaleNeedsLogin = "需要登录"
    override val tailscaleNeedsApproval = "等待批准"
    override val tailscaleConnected = "已连接"
    override val tailscaleFailed = "连接失败"
    override val tailscaleEnableBtn = "启用 Tailscale"
    override val tailscaleEnableLabel = "启用 Tailscale"
    override val tailscaleEnableHint = "启用后可直连同一 Tailnet 内的设备，支持 MagicDNS、子网路由与出口节点。"
    override val tailscaleStartHint = "启动核心代理服务后，Tailscale 会自动连接。"
    override val tailscaleConnectingDesc = "正在向控制服务器获取网络信息。"
    override val tailscaleSignInTitle = "需要登录 Tailscale"
    override val tailscaleSignInDesc = "在浏览器中完成授权后，本机将自动加入网络。"
    override val tailscaleOpenBrowserLogin = "使用浏览器登录"
    override val tailscaleCopyLoginLink = "复制登录链接"
    override val tailscaleApprovalTitle = "等待管理员批准"
    override val tailscaleApprovalDesc = "已完成登录，管理员批准此设备后将自动连接。"
    override val tailscaleFailedHint = "请检查网络连接、前置代理或控制服务器地址。"
    override val tailscaleTunOffNote = "仅代理模式下，只有经由本地代理的应用可访问 Tailscale 网络。"
    override val tailscaleSubnetBypassNote = "开启「绕过局域网」时，10.0.0.0/8 和 192.168.0.0/16 内的子网路由不经过 VPN。"
    override val tailscaleExitNodeLabel = "出口节点"
    override val tailscaleExitNodeNone = "不使用"
    override val tailscaleExitNodeNoneAvailable = "无可用出口设备"
    override val tailscaleExitNodeNote = "出口节点用于路由规则中指向 Tailscale 的流量。"
    override val tailscaleSavedExitLabel: (String) -> String = { "已保存的出口节点：$it" }
    override val tailscaleCurrentExitBadge = "当前出口"
    override val tailscaleExitOptionBadge = "可作出口"
    override val tailscaleThisDevice = "本机"
    override val tailscaleDeviceName = "设备名称"
    override val tailscaleMagicDnsLabel = "MagicDNS 域名"
    override val tailscaleOnlineSection: (Int) -> String = { "在线设备 ($it)" }
    override val tailscaleOfflineSection: (Int) -> String = { "离线设备 ($it)" }
    override val tailscaleNoPeers = "当前网络暂无其他设备"
    override val tailscaleSearchPeersHint = "搜索设备名、IP 或系统…"
    override val tailscaleNoMatchingPeers = "未找到匹配的设备"
    override val tailscaleShowMorePeers: (Int) -> String = { "显示更多（剩余 $it 台）" }
    override val tailscaleCollapsePeers = "收起"
    override val tailscalePeerOsLabel = "系统"
    override val tailscalePeerLastSeenLabel = "上次在线"
    override val tailscalePeerKeyExpiryLabel = "密钥过期"
    override val tailscalePingBtn = "延迟测试"
    override val tailscalePinging = "测试中…"
    override val tailscalePingDirect: (Int) -> String = { "直连 $it ms" }
    override val tailscalePingRelayed: (String, Int) -> String = { via, ms ->
        if (via.isNotBlank()) "经 $via 中继 $ms ms" else "中继 $ms ms"
    }
    override val tailscaleDetourSection = "前置代理"
    override val tailscaleDetourDirect = "直连"
    override val tailscaleDetourProxy = "跟随当前代理"
    override val tailscaleDetourNote = "仅影响 Tailscale 控制面与 DERP 中继通信；受限网络建议选择「跟随当前代理」。"
    override val tailscaleHostnameLabel = "设备主机名"
    override val tailscaleHostnameHint = "留空则自动使用本机设备型号"
    override val tailscaleEphemeralLabel = "临时设备"
    override val tailscaleRoutingSection = "路由"
    override val tailscaleAcceptRoutesLabel = "接受子网路由"
    override val tailscaleExitLanLabel = "出口允许局域网"
    override val tailscaleSignInSection = "登录与服务器"
    override val tailscaleControlUrlLabel = "控制服务器"
    override val tailscaleControlUrlHint = "留空使用 Tailscale 官方服务器，或填写自建 Headscale 地址"
    override val tailscaleControlUrlInvalid = "控制服务器地址必须为有效的 http:// 或 https:// 链接"
    override val tailscaleAuthKeyLabel = "认证密钥"
    override val tailscaleAuthKeyHint = "可选，仅保存在本机且不参与云同步与系统备份；留空时使用浏览器登录"
    override val tailscaleSettingsSaved = "Tailscale 设置已保存"
    override val tailscaleSignOutBtn = "退出登录"
    override val tailscaleSignOutTitle = "退出 Tailscale 登录？"
    override val tailscaleSignOutHint = "退出后本机将离开当前 Tailnet，并清除本机认证密钥，需重新登录才能连接。"
    override val tailscaleSignOutDone = "已退出 Tailscale 登录"
    override val tailscaleOutboundLabel = "Tailscale"
    override val tailscaleNetworkSection = "网络"
    override val tailscaleAdvancedSection = "设备与服务器"
    override val tailscaleAutoValue = "自动"
    override val tailscaleOfficialServer = "官方默认"
    override val tailscaleConfiguredValue = "已配置"
    override val tailscaleNotSetValue = "未设置"
    override val tailscaleNotLoadedInConfig = "当前配置未加载"
    override val tailscaleNotLoadedDesc = "当前运行配置（如完整自定义 JSON）未包含 Tailscale 端点。"
    override val tailscaleUseBrowserLogin = "改用浏览器登录"
    override val tailscaleRetryLogin = "重新获取链接"
    override val tailscaleSwitchToProxyDetour = "切换代理前置"
    override val tailscaleAuthKeyWaitingHint = "认证密钥未生效，可能已过期或控制服务器不可达"
    override val tailscaleFetchingAuthUrlHint = "正在向控制服务器获取登录链接…"
    override val tailscaleDirectDetourHint = "当前为直连，若持续等待可将前置代理切换为「跟随当前代理」"
    override val tailscaleResetLoginBtn = "重置登录状态"
    override val syncModulesSection = "同步模块"
    override val syncDetailsSection = "同步详情"
    override val syncModSubscriptions = "订阅与代理节点"
    override val syncModPolicyGroups = "策略组"
    override val syncModRouting = "分流方案与规则"
    override val syncModCustomRuleSets = "自定义规则集"
    override val syncModProxyNetwork = "核心与 DNS 参数"
    override val syncModPerApp = "分应用名单"
    override val syncModAppearance = "外观与界面偏好"
    override val syncBadgeChanged = "有变更"
    override val syncBadgeSynced = "已一致"
    override val syncBadgeIncompatible = "跨平台隔离"
    override val syncBadgeAbsent = "云端未含"
    override val syncSelectAll = "全选"
    override val syncTestConnection = "测试连接"
    override val syncConnectionOk = "WebDAV 连接正常"
    override val tunSettingsTitle = "TUN 设置"
    override val tunIpv6Title = "TUN IPv6"
    override val tunRoutingSection = "路由"
    override val tunBypassPrivateTitle = "绕过私有网段"
    override val tunPrivateCidrsTitle = "私有网段"
    override val tunPrivateCidrsEmpty = "未设置"
    override val tunAllowBypassVpnTitle = "允许绕过 VPN"
    override val tunAddressSection = "TUN 地址"
    override val tunInet4Title = "TUN IPv4 网段"
    override val tunInet6Title = "TUN IPv6 网段"
    override val tunMtuInvalid = "MTU 需为 1280 到 9000 之间的整数"
    override val tunCidrInvalid = "包含无效网段，请使用逗号分隔的标准 CIDR（如 10.0.0.0/8）"
    override val tunInet4Invalid = "请输入有效的 IPv4 网段（前缀 /8 到 /30，不能为网络或广播地址）"
    override val tunInet6Invalid = "请输入有效的 IPv6 网段（前缀 /64 到 /126）"
    override val tunResetDefaultsTitle = "恢复默认 TUN 配置"
    override val tunResetDefaultsHint = "将恢复默认 MTU、协议栈、私有网段与 TUN 地址。"
    override val tunResetDefaultsConfirm = "恢复默认"
    override val tunDefaultsRestored = "已恢复默认 TUN 配置"
    override val routingReorderTitle = "调整顺序"
    override val routingReorderDone = "完成"
    override val routingReorderHint = "拖动右侧手柄调整规则匹配优先级"
}

object StringsZhTw : HacBoxStrings {
    override val mcp = McpStrings(
        title = "MCP 服務",
        off = "已關閉",
        ready = "已就緒",
        waiting = "等待 Tailscale 登入及 HTTPS",
        httpsNeeded = "請在 Tailscale 主控台開啟 HTTPS",
        idle = "啟動核心後生效",
        failed = "未能套用，請檢查連接埠和權限",
        active = "使用中請求",
        requests = "累計請求",
        loopback = "本機 HTTP",
        tailnet = "Tailscale 私人 HTTPS",
        publicHttps = "Funnel 公開 HTTPS",
        warning = "這會在公網開放控制入口。持有位址和權杖的人將取得所選權限，建議維持唯讀。",
        prerequisite = "請先連線 Tailscale 並為此裝置開啟 HTTPS 和 Funnel 權限。",
        enable = "確認啟用",
        port = "連接埠",
        permission = "基本權限",
        reader = "唯讀",
        control = "代理控制",
        admin = "進階管理",
        lease = "允許控制 15 分鐘",
        leaseHour = "允許控制 1 小時",
        revoke = "立即收回寫入權限",
        allowStop = "允許遠端停止 VPN",
        notify = "寫入時通知",
        client = "用戶端接入",
        transport = "連線方式",
        copyUrl = "複製 MCP 位址",
        copyToken = "複製 Bearer 權杖",
        copyConfig = "複製用戶端 JSON",
        help = "支援 Streamable HTTP 的用戶端填入 MCP 位址並使用 Bearer 權杖驗證。",
        rotateToken = "輪替權杖",
        rotatePath = "輪替 Funnel 路徑",
        confirmRotate = "舊值將立即失效，請更新已連線的用戶端。",
        rotate = "輪替",
        audit = "操作稽核",
        snapshots = "設定快照",
        restore = "還原",
        confirmRestore = "將還原此操作之前的設定。執行中的核心可能會重新載入。",
        empty = "尚無紀錄",
        success = "已完成",
        rejected = "已拒絕",
        failure = "操作未完成",
        transportsSection = "傳輸方式",
        permissionsSection = "權限與安全",
        securitySection = "稽核與憑證",
        tempLeaseLabel = "臨時寫入權限",
        tempLeaseOff = "關閉",
        tempLease15m = "15 分鐘",
        tempLease60m = "1 小時",
        statusRunning = { n -> if (n > 0) "執行中  $n 使用中請求" else "執行中" },
        statusReady = "已開啟",
        auditSearchHint = "搜尋操作或權限…",
        auditFilterAll = "全部",
        auditClearTitle = "清除稽核紀錄？",
        auditClearHint = "將清除歷史操作日誌，不會刪除設定還原快照。",
        auditClearDone = "已清除稽核紀錄",
        auditRetentionHint = "自動保留最近 500 筆紀錄",
        loadMoreRemaining = { n -> "載入更多（剩餘 $n 筆）" },
        showAllCount = { n -> "展開全部（共 $n 筆）" },
        collapseLabel = "收合",
    )
    override val tabDashboard = "儀表板"
    override val tabProxies = "代理"
    override val tabProfiles = "設定檔"
    override val tabTools = "工具"
    override val save = "儲存"
    override val cancel = "取消"
    override val close = "關閉"
    override val delete = "刪除"
    override val edit = "編輯"
    override val copy = "複製"
    override val clear = "清除"
    override val search = "搜尋"
    override val back = "返回"
    override val timeout = "逾時"
    override val never = "從未"
    override val copiedToClipboard = "已複製到剪貼簿"
    override val clipboardEmpty = "剪貼簿為空"
    override val vpnPermissionDenied = "未授予 VPN 權限"
    override val modeRule = "規則"
    override val modeGlobal = "全域"
    override val modeDirect = "直連"
    override val serviceVpn = "VPN (TUN)"
    override val serviceProxyOnly = "僅本機代理"
    override val themeSystem = "跟隨系統"
    override val themeLight = "淺色"
    override val themeDark = "深色"
    override val langSystem = "跟隨系統"
    override val statusConnected = "已連線"
    override val statusConnecting = "正在連線…"
    override val statusStopping = "正在中斷…"
    override val statusStandby = "未連線"
    override val tapToStartTunnel = "點擊右側按鈕啟動通道"
    override val networkSpeed = "即時速率"
    override val outboundMode = "出站模式"
    override val currentOutbound = "目前出站"
    override val noNodeSelectedHint = "尚未選擇節點，點擊前往匯入或新增"
    override val sessionTraffic = "本次流量"
    override val connections = "活躍連線"
    override val tapToInspect = "點擊檢視詳情"
    override val coreMemory = "核心記憶體"
    override val goroutinesSuffix = "協程"
    override val localProxy = "本機代理"
    override val lanExposed = "允許區域網路"
    override val localOnly = "僅本機 127.0.0.1"
    override val proxiesTitle = "代理"
    override val nodesCount: (Int) -> String = { "$it 個節點" }
    override val filterNodesPlaceholder = "搜尋節點…"
    override val noNodesYet = "尚無節點"
    override val noNodesHint = "在設定檔頁匯入訂閱或新增節點"
    override val importFromClipboard = "從剪貼簿匯入"
    override val importLocalFile = "從本機檔案匯入"
    override val importFileToGroup = "從檔案匯入"
    override val exportTxtFile = "匯出為 TXT"
    override val exportYamlFile = "匯出為 YAML"
    override val importMenuTitle = "匯入"
    override val exportMenuTitle = "匯出"
    override val documentPickerUnavailable = "找不到檔案選擇器"
    override val groupFileTooLarge = "檔案大小不得超過 16 MiB"
    override val groupFileInvalid = "請選擇非空白的 UTF-8 文字檔"
    override val groupFileDependency = "無法解析節點或策略群組參照，請檢查相依性或將完整設定匯入新群組"
    override val groupImportFailed = "匯入失敗，請檢查檔案內容與目標群組"
    override val groupExportFailed = "匯出失敗，請檢查群組與儲存位置"
    override val groupYamlUnsupportedRule = "此設定包含無法匯出為 YAML 的路由條件"
    override val groupFileImported: (Int, Int, Int) -> String = { nodes, groups, rules ->
        "已匯入 $nodes 個節點、$groups 個策略群組、$rules 條規則"
    }
    override val groupFileExported: (Int, Int) -> String = { exported, skipped ->
        "已匯出 $exported 個節點，略過 $skipped 個"
    }
    override val sortMenuTitle = "排序方式"
    override val nodeManageMenuTitle = "節點管理"
    override val sortByLatency = "依延遲排序"
    override val sortByName = "依名稱排序"
    override val defaultOrder = "預設排序"
    override val exportAllNodes = "匯出本組節點"
    override val exportedAllNodes: (Int, Int) -> String = { exported, skipped ->
        if (skipped > 0) "已匯出 $exported 個節點到剪貼簿（略過 $skipped 個不支援匯出）"
        else "已匯出 $exported 個節點到剪貼簿"
    }
    override val exportNoNodes = "目前群組沒有可匯出的節點"
    override val deduplicateNodes = "刪除重複節點"
    override val deduplicatedNodes: (Int) -> String = { n ->
        if (n > 0) "已刪除 $n 個重複節點" else "沒有重複節點"
    }
    override val clearTestResults = "清除測速結果"
    override val deleteTimedOutNodes = "刪除逾時節點"
    override val testLatency = "延遲測試"
    override val editProfile = "編輯"
    override val copyShareLink = "複製連結"
    override val importedNodes: (Int) -> String = { "已匯入 $it 個節點" }
    override val noValidNodesInClipboard = "剪貼簿中未找到有效節點"
    override val profilesTitle = "設定檔"
    override val profilesSubtitle = ""
    override val clipboardBtn = "剪貼簿"
    override val subscriptionTag = "訂閱"
    override val localGroupTag = "本機"
    override val updatedPrefix = "更新於 "
    override val expirePrefix = "到期 "
    override val addSubscriptionTitle = "從 URL 新增"
    override val newLocalGroupTitle = "新增群組"
    override val subscriptionTab = "訂閱連結"
    override val localGroupTab = "本機群組"
    override val nameLabel = "名稱"
    override val subUrlLabel = "訂閱連結"
    override val fetchAndAdd = "新增"
    override val createBtn = "建立"
    override val groupCreated = "群組已建立"
    override val manageProfiles = "管理設定檔"
    override val manageAndSortTitle = "管理與排序"
    override val selectAll = "全選"
    override val selectedCountLabel: (Int) -> String = { "已選 $it 項" }
    override val done = "完成"
    override val rename = "重新命名"
    override val editSubscriptionTitle = "編輯訂閱"
    override val editGroupTitle = "編輯群組"
    override val autoUpdateTitle = "自動更新"
    override val autoUpdateIntervalLabel = "更新間隔（小時）"
    override val autoUpdateIntervalHint = "輸入 1 ~ 720 小時"
    override val autoUpdateBadge: (Int) -> String = { h ->
        if (h % 24 == 0 && h >= 24) "每${h / 24}天自動更新" else "每${h}h自動更新"
    }
    override val customUserAgentLabel = "自訂 User-Agent"
    override val defaultUaPlaceholder = "留空使用預設 UA（相容 Clash / NekoBox）"
    override val defaultOption = "預設"
    override val groupSavedMsg = "已儲存設定檔資訊"
    override val updateSubscription = "更新訂閱"
    override val copySubLink = "複製訂閱連結"
    override val usedLabel = "已用 "
    override val remainingLabel = "剩餘 "
    override val unlimitedTraffic = "不限流量"
    override val activeProfileBadge = "目前"
    override val neverExpire = "長期有效"
    override val deleteSelected: (Int) -> String = { "刪除 ($it)" }
    override val noProfilesYet = "尚無設定檔"
    override val noProfilesHint = "點擊右上角 + 新增訂閱連結或匯入節點"
    override val accentColorNames = listOf("經典藍", "幻紫", "玫紅", "珊瑚紅", "暖橙", "琥珀黃", "翡翠綠", "石墨灰")
    override val followSystemColor = "跟隨系統"
    override val standardDark = "標準深色"
    override val pureBlackOption = "純黑深色"
    override val subscriptionAdded: (Int) -> String = { "已新增（$it 個節點）" }
    override val subscriptionAddedNamed: (String, Int) -> String = { name, n -> "已匯入訂閱「$name」（$n 個節點）" }
    override val importingSubscription = "正在從剪貼簿匯入訂閱…"
    override val importingScannedSubscription = "正在匯入掃碼訂閱…"
    override val subscriptionUpdated: (String, Int) -> String = { name, n -> "已更新 $name（$n 個節點）" }
    override val subscriptionFailed: (String) -> String = { "更新失敗：$it" }
    override val toolsTitle = "工具"
    override val toolsSubtitle = ""
    override val activeConnectionsTitle = "連線"
    override val activeConnectionsSub: (Int) -> String = { "$it" }
    override val coreLogsTitle = "日誌"
    override val coreLogsSub: (Int) -> String = { "$it" }
    override val singBoxDashboardTitle = "sing-box 儀表板"
    override val sbDashRunningTag = "已連線"
    override val sbDashDegradedTag = "未生效"
    override val sbDashStoppedTag = "未啟動"
    override val sbDashOffTitle = "sing-box 儀表板未啟用"
    override val sbDashOffDesc = "前往設定開啟 sing-box API 與內嵌儀表板，即可查看即時流量、連線與日誌。"
    override val sbDashStoppedTitle = "核心未執行"
    override val sbDashStoppedDesc = "啟動代理連線後，即可自動連線本機 sing-box 儀表板。"
    override val sbDashMissingTitle = "找不到儀表板資源"
    override val sbDashMissingDesc = "目前安裝包未內建儀表板靜態檔，或本機解包資源不完整。"
    override val sbDashInactiveTitle = "sing-box API 未生效"
    override val sbDashInactiveDesc = "目前核心未在設定連接埠上提供本機 sing-box 儀表板，為保護存取金鑰已暫停自動連線。"
    override val sbDashTimeoutDesc = "儀表板頁面未完成初始化，可能缺少靜態腳本資源，請重試或重新安裝應用程式。"
    override val sbDashNoWebViewDesc = "系統未安裝或已停用 Android System WebView。"
    override val sbDashOldWebViewTitle = "WebView 版本較舊"
    override val sbDashOldWebViewDesc: (Int, Int) -> String = { minVer, curVer ->
        "儀表板建議 Chromium $minVer 及以上（目前 $curVer），舊版可能導致排版異常。"
    }
    override val sbDashUpdateWebView = "更新 WebView"
    override val sbDashOpenAnyway = "仍然開啟"
    override val sbDashLoading = "正在連線 sing-box 儀表板…"
    override val sbDashRetry = "重試"
    override val sbDashOpenSettings = "前往設定"
    override val sbDashConnect = "啟動連線"
    override val sbDashReload = "重新整理"
    override val sbDashHttpError: (Int) -> String = { "載入失敗（HTTP $it）" }
    override val sbDashUnreachable: (Int, String) -> String = { port, detail ->
        "無法連線 127.0.0.1:$port：$detail"
    }
    override val routingRulesTitle = "路由"
    override val routingRulesSub: (Int, String) -> String = { count, _ -> "$count" }
    override val perAppProxyTitle = "分應用程式代理"
    override val perAppDisabledSub = "關閉"
    override val perAppBypassSub: (Int) -> String = { "略過 $it" }
    override val perAppAllowSub: (Int) -> String = { "僅代理 $it" }
    override val settingsAppearanceTitle = "設定"
    override val settingsAppearanceSub = ""
    override val appVersionTitle = "軟體版本"
    override val coreRuntimeTitle = "代理核心"
    override val connectionsWithCount: (Int) -> String = { "活躍連線 ($it)" }
    override val filterConnectionsPlaceholder = "依網域、套件名稱或出站篩選…"
    override val noActiveConnections = "目前無活躍連線"
    override val rulePrefix = "規則："
    override val coreLogsPageTitle = "核心日誌"
    override val levelAll = "全部"
    override val noLogOutput = "尚無核心日誌輸出"
    override val routingRulesPageTitle = "路由"
    override val unnamedRule = "未命名規則"
    override val noMatchCriteria = "尚無符合條件"
    override val newRoutingRule = "新增路由規則"
    override val editRoutingRule = "編輯路由規則"
    override val ruleNameLabel = "規則名稱"
    override val domainSuffixesLabel = "網域後綴（逗號分隔）"
    override val exactDomainsLabel = "完整網域"
    override val domainKeywordsLabel = "網域關鍵字"
    override val ipCidrsLabel = "IP CIDR（如 10.0.0.0/8）"
    override val ruleSetsLabel = "規則集標籤（如 geosite-cn, geoip-cn）"
    override val portsLabel = "目標連接埠（如 443, 80）"
    override val networkAny = "全部"
    override val outboundDirectLabel = "直連"
    override val outboundProxyLabel = "代理"
    override val outboundBlockLabel = "封鎖"
    override val updateRuleSets = "更新規則集"
    override val updatingRuleSets = "正在更新規則集…"
    override val ruleSetsUpdated: (Int) -> String = { "已更新 $it 個規則集" }
    override val ruleSetsUpdateFailed: (String) -> String = { "規則集更新失敗：$it" }
    override val routingOrderChanged = "規則清單已變更，請重新排序"
    override val nodeOverrideInUse: (Long) -> String = { "設定覆寫仍引用節點 #$it，請先移除引用" }
    override val nodeListChanged = "節點清單已更新，請重新選擇"
    override val stopBeforeLastNode = "請先停止代理，再刪除最後一個節點"
    override val nodeRetestPending = "正在重新測速，請等待完成後再清理逾時節點"
    override val probeStoreFailed: (String) -> String = { "無法儲存測速結果（$it），請重試" }
    override val probeTaskFailed: (String) -> String = { "節點測速失敗（$it），請重試" }
    override val resetDefaultRules = "恢復預設規則"
    override val defaultRulesRestored = "已恢復預設路由規則"
    override val deleteRuleConfirmTitle = "刪除路由規則"
    override val deleteRuleConfirmDesc: (String) -> String = { "確定要刪除「$it」嗎？刪除後無法復原。" }
    override val presetPrivateTitle = "區域網路與私有網路直連"
    override val presetBlockAdsTitle = "封鎖常見廣告與追蹤"
    override val presetBlockQuicTitle = "封鎖 QUIC (UDP 443)"
    override val presetTelegramTitle = "Telegram 代理"
    override val presetAiTitle = "AI 服務（ChatGPT / Claude / Gemini）"
    override val presetCnDomainsTitle = "中國大陸網域直連（含抖音/小紅書等）"
    override val presetNonCnDomainsTitle = "海外網域走代理"
    override val presetCnIpsTitle = "中國大陸 IP 直連"
    override val perAppPageTitle = "分應用程式代理"
    override val enablePerAppRouting = "啟用分應用程式代理"
    override val appsSelectedCount: (Int) -> String = { "已選擇 $it 個應用程式" }
    override val bypassSelected = "略過已選應用"
    override val proxySelectedOnly = "僅代理已選應用"
    override val systemApps = "系統應用"
    override val searchAppsPlaceholder = "搜尋已安裝應用名稱或套件名稱…"
    override val appListPermTitle = "需要「讀取應用程式清單」權限"
    override val appListPermDesc = "系統目前限制了讀取已安裝應用程式清單，導致無法顯示第三方應用。請授予「讀取應用程式清單」權限，或在系統應用權限設定中開啟後返回。"
    override val appListPermRequestBtn = "重新請求權限"
    override val appListPermSettingsBtn = "前往系統設定"
    override val appListPermLaterBtn = "稍後"
    override val newNodeTitle = "新增節點"
    override val editNodeTitle = "編輯節點"
    override val remarkLabel = "節點備註 / 名稱"
    override val protocolLabel = "代理協定"
    override val serverAddressLabel = "伺服器位址"
    override val portLabel = "連接埠"
    override val protocolCredentialsTitle = "協定驗證參數"
    override val transportTitle = "傳輸層設定"
    override val transportTypeLabel = "傳輸協定"
    override val tlsRealityTitle = "TLS 與 REALITY"
    override val enableTls = "啟用 TLS"
    override val allowInsecureCert = "允許不安全憑證"
    override val enableReality = "啟用 REALITY"
    override val fullSingBoxJsonLabel = "完整 sing-box v1.14+ JSON 設定"
    override val configPreviewTitle = "sing-box v1.14.6 設定驗證"
    override val validSingBoxConfig = "設定有效，已通過 sing-box v1.14.6 核心驗證！"
    override val configErrorPrefix = "驗證錯誤："
    override val settingsTitle = "設定"
    override val appearanceSection = "外觀與語言"
    override val languageLabel = "應用程式語言"
    override val navBarHapticsTitle = "底欄震動回饋"
    override val ignoreBatteryOptimizationTitle = "忽略電池最佳化"
    override val ignoreBatteryOptimizationSub = "減少系統在熄屏期間對背景網路的限制，提高代理連線穩定性，可能增加耗電量"
    override val batteryOptimizationEnabled = "已開啟"
    override val batteryOptimizationDisabled = "未開啟"
    override val batterySettingsUnavailable = "無法開啟系統設定，請在應用程式資訊中手動調整電池限制。"
    override val proxyFloatingTestFabTitle = "代理頁懸浮測速按鈕"
    override val dynamicColorTitle = "Material You 動態取色"
    override val dynamicColorSub = "跟隨系統桌布產生色板（關閉則使用 FlClash 純白風格）"
    override val pureBlackTitle = "純黑深色模式"
    override val pureBlackSub = "深色主題下使用 OLED 純黑背景"
    override val themeAccentLabel = "主題強調色"
    override val coreTunnelSection = "核心與通道"
    override val inboundSection = "入站設定"
    override val routeSection = "路由設定"
    override val dnsSection = "DNS 設定"
    override val urlTestSection = "延遲測速"
    override val serviceModeLabelTitle = "服務模式"
    override val mixedProxyPort = "Mixed 混合連接埠"
    override val controllerTitle = "外部控制"
    override val controllerAddress = "監聽位址"
    override val controllerHost = "監聽位址"
    override val controllerPort = "控制連接埠"
    override val controllerPanel = "面板網址"
    override val controllerNativePanel = "內嵌儀表板"
    override val controllerOpen = "開啟"
    override val controllerSaveAndOpen = "儲存並開啟"
    override val controllerSaveAndCopy = "儲存並複製"
    override val controllerSavedPendingStart = "已儲存，啟動核心後生效"
    override val controllerSecret = "存取金鑰"
    override val controllerGenerate = "隨機產生"
    override val controllerShow = "顯示"
    override val controllerHide = "隱藏"
    override val controllerCopy = "複製"
    override val controllerCopyAddress = "複製位址"
    override val controllerCopyLocalAddress = "複製本機位址"
    override val controllerEmpty = "未設定"
    override val controllerNone = "不使用"
    override val controllerOpenError = "無法開啟面板"
    override val controllerHostError = "請輸入有效的 IPv4、IPv6 位址或 localhost"
    override val controllerHostUnavailable = "該位址不屬於本機網路卡，無法監聽"
    override val controllerNonLoopbackHint = "該位址允許其他裝置存取控制介面，請妥善保管金鑰。"
    override val controllerPortError = "請輸入 1024 至 65535 之間的連接埠"
    override val controllerConflict = "兩個 API 和混合連接埠需使用不同連接埠"
    override val controllerBusy = "連接埠無法使用，請更換連接埠"
    override val controllerUrlError = "請輸入 HTTPS 網址或本機 HTTP 網址"
    override val controllerSameUrl = "請填入面板網址，不能使用控制連接埠"
    override val controllerSecretError = "請輸入 8 至 128 個可見英文字元、數字或符號，不含空白"
    override val appendHttpProxyTitle = "附加 HTTP 代理至 VPN"
    override val strictRouteTitle = "嚴格路由 (Strict Route)"
    override val tunMtuLabel = "TUN 介面 MTU"
    override val tunStackLabel = "TUN 協定堆疊"
    override val allowLanTitle = "允許來自區域網路的連線"
    override val allowLanSub = "將 Mixed 代理監聽於 0.0.0.0"
    override val enableIpv6Title = "啟用 IPv6 路由"
    override val enableIpv6Sub = "透過 TUN 轉送 IPv6 並啟用雙堆疊解析"
    override val ipv6ModeLabel = "IPv6 路由模式"
    override val ipv6Disable = "停用"
    override val ipv6Enable = "啟用"
    override val ipv6Prefer = "優先 IPv6"
    override val ipv6Only = "僅 IPv6"
    override val trafficSniffTitle = "流量探測 (Sniff)"
    override val trafficSniffSub = "嗅探 TLS/HTTP 網域以提升分流準確度"
    override val resolveDestinationTitle = "解析目標位址"
    override val bypassLanTitle = "略過區域網路"
    override val bypassLanSub = "內部網段與本機位址預設直連"
    override val bypassLanInCoreTitle = "在核心中略過區域網路"
    override val ruleSetSourceLabel = "規則集下載來源"
    override val ruleSetSourceJsDelivr = "jsDelivr CDN 優先"
    override val ruleSetSourceGithub = "GitHub 直連優先"
    override val dnsUrlTestSection = "DNS 與延遲測速"
    override val remoteDnsLabel = "遠端 DNS"
    override val remoteDnsStrategyLabel = "遠端網域策略"
    override val directDnsLabel = "直連 DNS"
    override val directDnsStrategyLabel = "直連網域策略"
    override val localDnsSuffixesLabel = "本機實體 DNS 網域後綴"
    override val localDnsSuffixesPlaceholder = "如 corp.local, internal.example（逗號或換行分隔）"
    override val localDnsSuffixesNotSet = "未設定"
    override val serverDomainStrategyLabel = "伺服器網域策略"
    override val enableDnsRoutingTitle = "啟用 DNS 路由"
    override val enableFakeDnsTitle = "啟用 FakeDNS (FakeIP)"
    override val strategyAuto = "自動"
    override val strategyPreferIpv4 = "優先 IPv4"
    override val strategyPreferIpv6 = "優先 IPv6"
    override val strategyIpv4Only = "僅 IPv4"
    override val strategyIpv6Only = "僅 IPv6"
    override val urlTestEndpointLabel = "測速目標 URL"
    override val testConcurrencyLabel = "批次測速併發數"
    override val workersSuffix: (Int) -> String = { "$it 併發" }
    override val aboutSection = "關於 HacBox"
    override val aboutSubtitle = "純原生 Android 用戶端（Kotlin + Jetpack Compose + sing-box）"
    override val updateCenterTitle = "軟體與核心更新"
    override val checkUpdatesShort = "檢查更新"
    override val updateTabApp = "軟體更新"
    override val updateTabCore = "核心與規則"
    override val checkNowBtn = "檢查更新"
    override val checkingUpdates = "正在檢查更新…"
    override val upToDateTitle = "已是最新版本"
    override val newVersionAvailable: (String) -> String = { "發現新版本 v$it" }
    override val currentVersionLabel = "目前版本"
    override val latestVersionLabel = "最新版本"
    override val packageSizeLabel = "安裝包大小"
    override val releaseNotesLabel = "更新說明"
    override val downloadAndInstallBtn = "下載更新"
    override val installDownloadedBtn = "重新啟動並安裝"
    override val downloadingUpdate = "正在下載更新…"
    override val downloadCancelled = "已取消下載"
    override val updatePause = "暫停下載"
    override val updateResume = "繼續下載"
    override val updatePaused = "下載已暫停"
    override val updateReady = "更新已就緒"
    override val updateVerifying = "正在驗證安裝包"
    override val updateRetry = "下載中斷，點擊繼續"
    override val updateViaProxy = "代理"
    override val updateViaDirect = "直連"
    override val updateNeverChecked = "尚未檢查更新"
    override val updateLastChecked = "上次檢查"
    override val updateTestDownload = "測試下載流程（Debug）"
    override val updateTestReady = "下載驗證完成"
    override val installPermissionHint = "請在系統設定中允許 HacBox 安裝未知來源應用程式後返回點擊「重新啟動並安裝」"
    override val sha256Verified = "SHA-256 校驗通過"
    override val openGithubReleases = "檢視 GitHub Releases"
    override val coreUpdateCardTitle = "sing-box 核心"
    override val ruleSetHotUpdateTitle = "規則集熱更新"
    override val updateRuleSetsNowBtn = "立即更新規則集"
    override val directModeLockedHint = "目前為直連模式，請先切回規則或全域模式後再切換出站"
    override val egressDetecting = "正在偵測出口 IP…"
    override val egressTapToRetry = "出口偵測失敗，點此重試"
    override val ipTypeResidential = "住宅"
    override val ipTypeBusiness = "商寬"
    override val ipTypeEducation = "教育"
    override val ipTypeDatacenter = "機房"
    override val ipQualityPrefix = "品質 "
    override val ipQualityExcellent = "極佳"
    override val ipQualityGood = "優"
    override val ipQualityFair = "良"
    override val ipQualityRisk = "風險"
    override val orgLabel = "組織"
    override val egressLocationLabel = "地區"
    override val egressSourceLabel = "來源"
    override val egressFullIpLabel = "完整 IP"
    override val cloudSyncTitle = "雲端同步"
    override val cloudSyncSubtitle = "透過 WebDAV 在 Android、Windows 與 macOS 之間同步設定"
    override val cloudSyncProviderSection = "同步通道"
    override val cloudSyncProviderNone = "未啟用"
    override val cloudSyncProviderWebDav = "WebDAV"
    override val cloudSyncStatusSection = "雲端快照與操作"
    override val cloudSyncLastSyncLabel = "上次同步"
    override val cloudSyncNeverSynced = "尚未同步"
    override val cloudSyncRemoteSnapshotLabel = "雲端備份"
    override val cloudSyncRemoteEmpty = "雲端尚無備份檔案"
    override val cloudSyncEncryptedBadge = "AES-256 已加密"
    override val cloudSyncPlainBadge = "明文 JSON"
    override val cloudSyncTestBtn = "測試連線"
    override val cloudSyncInspectBtn = "檢查雲端"
    override val cloudSyncPushBtn = "上傳到雲端"
    override val cloudSyncPullBtn = "從雲端拉取"
    override val cloudSyncPushSuccess: (Int, Int, Int) -> String = { g, p, r -> "已上傳至雲端（$g 訂閱群組，$p 節點，$r 規則）" }
    override val cloudSyncPullSuccess: (Int, Int, Int) -> String = { g, p, r -> "已同步至本機（$g 訂閱群組，$p 節點，$r 規則）" }
    override val cloudSyncTestOk = "連線測試通過"
    override val cloudSyncPullConfirmTitle = "從雲端覆寫本機設定？"
    override val cloudSyncPullConfirmBody = "將以雲端快照取代目前裝置的訂閱群組、節點、分流規則與通用設定；本機連接埠、同步憑證與桌面端分應用清單不會互相覆寫。"
    override val cloudSyncWebDavSection = "WebDAV 伺服器設定"
    override val cloudSyncWebDavUrlLabel = "WebDAV 目錄網址"
    override val cloudSyncWebDavUserLabel = "使用者名稱"
    override val cloudSyncWebDavPassLabel = "應用程式密碼"
    override val cloudSyncSecuritySection = "安全與檔案"
    override val cloudSyncPassphraseLabel = "端對端加密口令（選填）"
    override val cloudSyncPassphraseSet = "已啟用 AES-256-GCM"
    override val cloudSyncPassphraseNotSet = "未設定（明文）"
    override val cloudSyncFileNameLabel = "雲端備份檔名"
    override val cloudSyncScopeHint = "同步項目：訂閱群組、節點、分流規則、DNS 與外觀設定。Android 與桌面端分應用清單按平台隔離儲存，本機連接埠與同步憑證僅留在裝置端。"
    override val scanQrCode = "掃碼匯入"
    override val qrScannerTitle = "掃碼匯入"
    override val qrScannerHint = "將 QR Code 放入框內自動辨識，支援訂閱連結、節點連結與設定"
    override val pickQrFromGallery = "從相簿選擇圖片"
    override val qrDecodingImage = "正在辨識圖片 QR Code..."
    override val qrNoCodeFound = "未在所選圖片中辨識到 QR Code"
    override val qrNoValidNodes = "QR Code 中未辨識到有效訂閱或節點"
    override val qrCameraPermissionTitle = "需要相機權限"
    override val qrCameraPermissionBody = "授予相機權限以掃描 QR Code，或直接點擊下方按鈕從本機相簿選擇圖片辨識。"
    override val qrGrantCameraPermission = "授予相機權限"
    override val qrOpenSettings = "前往系統設定"
    override val qrFlashlight = "手電筒"
    override val deleteRuleConfirmHint = "刪除後無法復原"
    override val trafficStatsTitle = "流量統計"
    override val trafficSessionTitle = "本次工作階段"
    override val trafficTotalLabel = "總流量"
    override val trafficDownloadLabel = "下載"
    override val trafficUploadLabel = "上傳"
    override val trafficProxySplitLabel = "代理流量"
    override val trafficDirectSplitLabel = "直連流量"
    override val trafficLiveThroughputTitle = "即時速率"
    override val trafficNodeHistoryTitle = "節點累計流量"
    override val trafficNodeHistoryEmpty = "暫無節點流量紀錄，連線後自動統計"
    override val trafficResetHistoryBtn = "清空紀錄"
    override val trafficResetConfirmTitle = "清空節點流量紀錄"
    override val trafficResetConfirmHint = "僅重設各節點的累計流量統計，不影響目前工作階段與代理設定"
    override val trafficResetDone = "已清空節點流量紀錄"
    override val trafficTopConnectionsTitle = "活躍流量排行"
    override val trafficViewAllConnections: (Int) -> String = { "檢視全部連線 ($it)" }
    override val trafficRangeDay = "今日"
    override val trafficRangeWeek = "近 7 天"
    override val trafficRangeMonth = "近 30 天"
    override val trafficRankHeader = "排行"
    override val trafficTabApps = "應用"
    override val trafficTabDomains = "網域"
    override val trafficTabNodes = "節點"
    override val trafficNodeScopeHint = "僅代理"
    override val trafficOtherApps = "系統與其他"
    override val trafficAppEmpty = "暫無該時段的應用流量紀錄"
    override val trafficDomainEmpty = "暫無該時段的網域流量紀錄"
    override val trafficClearAllTitle = "清空流量統計"
    override val trafficClearAllHint = "將清空已儲存的應用、網域與節點歷史流量統計，不影響代理設定"
    override val trafficClearAllDone = "已清空流量統計紀錄"
    override val routingProfileLabel = "路由方案"
    override val routingProfileDefaultName = "預設"
    override val routingProfileFollowGlobal = "跟隨全域"
    override val routingProfileManageTitle = "管理路由方案"
    override val routingProfileNewTitle = "新增路由方案"
    override val routingProfileEditTitle = "編輯路由方案"
    override val routingProfileDuplicate = "複製方案"
    override val routingProfileDefaultOutbound = "未命中預設"
    override val routingProfileDeleteTitle = "刪除路由方案"
    override val routingProfileDeleteHint = "將同時刪除該方案下的所有規則，綁定此方案的訂閱將恢復跟隨全域"
    override val routingProfileRuleCount: (Int) -> String = { "$it 條規則" }
    override val subRoutingProfileLabel = "關聯路由"
    override val ruleAppsSection = "應用分流"
    override val ruleSelectApps = "選擇應用"
    override val ruleSelectedAppsCount: (Int) -> String = { "已選 $it 個應用" }
    override val ruleNoAppsSelected = "未選擇"
    override val ruleManualPackagesLabel = "應用套件名稱（可手填）"
    override val ruleAppBypassWarning = "部分已選應用目前在分應用略過清單中，不會進入路由規則"
    override val ruleRemoveFromBypass = "移出略過"
    override val connRouteViaTitle = "快捷分流"
    override val connRouteByApp = "按應用"
    override val connRouteByDomain = "按網域"
    override val connRouteTargetLabel = "目標出站"
    override val connRouteAdded: (String) -> String = { "已新增分流規則：$it" }
    override val ruleSetsManagerTitle = "規則集管理"
    override val ruleSetsInstalledSection = "已安裝規則集"
    override val ruleSetsCatalogSection = "常用規則集目錄"
    override val ruleSetsAddCustom = "新增自訂"
    override val ruleSetsBundledTag = "內建"
    override val ruleSetsReadyTag = "已就緒"
    override val ruleSetsMissingTag = "未下載"
    override val ruleSetsDownloadBtn = "下載"
    override val ruleSetsDownloaded: (String) -> String = { "已下載規則集：$it" }
    override val ruleSetsDeleted: (String) -> String = { "已刪除規則集：$it" }
    override val ruleSetsCustomTagLabel = "規則集識別 (Tag)"
    override val ruleSetsCustomNameLabel = "顯示名稱（選填）"
    override val ruleSetsCustomUrlLabel = "遠端網址 (.srs / .json)"
    override val ruleSetsCustomFormatLabel = "格式"
    override val ruleSetsDeleteTitle = "刪除規則集"
    override val ruleSetsDeleteHint = "刪除後本機快取檔案將被移除，已引用該識別的規則將失效"
    override val localProxyDialogTitle = "本機代理"
    override val localProxyAddressLabel = "代理位址"
    override val localProxyCopyHttp = "複製 HTTP"
    override val localProxyCopySocks = "複製 SOCKS5"
    override val localProxySaved = "本機代理設定已更新"
    override val shortcutStartProxy = "開啟代理"
    override val shortcutStopProxy = "停止代理"
    override val shortcutProxyStarted = "已開啟代理"
    override val shortcutProxyStopped = "已停止代理"
    override val shortcutScanQr = "掃碼匯入"
    override val shortcutConnections = "活躍連線"
    override val autoCheckUpdateTitle = "自動檢查更新"
    override val updatePromptTitle = "發現新版本"
    override val updatePromptReadyTitle = "新版本已下載就緒"
    override val updatePromptLater = "稍後提醒"
    override val updatePromptSkip = "忽略此版本"
    override val updatePromptAction = "立即更新"
    override val updatePromptInstallAction = "立即安裝"
    override val updatePromptNoNotes = "包含一般穩定性與體驗最佳化，點擊檢視完整更新日誌。"
    override val dashboardStyleTitle = "主頁樣式"
    override val dashboardStyleClassic = "經典卡片"
    override val dashboardStyleLandmark = "地標全景"
    override val dashboardStyleFocus = "沉浸聚光"
    override val dashboardStyleCompact = "極簡列表"
    override val tapToConnect = "輕觸連線"
    override val tapToDisconnect = "輕觸斷開"
    override val connectionsLiveLabel = "即時活躍"
    override val connectionsIdleLabel = "目前空閒"
    override val toolsTodayTrafficSub = "今日流量"
    override val toolsRuleSetsTitle = "規則集"
    override val toolsRuleSetsCount: (Int) -> String = { "$it 項" }
    override val toolsUpdatesTitle = "軟體與核心更新"
    override val toolsRoutingSection = "路由與分流"
    override val toolsServicesSection = "網路服務"
    override val toolsSystemSection = "系統與資料"
    override val dashboardActionConnect = "連線"
    override val dashboardActionDisconnect = "斷開"
    override val dashboardDurationLabel = "連線時長"
    override val dashboardIntakeLabel = "接入模式"
    override val dashboardProtocolLabel = "協定"
    override val dashboardNodeRowLabel = "節點"
    override val dashboardEgressRowLabel = "出口"
    override val dashboardModeRowLabel = "模式"
    override val trafficFilterProxy = "統計代理流量"
    override val trafficFilterDirect = "統計直連流量"
    override val trafficFilterMinTitle = "隱藏小流量"
    override val trafficFilterUnlimited = "不限"
    override val trafficFilterCustomValue = "自訂門檻"
    override val showSystemApps = "顯示系統應用"
    override val tailscaleTitle = "Tailscale"
    override val tailscaleTabStatus = "狀態與裝置"
    override val tailscaleTabSettings = "設定"
    override val tailscaleOff = "未開啟"
    override val tailscaleIdle = "啟動後連線"
    override val tailscaleConnecting = "連線中"
    override val tailscaleNeedsLogin = "需要登入"
    override val tailscaleNeedsApproval = "等待核准"
    override val tailscaleConnected = "已連線"
    override val tailscaleFailed = "連線失敗"
    override val tailscaleEnableBtn = "啟用 Tailscale"
    override val tailscaleEnableLabel = "啟用 Tailscale"
    override val tailscaleEnableHint = "啟用後可直連同一 Tailnet 內的裝置，支援 MagicDNS、子網路路由與出口節點。"
    override val tailscaleStartHint = "啟動核心代理服務後，Tailscale 會自動連線。"
    override val tailscaleConnectingDesc = "正在向控制伺服器取得網路資訊。"
    override val tailscaleSignInTitle = "需要登入 Tailscale"
    override val tailscaleSignInDesc = "在瀏覽器完成授權後，本機將自動加入網路。"
    override val tailscaleOpenBrowserLogin = "使用瀏覽器登入"
    override val tailscaleCopyLoginLink = "複製登入連結"
    override val tailscaleApprovalTitle = "等待管理員核准"
    override val tailscaleApprovalDesc = "已完成登入，管理員核准此裝置後將自動連線。"
    override val tailscaleFailedHint = "請檢查網路連線、前置代理或控制伺服器位址。"
    override val tailscaleTunOffNote = "僅代理模式下，只有經由本機代理的應用可存取 Tailscale 網路。"
    override val tailscaleSubnetBypassNote = "開啟「繞過區域網路」時，10.0.0.0/8 與 192.168.0.0/16 的子網路路由不經過 VPN。"
    override val tailscaleExitNodeLabel = "出口節點"
    override val tailscaleExitNodeNone = "不使用"
    override val tailscaleExitNodeNoneAvailable = "無可用出口裝置"
    override val tailscaleExitNodeNote = "出口節點用於路由規則中指向 Tailscale 的流量。"
    override val tailscaleSavedExitLabel: (String) -> String = { "已儲存的出口節點：$it" }
    override val tailscaleCurrentExitBadge = "目前出口"
    override val tailscaleExitOptionBadge = "可作出口"
    override val tailscaleThisDevice = "本機"
    override val tailscaleDeviceName = "裝置名稱"
    override val tailscaleMagicDnsLabel = "MagicDNS 網域"
    override val tailscaleOnlineSection: (Int) -> String = { "線上裝置 ($it)" }
    override val tailscaleOfflineSection: (Int) -> String = { "離線裝置 ($it)" }
    override val tailscaleNoPeers = "目前網路沒有其他裝置"
    override val tailscaleSearchPeersHint = "搜尋裝置名稱、IP 或系統…"
    override val tailscaleNoMatchingPeers = "找不到符合的裝置"
    override val tailscaleShowMorePeers: (Int) -> String = { "顯示更多（剩餘 $it 台）" }
    override val tailscaleCollapsePeers = "收合"
    override val tailscalePeerOsLabel = "系統"
    override val tailscalePeerLastSeenLabel = "上次上線"
    override val tailscalePeerKeyExpiryLabel = "金鑰到期"
    override val tailscalePingBtn = "延遲測試"
    override val tailscalePinging = "測試中…"
    override val tailscalePingDirect: (Int) -> String = { "直連 $it ms" }
    override val tailscalePingRelayed: (String, Int) -> String = { via, ms ->
        if (via.isNotBlank()) "經 $via 中繼 $ms ms" else "中繼 $ms ms"
    }
    override val tailscaleDetourSection = "前置代理"
    override val tailscaleDetourDirect = "直連"
    override val tailscaleDetourProxy = "跟隨目前代理"
    override val tailscaleDetourNote = "僅影響 Tailscale 控制面與 DERP 中繼通訊；受限網路建議選擇「跟隨目前代理」。"
    override val tailscaleHostnameLabel = "裝置主機名稱"
    override val tailscaleHostnameHint = "留空則自動使用本機裝置型號"
    override val tailscaleEphemeralLabel = "臨時裝置"
    override val tailscaleRoutingSection = "路由"
    override val tailscaleAcceptRoutesLabel = "接受子網路路由"
    override val tailscaleExitLanLabel = "出口允許區域網路"
    override val tailscaleSignInSection = "登入與伺服器"
    override val tailscaleControlUrlLabel = "控制伺服器"
    override val tailscaleControlUrlHint = "留空使用 Tailscale 官方伺服器，或填寫自建 Headscale 位址"
    override val tailscaleControlUrlInvalid = "控制伺服器位址必須為有效的 http:// 或 https:// 連結"
    override val tailscaleAuthKeyLabel = "認證金鑰"
    override val tailscaleAuthKeyHint = "選填，僅儲存於本機且不參與雲端同步與系統備份；留空時使用瀏覽器登入"
    override val tailscaleSettingsSaved = "Tailscale 設定已儲存"
    override val tailscaleSignOutBtn = "登出"
    override val tailscaleSignOutTitle = "登出 Tailscale？"
    override val tailscaleSignOutHint = "登出後本機將離開目前 Tailnet 並清除本機認證金鑰，需重新登入才能連線。"
    override val tailscaleSignOutDone = "已登出 Tailscale"
    override val tailscaleOutboundLabel = "Tailscale"
    override val tailscaleNetworkSection = "網路"
    override val tailscaleAdvancedSection = "裝置與伺服器"
    override val tailscaleAutoValue = "自動"
    override val tailscaleOfficialServer = "官方預設"
    override val tailscaleConfiguredValue = "已設定"
    override val tailscaleNotSetValue = "未設定"
    override val tailscaleNotLoadedInConfig = "目前設定未載入"
    override val tailscaleNotLoadedDesc = "目前執行設定（如完整自訂 JSON）未包含 Tailscale 端點。"
    override val tailscaleUseBrowserLogin = "改用瀏覽器登入"
    override val tailscaleRetryLogin = "重新取得連結"
    override val tailscaleSwitchToProxyDetour = "切換代理前置"
    override val tailscaleAuthKeyWaitingHint = "認證金鑰未生效，可能已過期或控制伺服器無法連線"
    override val tailscaleFetchingAuthUrlHint = "正在向控制伺服器取得登入連結…"
    override val tailscaleDirectDetourHint = "目前為直連，若持續等待可將前置代理切換為「跟隨目前代理」"
    override val tailscaleResetLoginBtn = "重設登入狀態"
    override val syncModulesSection = "同步模組"
    override val syncDetailsSection = "同步詳情"
    override val syncModSubscriptions = "訂閱與代理節點"
    override val syncModPolicyGroups = "策略組"
    override val syncModRouting = "分流方案與規則"
    override val syncModCustomRuleSets = "自訂規則集"
    override val syncModProxyNetwork = "核心與 DNS 參數"
    override val syncModPerApp = "分應用程式名單"
    override val syncModAppearance = "外觀與介面偏好"
    override val syncBadgeChanged = "有變更"
    override val syncBadgeSynced = "已一致"
    override val syncBadgeIncompatible = "跨平台隔離"
    override val syncBadgeAbsent = "雲端未含"
    override val syncSelectAll = "全選"
    override val syncTestConnection = "測試連線"
    override val syncConnectionOk = "WebDAV 連線正常"
    override val tunSettingsTitle = "TUN 設定"
    override val tunIpv6Title = "TUN IPv6"
    override val tunRoutingSection = "路由"
    override val tunBypassPrivateTitle = "繞過私有網段"
    override val tunPrivateCidrsTitle = "私有網段"
    override val tunPrivateCidrsEmpty = "未設定"
    override val tunAllowBypassVpnTitle = "允許繞過 VPN"
    override val tunAddressSection = "TUN 位址"
    override val tunInet4Title = "TUN IPv4 網段"
    override val tunInet6Title = "TUN IPv6 網段"
    override val tunMtuInvalid = "MTU 須為 1280 到 9000 之間的整數"
    override val tunCidrInvalid = "包含無效網段，請使用逗號分隔的標準 CIDR（如 10.0.0.0/8）"
    override val tunInet4Invalid = "請輸入有效的 IPv4 網段（前綴 /8 到 /30，不能為網路或廣播位址）"
    override val tunInet6Invalid = "請輸入有效的 IPv6 網段（前綴 /64 到 /126）"
    override val tunResetDefaultsTitle = "還原預設 TUN 設定"
    override val tunResetDefaultsHint = "將還原預設 MTU、協定堆疊、私有網段與 TUN 位址。"
    override val tunResetDefaultsConfirm = "還原預設"
    override val tunDefaultsRestored = "已還原預設 TUN 設定"
    override val routingReorderTitle = "調整順序"
    override val routingReorderDone = "完成"
    override val routingReorderHint = "拖曳右側控點調整規則比對優先權"
}

object StringsEn : HacBoxStrings {
    override val mcp = McpStrings(
        title = "MCP Service",
        off = "Off",
        ready = "Ready",
        waiting = "Waiting for Tailscale and HTTPS",
        httpsNeeded = "Enable HTTPS in Tailscale Admin",
        idle = "Starts with the core",
        failed = "Check ports and permissions",
        active = "Active requests",
        requests = "Total requests",
        loopback = "Local HTTP",
        tailnet = "Tailnet HTTPS",
        publicHttps = "Public Funnel HTTPS",
        warning = "Anyone with the URL and token can use the selected permissions over the internet. Keep access read-only when possible.",
        prerequisite = "Connect Tailscale and enable HTTPS and Funnel for this device.",
        enable = "Enable",
        port = "Port",
        permission = "Base permission",
        reader = "Read only",
        control = "Proxy control",
        admin = "Administration",
        lease = "Allow control for 15 min",
        leaseHour = "Allow control for 1 hour",
        revoke = "Revoke write access",
        allowStop = "Allow remote VPN stop",
        notify = "Notify on writes",
        client = "Client setup",
        transport = "Transport",
        copyUrl = "Copy MCP URL",
        copyToken = "Copy bearer token",
        copyConfig = "Copy client JSON",
        help = "In Streamable HTTP clients, paste the MCP URL and authenticate with the Bearer token.",
        rotateToken = "Rotate token",
        rotatePath = "Rotate Funnel path",
        confirmRotate = "The old value will stop working. Update your connected clients.",
        rotate = "Rotate",
        audit = "Audit Log",
        snapshots = "Snapshots",
        restore = "Restore",
        confirmRestore = "Restore the configuration from before this change. The running core may reload.",
        empty = "No records yet",
        success = "Done",
        rejected = "Rejected",
        failure = "Action failed",
        transportsSection = "Transports",
        permissionsSection = "Permissions & Safety",
        securitySection = "Audit & Credentials",
        tempLeaseLabel = "Temporary Write Lease",
        tempLeaseOff = "Off",
        tempLease15m = "15 min",
        tempLease60m = "1 hour",
        statusRunning = { n -> if (n > 0) "Running  $n active" else "Running" },
        statusReady = "Enabled",
        auditSearchHint = "Search action or scope…",
        auditFilterAll = "All",
        auditClearTitle = "Clear audit log?",
        auditClearHint = "Clears historical audit entries. Configuration rollback snapshots are preserved.",
        auditClearDone = "Audit log cleared",
        auditRetentionHint = "Keeps up to the latest 500 entries",
        loadMoreRemaining = { n -> "Load more ($n remaining)" },
        showAllCount = { n -> "Show all ($n)" },
        collapseLabel = "Collapse",
    )
    override val tabDashboard = "Dashboard"
    override val tabProxies = "Proxies"
    override val tabProfiles = "Profiles"
    override val tabTools = "Tools"
    override val save = "Save"
    override val cancel = "Cancel"
    override val close = "Close"
    override val delete = "Delete"
    override val edit = "Edit"
    override val copy = "Copy"
    override val clear = "Clear"
    override val search = "Search"
    override val back = "Back"
    override val timeout = "Timeout"
    override val never = "Never"
    override val copiedToClipboard = "Copied to clipboard"
    override val clipboardEmpty = "Clipboard is empty"
    override val vpnPermissionDenied = "VPN permission denied"
    override val modeRule = "Rule"
    override val modeGlobal = "Global"
    override val modeDirect = "Direct"
    override val serviceVpn = "VPN (TUN)"
    override val serviceProxyOnly = "Proxy Only"
    override val themeSystem = "System"
    override val themeLight = "Light"
    override val themeDark = "Dark"
    override val langSystem = "System"
    override val statusConnected = "Connected"
    override val statusConnecting = "Connecting…"
    override val statusStopping = "Stopping…"
    override val statusStandby = "Standby"
    override val tapToStartTunnel = "Tap button to start tunnel"
    override val networkSpeed = "Network Speed"
    override val outboundMode = "Outbound Mode"
    override val currentOutbound = "Current Outbound"
    override val noNodeSelectedHint = "No node selected — tap to import or add nodes"
    override val sessionTraffic = "Session Traffic"
    override val connections = "Connections"
    override val tapToInspect = "Tap to inspect"
    override val coreMemory = "Core Memory"
    override val goroutinesSuffix = "goroutines"
    override val localProxy = "Local Proxy"
    override val lanExposed = "LAN Exposed"
    override val localOnly = "127.0.0.1 only"
    override val proxiesTitle = "Proxies"
    override val nodesCount: (Int) -> String = { "$it nodes" }
    override val filterNodesPlaceholder = "Search nodes…"
    override val noNodesYet = "No nodes"
    override val noNodesHint = "Import a subscription or add nodes in Profiles"
    override val importFromClipboard = "Import from Clipboard"
    override val importLocalFile = "Import from File"
    override val importFileToGroup = "Import from File"
    override val exportTxtFile = "Export as TXT"
    override val exportYamlFile = "Export as YAML"
    override val importMenuTitle = "Import"
    override val exportMenuTitle = "Export"
    override val documentPickerUnavailable = "No file picker available"
    override val groupFileTooLarge = "File exceeds the 16 MiB limit"
    override val groupFileInvalid = "Choose a nonempty UTF-8 text file"
    override val groupFileDependency = "Unresolved node or policy group. Check references or import the full configuration into a new group."
    override val groupImportFailed = "Import failed. Check the file and target group."
    override val groupExportFailed = "Export failed. Check the group and save location."
    override val groupYamlUnsupportedRule = "A routing condition in this configuration cannot be exported to YAML."
    override val groupFileImported: (Int, Int, Int) -> String = { nodes, groups, rules ->
        "Imported $nodes nodes, $groups groups and $rules rules"
    }
    override val groupFileExported: (Int, Int) -> String = { exported, skipped ->
        "Exported $exported nodes, skipped $skipped"
    }
    override val sortMenuTitle = "Sort"
    override val nodeManageMenuTitle = "Node Management"
    override val sortByLatency = "Sort by Latency"
    override val sortByName = "Sort by Name"
    override val defaultOrder = "Default Order"
    override val exportAllNodes = "Export Group Nodes"
    override val exportedAllNodes: (Int, Int) -> String = { exported, skipped ->
        if (skipped > 0) "Copied $exported node link(s) ($skipped unsupported skipped)"
        else "Copied $exported node link(s) to clipboard"
    }
    override val exportNoNodes = "No exportable nodes in this group"
    override val deduplicateNodes = "Remove Duplicates"
    override val deduplicatedNodes: (Int) -> String = { n ->
        if (n > 0) "Removed $n duplicate node(s)" else "No duplicate nodes"
    }
    override val clearTestResults = "Clear Test Results"
    override val deleteTimedOutNodes = "Delete Timed-out"
    override val testLatency = "Test Latency"
    override val editProfile = "Edit"
    override val copyShareLink = "Copy Link"
    override val importedNodes: (Int) -> String = { "Imported $it node(s)" }
    override val noValidNodesInClipboard = "No valid nodes in clipboard"
    override val profilesTitle = "Profiles"
    override val profilesSubtitle = ""
    override val clipboardBtn = "Clipboard"
    override val subscriptionTag = "Subscription"
    override val localGroupTag = "Local"
    override val updatedPrefix = "Updated "
    override val expirePrefix = "Exp "
    override val addSubscriptionTitle = "Add from URL"
    override val newLocalGroupTitle = "New Group"
    override val subscriptionTab = "Subscription"
    override val localGroupTab = "Local"
    override val nameLabel = "Name"
    override val subUrlLabel = "Subscription URL"
    override val fetchAndAdd = "Add"
    override val createBtn = "Create"
    override val groupCreated = "Group created"
    override val manageProfiles = "Manage Profiles"
    override val manageAndSortTitle = "Manage & Reorder"
    override val selectAll = "Select All"
    override val selectedCountLabel: (Int) -> String = { "$it selected" }
    override val done = "Done"
    override val rename = "Rename"
    override val editSubscriptionTitle = "Edit Subscription"
    override val editGroupTitle = "Edit Group"
    override val autoUpdateTitle = "Auto-Update"
    override val autoUpdateIntervalLabel = "Update Interval (hours)"
    override val autoUpdateIntervalHint = "Enter 1 – 720 hours"
    override val autoUpdateBadge: (Int) -> String = { h ->
        if (h % 24 == 0 && h >= 24) "Auto ${h / 24}d" else "Auto ${h}h"
    }
    override val customUserAgentLabel = "Custom User-Agent"
    override val defaultUaPlaceholder = "Leave blank for default UA (Clash / NekoBox)"
    override val defaultOption = "Default"
    override val groupSavedMsg = "Profile saved"
    override val updateSubscription = "Update"
    override val copySubLink = "Copy Link"
    override val usedLabel = "Used "
    override val remainingLabel = "Left "
    override val unlimitedTraffic = "Unlimited"
    override val activeProfileBadge = "Active"
    override val neverExpire = "No expiry"
    override val deleteSelected: (Int) -> String = { "Delete ($it)" }
    override val noProfilesYet = "No profiles"
    override val noProfilesHint = "Tap + in the top right to add a subscription or import nodes"
    override val accentColorNames = listOf("Blue", "Purple", "Pink", "Red", "Orange", "Yellow", "Green", "Graphite")
    override val followSystemColor = "System"
    override val standardDark = "Standard"
    override val pureBlackOption = "Pure Black"
    override val subscriptionAdded: (Int) -> String = { "Added ($it nodes)" }
    override val subscriptionAddedNamed: (String, Int) -> String = { name, n -> "Imported \"$name\" ($n nodes)" }
    override val importingSubscription = "Importing subscription from clipboard…"
    override val importingScannedSubscription = "Importing scanned subscription…"
    override val subscriptionUpdated: (String, Int) -> String = { name, n -> "Updated $name ($n nodes)" }
    override val subscriptionFailed: (String) -> String = { "Update failed: $it" }
    override val toolsTitle = "Tools"
    override val toolsSubtitle = ""
    override val activeConnectionsTitle = "Connections"
    override val activeConnectionsSub: (Int) -> String = { "$it" }
    override val coreLogsTitle = "Logs"
    override val coreLogsSub: (Int) -> String = { "$it" }
    override val singBoxDashboardTitle = "sing-box Dashboard"
    override val sbDashRunningTag = "Live"
    override val sbDashDegradedTag = "Inactive"
    override val sbDashStoppedTag = "Stopped"
    override val sbDashOffTitle = "sing-box Dashboard Disabled"
    override val sbDashOffDesc = "Enable sing-box API and Embedded Dashboard in Settings to inspect live traffic, connections, and logs."
    override val sbDashStoppedTitle = "Core Stopped"
    override val sbDashStoppedDesc = "Start the proxy connection to load the local sing-box Dashboard."
    override val sbDashMissingTitle = "Dashboard Bundle Unavailable"
    override val sbDashMissingDesc = "The bundled sing-box Dashboard assets are missing or incomplete."
    override val sbDashInactiveTitle = "sing-box API Inactive"
    override val sbDashInactiveDesc = "The running core is not serving the local sing-box Dashboard on the configured port. Auto-connect is paused to protect your secret."
    override val sbDashTimeoutDesc = "The dashboard did not finish rendering, likely due to missing static script assets."
    override val sbDashNoWebViewDesc = "No usable Android System WebView provider is available on this device."
    override val sbDashOldWebViewTitle = "Outdated WebView"
    override val sbDashOldWebViewDesc: (Int, Int) -> String = { minVer, curVer ->
        "Chromium $minVer or newer is recommended (detected $curVer). Older WebViews may display layout glitches."
    }
    override val sbDashUpdateWebView = "Update WebView"
    override val sbDashOpenAnyway = "Open Anyway"
    override val sbDashLoading = "Connecting to sing-box Dashboard…"
    override val sbDashRetry = "Retry"
    override val sbDashOpenSettings = "Open Settings"
    override val sbDashConnect = "Connect"
    override val sbDashReload = "Reload"
    override val sbDashHttpError: (Int) -> String = { "Failed to load (HTTP $it)" }
    override val sbDashUnreachable: (Int, String) -> String = { port, detail ->
        "Cannot reach 127.0.0.1:$port: $detail"
    }
    override val routingRulesTitle = "Routing"
    override val routingRulesSub: (Int, String) -> String = { count, _ -> "$count" }
    override val perAppProxyTitle = "Per-App Proxy"
    override val perAppDisabledSub = "Off"
    override val perAppBypassSub: (Int) -> String = { "Bypass $it" }
    override val perAppAllowSub: (Int) -> String = { "Allow $it" }
    override val settingsAppearanceTitle = "Settings"
    override val settingsAppearanceSub = ""
    override val appVersionTitle = "App Version"
    override val coreRuntimeTitle = "Proxy Core"
    override val connectionsWithCount: (Int) -> String = { "Connections ($it)" }
    override val filterConnectionsPlaceholder = "Filter host, app package, outbound…"
    override val noActiveConnections = "No active connections"
    override val rulePrefix = "Rule: "
    override val coreLogsPageTitle = "Core Logs"
    override val levelAll = "ALL"
    override val noLogOutput = "No log output yet"
    override val routingRulesPageTitle = "Routing"
    override val unnamedRule = "Unnamed Rule"
    override val noMatchCriteria = "No match criteria"
    override val newRoutingRule = "New Routing Rule"
    override val editRoutingRule = "Edit Routing Rule"
    override val ruleNameLabel = "Rule Name"
    override val domainSuffixesLabel = "Domain Suffixes (comma separated)"
    override val exactDomainsLabel = "Exact Domains"
    override val domainKeywordsLabel = "Domain Keywords"
    override val ipCidrsLabel = "IP CIDRs (e.g. 10.0.0.0/8)"
    override val ruleSetsLabel = "Rule-Set Tags (e.g. geosite-cn, geoip-cn)"
    override val portsLabel = "Ports (e.g. 443, 80)"
    override val networkAny = "Any"
    override val outboundDirectLabel = "DIRECT"
    override val outboundProxyLabel = "PROXY"
    override val outboundBlockLabel = "BLOCK"
    override val updateRuleSets = "Update Rule-Sets"
    override val updatingRuleSets = "Updating rule-sets…"
    override val ruleSetsUpdated: (Int) -> String = { "Updated $it rule-sets" }
    override val ruleSetsUpdateFailed: (String) -> String = { "Rule-set update failed: $it" }
    override val routingOrderChanged = "The rules changed. Please reorder the refreshed list."
    override val nodeOverrideInUse: (Long) -> String = { "Remove the reference to node #$it from the configuration override first." }
    override val nodeListChanged = "The node list changed. Select the nodes again."
    override val stopBeforeLastNode = "Stop the proxy before removing the last node."
    override val nodeRetestPending = "Wait for the retest to finish before removing timed-out nodes."
    override val probeStoreFailed: (String) -> String = { "Could not store probe results ($it). Please retry." }
    override val probeTaskFailed: (String) -> String = { "Probe failed ($it). Please retry." }
    override val resetDefaultRules = "Reset Default Rules"
    override val defaultRulesRestored = "Restored default routing rules"
    override val deleteRuleConfirmTitle = "Delete Routing Rule"
    override val deleteRuleConfirmDesc: (String) -> String = { "Delete \"$it\"? This action cannot be undone." }
    override val presetPrivateTitle = "Private & LAN Direct"
    override val presetBlockAdsTitle = "Block Ads & Trackers"
    override val presetBlockQuicTitle = "Block QUIC (UDP 443)"
    override val presetTelegramTitle = "Telegram Proxy"
    override val presetAiTitle = "AI Services (ChatGPT / Claude / Gemini)"
    override val presetCnDomainsTitle = "China Direct Domains (Douyin / Xiaohongshu / etc.)"
    override val presetNonCnDomainsTitle = "Global Non-CN Domains"
    override val presetCnIpsTitle = "China Direct IPs"
    override val perAppPageTitle = "Per-App Proxy"
    override val enablePerAppRouting = "Enable Per-App Routing"
    override val appsSelectedCount: (Int) -> String = { "$it apps selected" }
    override val bypassSelected = "Bypass Selected"
    override val proxySelectedOnly = "Proxy Selected Only"
    override val systemApps = "System"
    override val searchAppsPlaceholder = "Search installed apps…"
    override val appListPermTitle = "App List Permission Required"
    override val appListPermDesc = "Your system is blocking access to installed apps, so third-party apps cannot be listed here. Grant the \"Read installed apps\" permission or enable it in system app settings."
    override val appListPermRequestBtn = "Request Permission"
    override val appListPermSettingsBtn = "Open App Settings"
    override val appListPermLaterBtn = "Later"
    override val newNodeTitle = "New Node"
    override val editNodeTitle = "Edit Node"
    override val remarkLabel = "Remark / Name"
    override val protocolLabel = "Protocol"
    override val serverAddressLabel = "Server Address"
    override val portLabel = "Port"
    override val protocolCredentialsTitle = "Protocol Credentials"
    override val transportTitle = "Transport"
    override val transportTypeLabel = "Transport Type"
    override val tlsRealityTitle = "TLS & REALITY"
    override val enableTls = "Enable TLS"
    override val allowInsecureCert = "Allow Insecure Certificate"
    override val enableReality = "Enable REALITY"
    override val fullSingBoxJsonLabel = "Full sing-box v1.14+ JSON"
    override val configPreviewTitle = "sing-box v1.14.6 Config"
    override val validSingBoxConfig = "Valid sing-box v1.14.6 config!"
    override val configErrorPrefix = "Error: "
    override val settingsTitle = "Settings"
    override val appearanceSection = "Appearance & Language"
    override val languageLabel = "Language"
    override val navBarHapticsTitle = "Navigation Bar Haptics"
    override val ignoreBatteryOptimizationTitle = "Ignore Battery Optimization"
    override val ignoreBatteryOptimizationSub = "Reduce system limits on background networking while the screen is off; may use more battery"
    override val batteryOptimizationEnabled = "Enabled"
    override val batteryOptimizationDisabled = "Disabled"
    override val batterySettingsUnavailable = "Could not open system settings. Adjust battery restrictions in App info."
    override val proxyFloatingTestFabTitle = "Floating Speed Test Button"
    override val dynamicColorTitle = "Material You Dynamic Color"
    override val dynamicColorSub = "Use wallpaper palette (off for FlClash pure white)"
    override val pureBlackTitle = "Pure Black Dark Mode"
    override val pureBlackSub = "OLED-friendly true black background"
    override val themeAccentLabel = "Theme Accent"
    override val coreTunnelSection = "Core & Tunnel"
    override val inboundSection = "Inbound Settings"
    override val routeSection = "Route Settings"
    override val dnsSection = "DNS Settings"
    override val urlTestSection = "URL Test"
    override val serviceModeLabelTitle = "Service Mode"
    override val mixedProxyPort = "Mixed Proxy Port"
    override val controllerTitle = "External control"
    override val controllerAddress = "Listen address"
    override val controllerHost = "Listen host"
    override val controllerPort = "Control port"
    override val controllerPanel = "Panel URL"
    override val controllerNativePanel = "Embedded dashboard"
    override val controllerOpen = "Open"
    override val controllerSaveAndOpen = "Save & Open"
    override val controllerSaveAndCopy = "Save & Copy"
    override val controllerSavedPendingStart = "Saved. Takes effect after starting core."
    override val controllerSecret = "Access secret"
    override val controllerGenerate = "Generate"
    override val controllerShow = "Show"
    override val controllerHide = "Hide"
    override val controllerCopy = "Copy"
    override val controllerCopyAddress = "Copy address"
    override val controllerCopyLocalAddress = "Copy local address"
    override val controllerEmpty = "Not set"
    override val controllerNone = "None"
    override val controllerOpenError = "Could not open dashboard"
    override val controllerHostError = "Enter a valid IPv4/IPv6 address or localhost"
    override val controllerHostUnavailable = "Address is not available on this device"
    override val controllerNonLoopbackHint = "Allows other devices to access this API. Keep your secret safe."
    override val controllerPortError = "Enter a port from 1024 to 65535"
    override val controllerConflict = "Use separate ports for both APIs and the mixed proxy"
    override val controllerBusy = "Port unavailable. Choose another port"
    override val controllerUrlError = "Enter an HTTPS URL or a local HTTP URL"
    override val controllerSameUrl = "Enter the panel URL, not the API address"
    override val controllerSecretError = "Use 8–128 printable ASCII characters without spaces"
    override val appendHttpProxyTitle = "Append HTTP Proxy to VPN"
    override val strictRouteTitle = "Strict Route"
    override val tunMtuLabel = "TUN MTU"
    override val tunStackLabel = "TUN Stack"
    override val allowLanTitle = "Allow LAN Connections"
    override val allowLanSub = "Bind mixed proxy to 0.0.0.0"
    override val enableIpv6Title = "Enable IPv6"
    override val enableIpv6Sub = "Route IPv6 through TUN & prefer dual-stack"
    override val ipv6ModeLabel = "IPv6 Mode"
    override val ipv6Disable = "Disable"
    override val ipv6Enable = "Enable"
    override val ipv6Prefer = "Prefer"
    override val ipv6Only = "Only"
    override val trafficSniffTitle = "Traffic Sniffing"
    override val trafficSniffSub = "Sniff TLS/HTTP domain for accurate routing"
    override val resolveDestinationTitle = "Resolve Destination"
    override val bypassLanTitle = "Bypass LAN"
    override val bypassLanSub = "Send local subnets direct"
    override val bypassLanInCoreTitle = "Bypass LAN in Core"
    override val ruleSetSourceLabel = "Rule-Set Source"
    override val ruleSetSourceJsDelivr = "jsDelivr CDN First"
    override val ruleSetSourceGithub = "GitHub Raw First"
    override val dnsUrlTestSection = "DNS & URL Test"
    override val remoteDnsLabel = "Remote DNS"
    override val remoteDnsStrategyLabel = "Remote Domain Strategy"
    override val directDnsLabel = "Direct DNS"
    override val directDnsStrategyLabel = "Direct Domain Strategy"
    override val localDnsSuffixesLabel = "Local Physical DNS Suffixes"
    override val localDnsSuffixesPlaceholder = "e.g. corp.local, internal.example (comma or newline separated)"
    override val localDnsSuffixesNotSet = "Not set"
    override val serverDomainStrategyLabel = "Server Domain Strategy"
    override val enableDnsRoutingTitle = "Enable DNS Routing"
    override val enableFakeDnsTitle = "Enable FakeDNS (FakeIP)"
    override val strategyAuto = "Auto"
    override val strategyPreferIpv4 = "Prefer IPv4"
    override val strategyPreferIpv6 = "Prefer IPv6"
    override val strategyIpv4Only = "IPv4 Only"
    override val strategyIpv6Only = "IPv6 Only"
    override val urlTestEndpointLabel = "URL Test Endpoint"
    override val testConcurrencyLabel = "Test Concurrency"
    override val workersSuffix: (Int) -> String = { "$it workers" }
    override val aboutSection = "About HacBox"
    override val aboutSubtitle = "Native Android (Kotlin + Jetpack Compose + sing-box)"
    override val updateCenterTitle = "Software & Core Updates"
    override val checkUpdatesShort = "Check Updates"
    override val updateTabApp = "App Update"
    override val updateTabCore = "Core & Rules"
    override val checkNowBtn = "Check for Updates"
    override val checkingUpdates = "Checking for updates…"
    override val upToDateTitle = "You're up to date"
    override val newVersionAvailable: (String) -> String = { "New version v$it available" }
    override val currentVersionLabel = "Installed"
    override val latestVersionLabel = "Latest"
    override val packageSizeLabel = "Package Size"
    override val releaseNotesLabel = "Release Notes"
    override val downloadAndInstallBtn = "Download Update"
    override val installDownloadedBtn = "Restart & Install"
    override val downloadingUpdate = "Downloading update…"
    override val downloadCancelled = "Download cancelled"
    override val updatePause = "Pause Download"
    override val updateResume = "Resume Download"
    override val updatePaused = "Download paused"
    override val updateReady = "Update ready"
    override val updateVerifying = "Verifying update"
    override val updateRetry = "Download interrupted; tap to resume"
    override val updateViaProxy = "Proxy"
    override val updateViaDirect = "Direct"
    override val updateNeverChecked = "Not checked yet"
    override val updateLastChecked = "Last checked"
    override val updateTestDownload = "Test download (Debug)"
    override val updateTestReady = "Download test completed"
    override val installPermissionHint = "Enable 'Install unknown apps' for HacBox in system settings, then tap Restart & Install."
    override val sha256Verified = "SHA-256 verified"
    override val openGithubReleases = "View GitHub Releases"
    override val coreUpdateCardTitle = "sing-box Core"
    override val ruleSetHotUpdateTitle = "Rule-Set Hot Update"
    override val updateRuleSetsNowBtn = "Update Rule-Sets Now"
    override val directModeLockedHint = "Direct mode is active — switch to Rule or Global to select an outbound"
    override val egressDetecting = "Detecting egress IP…"
    override val egressTapToRetry = "Check failed, tap to retry"
    override val ipTypeResidential = "Residential"
    override val ipTypeBusiness = "Business"
    override val ipTypeEducation = "Education"
    override val ipTypeDatacenter = "Datacenter"
    override val ipQualityPrefix = "Quality "
    override val ipQualityExcellent = "Clean"
    override val ipQualityGood = "Good"
    override val ipQualityFair = "Fair"
    override val ipQualityRisk = "Risk"
    override val orgLabel = "Org"
    override val egressLocationLabel = "Region"
    override val egressSourceLabel = "Source"
    override val egressFullIpLabel = "Full IP"
    override val cloudSyncTitle = "Cloud Sync"
    override val cloudSyncSubtitle = "Sync configs across Android, Windows & macOS via WebDAV"
    override val cloudSyncProviderSection = "Sync Provider"
    override val cloudSyncProviderNone = "Off"
    override val cloudSyncProviderWebDav = "WebDAV"
    override val cloudSyncStatusSection = "Remote Snapshot & Actions"
    override val cloudSyncLastSyncLabel = "Last Sync"
    override val cloudSyncNeverSynced = "Never synced"
    override val cloudSyncRemoteSnapshotLabel = "Cloud Backup"
    override val cloudSyncRemoteEmpty = "No backup file found in cloud yet"
    override val cloudSyncEncryptedBadge = "AES-256 Encrypted"
    override val cloudSyncPlainBadge = "Plaintext JSON"
    override val cloudSyncTestBtn = "Test"
    override val cloudSyncInspectBtn = "Inspect"
    override val cloudSyncPushBtn = "Push to Cloud"
    override val cloudSyncPullBtn = "Pull to Device"
    override val cloudSyncPushSuccess: (Int, Int, Int) -> String = { g, p, r -> "Pushed to cloud ($g groups, $p nodes, $r rules)" }
    override val cloudSyncPullSuccess: (Int, Int, Int) -> String = { g, p, r -> "Synced from cloud ($g groups, $p nodes, $r rules)" }
    override val cloudSyncTestOk = "Connection verified"
    override val cloudSyncPullConfirmTitle = "Overwrite local config from cloud?"
    override val cloudSyncPullConfirmBody = "Your local subscription groups, nodes, routing rules, and shared settings will be replaced by the cloud snapshot. Local ports, sync credentials, and per-OS app lists remain isolated."
    override val cloudSyncWebDavSection = "WebDAV Server Setup"
    override val cloudSyncWebDavUrlLabel = "WebDAV Directory URL"
    override val cloudSyncWebDavUserLabel = "Username"
    override val cloudSyncWebDavPassLabel = "App Password"
    override val cloudSyncSecuritySection = "Encryption & File"
    override val cloudSyncPassphraseLabel = "End-to-End Passphrase (Optional)"
    override val cloudSyncPassphraseSet = "AES-256-GCM Enabled"
    override val cloudSyncPassphraseNotSet = "Not set (plaintext)"
    override val cloudSyncFileNameLabel = "Backup File Name"
    override val cloudSyncScopeHint = "Syncs groups, nodes, routing rules, DNS, and theme settings. Per-app lists are stored per OS, while local ports and sync credentials never leave this device."
    override val scanQrCode = "Scan QR Code"
    override val qrScannerTitle = "Scan QR Code"
    override val qrScannerHint = "Align a QR code inside the frame to import subscriptions or nodes"
    override val pickQrFromGallery = "Choose from Gallery"
    override val qrDecodingImage = "Scanning image for QR code..."
    override val qrNoCodeFound = "No QR code found in the selected image"
    override val qrNoValidNodes = "No valid subscription or proxy nodes found in QR code"
    override val qrCameraPermissionTitle = "Camera Permission Needed"
    override val qrCameraPermissionBody = "Grant camera access to scan live QR codes, or pick an image from your device below."
    override val qrGrantCameraPermission = "Allow Camera"
    override val qrOpenSettings = "Open Settings"
    override val qrFlashlight = "Flashlight"
    override val deleteRuleConfirmHint = "This action cannot be undone"
    override val trafficStatsTitle = "Traffic Statistics"
    override val trafficSessionTitle = "Current Session"
    override val trafficTotalLabel = "Total"
    override val trafficDownloadLabel = "Download"
    override val trafficUploadLabel = "Upload"
    override val trafficProxySplitLabel = "Proxy"
    override val trafficDirectSplitLabel = "Direct"
    override val trafficLiveThroughputTitle = "Live Throughput"
    override val trafficNodeHistoryTitle = "Node Traffic History"
    override val trafficNodeHistoryEmpty = "No node traffic recorded yet"
    override val trafficResetHistoryBtn = "Reset"
    override val trafficResetConfirmTitle = "Reset Node Traffic"
    override val trafficResetConfirmHint = "Clears cumulative counters for all nodes without affecting your active session."
    override val trafficResetDone = "Node traffic history cleared"
    override val trafficTopConnectionsTitle = "Top Active Connections"
    override val trafficViewAllConnections: (Int) -> String = { "View all connections ($it)" }
    override val trafficRangeDay = "Today"
    override val trafficRangeWeek = "7 Days"
    override val trafficRangeMonth = "30 Days"
    override val trafficRankHeader = "Ranking"
    override val trafficTabApps = "Apps"
    override val trafficTabDomains = "Domains"
    override val trafficTabNodes = "Nodes"
    override val trafficNodeScopeHint = "Proxy only"
    override val trafficOtherApps = "System & Other"
    override val trafficAppEmpty = "No app traffic recorded for this period"
    override val trafficDomainEmpty = "No domain traffic recorded for this period"
    override val trafficClearAllTitle = "Clear Traffic History"
    override val trafficClearAllHint = "Clears saved app, domain, and node traffic history without affecting your proxy settings."
    override val trafficClearAllDone = "Traffic history cleared"
    override val routingProfileLabel = "Routing Profile"
    override val routingProfileDefaultName = "Default"
    override val routingProfileFollowGlobal = "Follow Global"
    override val routingProfileManageTitle = "Manage Routing Profiles"
    override val routingProfileNewTitle = "New Routing Profile"
    override val routingProfileEditTitle = "Edit Routing Profile"
    override val routingProfileDuplicate = "Duplicate"
    override val routingProfileDefaultOutbound = "Fallback Outbound"
    override val routingProfileDeleteTitle = "Delete Routing Profile"
    override val routingProfileDeleteHint = "Deletes all rules in this profile. Subscriptions using it will revert to Follow Global."
    override val routingProfileRuleCount: (Int) -> String = { if (it == 1) "1 rule" else "$it rules" }
    override val subRoutingProfileLabel = "Routing Profile"
    override val ruleAppsSection = "App Routing"
    override val ruleSelectApps = "Select Apps"
    override val ruleSelectedAppsCount: (Int) -> String = { "$it selected" }
    override val ruleNoAppsSelected = "None"
    override val ruleManualPackagesLabel = "Package Names (Optional)"
    override val ruleAppBypassWarning = "Some selected apps are currently bypassed by VPN Per-App Proxy and won't hit routing rules."
    override val ruleRemoveFromBypass = "Remove Bypass"
    override val connRouteViaTitle = "Route Connection"
    override val connRouteByApp = "By App"
    override val connRouteByDomain = "By Domain"
    override val connRouteTargetLabel = "Target Outbound"
    override val connRouteAdded: (String) -> String = { "Routing rule added: $it" }
    override val ruleSetsManagerTitle = "Rule Sets"
    override val ruleSetsInstalledSection = "Installed Rule Sets"
    override val ruleSetsCatalogSection = "Recommended Catalog"
    override val ruleSetsAddCustom = "Add Custom"
    override val ruleSetsBundledTag = "Built-in"
    override val ruleSetsReadyTag = "Ready"
    override val ruleSetsMissingTag = "Not Downloaded"
    override val ruleSetsDownloadBtn = "Download"
    override val ruleSetsDownloaded: (String) -> String = { "Downloaded rule set: $it" }
    override val ruleSetsDeleted: (String) -> String = { "Removed rule set: $it" }
    override val ruleSetsCustomTagLabel = "Rule-Set Tag"
    override val ruleSetsCustomNameLabel = "Display Name (Optional)"
    override val ruleSetsCustomUrlLabel = "Remote URL (.srs / .json)"
    override val ruleSetsCustomFormatLabel = "Format"
    override val ruleSetsDeleteTitle = "Remove Rule Set"
    override val ruleSetsDeleteHint = "Removes the cached local file. Rules referencing this tag will no longer match it."
    override val localProxyDialogTitle = "Local Proxy"
    override val localProxyAddressLabel = "Proxy Address"
    override val localProxyCopyHttp = "Copy HTTP"
    override val localProxyCopySocks = "Copy SOCKS5"
    override val localProxySaved = "Local proxy settings updated"
    override val shortcutStartProxy = "Start Proxy"
    override val shortcutStopProxy = "Stop Proxy"
    override val shortcutProxyStarted = "Proxy started"
    override val shortcutProxyStopped = "Proxy stopped"
    override val shortcutScanQr = "Scan QR"
    override val shortcutConnections = "Connections"
    override val autoCheckUpdateTitle = "Automatic Update Checks"
    override val updatePromptTitle = "Update Available"
    override val updatePromptReadyTitle = "Update Ready to Install"
    override val updatePromptLater = "Later"
    override val updatePromptSkip = "Skip This Version"
    override val updatePromptAction = "Update Now"
    override val updatePromptInstallAction = "Install Now"
    override val updatePromptNoNotes = "Includes stability and experience improvements."
    override val dashboardStyleTitle = "Home Style"
    override val dashboardStyleClassic = "Classic Cards"
    override val dashboardStyleLandmark = "Landmark"
    override val dashboardStyleFocus = "Focus Prism"
    override val dashboardStyleCompact = "Minimal List"
    override val tapToConnect = "Tap to connect"
    override val tapToDisconnect = "Tap to disconnect"
    override val connectionsLiveLabel = "Live now"
    override val connectionsIdleLabel = "Idle"
    override val toolsTodayTrafficSub = "Today"
    override val toolsRuleSetsTitle = "Rule Sets"
    override val toolsRuleSetsCount: (Int) -> String = { "$it sets" }
    override val toolsUpdatesTitle = "App & Core Updates"
    override val toolsRoutingSection = "Routing & Split"
    override val toolsServicesSection = "Network Services"
    override val toolsSystemSection = "System & Data"
    override val dashboardActionConnect = "Connect"
    override val dashboardActionDisconnect = "Disconnect"
    override val dashboardDurationLabel = "Duration"
    override val dashboardIntakeLabel = "Mode"
    override val dashboardProtocolLabel = "Protocol"
    override val dashboardNodeRowLabel = "Node"
    override val dashboardEgressRowLabel = "Egress"
    override val dashboardModeRowLabel = "Routing"
    override val trafficFilterProxy = "Include Proxy"
    override val trafficFilterDirect = "Include Direct"
    override val trafficFilterMinTitle = "Hide Below"
    override val trafficFilterUnlimited = "No limit"
    override val trafficFilterCustomValue = "Custom threshold"
    override val showSystemApps = "System Apps"
    override val tailscaleTitle = "Tailscale"
    override val tailscaleTabStatus = "Status & Devices"
    override val tailscaleTabSettings = "Settings"
    override val tailscaleOff = "Off"
    override val tailscaleIdle = "On Start"
    override val tailscaleConnecting = "Connecting"
    override val tailscaleNeedsLogin = "Sign-In Required"
    override val tailscaleNeedsApproval = "Pending Approval"
    override val tailscaleConnected = "Connected"
    override val tailscaleFailed = "Failed"
    override val tailscaleEnableBtn = "Enable Tailscale"
    override val tailscaleEnableLabel = "Enable Tailscale"
    override val tailscaleEnableHint = "Connect directly to devices in your tailnet with MagicDNS, subnet routes, and exit nodes."
    override val tailscaleStartHint = "Tailscale connects automatically once the proxy core is running."
    override val tailscaleConnectingDesc = "Fetching network map from the coordination server."
    override val tailscaleSignInTitle = "Sign in to Tailscale"
    override val tailscaleSignInDesc = "Complete sign-in in your browser and this device will connect automatically."
    override val tailscaleOpenBrowserLogin = "Sign in via Browser"
    override val tailscaleCopyLoginLink = "Copy Sign-In Link"
    override val tailscaleApprovalTitle = "Waiting for Approval"
    override val tailscaleApprovalDesc = "Signed in. This device will connect once approved in your admin console."
    override val tailscaleFailedHint = "Check your network connection, detour proxy, or custom control server URL."
    override val tailscaleTunOffNote = "In proxy-only mode, only apps routed through the local proxy can reach your tailnet."
    override val tailscaleSubnetBypassNote = "When LAN Bypass is enabled, 10.0.0.0/8 and 192.168.0.0/16 subnet routes bypass VPN."
    override val tailscaleExitNodeLabel = "Exit Node"
    override val tailscaleExitNodeNone = "None"
    override val tailscaleExitNodeNoneAvailable = "No exit nodes available"
    override val tailscaleExitNodeNote = "Exit nodes apply to traffic routed to Tailscale via routing rules."
    override val tailscaleSavedExitLabel: (String) -> String = { "Saved exit node: $it" }
    override val tailscaleCurrentExitBadge = "Current Exit"
    override val tailscaleExitOptionBadge = "Exit Node"
    override val tailscaleThisDevice = "This Device"
    override val tailscaleDeviceName = "Device Name"
    override val tailscaleMagicDnsLabel = "MagicDNS"
    override val tailscaleOnlineSection: (Int) -> String = { "Online ($it)" }
    override val tailscaleOfflineSection: (Int) -> String = { "Offline ($it)" }
    override val tailscaleNoPeers = "No other devices in this tailnet"
    override val tailscaleSearchPeersHint = "Search device name, IP, or OS…"
    override val tailscaleNoMatchingPeers = "No matching devices"
    override val tailscaleShowMorePeers: (Int) -> String = { "Show more ($it remaining)" }
    override val tailscaleCollapsePeers = "Collapse"
    override val tailscalePeerOsLabel = "OS"
    override val tailscalePeerLastSeenLabel = "Last Seen"
    override val tailscalePeerKeyExpiryLabel = "Key Expiry"
    override val tailscalePingBtn = "Ping Peer"
    override val tailscalePinging = "Pinging…"
    override val tailscalePingDirect: (Int) -> String = { "Direct $it ms" }
    override val tailscalePingRelayed: (String, Int) -> String = { via, ms ->
        if (via.isNotBlank()) "Relayed via $via · $ms ms" else "Relayed · $ms ms"
    }
    override val tailscaleDetourSection = "Control Plane Proxy"
    override val tailscaleDetourDirect = "Direct"
    override val tailscaleDetourProxy = "Follow Proxy"
    override val tailscaleDetourNote = "Applies only to Tailscale coordination and DERP relays; use Follow Proxy on restricted networks."
    override val tailscaleHostnameLabel = "Hostname"
    override val tailscaleHostnameHint = "Leave empty to use this device's model name"
    override val tailscaleEphemeralLabel = "Ephemeral Device"
    override val tailscaleRoutingSection = "Routing"
    override val tailscaleAcceptRoutesLabel = "Accept Subnet Routes"
    override val tailscaleExitLanLabel = "Allow LAN via Exit Node"
    override val tailscaleSignInSection = "Sign-In & Server"
    override val tailscaleControlUrlLabel = "Control Server"
    override val tailscaleControlUrlHint = "Leave empty for official Tailscale, or enter a custom Headscale URL"
    override val tailscaleControlUrlInvalid = "Control URL must be a valid http:// or https:// address"
    override val tailscaleAuthKeyLabel = "Auth Key"
    override val tailscaleAuthKeyHint = "Optional, stored locally only (excluded from cloud sync & backup); leave empty for browser sign-in"
    override val tailscaleSettingsSaved = "Tailscale settings saved"
    override val tailscaleSignOutBtn = "Sign Out"
    override val tailscaleSignOutTitle = "Sign out of Tailscale?"
    override val tailscaleSignOutHint = "This device will leave the tailnet and clear any local auth key. You will need to sign in again."
    override val tailscaleSignOutDone = "Signed out of Tailscale"
    override val tailscaleOutboundLabel = "Tailscale"
    override val tailscaleNetworkSection = "Network"
    override val tailscaleAdvancedSection = "Device & Server"
    override val tailscaleAutoValue = "Auto"
    override val tailscaleOfficialServer = "Official"
    override val tailscaleConfiguredValue = "Configured"
    override val tailscaleNotSetValue = "Not Set"
    override val tailscaleNotLoadedInConfig = "Not loaded in current config"
    override val tailscaleNotLoadedDesc = "The active runtime config (such as a full custom JSON) does not include a Tailscale endpoint."
    override val tailscaleUseBrowserLogin = "Switch to Browser Login"
    override val tailscaleRetryLogin = "Retry Login Link"
    override val tailscaleSwitchToProxyDetour = "Use Proxy Detour"
    override val tailscaleAuthKeyWaitingHint = "Auth key did not sign in. It may be expired or the control server is unreachable."
    override val tailscaleFetchingAuthUrlHint = "Requesting browser sign-in link from control server…"
    override val tailscaleDirectDetourHint = "Using Direct detour. Switch Control Plane Proxy to Follow Proxy if sign-in stays pending."
    override val tailscaleResetLoginBtn = "Reset Sign-In State"
    override val syncModulesSection = "Sync Modules"
    override val syncDetailsSection = "Sync Details"
    override val syncModSubscriptions = "Subscriptions & Nodes"
    override val syncModPolicyGroups = "Policy Groups"
    override val syncModRouting = "Routing Profiles & Rules"
    override val syncModCustomRuleSets = "Custom Rule-Sets"
    override val syncModProxyNetwork = "Core & DNS Settings"
    override val syncModPerApp = "Per-App List"
    override val syncModAppearance = "Appearance & Preferences"
    override val syncBadgeChanged = "Changed"
    override val syncBadgeSynced = "Synced"
    override val syncBadgeIncompatible = "Other OS"
    override val syncBadgeAbsent = "Not in Cloud"
    override val syncSelectAll = "Select All"
    override val syncTestConnection = "Test"
    override val syncConnectionOk = "WebDAV connected"
    override val tunSettingsTitle = "TUN Settings"
    override val tunIpv6Title = "TUN IPv6"
    override val tunRoutingSection = "Routing"
    override val tunBypassPrivateTitle = "Bypass Private Subnets"
    override val tunPrivateCidrsTitle = "Private Subnets"
    override val tunPrivateCidrsEmpty = "Not set"
    override val tunAllowBypassVpnTitle = "Allow Bypass VPN"
    override val tunAddressSection = "TUN Address"
    override val tunInet4Title = "TUN IPv4 Address"
    override val tunInet6Title = "TUN IPv6 Address"
    override val tunMtuInvalid = "MTU must be an integer between 1280 and 9000"
    override val tunCidrInvalid = "Invalid CIDR entry. Use comma-separated CIDRs such as 10.0.0.0/8."
    override val tunInet4Invalid = "Enter a valid IPv4 host CIDR (/8–/30, excluding network and broadcast)."
    override val tunInet6Invalid = "Enter a valid IPv6 host CIDR (/64–/126)."
    override val tunResetDefaultsTitle = "Reset TUN Defaults"
    override val tunResetDefaultsHint = "Restore default MTU, stack, private subnets, and TUN addresses."
    override val tunResetDefaultsConfirm = "Reset"
    override val tunDefaultsRestored = "TUN defaults restored"
    override val routingReorderTitle = "Reorder Rules"
    override val routingReorderDone = "Done"
    override val routingReorderHint = "Drag handles to adjust rule matching priority"
}

fun resolveStrings(language: AppLanguage): HacBoxStrings = when (language) {
    AppLanguage.ZH_CN -> StringsZhCn
    AppLanguage.ZH_TW -> StringsZhTw
    AppLanguage.EN -> StringsEn
    AppLanguage.SYSTEM -> {
        val locale = Locale.getDefault()
        if (locale.language.equals("zh", ignoreCase = true)) {
            val country = locale.country.uppercase(Locale.US)
            val script = locale.script.uppercase(Locale.US)
            if (script == "HANT" || country in setOf("TW", "HK", "MO")) StringsZhTw else StringsZhCn
        } else {
            StringsEn
        }
    }
}

val LocalStrings = staticCompositionLocalOf<HacBoxStrings> { StringsZhCn }
