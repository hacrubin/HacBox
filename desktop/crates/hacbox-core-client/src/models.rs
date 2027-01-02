use std::cmp::Ordering;
use std::collections::BTreeMap;

use hacbox_platform::SystemProxyCheckState;
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::Value;

pub type SystemProxyCheck = SystemProxyCheckState;

/// Deserializes JSON `null` (emitted by Go for empty/nil slices and maps) as `T::default()`
/// instead of failing with `invalid type: null, expected a sequence`.
fn deserialize_null_default<'de, D, T>(deserializer: D) -> Result<T, D::Error>
where
    T: Default + Deserialize<'de>,
    D: Deserializer<'de>,
{
    Ok(Option::<T>::deserialize(deserializer)?.unwrap_or_default())
}

fn default_uid() -> i32 {
    -1
}

fn deserialize_uid<'de, D>(deserializer: D) -> Result<i32, D::Error>
where
    D: Deserializer<'de>,
{
    Ok(Option::<i32>::deserialize(deserializer)?.unwrap_or(-1))
}

/// Normalizes a core log level setting to one of `disabled | error | warn | info | debug`,
/// matching Go `model.NormalizeCoreLogLevel` (default `"info"`).
pub fn normalize_core_log_level(raw: Option<&str>) -> &'static str {
    match raw
        .map(str::trim)
        .unwrap_or_default()
        .to_ascii_lowercase()
        .as_str()
    {
        "disabled" | "silent" | "none" | "off" => "disabled",
        "error" => "error",
        "warn" | "warning" => "warn",
        "debug" => "debug",
        _ => "info",
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct ProxyConfig {
    #[serde(default)]
    pub protocol: String,
    #[serde(default)]
    pub server: String,
    #[serde(default)]
    pub server_port: u16,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub uuid: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub password: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub username: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub method: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transport: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tls_enabled: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sni: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub alpn: Option<Vec<String>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub allow_insecure: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reality_enabled: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reality_public_key: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reality_short_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub detour_ref: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub chain_hops: Option<Vec<String>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub raw_sing_box_json: Option<String>,
    /// Preserves all remaining protocol-specific fields losslessly across JSON round-trips.
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PolicyRuleEdit {
    pub id: i64,
    pub profile_id: String,
    pub expected_outbound: String,
    pub bind: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct PolicyGroup {
    #[serde(default)]
    pub id: i64,
    #[serde(default)]
    pub tag: String,
    #[serde(default, rename = "type")]
    pub group_type: String,
    #[serde(default)]
    pub selected: String,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub member_refs: Vec<String>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub source_group_ids: Vec<i64>,
    #[serde(default)]
    pub include_all_nodes: bool,
    #[serde(default)]
    pub include_regex: String,
    #[serde(default)]
    pub exclude_regex: String,
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub interval_sec: i64,
    #[serde(default)]
    pub tolerance_ms: i64,
    #[serde(default)]
    pub idle_timeout_sec: i64,
    #[serde(default)]
    pub interrupt_exist_connections: bool,
    #[serde(default)]
    pub hidden: bool,
    #[serde(default)]
    pub order_index: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub origin_group_id: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct OutboundGroupSnapshot {
    #[serde(default)]
    pub tag: String,
    #[serde(default, rename = "type")]
    pub group_type: String,
    #[serde(default)]
    pub selected: String,
    #[serde(default)]
    pub resolved: String,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub chain: Vec<String>,
    #[serde(default)]
    pub delay_ms: i64,
    #[serde(default)]
    pub selectable: bool,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub all: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub delays: Option<BTreeMap<String, i64>>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct ProxyGroup {
    #[serde(default)]
    pub id: i64,
    #[serde(default)]
    pub name: String,
    #[serde(default, rename = "type")]
    pub group_type: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subscription_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub user_agent: Option<String>,
    #[serde(default)]
    pub auto_update: bool,
    #[serde(default)]
    pub auto_update_interval_hr: i64,
    #[serde(default)]
    pub last_updated_ms: i64,
    #[serde(default)]
    pub upload_bytes: i64,
    #[serde(default)]
    pub download_bytes: i64,
    #[serde(default)]
    pub total_bytes: i64,
    #[serde(default)]
    pub expire_ms: i64,
    #[serde(default)]
    pub order_index: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub import_mode: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub final_outbound: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub hosts_json: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub routing_profile_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct ProxyProfile {
    #[serde(default)]
    pub id: i64,
    #[serde(default)]
    pub group_id: i64,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub protocol: String,
    #[serde(default)]
    pub config: ProxyConfig,
    #[serde(default)]
    pub latency_ms: i64,
    #[serde(default)]
    pub order_index: i64,
    #[serde(default)]
    pub created_at: i64,
    #[serde(default)]
    pub tx_bytes: i64,
    #[serde(default)]
    pub rx_bytes: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct RoutingRule {
    #[serde(default)]
    pub id: i64,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub order_index: i64,
    #[serde(default)]
    pub domains: String,
    #[serde(default)]
    pub domain_suffixes: String,
    #[serde(default)]
    pub domain_keywords: String,
    #[serde(default)]
    pub domain_regexes: String,
    #[serde(default)]
    pub source_ip_cidrs: String,
    #[serde(default)]
    pub protocols: String,
    #[serde(default)]
    pub invert: bool,
    #[serde(default)]
    pub user_managed: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub quick_group_id: Option<i64>,
    #[serde(default)]
    pub ip_cidrs: String,
    #[serde(default)]
    pub rule_sets: String,
    #[serde(default)]
    pub ports: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub packages: Option<String>,
    #[serde(default)]
    pub network: String,
    #[serde(default)]
    pub process_names: String,
    #[serde(default)]
    pub process_paths: String,
    #[serde(default)]
    pub process_path_regexes: String,
    #[serde(default)]
    pub outbound: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub origin_group_id: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub profile_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct RoutingProfile {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub default_outbound: String,
    #[serde(default)]
    pub order_index: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub origin_group_id: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct GroupNodeAppend {
    #[serde(default)]
    pub target_group_tag: String,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub member_refs: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct OverrideConfig {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub prepend_rules: Option<Vec<String>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub append_rules: Option<Vec<String>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub hosts: Option<BTreeMap<String, Vec<String>>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub direct_dns: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub remote_dns: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub append_node_groups: Option<Vec<GroupNodeAppend>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub json_merge_patch: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct PerAppEntry {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub exec_path: String,
    #[serde(default)]
    pub match_mode: String,
    #[serde(default)]
    pub pattern: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub icon_path: Option<String>,
    #[serde(default)]
    pub enabled: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct NativeControllerEndpoint {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub port: u16,
    #[serde(default)]
    pub secret: String,
    #[serde(default)]
    pub dashboard: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct ExternalControllerSettings {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub port: u16,
    #[serde(default)]
    pub secret: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub host: Option<String>,
    #[serde(default)]
    pub native: NativeControllerEndpoint,
    #[serde(default)]
    pub panel_url: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct TailscaleConfig {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub hostname: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub control_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub auth_key: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ephemeral: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub accept_routes: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub exit_node: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub exit_node_allow_lan_access: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub detour_mode: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct TailscalePeerStatus {
    #[serde(default)]
    pub stable_id: String,
    #[serde(default)]
    pub host_name: String,
    #[serde(default)]
    pub dns_name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub os: Option<String>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub tailscale_ips: Vec<String>,
    #[serde(default)]
    pub online: bool,
    #[serde(default)]
    pub exit_node: bool,
    #[serde(default)]
    pub exit_node_option: bool,
    #[serde(default)]
    pub expired: bool,
    #[serde(default)]
    pub active: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rx_bytes: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tx_bytes: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_seen: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub key_expiry: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct TailscaleStatusSnapshot {
    #[serde(default)]
    pub running: bool,
    #[serde(default)]
    pub endpoint_active: bool,
    #[serde(default)]
    pub backend_state: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub auth_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub network_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub magic_dns_suffix: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub key_auth: Option<bool>,
    #[serde(default, rename = "self", skip_serializing_if = "Option::is_none")]
    pub self_peer: Option<TailscalePeerStatus>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub exit_node: Option<TailscalePeerStatus>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub peers: Vec<TailscalePeerStatus>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct TailscalePingResult {
    #[serde(default)]
    pub latency_ms: f64,
    #[serde(default)]
    pub is_direct: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub endpoint: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub peer_relay: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub derp_region_id: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub derp_region_code: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum AgentPermission {
    #[default]
    Control,
    Admin,
    #[serde(other)]
    Readonly,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct AgentControl {
    pub enabled: bool,
    pub permission: AgentPermission,
    pub allow_headless_start: bool,
    pub notify_gui_on_write: bool,
    #[serde(deserialize_with = "deserialize_snapshot_limit")]
    pub max_snapshots: u8,
}

fn deserialize_snapshot_limit<'de, D: Deserializer<'de>>(deserializer: D) -> Result<u8, D::Error> {
    Ok(i64::deserialize(deserializer)?.clamp(1, 50) as u8)
}

impl Default for AgentControl {
    fn default() -> Self {
        Self {
            enabled: false,
            permission: AgentPermission::Control,
            allow_headless_start: true,
            notify_gui_on_write: true,
            max_snapshots: 20,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct AgentStatusSummary {
    pub enabled: bool,
    pub ready: bool,
    pub connections: usize,
    pub permission: AgentPermission,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum McpListenerState {
    Off,
    Waiting,
    Ready,
    Error,
}

#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RemoteMcpStatus {
    pub local_enabled: bool,
    pub tailnet_enabled: bool,
    pub funnel_enabled: bool,
    pub local_port: u16,
    pub tailnet_port: u16,
    pub funnel_port: u16,
    pub permission: AgentPermission,
    pub write_lease_until_ms: i64,
    pub local_state: McpListenerState,
    pub tailnet_state: McpListenerState,
    pub funnel_state: McpListenerState,
    pub active_requests: u64,
    pub total_requests: u64,
    pub funnel_allowed: bool,
    #[serde(default)]
    pub tailscale_running: bool,
    #[serde(default)]
    pub tailscale_https_missing: bool,
}

impl RemoteMcpStatus {
    pub fn enabled(&self) -> bool {
        self.local_enabled || self.tailnet_enabled || self.funnel_enabled
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentAction {
    pub id: String,
    pub timestamp_ms: i64,
    pub method: String,
    pub summary: String,
    #[serde(default)]
    pub snapshot_id: String,
    #[serde(default)]
    pub can_undo: bool,
    pub scope: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct SmartGroupConfig {
    pub strategy: String,
    pub latency_weight: i32,
    pub stability_weight: i32,
    pub throughput_weight: i32,
    pub sticky_session: bool,
    pub sticky_ttl_sec: i32,
    pub tolerance_ms: i32,
    pub fast_failover: bool,
    pub probe_interval_sec: i32,
    pub exclude_info_nodes: bool,
    pub include_regex: String,
    pub exclude_regex: String,
    #[serde(
        default,
        skip_serializing_if = "Vec::is_empty",
        deserialize_with = "deserialize_null_default"
    )]
    pub excluded_node_names: Vec<String>,
    pub priority_rules: String,
}

impl Default for SmartGroupConfig {
    fn default() -> Self {
        Self {
            strategy: "balanced".into(),
            latency_weight: 45,
            stability_weight: 40,
            throughput_weight: 15,
            sticky_session: true,
            sticky_ttl_sec: 900,
            tolerance_ms: 100,
            fast_failover: true,
            probe_interval_sec: 300,
            exclude_info_nodes: true,
            include_regex: String::new(),
            exclude_regex: String::new(),
            excluded_node_names: Vec::new(),
            priority_rules: String::new(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct SmartModeSettings {
    pub enabled: bool,
    pub active: bool,
    pub active_group_id: i64,
    pub strategy: String,
    pub latency_weight: i32,
    pub stability_weight: i32,
    pub throughput_weight: i32,
    pub sticky_session: bool,
    pub sticky_ttl_sec: i32,
    pub tolerance_ms: i32,
    pub fast_failover: bool,
    pub probe_interval_sec: i32,
    pub exclude_info_nodes: bool,
    pub include_regex: String,
    pub exclude_regex: String,
    #[serde(
        default,
        skip_serializing_if = "Vec::is_empty",
        deserialize_with = "deserialize_null_default"
    )]
    pub excluded_node_names: Vec<String>,
    pub priority_rules: String,
    #[serde(
        default,
        skip_serializing_if = "BTreeMap::is_empty",
        deserialize_with = "deserialize_null_default"
    )]
    pub group_overrides: BTreeMap<String, SmartGroupConfig>,
}

impl SmartModeSettings {
    pub fn to_group_config(&self) -> SmartGroupConfig {
        SmartGroupConfig {
            strategy: self.strategy.clone(),
            latency_weight: self.latency_weight,
            stability_weight: self.stability_weight,
            throughput_weight: self.throughput_weight,
            sticky_session: self.sticky_session,
            sticky_ttl_sec: self.sticky_ttl_sec,
            tolerance_ms: self.tolerance_ms,
            fast_failover: self.fast_failover,
            probe_interval_sec: self.probe_interval_sec,
            exclude_info_nodes: self.exclude_info_nodes,
            include_regex: self.include_regex.clone(),
            exclude_regex: self.exclude_regex.clone(),
            excluded_node_names: self.excluded_node_names.clone(),
            priority_rules: self.priority_rules.clone(),
        }
    }

    pub fn effective_group_config(&self, group_id: i64) -> SmartGroupConfig {
        if group_id > 0
            && let Some(ov) = self.group_overrides.get(&group_id.to_string())
        {
            return ov.clone();
        }
        self.to_group_config()
    }

    pub fn with_group_config(
        &self,
        group_id: i64,
        mut cfg: SmartGroupConfig,
        enabled: bool,
    ) -> Self {
        let mut seen = std::collections::BTreeSet::new();
        cfg.excluded_node_names = cfg
            .excluded_node_names
            .into_iter()
            .map(|n| n.trim().to_string())
            .filter(|n| !n.is_empty() && seen.insert(n.clone()))
            .collect();
        let mut next = self.clone();
        next.enabled = enabled;
        if group_id > 0 {
            next.group_overrides.insert(group_id.to_string(), cfg);
        } else {
            next.strategy = cfg.strategy;
            next.latency_weight = cfg.latency_weight;
            next.stability_weight = cfg.stability_weight;
            next.throughput_weight = cfg.throughput_weight;
            next.sticky_session = cfg.sticky_session;
            next.sticky_ttl_sec = cfg.sticky_ttl_sec;
            next.tolerance_ms = cfg.tolerance_ms;
            next.fast_failover = cfg.fast_failover;
            next.probe_interval_sec = cfg.probe_interval_sec;
            next.exclude_info_nodes = cfg.exclude_info_nodes;
            next.include_regex = cfg.include_regex;
            next.exclude_regex = cfg.exclude_regex;
            next.excluded_node_names = cfg.excluded_node_names;
            next.priority_rules = cfg.priority_rules;
        }
        next
    }
}

impl Default for SmartModeSettings {
    fn default() -> Self {
        Self {
            enabled: false,
            active: false,
            active_group_id: 0,
            strategy: "balanced".into(),
            latency_weight: 45,
            stability_weight: 40,
            throughput_weight: 15,
            sticky_session: true,
            sticky_ttl_sec: 900,
            tolerance_ms: 100,
            fast_failover: true,
            probe_interval_sec: 300,
            exclude_info_nodes: true,
            include_regex: "".into(),
            exclude_regex: "".into(),
            excluded_node_names: Vec::new(),
            priority_rules: "".into(),
            group_overrides: BTreeMap::new(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct AppSettings {
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub smart_mode: SmartModeSettings,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub agent_control: AgentControl,
    #[serde(default)]
    pub outbound_mode: String,
    #[serde(default)]
    pub system_proxy_enabled: bool,
    #[serde(default)]
    pub tun_enabled: bool,
    #[serde(default)]
    pub win_bridge_enabled: bool,
    #[serde(default)]
    pub mixed_port: u16,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub external_controller: ExternalControllerSettings,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tailscale: Option<TailscaleConfig>,
    #[serde(default)]
    pub allow_lan: bool,
    #[serde(default)]
    pub strict_route: bool,
    #[serde(default)]
    pub ipv6_mode: String,
    #[serde(default)]
    pub tun_mtu: u32,
    #[serde(default)]
    pub tun_stack: String,
    #[serde(default)]
    pub sniff_enabled: bool,
    #[serde(default)]
    pub resolve_destination: bool,
    #[serde(default)]
    pub bypass_lan: bool,
    #[serde(default)]
    pub bypass_lan_in_core: bool,
    #[serde(default)]
    pub rule_set_source: String,
    #[serde(default)]
    pub remote_dns: String,
    #[serde(default)]
    pub remote_dns_strategy: String,
    #[serde(default)]
    pub direct_dns: String,
    #[serde(default)]
    pub direct_dns_strategy: String,
    #[serde(default)]
    pub server_domain_strategy: String,
    #[serde(default)]
    pub enable_dns_routing: bool,
    #[serde(default)]
    pub enable_fake_dns: bool,
    #[serde(default)]
    pub per_app_enabled: bool,
    #[serde(default)]
    pub per_app_bypass_mode: bool,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub per_app_entries: Vec<PerAppEntry>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub per_app_bypass_entries: Option<Vec<PerAppEntry>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub per_app_proxy_entries: Option<Vec<PerAppEntry>>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub tun_app_bundles: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tun_bypass_bundles: Option<Vec<String>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tun_proxy_bundles: Option<Vec<String>>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub win_bridge_bundles: Vec<String>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub win_bridge_entries: Vec<PerAppEntry>,
    #[serde(default)]
    pub url_test_url: String,
    #[serde(default)]
    pub url_test_concurrency: u32,
    #[serde(default)]
    pub theme_mode: String,
    #[serde(default)]
    pub pure_black_dark: bool,
    #[serde(default)]
    pub seed_color_index: i32,
    #[serde(default)]
    pub language: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub dashboard_style: String,
    #[serde(default)]
    pub selected_profile_id: i64,
    #[serde(default)]
    pub selected_group_id: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub active_routing_profile_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_profile_by_group: Option<BTreeMap<String, i64>>,
    #[serde(default)]
    pub proxy_grid_columns: i32,
    #[serde(default)]
    pub proxy_sort_mode: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub policy_groups_enabled: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub strip_group_emojis: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub hide_timeout_nodes: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub override_json: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub core_log_level: Option<String>,
    #[serde(default)]
    pub launch_at_login: bool,
    #[serde(default)]
    pub start_minimized: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub auto_lightweight: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub lightweight_mode: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub lightweight_delay_sec: Option<i64>,
    #[serde(default)]
    pub close_to_tray: bool,
    #[serde(default)]
    pub auto_connect: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub auto_check_update: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dismissed_update_version: Option<String>,
    #[serde(default)]
    pub sync_provider: String,
    #[serde(default)]
    pub sync_file_name: String,
    #[serde(default)]
    pub sync_encryption_password: String,
    #[serde(default)]
    pub sync_last_at_ms: i64,
    #[serde(default)]
    pub sync_last_device: String,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub sync_modules: Vec<String>,
    #[serde(default)]
    pub webdav_url: String,
    #[serde(default)]
    pub webdav_username: String,
    #[serde(default)]
    pub webdav_password: String,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct RemoteModuleInfo {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub scope: String,
    #[serde(default)]
    pub version: i32,
    #[serde(default)]
    pub present: bool,
    #[serde(default)]
    pub compatible: bool,
    #[serde(default)]
    pub item_count: i64,
    #[serde(default)]
    pub local_count: i64,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub device_name: String,
    #[serde(default)]
    pub platform: String,
    #[serde(default)]
    pub changed: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CloudRemoteMeta {
    #[serde(default)]
    pub exists: bool,
    #[serde(default)]
    pub encrypted: bool,
    #[serde(default)]
    pub schema_version: i32,
    #[serde(default)]
    pub engine_version: i32,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub device_name: String,
    #[serde(default)]
    pub platform: String,
    #[serde(default)]
    pub group_count: i64,
    #[serde(default)]
    pub profile_count: i64,
    #[serde(default)]
    pub rule_count: i64,
    #[serde(default)]
    pub size_bytes: i64,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub modules: Vec<RemoteModuleInfo>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, Default)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum CoreState {
    #[default]
    Stopped,
    Starting,
    Running,
    Stopping,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, Default)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum WinBridgeState {
    #[default]
    Off,
    Standby,
    Active,
    WaitingNetwork,
    Recovering,
    Failed,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CoreStatus {
    #[serde(default)]
    pub state: CoreState,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub status_revision: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub server_instance_id: Option<String>,
    #[serde(default)]
    pub active_profile_id: i64,
    #[serde(default)]
    pub active_profile_name: String,
    #[serde(default)]
    pub connected_since_ms: i64,
    #[serde(default)]
    pub system_proxy_active: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub system_proxy_waiting: Option<bool>,
    #[serde(default)]
    pub tun_active: bool,
    #[serde(default)]
    pub win_bridge_active: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub win_bridge_state: Option<WinBridgeState>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub win_bridge_message: Option<String>,
    #[serde(default)]
    pub mixed_port: u16,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub active_clash_host: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub active_clash_port: Option<u16>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub active_native_port: Option<u16>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub native_dashboard_ready: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub controller_epoch: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_error: Option<String>,
    #[serde(default)]
    pub core_version: String,
    #[serde(default)]
    pub sing_box_version: String,
    #[serde(default)]
    pub running_as_service: bool,
    #[serde(default)]
    pub privilege_available: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CoreStatsSnapshot {
    #[serde(default)]
    pub running: bool,
    #[serde(default)]
    pub uplink_total: i64,
    #[serde(default)]
    pub downlink_total: i64,
    #[serde(default)]
    pub proxy_uplink_total: i64,
    #[serde(default)]
    pub proxy_downlink_total: i64,
    #[serde(default)]
    pub direct_uplink_total: i64,
    #[serde(default)]
    pub direct_downlink_total: i64,
    #[serde(default)]
    pub uplink_rate: i64,
    #[serde(default)]
    pub downlink_rate: i64,
    #[serde(default)]
    pub proxy_up_rate: i64,
    #[serde(default)]
    pub proxy_down_rate: i64,
    #[serde(default)]
    pub direct_up_rate: i64,
    #[serde(default)]
    pub direct_down_rate: i64,
    #[serde(default)]
    pub active_connections: i64,
    #[serde(default)]
    pub memory_bytes: i64,
    #[serde(default)]
    pub goroutines: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub log_count: Option<usize>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActiveConnection {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub network: String,
    #[serde(default)]
    pub source: String,
    #[serde(default)]
    pub destination: String,
    #[serde(default)]
    pub domain: String,
    #[serde(default)]
    pub protocol: String,
    #[serde(default)]
    pub outbound: String,
    #[serde(default)]
    pub labels_resolved: bool,
    #[serde(default)]
    pub is_direct: bool,
    #[serde(default)]
    pub rule: String,
    #[serde(default)]
    pub process: String,
    #[serde(default)]
    pub process_name: String,
    #[serde(default)]
    pub start_time_ms: i64,
    #[serde(default)]
    pub upload: i64,
    #[serde(default)]
    pub download: i64,
    #[serde(default)]
    pub inbound: String,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub chains: Vec<String>,
    #[serde(default)]
    pub outbound_type: String,
    #[serde(default)]
    pub origin_destination: String,
    #[serde(default)]
    pub fake_ip: bool,
    #[serde(default = "default_uid", deserialize_with = "deserialize_uid")]
    pub uid: i32,
    #[serde(default)]
    pub pid: u32,
}

impl Default for ActiveConnection {
    fn default() -> Self {
        Self {
            id: String::new(),
            network: String::new(),
            source: String::new(),
            destination: String::new(),
            domain: String::new(),
            protocol: String::new(),
            outbound: String::new(),
            labels_resolved: false,
            is_direct: false,
            rule: String::new(),
            process: String::new(),
            process_name: String::new(),
            start_time_ms: 0,
            upload: 0,
            download: 0,
            inbound: String::new(),
            chains: Vec::new(),
            outbound_type: String::new(),
            origin_destination: String::new(),
            fake_ip: false,
            uid: -1,
            pid: 0,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct TrafficTimeBucket {
    #[serde(default)]
    pub key: String,
    #[serde(default)]
    pub label: String,
    #[serde(default)]
    pub proxy_bytes: i64,
    #[serde(default)]
    pub direct_bytes: i64,
    #[serde(default)]
    pub total_bytes: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct AppTrafficRankItem {
    #[serde(default)]
    pub app_id: String,
    #[serde(default)]
    pub label: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub process_path: Option<String>,
    #[serde(default)]
    pub proxy_up: i64,
    #[serde(default)]
    pub proxy_down: i64,
    #[serde(default)]
    pub direct_up: i64,
    #[serde(default)]
    pub direct_down: i64,
    #[serde(default)]
    pub total_bytes: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct DomainTrafficRankItem {
    #[serde(default)]
    pub domain: String,
    #[serde(default)]
    pub proxy_up: i64,
    #[serde(default)]
    pub proxy_down: i64,
    #[serde(default)]
    pub direct_up: i64,
    #[serde(default)]
    pub direct_down: i64,
    #[serde(default)]
    pub total_bytes: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct NodeTrafficTotals {
    #[serde(default)]
    pub tx_bytes: i64,
    #[serde(default)]
    pub rx_bytes: i64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub profile_name: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub protocol: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct TrafficStatsResponse {
    #[serde(default)]
    pub range: String,
    #[serde(default)]
    pub total_bytes: i64,
    #[serde(default)]
    pub proxy_up: i64,
    #[serde(default)]
    pub proxy_down: i64,
    #[serde(default)]
    pub direct_up: i64,
    #[serde(default)]
    pub direct_down: i64,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub buckets: Vec<TrafficTimeBucket>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub apps: Vec<AppTrafficRankItem>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub domains: Option<Vec<DomainTrafficRankItem>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub nodes: Option<BTreeMap<String, NodeTrafficTotals>>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct RuleSetEntry {
    #[serde(default)]
    pub tag: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub source_type: String,
    #[serde(default)]
    pub format: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub url: Option<String>,
    #[serde(default)]
    pub mirror_aware: bool,
    #[serde(default)]
    pub auto_update_interval_hr: i64,
    #[serde(default)]
    pub file_size_bytes: i64,
    #[serde(default)]
    pub last_updated_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_error: Option<String>,
    #[serde(default)]
    pub ready: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CatalogRuleSet {
    #[serde(default)]
    pub tag: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub category: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct RuleSetsListResponse {
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub entries: Vec<RuleSetEntry>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub catalog: Vec<CatalogRuleSet>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CoreLogEntry {
    #[serde(default)]
    pub id: i64,
    #[serde(default)]
    pub timestamp_ms: i64,
    #[serde(default)]
    pub level: i32,
    #[serde(default)]
    pub message: String,
}

/// Deterministic total ordering for merged Go LogHub entries (positive monotonic IDs)
/// and desktop-client `[core]` stderr entries (negative decrementing IDs: -1 older than -2).
pub fn compare_log_entries(a: &CoreLogEntry, b: &CoreLogEntry) -> Ordering {
    if a.timestamp_ms != b.timestamp_ms {
        return a.timestamp_ms.cmp(&b.timestamp_ms);
    }
    if a.id < 0 && b.id < 0 {
        return b.id.cmp(&a.id);
    }
    if a.id >= 0 && b.id >= 0 {
        return a.id.cmp(&b.id);
    }
    if a.id >= 0 {
        Ordering::Less
    } else {
        Ordering::Greater
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct EgressIpInfo {
    #[serde(default)]
    pub ip: String,
    #[serde(default)]
    pub country_code: String,
    #[serde(default)]
    pub country: String,
    #[serde(default)]
    pub city: String,
    #[serde(default)]
    pub org: String,
    #[serde(default)]
    pub asn: String,
    #[serde(default)]
    pub ip_type: String,
    #[serde(default)]
    pub quality: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub abuser_score: Option<f64>,
    #[serde(default)]
    pub is_proxy_or_vpn: bool,
    #[serde(default)]
    pub is_direct: bool,
    #[serde(default)]
    pub source: String,
    #[serde(default)]
    pub checked_at_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct InstalledAppInfo {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub exec_path: String,
    #[serde(default)]
    pub install_dir: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub bundle_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub icon_data: Option<String>,
    #[serde(default)]
    pub platform: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct RunningProcessInfo {
    #[serde(default)]
    pub pid: u32,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub exec_path: String,
    #[serde(default)]
    pub dir: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub icon_data: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct AppBundleInfo {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub category: String,
    #[serde(default)]
    pub installed: bool,
    #[serde(default)]
    pub enabled: bool,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub process_hints: Vec<String>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub detected_paths: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub icon_data: Option<String>,
    #[serde(default)]
    pub supports_sync: bool,
    #[serde(default)]
    pub sync_active: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sync_target: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct PrivilegeStatus {
    #[serde(default)]
    pub platform: String,
    #[serde(default)]
    pub is_elevated: bool,
    #[serde(default)]
    pub service_installed: bool,
    #[serde(default)]
    pub service_running: bool,
    #[serde(default)]
    pub mac_setuid_granted: bool,
    #[serde(default)]
    pub tun_supported: bool,
    #[serde(default)]
    pub tun_ready: bool,
    #[serde(default)]
    pub win_bridge_available: bool,
    #[serde(default)]
    pub win_bridge_installed: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub win_bridge_supported: Option<bool>,
    #[serde(default)]
    pub core_executable_path: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct StateSnapshot {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub snapshot_revision: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub server_instance_id: Option<String>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub settings: AppSettings,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub groups: Vec<ProxyGroup>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub profiles: Vec<ProxyProfile>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub rules: Vec<RoutingRule>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub routing_profiles: Option<Vec<RoutingProfile>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub effective_sys_proxy_bypass: Option<Vec<String>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub policy_groups: Option<Vec<PolicyGroup>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub runtime_groups: Option<Vec<OutboundGroupSnapshot>>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub status: CoreStatus,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tailscale_status: Option<TailscaleStatusSnapshot>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub privilege: PrivilegeStatus,
    #[serde(default)]
    pub timestamp: i64,
}

/// Go `policy/list` response envelope (`{"policyGroups": [...], "runtimeGroups": [...]}`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct PolicyListResponse {
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub policy_groups: Vec<PolicyGroup>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub runtime_groups: Vec<OutboundGroupSnapshot>,
}

/// Go `core/previewConfig` response envelope (`{"configJson": ..., "valid": ..., "error": ..., "warnings": [...]}`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct PreviewConfigResponse {
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub config_json: String,
    #[serde(default)]
    pub valid: bool,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub error: String,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    pub warnings: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopMeta {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub system_proxy_check: Option<SystemProxyCheck>,
    pub app_version: String,
    pub platform: String,
    pub arch: String,
    pub data_dir: String,
    pub is_dev: bool,
}

pub fn is_status_revision_stale(
    incoming: Option<&CoreStatus>,
    last_accepted_revision: i64,
) -> bool {
    if last_accepted_revision <= 0 {
        return false;
    }
    let rev = incoming.and_then(|s| s.status_revision).unwrap_or(0);
    if rev <= 0 {
        return true;
    }
    rev < last_accepted_revision
}

pub fn resolve_win_bridge_runtime_state(
    status: Option<&CoreStatus>,
    settings: Option<&AppSettings>,
) -> WinBridgeState {
    let want_bridge = settings.is_some_and(|s| {
        s.win_bridge_enabled
            && !s.tun_enabled
            && !s.outbound_mode.trim().eq_ignore_ascii_case("DIRECT")
    });
    if !want_bridge {
        return WinBridgeState::Off;
    }
    if let Some(st) = status {
        if let Some(reported) = st.win_bridge_state
            && reported != WinBridgeState::Off
        {
            if reported == WinBridgeState::Active && !st.win_bridge_active {
                return WinBridgeState::Failed;
            }
            return reported;
        }
        if st.state != CoreState::Running {
            return WinBridgeState::Off;
        }
        if st.win_bridge_active {
            WinBridgeState::Active
        } else {
            WinBridgeState::Failed
        }
    } else {
        WinBridgeState::Off
    }
}

#[test]
fn routing_rule_toggle_preserves_imported_matchers_and_ownership() {
    let value = serde_json::json!({
        "id": 7, "originGroupId":4,"profileId":"__user__","userManaged":true,
        "protocols":"tls,http", "domainRegexes":"^other[.]example.{0,2}$", "sourceIpCidrs":"192.0.2.0/24",
        "invert":true,"network":"tcp,udp","outbound":"pg:PROXY","processPathRegexes":"^app[0-9]{1,3}$"
    });
    let mut rule: RoutingRule = serde_json::from_value(value.clone()).unwrap();
    rule.enabled = false;
    let saved = serde_json::to_value(rule).unwrap();
    for (key, expected) in value.as_object().unwrap() {
        assert_eq!(&saved[key], expected, "{key}");
    }
    assert!(saved.get("quickGroupId").is_none());
}

#[test]
fn node_traffic_totals_deserializes_legacy_and_snapshot_fields() {
    let legacy: NodeTrafficTotals =
        serde_json::from_value(serde_json::json!({"txBytes": 120, "rxBytes": 340})).unwrap();
    assert_eq!(legacy.tx_bytes, 120);
    assert_eq!(legacy.rx_bytes, 340);
    assert!(legacy.profile_name.is_empty());
    assert!(legacy.protocol.is_empty());

    let with_meta: NodeTrafficTotals = serde_json::from_value(serde_json::json!({
        "txBytes": 500,
        "rxBytes": 900,
        "profileName": "🇯🇵 Tokyo-01",
        "protocol": "VLESS"
    }))
    .unwrap();
    assert_eq!(with_meta.profile_name, "🇯🇵 Tokyo-01");
    assert_eq!(with_meta.protocol, "VLESS");
}

#[test]
fn active_connection_deserializes_legacy_null_and_detailed_fields() {
    let legacy: ActiveConnection = serde_json::from_value(serde_json::json!({
        "id": "conn-1",
        "network": "tcp",
        "outbound": "proxy",
        "chains": null
    }))
    .unwrap();
    assert_eq!(legacy.id, "conn-1");
    assert!(legacy.inbound.is_empty());
    assert!(legacy.chains.is_empty());
    assert!(legacy.outbound_type.is_empty());
    assert!(legacy.origin_destination.is_empty());
    assert!(!legacy.fake_ip);
    assert_eq!(legacy.uid, -1);
    assert_eq!(legacy.pid, 0);
    assert_eq!(ActiveConnection::default().uid, -1);

    let full: ActiveConnection = serde_json::from_value(serde_json::json!({
        "id": "conn-2",
        "network": "tcp",
        "source": "192.0.2.10:54321",
        "destination": "198.51.100.20:443",
        "domain": "api.example",
        "protocol": "tls",
        "outbound": "HK-01",
        "inbound": "tun/tun-in",
        "chains": ["Proxy", "HK-01"],
        "outboundType": "vless",
        "originDestination": "198.18.0.5:443",
        "fakeIp": true,
        "uid": 1000,
        "pid": 4321
    }))
    .unwrap();
    assert_eq!(full.inbound, "tun/tun-in");
    assert_eq!(full.chains, vec!["Proxy", "HK-01"]);
    assert_eq!(full.outbound_type, "vless");
    assert_eq!(full.origin_destination, "198.18.0.5:443");
    assert!(full.fake_ip);
    assert_eq!(full.uid, 1000);
    assert_eq!(full.pid, 4321);
}

#[test]
fn core_log_level_normalization_and_roundtrip() {
    assert_eq!(normalize_core_log_level(None), "info");
    assert_eq!(normalize_core_log_level(Some("")), "info");
    assert_eq!(normalize_core_log_level(Some("DISABLED")), "disabled");
    assert_eq!(normalize_core_log_level(Some("silent")), "disabled");
    assert_eq!(normalize_core_log_level(Some("none")), "disabled");
    assert_eq!(normalize_core_log_level(Some("off")), "disabled");
    assert_eq!(normalize_core_log_level(Some("error")), "error");
    assert_eq!(normalize_core_log_level(Some("warning")), "warn");
    assert_eq!(normalize_core_log_level(Some("warn")), "warn");
    assert_eq!(normalize_core_log_level(Some("debug")), "debug");
    assert_eq!(normalize_core_log_level(Some("unknown")), "info");

    let s: AppSettings = serde_json::from_value(serde_json::json!({
        "coreLogLevel": "disabled"
    }))
    .unwrap();
    assert_eq!(s.core_log_level.as_deref(), Some("disabled"));
    let v = serde_json::to_value(&s).unwrap();
    assert_eq!(v["coreLogLevel"], "disabled");
}
