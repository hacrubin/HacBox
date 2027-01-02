use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::models::{
    AgentAction, AgentStatusSummary, CoreLogEntry, CoreStatsSnapshot, CoreStatus, EgressIpInfo,
    StateSnapshot, TailscaleStatusSnapshot,
};

/// Go `core-daemon` JSON-RPC 2.0 methods used by the desktop client.
pub mod rpc_method {
    // Stream-loop handled (6)
    pub const CORE_PROBE_STATUS: &str = "core/probeStatus";
    pub const AUTH: &str = "auth";
    pub const CORE_PREPARE_BACKGROUND: &str = "core/prepareBackground";
    pub const CORE_CANCEL_BACKGROUND: &str = "core/cancelBackground";
    pub const CORE_EXIT_BACKGROUND: &str = "core/exitBackground";
    pub const LOGS_SET_STREAM: &str = "logs/setStream";

    // Dispatched core lifecycle & config (10)
    pub const PING: &str = "ping";
    pub const STATE_GET: &str = "state/get";
    pub const CORE_START: &str = "core/start";
    pub const CORE_STOP: &str = "core/stop";
    pub const CORE_RELOAD: &str = "core/reload";
    pub const CORE_RECLAIM_SYSTEM_PROXY: &str = "core/reclaimSystemProxy";
    pub const CORE_RESET_NETWORK: &str = "core/resetNetwork";
    pub const CORE_POWER_EVENT: &str = "core/powerEvent";
    pub const CORE_CHECK_CONFIG: &str = "core/checkConfig";
    pub const CORE_PREVIEW_CONFIG: &str = "core/previewConfig";
    pub const SETTINGS_UPDATE: &str = "settings/update";

    // Profiles, groups & subscriptions (16)
    pub const SMART_SELECT: &str = "smart/select";
    pub const SMART_PROBE: &str = "smart/probe";
    pub const SMART_RESET: &str = "smart/reset";
    pub const PROFILE_SELECT: &str = "profile/select";
    pub const GROUP_ACTIVATE: &str = "group/activate";
    pub const PROFILE_SAVE: &str = "profile/save";
    pub const PROFILE_DELETE: &str = "profile/delete";
    pub const PROFILES_CLEAR_LATENCIES: &str = "profiles/clearLatencies";
    pub const PROFILES_RESET_TRAFFIC: &str = "profiles/resetTraffic";
    pub const PROFILES_DELETE_TIMED_OUT: &str = "profiles/deleteTimedOut";
    pub const PROFILES_DEDUPLICATE: &str = "profiles/deduplicate";
    pub const GROUP_IMPORT_FILE: &str = "group/importFile";
    pub const GROUP_EXPORT_FILE: &str = "group/exportFile";
    pub const PROFILES_EXPORT_LINKS: &str = "profiles/exportLinks";
    pub const SUBSCRIPTION_REFRESH_ALL: &str = "subscription/refreshAll";
    pub const PROFILE_EXPORT_LINK: &str = "profile/exportLink";
    pub const IMPORT_TEXT: &str = "import/text";
    pub const SUBSCRIPTION_ADD: &str = "subscription/add";
    pub const SUBSCRIPTION_IMPORT_RAW: &str = "subscription/importRaw";
    pub const SUBSCRIPTION_REFRESH: &str = "subscription/refresh";
    pub const GROUP_SAVE: &str = "group/save";
    pub const GROUP_DELETE: &str = "group/delete";

    // Traffic & Tailscale (6)
    pub const TRAFFIC_STATS: &str = "traffic/stats";
    pub const TRAFFIC_RESET: &str = "traffic/reset";
    pub const TAILSCALE_STATUS: &str = "tailscale/status";
    pub const TAILSCALE_SET_EXIT_NODE: &str = "tailscale/setExitNode";
    pub const TAILSCALE_PING: &str = "tailscale/ping";
    pub const TAILSCALE_LOGOUT: &str = "tailscale/logout";

    // Routing rules, routing profiles & rule-sets (13)
    pub const RULE_SAVE: &str = "rule/save";
    pub const RULE_SWAP_ORDER: &str = "rule/swapOrder";
    pub const RULE_DELETE: &str = "rule/delete";
    pub const RULE_RESET_DEFAULTS: &str = "rule/resetDefaults";
    pub const ROUTING_PROFILE_SAVE: &str = "routingProfile/save";
    pub const ROUTING_PROFILE_DUPLICATE: &str = "routingProfile/duplicate";
    pub const ROUTING_PROFILE_DELETE: &str = "routingProfile/delete";
    pub const ROUTING_PROFILE_SELECT: &str = "routingProfile/select";
    pub const RULESET_LIST: &str = "ruleset/list";
    pub const RULESET_SAVE: &str = "ruleset/save";
    pub const RULESET_UPDATE: &str = "ruleset/update";
    pub const RULESET_DELETE: &str = "ruleset/delete";
    pub const RULESET_UPDATE_ALL: &str = "ruleset/updateAll";

    // URL tests, connections, logs & egress (8)
    pub const URLTEST_BATCH: &str = "urltest/batch";
    pub const URLTEST_CANCEL: &str = "urltest/cancel";
    pub const CONNECTIONS_LIST: &str = "connections/list";
    pub const CONNECTIONS_CLOSE: &str = "connections/close";
    pub const CONNECTIONS_CLOSE_ALL: &str = "connections/closeAll";
    pub const LOGS_RECENT: &str = "logs/recent";
    pub const LOGS_CLEAR: &str = "logs/clear";
    pub const EGRESS_INSPECT: &str = "egress/inspect";

    // Installed apps, privilege & backup (10)
    pub const APPS_INSTALLED: &str = "apps/installed";
    pub const APPS_RUNNING: &str = "apps/running";
    pub const APPS_BUNDLES: &str = "apps/bundles";
    pub const APPS_SYNC_LOCAL_TOOL: &str = "apps/syncLocalTool";
    pub const APPS_MIGRATE_LOCAL_TOOLS: &str = "apps/migrateLocalTools";
    pub const PRIVILEGE_STATUS: &str = "privilege/status";
    pub const PRIVILEGE_INSTALL: &str = "privilege/install";
    pub const PRIVILEGE_UNINSTALL: &str = "privilege/uninstall";
    pub const BACKUP_EXPORT: &str = "backup/export";
    pub const BACKUP_IMPORT: &str = "backup/import";

    // Policy groups (8)
    pub const POLICY_LIST: &str = "policy/list";
    pub const POLICY_RUNTIME_GROUPS: &str = "policy/runtimeGroups";
    pub const POLICY_SAVE: &str = "policy/save";
    pub const POLICY_SAVE_WITH_RULES: &str = "policy/saveWithRules";
    pub const POLICY_DELETE: &str = "policy/delete";
    pub const POLICY_REORDER: &str = "policy/reorder";
    pub const POLICY_APPLY_TEMPLATE: &str = "policy/applyTemplate";
    pub const POLICY_SELECT: &str = "policy/select";
    pub const POLICY_TEST_GROUP: &str = "policy/testGroup";

    // Cloud sync (4)
    pub const SYNC_TEST: &str = "sync/test";
    pub const SYNC_INSPECT: &str = "sync/inspect";
    pub const SYNC_PUSH: &str = "sync/push";
    pub const SYNC_PULL: &str = "sync/pull";

    pub const AGENT_STATUS: &str = "agent/statusSummary";
    pub const AGENT_ROTATE: &str = "agent/rotateToken";
    pub const AGENT_AUDIT: &str = "agent/audit/list";
    pub const AGENT_ROLLBACK: &str = "agent/rollback/apply";

    pub const REMOTE_MCP_STATUS: &str = "agent/remote/status";
    pub const REMOTE_MCP_UPDATE: &str = "agent/remote/update";
    pub const REMOTE_MCP_ROTATE: &str = "agent/remote/rotate";
    pub const REMOTE_MCP_COPY: &str = "agent/remote/copy";

    pub const ALL: [&str; 97] = [
        REMOTE_MCP_STATUS,
        REMOTE_MCP_UPDATE,
        REMOTE_MCP_ROTATE,
        REMOTE_MCP_COPY,
        AGENT_STATUS,
        AGENT_ROTATE,
        AGENT_AUDIT,
        AGENT_ROLLBACK,
        CORE_PROBE_STATUS,
        AUTH,
        CORE_PREPARE_BACKGROUND,
        CORE_CANCEL_BACKGROUND,
        CORE_EXIT_BACKGROUND,
        LOGS_SET_STREAM,
        PING,
        STATE_GET,
        CORE_START,
        CORE_STOP,
        CORE_RELOAD,
        CORE_RECLAIM_SYSTEM_PROXY,
        CORE_RESET_NETWORK,
        CORE_POWER_EVENT,
        CORE_CHECK_CONFIG,
        CORE_PREVIEW_CONFIG,
        SETTINGS_UPDATE,
        SMART_SELECT,
        SMART_PROBE,
        SMART_RESET,
        PROFILE_SELECT,
        GROUP_ACTIVATE,
        PROFILE_SAVE,
        PROFILE_DELETE,
        PROFILES_CLEAR_LATENCIES,
        PROFILES_RESET_TRAFFIC,
        PROFILES_DELETE_TIMED_OUT,
        PROFILES_DEDUPLICATE,
        GROUP_IMPORT_FILE,
        GROUP_EXPORT_FILE,
        PROFILES_EXPORT_LINKS,
        SUBSCRIPTION_REFRESH_ALL,
        PROFILE_EXPORT_LINK,
        IMPORT_TEXT,
        SUBSCRIPTION_ADD,
        SUBSCRIPTION_IMPORT_RAW,
        SUBSCRIPTION_REFRESH,
        GROUP_SAVE,
        GROUP_DELETE,
        TRAFFIC_STATS,
        TRAFFIC_RESET,
        TAILSCALE_STATUS,
        TAILSCALE_SET_EXIT_NODE,
        TAILSCALE_PING,
        TAILSCALE_LOGOUT,
        RULE_SAVE,
        RULE_SWAP_ORDER,
        RULE_DELETE,
        RULE_RESET_DEFAULTS,
        ROUTING_PROFILE_SAVE,
        ROUTING_PROFILE_DUPLICATE,
        ROUTING_PROFILE_DELETE,
        ROUTING_PROFILE_SELECT,
        RULESET_LIST,
        RULESET_SAVE,
        RULESET_UPDATE,
        RULESET_DELETE,
        RULESET_UPDATE_ALL,
        URLTEST_BATCH,
        URLTEST_CANCEL,
        CONNECTIONS_LIST,
        CONNECTIONS_CLOSE,
        CONNECTIONS_CLOSE_ALL,
        LOGS_RECENT,
        LOGS_CLEAR,
        EGRESS_INSPECT,
        APPS_INSTALLED,
        APPS_RUNNING,
        APPS_BUNDLES,
        APPS_SYNC_LOCAL_TOOL,
        APPS_MIGRATE_LOCAL_TOOLS,
        PRIVILEGE_STATUS,
        PRIVILEGE_INSTALL,
        PRIVILEGE_UNINSTALL,
        BACKUP_EXPORT,
        BACKUP_IMPORT,
        POLICY_LIST,
        POLICY_RUNTIME_GROUPS,
        POLICY_SAVE,
        POLICY_SAVE_WITH_RULES,
        POLICY_DELETE,
        POLICY_REORDER,
        POLICY_APPLY_TEMPLATE,
        POLICY_SELECT,
        POLICY_TEST_GROUP,
        SYNC_TEST,
        SYNC_INSPECT,
        SYNC_PUSH,
        SYNC_PULL,
    ];
}

pub const DEFAULT_RPC_TIMEOUT_MS: u64 = 35_000;
pub const LONG_RUNNING_RPC_TIMEOUT_MS: u64 = 90_000;

/// Lifecycle, profile migration and remote access management are reserved for trusted desktop code.
pub fn is_reserved_desktop_method(method: &str) -> bool {
    matches!(
        method,
        rpc_method::CORE_PREPARE_BACKGROUND
            | rpc_method::APPS_MIGRATE_LOCAL_TOOLS
            | rpc_method::CORE_CANCEL_BACKGROUND
            | rpc_method::CORE_EXIT_BACKGROUND
            | rpc_method::REMOTE_MCP_STATUS
            | rpc_method::REMOTE_MCP_UPDATE
            | rpc_method::REMOTE_MCP_ROTATE
            | rpc_method::REMOTE_MCP_COPY
    )
}

/// Default timeout per RPC method (fixing `ruleset/updateAll` vs legacy `rules/updateRuleSets`).
pub fn default_timeout_ms(method: &str) -> u64 {
    match method {
        // The Mac administrator dialog can stay open for two minutes.
        #[cfg(target_os = "macos")]
        rpc_method::PRIVILEGE_INSTALL | rpc_method::PRIVILEGE_UNINSTALL => 150_000,
        rpc_method::CORE_START
        | rpc_method::POLICY_TEST_GROUP
        | rpc_method::URLTEST_BATCH
        | rpc_method::GROUP_IMPORT_FILE
        | rpc_method::GROUP_EXPORT_FILE
        | rpc_method::SUBSCRIPTION_IMPORT_RAW
        | rpc_method::SUBSCRIPTION_ADD
        | rpc_method::SUBSCRIPTION_REFRESH
        | rpc_method::SUBSCRIPTION_REFRESH_ALL
        | rpc_method::RULESET_UPDATE
        | rpc_method::RULESET_UPDATE_ALL
        | rpc_method::SYNC_PUSH
        | rpc_method::SYNC_PULL => LONG_RUNNING_RPC_TIMEOUT_MS,
        _ => DEFAULT_RPC_TIMEOUT_MS,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum CoreTransportMode {
    Service,
    Stdio,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UrlTestResultPayload {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub profile_id: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub group_tag: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub target_tag: Option<String>,
    #[serde(default)]
    pub latency_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

/// Go `core-daemon` push notifications and desktop-client synthesized events.
#[derive(Debug, Clone)]
pub enum CoreEvent {
    AgentAction(AgentAction),
    AgentStatus(AgentStatusSummary),
    CoreState(CoreStatus),
    StateSync(Box<StateSnapshot>),
    RuntimeGroups(Vec<crate::models::OutboundGroupSnapshot>),
    Stats(CoreStatsSnapshot),
    Log(CoreLogEntry),
    UrlTestResult(Value),
    EgressIp(Box<EgressIpInfo>),
    TailscaleStatus(Box<TailscaleStatusSnapshot>),
    NetworkResumed(Value),
    // Client-synthesized lifecycle events
    CoreReconnected { mode: CoreTransportMode },
    CoreDisconnected { message: String },
    StderrLog(CoreLogEntry),
    // Forward-compatible unknown notification
    Custom { method: String, params: Value },
}

impl CoreEvent {
    pub fn from_notification(method: &str, params: Value) -> Self {
        match method {
            "event/coreState" => match serde_json::from_value(params.clone()) {
                Ok(v) => CoreEvent::CoreState(v),
                Err(err) => {
                    eprintln!("[hacbox-core-client] failed to decode {method}: {err}");
                    CoreEvent::Custom {
                        method: method.to_string(),
                        params,
                    }
                }
            },
            "event/stateSync" => match serde_json::from_value(params.clone()) {
                Ok(v) => CoreEvent::StateSync(Box::new(v)),
                Err(err) => {
                    eprintln!("[hacbox-core-client] failed to decode {method}: {err}");
                    CoreEvent::Custom {
                        method: method.to_string(),
                        params,
                    }
                }
            },
            "event/runtimeGroups" => match serde_json::from_value(params.clone()) {
                Ok(groups) => CoreEvent::RuntimeGroups(groups),
                Err(_) => CoreEvent::Custom {
                    method: method.into(),
                    params,
                },
            },
            "event/stats" => match serde_json::from_value(params.clone()) {
                Ok(v) => CoreEvent::Stats(v),
                Err(err) => {
                    eprintln!("[hacbox-core-client] failed to decode {method}: {err}");
                    CoreEvent::Custom {
                        method: method.to_string(),
                        params,
                    }
                }
            },
            "event/log" => match serde_json::from_value(params.clone()) {
                Ok(v) => CoreEvent::Log(v),
                Err(err) => {
                    eprintln!("[hacbox-core-client] failed to decode {method}: {err}");
                    CoreEvent::Custom {
                        method: method.to_string(),
                        params,
                    }
                }
            },
            "event/urlTestResult" => CoreEvent::UrlTestResult(params),
            "event/egressIp" => match serde_json::from_value(params.clone()) {
                Ok(v) => CoreEvent::EgressIp(Box::new(v)),
                Err(err) => {
                    eprintln!("[hacbox-core-client] failed to decode {method}: {err}");
                    CoreEvent::Custom {
                        method: method.to_string(),
                        params,
                    }
                }
            },
            "event/tailscaleStatus" => match serde_json::from_value(params.clone()) {
                Ok(v) => CoreEvent::TailscaleStatus(Box::new(v)),
                Err(err) => {
                    eprintln!("[hacbox-core-client] failed to decode {method}: {err}");
                    CoreEvent::Custom {
                        method: method.to_string(),
                        params,
                    }
                }
            },
            "event/networkResumed" => CoreEvent::NetworkResumed(params),
            "agent/action" => serde_json::from_value(params.clone())
                .map(CoreEvent::AgentAction)
                .unwrap_or_else(|_| CoreEvent::Custom {
                    method: method.into(),
                    params,
                }),
            "agent/statusSummary" => serde_json::from_value(params.clone())
                .map(CoreEvent::AgentStatus)
                .unwrap_or_else(|_| CoreEvent::Custom {
                    method: method.into(),
                    params,
                }),
            _ => CoreEvent::Custom {
                method: method.to_string(),
                params,
            },
        }
    }

    pub fn method_name(&self) -> &str {
        match self {
            CoreEvent::CoreState(_) => "event/coreState",
            CoreEvent::StateSync(_) => "event/stateSync",
            CoreEvent::RuntimeGroups(_) => "event/runtimeGroups",
            CoreEvent::Stats(_) => "event/stats",
            CoreEvent::Log(_) | CoreEvent::StderrLog(_) => "event/log",
            CoreEvent::UrlTestResult(_) => "event/urlTestResult",
            CoreEvent::EgressIp(_) => "event/egressIp",
            CoreEvent::TailscaleStatus(_) => "event/tailscaleStatus",
            CoreEvent::NetworkResumed(_) => "event/networkResumed",
            CoreEvent::AgentAction(_) => "agent/action",
            CoreEvent::AgentStatus(_) => "agent/statusSummary",
            CoreEvent::CoreReconnected { .. } => "event/coreReconnected",
            CoreEvent::CoreDisconnected { .. } => "event/coreDisconnected",
            CoreEvent::Custom { method, .. } => method.as_str(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;

    #[test]
    fn agent_settings_preserve_defaults_and_coerce_bad_values() {
        use crate::models::{AgentControl, AgentPermission, AppSettings};
        use serde_json::json;
        let legacy: AppSettings = serde_json::from_value(json!({})).unwrap();
        assert_eq!(legacy.agent_control, AgentControl::default());
        assert!(!legacy.agent_control.enabled);
        let partial: AppSettings =
            serde_json::from_value(json!({"agentControl":{"enabled":true}})).unwrap();
        assert_eq!(
            serde_json::to_value(partial).unwrap()["agentControl"],
            json!({
                "enabled":true, "permission":"control", "allowHeadlessStart":true,
                "notifyGuiOnWrite":true,"maxSnapshots":20,
            })
        );
        for (given, expected) in [(-1, 1), (0, 1), (50, 50), (500, 50)] {
            let cfg: AgentControl = serde_json::from_value(json!({
                "permission":"invalid","maxSnapshots":given,"notifyGuiOnWrite":false
            }))
            .unwrap();
            assert_eq!(cfg.permission, AgentPermission::Readonly);
            assert!(!cfg.notify_gui_on_write);
            assert_eq!(cfg.max_snapshots, expected);
        }
    }

    #[test]
    fn agent_notifications_decode_only_typed_fields() {
        use serde_json::json;
        let status = CoreEvent::from_notification(
            "agent/statusSummary",
            json!({
                "enabled":true,"ready":true,"connections":3,"permission":"control"
            }),
        );
        assert!(matches!(
            status,
            CoreEvent::AgentStatus(AgentStatusSummary { connections: 3, .. })
        ));
        let action = CoreEvent::from_notification(
            "agent/action",
            json!({
                "method":"agent/core/start","id":"start","timestampMs":1,"summary":"Started","scope":"control"
            }),
        );
        assert!(matches!(
            action,
            CoreEvent::AgentAction(AgentAction {
                can_undo: false,
                ..
            })
        ));
        assert!(matches!(
            CoreEvent::from_notification("agent/action", json!({})),
            CoreEvent::Custom { .. }
        ));
    }

    #[test]
    fn desktop_rpc_methods_are_unique_and_include_ruleset_update_all() {
        let uniq: HashSet<&str> = rpc_method::ALL.iter().copied().collect();
        assert_eq!(uniq.len(), rpc_method::ALL.len());
        assert!(uniq.contains("agent/rollback/apply"));
        assert!(uniq.contains("ruleset/updateAll"));
        assert!(!uniq.contains("rules/updateRuleSets"));
        assert_eq!(
            default_timeout_ms(rpc_method::CORE_START),
            LONG_RUNNING_RPC_TIMEOUT_MS
        );
        assert_eq!(
            default_timeout_ms(rpc_method::RULESET_UPDATE_ALL),
            LONG_RUNNING_RPC_TIMEOUT_MS
        );
        assert!(is_reserved_desktop_method(
            rpc_method::CORE_PREPARE_BACKGROUND
        ));
        assert!(is_reserved_desktop_method(
            rpc_method::APPS_MIGRATE_LOCAL_TOOLS
        ));
        assert!(!is_reserved_desktop_method(rpc_method::STATE_GET));
    }
}
