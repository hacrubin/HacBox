//! Central UI state, navigation/modal models, ring buffers, and guards for HacBox Desktop.

use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};
use std::path::PathBuf;
use std::sync::OnceLock;
use std::time::{SystemTime, UNIX_EPOCH};

use hacbox_core_client::{
    ActiveConnection, AgentAction, AgentStatusSummary, AppBundleInfo, AppSettings, CloudRemoteMeta,
    CoreLogEntry, CoreState, CoreStatsSnapshot, CoreStatus, CoreTransportMode, EgressIpInfo,
    InstalledAppInfo, MAX_RECENT_LOGS, OutboundGroupSnapshot, OverrideConfig, PerAppEntry,
    PolicyGroup, PrivilegeStatus, ProxyGroup, ProxyProfile, RoutingProfile, RoutingRule,
    RuleSetsListResponse, RunningProcessInfo, SnapshotVersionGuard, StateSnapshot,
    SystemProxyCheck, TailscalePingResult, TailscaleStatusSnapshot, TrafficStatsResponse,
    compare_log_entries,
};
use hacbox_platform::PlatformKind;
use hacbox_ui::{
    DashboardStyleKind, HacTheme, Locale, PRISM_SIDEBAR_FOLD_BREAKPOINT,
    PRISM_TOOLS_SPLIT_BREAKPOINT, PrimaryNavItem, SidebarMode, ToastTone, UiStrings, format_speed,
    strings,
};
use hacbox_updater::DesktopUpdateState;
use rune::{LiveText, RenderTier, RendererKind, TextEdit, Tx};
use rune_kit::SelectState;

use crate::commands::{AppCommand, CommandBus};
use crate::renderer::{RendererMode, RendererOverride};

pub const TRAFFIC_HISTORY_CAPACITY: usize = 60;
pub const MAX_TOASTS: usize = 4;

/// Returns the current wall-clock Unix timestamp in milliseconds.
pub fn current_unix_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct ConnectionRate {
    pub up_rate: u64,
    pub down_rate: u64,
}

#[derive(Debug, Clone, Copy, Default)]
pub struct ConnectionRateSample {
    pub upload: i64,
    pub download: i64,
    pub sampled_at_ms: i64,
}

#[derive(Debug, Clone)]
pub struct ConnectionDetailState {
    pub id: String,
    pub snapshot: ActiveConnection,
    pub up_rate: u64,
    pub down_rate: u64,
    pub closed: bool,
    pub closed_at_ms: Option<i64>,
}

/// Shared [`rune::LiveText`] handles bound to the Sidebar speed readout and Tools Hub active
/// connection counter so 1s `CoreEvent::Stats` ticks update those labels in place without
/// triggering full-shell element tree rebuilds while viewing non-Dashboard pages.
#[derive(Clone)]
pub struct LiveStatsHandles {
    pub down_speed: LiveText,
    pub up_speed: LiveText,
    pub active_connections: LiveText,
    pub log_count: LiveText,
}

impl Default for LiveStatsHandles {
    fn default() -> Self {
        Self::new()
    }
}

impl LiveStatsHandles {
    pub fn new() -> Self {
        Self {
            down_speed: LiveText::new("0 B/s"),
            up_speed: LiveText::new("0 B/s"),
            active_connections: LiveText::new("0"),
            log_count: LiveText::new("0"),
        }
    }

    /// Publishes the latest stats snapshot to all bound `LiveText` handles (`set_instant` is a
    /// zero-wake no-op when the formatted string is unchanged).
    pub fn publish(&self, stats: &CoreStatsSnapshot) {
        let down = format_speed(stats.downlink_rate.max(0) as u64);
        let up = format_speed(stats.uplink_rate.max(0) as u64);
        let conns = stats.active_connections.max(0).to_string();
        self.down_speed.set_instant(down);
        self.up_speed.set_instant(up);
        self.active_connections.set_instant(conns);
        if let Some(lc) = stats.log_count {
            self.log_count.set_instant(lc.to_string());
        }
    }

    pub fn set_log_count(&self, count: usize) {
        self.log_count.set_instant(count.to_string());
    }
}

/// CLI flags parsed once at startup (`--silent`/`--start-minimized`, `--show`, `--data-dir <path>`,
/// `--renderer auto|gpu|cpu`).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct LaunchOptions {
    pub login: bool,
    pub start_minimized: bool,
    pub force_show: bool,
    pub data_dir_override: Option<PathBuf>,
    pub renderer_override: Option<RendererMode>,
}

impl LaunchOptions {
    pub fn from_env() -> Self {
        let relaunch_after_present =
            std::env::var_os("RUNE_RELAUNCH_AFTER").is_some_and(|v| !v.is_empty());
        Self::parse_args_with_relaunch(std::env::args().skip(1), relaunch_after_present)
    }

    pub fn parse_args<I, S>(args: I) -> Self
    where
        I: IntoIterator<Item = S>,
        S: AsRef<str>,
    {
        Self::parse_args_with_relaunch(args, false)
    }

    /// Parses CLI launch arguments and forces the main window visible when Rune relaunched the
    /// process via `AppHandle::relaunch()` (`RUNE_RELAUNCH_AFTER=<old_pid>`), so an in-app
    /// restart triggered after an autostart (`--start-minimized` / `--silent`) session never
    /// vanishes back into the system tray.
    pub fn parse_args_with_relaunch<I, S>(args: I, relaunch_after_present: bool) -> Self
    where
        I: IntoIterator<Item = S>,
        S: AsRef<str>,
    {
        let mut opts = Self::default();
        let mut iter = args.into_iter();
        while let Some(arg) = iter.next() {
            let a = arg.as_ref().trim();
            match a {
                "--silent" | "--start-minimized" => opts.start_minimized = true,
                "--show" => opts.force_show = true,
                "--login" => opts.login = true,
                "--data-dir" => {
                    if let Some(val) = iter.next() {
                        let p = val.as_ref().trim();
                        if !p.is_empty() {
                            opts.data_dir_override = Some(PathBuf::from(p));
                        }
                    }
                }
                "--renderer" => {
                    if let Some(val) = iter.next()
                        && let Some(mode) = RendererMode::parse_flag(val.as_ref())
                    {
                        opts.renderer_override = Some(mode);
                    }
                }
                _ => {
                    if let Some(rest) = a.strip_prefix("--data-dir=") {
                        let p = rest.trim();
                        if !p.is_empty() {
                            opts.data_dir_override = Some(PathBuf::from(p));
                        }
                    } else if let Some(rest) = a.strip_prefix("--renderer=")
                        && let Some(mode) = RendererMode::parse_flag(rest)
                    {
                        opts.renderer_override = Some(mode);
                    }
                }
            }
        }
        if relaunch_after_present {
            opts.force_show = true;
        }
        opts
    }

    pub fn is_isolated_test_run(&self) -> bool {
        self.data_dir_override.is_some()
    }

    pub fn isolates_macos_proxy(&self, platform: PlatformKind) -> bool {
        platform == PlatformKind::MacOS && self.is_isolated_test_run()
    }
}

/// Primary sidebar navigation pages (all 15 HacBox Desktop screens).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
pub enum NavPage {
    #[default]
    Dashboard,
    Proxies,
    PolicyGroups,
    Profiles,
    Routing,
    WinBridge,
    AppProxy,
    TrafficStats,
    Connections,
    Logs,
    SingBoxDashboard,
    Tailscale,
    CloudSync,
    Settings,
    Updates,
}

impl NavPage {
    pub const ALL: [Self; 15] = [
        Self::Dashboard,
        Self::Proxies,
        Self::PolicyGroups,
        Self::Profiles,
        Self::Routing,
        Self::WinBridge,
        Self::AppProxy,
        Self::TrafficStats,
        Self::Connections,
        Self::Logs,
        Self::SingBoxDashboard,
        Self::Tailscale,
        Self::CloudSync,
        Self::Settings,
        Self::Updates,
    ];

    pub const fn key(self) -> &'static str {
        match self {
            Self::Dashboard => "nav-dashboard",
            Self::Proxies => "nav-proxies",
            Self::PolicyGroups => "nav-policy-groups",
            Self::Profiles => "nav-profiles",
            Self::Routing => "nav-routing",
            Self::WinBridge => "nav-win-bridge",
            Self::AppProxy => "nav-app-proxy",
            Self::TrafficStats => "nav-traffic-stats",
            Self::Connections => "nav-connections",
            Self::Logs => "nav-logs",
            Self::SingBoxDashboard => "nav-singbox-dashboard",
            Self::Tailscale => "nav-tailscale",
            Self::CloudSync => "nav-cloud-sync",
            Self::Settings => "nav-settings",
            Self::Updates => "nav-updates",
        }
    }

    pub const fn glyph(self) -> &'static str {
        match self {
            Self::Dashboard => "DB",
            Self::Proxies => "PX",
            Self::PolicyGroups => "PG",
            Self::Profiles => "SB",
            Self::Routing => "RT",
            Self::WinBridge => "WB",
            Self::AppProxy => "AP",
            Self::TrafficStats => "TR",
            Self::Connections => "CN",
            Self::Logs => "LG",
            Self::SingBoxDashboard => "SD",
            Self::Tailscale => "TS",
            Self::CloudSync => "CS",
            Self::Settings => "ST",
            Self::Updates => "UP",
        }
    }

    pub fn label(self, s: &'static UiStrings) -> &'static str {
        match self {
            Self::Dashboard => s.nav_dashboard,
            Self::Proxies => s.nav_proxies,
            Self::PolicyGroups => s.nav_policy_groups,
            Self::Profiles => s.nav_profiles,
            Self::Routing => s.nav_routing,
            Self::WinBridge => s.nav_win_bridge,
            Self::AppProxy => s.tun_app_proxy_title,
            Self::TrafficStats => s.nav_traffic,
            Self::Connections => s.nav_connections,
            Self::Logs => s.nav_logs,
            Self::SingBoxDashboard => s.nav_singbox_dashboard,
            Self::Tailscale => s.nav_tailscale,
            Self::CloudSync => s.nav_cloud_sync,
            Self::Settings => s.nav_settings,
            Self::Updates => s.nav_updates,
        }
    }

    /// True when this page belongs inside the Tools `PrismSplitWorkspace` master-detail hub.
    pub const fn is_tool_hub_member(self) -> bool {
        matches!(
            self,
            Self::Routing
                | Self::WinBridge
                | Self::AppProxy
                | Self::TrafficStats
                | Self::Connections
                | Self::Logs
                | Self::SingBoxDashboard
                | Self::Tailscale
                | Self::CloudSync
                | Self::Settings
                | Self::Updates
        )
    }

    /// Maps every deep-link `NavPage` to its 4 primary Electron sidebar destinations.
    /// Per Electron `Sidebar.tsx:100-102`, ALL tool sub-pages (including standalone Settings)
    /// highlight `Tools` so the sidebar never loses its active tab indicator.
    pub const fn primary_nav(self) -> PrimaryNavItem {
        match self {
            Self::Dashboard => PrimaryNavItem::Dashboard,
            Self::Proxies | Self::PolicyGroups => PrimaryNavItem::Proxies,
            Self::Profiles => PrimaryNavItem::Profiles,
            Self::Routing
            | Self::WinBridge
            | Self::AppProxy
            | Self::TrafficStats
            | Self::Connections
            | Self::Logs
            | Self::SingBoxDashboard
            | Self::Tailscale
            | Self::CloudSync
            | Self::Settings
            | Self::Updates => PrimaryNavItem::Tools,
        }
    }
}

/// Active tab inside `UpdatesPage` (`软件更新` | `内核与规则`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
pub enum UpdateTab {
    #[default]
    App,
    Core,
}

/// Starter setup preset selectable in Step 2 of the 2-step `OnboardingDialog`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
pub enum OnboardingPreset {
    #[default]
    SysAndBridge,
    SysOnly,
    LocalOnly,
    TunOnly,
}

/// HacBox's 4 Dashboard visual styles (parity with `DashboardStylesDesktop.tsx`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
pub enum DashboardStyle {
    #[default]
    Landmark,
    Classic,
    Focus,
    Compact,
}

impl DashboardStyle {
    pub const ALL: [Self; 4] = [Self::Landmark, Self::Classic, Self::Focus, Self::Compact];

    pub const fn as_code(self) -> &'static str {
        match self {
            Self::Landmark => "landmark",
            Self::Classic => "classic",
            Self::Focus => "focus",
            Self::Compact => "compact",
        }
    }

    pub fn from_code(raw: &str) -> Self {
        match raw.trim().to_ascii_uppercase().as_str() {
            "CLASSIC" | "BENTO" => Self::Classic,
            "FOCUS" | "MINIMAL" => Self::Focus,
            "COMPACT" => Self::Compact,
            _ => Self::Landmark,
        }
    }

    pub const fn from_kind(kind: DashboardStyleKind) -> Self {
        match kind {
            DashboardStyleKind::Landmark => Self::Landmark,
            DashboardStyleKind::Bento => Self::Classic,
            DashboardStyleKind::Minimal => Self::Focus,
            DashboardStyleKind::Compact => Self::Compact,
        }
    }

    pub const fn to_kind(self) -> DashboardStyleKind {
        match self {
            Self::Landmark => DashboardStyleKind::Landmark,
            Self::Classic => DashboardStyleKind::Bento,
            Self::Focus => DashboardStyleKind::Minimal,
            Self::Compact => DashboardStyleKind::Compact,
        }
    }

    pub fn label(self, s: &'static UiStrings) -> &'static str {
        match self {
            Self::Landmark => s.dashboard_style_landmark,
            Self::Classic => s.dashboard_style_classic,
            Self::Focus => s.dashboard_style_focus,
            Self::Compact => s.dashboard_style_compact,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct NodeEditorDraft {
    pub id: i64,
    pub group_id: i64,
    pub name: String,
    pub protocol: String,
    pub server: String,
    pub server_port: String,
    pub uuid_or_password: String,
    pub password: String,
    pub username: String,
    pub method: String,
    pub transport: String,
    pub tls_enabled: bool,
    pub sni: String,
    pub allow_insecure: bool,
    pub raw_sing_box_json: String,
    // Extended 23-protocol, Reality/ECH/uTLS, Transport, Multiplex & Upstream fields
    pub alpn: String,
    pub reality_enabled: bool,
    pub reality_public_key: String,
    pub reality_short_id: String,
    pub detour_ref: String,
    pub flow: String,
    pub security: String,
    pub utls_fingerprint: String,
    pub ech_enabled: bool,
    pub mux_enabled: bool,
    pub mux_protocol: String,
    pub mux_padding: bool,
    pub obfs_type: String,
    pub congestion_control: String,
    pub udp_relay_mode: String,
    pub zero_rtt_handshake: bool,
    pub ss_plugin: String,
    pub xhttp_mode: String,
    pub wg_amnezia_open: bool,
    pub tls_open: bool,
    pub mux_open: bool,
    pub extra: BTreeMap<String, serde_json::Value>,
}

fn extra_str(extra: &BTreeMap<String, serde_json::Value>, key: &str) -> String {
    if let Some(items) = extra.get(key).and_then(|v| v.as_array()) {
        return items
            .iter()
            .map(|v| {
                v.as_str()
                    .map(str::to_owned)
                    .unwrap_or_else(|| v.to_string())
            })
            .collect::<Vec<_>>()
            .join(", ");
    }
    extra
        .get(key)
        .and_then(|v| {
            v.as_str()
                .map(ToOwned::to_owned)
                .or_else(|| v.as_i64().map(|n| n.to_string()))
                .or_else(|| v.as_u64().map(|n| n.to_string()))
        })
        .unwrap_or_default()
}

fn extra_bool(extra: &BTreeMap<String, serde_json::Value>, key: &str) -> bool {
    extra.get(key).and_then(|v| v.as_bool()).unwrap_or(false)
}

impl NodeEditorDraft {
    pub fn from_profile(p: &ProxyProfile) -> Self {
        let mut extra = p.config.extra.clone();
        for (legacy, key) in [
            ("wsHost", "transportHost"),
            ("wsPath", "transportPath"),
            ("wsMaxEarlyData", "wsEarlyData"),
            ("wsEarlyDataHeaderName", "wsEarlyDataHeader"),
            ("privateKey", "wgPrivateKey"),
            ("peerPublicKey", "wgPeerPublicKey"),
            ("preSharedKey", "wgPreSharedKey"),
            ("localAddress", "wgLocalAddresses"),
            ("reserved", "wgReserved"),
            ("mtu", "wgMtu"),
        ] {
            if let Some(value) = extra.remove(legacy) {
                extra.entry(key.to_owned()).or_insert(value);
            }
        }
        Self {
            id: p.id,
            group_id: p.group_id,
            name: p.name.clone(),
            protocol: p.protocol.clone(),
            server: p.config.server.clone(),
            server_port: p.config.server_port.to_string(),
            uuid_or_password: if matches!(
                p.protocol.as_str(),
                "TUIC" | "JUICITY" | "VMESS" | "VLESS"
            ) {
                p.config.uuid.clone()
            } else {
                p.config.password.clone()
            }
            .unwrap_or_default(),
            password: p.config.password.clone().unwrap_or_default(),
            username: p.config.username.clone().unwrap_or_default(),
            method: p.config.method.clone().unwrap_or_default(),
            transport: p.config.transport.clone().unwrap_or_default(),
            tls_enabled: p.config.tls_enabled.unwrap_or(false),
            sni: p.config.sni.clone().unwrap_or_default(),
            allow_insecure: p.config.allow_insecure.unwrap_or(false),
            raw_sing_box_json: p.config.raw_sing_box_json.clone().unwrap_or_default(),
            alpn: p
                .config
                .alpn
                .as_ref()
                .map(|v| v.join(", "))
                .unwrap_or_default(),
            reality_enabled: p.config.reality_enabled.unwrap_or(false),
            reality_public_key: p.config.reality_public_key.clone().unwrap_or_default(),
            reality_short_id: p.config.reality_short_id.clone().unwrap_or_default(),
            detour_ref: p.config.detour_ref.clone().unwrap_or_default(),
            flow: extra_str(&extra, "flow"),
            security: {
                let s = extra_str(&extra, "security");
                if s.is_empty() { "auto".into() } else { s }
            },
            utls_fingerprint: extra_str(&extra, "utlsFingerprint"),
            ech_enabled: extra_bool(&extra, "echEnabled"),
            mux_enabled: extra_bool(&extra, "muxEnabled"),
            mux_protocol: {
                let m = extra_str(&extra, "muxProtocol");
                if m.is_empty() { "h2mux".into() } else { m }
            },
            mux_padding: extra_bool(&extra, "muxPadding"),
            obfs_type: extra_str(&extra, "obfsType"),
            congestion_control: {
                let c = extra_str(&extra, "congestionControl");
                if c.is_empty() { "bbr".into() } else { c }
            },
            udp_relay_mode: {
                let u = extra_str(&extra, "udpRelayMode");
                if u.is_empty() { "native".into() } else { u }
            },
            zero_rtt_handshake: extra_bool(&extra, "zeroRttHandshake"),
            ss_plugin: extra_str(&extra, "plugin"),
            xhttp_mode: {
                let x = extra_str(&extra, "xhttpMode");
                if x.is_empty() { "auto".into() } else { x }
            },
            wg_amnezia_open: false,
            tls_open: p.config.tls_enabled.unwrap_or(false)
                || p.config.reality_enabled.unwrap_or(false),
            mux_open: extra_bool(&extra, "muxEnabled"),
            extra,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct ChainEditorDraft {
    pub id: i64,
    pub group_id: i64,
    pub name: String,
    pub hops: Vec<String>,
    pub picking_hop_index: Option<usize>,
    pub hop_picker_scope: i64,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Default)]
pub struct ImportDraft {
    pub text: String,
    pub group_id: i64,
    pub group_name: String,
    pub subscription_url: String,
    pub import_mode: String,
    pub user_agent: String,
    pub auto_update: bool,
    pub auto_update_interval_hr: i64,
    /// Explicit starting tab: `0` = Subscription URL, `1` = Paste Import, `2` = Local Group.
    pub initial_tab: Option<usize>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum QrCameraPhase {
    #[default]
    Idle,
    Opening,
    Streaming,
    Unavailable,
    PermissionDenied,
    Error,
}

#[derive(Debug, Clone, Default)]
pub struct QrImportDraft {
    pub group_id: i64,
    /// `0` = Image / Clipboard, `1` = Live Camera Scan
    pub tab: usize,
    pub stage: Option<String>,
    pub error: Option<String>,
    pub camera_phase: QrCameraPhase,
    pub camera_error: Option<String>,
    pub camera_session: u64,
}

#[derive(Debug, Clone, Default)]
pub struct GroupEditorDraft {
    pub id: i64,
    pub name: String,
    pub group_type: String,
    pub subscription_url: String,
    pub import_mode: String,
    pub auto_update: bool,
    pub auto_update_interval_hr: i64,
    pub user_agent: String,
    pub user_agent_preset: String,
    pub routing_profile_id: String,
}

impl GroupEditorDraft {
    pub fn from_group(g: &ProxyGroup) -> Self {
        let ua = g.user_agent.clone().unwrap_or_default();
        let ua_preset = match ua.trim() {
            "" => "default".to_string(),
            "clash-verge/v2.0.0" | "clash-verge" => "clash-verge".to_string(),
            "sing-box" => "sing-box".to_string(),
            "v2rayN/7.0" | "v2rayN" => "v2rayN".to_string(),
            _ => "custom".to_string(),
        };
        let import_mode = match g.import_mode.as_deref().map(str::trim) {
            Some(m) if m.eq_ignore_ascii_case("full") || m.eq_ignore_ascii_case("FULL_CONFIG") => {
                "full".to_string()
            }
            _ => "nodes".to_string(),
        };
        Self {
            id: g.id,
            name: g.name.clone(),
            group_type: g.group_type.clone(),
            subscription_url: g.subscription_url.clone().unwrap_or_default(),
            import_mode,
            auto_update: g.auto_update,
            auto_update_interval_hr: if g.auto_update_interval_hr > 0 {
                g.auto_update_interval_hr
            } else {
                24
            },
            user_agent: ua,
            user_agent_preset: ua_preset,
            routing_profile_id: g.routing_profile_id.clone().unwrap_or_default(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum OverrideSection {
    #[default]
    Summary,
    AppendNodes,
    PrependRules,
    AppendRules,
    Hosts,
    Dns,
    JsonPatch,
}

#[derive(Debug, Clone, Default)]
pub struct OverridesDraft {
    pub override_json: String,
    pub preview_output: Option<String>,
    pub check_error: Option<String>,
    pub config: OverrideConfig,
    pub section: OverrideSection,
    pub preview_open: bool,
    pub preview_valid: bool,
    pub preview_warnings: Vec<String>,
    pub hosts_rows: Vec<(String, String)>,
    pub append_node_target: String,
    pub append_node_refs: Vec<String>,
}

impl OverridesDraft {
    pub fn from_raw_json(raw: &str) -> Self {
        let config = serde_json::from_str::<OverrideConfig>(raw).unwrap_or_default();
        let hosts_rows = config
            .hosts
            .as_ref()
            .map(|m| {
                m.iter()
                    .map(|(k, v)| (k.clone(), v.join(", ")))
                    .collect::<Vec<_>>()
            })
            .unwrap_or_default();
        Self {
            override_json: raw.to_string(),
            config,
            hosts_rows,
            ..Default::default()
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct PolicyGroupDraft {
    pub id: i64,
    pub tag: String,
    pub group_type: String,
    pub include_all_nodes: bool,
    pub include_regex: String,
    pub exclude_regex: String,
    pub url: String,
    pub interval_sec: i64,
    pub tolerance_ms: i64,
    pub member_refs: Vec<String>,
    /// `"current_sub"` | `"sub"` | `"all"` | `"manual"`
    pub node_source: String,
    pub source_touched: bool,
    pub source_group_ids: Vec<i64>,
    pub idle_timeout_sec: i64,
    pub interrupt_exist_connections: bool,
    pub filter_info_nodes: bool,
    pub bound_rule_ids: Vec<i64>,
    // Original rule state, captured before any edits or incoming state sync.
    pub initial_rules: Vec<hacbox_core_client::PolicyRuleEdit>,
    pub advanced_open: bool,
    /// `0` = Main form, `1` = Select Nodes sub-modal, `2` = Bind Rules sub-modal
    pub sub_view: u8,
    pub origin_group_id: Option<i64>,
}

impl PolicyGroupDraft {
    fn canonical_members(refs: &[String]) -> Vec<String> {
        let mut seen = HashSet::new();
        refs.iter()
            .map(|raw| {
                let r = raw.trim();
                if r.eq_ignore_ascii_case("direct") {
                    "direct"
                } else if r.eq_ignore_ascii_case("reject") || r.eq_ignore_ascii_case("block") {
                    "block"
                } else {
                    r
                }
            })
            .filter(|r| !r.is_empty() && seen.insert(*r))
            .map(str::to_owned)
            .collect()
    }

    pub fn references_policy(raw: &str, tag: &str) -> bool {
        let ob = raw.trim();
        if let Some(name) = ob.strip_prefix("pg:") {
            return !tag.is_empty() && name == tag;
        }
        !tag.is_empty()
            && ob == tag
            && !["proxy", "block", "direct", "tailscale", "reject"]
                .iter()
                .any(|v| ob.eq_ignore_ascii_case(v))
            && !ob.starts_with("node:")
            && !ob
                .strip_prefix("node_")
                .is_some_and(|v| v.parse::<i64>().is_ok_and(|id| id > 0))
    }

    fn snapshot_rules(
        tag: &str,
        origin: Option<i64>,
        rules: &[RoutingRule],
    ) -> Vec<hacbox_core_client::PolicyRuleEdit> {
        rules
            .iter()
            .filter(|r| r.origin_group_id.unwrap_or_default() == origin.unwrap_or_default())
            .map(|r| hacbox_core_client::PolicyRuleEdit {
                id: r.id,
                profile_id: r
                    .profile_id
                    .as_deref()
                    .map(str::trim)
                    .filter(|p| !p.is_empty())
                    .unwrap_or("default")
                    .into(),
                expected_outbound: r.outbound.clone(),
                bind: Self::references_policy(&r.outbound, tag),
            })
            .collect()
    }

    pub fn rule_edits(&self) -> Vec<hacbox_core_client::PolicyRuleEdit> {
        let selected: HashSet<_> = self.bound_rule_ids.iter().copied().collect();
        self.initial_rules
            .iter()
            .filter_map(|old| {
                let bind = selected.contains(&old.id);
                (bind != old.bind).then(|| hacbox_core_client::PolicyRuleEdit {
                    bind,
                    ..old.clone()
                })
            })
            .collect()
    }

    fn source_mode(include_all: bool, ids: &[i64]) -> &'static str {
        match ids {
            [] if !include_all => "manual",
            [] => "all",
            [-1] => "current_sub",
            _ => "sub",
        }
    }

    // An empty dynamic selector means all subscriptions. A specific selection
    // that has been cleared must never silently acquire that meaning.
    pub fn sources(&self) -> Option<(bool, Vec<i64>)> {
        match self.node_source.as_str() {
            "manual" => Some((false, Vec::new())),
            "all" => Some((true, Vec::new())),
            "current_sub" => Some((self.include_all_nodes, vec![-1])),
            "sub" if self.source_group_ids.iter().any(|&id| id > 0 || id == -1) => {
                Some((self.include_all_nodes, self.source_group_ids.clone()))
            }
            _ => None,
        }
    }

    pub fn can_save(&self) -> bool {
        self.sources().is_some() && (self.node_source != "manual" || !self.member_refs.is_empty())
    }

    pub fn from_policy_group(pg: &PolicyGroup, rules: &[RoutingRule]) -> Self {
        let node_source = Self::source_mode(pg.include_all_nodes, &pg.source_group_ids).into();
        let initial_rules = Self::snapshot_rules(&pg.tag, pg.origin_group_id, rules);
        let bound_rule_ids = initial_rules
            .iter()
            .filter(|r| r.bind)
            .map(|r| r.id)
            .collect();
        let filter_info_nodes = pg.exclude_regex.contains("剩余流量")
            || pg.exclude_regex.contains("到期")
            || pg.exclude_regex.contains("官网");
        Self {
            id: pg.id,
            tag: pg.tag.clone(),
            group_type: pg.group_type.clone(),
            include_all_nodes: pg.include_all_nodes,
            include_regex: pg.include_regex.clone(),
            exclude_regex: pg.exclude_regex.clone(),
            url: pg.url.clone(),
            interval_sec: pg.interval_sec,
            tolerance_ms: pg.tolerance_ms,
            member_refs: Self::canonical_members(&pg.member_refs),
            node_source,
            source_touched: true,
            source_group_ids: pg.source_group_ids.clone(),
            idle_timeout_sec: pg.idle_timeout_sec,
            interrupt_exist_connections: pg.interrupt_exist_connections,
            filter_info_nodes,
            bound_rule_ids,
            initial_rules,
            advanced_open: false,
            sub_view: 0,
            origin_group_id: pg.origin_group_id,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct RoutingRuleDraft {
    pub origin_group_id: Option<i64>,
    pub saving: bool,
    pub id: i64,
    pub name: String,
    pub enabled: bool,
    pub outbound: String,
    pub network: String,
    pub domains: String,
    pub domain_suffixes: String,
    pub domain_keywords: String,
    pub ip_cidrs: String,
    pub rule_sets: String,
    pub ports: String,
    pub process_names: String,
    pub process_paths: String,
    pub process_path_regexes: String,
    pub profile_id: String,
    pub app_picker_open: bool,
    pub app_picker_tab: usize,
}

impl RoutingRuleDraft {
    pub fn from_rule(r: &RoutingRule) -> Self {
        Self {
            origin_group_id: r.origin_group_id,
            saving: false,
            id: r.id,
            name: r.name.clone(),
            enabled: r.enabled,
            outbound: r.outbound.clone(),
            network: r.network.clone(),
            domains: r.domains.clone(),
            domain_suffixes: r.domain_suffixes.clone(),
            domain_keywords: r.domain_keywords.clone(),
            ip_cidrs: r.ip_cidrs.clone(),
            rule_sets: r.rule_sets.clone(),
            ports: r.ports.clone(),
            process_names: r.process_names.clone(),
            process_paths: r.process_paths.clone(),
            process_path_regexes: r.process_path_regexes.clone(),
            profile_id: r.profile_id.clone().unwrap_or_default(),
            app_picker_open: false,
            app_picker_tab: 0,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct RoutingProfileEditDraft {
    pub id: String,
    pub name: String,
    pub default_outbound: String,
    pub is_new: bool,
    pub seed_default_rules: bool,
}

#[derive(Debug, Clone, Default)]
pub struct RoutingProfilesManagerDraft {
    pub editing: Option<RoutingProfileEditDraft>,
}

#[derive(Debug, Clone, Default)]
pub struct PerAppManualRuleDraft {
    pub scope: String,
    pub name: String,
    pub match_mode: String,
    pub pattern: String,
}

#[derive(Debug, Clone, Default)]
pub struct QuickRouteDraft {
    pub process_name: String,
    pub domain: String,
    pub mode_by_domain: bool,
    pub outbound: String,
    pub group_id: i64,
    pub saving: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SettingsTextTarget {
    MixedPort,
    RemoteMcpPort(crate::commands::McpTransport),
    TunMtu,
    LightweightDelay,
    RemoteDns,
    DirectDns,
    UrlTestUrl,
    UrlTestConcurrency,
    TailscaleHostname,
    TailscaleControlUrl,
    TailscaleAuthKey,
}

#[derive(Debug, Clone)]
pub struct SettingsTextEditorDraft {
    pub target: SettingsTextTarget,
    pub title: String,
    pub value: String,
    pub placeholder: String,
    pub mono: bool,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ControllerEditorKind {
    ClashPort,
    ClashSecret,
    ClashPanel,
    NativePort,
    NativeSecret,
}

#[derive(Debug, Clone)]
pub struct ControllerEditorDraft {
    pub kind: ControllerEditorKind,
    pub host: String,
    pub port: String,
    pub secret: String,
    pub panel_url: String,
    pub secret_revealed: bool,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Default)]
pub struct ConfigPreviewDraft {
    pub json: String,
    pub valid: bool,
    pub warnings: Vec<String>,
    pub loading: bool,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CloudSyncEditorKind {
    WebDav,
    Passphrase,
    FileName,
    RestoreConfirm,
}

#[derive(Debug, Clone)]
pub struct ConfirmDialogState {
    pub title: String,
    pub description: String,
    pub confirm_label: String,
    pub destructive: bool,
    pub on_confirm: AppCommand,
}

/// Canonical ordered list of decoupled v2 Cloud Sync modules (matches Go `cloudsync.AllModuleIDs`).
pub const ALL_SYNC_MODULES: &[&str] = &[
    "subscriptions",
    "policy_groups",
    "routing",
    "custom_rulesets",
    "proxy_network",
    "per_app",
    "appearance",
];

#[derive(Debug, Clone)]
pub enum AgentAudit {
    Loading,
    Failed,
    Ready {
        entries: Vec<AgentAction>,
        restoring: bool,
    },
}

#[derive(Debug, Clone, Default)]
pub struct SmartSettingsDraft {
    pub target_group_id: i64,
    pub enabled: bool,
    pub group: hacbox_core_client::SmartGroupConfig,
}

/// Active modal dialog overlay state (singleton field on `HacAppState`).
#[derive(Debug, Clone, Default)]
#[allow(clippy::large_enum_variant)]
pub enum ActiveModal {
    #[default]
    None,
    QrImport(QrImportDraft),
    SmartSettings(SmartSettingsDraft),
    NodeEditor(NodeEditorDraft),
    ChainEditor(ChainEditorDraft),
    ImportDialog(ImportDraft),
    GroupEditor(GroupEditorDraft),
    OverridesEditor(OverridesDraft),
    PolicyGroupEditor(PolicyGroupDraft),
    RoutingRuleEditor(RoutingRuleDraft),
    RoutingProfilesManager(RoutingProfilesManagerDraft),
    RuleSetsDialog,
    PerAppManualRule(PerAppManualRuleDraft),
    QuickRoute(QuickRouteDraft),
    ConnectionDetail(ConnectionDetailState),
    SettingsTextEditor(SettingsTextEditorDraft),
    ControllerEditor(ControllerEditorDraft),
    AgentAudit(AgentAudit),
    AgentHelp,
    ConfigPreview(ConfigPreviewDraft),
    BackupImport,
    LinuxManualPrivilege {
        command: String,
    },
    ServiceRecovery,
    PrivilegePrompt {
        for_winbridge: bool,
    },
    CloudSyncEditor(CloudSyncEditorKind),
    DataDirEditor,
    LocalProxyDialog,
    TailscalePeerDetail(String),
    TrafficFilter,
    Onboarding,
    StartupUpdate,
    StylePicker,
    ModeGuide,
    Confirm(ConfirmDialogState),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ToastItem {
    pub id: u64,
    pub tone: ToastTone,
    pub message: String,
}

/// Bounded FIFO toast stack shown over the bottom-right corner.
#[derive(Debug, Clone, Default)]
pub struct ToastQueue {
    next_id: u64,
    items: VecDeque<ToastItem>,
}

impl ToastQueue {
    pub fn push(&mut self, tone: ToastTone, message: impl Into<String>) -> u64 {
        self.next_id += 1;
        let id = self.next_id;
        if self.items.len() >= MAX_TOASTS {
            self.items.pop_front();
        }
        self.items.push_back(ToastItem {
            id,
            tone,
            message: message.into(),
        });
        id
    }

    pub fn dismiss(&mut self, id: u64) {
        self.items.retain(|t| t.id != id);
    }

    pub fn clear(&mut self) {
        self.items.clear();
    }

    pub fn items(&self) -> &VecDeque<ToastItem> {
        &self.items
    }
}

#[derive(Debug, Clone, Copy, Default)]
pub struct TrafficTick {
    pub up_bytes_per_sec: f64,
    pub down_bytes_per_sec: f64,
    pub proxy_up_rate: f64,
    pub proxy_down_rate: f64,
}

/// Fixed-capacity 60-tick ring buffer feeding Dashboard & Traffic real-time `LineChart`.
#[derive(Debug, Clone)]
pub struct TrafficHistory {
    ticks: VecDeque<TrafficTick>,
}

impl Default for TrafficHistory {
    fn default() -> Self {
        Self::new()
    }
}

impl TrafficHistory {
    pub fn new() -> Self {
        Self {
            ticks: VecDeque::with_capacity(TRAFFIC_HISTORY_CAPACITY),
        }
    }

    pub fn push(&mut self, tick: TrafficTick) {
        if self.ticks.len() >= TRAFFIC_HISTORY_CAPACITY {
            self.ticks.pop_front();
        }
        self.ticks.push_back(tick);
    }

    pub fn clear(&mut self) {
        self.ticks.clear();
    }

    pub fn len(&self) -> usize {
        self.ticks.len()
    }

    pub fn is_empty(&self) -> bool {
        self.ticks.is_empty()
    }

    pub fn upload_series(&self) -> Vec<f64> {
        self.ticks.iter().map(|t| t.up_bytes_per_sec).collect()
    }

    pub fn download_series(&self) -> Vec<f64> {
        self.ticks.iter().map(|t| t.down_bytes_per_sec).collect()
    }
}

/// Bounded ring buffer of core + stderr log entries keeping deterministic total order.
#[derive(Debug, Clone, Default)]
pub struct LogBuffer {
    entries: Vec<CoreLogEntry>,
    total_pushed: u64,
}

impl LogBuffer {
    pub fn replace_all(&mut self, mut logs: Vec<CoreLogEntry>) {
        logs.sort_by(compare_log_entries);
        let prev_last_id = self.entries.last().map(|e| e.id).unwrap_or(0);
        let new_last_id = logs.last().map(|e| e.id).unwrap_or(0);
        let newly_added = if new_last_id < prev_last_id {
            // Core restarted and log IDs reset from 1; count all incoming entries.
            logs.len() as u64
        } else {
            logs.iter().filter(|e| e.id > prev_last_id).count() as u64
        };
        if logs.len() > MAX_RECENT_LOGS {
            logs.drain(0..(logs.len() - MAX_RECENT_LOGS));
        }
        self.total_pushed = self.total_pushed.saturating_add(newly_added);
        self.entries = logs;
    }

    pub fn push(&mut self, entry: CoreLogEntry) {
        if self.entries.last().is_some_and(|e| e.id == entry.id) {
            return;
        }
        self.entries.push(entry);
        self.total_pushed = self.total_pushed.saturating_add(1);
        if self.entries.len() > MAX_RECENT_LOGS {
            self.entries
                .drain(0..(self.entries.len() - MAX_RECENT_LOGS));
        }
    }

    pub fn clear(&mut self) {
        self.entries.clear();
    }

    pub fn entries(&self) -> &[CoreLogEntry] {
        &self.entries
    }

    pub fn total_pushed(&self) -> u64 {
        self.total_pushed
    }
}

/// Reusable `rune_kit::SelectState` handles for settings / routing / proxy dropdowns.
#[derive(Default)]
pub struct SelectStates {
    pub theme_mode: SelectState,
    pub language: SelectState,
    pub ipv6_mode: SelectState,
    pub tun_stack: SelectState,
    pub rule_set_source: SelectState,
    pub lightweight_mode: SelectState,
    pub proxy_sort_mode: SelectState,
    pub routing_profile: SelectState,
}

/// UI-only form inputs, tab indices, and disclosure states for Wave 3B Slice B tool pages.
pub struct ToolUiState {
    // Traffic Analytics
    pub traffic_tab: usize,
    pub traffic_hovered: Option<usize>,
    pub traffic_show_proxy: bool,
    pub traffic_show_direct: bool,
    pub traffic_min_bytes: u64,
    pub traffic_expanded_key: Option<String>,
    pub traffic_threshold_edit: TextEdit,
    pub traffic_threshold_unit: usize,

    // Connections
    pub conn_search_edit: TextEdit,
    pub conn_outbound_filter: usize,
    pub conn_limit: usize,

    // Logs
    pub log_search_edit: TextEdit,
    pub log_paused: bool,
    pub log_paused_at_seq: u64,
    pub frozen_logs: Vec<CoreLogEntry>,

    // Tailscale
    pub ts_tab: usize,
    pub ts_hostname_edit: TextEdit,
    pub ts_control_url_edit: TextEdit,
    pub ts_auth_key_edit: TextEdit,
    pub ts_auth_key_revealed: bool,
    pub ts_ephemeral: bool,
    pub ts_accept_routes: bool,
    pub ts_exit_lan: bool,
    pub ts_detour_proxy: bool,
    pub ts_dirty: bool,
    pub ts_edits_synced: bool,

    // Cloud Sync
    pub sync_url_edit: TextEdit,
    pub sync_user_edit: TextEdit,
    pub sync_pass_edit: TextEdit,
    pub sync_pass_revealed: bool,
    pub sync_enc_pass_edit: TextEdit,
    pub sync_enc_revealed: bool,
    pub sync_file_edit: TextEdit,
    pub sync_edits_synced: bool,
    pub sync_pending_restore_prompt: bool,
    pub sync_restore_modules: Vec<String>,

    // Settings
    pub mixed_port_edit: TextEdit,
    pub tun_mtu_edit: TextEdit,
    pub remote_dns_edit: TextEdit,
    pub direct_dns_edit: TextEdit,
    pub ctrl_host_edit: TextEdit,
    pub ctrl_port_edit: TextEdit,
    pub ctrl_secret_edit: TextEdit,
    pub ctrl_secret_revealed: bool,
    pub lw_delay_edit: TextEdit,
    pub backup_import_edit: TextEdit,
    pub show_backup_import: bool,
    pub settings_edits_synced: bool,
    pub sec_appearance_open: bool,
    pub sec_system_open: bool,
    pub sec_core_open: bool,
    pub sec_privilege_open: bool,
    pub linux_priv_env: Option<hacbox_linux_runtime::LinuxPrivilegeEnvironment>,
}

impl Default for ToolUiState {
    fn default() -> Self {
        Self {
            traffic_tab: 0,
            traffic_hovered: None,
            traffic_show_proxy: true,
            traffic_show_direct: true,
            traffic_min_bytes: 0,
            traffic_expanded_key: None,
            traffic_threshold_edit: TextEdit::new("0"),
            traffic_threshold_unit: 1, // MB
            conn_search_edit: TextEdit::default(),
            conn_outbound_filter: 0,
            conn_limit: 120,
            log_search_edit: TextEdit::default(),
            log_paused: false,
            log_paused_at_seq: 0,
            frozen_logs: Vec::new(),
            ts_tab: 0,
            ts_hostname_edit: TextEdit::default(),
            ts_control_url_edit: TextEdit::default(),
            ts_auth_key_edit: TextEdit::default(),
            ts_auth_key_revealed: false,
            ts_ephemeral: false,
            ts_accept_routes: false,
            ts_exit_lan: false,
            ts_detour_proxy: false,
            ts_dirty: false,
            ts_edits_synced: false,
            sync_url_edit: TextEdit::default(),
            sync_user_edit: TextEdit::default(),
            sync_pass_edit: TextEdit::default(),
            sync_pass_revealed: false,
            sync_enc_pass_edit: TextEdit::default(),
            sync_enc_revealed: false,
            sync_file_edit: TextEdit::new("hacbox-sync-v1.json"),
            sync_edits_synced: false,
            sync_pending_restore_prompt: false,
            sync_restore_modules: Vec::new(),
            mixed_port_edit: TextEdit::new("2080"),
            tun_mtu_edit: TextEdit::new("9000"),
            remote_dns_edit: TextEdit::default(),
            direct_dns_edit: TextEdit::default(),
            ctrl_host_edit: TextEdit::new("127.0.0.1"),
            ctrl_port_edit: TextEdit::new("9090"),
            ctrl_secret_edit: TextEdit::default(),
            ctrl_secret_revealed: false,
            lw_delay_edit: TextEdit::new("60"),
            backup_import_edit: TextEdit::default(),
            show_backup_import: false,
            settings_edits_synced: false,
            sec_appearance_open: true,
            sec_system_open: true,
            sec_core_open: true,
            sec_privilege_open: true,
            linux_priv_env: None,
        }
    }
}

/// Persistent `TextEdit` scratchpads bound to `ActiveModal` forms so focus & IME state survive frames.
#[derive(Default)]
pub struct ModalEdits {
    pub smart: Vec<TextEdit>,
    // NodeEditor
    pub node_name: TextEdit,
    pub node_server: TextEdit,
    pub node_port: TextEdit,
    pub node_auth: TextEdit,
    pub node_password: TextEdit,
    pub node_username: TextEdit,
    pub node_method: TextEdit,
    pub node_transport: TextEdit,
    pub node_sni: TextEdit,
    pub node_raw_json: TextEdit,
    pub node_auth_revealed: bool,
    pub node_advanced_open: bool,
    pub node_alpn: TextEdit,
    pub node_reality_pbk: TextEdit,
    pub node_reality_sid: TextEdit,
    pub node_ech_config: TextEdit,
    pub node_ech_query_server: TextEdit,
    pub node_vless_enc: TextEdit,
    pub node_vmess_alter_id: TextEdit,
    pub node_ws_host: TextEdit,
    pub node_ws_path: TextEdit,
    pub node_ws_early_data: TextEdit,
    pub node_ws_early_header: TextEdit,
    pub node_grpc_service: TextEdit,
    pub node_xhttp_extra: TextEdit,
    pub node_ss_plugin_opts: TextEdit,
    pub node_hy2_up: TextEdit,
    pub node_hy2_down: TextEdit,
    pub node_hy2_obfs_pass: TextEdit,
    pub node_hy2_ports: TextEdit,
    pub node_hy2_hop: TextEdit,
    pub node_wg_priv_key: TextEdit,
    pub node_wg_peer_pub: TextEdit,
    pub node_wg_psk: TextEdit,
    pub node_wg_addrs: TextEdit,
    pub node_wg_reserved: TextEdit,
    pub node_wg_mtu: TextEdit,
    pub node_mux_max_conns: TextEdit,
    pub node_mux_min_streams: TextEdit,

    // ChainEditor
    pub chain_name: TextEdit,
    pub chain_hop_input: TextEdit,
    pub chain_hop_search: TextEdit,

    // ImportDialog & GroupEditor
    pub import_tab: usize,
    pub import_links: TextEdit,
    pub import_group_name: TextEdit,
    pub import_sub_url: TextEdit,
    pub import_sub_name: TextEdit,
    pub import_sub_ua: TextEdit,
    pub import_sub_interval: TextEdit,
    pub group_edit_name: TextEdit,
    pub group_edit_url: TextEdit,
    pub group_edit_ua: TextEdit,
    pub group_edit_interval: TextEdit,

    // OverridesEditor
    pub overrides_json: TextEdit,
    pub overrides_prepend_rules: TextEdit,
    pub overrides_append_rules: TextEdit,
    pub overrides_direct_dns: TextEdit,
    pub overrides_remote_dns: TextEdit,
    pub overrides_merge_patch: TextEdit,
    pub overrides_host_domain: TextEdit,
    pub overrides_host_ips: TextEdit,

    // PolicyGroupEditor
    pub pg_tag: TextEdit,
    pub pg_include_regex: TextEdit,
    pub pg_exclude_regex: TextEdit,
    pub pg_url: TextEdit,
    pub pg_interval: TextEdit,
    pub pg_tolerance: TextEdit,
    pub pg_idle_timeout: TextEdit,
    pub pg_member_input: TextEdit,
    pub pg_node_search: TextEdit,

    // RoutingRuleEditor & RoutingProfilesManager
    pub rule_name: TextEdit,
    pub rule_domains: TextEdit,
    pub rule_suffixes: TextEdit,
    pub rule_keywords: TextEdit,
    pub rule_cidrs: TextEdit,
    pub rule_sets: TextEdit,
    pub rule_ports: TextEdit,
    pub rule_proc_names: TextEdit,
    pub rule_proc_paths: TextEdit,
    pub rule_proc_regexes: TextEdit,
    pub rule_app_search: TextEdit,
    pub rp_edit_name: TextEdit,

    // RuleSetsDialog
    pub ruleset_tab: usize,
    pub ruleset_add_open: bool,
    pub ruleset_format: String,
    pub ruleset_catalog_search: TextEdit,
    pub ruleset_tag: TextEdit,
    pub ruleset_name: TextEdit,
    pub ruleset_url: TextEdit,
    pub ruleset_error: Option<String>,

    // PerAppManualRule
    pub per_app_name: TextEdit,
    pub per_app_pattern: TextEdit,

    // SettingsTextEditor & ControllerEditor
    pub settings_modal_value: TextEdit,
    pub ctrl_modal_host: TextEdit,
    pub ctrl_modal_port: TextEdit,
    pub ctrl_modal_secret: TextEdit,
    pub ctrl_modal_panel_url: TextEdit,

    // Onboarding & ModeGuide
    pub onboarding_step: usize,
    pub onboarding_preset: OnboardingPreset,
    pub mode_guide_tab: usize,

    // LocalProxyDialog (Quick Local Proxy Settings)
    pub local_proxy_port: TextEdit,
    pub local_proxy_allow_lan: bool,
    pub local_proxy_error: Option<String>,

    // DataDirEditor (Custom Data Directory)
    pub data_dir_path: TextEdit,
    pub data_dir_migrate: bool,
    pub data_dir_error: Option<String>,
}

// Index the installed-app snapshot once. Keep only positions, so the icon data
// stays in the original snapshot and exact paths win over ambiguous filenames.
#[derive(Default)]
struct InstalledIconIndex {
    paths: HashMap<String, usize>,
    filenames: HashMap<String, usize>,
    labels: HashMap<String, usize>,
}

impl InstalledIconIndex {
    fn path(value: &str) -> String {
        value.trim().replace('/', "\\").to_ascii_lowercase()
    }

    fn filename(value: &str) -> String {
        value
            .trim()
            .rsplit(['\\', '/'])
            .next()
            .unwrap_or_default()
            .to_ascii_lowercase()
    }

    fn build(apps: &[InstalledAppInfo]) -> Self {
        let mut index = Self::default();
        for (i, app) in apps.iter().enumerate() {
            if app
                .icon_data
                .as_deref()
                .is_none_or(|icon| icon.trim().is_empty())
            {
                continue;
            }
            if !app.exec_path.trim().is_empty() {
                index.paths.entry(Self::path(&app.exec_path)).or_insert(i);
                index
                    .filenames
                    .entry(Self::filename(&app.exec_path))
                    .or_insert(i);
            }
            if !app.name.trim().is_empty() {
                index
                    .labels
                    .entry(app.name.trim().to_ascii_lowercase())
                    .or_insert(i);
            }
        }
        index
    }

    fn lookup(&self, path: Option<&str>, app_id: &str, label: &str) -> Option<usize> {
        let path = path.unwrap_or_default();
        self.paths
            .get(&Self::path(path))
            .or_else(|| {
                let name = Self::filename(path);
                let name = if name.is_empty() {
                    Self::filename(app_id)
                } else {
                    name
                };
                self.filenames.get(&name)
            })
            .or_else(|| self.labels.get(&label.trim().to_ascii_lowercase()))
            .copied()
    }
}

/// Central application state owned by Rune's UI runtime and updated on the UI thread
/// via `AppHandle::update(...)`.
pub struct HacAppState {
    pub bus: CommandBus,
    pub launch: LaunchOptions,
    pub platform: PlatformKind,
    pub app_version: String,
    pub data_dir: String,

    // Navigation & shell layout
    pub page: NavPage,
    pub sidebar_mode: SidebarMode,
    pub sidebar_collapsed: bool,
    pub tools_narrow_pushed: bool,
    pub last_tool_page: NavPage,
    /// True when `NavPage::Settings` was pushed standalone (e.g. via Dashboard TitleBar gear)
    /// so it renders full-stage with a `←` Back button instead of embedded inside Tools Split.
    pub settings_standalone: bool,
    /// True when ANY tool-hub member (`Settings`, `TrafficStats`, `Connections`, `WinBridge`,
    /// `AppProxy`, `Updates`, etc.) was pushed standalone from Dashboard / another primary tab so
    /// it renders full-stage without the Tools Master Rail (1:1 Electron `App.tsx` `subPage`).
    pub standalone_subpage: bool,
    pub standalone_stack: Vec<NavPage>,
    pub return_page: NavPage,
    pub update_tab: UpdateTab,
    pub proxies_subtab: usize,
    pub dashboard_style: DashboardStyle,
    pub modal: ActiveModal,
    /// Deferred stale-service upgrade prompt (`Some(for_winbridge)`) queued when
    /// another modal was open at detection time; surfaced immediately on `close_modal()`.
    pub pending_stale_service_prompt: Option<bool>,
    pub pending_service_retry: bool,
    /// Single global open popover / dropdown menu key (`None` = all closed).
    pub active_popover: Option<String>,
    /// Preferred node grid column count (`0` = auto 4 cols at 1280px, `1..=4` = explicit).
    pub proxy_grid_columns: usize,
    /// Each policy origin has its own accordion. An empty set means explicitly collapsed.
    pub expanded_policy_groups: BTreeMap<i64, HashSet<String>>,
    /// True while inline policy group reorder controls are active in Policy Group Mode.
    pub policy_reorder_mode: bool,
    /// Expanded subscription cards on Profiles page (default collapsed to align with local groups).
    pub expanded_profile_groups: HashSet<i64>,
    pub(crate) policy_projection: crate::pages::core_pages::PolicyProjectionCache,
    pub toasts: ToastQueue,
    pub window_visible: bool,
    pub select_states: SelectStates,

    // Rendering engine live telemetry & preference (OpenCode hybrid CPU-first -> native GPU)
    pub active_renderer: RendererKind,
    pub render_tier: Option<RenderTier>,
    pub saved_renderer: RendererMode,
    pub launch_renderer: RendererMode,
    pub renderer_override: Option<RendererOverride>,
    pub renderer_recovered_notice: bool,

    // Core daemon snapshot + monotonic revision guard
    pub snapshot_guard: SnapshotVersionGuard,
    pub core_connected: bool,
    pub core_mode: CoreTransportMode,
    pub core_error: Option<String>,
    pub settings: AppSettings,
    pub agent_status: AgentStatusSummary,
    pub remote_mcp_expanded: bool,
    pub remote_mcp: Option<hacbox_core_client::RemoteMcpStatus>,
    pub groups: Vec<ProxyGroup>,
    pub profiles: Vec<ProxyProfile>,
    pub rules: Vec<RoutingRule>,
    pub routing_profiles: Vec<RoutingProfile>,
    pub policy_groups: Vec<PolicyGroup>,
    pub(crate) runtime_groups: crate::pages::core_pages::RuntimeGroups,
    pub status: CoreStatus,
    pub privilege: PrivilegeStatus,
    pub stats: CoreStatsSnapshot,
    pub live_stats: LiveStatsHandles,
    pub traffic_history: TrafficHistory,
    pub logs: LogBuffer,
    pub log_stream_enabled: bool,

    // Platform & updater runtime telemetry
    pub sys_proxy_status: SystemProxyCheck,
    pub autostart_enabled: bool,
    pub update_state: DesktopUpdateState,
    pub linux_tray_host_missing: bool,
    pub linux_tray_guidance: Option<String>,

    // Feature-page datasets & monotonic request guards
    pub egress_ip: Option<EgressIpInfo>,
    pub egress_loading: bool,
    pub egress_error: Option<String>,
    pub egress_has_probed: bool,
    pub last_direct_country_code: Option<String>,
    pub egress_target_group_tag: String,
    pub egress_route_key: String,
    pub egress_probe_seq: u64,
    pub tailscale_status: TailscaleStatusSnapshot,
    pub tailscale_pings: BTreeMap<String, TailscalePingResult>,
    pub traffic_stats: TrafficStatsResponse,
    pub traffic_range: String,
    pub connections: Vec<ActiveConnection>,
    pub connection_rates: HashMap<String, ConnectionRate>,
    connection_prev_samples: HashMap<String, ConnectionRateSample>,
    pub rule_sets: RuleSetsListResponse,
    pub updating_ruleset_tags: HashSet<String>,
    pub updating_all_rulesets: bool,
    pub cloud_remote_meta: Option<CloudRemoteMeta>,
    pub cloud_sync_busy: bool,

    // App scan & local CLI tool sync (with monotonic seq & per-tool concurrency guards)
    pub installed_apps: Vec<InstalledAppInfo>,
    installed_icon_index: OnceLock<InstalledIconIndex>,
    traffic_profile_index: OnceLock<HashMap<i64, usize>>,
    pub running_processes: Vec<RunningProcessInfo>,
    pub app_bundles: Vec<AppBundleInfo>,
    pub apps_req_seq: u64,
    pub processes_req_seq: u64,
    pub bundles_req_seq: u64,
    pub apps_loading: bool,
    pub syncing_tools: HashSet<String>,

    // Per-page search / filter / progress indicators
    pub proxy_search: String,
    pub proxy_search_edit: TextEdit,
    pub proxy_group_filter: i64,
    pub locate_pending: bool,
    pub locate_flash: Option<(String, std::time::Instant)>,
    pub proxy_sort_local: Option<String>,
    pub testing_profile_ids: HashSet<i64>,
    pub testing_groups: HashSet<String>,
    pub refreshing_group_ids: HashSet<i64>,
    pub refreshing_all_subscriptions: bool,
    pub conn_search: String,
    pub log_search: String,
    pub log_level_filter: Option<i32>,
    pub app_proxy_search: String,
    pub app_proxy_search_edit: TextEdit,
    pub app_proxy_scope: String,
    pub app_proxy_tab: usize,
    pub app_proxy_only_selected: bool,
    /// Currently hovered Common App Bundle ID for the rich floating hover card (Point 6).
    pub hovered_bundle_id: Option<String>,
    /// Monotonic click/check counter triggering Q-elastic emblem recoil on UpdatePage (Point 7).
    pub updates_emblem_bounce_gen: u64,
    pub dashboard_chart_hover: Option<usize>,
    pub dashboard_ip_revealed: bool,
    pub dashboard_egress_expanded: bool,

    // Tool pages & modal `TextEdit` / tab UI models
    pub tools: ToolUiState,
    pub modal_edits: ModalEdits,
    /// Live CPU-decoded camera preview frame for `ActiveModal::QrImport` (`0` `NeedsGpu`).
    pub qr_camera_preview: Option<rune::Pixels>,

    // Pending UI-thread `Tx` side-effects flushed in view/update callbacks
    pub pending_clipboard_copy: Option<String>,
    pub pending_open_url: Option<String>,
    pub pending_qr_clipboard_group_id: Option<i64>,
    pending_app_edits: std::collections::VecDeque<AppCommand>,
}

impl Default for HacAppState {
    fn default() -> Self {
        Self::new(
            CommandBus::disconnected(),
            LaunchOptions::default(),
            "0.3.0".to_string(),
            String::new(),
        )
    }
}

impl HacAppState {
    pub(crate) fn tun_supported(&self) -> bool {
        self.platform != PlatformKind::MacOS
            || (self.privilege.platform == "darwin"
                && (self.privilege.tun_supported || self.settings.tun_enabled))
    }

    /// Keep the off switch reachable if a service update removes eBPF access.
    pub(crate) fn bridge_supported(&self) -> bool {
        match self.platform {
            PlatformKind::Windows => true,
            PlatformKind::Linux => {
                self.privilege
                    .win_bridge_supported
                    .unwrap_or(self.privilege.service_installed)
                    || self.privilege.win_bridge_available
                    || self.settings.win_bridge_enabled
            }
            // Allow clearing a preset inherited from another platform.
            PlatformKind::MacOS => self.settings.win_bridge_enabled,
        }
    }

    /// An existing service can have TUN privileges but lack the BPF capabilities.
    pub(crate) fn bridge_needs_service(&self) -> bool {
        self.platform == PlatformKind::Linux
            && self.bridge_supported()
            && self.privilege.win_bridge_supported != Some(false)
            && !self.privilege.win_bridge_available
    }

    /// True whenever enabling Transparent Proxy needs privileged core-service
    /// authorization first (Windows WinDivert or Linux eBPF).
    pub(crate) fn win_bridge_needs_auth(&self) -> bool {
        if self.bridge_needs_service() {
            return true;
        }
        self.platform == PlatformKind::Windows
            && self.bridge_supported()
            && !self.privilege.tun_ready
    }

    pub fn open_privilege_prompt(&mut self, for_winbridge: bool) {
        self.close_popover();
        self.pending_stale_service_prompt = None;
        self.modal = ActiveModal::PrivilegePrompt { for_winbridge };
    }

    pub fn queue_service_retry(&mut self) {
        self.pending_stale_service_prompt = None;
        if matches!(
            self.modal,
            ActiveModal::None | ActiveModal::PrivilegePrompt { .. } | ActiveModal::ServiceRecovery
        ) {
            self.close_popover();
            self.modal = ActiveModal::ServiceRecovery;
            self.pending_service_retry = false;
        } else {
            self.pending_service_retry = true;
        }
    }

    pub fn clear_service_retry(&mut self) {
        self.pending_service_retry = false;
        if matches!(self.modal, ActiveModal::ServiceRecovery) {
            self.modal = ActiveModal::None;
        }
    }

    pub fn queue_stale_service_prompt(&mut self, for_winbridge: bool) {
        if self.pending_service_retry || matches!(self.modal, ActiveModal::ServiceRecovery) {
            return;
        }
        if self.core_mode == CoreTransportMode::Service {
            self.pending_stale_service_prompt = None;
            return;
        }
        if matches!(self.modal, ActiveModal::None) {
            self.open_privilege_prompt(for_winbridge);
        } else if !matches!(self.modal, ActiveModal::PrivilegePrompt { .. }) {
            self.pending_stale_service_prompt = Some(for_winbridge);
        }
    }

    pub fn open_agent_help(&mut self) {
        self.close_popover();
        self.modal = ActiveModal::AgentHelp;
    }

    pub fn new(
        bus: CommandBus,
        launch: LaunchOptions,
        app_version: String,
        data_dir: String,
    ) -> Self {
        let settings = AppSettings {
            outbound_mode: "RULE".into(),
            mixed_port: 2080,
            theme_mode: "SYSTEM".into(),
            language: "SYSTEM".into(),
            close_to_tray: true,
            auto_check_update: Some(true),
            sync_file_name: "hacbox-sync-v1.json".into(),
            ..Default::default()
        };
        let initial_window_visible = !(launch.start_minimized && !launch.force_show);
        Self {
            bus,
            launch,
            platform: PlatformKind::current(),
            app_version: app_version.clone(),
            data_dir,
            page: NavPage::Dashboard,
            sidebar_mode: SidebarMode::Expanded,
            sidebar_collapsed: false,
            tools_narrow_pushed: false,
            last_tool_page: NavPage::Connections,
            settings_standalone: false,
            standalone_subpage: false,
            standalone_stack: Vec::new(),
            return_page: NavPage::Dashboard,
            update_tab: UpdateTab::App,
            proxies_subtab: 0,
            dashboard_style: DashboardStyle::Landmark,
            modal: ActiveModal::None,
            pending_stale_service_prompt: None,
            pending_service_retry: false,
            active_popover: None,
            proxy_grid_columns: 0,
            expanded_policy_groups: BTreeMap::new(),
            policy_reorder_mode: false,
            expanded_profile_groups: HashSet::new(),
            policy_projection: Default::default(),
            toasts: ToastQueue::default(),
            window_visible: initial_window_visible,
            select_states: SelectStates::default(),
            active_renderer: RendererKind::Cpu,
            render_tier: None,
            saved_renderer: crate::renderer::saved_renderer(),
            launch_renderer: crate::renderer::launch_renderer(),
            renderer_override: crate::renderer::renderer_override(),
            renderer_recovered_notice: crate::renderer::recovered_notice(),
            snapshot_guard: SnapshotVersionGuard::new(),
            core_connected: false,
            core_mode: CoreTransportMode::Stdio,
            core_error: None,
            settings,
            agent_status: AgentStatusSummary::default(),
            remote_mcp_expanded: false,
            remote_mcp: None,
            groups: Vec::new(),
            profiles: Vec::new(),
            rules: Vec::new(),
            routing_profiles: Vec::new(),
            policy_groups: Vec::new(),
            runtime_groups: Default::default(),
            status: CoreStatus::default(),
            privilege: PrivilegeStatus::default(),
            stats: CoreStatsSnapshot::default(),
            live_stats: LiveStatsHandles::new(),
            traffic_history: TrafficHistory::new(),
            logs: LogBuffer::default(),
            log_stream_enabled: false,
            sys_proxy_status: SystemProxyCheck::Off,
            autostart_enabled: false,
            update_state: DesktopUpdateState {
                current_version: app_version,
                ..Default::default()
            },
            linux_tray_host_missing: false,
            linux_tray_guidance: None,
            egress_ip: None,
            egress_loading: false,
            egress_error: None,
            egress_has_probed: false,
            last_direct_country_code: None,
            egress_target_group_tag: String::new(),
            egress_route_key: String::new(),
            egress_probe_seq: 0,
            tailscale_status: TailscaleStatusSnapshot::default(),
            tailscale_pings: BTreeMap::new(),
            traffic_stats: TrafficStatsResponse::default(),
            traffic_range: "day".into(),
            connections: Vec::new(),
            connection_rates: HashMap::new(),
            connection_prev_samples: HashMap::new(),
            rule_sets: RuleSetsListResponse::default(),
            updating_ruleset_tags: HashSet::new(),
            updating_all_rulesets: false,
            cloud_remote_meta: None,
            cloud_sync_busy: false,
            installed_apps: Vec::new(),
            installed_icon_index: OnceLock::new(),
            traffic_profile_index: OnceLock::new(),
            running_processes: Vec::new(),
            app_bundles: Vec::new(),
            apps_req_seq: 0,
            processes_req_seq: 0,
            bundles_req_seq: 0,
            apps_loading: false,
            syncing_tools: HashSet::new(),
            proxy_search: String::new(),
            proxy_search_edit: TextEdit::default(),
            proxy_group_filter: 0,
            locate_pending: false,
            locate_flash: None,
            proxy_sort_local: None,
            testing_profile_ids: HashSet::new(),
            testing_groups: HashSet::new(),
            refreshing_group_ids: HashSet::new(),
            refreshing_all_subscriptions: false,
            conn_search: String::new(),
            log_search: String::new(),
            log_level_filter: None,
            app_proxy_search: String::new(),
            app_proxy_search_edit: TextEdit::default(),
            app_proxy_scope: "tun".into(),
            app_proxy_tab: 0,
            app_proxy_only_selected: false,
            hovered_bundle_id: None,
            updates_emblem_bounce_gen: 0,
            dashboard_chart_hover: None,
            dashboard_ip_revealed: false,
            dashboard_egress_expanded: false,
            tools: ToolUiState::default(),
            modal_edits: ModalEdits::default(),
            qr_camera_preview: None,
            pending_clipboard_copy: None,
            pending_open_url: None,
            pending_qr_clipboard_group_id: None,
            pending_app_edits: Default::default(),
        }
    }

    pub fn dispatch_app_edit(&mut self, cmd: AppCommand) {
        if self.bus.send(cmd.clone()) {
            Self::apply_app_edit(&mut self.settings, &cmd);
            self.pending_app_edits.push_back(cmd);
        }
    }

    pub fn finish_app_edit(&mut self) {
        self.pending_app_edits.pop_front();
    }

    pub fn restore_settings(&mut self, mut settings: AppSettings) {
        // The RPC worker serializes edits. A snapshot can acknowledge an older
        // click while a later click is still waiting for a reload.
        for edit in &self.pending_app_edits {
            Self::apply_app_edit(&mut settings, edit);
        }
        self.settings = settings;
    }

    fn apply_app_edit(settings: &mut AppSettings, cmd: &AppCommand) {
        match cmd {
            AppCommand::SaveAppProxy {
                enabled,
                bypass_mode,
                entries,
                bundles,
            } => {
                settings.per_app_enabled = *enabled;
                settings.per_app_bypass_mode = *bypass_mode;
                settings.per_app_entries.clone_from(entries);
                settings.tun_app_bundles.clone_from(bundles);
                if *bypass_mode {
                    settings.per_app_bypass_entries = Some(entries.clone());
                    settings.tun_bypass_bundles = Some(bundles.clone());
                } else {
                    settings.per_app_proxy_entries = Some(entries.clone());
                    settings.tun_proxy_bundles = Some(bundles.clone());
                }
            }
            AppCommand::SaveWinBridge {
                enabled,
                entries,
                bundles,
            } => {
                settings.win_bridge_enabled = *enabled;
                settings.win_bridge_entries.clone_from(entries);
                settings.win_bridge_bundles.clone_from(bundles);
            }
            _ => unreachable!(),
        }
    }

    pub fn dispatch(&self, cmd: AppCommand) {
        let _ = self.bus.send(cmd);
    }

    /// Updates live renderer backend/tier telemetry; returns `true` only when changed.
    pub fn sync_renderer_telemetry(
        &mut self,
        active: RendererKind,
        tier: Option<RenderTier>,
    ) -> bool {
        if self.active_renderer == active && self.render_tier == tier {
            return false;
        }
        self.active_renderer = active;
        self.render_tier = tier;
        true
    }

    /// Saves the preferred rendering engine mode to the 1-byte `renderer-boot` marker for restart.
    pub fn set_renderer_mode(&mut self, mode: RendererMode) {
        self.saved_renderer = mode;
        let _ = crate::renderer::save_renderer_preference(mode);
        if mode != RendererMode::Gpu {
            self.renderer_recovered_notice = false;
        }
    }

    pub fn is_popover_open(&self, key: &str) -> bool {
        self.active_popover.as_deref() == Some(key)
    }

    pub fn toggle_popover(&mut self, key: impl Into<String>) {
        let k = key.into();
        if self.active_popover.as_deref() == Some(k.as_str()) {
            self.active_popover = None;
        } else {
            self.active_popover = Some(k);
        }
    }

    pub fn close_popover(&mut self) {
        self.active_popover = None;
        self.hovered_bundle_id = None;
    }

    /// Effective preferred node grid columns (`1..=4`; `0` defaults to 4).
    pub fn effective_proxy_grid_columns(&self) -> usize {
        if self.proxy_grid_columns == 0 {
            4
        } else {
            self.proxy_grid_columns.clamp(1, 4)
        }
    }

    /// Maximum node grid columns that physically fit inside `stage_w` (1..=4).
    pub fn max_fitting_proxy_grid_columns(stage_w: f32) -> usize {
        let avail_w = (stage_w - 56.0).max(240.0);
        let gap = 12.0_f32;
        (((avail_w + gap) / (205.0 + gap)).floor().max(1.0) as usize).clamp(1, 4)
    }

    /// Actual rendered node grid columns clamped to what fits in `stage_w`.
    pub fn actual_proxy_grid_columns(&self, stage_w: f32) -> usize {
        self.effective_proxy_grid_columns()
            .min(Self::max_fitting_proxy_grid_columns(stage_w))
            .max(1)
    }

    /// Cycles node grid columns `1 -> ... -> max_fit -> 1` without dead clicks on narrower viewports.
    pub fn cycle_proxy_grid_columns_for_max(&mut self, max_fit: usize) {
        let cap = max_fit.clamp(1, 4);
        let cur = self.effective_proxy_grid_columns().min(cap);
        let next = if cur >= cap { 1 } else { cur + 1 };
        self.proxy_grid_columns = next;
        self.settings.proxy_grid_columns = next as i32;
        self.settings.extra.remove("proxyGridColumns");
        self.dispatch(AppCommand::SaveSettings {
            settings: Box::new(self.settings.clone()),
            fields: vec!["proxyGridColumns".into()],
            reload_if_running: false,
        });
    }

    /// Cycles node grid columns `1 -> 2 -> 3 -> 4 -> 1` and persists `proxyGridColumns`.
    pub fn cycle_proxy_grid_columns(&mut self) {
        self.cycle_proxy_grid_columns_for_max(4);
    }

    pub fn set_sidebar_mode(&mut self, mode: SidebarMode) {
        self.sidebar_mode = mode;
        self.sidebar_collapsed = mode != SidebarMode::Expanded;
    }

    pub fn cycle_sidebar_mode(&mut self) {
        self.cycle_sidebar_mode_effective(false);
    }

    /// Cycles sidebar mode respecting auto-folded narrow viewports (`< 780pt`):
    /// `Hidden -> Expanded`, `Collapsed | effective_folded -> Hidden`, `Expanded -> Collapsed`.
    pub fn cycle_sidebar_mode_effective(&mut self, effective_folded: bool) {
        let next = match self.sidebar_mode {
            SidebarMode::Hidden => SidebarMode::Expanded,
            SidebarMode::Collapsed => SidebarMode::Hidden,
            SidebarMode::Expanded if effective_folded => SidebarMode::Hidden,
            SidebarMode::Expanded => SidebarMode::Collapsed,
        };
        self.set_sidebar_mode(next);
    }

    pub fn effective_sidebar_mode(&self, viewport_w: f32) -> SidebarMode {
        if self.sidebar_mode == SidebarMode::Expanded
            && viewport_w > 0.0
            && viewport_w < PRISM_SIDEBAR_FOLD_BREAKPOINT
        {
            SidebarMode::Collapsed
        } else {
            self.sidebar_mode
        }
    }

    pub fn stage_width(&self, viewport_w: f32) -> f32 {
        (viewport_w - self.effective_sidebar_mode(viewport_w).width()).max(320.0)
    }

    /// Returns `true` when the active tool-hub page is displayed as a standalone full-stage
    /// subpage (pushed from Dashboard/outside Tools) with NO Tools Master Rail.
    pub fn is_standalone_subpage(&self) -> bool {
        self.page.is_tool_hub_member()
            && (self.standalone_subpage
                || (self.page == NavPage::Settings && self.settings_standalone))
    }

    /// Computes the actual inner pixel width available to the active detail pane
    /// (subtracting outer gutter and the `286`/`310pt` Tools Master Rail + `22pt` gap when split).
    pub fn detail_pane_width(&self, viewport_w: f32) -> f32 {
        let stage_w = self.stage_width(viewport_w);
        let gutter = if stage_w < 580.0 {
            16.0
        } else if stage_w >= 1160.0 {
            28.0
        } else {
            24.0
        };
        let content_w = (stage_w.min(1600.0) - 2.0 * gutter).max(320.0);
        if self.page.is_tool_hub_member()
            && !self.is_standalone_subpage()
            && stage_w >= PRISM_TOOLS_SPLIT_BREAKPOINT
        {
            let master_w = if stage_w >= 1220.0 { 310.0 } else { 286.0 };
            (content_w - master_w - 22.0).max(320.0)
        } else {
            content_w
        }
    }

    /// Opens any tool-hub page as a full-stage standalone pushed screen (e.g. from Dashboard
    /// Traffic / Connections / Transparent Proxy / TUN Mode / Settings gear) with a TitleBar `←`
    /// Back button and ZERO Tools Master Rail (1:1 Electron `openSubPage`).
    pub fn open_standalone_subpage(&mut self, next: NavPage) {
        if self.is_standalone_subpage() {
            if self.page != next && self.standalone_stack.last().copied() != Some(self.page) {
                self.standalone_stack.push(self.page);
            }
        } else if self.page != next {
            self.return_page = self.page;
            self.standalone_stack.clear();
        }
        self.standalone_subpage = true;
        self.settings_standalone = next == NavPage::Settings;
        self.navigate_internal(next, true);
    }

    /// Opens Settings as a full-stage standalone pushed screen (from Dashboard gear),
    /// remembering the caller page for the TitleBar `←` Back button.
    pub fn open_standalone_settings(&mut self) {
        self.open_standalone_subpage(NavPage::Settings);
    }

    /// Exits a standalone subpage back through `standalone_stack` or to `self.return_page`.
    pub fn go_back_from_standalone(&mut self) {
        if let Some(prev) = self.standalone_stack.pop() {
            self.standalone_subpage = true;
            self.settings_standalone = prev == NavPage::Settings;
            self.navigate_internal(prev, true);
            return;
        }
        self.standalone_subpage = false;
        self.settings_standalone = false;
        self.standalone_stack.clear();
        let target = if self.return_page.is_tool_hub_member() {
            NavPage::Dashboard
        } else {
            self.return_page
        };
        self.navigate(target);
    }

    /// Opens Updates directly on the requested tab (`App` or `Core`).
    /// Preserves standalone stack if already navigating from a standalone screen (e.g. Dashboard -> Settings -> Updates).
    pub fn open_updates_tab(&mut self, tab: UpdateTab) {
        self.update_tab = tab;
        if self.is_standalone_subpage() {
            self.open_standalone_subpage(NavPage::Updates);
        } else {
            self.standalone_subpage = false;
            self.settings_standalone = false;
            self.standalone_stack.clear();
            self.navigate(NavPage::Updates);
            self.tools_narrow_pushed = true;
        }
    }

    pub fn navigate_primary(&mut self, item: PrimaryNavItem) {
        self.close_popover();
        self.standalone_subpage = false;
        self.settings_standalone = false;
        self.standalone_stack.clear();
        match item {
            PrimaryNavItem::Dashboard => self.navigate(NavPage::Dashboard),
            PrimaryNavItem::Proxies => self.navigate(NavPage::Proxies),
            PrimaryNavItem::Profiles => self.navigate(NavPage::Profiles),
            PrimaryNavItem::Tools => {
                let target = if self.last_tool_page.is_tool_hub_member() {
                    self.last_tool_page
                } else {
                    NavPage::Connections
                };
                self.navigate(target);
                self.tools_narrow_pushed = false;
            }
            PrimaryNavItem::Settings => self.navigate(NavPage::Settings),
        }
    }

    pub fn navigate(&mut self, next: NavPage) {
        self.navigate_internal(next, false);
    }

    fn navigate_internal(&mut self, next: NavPage, preserve_standalone: bool) {
        self.close_popover();
        if !preserve_standalone {
            self.standalone_subpage = false;
            self.settings_standalone = false;
            self.standalone_stack.clear();
        }
        if next.is_tool_hub_member() {
            if !self.is_standalone_subpage() && !preserve_standalone {
                self.last_tool_page = next;
                self.tools_narrow_pushed = true;
            }
            if next == NavPage::WinBridge {
                self.app_proxy_scope = "win_bridge".into();
            } else if next == NavPage::AppProxy {
                self.app_proxy_scope = "tun".into();
            }
        } else if next == NavPage::Proxies {
            self.proxies_subtab = 0;
        } else if next == NavPage::PolicyGroups {
            self.proxies_subtab = 1;
        }
        if self.page == next {
            return;
        }
        self.policy_reorder_mode = false;
        if self.page == NavPage::Connections {
            self.dispatch(AppCommand::ConnectionsVisibilityChanged(false));
            self.clear_connections(current_unix_ms());
            self.tools.conn_limit = 120;
        }
        let was_logs = self.page == NavPage::Logs;
        let was_dashboard = self.page == NavPage::Dashboard;
        self.page = next;
        let now_dashboard = next == NavPage::Dashboard;
        if was_dashboard != now_dashboard {
            self.dispatch(AppCommand::DashboardVisibilityChanged(now_dashboard));
        }
        match next {
            NavPage::Logs => {
                self.log_stream_enabled = true;
                self.dispatch(AppCommand::SetLogStream(true));
                self.dispatch(AppCommand::RefreshRecentLogs);
            }
            NavPage::Settings => {
                if self.platform == PlatformKind::MacOS {
                    self.dispatch(AppCommand::RefreshPrivilegeStatus);
                    self.dispatch(AppCommand::RefreshAppBundles {
                        force: false,
                        scope: "tun".into(),
                    });
                }
                if self.settings.agent_control.enabled {
                    self.dispatch(AppCommand::RefreshAgentStatus);
                }
                self.dispatch(AppCommand::RefreshRemoteMcp);
            }
            NavPage::Connections => self.dispatch(AppCommand::ConnectionsVisibilityChanged(true)),
            NavPage::TrafficStats => {
                self.dispatch(AppCommand::RefreshTrafficStats {
                    range: self.traffic_range.clone(),
                });
                if self.installed_apps.is_empty() {
                    self.dispatch(AppCommand::RefreshInstalledApps { force: false });
                }
            }
            NavPage::PolicyGroups => self.dispatch(AppCommand::RefreshPolicyGroups),
            NavPage::Tailscale => self.dispatch(AppCommand::RefreshTailscale),
            NavPage::CloudSync => {
                if !self.settings.webdav_url.trim().is_empty()
                    && self.cloud_remote_meta.is_none()
                    && !self.cloud_sync_busy
                {
                    self.dispatch(AppCommand::CloudSyncInspect);
                }
            }
            NavPage::WinBridge | NavPage::AppProxy => {
                let scope = if next == NavPage::WinBridge {
                    "win_bridge"
                } else {
                    "tun"
                };
                if self.installed_apps.is_empty() {
                    self.dispatch(AppCommand::RefreshInstalledApps { force: false });
                }
                self.dispatch(AppCommand::RefreshRunningProcesses);
                self.dispatch(AppCommand::RefreshAppBundles {
                    force: false,
                    scope: scope.to_string(),
                });
            }
            NavPage::Routing if self.rule_sets.entries.is_empty() => {
                self.dispatch(AppCommand::RefreshRuleSets);
            }
            _ => {}
        }
        if was_logs && next != NavPage::Logs && self.log_stream_enabled {
            self.log_stream_enabled = false;
            self.dispatch(AppCommand::SetLogStream(false));
        }
    }

    /// Returns the mode-scoped TUN per-app entries (`per_app_bypass_entries` when bypass mode,
    /// `per_app_proxy_entries` when allowlist mode, falling back to legacy `per_app_entries`).
    pub fn active_tun_entries(&self) -> &[PerAppEntry] {
        if self.settings.per_app_bypass_mode {
            if let Some(ref list) = self.settings.per_app_bypass_entries {
                list.as_slice()
            } else {
                self.settings.per_app_entries.as_slice()
            }
        } else if let Some(ref list) = self.settings.per_app_proxy_entries {
            list.as_slice()
        } else {
            self.settings.per_app_entries.as_slice()
        }
    }

    /// Returns the mode-scoped TUN per-app bundles (`tun_bypass_bundles` when bypass mode,
    /// `tun_proxy_bundles` when allowlist mode, falling back to legacy `tun_app_bundles`).
    pub fn active_tun_bundles(&self) -> &[String] {
        if self.settings.per_app_bypass_mode {
            if let Some(ref list) = self.settings.tun_bypass_bundles {
                list.as_slice()
            } else {
                self.settings.tun_app_bundles.as_slice()
            }
        } else if let Some(ref list) = self.settings.tun_proxy_bundles {
            list.as_slice()
        } else {
            self.settings.tun_app_bundles.as_slice()
        }
    }

    pub fn push_toast(&mut self, tone: ToastTone, message: impl Into<String>) -> u64 {
        let id = self.toasts.push(tone, message);
        let delay_ms = match tone {
            ToastTone::Info | ToastTone::Success => 3_500,
            ToastTone::Warning | ToastTone::Error => 5_000,
        };
        self.dispatch(AppCommand::ScheduleToastDismiss { id, delay_ms });
        id
    }

    pub fn dismiss_toast(&mut self, id: u64) {
        self.toasts.dismiss(id);
    }

    pub fn begin_egress_probe(&mut self, seq: u64) -> bool {
        if seq < self.egress_probe_seq {
            return false;
        }
        self.egress_probe_seq = seq;
        true
    }

    pub fn defer_egress_probe(&mut self, seq: u64) {
        if self.begin_egress_probe(seq) {
            self.egress_ip = None;
            self.egress_loading = false;
            self.egress_has_probed = false;
            self.egress_error = None;
        }
    }

    /// Applies a resolved egress IP payload and caches direct country code for disconnected landmarks.
    pub fn apply_egress_result(&mut self, info: EgressIpInfo) {
        let cc = info.country_code.trim();
        if info.is_direct && cc.len() == 2 && cc.chars().all(|c| c.is_ascii_alphabetic()) {
            self.last_direct_country_code = Some(cc.to_ascii_uppercase());
        }
        self.egress_loading = false;
        self.egress_error = None;
        self.egress_has_probed = true;
        self.egress_ip = Some(info);
    }

    pub fn theme(&self, system_dark: bool) -> HacTheme {
        HacTheme::from_settings(
            &self.settings.theme_mode,
            self.settings.pure_black_dark,
            self.settings.seed_color_index.max(0) as usize,
            system_dark,
        )
    }

    pub fn strings(&self) -> &'static UiStrings {
        strings(Locale::from_code(&self.settings.language))
    }

    pub fn is_running(&self) -> bool {
        self.status.state == CoreState::Running
    }

    pub fn connection_busy(&self) -> bool {
        matches!(self.status.state, CoreState::Starting | CoreState::Stopping)
    }

    /// All dashboard styles and the sidebar operate on the same core session.
    pub fn toggle_connection(&mut self) {
        if self.connection_busy() {
            return;
        }
        self.status.state = if self.is_running() {
            CoreState::Stopping
        } else {
            CoreState::Starting
        };
        self.dispatch(AppCommand::ToggleConnect);
    }

    pub fn active_profile(&self) -> Option<&ProxyProfile> {
        let target_id = if self.status.active_profile_id > 0 {
            self.status.active_profile_id
        } else {
            self.settings.selected_profile_id
        };
        self.profiles.iter().find(|p| p.id == target_id)
    }

    /// Resolves the subscription/local group owning the active outbound profile (for `• own` pill dot).
    pub fn active_outbound_group_id(&self) -> i64 {
        if let Some(p) = self.active_profile()
            && self.groups.iter().any(|g| g.id == p.group_id)
        {
            return p.group_id;
        }
        if self.settings.selected_group_id > 0
            && self
                .groups
                .iter()
                .any(|g| g.id == self.settings.selected_group_id)
        {
            return self.settings.selected_group_id;
        }
        self.groups.first().map(|g| g.id).unwrap_or(0)
    }

    pub fn routing_origin(&self) -> Option<i64> {
        let id = self.active_outbound_group_id();
        self.groups
            .iter()
            .find(|g| {
                id > 0
                    && g.id == id
                    && self.settings.policy_groups_enabled.unwrap_or(false)
                    && g.import_mode
                        .as_deref()
                        .is_some_and(|m| m.eq_ignore_ascii_case("FULL_CONFIG"))
                    && (self.rules.iter().any(|r| r.origin_group_id == Some(id))
                        || g.final_outbound
                            .as_deref()
                            .is_some_and(|v| !v.trim().is_empty()))
            })
            .map(|g| g.id)
    }

    /// Full configurations without owned groups still use the global policy list.
    pub fn policy_origin_for_group(&self, id: i64) -> Option<i64> {
        (id > 0
            && self.groups.iter().any(|g| {
                g.id == id
                    && g.import_mode
                        .as_deref()
                        .is_some_and(|mode| mode.eq_ignore_ascii_case("FULL_CONFIG"))
            })
            && self
                .policy_groups
                .iter()
                .any(|pg| pg.origin_group_id == Some(id)))
        .then_some(id)
    }

    /// Count of distinct visible persisted policy groups in the currently active policy scope.
    pub fn visible_scoped_policy_group_count(&self) -> usize {
        let active = self.active_outbound_group_id();
        let origin = self.policy_origin_for_group(active).unwrap_or_default();
        let mut seen = HashSet::new();
        self.policy_groups
            .iter()
            .filter(|pg| pg.origin_group_id.unwrap_or_default() == origin && !pg.hidden)
            .filter(|pg| seen.insert(pg.tag.as_str()))
            .count()
    }

    /// Resolves the currently viewed Proxies group tab (auto-falling back to active outbound group
    /// or `groups[0]` when `proxy_group_filter` is `0` or stale — no synthetic "All" tab).
    pub fn effective_proxy_group_id(&self) -> i64 {
        if self.proxy_group_filter > 0
            && self.groups.iter().any(|g| g.id == self.proxy_group_filter)
        {
            return self.proxy_group_filter;
        }
        let outbound_gid = self.active_outbound_group_id();
        if outbound_gid > 0 {
            outbound_gid
        } else {
            self.groups.first().map(|g| g.id).unwrap_or(0)
        }
    }

    /// Returns the strictly loopback-verified sing-box native API root origin (`http://127.0.0.1:{port}`)
    /// without `/dashboard/` — the exact URL expected by `sing-box-dashboard` gRPC-Web clients.
    pub fn singbox_api_origin(&self) -> Option<String> {
        if self.status.state != CoreState::Running
            || self.status.native_dashboard_ready != Some(true)
        {
            return None;
        }
        let port = self.status.active_native_port.unwrap_or(0);
        if port < 1024 {
            return None;
        }
        Some(format!("http://127.0.0.1:{port}"))
    }

    /// Returns the strictly loopback-verified sing-box native dashboard URL when active,
    /// matching `#5` & `#19`'s zero-webview system-browser strategy.
    pub fn singbox_dashboard_url(&self) -> Option<String> {
        self.singbox_api_origin()
            .map(|origin| format!("{origin}/dashboard/"))
    }

    pub(crate) fn set_runtime_groups(&mut self, groups: Vec<OutboundGroupSnapshot>) {
        self.runtime_groups = groups.into();
    }

    pub(crate) fn apply_policy_latencies(
        &mut self,
        latencies: &std::collections::HashMap<i64, i64>,
    ) {
        self.runtime_groups.update_delays(latencies);
    }

    /// Applies an incoming `StateSnapshot` iff accepted by `SnapshotVersionGuard`.
    pub fn apply_snapshot(&mut self, snap: StateSnapshot) -> bool {
        if !self.snapshot_guard.accept_snapshot(Some(&snap)) {
            return false;
        }
        if !snap.settings.agent_control.enabled {
            self.agent_status = AgentStatusSummary::default();
        } else if self.page == NavPage::Settings
            && (!self.core_connected || self.settings.agent_control != snap.settings.agent_control)
        {
            self.dispatch(AppCommand::RefreshAgentStatus);
        }
        self.core_connected = true;
        self.core_error = snap.status.last_error.clone();
        self.restore_settings(snap.settings);
        self.groups = snap.groups;
        self.profiles = snap.profiles;
        self.traffic_profile_index = OnceLock::new();
        self.rules = snap.rules;
        if let Some(rp) = snap.routing_profiles {
            self.routing_profiles = rp;
        }
        if let Some(pg) = snap.policy_groups {
            self.policy_groups = pg;
        }
        if self.policy_reorder_mode
            && (!self.settings.policy_groups_enabled.unwrap_or(false)
                || self.visible_scoped_policy_group_count() < 2)
        {
            self.policy_reorder_mode = false;
        }
        if snap.status.state == CoreState::Stopped {
            self.set_runtime_groups(Vec::new());
        } else if let Some(rg) = snap.runtime_groups {
            self.set_runtime_groups(rg);
        }
        if let Some(ts) = snap.tailscale_status {
            self.tailscale_status = ts;
        }
        self.status = snap.status;
        if self.status.state != CoreState::Running {
            self.clear_connections(current_unix_ms());
        }
        self.privilege = snap.privilege;
        if !self.settings.dashboard_style.trim().is_empty() {
            self.dashboard_style = DashboardStyle::from_code(&self.settings.dashboard_style);
        } else if let Some(style_str) = self
            .settings
            .extra
            .get("dashboardStyle")
            .and_then(|v| v.as_str())
            .filter(|s| !s.trim().is_empty())
        {
            self.dashboard_style = DashboardStyle::from_code(style_str);
            self.settings.dashboard_style = self.dashboard_style.as_code().to_string();
        }
        if self.settings.proxy_grid_columns > 0 {
            self.proxy_grid_columns = (self.settings.proxy_grid_columns as usize).clamp(1, 4);
        } else if let Some(cols) = self
            .settings
            .extra
            .get("proxyGridColumns")
            .and_then(|v| v.as_u64())
            .filter(|&c| (1..=4).contains(&c))
        {
            self.proxy_grid_columns = cols as usize;
            self.settings.proxy_grid_columns = cols as i32;
        } else {
            self.proxy_grid_columns = 0;
        }
        self.sync_tool_edits_from_settings(false);
        true
    }

    /// Populates settings / cloud sync / Tailscale `TextEdit` inputs from `self.settings`.
    /// When `force == false`, only initializes unsynced forms so active typing is not clobbered.
    pub fn sync_tool_edits_from_settings(&mut self, force: bool) {
        if force || !self.tools.settings_edits_synced {
            let port = if self.settings.mixed_port > 0 {
                self.settings.mixed_port
            } else {
                2080
            };
            self.tools.mixed_port_edit.replace_text(port.to_string());
            let mtu = if self.settings.tun_mtu > 0 {
                self.settings.tun_mtu
            } else {
                9000
            };
            self.tools.tun_mtu_edit.replace_text(mtu.to_string());
            self.tools
                .remote_dns_edit
                .replace_text(self.settings.remote_dns.clone());
            self.tools
                .direct_dns_edit
                .replace_text(self.settings.direct_dns.clone());
            let host = self
                .settings
                .external_controller
                .host
                .clone()
                .filter(|h| !h.trim().is_empty())
                .unwrap_or_else(|| "127.0.0.1".to_string());
            self.tools.ctrl_host_edit.replace_text(host);
            let ctrl_port = if self.settings.external_controller.port > 0 {
                self.settings.external_controller.port
            } else {
                9090
            };
            self.tools
                .ctrl_port_edit
                .replace_text(ctrl_port.to_string());
            self.tools
                .ctrl_secret_edit
                .replace_text(self.settings.external_controller.secret.clone());
            let delay = self
                .settings
                .lightweight_delay_sec
                .unwrap_or(60)
                .clamp(1, 3600);
            self.tools.lw_delay_edit.replace_text(delay.to_string());
            self.tools.settings_edits_synced = true;
        }

        if force || !self.tools.sync_edits_synced {
            self.tools
                .sync_url_edit
                .replace_text(self.settings.webdav_url.clone());
            self.tools
                .sync_user_edit
                .replace_text(self.settings.webdav_username.clone());
            self.tools
                .sync_pass_edit
                .replace_text(self.settings.webdav_password.clone());
            self.tools
                .sync_enc_pass_edit
                .replace_text(self.settings.sync_encryption_password.clone());
            let file_name = if self.settings.sync_file_name.trim().is_empty() {
                "hacbox-sync-v1.json".to_string()
            } else {
                self.settings.sync_file_name.clone()
            };
            self.tools.sync_file_edit.replace_text(file_name);
            self.tools.sync_edits_synced = true;
        }

        if force || !self.tools.ts_edits_synced {
            let ts = self.settings.tailscale.clone().unwrap_or_default();
            self.tools
                .ts_hostname_edit
                .replace_text(ts.hostname.unwrap_or_default());
            self.tools
                .ts_control_url_edit
                .replace_text(ts.control_url.unwrap_or_default());
            self.tools
                .ts_auth_key_edit
                .replace_text(ts.auth_key.unwrap_or_default());
            self.tools.ts_ephemeral = ts.ephemeral.unwrap_or(false);
            self.tools.ts_accept_routes = ts.accept_routes.unwrap_or(false);
            self.tools.ts_exit_lan = ts.exit_node_allow_lan_access.unwrap_or(false);
            self.tools.ts_detour_proxy = ts
                .detour_mode
                .as_deref()
                .is_some_and(|m| m.eq_ignore_ascii_case("PROXY"));
            self.tools.ts_dirty = false;
            self.tools.ts_edits_synced = true;
        }
    }

    /// Synchronizes `self.modal_edits` from the currently active `self.modal` draft.
    pub fn sync_modal_edits_from_active(&mut self) {
        match &self.modal {
            ActiveModal::NodeEditor(d) => {
                self.modal_edits.node_name.replace_text(d.name.clone());
                self.modal_edits.node_server.replace_text(d.server.clone());
                self.modal_edits
                    .node_port
                    .replace_text(if d.server_port.trim().is_empty() {
                        "443".to_string()
                    } else {
                        d.server_port.clone()
                    });
                self.modal_edits
                    .node_auth
                    .replace_text(d.uuid_or_password.clone());
                self.modal_edits
                    .node_password
                    .replace_text(d.password.clone());
                self.modal_edits
                    .node_username
                    .replace_text(d.username.clone());
                self.modal_edits.node_method.replace_text(d.method.clone());
                self.modal_edits
                    .node_transport
                    .replace_text(if d.transport.trim().is_empty() {
                        "tcp".to_string()
                    } else {
                        d.transport.clone()
                    });
                self.modal_edits.node_sni.replace_text(d.sni.clone());
                self.modal_edits
                    .node_raw_json
                    .replace_text(d.raw_sing_box_json.clone());
                self.modal_edits.node_alpn.replace_text(d.alpn.clone());
                self.modal_edits
                    .node_reality_pbk
                    .replace_text(d.reality_public_key.clone());
                self.modal_edits
                    .node_reality_sid
                    .replace_text(d.reality_short_id.clone());
                self.modal_edits
                    .node_ech_config
                    .replace_text(extra_str(&d.extra, "echConfig"));
                self.modal_edits
                    .node_ech_query_server
                    .replace_text(extra_str(&d.extra, "echQueryServerName"));
                self.modal_edits
                    .node_vless_enc
                    .replace_text(extra_str(&d.extra, "vlessEncryption"));
                self.modal_edits
                    .node_vmess_alter_id
                    .replace_text(extra_str(&d.extra, "alterId"));
                self.modal_edits
                    .node_ws_host
                    .replace_text(extra_str(&d.extra, "transportHost"));
                self.modal_edits
                    .node_ws_path
                    .replace_text(extra_str(&d.extra, "transportPath"));
                self.modal_edits
                    .node_ws_early_data
                    .replace_text(extra_str(&d.extra, "wsEarlyData"));
                self.modal_edits
                    .node_ws_early_header
                    .replace_text(extra_str(&d.extra, "wsEarlyDataHeader"));
                self.modal_edits
                    .node_grpc_service
                    .replace_text(extra_str(&d.extra, "grpcServiceName"));
                self.modal_edits
                    .node_xhttp_extra
                    .replace_text(extra_str(&d.extra, "xhttpExtra"));
                self.modal_edits
                    .node_ss_plugin_opts
                    .replace_text(extra_str(&d.extra, "pluginOpts"));
                self.modal_edits
                    .node_hy2_up
                    .replace_text(extra_str(&d.extra, "upMbps"));
                self.modal_edits
                    .node_hy2_down
                    .replace_text(extra_str(&d.extra, "downMbps"));
                self.modal_edits
                    .node_hy2_obfs_pass
                    .replace_text(extra_str(&d.extra, "obfsPassword"));
                self.modal_edits
                    .node_hy2_ports
                    .replace_text(extra_str(&d.extra, "serverPorts"));
                self.modal_edits
                    .node_hy2_hop
                    .replace_text(extra_str(&d.extra, "hopInterval"));
                self.modal_edits
                    .node_wg_priv_key
                    .replace_text(extra_str(&d.extra, "wgPrivateKey"));
                self.modal_edits
                    .node_wg_peer_pub
                    .replace_text(extra_str(&d.extra, "wgPeerPublicKey"));
                self.modal_edits
                    .node_wg_psk
                    .replace_text(extra_str(&d.extra, "wgPreSharedKey"));
                self.modal_edits
                    .node_wg_addrs
                    .replace_text(extra_str(&d.extra, "wgLocalAddresses"));
                self.modal_edits
                    .node_wg_reserved
                    .replace_text(extra_str(&d.extra, "wgReserved"));
                self.modal_edits
                    .node_wg_mtu
                    .replace_text(extra_str(&d.extra, "wgMtu"));
                self.modal_edits
                    .node_mux_max_conns
                    .replace_text(extra_str(&d.extra, "muxMaxConnections"));
                self.modal_edits
                    .node_mux_min_streams
                    .replace_text(extra_str(&d.extra, "muxMinStreams"));
                self.modal_edits.node_auth_revealed = false;
                self.modal_edits.node_advanced_open = !d.raw_sing_box_json.trim().is_empty();
            }
            ActiveModal::ChainEditor(d) => {
                self.modal_edits.chain_name.replace_text(d.name.clone());
                self.modal_edits.chain_hop_input.clear();
                self.modal_edits.chain_hop_search.clear();
            }
            ActiveModal::ImportDialog(d) => {
                self.modal_edits.import_tab = d.initial_tab.unwrap_or_else(|| {
                    if !d.subscription_url.trim().is_empty() {
                        0
                    } else if !d.text.trim().is_empty() {
                        1
                    } else {
                        0
                    }
                });
                self.modal_edits.import_links.replace_text(d.text.clone());
                self.modal_edits
                    .import_group_name
                    .replace_text(d.group_name.clone());
                self.modal_edits
                    .import_sub_url
                    .replace_text(d.subscription_url.clone());
                self.modal_edits
                    .import_sub_name
                    .replace_text(d.group_name.clone());
                self.modal_edits
                    .import_sub_ua
                    .replace_text(d.user_agent.clone());
                let iv = if d.auto_update_interval_hr > 0 {
                    d.auto_update_interval_hr
                } else {
                    24
                };
                self.modal_edits
                    .import_sub_interval
                    .replace_text(iv.to_string());
            }
            ActiveModal::GroupEditor(d) => {
                self.modal_edits
                    .group_edit_name
                    .replace_text(d.name.clone());
                self.modal_edits
                    .group_edit_url
                    .replace_text(d.subscription_url.clone());
                self.modal_edits
                    .group_edit_ua
                    .replace_text(d.user_agent.clone());
                let iv = if d.auto_update_interval_hr > 0 {
                    d.auto_update_interval_hr
                } else {
                    24
                };
                self.modal_edits
                    .group_edit_interval
                    .replace_text(iv.to_string());
            }
            ActiveModal::OverridesEditor(d) => {
                self.modal_edits
                    .overrides_json
                    .replace_text(d.override_json.clone());
                self.modal_edits.overrides_prepend_rules.replace_text(
                    d.config
                        .prepend_rules
                        .as_ref()
                        .map(|v| v.join("\n"))
                        .unwrap_or_default(),
                );
                self.modal_edits.overrides_append_rules.replace_text(
                    d.config
                        .append_rules
                        .as_ref()
                        .map(|v| v.join("\n"))
                        .unwrap_or_default(),
                );
                self.modal_edits
                    .overrides_direct_dns
                    .replace_text(d.config.direct_dns.clone().unwrap_or_default());
                self.modal_edits
                    .overrides_remote_dns
                    .replace_text(d.config.remote_dns.clone().unwrap_or_default());
                self.modal_edits
                    .overrides_merge_patch
                    .replace_text(d.config.json_merge_patch.clone().unwrap_or_default());
                self.modal_edits.overrides_host_domain.clear();
                self.modal_edits.overrides_host_ips.clear();
            }
            ActiveModal::PolicyGroupEditor(d) => {
                self.modal_edits.pg_tag.replace_text(d.tag.clone());
                self.modal_edits
                    .pg_include_regex
                    .replace_text(d.include_regex.clone());
                self.modal_edits
                    .pg_exclude_regex
                    .replace_text(d.exclude_regex.clone());
                self.modal_edits
                    .pg_url
                    .replace_text(if d.url.trim().is_empty() {
                        "https://www.gstatic.com/generate_204".to_string()
                    } else {
                        d.url.clone()
                    });
                let iv = if d.interval_sec > 0 {
                    d.interval_sec
                } else {
                    600
                };
                let tol = if d.tolerance_ms > 0 {
                    d.tolerance_ms
                } else {
                    50
                };
                let idle = if d.idle_timeout_sec > 0 {
                    d.idle_timeout_sec
                } else {
                    1800
                };
                self.modal_edits.pg_interval.replace_text(iv.to_string());
                self.modal_edits.pg_tolerance.replace_text(tol.to_string());
                self.modal_edits
                    .pg_idle_timeout
                    .replace_text(idle.to_string());
                self.modal_edits.pg_member_input.clear();
                self.modal_edits.pg_node_search.clear();
            }
            ActiveModal::RoutingRuleEditor(d) => {
                self.modal_edits.rule_name.replace_text(d.name.clone());
                self.modal_edits
                    .rule_domains
                    .replace_text(d.domains.clone());
                self.modal_edits
                    .rule_suffixes
                    .replace_text(d.domain_suffixes.clone());
                self.modal_edits
                    .rule_keywords
                    .replace_text(d.domain_keywords.clone());
                self.modal_edits.rule_cidrs.replace_text(d.ip_cidrs.clone());
                self.modal_edits.rule_sets.replace_text(d.rule_sets.clone());
                self.modal_edits.rule_ports.replace_text(d.ports.clone());
                self.modal_edits
                    .rule_proc_names
                    .replace_text(d.process_names.clone());
                self.modal_edits
                    .rule_proc_paths
                    .replace_text(d.process_paths.clone());
                self.modal_edits
                    .rule_proc_regexes
                    .replace_text(d.process_path_regexes.clone());
                self.modal_edits.rule_app_search.clear();
            }
            ActiveModal::RoutingProfilesManager(d) => {
                if let Some(ref edit) = d.editing {
                    self.modal_edits
                        .rp_edit_name
                        .replace_text(edit.name.clone());
                } else {
                    self.modal_edits.rp_edit_name.clear();
                }
            }
            ActiveModal::RuleSetsDialog => {
                self.modal_edits.ruleset_tab = 0;
                self.modal_edits.ruleset_add_open = false;
                self.modal_edits.ruleset_format = "binary".to_string();
                self.modal_edits.ruleset_catalog_search.clear();
                self.modal_edits.ruleset_tag.clear();
                self.modal_edits.ruleset_name.clear();
                self.modal_edits.ruleset_url.clear();
                self.modal_edits.ruleset_error = None;
            }
            ActiveModal::PerAppManualRule(d) => {
                self.modal_edits.per_app_name.replace_text(d.name.clone());
                self.modal_edits
                    .per_app_pattern
                    .replace_text(d.pattern.clone());
            }
            ActiveModal::SettingsTextEditor(d) => {
                self.modal_edits
                    .settings_modal_value
                    .replace_text(d.value.clone());
            }
            ActiveModal::ControllerEditor(d) => {
                self.modal_edits
                    .ctrl_modal_host
                    .replace_text(d.host.clone());
                self.modal_edits
                    .ctrl_modal_port
                    .replace_text(d.port.clone());
                self.modal_edits
                    .ctrl_modal_secret
                    .replace_text(d.secret.clone());
                self.modal_edits
                    .ctrl_modal_panel_url
                    .replace_text(d.panel_url.clone());
            }
            ActiveModal::BackupImport => {
                self.tools.backup_import_edit.clear();
            }
            ActiveModal::CloudSyncEditor(kind) => {
                let kind = *kind;
                self.sync_tool_edits_from_settings(true);
                if kind == CloudSyncEditorKind::RestoreConfirm {
                    self.init_sync_restore_modules();
                }
            }
            ActiveModal::DataDirEditor => {
                self.modal_edits
                    .data_dir_path
                    .replace_text(self.data_dir.clone());
                self.modal_edits.data_dir_migrate = true;
                self.modal_edits.data_dir_error = None;
            }
            ActiveModal::LocalProxyDialog => {
                let port = if self.settings.mixed_port > 0 {
                    self.settings.mixed_port
                } else {
                    2080
                };
                self.modal_edits
                    .local_proxy_port
                    .replace_text(port.to_string());
                self.modal_edits.local_proxy_allow_lan = self.settings.allow_lan;
                self.modal_edits.local_proxy_error = None;
            }
            ActiveModal::TrafficFilter => {
                let b = self.tools.traffic_min_bytes;
                if b == 0 {
                    self.tools.traffic_threshold_unit = 1;
                    self.tools.traffic_threshold_edit.replace_text("0");
                } else if b >= 1024 * 1024 * 1024 && b.is_multiple_of(1024 * 1024 * 1024) {
                    self.tools.traffic_threshold_unit = 2;
                    self.tools
                        .traffic_threshold_edit
                        .replace_text((b / (1024 * 1024 * 1024)).to_string());
                } else if b >= 1024 * 1024 && b.is_multiple_of(1024 * 1024) {
                    self.tools.traffic_threshold_unit = 1;
                    self.tools
                        .traffic_threshold_edit
                        .replace_text((b / (1024 * 1024)).to_string());
                } else {
                    self.tools.traffic_threshold_unit = 0;
                    self.tools
                        .traffic_threshold_edit
                        .replace_text((b / 1024).to_string());
                }
            }
            ActiveModal::Onboarding => {
                self.modal_edits.onboarding_step = 0;
                self.modal_edits.onboarding_preset =
                    if self.launch.isolates_macos_proxy(self.platform) {
                        OnboardingPreset::LocalOnly
                    } else if self.bridge_supported()
                        && !self.bridge_needs_service()
                        && (self.platform != PlatformKind::MacOS
                            || self.privilege.win_bridge_available)
                    {
                        OnboardingPreset::SysAndBridge
                    } else {
                        OnboardingPreset::SysOnly
                    };
            }
            ActiveModal::ModeGuide => {
                self.modal_edits.mode_guide_tab = 0;
            }
            ActiveModal::None
            | ActiveModal::SmartSettings(_)
            | ActiveModal::QrImport(_)
            | ActiveModal::QuickRoute(_)
            | ActiveModal::ConnectionDetail(_)
            | ActiveModal::ConfigPreview(_)
            | ActiveModal::AgentAudit(_)
            | ActiveModal::AgentHelp
            | ActiveModal::LinuxManualPrivilege { .. }
            | ActiveModal::PrivilegePrompt { .. }
            | ActiveModal::ServiceRecovery
            | ActiveModal::TailscalePeerDetail(_)
            | ActiveModal::StartupUpdate
            | ActiveModal::StylePicker
            | ActiveModal::Confirm(_) => {}
        }
    }

    pub fn open_qr_import(&mut self, group_id: i64) {
        self.close_popover();
        self.qr_camera_preview = None;
        self.modal = ActiveModal::QrImport(QrImportDraft {
            group_id,
            tab: 0,
            stage: None,
            error: None,
            camera_phase: QrCameraPhase::Idle,
            camera_error: None,
            camera_session: 0,
        });
    }

    pub(crate) fn expire_locate_flash(&mut self, now: std::time::Instant, tx: &mut Tx) -> bool {
        let Some((_, until)) = self.locate_flash.as_ref() else {
            return false;
        };
        if *until <= now {
            self.locate_flash = None;
            return true;
        }
        tx.wake_after(until.saturating_duration_since(now));
        false
    }

    pub fn smart_active(&self) -> bool {
        let cfg = &self.settings.smart_mode;
        cfg.enabled
            && cfg.active
            && cfg.active_group_id == self.active_outbound_group_id()
            && !self.settings.policy_groups_enabled.unwrap_or(false)
            && !self
                .settings
                .outbound_mode
                .trim()
                .eq_ignore_ascii_case("DIRECT")
    }

    pub fn smart_target(&self) -> Option<(&ProxyProfile, i64)> {
        if !self.smart_active() || !self.is_running() {
            return None;
        }
        let group = self
            .runtime_groups
            .iter()
            .find(|g| g.tag == "proxy" && g.group_type == "smart")?;
        let id = group.resolved.strip_prefix("node_")?.parse::<i64>().ok()?;
        self.profiles
            .iter()
            .find(|p| p.id == id)
            .map(|p| (p, group.delay_ms))
    }

    pub fn smart_title(&self) -> String {
        self.smart_target()
            .map(|(p, _)| format!("Smart {}", p.name))
            .unwrap_or_else(|| "Smart".into())
    }

    pub fn open_smart_settings(&mut self) {
        self.close_popover();
        let target_group_id = {
            let gid = self.effective_proxy_group_id();
            if gid > 0 {
                gid
            } else {
                self.active_outbound_group_id()
            }
        };
        let mut cfg = self
            .settings
            .smart_mode
            .effective_group_config(target_group_id);
        if cfg.probe_interval_sec < 60 {
            cfg.probe_interval_sec = 60;
        }
        self.modal_edits.smart = [
            cfg.latency_weight.to_string(),
            cfg.stability_weight.to_string(),
            cfg.throughput_weight.to_string(),
            cfg.sticky_ttl_sec.to_string(),
            cfg.tolerance_ms.to_string(),
            cfg.probe_interval_sec.to_string(),
            cfg.include_regex.clone(),
            cfg.exclude_regex.clone(),
            cfg.priority_rules.clone(),
        ]
        .into_iter()
        .map(TextEdit::new)
        .collect();
        self.modal = ActiveModal::SmartSettings(SmartSettingsDraft {
            target_group_id,
            enabled: self.settings.smart_mode.enabled,
            group: cfg,
        });
    }

    pub fn open_node_editor(&mut self, draft: NodeEditorDraft) {
        self.close_popover();
        self.modal = ActiveModal::NodeEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_chain_editor(&mut self, mut draft: ChainEditorDraft) {
        self.close_popover();
        if draft.hops.len() < 2 {
            while draft.hops.len() < 2 {
                draft.hops.push(String::new());
            }
        }
        self.modal = ActiveModal::ChainEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_import_dialog(&mut self, draft: ImportDraft) {
        self.close_popover();
        self.modal = ActiveModal::ImportDialog(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_group_editor(&mut self, draft: GroupEditorDraft) {
        self.close_popover();
        self.modal = ActiveModal::GroupEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_overrides_editor(&mut self, mut draft: OverridesDraft) {
        self.close_popover();
        if draft.override_json.trim().is_empty() && !draft.config.enabled {
            if let Some(raw) = self.settings.override_json.as_deref()
                && !raw.trim().is_empty()
            {
                draft = OverridesDraft::from_raw_json(raw);
            }
        } else if !draft.override_json.trim().is_empty()
            && !draft.config.enabled
            && draft.hosts_rows.is_empty()
            && draft.config.prepend_rules.is_none()
            && draft.config.append_rules.is_none()
            && draft.config.json_merge_patch.is_none()
        {
            let parsed = OverridesDraft::from_raw_json(&draft.override_json);
            draft.config = parsed.config;
            draft.hosts_rows = parsed.hosts_rows;
        }
        self.modal = ActiveModal::OverridesEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_policy_group_editor(&mut self, mut draft: PolicyGroupDraft) {
        self.close_popover();
        if draft.node_source.is_empty() {
            draft.node_source =
                PolicyGroupDraft::source_mode(draft.include_all_nodes, &draft.source_group_ids)
                    .into();
        }
        if draft.id == 0 {
            draft.initial_rules =
                PolicyGroupDraft::snapshot_rules("", draft.origin_group_id, &self.rules);
        }
        self.modal = ActiveModal::PolicyGroupEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_routing_rule_editor(&mut self, draft: RoutingRuleDraft) {
        self.close_popover();
        self.modal = ActiveModal::RoutingRuleEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_routing_profiles_manager(&mut self) {
        self.close_popover();
        self.modal = ActiveModal::RoutingProfilesManager(RoutingProfilesManagerDraft::default());
        self.sync_modal_edits_from_active();
    }

    pub fn open_rule_sets_dialog(&mut self) {
        self.close_popover();
        self.modal = ActiveModal::RuleSetsDialog;
        self.sync_modal_edits_from_active();
        self.dispatch(AppCommand::RefreshRuleSets);
    }

    /// Opens the 1:1 Electron / Android Quick Local Proxy Settings dialog from Dashboard.
    pub fn open_local_proxy_dialog(&mut self) {
        self.dispatch(AppCommand::RefreshRemoteMcp);
        self.close_popover();
        self.modal = ActiveModal::LocalProxyDialog;
        self.sync_modal_edits_from_active();
    }

    pub fn mcp_uses_port(&self, port: u16) -> bool {
        self.remote_mcp
            .as_ref()
            .is_some_and(|r| r.local_enabled && r.local_port == port)
    }

    pub fn open_per_app_manual_rule(&mut self, scope: impl Into<String>) {
        self.close_popover();
        let default_mode = if self.platform == PlatformKind::MacOS {
            "bundle_prefix"
        } else {
            "process_name"
        };
        self.modal = ActiveModal::PerAppManualRule(PerAppManualRuleDraft {
            scope: scope.into(),
            name: String::new(),
            match_mode: default_mode.to_string(),
            pattern: String::new(),
        });
        self.sync_modal_edits_from_active();
    }

    pub fn finish_rule_save(&mut self, rule: &RoutingRule, error: Option<&str>) {
        let pending = match &mut self.modal {
            ActiveModal::QuickRoute(d) if Some(d.group_id) == rule.quick_group_id => {
                std::mem::take(&mut d.saving)
            }
            ActiveModal::RoutingRuleEditor(d)
                if rule.quick_group_id.is_none() && d.id == rule.id =>
            {
                std::mem::take(&mut d.saving)
            }
            _ => false,
        };
        if let Some(message) = error {
            self.push_toast(ToastTone::Error, message.to_owned());
        } else {
            if pending {
                self.close_modal();
            }
            if rule.quick_group_id.is_some() {
                self.push_toast(ToastTone::Success, rule.name.clone());
            }
        }
    }

    pub fn open_quick_route(&mut self, draft: QuickRouteDraft) {
        self.close_popover();
        self.modal = ActiveModal::QuickRoute(draft);
    }

    pub fn open_connection_detail(&mut self, conn: &ActiveConnection) {
        self.close_popover();
        let rate = self
            .connection_rates
            .get(&conn.id)
            .copied()
            .unwrap_or_default();
        self.modal = ActiveModal::ConnectionDetail(ConnectionDetailState {
            id: conn.id.clone(),
            snapshot: conn.clone(),
            up_rate: rate.up_rate,
            down_rate: rate.down_rate,
            closed: false,
            closed_at_ms: None,
        });
    }

    /// Updates active connections, computes client-side per-connection byte/s rates from
    /// consecutive snapshots, and live-updates or freezes an open `ConnectionDetail` modal.
    pub fn apply_connections(&mut self, conns: Vec<ActiveConnection>, now_ms: i64) {
        let mut next_rates = HashMap::with_capacity(conns.len());
        let mut next_samples = HashMap::with_capacity(conns.len());

        for conn in &conns {
            if let Some(prev) = self.connection_prev_samples.get(&conn.id) {
                let dt_ms = now_ms.saturating_sub(prev.sampled_at_ms);
                if dt_ms >= 250 {
                    let du = conn.upload.saturating_sub(prev.upload).max(0) as u128;
                    let dd = conn.download.saturating_sub(prev.download).max(0) as u128;
                    let dt = dt_ms as u128;
                    let rate = ConnectionRate {
                        up_rate: ((du * 1000) / dt) as u64,
                        down_rate: ((dd * 1000) / dt) as u64,
                    };
                    next_rates.insert(conn.id.clone(), rate);
                    next_samples.insert(
                        conn.id.clone(),
                        ConnectionRateSample {
                            upload: conn.upload,
                            download: conn.download,
                            sampled_at_ms: now_ms,
                        },
                    );
                } else {
                    let prev_rate = self
                        .connection_rates
                        .get(&conn.id)
                        .copied()
                        .unwrap_or_default();
                    next_rates.insert(conn.id.clone(), prev_rate);
                    next_samples.insert(conn.id.clone(), *prev);
                }
            } else {
                next_rates.insert(conn.id.clone(), ConnectionRate::default());
                next_samples.insert(
                    conn.id.clone(),
                    ConnectionRateSample {
                        upload: conn.upload,
                        download: conn.download,
                        sampled_at_ms: now_ms,
                    },
                );
            }
        }

        if let ActiveModal::ConnectionDetail(ref mut detail) = self.modal {
            if let Some(live) = conns.iter().find(|c| c.id == detail.id) {
                let rate = next_rates.get(&live.id).copied().unwrap_or_default();
                detail.snapshot = live.clone();
                detail.up_rate = rate.up_rate;
                detail.down_rate = rate.down_rate;
                detail.closed = false;
                detail.closed_at_ms = None;
            } else if !detail.closed {
                detail.closed = true;
                detail.up_rate = 0;
                detail.down_rate = 0;
                detail.closed_at_ms = Some(now_ms);
            }
        }

        self.connections = conns;
        self.connection_rates = next_rates;
        self.connection_prev_samples = next_samples;
    }

    pub fn clear_connections(&mut self, now_ms: i64) {
        self.connections.clear();
        self.connection_rates.clear();
        self.connection_prev_samples.clear();
        if let ActiveModal::ConnectionDetail(ref mut detail) = self.modal
            && !detail.closed
        {
            detail.closed = true;
            detail.up_rate = 0;
            detail.down_rate = 0;
            detail.closed_at_ms = Some(now_ms);
        }
    }

    pub fn open_agent_audit(&mut self) {
        self.close_popover();
        self.modal = ActiveModal::AgentAudit(AgentAudit::Loading);
        self.dispatch(AppCommand::RefreshAgentAudit);
    }

    pub fn apply_agent_action(&mut self, action: AgentAction) {
        if self.settings.agent_control.notify_gui_on_write {
            let summary = self.strings().agent_action(&action.method);
            self.push_toast(ToastTone::Info, format!("Agent: {summary}"));
        }
        if matches!(
            self.modal,
            ActiveModal::AgentAudit(
                AgentAudit::Ready {
                    restoring: false,
                    ..
                } | AgentAudit::Loading
            )
        ) {
            self.dispatch(AppCommand::RefreshAgentAudit);
        }
    }

    pub fn open_settings_text_editor(&mut self, draft: SettingsTextEditorDraft) {
        self.close_popover();
        self.modal = ActiveModal::SettingsTextEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_controller_editor(&mut self, draft: ControllerEditorDraft) {
        self.close_popover();
        self.modal = ActiveModal::ControllerEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_config_preview(&mut self) {
        self.close_popover();
        self.modal = ActiveModal::ConfigPreview(ConfigPreviewDraft {
            loading: true,
            ..Default::default()
        });
        self.dispatch(AppCommand::PreviewConfig {
            override_json: None,
        });
    }

    pub fn open_backup_import(&mut self) {
        self.close_popover();
        self.modal = ActiveModal::BackupImport;
        self.sync_modal_edits_from_active();
    }

    pub fn open_linux_manual_privilege(&mut self, command: String) {
        self.close_popover();
        self.modal = ActiveModal::LinuxManualPrivilege { command };
    }

    pub fn open_cloud_sync_editor(&mut self, kind: CloudSyncEditorKind) {
        self.close_popover();
        self.modal = ActiveModal::CloudSyncEditor(kind);
        self.sync_modal_edits_from_active();
    }

    pub fn open_data_dir_editor(&mut self) {
        self.close_popover();
        self.modal = ActiveModal::DataDirEditor;
        self.sync_modal_edits_from_active();
    }

    /// Returns the canonically ordered active Cloud Sync module list (defaults to all 7 when empty).
    pub fn effective_sync_modules(&self) -> Vec<String> {
        let mut selected: Vec<String> = ALL_SYNC_MODULES
            .iter()
            .filter(|id| {
                self.settings
                    .sync_modules
                    .iter()
                    .any(|s| s.trim().eq_ignore_ascii_case(id))
            })
            .map(|id| (*id).to_string())
            .collect();
        if selected.is_empty() {
            selected = ALL_SYNC_MODULES
                .iter()
                .map(|id| (*id).to_string())
                .collect();
        }
        selected
    }

    pub fn is_sync_module_selected(&self, id: &str) -> bool {
        if self.settings.sync_modules.is_empty() {
            return true;
        }
        self.settings
            .sync_modules
            .iter()
            .any(|s| s.trim().eq_ignore_ascii_case(id))
    }

    pub fn toggle_sync_module(&mut self, id: &str) {
        let mut current = self.effective_sync_modules();
        if let Some(pos) = current.iter().position(|x| x.eq_ignore_ascii_case(id)) {
            if current.len() <= 1 {
                return;
            }
            current.remove(pos);
        } else if ALL_SYNC_MODULES.iter().any(|x| x.eq_ignore_ascii_case(id)) {
            current.push(id.to_ascii_lowercase());
            current.sort_by_key(|k| {
                ALL_SYNC_MODULES
                    .iter()
                    .position(|x| x.eq_ignore_ascii_case(k))
                    .unwrap_or(99)
            });
        }
        self.settings.sync_modules = current;
        self.dispatch(AppCommand::SaveSettings {
            settings: Box::new(self.settings.clone()),
            fields: vec!["syncModules".into()],
            reload_if_running: false,
        });
    }

    pub fn init_sync_restore_modules(&mut self) {
        let preferred = self.effective_sync_modules();
        let next = if let Some(meta) = self.cloud_remote_meta.as_ref().filter(|m| m.exists)
            && !meta.modules.is_empty()
        {
            let compatible_ids: Vec<String> = meta
                .modules
                .iter()
                .filter(|m| m.present && m.compatible)
                .map(|m| m.id.clone())
                .collect();
            let intersected: Vec<String> = compatible_ids
                .iter()
                .filter(|id| preferred.iter().any(|p| p.eq_ignore_ascii_case(id)))
                .cloned()
                .collect();
            if intersected.is_empty() {
                compatible_ids
            } else {
                intersected
            }
        } else {
            preferred
        };
        self.tools.sync_restore_modules = next;
    }

    pub fn toggle_sync_restore_module(&mut self, id: &str) {
        if let Some(pos) = self
            .tools
            .sync_restore_modules
            .iter()
            .position(|x| x.eq_ignore_ascii_case(id))
        {
            self.tools.sync_restore_modules.remove(pos);
        } else {
            self.tools
                .sync_restore_modules
                .push(id.to_ascii_lowercase());
            self.tools.sync_restore_modules.sort_by_key(|k| {
                ALL_SYNC_MODULES
                    .iter()
                    .position(|x| x.eq_ignore_ascii_case(k))
                    .unwrap_or(99)
            });
        }
    }

    pub fn is_using_custom_data_dir(&self) -> bool {
        let def = hacbox_platform::default_os_data_dir();
        if self.launch.data_dir_override.is_some() {
            return hacbox_platform::read_custom_data_dir(&def).is_some();
        }
        !hacbox_platform::paths_equal(std::path::Path::new(&self.data_dir), &def)
    }

    pub fn open_tailscale_peer_detail(&mut self, stable_id: String) {
        self.close_popover();
        self.modal = ActiveModal::TailscalePeerDetail(stable_id);
    }

    pub fn open_traffic_filter(&mut self) {
        self.close_popover();
        self.modal = ActiveModal::TrafficFilter;
        self.sync_modal_edits_from_active();
    }

    pub fn open_onboarding(&mut self) {
        self.close_popover();
        self.modal = ActiveModal::Onboarding;
        self.sync_modal_edits_from_active();
    }

    pub fn open_confirm(&mut self, confirm: ConfirmDialogState) {
        self.close_popover();
        self.modal = ActiveModal::Confirm(confirm);
    }

    pub fn open_style_picker(&mut self) {
        self.close_popover();
        self.modal = ActiveModal::StylePicker;
    }

    pub fn open_mode_guide(&mut self) {
        self.close_popover();
        self.modal = ActiveModal::ModeGuide;
        self.sync_modal_edits_from_active();
    }

    pub fn close_modal(&mut self) {
        if let ActiveModal::QrImport(ref d) = self.modal
            && (d.tab == 1 || d.camera_phase != QrCameraPhase::Idle)
        {
            self.dispatch(AppCommand::StopQrCameraScan);
        }
        self.qr_camera_preview = None;
        self.close_popover();
        if matches!(self.modal, ActiveModal::ServiceRecovery) {
            self.dispatch(AppCommand::CancelServiceRecovery);
        }
        self.modal = ActiveModal::None;
        if std::mem::take(&mut self.pending_service_retry) {
            self.queue_service_retry();
        } else if let Some(for_winbridge) = self.pending_stale_service_prompt.take()
            && self.core_mode != CoreTransportMode::Service
        {
            self.modal = ActiveModal::PrivilegePrompt { for_winbridge };
        }
    }

    /// Copies text directly via Rune's `Tx` and pushes a localized confirmation toast.
    pub fn copy_text_with_toast(&mut self, tx: &mut Tx, text: impl Into<String>) {
        tx.copy(text.into());
        self.push_toast(ToastTone::Success, self.strings().copied);
    }

    /// Directly reads the system clipboard via Rune's `Tx` and immediately imports URI/links
    /// without opening `ImportDialog`, matching Electron `ProxiesPage` & `ProfilesPage`
    /// TitleBar Clipboard actions (strictly text-only; image QR decoding belongs inside `QrImportDialog`).
    pub fn import_clipboard_text_direct(&mut self, tx: &mut Tx, group_id: i64) {
        self.close_popover();
        tx.read_clipboard(move |st: &mut HacAppState, content, _| {
            let trimmed = content.text().trim();
            if !trimmed.is_empty() {
                st.dispatch(AppCommand::ImportLinks {
                    text: trimmed.to_string(),
                    group_id,
                    group_name: String::new(),
                });
            } else {
                st.push_toast(ToastTone::Info, st.strings().clipboard_empty);
            }
        });
    }

    /// Reads clipboard via Rune's `Tx` and dispatches QR image decode or text link import.
    pub fn read_qr_clipboard(&mut self, tx: &mut Tx, group_id: i64) {
        if let ActiveModal::QrImport(ref mut d) = self.modal {
            d.error = None;
            d.stage = Some("reading".to_string());
        }
        tx.read_clipboard(move |st: &mut HacAppState, content, _| {
            if let Some(img) = content.image() {
                if let ActiveModal::QrImport(ref mut d) = st.modal {
                    d.stage = Some("decoding".to_string());
                }
                st.dispatch(AppCommand::ImportQrImageBytes {
                    png_bytes: img.png().to_vec(),
                    group_id,
                });
            } else if !content.text().trim().is_empty() {
                if let ActiveModal::QrImport(ref mut d) = st.modal {
                    d.stage = Some("importing".to_string());
                }
                st.dispatch(AppCommand::ImportLinks {
                    text: content.text().to_string(),
                    group_id,
                    group_name: String::new(),
                });
            } else {
                let msg = st.strings().clipboard_empty.to_string();
                if let ActiveModal::QrImport(ref mut d) = st.modal {
                    d.stage = None;
                    d.error = Some(msg);
                } else {
                    st.push_toast(ToastTone::Warning, msg);
                }
            }
        });
    }

    /// Opens an `http://` or `https://` URL directly via Rune's `Tx` with toast error fallback.
    pub fn open_url_via_tx(&mut self, tx: &mut Tx, url: impl Into<String>) {
        let u = url.into();
        let trimmed = u.trim();
        if !(trimmed.starts_with("https://") || trimmed.starts_with("http://")) {
            return;
        }
        let _ = tx.open_url_then(trimmed, |st: &mut HacAppState, res, _| {
            if let Err(e) = res {
                st.push_toast(ToastTone::Error, format!("Failed to open URL: {e}"));
            }
        });
    }

    /// Applies an incoming `CoreStatus` iff accepted by `SnapshotVersionGuard`.
    pub fn apply_status(&mut self, status: CoreStatus) -> bool {
        if !self.snapshot_guard.accept_status(Some(&status)) {
            return false;
        }
        self.core_connected = true;
        self.core_error = status.last_error.clone();
        if status.state == CoreState::Stopped {
            self.set_runtime_groups(Vec::new());
        }
        self.status = status;
        if self.status.state != CoreState::Running {
            self.clear_connections(current_unix_ms());
        }
        true
    }

    pub fn apply_stats(&mut self, stats: CoreStatsSnapshot) {
        self.traffic_history.push(TrafficTick {
            up_bytes_per_sec: stats.uplink_rate.max(0) as f64,
            down_bytes_per_sec: stats.downlink_rate.max(0) as f64,
            proxy_up_rate: stats.proxy_up_rate.max(0) as f64,
            proxy_down_rate: stats.proxy_down_rate.max(0) as f64,
        });
        self.live_stats.publish(&stats);
        self.stats = stats;
    }

    /// Flushes a batch of buffered background 1s stats ticks into `traffic_history` alongside the
    /// newest snapshot (used when returning to `NavPage::Dashboard` after off-Dashboard `LiveText`
    /// updates so the 60s throughput spline stays completely continuous).
    pub fn apply_stats_batch(&mut self, latest: CoreStatsSnapshot, ticks: Vec<TrafficTick>) {
        for tick in ticks {
            self.traffic_history.push(tick);
        }
        self.live_stats.publish(&latest);
        self.stats = latest;
    }

    pub(crate) fn installed_app_icon(
        &self,
        path: Option<&str>,
        app_id: &str,
        label: &str,
    ) -> Option<&str> {
        let index = self
            .installed_icon_index
            .get_or_init(|| InstalledIconIndex::build(&self.installed_apps));
        let pos = index.lookup(path, app_id, label)?;
        self.installed_apps.get(pos)?.icon_data.as_deref()
    }

    pub(crate) fn traffic_profile(&self, id: i64) -> Option<&ProxyProfile> {
        let index = self.traffic_profile_index.get_or_init(|| {
            self.profiles
                .iter()
                .enumerate()
                .map(|(i, profile)| (profile.id, i))
                .collect()
        });
        self.profiles.get(*index.get(&id)?)
    }

    pub fn apply_installed_apps(&mut self, seq: u64, apps: Vec<InstalledAppInfo>) -> bool {
        if seq < self.apps_req_seq {
            return false;
        }
        self.apps_req_seq = seq;
        self.apps_loading = false;
        self.installed_apps = apps;
        self.installed_icon_index = OnceLock::new();
        true
    }

    pub fn apply_running_processes(&mut self, seq: u64, procs: Vec<RunningProcessInfo>) -> bool {
        if seq < self.processes_req_seq {
            return false;
        }
        self.processes_req_seq = seq;
        self.running_processes = procs;
        true
    }

    pub fn apply_app_bundles(&mut self, seq: u64, bundles: Vec<AppBundleInfo>) -> bool {
        if seq < self.bundles_req_seq {
            return false;
        }
        self.bundles_req_seq = seq;
        self.app_bundles = bundles;
        true
    }

    pub fn begin_tool_sync(&mut self, id: &str) -> bool {
        self.syncing_tools.insert(id.to_string())
    }

    pub fn finish_tool_sync(&mut self, id: &str) {
        self.syncing_tools.remove(id);
    }
}
