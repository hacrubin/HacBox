//! Central UI state, navigation/modal models, ring buffers, and guards for HacBox Desktop.

use std::collections::{BTreeMap, HashSet, VecDeque};
use std::path::PathBuf;

use hacbox_core_client::{
    ActiveConnection, AppBundleInfo, AppSettings, CloudRemoteMeta, CoreLogEntry, CoreState,
    CoreStatsSnapshot, CoreStatus, CoreTransportMode, EgressIpInfo, InstalledAppInfo,
    MAX_RECENT_LOGS, OutboundGroupSnapshot, PolicyGroup, PrivilegeStatus, ProxyGroup, ProxyProfile,
    RoutingProfile, RoutingRule, RuleSetsListResponse, RunningProcessInfo, SnapshotVersionGuard,
    StateSnapshot, SystemProxyCheck, TailscalePingResult, TailscaleStatusSnapshot,
    TrafficStatsResponse, compare_log_entries,
};
use hacbox_platform::PlatformKind;
use hacbox_ui::{
    DashboardStyleKind, HacTheme, Locale, PRISM_SIDEBAR_FOLD_BREAKPOINT, PrimaryNavItem,
    SidebarMode, ToastTone, UiStrings, strings,
};
use hacbox_updater::DesktopUpdateState;
use rune::{TextEdit, Tx};
use rune_kit::SelectState;

use crate::commands::{AppCommand, CommandBus};

pub const TRAFFIC_HISTORY_CAPACITY: usize = 60;
pub const MAX_TOASTS: usize = 4;

/// CLI flags parsed once at startup (`--silent`/`--start-minimized`, `--show`, `--data-dir <path>`).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct LaunchOptions {
    pub start_minimized: bool,
    pub force_show: bool,
    pub data_dir_override: Option<PathBuf>,
}

impl LaunchOptions {
    pub fn from_env() -> Self {
        Self::parse_args(std::env::args().skip(1))
    }

    pub fn parse_args<I, S>(args: I) -> Self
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
                "--data-dir" => {
                    if let Some(val) = iter.next() {
                        let p = val.as_ref().trim();
                        if !p.is_empty() {
                            opts.data_dir_override = Some(PathBuf::from(p));
                        }
                    }
                }
                _ => {
                    if let Some(rest) = a.strip_prefix("--data-dir=") {
                        let p = rest.trim();
                        if !p.is_empty() {
                            opts.data_dir_override = Some(PathBuf::from(p));
                        }
                    }
                }
            }
        }
        opts
    }

    pub fn is_isolated_test_run(&self) -> bool {
        self.data_dir_override.is_some()
    }
}

/// Primary sidebar navigation pages (all 13 HacBox Desktop screens).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
pub enum NavPage {
    #[default]
    Dashboard,
    Proxies,
    PolicyGroups,
    Profiles,
    Routing,
    AppProxy,
    TrafficStats,
    Connections,
    Logs,
    Tailscale,
    CloudSync,
    Settings,
    Updates,
}

impl NavPage {
    pub const ALL: [Self; 13] = [
        Self::Dashboard,
        Self::Proxies,
        Self::PolicyGroups,
        Self::Profiles,
        Self::Routing,
        Self::AppProxy,
        Self::TrafficStats,
        Self::Connections,
        Self::Logs,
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
            Self::AppProxy => "nav-app-proxy",
            Self::TrafficStats => "nav-traffic-stats",
            Self::Connections => "nav-connections",
            Self::Logs => "nav-logs",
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
            Self::AppProxy => "AP",
            Self::TrafficStats => "TR",
            Self::Connections => "CN",
            Self::Logs => "LG",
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
            Self::AppProxy => s.nav_app_proxy,
            Self::TrafficStats => s.nav_traffic,
            Self::Connections => s.nav_connections,
            Self::Logs => s.nav_logs,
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
                | Self::AppProxy
                | Self::TrafficStats
                | Self::Connections
                | Self::Logs
                | Self::Tailscale
                | Self::CloudSync
                | Self::Updates
        )
    }

    /// Maps every deep-link `NavPage` to its 4+1 primary Electron sidebar destination.
    pub const fn primary_nav(self) -> PrimaryNavItem {
        match self {
            Self::Dashboard => PrimaryNavItem::Dashboard,
            Self::Proxies | Self::PolicyGroups => PrimaryNavItem::Proxies,
            Self::Profiles => PrimaryNavItem::Profiles,
            Self::Settings => PrimaryNavItem::Settings,
            Self::Routing
            | Self::AppProxy
            | Self::TrafficStats
            | Self::Connections
            | Self::Logs
            | Self::Tailscale
            | Self::CloudSync
            | Self::Updates => PrimaryNavItem::Tools,
        }
    }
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
    pub username: String,
    pub method: String,
    pub transport: String,
    pub tls_enabled: bool,
    pub sni: String,
    pub allow_insecure: bool,
    pub raw_sing_box_json: String,
}

impl NodeEditorDraft {
    pub fn from_profile(p: &ProxyProfile) -> Self {
        Self {
            id: p.id,
            group_id: p.group_id,
            name: p.name.clone(),
            protocol: p.protocol.clone(),
            server: p.config.server.clone(),
            server_port: p.config.server_port.to_string(),
            uuid_or_password: p
                .config
                .uuid
                .clone()
                .or_else(|| p.config.password.clone())
                .unwrap_or_default(),
            username: p.config.username.clone().unwrap_or_default(),
            method: p.config.method.clone().unwrap_or_default(),
            transport: p.config.transport.clone().unwrap_or_default(),
            tls_enabled: p.config.tls_enabled.unwrap_or(false),
            sni: p.config.sni.clone().unwrap_or_default(),
            allow_insecure: p.config.allow_insecure.unwrap_or(false),
            raw_sing_box_json: p.config.raw_sing_box_json.clone().unwrap_or_default(),
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct ChainEditorDraft {
    pub id: i64,
    pub group_id: i64,
    pub name: String,
    pub hops: Vec<String>,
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
}

#[derive(Debug, Clone, Default)]
pub struct OverridesDraft {
    pub override_json: String,
    pub preview_output: Option<String>,
    pub check_error: Option<String>,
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
}

#[derive(Debug, Clone, Default)]
pub struct RoutingRuleDraft {
    pub id: i64,
    pub name: String,
    pub enabled: bool,
    pub outbound: String,
    pub domains: String,
    pub domain_suffixes: String,
    pub domain_keywords: String,
    pub ip_cidrs: String,
    pub rule_sets: String,
    pub ports: String,
    pub process_names: String,
    pub process_paths: String,
    pub profile_id: String,
}

#[derive(Debug, Clone)]
pub struct ConfirmDialogState {
    pub title: String,
    pub description: String,
    pub confirm_label: String,
    pub destructive: bool,
    pub on_confirm: AppCommand,
}

/// Active modal dialog overlay state.
#[derive(Debug, Clone, Default)]
pub enum ActiveModal {
    #[default]
    None,
    NodeEditor(NodeEditorDraft),
    ChainEditor(ChainEditorDraft),
    ImportDialog(ImportDraft),
    OverridesEditor(OverridesDraft),
    PolicyGroupEditor(PolicyGroupDraft),
    RoutingRuleEditor(RoutingRuleDraft),
    RuleSetsDialog,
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
}

impl LogBuffer {
    pub fn replace_all(&mut self, mut logs: Vec<CoreLogEntry>) {
        logs.sort_by(compare_log_entries);
        if logs.len() > MAX_RECENT_LOGS {
            logs.drain(0..(logs.len() - MAX_RECENT_LOGS));
        }
        self.entries = logs;
    }

    pub fn push(&mut self, entry: CoreLogEntry) {
        if self.entries.last().is_some_and(|e| e.id == entry.id) {
            return;
        }
        self.entries.push(entry);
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

    // Connections
    pub conn_search_edit: TextEdit,
    pub conn_outbound_filter: usize,

    // Logs
    pub log_search_edit: TextEdit,
    pub log_paused: bool,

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
            conn_search_edit: TextEdit::default(),
            conn_outbound_filter: 0,
            log_search_edit: TextEdit::default(),
            log_paused: false,
            ts_tab: 0,
            ts_hostname_edit: TextEdit::default(),
            ts_control_url_edit: TextEdit::default(),
            ts_auth_key_edit: TextEdit::default(),
            ts_auth_key_revealed: false,
            ts_ephemeral: false,
            ts_accept_routes: false,
            ts_exit_lan: false,
            ts_detour_proxy: false,
            ts_edits_synced: false,
            sync_url_edit: TextEdit::default(),
            sync_user_edit: TextEdit::default(),
            sync_pass_edit: TextEdit::default(),
            sync_pass_revealed: false,
            sync_enc_pass_edit: TextEdit::default(),
            sync_enc_revealed: false,
            sync_file_edit: TextEdit::new("hacbox-backup.json"),
            sync_edits_synced: false,
            mixed_port_edit: TextEdit::new("7890"),
            tun_mtu_edit: TextEdit::new("9000"),
            remote_dns_edit: TextEdit::default(),
            direct_dns_edit: TextEdit::default(),
            ctrl_host_edit: TextEdit::new("127.0.0.1"),
            ctrl_port_edit: TextEdit::new("9090"),
            ctrl_secret_edit: TextEdit::default(),
            ctrl_secret_revealed: false,
            lw_delay_edit: TextEdit::new("120"),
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
    // NodeEditor
    pub node_name: TextEdit,
    pub node_server: TextEdit,
    pub node_port: TextEdit,
    pub node_auth: TextEdit,
    pub node_username: TextEdit,
    pub node_method: TextEdit,
    pub node_transport: TextEdit,
    pub node_sni: TextEdit,
    pub node_raw_json: TextEdit,
    pub node_auth_revealed: bool,
    pub node_advanced_open: bool,

    // ChainEditor
    pub chain_name: TextEdit,
    pub chain_hop_input: TextEdit,

    // ImportDialog
    pub import_tab: usize,
    pub import_links: TextEdit,
    pub import_group_name: TextEdit,
    pub import_sub_url: TextEdit,
    pub import_sub_name: TextEdit,
    pub import_sub_ua: TextEdit,
    pub import_sub_interval: TextEdit,

    // OverridesEditor
    pub overrides_json: TextEdit,

    // PolicyGroupEditor
    pub pg_tag: TextEdit,
    pub pg_include_regex: TextEdit,
    pub pg_exclude_regex: TextEdit,
    pub pg_url: TextEdit,
    pub pg_interval: TextEdit,
    pub pg_tolerance: TextEdit,
    pub pg_member_input: TextEdit,

    // RoutingRuleEditor
    pub rule_name: TextEdit,
    pub rule_domains: TextEdit,
    pub rule_suffixes: TextEdit,
    pub rule_keywords: TextEdit,
    pub rule_cidrs: TextEdit,
    pub rule_sets: TextEdit,
    pub rule_ports: TextEdit,
    pub rule_proc_names: TextEdit,
    pub rule_proc_paths: TextEdit,

    // RuleSetsDialog
    pub ruleset_tab: usize,
    pub ruleset_tag: TextEdit,
    pub ruleset_name: TextEdit,
    pub ruleset_url: TextEdit,

    // Onboarding & ModeGuide
    pub onboarding_step: usize,
    pub mode_guide_tab: usize,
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
    pub proxies_subtab: usize,
    pub dashboard_style: DashboardStyle,
    pub modal: ActiveModal,
    /// Single global open popover / dropdown menu key (`None` = all closed).
    pub active_popover: Option<String>,
    /// Preferred node grid column count (`0` = auto 4 cols at 1280px, `1..=4` = explicit).
    pub proxy_grid_columns: usize,
    pub toasts: ToastQueue,
    pub window_visible: bool,
    pub select_states: SelectStates,

    // Core daemon snapshot + monotonic revision guard
    pub snapshot_guard: SnapshotVersionGuard,
    pub core_connected: bool,
    pub core_mode: CoreTransportMode,
    pub core_error: Option<String>,
    pub settings: AppSettings,
    pub groups: Vec<ProxyGroup>,
    pub profiles: Vec<ProxyProfile>,
    pub rules: Vec<RoutingRule>,
    pub routing_profiles: Vec<RoutingProfile>,
    pub policy_groups: Vec<PolicyGroup>,
    pub runtime_groups: Vec<OutboundGroupSnapshot>,
    pub status: CoreStatus,
    pub privilege: PrivilegeStatus,
    pub stats: CoreStatsSnapshot,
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
    pub tailscale_status: TailscaleStatusSnapshot,
    pub tailscale_pings: BTreeMap<String, TailscalePingResult>,
    pub traffic_stats: TrafficStatsResponse,
    pub traffic_range: String,
    pub connections: Vec<ActiveConnection>,
    pub rule_sets: RuleSetsListResponse,
    pub cloud_remote_meta: Option<CloudRemoteMeta>,
    pub cloud_sync_busy: bool,

    // App scan & local CLI tool sync (with monotonic seq & per-tool concurrency guards)
    pub installed_apps: Vec<InstalledAppInfo>,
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
    pub proxy_sort_local: Option<String>,
    pub testing_profile_ids: HashSet<i64>,
    pub testing_groups: HashSet<String>,
    pub conn_search: String,
    pub log_search: String,
    pub log_level_filter: Option<i32>,
    pub app_proxy_search: String,
    pub app_proxy_search_edit: TextEdit,
    pub app_proxy_scope: String,
    pub app_proxy_tab: usize,
    pub app_proxy_only_selected: bool,
    pub dashboard_chart_hover: Option<usize>,
    pub dashboard_ip_revealed: bool,
    pub dashboard_egress_expanded: bool,

    // Tool pages & modal `TextEdit` / tab UI models
    pub tools: ToolUiState,
    pub modal_edits: ModalEdits,

    // Pending UI-thread `Tx` side-effects flushed in view/update callbacks
    pub pending_clipboard_copy: Option<String>,
    pub pending_open_url: Option<String>,
    pub pending_qr_clipboard_group_id: Option<i64>,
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
    pub fn new(
        bus: CommandBus,
        launch: LaunchOptions,
        app_version: String,
        data_dir: String,
    ) -> Self {
        let settings = AppSettings {
            outbound_mode: "RULE".into(),
            mixed_port: 7890,
            theme_mode: "SYSTEM".into(),
            language: "SYSTEM".into(),
            close_to_tray: true,
            auto_check_update: Some(true),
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
            last_tool_page: NavPage::TrafficStats,
            proxies_subtab: 0,
            dashboard_style: DashboardStyle::Landmark,
            modal: ActiveModal::None,
            active_popover: None,
            proxy_grid_columns: 0,
            toasts: ToastQueue::default(),
            window_visible: initial_window_visible,
            select_states: SelectStates::default(),
            snapshot_guard: SnapshotVersionGuard::new(),
            core_connected: false,
            core_mode: CoreTransportMode::Stdio,
            core_error: None,
            settings,
            groups: Vec::new(),
            profiles: Vec::new(),
            rules: Vec::new(),
            routing_profiles: Vec::new(),
            policy_groups: Vec::new(),
            runtime_groups: Vec::new(),
            status: CoreStatus::default(),
            privilege: PrivilegeStatus::default(),
            stats: CoreStatsSnapshot::default(),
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
            tailscale_status: TailscaleStatusSnapshot::default(),
            tailscale_pings: BTreeMap::new(),
            traffic_stats: TrafficStatsResponse::default(),
            traffic_range: "day".into(),
            connections: Vec::new(),
            rule_sets: RuleSetsListResponse::default(),
            cloud_remote_meta: None,
            cloud_sync_busy: false,
            installed_apps: Vec::new(),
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
            proxy_sort_local: None,
            testing_profile_ids: HashSet::new(),
            testing_groups: HashSet::new(),
            conn_search: String::new(),
            log_search: String::new(),
            log_level_filter: None,
            app_proxy_search: String::new(),
            app_proxy_search_edit: TextEdit::default(),
            app_proxy_scope: "tun".into(),
            app_proxy_tab: 0,
            app_proxy_only_selected: false,
            dashboard_chart_hover: None,
            dashboard_ip_revealed: false,
            dashboard_egress_expanded: false,
            tools: ToolUiState::default(),
            modal_edits: ModalEdits::default(),
            pending_clipboard_copy: None,
            pending_open_url: None,
            pending_qr_clipboard_group_id: None,
        }
    }

    pub fn dispatch(&self, cmd: AppCommand) {
        let _ = self.bus.send(cmd);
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
    }

    /// Effective preferred node grid columns (`1..=4`; `0` defaults to 4).
    pub fn effective_proxy_grid_columns(&self) -> usize {
        if self.proxy_grid_columns == 0 {
            4
        } else {
            self.proxy_grid_columns.clamp(1, 4)
        }
    }

    /// Cycles node grid columns `1 -> 2 -> 3 -> 4 -> 1` and persists `proxyGridColumns`.
    pub fn cycle_proxy_grid_columns(&mut self) {
        let cur = self.effective_proxy_grid_columns();
        let next = if cur >= 4 { 1 } else { cur + 1 };
        self.proxy_grid_columns = next;
        self.settings.proxy_grid_columns = next as i32;
        self.settings.extra.remove("proxyGridColumns");
        self.dispatch(AppCommand::SaveSettings {
            settings: Box::new(self.settings.clone()),
            fields: vec!["proxyGridColumns".into()],
            reload_if_running: false,
        });
    }

    pub fn set_sidebar_mode(&mut self, mode: SidebarMode) {
        self.sidebar_mode = mode;
        self.sidebar_collapsed = mode != SidebarMode::Expanded;
    }

    pub fn cycle_sidebar_mode(&mut self) {
        self.set_sidebar_mode(self.sidebar_mode.cycle());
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

    pub fn navigate_primary(&mut self, item: PrimaryNavItem) {
        self.close_popover();
        match item {
            PrimaryNavItem::Dashboard => self.navigate(NavPage::Dashboard),
            PrimaryNavItem::Proxies => self.navigate(NavPage::Proxies),
            PrimaryNavItem::Profiles => self.navigate(NavPage::Profiles),
            PrimaryNavItem::Tools => {
                let target = if self.last_tool_page.is_tool_hub_member() {
                    self.last_tool_page
                } else {
                    NavPage::TrafficStats
                };
                self.navigate(target);
                self.tools_narrow_pushed = false;
            }
            PrimaryNavItem::Settings => self.navigate(NavPage::Settings),
        }
    }

    pub fn navigate(&mut self, next: NavPage) {
        self.close_popover();
        if next.is_tool_hub_member() {
            self.last_tool_page = next;
            self.tools_narrow_pushed = true;
        } else if next == NavPage::Proxies {
            self.proxies_subtab = 0;
        } else if next == NavPage::PolicyGroups {
            self.proxies_subtab = 1;
        }
        if self.page == next {
            return;
        }
        let was_logs = self.page == NavPage::Logs;
        self.page = next;
        match next {
            NavPage::Logs => {
                self.log_stream_enabled = true;
                self.dispatch(AppCommand::SetLogStream(true));
                self.dispatch(AppCommand::RefreshRecentLogs);
            }
            NavPage::Connections => self.dispatch(AppCommand::RefreshConnections),
            NavPage::TrafficStats => self.dispatch(AppCommand::RefreshTrafficStats {
                range: self.traffic_range.clone(),
            }),
            NavPage::PolicyGroups => self.dispatch(AppCommand::RefreshPolicyGroups),
            NavPage::Tailscale => self.dispatch(AppCommand::RefreshTailscale),
            NavPage::AppProxy => {
                if self.installed_apps.is_empty() {
                    self.dispatch(AppCommand::RefreshInstalledApps { force: false });
                }
                if self.app_bundles.is_empty() {
                    self.dispatch(AppCommand::RefreshAppBundles {
                        force: false,
                        scope: self.app_proxy_scope.clone(),
                    });
                }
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

    pub fn push_toast(&mut self, tone: ToastTone, message: impl Into<String>) -> u64 {
        self.toasts.push(tone, message)
    }

    pub fn dismiss_toast(&mut self, id: u64) {
        self.toasts.dismiss(id);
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

    /// Returns the strictly loopback-verified sing-box native dashboard URL when active,
    /// matching `#5` & `#19`'s zero-webview system-browser strategy.
    pub fn singbox_dashboard_url(&self) -> Option<String> {
        if self.status.state != CoreState::Running
            || self.status.native_dashboard_ready != Some(true)
        {
            return None;
        }
        let port = self.status.active_native_port.unwrap_or(0);
        if port < 1024 {
            return None;
        }
        Some(format!("http://127.0.0.1:{port}/dashboard/"))
    }

    /// Applies an incoming `StateSnapshot` iff accepted by `SnapshotVersionGuard`.
    pub fn apply_snapshot(&mut self, snap: StateSnapshot) -> bool {
        if !self.snapshot_guard.accept_snapshot(Some(&snap)) {
            return false;
        }
        self.core_connected = true;
        self.core_error = snap.status.last_error.clone();
        self.settings = snap.settings;
        self.groups = snap.groups;
        self.profiles = snap.profiles;
        self.rules = snap.rules;
        if let Some(rp) = snap.routing_profiles {
            self.routing_profiles = rp;
        }
        if let Some(pg) = snap.policy_groups {
            self.policy_groups = pg;
        }
        if let Some(rg) = snap.runtime_groups {
            self.runtime_groups = rg;
        }
        if let Some(ts) = snap.tailscale_status {
            self.tailscale_status = ts;
        }
        self.status = snap.status;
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
                7890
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
            let delay = self.settings.lightweight_delay_sec.unwrap_or(120).max(0);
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
                "hacbox-backup.json".to_string()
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
                    .node_username
                    .replace_text(d.username.clone());
                self.modal_edits.node_method.replace_text(d.method.clone());
                self.modal_edits
                    .node_transport
                    .replace_text(d.transport.clone());
                self.modal_edits.node_sni.replace_text(d.sni.clone());
                self.modal_edits
                    .node_raw_json
                    .replace_text(d.raw_sing_box_json.clone());
                self.modal_edits.node_auth_revealed = false;
                self.modal_edits.node_advanced_open = !d.raw_sing_box_json.trim().is_empty();
            }
            ActiveModal::ChainEditor(d) => {
                self.modal_edits.chain_name.replace_text(d.name.clone());
                self.modal_edits.chain_hop_input.clear();
            }
            ActiveModal::ImportDialog(d) => {
                self.modal_edits.import_tab = if d.subscription_url.trim().is_empty() {
                    0
                } else {
                    1
                };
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
            ActiveModal::OverridesEditor(d) => {
                self.modal_edits
                    .overrides_json
                    .replace_text(d.override_json.clone());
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
                    300
                };
                let tol = if d.tolerance_ms > 0 {
                    d.tolerance_ms
                } else {
                    50
                };
                self.modal_edits.pg_interval.replace_text(iv.to_string());
                self.modal_edits.pg_tolerance.replace_text(tol.to_string());
                self.modal_edits.pg_member_input.clear();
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
            }
            ActiveModal::RuleSetsDialog => {
                self.modal_edits.ruleset_tab = 0;
                self.modal_edits.ruleset_tag.clear();
                self.modal_edits.ruleset_name.clear();
                self.modal_edits.ruleset_url.clear();
            }
            ActiveModal::Onboarding => {
                self.modal_edits.onboarding_step = 0;
            }
            ActiveModal::ModeGuide => {
                self.modal_edits.mode_guide_tab = 0;
            }
            ActiveModal::None
            | ActiveModal::StartupUpdate
            | ActiveModal::StylePicker
            | ActiveModal::Confirm(_) => {}
        }
    }

    pub fn open_node_editor(&mut self, draft: NodeEditorDraft) {
        self.close_popover();
        self.modal = ActiveModal::NodeEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_chain_editor(&mut self, draft: ChainEditorDraft) {
        self.close_popover();
        self.modal = ActiveModal::ChainEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_import_dialog(&mut self, draft: ImportDraft) {
        self.close_popover();
        self.modal = ActiveModal::ImportDialog(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_overrides_editor(&mut self, draft: OverridesDraft) {
        self.close_popover();
        self.modal = ActiveModal::OverridesEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_policy_group_editor(&mut self, draft: PolicyGroupDraft) {
        self.close_popover();
        self.modal = ActiveModal::PolicyGroupEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_routing_rule_editor(&mut self, draft: RoutingRuleDraft) {
        self.close_popover();
        self.modal = ActiveModal::RoutingRuleEditor(draft);
        self.sync_modal_edits_from_active();
    }

    pub fn open_rule_sets_dialog(&mut self) {
        self.close_popover();
        self.modal = ActiveModal::RuleSetsDialog;
        self.sync_modal_edits_from_active();
        self.dispatch(AppCommand::RefreshRuleSets);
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
        self.close_popover();
        self.modal = ActiveModal::None;
    }

    /// Copies text directly via Rune's `Tx` and pushes a localized confirmation toast.
    pub fn copy_text_with_toast(&mut self, tx: &mut Tx, text: impl Into<String>) {
        tx.copy(text.into());
        self.push_toast(ToastTone::Success, self.strings().copied);
    }

    /// Reads clipboard via Rune's `Tx` and dispatches QR image decode or text link import.
    pub fn read_qr_clipboard(&mut self, tx: &mut Tx, group_id: i64) {
        tx.read_clipboard(move |st: &mut HacAppState, content, _| {
            if let Some(img) = content.image() {
                st.dispatch(AppCommand::ImportQrImageBytes {
                    png_bytes: img.png().to_vec(),
                    group_id,
                });
            } else if !content.text().trim().is_empty() {
                st.dispatch(AppCommand::ImportLinks {
                    text: content.text().to_string(),
                    group_id,
                    group_name: String::new(),
                });
            } else {
                st.push_toast(ToastTone::Warning, st.strings().clipboard_empty);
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
        self.status = status;
        true
    }

    pub fn apply_stats(&mut self, stats: CoreStatsSnapshot) {
        self.traffic_history.push(TrafficTick {
            up_bytes_per_sec: stats.uplink_rate.max(0) as f64,
            down_bytes_per_sec: stats.downlink_rate.max(0) as f64,
            proxy_up_rate: stats.proxy_up_rate.max(0) as f64,
            proxy_down_rate: stats.proxy_down_rate.max(0) as f64,
        });
        self.stats = stats;
    }

    pub fn apply_installed_apps(&mut self, seq: u64, apps: Vec<InstalledAppInfo>) -> bool {
        if seq < self.apps_req_seq {
            return false;
        }
        self.apps_req_seq = seq;
        self.apps_loading = false;
        self.installed_apps = apps;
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

    pub fn apply_url_test_result(&mut self, payload: &serde_json::Value) {
        if let Some(pid) = payload.get("profileId").and_then(|v| v.as_i64()) {
            let latency = payload
                .get("latencyMs")
                .and_then(|v| v.as_i64())
                .unwrap_or(0);
            self.testing_profile_ids.remove(&pid);
            if let Some(p) = self.profiles.iter_mut().find(|p| p.id == pid) {
                p.latency_ms = latency;
            }
        }
    }
}
