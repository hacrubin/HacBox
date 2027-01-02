//! Unified off-thread command enum bridging Rune UI handlers and tray actions
//! to `hacbox-core-client`, `hacbox-updater`, and OS runtimes.

use std::path::PathBuf;
use std::sync::mpsc::Sender;

use hacbox_core_client::{
    AgentPermission, AppSettings, CoreStatus, PerAppEntry, PolicyGroup, ProxyGroup, ProxyProfile,
    RoutingProfile, RoutingRule, RuleSetEntry, TailscaleConfig,
};
use hacbox_updater::AutoCheckTrigger;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum McpTransport {
    Local,
    Tailnet,
    Funnel,
}

impl McpTransport {
    pub fn name(self) -> &'static str {
        match self {
            Self::Local => "local",
            Self::Tailnet => "tailnet",
            Self::Funnel => "funnel",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RemoteMcpUpdate {
    Enable(McpTransport, bool),
    Port(McpTransport, u16),
    Permission(AgentPermission),
    Lease(u16),
}

impl RemoteMcpUpdate {
    pub fn params(self) -> serde_json::Value {
        use serde_json::json;
        match self {
            Self::Enable(McpTransport::Funnel, true) => {
                json!({"funnelEnabled": true, "confirmFunnel": true})
            }
            Self::Enable(target, enabled) => json!({(format!("{}Enabled",target.name())):enabled}),
            Self::Port(target, port) => json!({(format!("{}Port",target.name())):port}),
            Self::Permission(level) => json!({"permission":level,"leaseMinutes":0}),
            Self::Lease(minutes) => json!({"permission":"readonly","leaseMinutes":minutes}),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MacNetworkAction {
    Register,
    Remove,
    Enable,
    ApplyPreset,
}

pub fn mac_network_in_use(status: &CoreStatus) -> bool {
    // A saved TUN preset must not prevent reauthorization after an update.
    status.tun_active || status.system_proxy_active
}

/// The dashboard previews the same change the worker applies to its latest snapshot.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ProxyMode {
    System,
    Tun,
    Transparent,
}

impl ProxyMode {
    pub fn enabled(self, settings: &AppSettings) -> bool {
        match self {
            Self::System => settings.system_proxy_enabled,
            Self::Tun => settings.tun_enabled,
            Self::Transparent => settings.win_bridge_enabled,
        }
    }

    pub fn any_enabled(settings: &AppSettings) -> bool {
        settings.system_proxy_enabled || settings.tun_enabled || settings.win_bridge_enabled
    }

    /// TUN and transparent proxy replace one another in a single settings update.
    pub fn set(self, settings: &mut AppSettings, enabled: bool) -> &'static [&'static str] {
        match self {
            Self::Tun if enabled && settings.win_bridge_enabled => {
                settings.tun_enabled = true;
                settings.win_bridge_enabled = false;
                &["tunEnabled", "winBridgeEnabled"]
            }
            Self::Transparent if enabled && settings.tun_enabled => {
                settings.win_bridge_enabled = true;
                settings.tun_enabled = false;
                &["winBridgeEnabled", "tunEnabled"]
            }
            _ if self.enabled(settings) == enabled => &[],
            Self::System => {
                settings.system_proxy_enabled = enabled;
                &["systemProxyEnabled"]
            }
            Self::Tun => {
                settings.tun_enabled = enabled;
                &["tunEnabled"]
            }
            Self::Transparent => {
                settings.win_bridge_enabled = enabled;
                &["winBridgeEnabled"]
            }
        }
    }
}

/// Every user- or lifecycle-initiated asynchronous action executed off the Rune UI thread.
#[derive(Debug, Clone)]
pub enum AppCommand {
    // Core transport & lifecycle
    ReconnectCore,
    RefreshState,
    Connect,
    Disconnect,
    ToggleConnect,
    ReloadCore,
    ResetNetwork,
    PowerEvent {
        event: String,
        source: String,
    },
    CheckConfig {
        config_json: String,
    },
    PreviewConfig {
        override_json: Option<String>,
    },

    // Nodes, groups & subscriptions
    SelectSmart(i64),
    SmartAction {
        reset: bool,
    },
    SelectNode(i64),
    ActivateGroup(i64),
    SaveNode(Box<ProxyProfile>),
    DeleteNode(i64),
    ClearLatencies(i64),
    ResetProfileTraffic,
    DeleteTimedOut(i64),
    DeduplicateNodes(i64),
    BatchExportNodes(i64),
    ExportSingleNode(i64),
    ImportGroupFile {
        path: PathBuf,
        target_group_id: i64,
        import_mode: &'static str,
    },
    ExportGroupFile {
        group_id: i64,
        format: &'static str,
        path: PathBuf,
        include_policies: bool,
    },
    ImportLinks {
        text: String,
        group_id: i64,
        group_name: String,
    },
    ImportQrImageBytes {
        png_bytes: Vec<u8>,
        group_id: i64,
    },
    ImportQrImageFile {
        path: PathBuf,
        group_id: i64,
    },
    StartQrCameraScan {
        group_id: i64,
    },
    StopQrCameraScan,
    AddSubscription {
        url: String,
        name: String,
        import_mode: String,
        user_agent: String,
        auto_update: bool,
        interval_hr: i64,
    },
    ImportRawSubscription {
        name: String,
        content: String,
        import_mode: String,
    },
    UpdateSubscription(i64),
    UpdateAllSubscriptions,
    SaveGroup(Box<ProxyGroup>),
    DeleteGroup(i64),

    // URL latency tests
    TestNode(i64),
    TestNodes(Vec<i64>),
    TestAllNodes(i64),
    CancelUrlTests,

    // Policy groups
    RefreshPolicyGroups,
    SavePolicyGroup {
        group: Box<PolicyGroup>,
        rule_edits: Vec<hacbox_core_client::PolicyRuleEdit>,
    },
    DeletePolicyGroup(i64),
    ReorderPolicyGroups(Vec<i64>),
    ApplyDefaultPolicyGroups {
        language: String,
    },
    SelectGroupMember {
        group_tag: String,
        target_tag: String,
        sub_group_id: i64,
    },
    TestPolicyGroup {
        group_tag: String,
        timeout_ms: u32,
        offline_ids: Option<Vec<i64>>,
    },

    // Routing rules, profiles & rule-sets
    SaveRoutingRule(Box<RoutingRule>),
    SwapRoutingRules(Box<RoutingRule>, Box<RoutingRule>),
    DeleteRoutingRule(i64),
    ToggleRoutingRule {
        rule_id: i64,
        enabled: bool,
    },
    ResetDefaultRules {
        profile_id: String,
    },
    SaveRoutingProfile {
        profile: RoutingProfile,
        seed_default_rules: bool,
    },
    DuplicateRoutingProfile {
        source_id: String,
        name: String,
    },
    DeleteRoutingProfile(String),
    SelectRoutingProfile(String),
    RefreshRuleSets,
    SaveRuleSet(Box<RuleSetEntry>),
    UpdateRuleSet(String),
    DeleteRuleSet(String),
    UpdateAllRuleSets,

    // Per-app proxy, WinBridge & local CLI tool sync
    RefreshInstalledApps {
        force: bool,
    },
    RefreshRunningProcesses,
    RefreshAppBundles {
        force: bool,
        scope: String,
    },
    SyncLocalTool {
        id: String,
        enable: bool,
        scope: String,
    },
    SaveAppProxy {
        enabled: bool,
        bypass_mode: bool,
        entries: Vec<PerAppEntry>,
        bundles: Vec<String>,
    },
    SaveWinBridge {
        enabled: bool,
        entries: Vec<PerAppEntry>,
        bundles: Vec<String>,
    },

    // Traffic, connections, logs & egress IP
    RefreshTrafficStats {
        range: String,
    },
    ResetTrafficStats {
        include_profiles: bool,
    },
    ConnectionsVisibilityChanged(bool),
    RefreshConnections,
    CloseConnection(String),
    CloseAllConnections,
    SetLogStream(bool),
    RefreshRecentLogs,
    ClearLogs,
    InspectEgress {
        force: bool,
        delay_ms: u64,
        retry_step: u8,
    },
    DashboardVisibilityChanged(bool),
    SetEgressTargetGroup(String),
    ScheduleToastDismiss {
        id: u64,
        delay_ms: u64,
    },

    // Tailscale
    RefreshTailscale,
    TailscaleLogin {
        config: TailscaleConfig,
    },
    TailscaleLogout,
    TailscaleSetExitNode {
        stable_id: String,
        exit_node: String,
    },
    TailscalePing {
        peer_ip: String,
        timeout_ms: u32,
    },

    // Cloud sync & backup
    CloudSyncTest {
        url: String,
        username: String,
        password: String,
    },
    CloudSyncInspect,
    CloudSyncUpload {
        modules: Vec<String>,
    },
    CloudSyncDownload {
        modules: Vec<String>,
    },
    ExportBackup,
    ImportBackup {
        json: String,
    },

    RefreshRemoteMcp,
    UpdateRemoteMcp(RemoteMcpUpdate),
    RotateRemoteMcp(&'static str),
    CopyRemoteMcp(&'static str),
    RefreshAgentStatus,
    RotateAgentToken,
    RefreshAgentAudit,
    RollbackAgentAction(String),

    // Settings, modes & privileges
    SaveSettings {
        settings: Box<AppSettings>,
        fields: Vec<String>,
        reload_if_running: bool,
    },
    SetOutboundMode(String),
    ToggleProxyMode(ProxyMode),
    SetProxyMode {
        mode: ProxyMode,
        enabled: bool,
        auto_connect: bool,
        disconnect_if_last: bool,
    },
    ReclaimSystemProxy,
    AuthorizeBridge {
        enable_after: bool,
    },
    ManageMacNetwork {
        action: MacNetworkAction,
    },
    InstallService,
    RetryServiceRecovery,
    CancelServiceRecovery,
    ServiceRecoveryReady(Result<u64, String>),
    UninstallService,
    RefreshPrivilegeStatus,
    SetAutostart(bool),

    // Desktop self-updater
    CheckUpdates {
        silent: bool,
        trigger: AutoCheckTrigger,
    },
    DownloadUpdate,
    PauseUpdate,
    CancelUpdate,
    ApplyUpdate,
    DismissUpdateVersion(String),

    // External URLs, dashboard & window/app lifecycle
    OpenSingBoxDashboard,
    OpenExternalUrl(String),
    OpenDataDir,
    ChangeDataDir {
        target_dir: Option<PathBuf>,
        migrate: bool,
        tailscale_choice: Option<hacbox_platform::data_dir::TailscaleChoice>,
    },
    WindowVisibilityChanged(bool),
    ShowMainWindow,
    HideToTray,
    RelaunchApp,
    QuitApp,
}

/// Thread-safe handle embedded in `HacAppState` so UI handlers can dispatch commands
/// without blocking the UI thread or knowing about transport internals.
#[derive(Clone)]
pub struct CommandBus {
    tx: Option<Sender<AppCommand>>,
}

impl Default for CommandBus {
    fn default() -> Self {
        Self::disconnected()
    }
}

impl CommandBus {
    pub fn new(tx: Sender<AppCommand>) -> Self {
        Self { tx: Some(tx) }
    }

    pub fn disconnected() -> Self {
        Self { tx: None }
    }

    pub fn send(&self, cmd: AppCommand) -> bool {
        self.tx.as_ref().is_some_and(|tx| tx.send(cmd).is_ok())
    }
}
