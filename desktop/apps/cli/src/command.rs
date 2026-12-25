use crate::{Error, Result};
use serde_json::{Map, Value, json};

const MAX_SAFE_INTEGER: i64 = (1_i64 << 53) - 1;

pub const STATUS: &str = "hacbox_status";
const NODES: &str = "hacbox_nodes";
const ROUTING: &str = "hacbox_routing";
const PROXY: &str = "hacbox_proxy_control";
const APP: &str = "hacbox_app_proxy";
const DIAG: &str = "hacbox_diagnostics";
const TAILSCALE: &str = "hacbox_tailscale";
const SETTINGS: &str = "hacbox_settings";
const ROLLBACK: &str = "hacbox_rollback";

const OVERRIDE: &str = "hacbox_override";
pub const TOOLS: [(&str, &str); 10] = [
    (
        OVERRIDE,
        "Read, preview or patch the policy override. Use jsonMergePatch only with admin access.",
    ),
    (STATUS, "Inspect local proxy status and active mode."),
    (
        NODES,
        "Manage nodes, chains, groups, policies and subscriptions. Imports, group changes and refresh require Admin. Use node:<id> or pg:<tag> for hops.",
    ),
    (
        ROUTING,
        "Inspect routing rules, select a profile by ID or name, add/remove/toggle/move rules, list rule sets or explain a route. Check warnings for external rule sets. Updating rule sets requires admin access.",
    ),
    (
        PROXY,
        "Control the running proxy or change its outbound mode. Stopping the core requires Admin.",
    ),
    (
        APP,
        "Find installed applications by keyword, list or edit entries and switch between transparent and tun modes.",
    ),
    (
        DIAG,
        "Test DNS, UDP or public HTTP. Egress and HTTP accept direct, node:<id> or pg:<tag>. Traffic history returns up to 50 rows.",
    ),
    (
        TAILSCALE,
        "Check Tailscale, ping a peer or set the exit node by ID. Use id 'none' to clear it.",
    ),
    (
        SETTINGS,
        "Read safe settings or update a subset of network settings.",
    ),
    (
        ROLLBACK,
        "Inspect audit history and snapshots or restore one snapshot. Omit snapshotId to undo the latest change.",
    ),
];

type Names = &'static [&'static str];

pub struct Operation {
    pub command: &'static str,
    pub tool: &'static str,
    pub action: &'static str,
    pub method: &'static str,
    pub write: bool,
    positional: Names,
    flags: Names,
    optional: Names,
}

impl Operation {
    const fn new(
        command: &'static str,
        tool: &'static str,
        action: &'static str,
        method: &'static str,
    ) -> Self {
        Self {
            command,
            tool,
            action,
            method,
            write: false,
            positional: &[],
            flags: &[],
            optional: &[],
        }
    }
    const fn modifies(mut self) -> Self {
        self.write = true;
        self
    }
    const fn args(mut self, names: Names) -> Self {
        self.positional = names;
        self
    }
    const fn flags(mut self, names: Names) -> Self {
        self.flags = names;
        self
    }
    const fn optional(mut self, names: Names) -> Self {
        self.optional = names;
        self
    }

    fn required(&self) -> impl Iterator<Item = &'static str> {
        self.positional
            .iter()
            .chain(self.flags)
            .copied()
            .filter(|&name| name != "snapshotId")
    }

    fn fields(&self) -> impl Iterator<Item = &'static str> {
        self.positional
            .iter()
            .chain(self.flags)
            .chain(self.optional)
            .copied()
            .chain(self.write.then_some("dryRun"))
    }

    fn flag(name: &str) -> &str {
        match name {
            "groupId" => "group-id",
            "groupName" => "group-name",
            "originGroupId" => "origin-group-id",
            "urlTestIntervalSec" => "url-test-interval-sec",
            "intervalHours" => "interval-hours",
            "importMode" => "import-mode",
            "userAgent" => "user-agent",
            "autoUpdate" => "auto-update",
            "includeAllNodes" => "include-all-nodes",
            "includeRegex" => "include-regex",
            "excludeRegex" => "exclude-regex",
            "memberRefs" => "member-refs",
            "sourceGroupIds" => "source-group-ids",
            "prependRules" => "prepend-rules",
            "appendRules" => "append-rules",
            "appendNodeGroups" => "append-node-groups",
            "jsonMergePatch" => "json-merge-patch",
            "directDns" => "direct-dns",
            "remoteDns" => "remote-dns",
            "defaultOutbound" => "default-outbound",
            "matchType" => "match-type",
            "failuresOnly" => "failures-only",
            "protocol" => "proto",
            other => other,
        }
    }

    pub fn usage(&self) -> String {
        let mut usage = self.command.to_owned();
        for name in self.positional {
            usage.push_str(&match *name {
                "settings" => " <key=value ...>".into(),
                "enabled" => " <on|off>".into(),
                "groupId" => " <group-id>".into(),
                "snapshotId" => " [<snapshot-id>]".into(),
                "mode" if self.tool == APP => " <transparent|tun>".into(),
                "id" if self.tool == TAILSCALE => " <id|none>".into(),
                "mode" => " <rule|global|direct>".into(),
                _ => format!(" <{name}>"),
            });
        }
        for name in self.flags {
            usage.push_str(&format!(" --{} <{name}>", Self::flag(name)));
        }
        for name in self.optional {
            usage.push_str(&format!(" [--{} <{name}>]", Self::flag(name)));
        }
        if self.command == "core start" {
            usage.push_str(" [--headless]");
        }
        if self.write {
            usage.push_str(" [--dry-run]");
        }
        usage
    }

    pub fn schema(&self) -> Value {
        let properties = self
            .fields()
            .map(|k| (k.to_owned(), property(self.tool, k)))
            .collect::<Map<_, _>>();
        let mut schema = json!({
            "type":"object","properties":properties,"additionalProperties":false,
            "required":self.required().collect::<Vec<_>>()
        });
        if self.command == "node test" {
            schema["not"] = json!({"required":["id","group"]});
        }
        schema
    }

    pub fn parse(&self, words: &[String], dry_run: bool) -> Result<Value> {
        let mut data = json!({});
        let mut positional = self.positional.iter();
        let mut words = words.iter();
        while let Some(word) = words.next() {
            let (key, value) = if let Some(flag) = word.strip_prefix("--") {
                let (flag, inline) = match flag.split_once('=') {
                    Some((key, value)) => (key, Some(value)),
                    None => (flag, None),
                };
                let key = self
                    .flags
                    .iter()
                    .chain(self.optional)
                    .copied()
                    .find(|k| Self::flag(k) == flag)
                    .ok_or(Error::Args)?;
                let value = match inline {
                    Some(value) => value,
                    None => words
                        .next()
                        .filter(|v| {
                            let Some(next) = v.strip_prefix("--") else {
                                return true;
                            };
                            let name = next.split_once('=').map_or(next, |(key, _)| key);
                            matches!(key, "includeRegex" | "excludeRegex")
                                && !matches!(
                                    name,
                                    "" | "dry-run"
                                        | "help"
                                        | "json"
                                        | "data-dir"
                                        | "version"
                                        | "quiet"
                                )
                                && !self
                                    .flags
                                    .iter()
                                    .chain(self.optional)
                                    .any(|k| Self::flag(k) == name)
                        })
                        .ok_or(Error::Args)?
                        .as_str(),
                };
                (key, value)
            } else if self.command == "settings set" {
                let (key, raw) = word.split_once('=').ok_or(Error::Args)?;
                let value = match setting_type(key)? {
                    "boolean" => json!(raw.parse::<bool>().map_err(|_| Error::Args)?),
                    "integer" => json!(raw.parse::<i64>().map_err(|_| Error::Args)?),
                    _ => json!(raw),
                };
                if data["settings"].get(key).is_some() {
                    return Err(Error::Args);
                }
                data["settings"][key] = value;
                continue;
            } else {
                (*positional.next().ok_or(Error::Args)?, word.as_str())
            };
            if data.get(key).is_some() {
                return Err(Error::Args);
            }
            data[key] = match key {
                "hops" | "sourceGroupIds" | "memberRefs" | "prependRules" | "appendRules"
                | "appendNodeGroups" | "hosts" => {
                    serde_json::from_str(value).map_err(|_| Error::Args)?
                }
                "autoUpdate" | "includeAllNodes" | "hidden" | "replace" | "failuresOnly" => {
                    json!(value.parse::<bool>().map_err(|_| Error::Args)?)
                }
                "enabled" => json!(match value {
                    "on" | "true" => true,
                    "off" | "false" => false,
                    _ => return Err(Error::Args),
                }),
                "originGroupId" | "intervalHours" | "urlTestIntervalSec" | "offset" | "limit"
                | "port" | "groupId" | "position" => {
                    json!(value.parse::<u64>().map_err(|_| Error::Args)?)
                }
                _ => json!(value),
            };
        }
        if dry_run && self.write {
            data["dryRun"] = json!(true);
        }
        self.validate(&mut data)?;
        Ok(data)
    }

    /// Applied to CLI and MCP alike. Never forward arbitrary arguments to the daemon.
    pub fn validate(&self, data: &mut Value) -> Result<()> {
        let obj = data.as_object().ok_or(Error::Args)?;
        if self.required().any(|k| !obj.contains_key(k))
            || (self.command == "node test" && obj.contains_key("group") && obj.contains_key("id"))
            || (self.command == "route explain"
                && !obj.contains_key("host")
                && !obj.contains_key("ip"))
        {
            return Err(Error::Args);
        }
        for (k, v) in obj {
            if !self.fields().any(|name| name == k) {
                return Err(Error::Args);
            }
            let valid = match k.as_str() {
                "settings" => {
                    let values = v.as_object().ok_or(Error::Args)?;
                    for (name, val) in values {
                        let valid = match setting_type(name)? {
                            "integer" => val.is_i64(),
                            "boolean" => val.is_boolean(),
                            _ => val.is_string(),
                        };
                        if !valid {
                            return Err(Error::Args);
                        }
                    }
                    !values.is_empty()
                }
                "autoUpdate" | "includeAllNodes" | "hidden" | "replace" | "dryRun" | "enabled"
                | "failuresOnly" => v.is_boolean(),
                "intervalHours" => v.as_u64().is_some_and(|n| (1..=720).contains(&n)),
                "urlTestIntervalSec" => v
                    .as_u64()
                    .is_some_and(|n| (1..=i32::MAX as u64).contains(&n)),
                "originGroupId" => v
                    .as_i64()
                    .is_some_and(|n| (0..=MAX_SAFE_INTEGER).contains(&n)),
                "hops" | "sourceGroupIds" | "memberRefs" | "prependRules" | "appendRules"
                | "appendNodeGroups" => v.as_array().is_some_and(|a| {
                    a.len() <= 256
                        && a.iter().all(|x| match k.as_str() {
                            "sourceGroupIds" => x.as_i64().is_some_and(|n| n == -1 || n > 0),
                            "appendNodeGroups" => {
                                x["targetGroupTag"].is_string() && x["memberRefs"].is_array()
                            }
                            _ => x.as_str().is_some_and(|s| !s.trim().is_empty()),
                        })
                }),
                "hosts" => v.is_object(),
                "detour" | "includeRegex" | "excludeRegex" | "directDns" | "remoteDns"
                | "jsonMergePatch" => v.is_string(),
                "profile" if self.action == "profile-bind" => v.is_string(),
                "limit" if self.action == "traffic-stats" => {
                    v.as_u64().is_some_and(|n| (1..=50).contains(&n))
                }
                "port" => v.as_u64().is_some_and(|p| (1..=65535).contains(&p)),
                "groupId" => v
                    .as_i64()
                    .is_some_and(|id| (1..=MAX_SAFE_INTEGER).contains(&id)),
                "offset" | "position" => v.as_u64().is_some_and(|n| n <= i32::MAX as u64),
                "limit" => v.as_u64().is_some_and(|n| (1..=200).contains(&n)),
                "ip" => v
                    .as_str()
                    .is_some_and(|s| s.parse::<std::net::IpAddr>().is_ok()),
                _ => v.as_str().is_some_and(|s| {
                    !s.trim().is_empty()
                        && choices(self.tool, k).is_none_or(|values| values.contains(&s))
                }),
            };
            if !valid {
                return Err(Error::Args);
            }
        }
        if self.command == "mode set" {
            data["mode"] = json!(
                data["mode"]
                    .as_str()
                    .ok_or(Error::Args)?
                    .to_ascii_uppercase()
            );
        }
        if self.tool == APP && self.write {
            data["action"] = json!(self.action);
        }
        Ok(())
    }
}

pub const OPERATIONS: &[Operation] = &[
    Operation::new(
        "subscription add",
        NODES,
        "subscription-add",
        "agent/subscription/add",
    )
    .flags(&["name", "url", "importMode"])
    .optional(&["userAgent", "autoUpdate", "intervalHours"])
    .modifies(),
    Operation::new(
        "node import-text",
        NODES,
        "import-text",
        "agent/subscription/importText",
    )
    .flags(&["text"])
    .optional(&["groupId", "groupName"])
    .modifies(),
    Operation::new("group create", NODES, "group-create", "agent/groups/create")
        .args(&["name"])
        .modifies(),
    Operation::new("group delete", NODES, "group-delete", "agent/groups/delete")
        .args(&["groupId"])
        .modifies(),
    Operation::new("node delete", NODES, "node-delete", "agent/nodes/delete")
        .args(&["id"])
        .modifies(),
    Operation::new(
        "node remove-failed",
        NODES,
        "remove-failed",
        "agent/nodes/removeFailed",
    )
    .args(&["groupId"])
    .modifies(),
    Operation::new(
        "node deduplicate",
        NODES,
        "deduplicate",
        "agent/nodes/deduplicate",
    )
    .args(&["groupId"])
    .modifies(),
    Operation::new(
        "node chain-save",
        NODES,
        "chain-save",
        "agent/nodes/chainSave",
    )
    .flags(&["name", "groupId", "hops"])
    .optional(&["id"])
    .modifies(),
    Operation::new(
        "node detour-set",
        NODES,
        "detour-set",
        "agent/nodes/detourSet",
    )
    .flags(&["id", "detour"])
    .modifies(),
    Operation::new("policy save", NODES, "policy-save", "agent/policy/save")
        .args(&["tag"])
        .optional(&[
            "id",
            "type",
            "includeAllNodes",
            "sourceGroupIds",
            "memberRefs",
            "includeRegex",
            "excludeRegex",
            "urlTestIntervalSec",
            "hidden",
            "originGroupId",
        ])
        .modifies(),
    Operation::new(
        "policy delete",
        NODES,
        "policy-delete",
        "agent/policy/delete",
    )
    .args(&["id"])
    .modifies(),
    Operation::new("override get", OVERRIDE, "get", "agent/override/get"),
    Operation::new(
        "override preview",
        OVERRIDE,
        "preview",
        "agent/override/preview",
    ),
    Operation::new("override set", OVERRIDE, "set", "agent/override/set")
        .optional(&[
            "enabled",
            "prependRules",
            "appendRules",
            "hosts",
            "appendNodeGroups",
            "directDns",
            "remoteDns",
            "jsonMergePatch",
            "replace",
        ])
        .modifies(),
    Operation::new("rule edit", ROUTING, "rule-edit", "agent/routing/ruleEdit")
        .args(&["id"])
        .optional(&["name", "matchType", "value", "outbound", "enabled"])
        .modifies(),
    Operation::new(
        "routing profile-create",
        ROUTING,
        "profile-create",
        "agent/routing/profileCreate",
    )
    .args(&["name"])
    .optional(&["defaultOutbound"])
    .modifies(),
    Operation::new(
        "routing profile-delete",
        ROUTING,
        "profile-delete",
        "agent/routing/profileDelete",
    )
    .args(&["profile"])
    .modifies(),
    Operation::new(
        "routing profile-bind",
        ROUTING,
        "profile-bind",
        "agent/routing/profileBind",
    )
    .flags(&["groupId", "profile"])
    .modifies(),
    Operation::new("ruleset add", ROUTING, "ruleset-add", "agent/ruleset/add")
        .flags(&["tag", "name", "url", "format"])
        .modifies(),
    Operation::new(
        "ruleset delete",
        ROUTING,
        "ruleset-delete",
        "agent/ruleset/delete",
    )
    .args(&["tag"])
    .modifies(),
    Operation::new(
        "diag http-probe",
        DIAG,
        "http-probe",
        "agent/diag/httpProbe",
    )
    .args(&["url"])
    .optional(&["outbound", "method"]),
    Operation::new(
        "diag traffic-stats",
        DIAG,
        "traffic-stats",
        "agent/diag/trafficStats",
    )
    .args(&["period"])
    .optional(&["tab", "limit"]),
    Operation::new(
        "diag close-all-conns",
        DIAG,
        "close-all-conns",
        "agent/diag/closeAll",
    )
    .modifies(),
    Operation::new("status", STATUS, "status", "agent/status"),
    Operation::new("core start", PROXY, "start", "agent/core/start").modifies(),
    Operation::new("core stop", PROXY, "stop", "agent/core/stop").modifies(),
    Operation::new("core reload", PROXY, "reload", "agent/core/reload").modifies(),
    Operation::new(
        "core reset-network",
        PROXY,
        "reset-network",
        "agent/core/resetNetwork",
    )
    .modifies(),
    Operation::new("mode get", PROXY, "mode-get", "agent/mode/get"),
    Operation::new("mode set", PROXY, "mode-set", "agent/mode/set")
        .args(&["mode"])
        .modifies(),
    Operation::new("node list", NODES, "list", "agent/nodes/list")
        .optional(&["group", "search", "offset", "limit"]),
    Operation::new("node select", NODES, "select", "agent/nodes/select")
        .args(&["id"])
        .modifies(),
    Operation::new("node test", NODES, "test", "agent/nodes/test")
        .optional(&["group", "id"])
        .modifies(),
    Operation::new("group list", NODES, "group-list", "agent/groups/list")
        .optional(&["offset", "limit"]),
    Operation::new(
        "subscription refresh",
        NODES,
        "subscription-refresh",
        "agent/subscription/refresh",
    )
    .args(&["groupId"])
    .modifies(),
    Operation::new(
        "subscription refresh-all",
        NODES,
        "subscription-refresh-all",
        "agent/subscription/refreshAll",
    )
    .modifies(),
    Operation::new("policy list", NODES, "policy-list", "agent/policy/list")
        .optional(&["offset", "limit"]),
    Operation::new(
        "policy select",
        NODES,
        "policy-select",
        "agent/policy/select",
    )
    .args(&["group", "target"])
    .modifies(),
    Operation::new("policy test", NODES, "policy-test", "agent/policy/test")
        .args(&["group"])
        .modifies(),
    Operation::new("route explain", ROUTING, "explain", "agent/route/explain")
        .optional(&["host", "ip", "port", "protocol", "process"]),
    Operation::new(
        "routing profile-select",
        ROUTING,
        "profile-select",
        "agent/routing/profileSelect",
    )
    .args(&["profile"])
    .modifies(),
    Operation::new(
        "ruleset list",
        ROUTING,
        "ruleset-list",
        "agent/ruleset/list",
    )
    .optional(&["offset", "limit"]),
    Operation::new(
        "ruleset update",
        ROUTING,
        "ruleset-update",
        "agent/ruleset/update",
    )
    .args(&["tag"])
    .modifies(),
    Operation::new(
        "ruleset update-all",
        ROUTING,
        "ruleset-update-all",
        "agent/ruleset/updateAll",
    )
    .modifies(),
    Operation::new("rule list", ROUTING, "list", "agent/routing/get")
        .optional(&["profile", "offset", "limit"]),
    Operation::new("rule add", ROUTING, "add", "agent/routing/ruleSave")
        .flags(&["matchType", "value", "outbound"])
        .optional(&["name"])
        .modifies(),
    Operation::new("rule remove", ROUTING, "remove", "agent/routing/ruleDelete")
        .args(&["id"])
        .modifies(),
    Operation::new("rule toggle", ROUTING, "toggle", "agent/routing/ruleToggle")
        .args(&["id", "enabled"])
        .modifies(),
    Operation::new("rule move", ROUTING, "move", "agent/routing/ruleMove")
        .args(&["id", "position"])
        .modifies(),
    Operation::new("app-proxy list", APP, "list", "agent/appProxy/list"),
    Operation::new(
        "app-proxy installed",
        APP,
        "installed",
        "agent/appProxy/installed",
    )
    .args(&["keyword"])
    .optional(&["offset", "limit"]),
    Operation::new(
        "app-proxy mode-set",
        APP,
        "mode-set",
        "agent/appProxy/update",
    )
    .args(&["mode"])
    .modifies(),
    Operation::new("app-proxy add", APP, "add", "agent/appProxy/update")
        .args(&["app"])
        .optional(&["mode"])
        .modifies(),
    Operation::new("app-proxy remove", APP, "remove", "agent/appProxy/update")
        .args(&["app"])
        .optional(&["mode"])
        .modifies(),
    Operation::new("settings get", SETTINGS, "get", "agent/settings/get"),
    Operation::new("settings set", SETTINGS, "set", "agent/settings/update")
        .args(&["settings"])
        .modifies(),
    Operation::new("diag logs", DIAG, "logs", "agent/diag/logs").optional(&["level", "limit"]),
    Operation::new(
        "diag connections",
        DIAG,
        "connections",
        "agent/diag/connections",
    )
    .optional(&["limit"]),
    Operation::new(
        "diag recent",
        DIAG,
        "recent-connections",
        "agent/diag/recent",
    )
    .optional(&["limit", "failuresOnly"]),
    Operation::new("diag dns", DIAG, "dns-lookup", "agent/diag/dns")
        .args(&["domain"])
        .optional(&["server"]),
    Operation::new("diag udp", DIAG, "udp-test", "agent/diag/udp").optional(&["outbound"]),
    Operation::new(
        "diag close-conn",
        DIAG,
        "close-conn",
        "agent/diag/closeConnection",
    )
    .args(&["id"])
    .modifies(),
    Operation::new("diag egress", DIAG, "egress", "agent/diag/egress").optional(&["outbound"]),
    Operation::new("diag traffic", DIAG, "traffic", "agent/diag/traffic"),
    Operation::new(
        "tailscale status",
        TAILSCALE,
        "status",
        "agent/tailscale/status",
    ),
    Operation::new("tailscale ping", TAILSCALE, "ping", "agent/tailscale/ping").args(&["peer"]),
    Operation::new(
        "tailscale exit-node-set",
        TAILSCALE,
        "exit-node-set",
        "agent/tailscale/exitNodeSet",
    )
    .args(&["id"])
    .modifies(),
    Operation::new("rollback list", ROLLBACK, "list", "agent/rollback/list").optional(&["limit"]),
    Operation::new("rollback apply", ROLLBACK, "apply", "agent/rollback/apply")
        .args(&["snapshotId"])
        .modifies(),
    Operation::new("audit", ROLLBACK, "audit", "agent/audit/list").optional(&["limit"]),
];

const SETTINGS_TYPES: &[(&str, Names)] = &[
    ("integer", &["mixedPort", "tunMtu", "urlTestConcurrency"]),
    (
        "boolean",
        &[
            "systemProxyEnabled",
            "tunEnabled",
            "winBridgeEnabled",
            "allowLan",
            "strictRoute",
            "sniffEnabled",
            "resolveDestination",
            "bypassLan",
            "bypassLanInCore",
            "enableDnsRouting",
            "enableFakeDns",
            "perAppEnabled",
            "policyGroupsEnabled",
            "tailscaleAcceptRoutes",
            "tailscaleExitNodeAllowLanAccess",
        ],
    ),
    (
        "string",
        &[
            "ipv6Mode",
            "tunStack",
            "ruleSetSource",
            "remoteDns",
            "directDns",
            "remoteDnsStrategy",
            "directDnsStrategy",
            "serverDomainStrategy",
            "tailscaleDetourMode",
            "localDnsDomainSuffixes",
            "bypassLanCidrs",
        ],
    ),
];

fn setting_type(key: &str) -> Result<&'static str> {
    SETTINGS_TYPES
        .iter()
        .find(|(_, names)| names.contains(&key))
        .map(|(ty, _)| *ty)
        .ok_or(Error::Forbidden)
}

fn choices(tool: &str, k: &str) -> Option<Names> {
    match k {
        "importMode" => Some(&["NODES_ONLY", "FULL_CONFIG"]),
        "format" => Some(&["source", "binary"]),
        "type" => Some(&["selector", "urltest", "fallback"]),
        "period" => Some(&["day", "week", "month"]),
        "tab" => Some(&["summary", "apps", "domains", "nodes"]),
        "method" => Some(&["GET", "HEAD"]),
        "protocol" => Some(&["tcp", "udp"]),
        "mode" if tool == APP => Some(&["transparent", "tun"]),
        "mode" => Some(&["rule", "global", "direct", "RULE", "GLOBAL", "DIRECT"]),
        "matchType" => Some(&[
            "domain",
            "domain-suffix",
            "domain-keyword",
            "cidr",
            "port",
            "process",
            "process-path",
            "network",
            "rule-set",
        ]),
        _ => None,
    }
}

fn property(tool: &str, k: &str) -> Value {
    if let Some(values) = choices(tool, k) {
        return json!({"type":"string","enum":values});
    }
    match k {
        "settings" => {
            let mut props = json!({});
            for (ty, names) in SETTINGS_TYPES {
                for key in *names {
                    props[*key] = json!({"type":ty});
                }
            }
            json!({"type":"object","minProperties":1,"additionalProperties":false,"properties":props})
        }
        "port" => json!({"type":"integer","minimum":1,"maximum":65535}),
        "groupId" => {
            json!({"type":"integer","minimum":1,"maximum":MAX_SAFE_INTEGER,"description":"Use the numeric ID from group-list."})
        }
        "offset" | "position" => json!({"type":"integer","minimum":0,"maximum":i32::MAX}),
        "server" => {
            json!({"type":"string","minLength":1,"description":"DNS server: auto, direct, remote, local, physical, or tailscale."})
        }
        "limit" => json!({"type":"integer","minimum":1,"maximum":200}),
        "hops" | "sourceGroupIds" | "memberRefs" | "prependRules" | "appendRules"
        | "appendNodeGroups" => {
            json!({"type":"array","maxItems":256,"items":{"type":match k {"sourceGroupIds"=>"integer","appendNodeGroups"=>"object",_=>"string"}}})
        }
        "hosts" => {
            json!({"type":"object","additionalProperties":{"type":"array","items":{"type":"string"}}})
        }
        "detour" | "includeRegex" | "excludeRegex" | "directDns" | "remoteDns"
        | "jsonMergePatch" | "profile" => json!({"type":"string"}),
        "originGroupId" | "intervalHours" | "urlTestIntervalSec" => {
            json!({"type":"integer","minimum":0})
        }
        "autoUpdate" | "includeAllNodes" | "hidden" | "replace" | "enabled" | "failuresOnly" => {
            json!({"type":"boolean"})
        }
        "dryRun" => {
            json!({"type":"boolean","description":"Validate only. Do not apply the change."})
        }
        _ => json!({"type":"string","minLength":1}),
    }
}

pub fn resolve(words: &[String]) -> Result<(&'static Operation, &[String])> {
    for op in OPERATIONS {
        let count = op.command.split_whitespace().count();
        if words
            .iter()
            .take(count)
            .map(String::as_str)
            .eq(op.command.split_whitespace())
        {
            return Ok((op, &words[count..]));
        }
    }
    Err(Error::Args)
}

const LOCAL: &[&str] = &[
    "schema [--brief | <command>]",
    "mcp",
    "skill print",
    "skill install <claude|codex|cursor|opencode|generic> [--dry-run]",
];
const GLOBAL: &str = "--json --data-dir <path> --quiet --dry-run --help --version";

pub fn help() -> String {
    let commands = OPERATIONS
        .iter()
        .map(Operation::usage)
        .chain(LOCAL.iter().map(|s| s.to_string()))
        .collect::<Vec<_>>()
        .join("\n  ");
    format!("hacbox-cli [options] <command>\n{GLOBAL}\n\n  {commands}")
}

pub fn schema(args: &[String]) -> Result<Value> {
    let query = args.join(" ");
    let brief = query == "--brief";
    let mut commands = Vec::new();
    for op in OPERATIONS {
        if brief {
            commands.push(json!(op.command));
        } else if query.is_empty()
            || op.command == query
            || op.command.starts_with(&format!("{query} "))
        {
            commands.push(json!({"command":op.command,"usage":op.usage(),"write":op.write,"inputSchema":op.schema()}));
        }
    }
    let local: Vec<_> = LOCAL
        .iter()
        .filter(|s| {
            query.is_empty() || brief || **s == query || s.starts_with(&format!("{query} "))
        })
        .collect();
    if commands.is_empty() && local.is_empty() {
        return Err(Error::Args);
    }
    Ok(json!({"version":crate::VERSION,"globalOptions":GLOBAL,"commands":commands,"local":local}))
}

fn tool_schema(tool: &str, description: &str) -> Value {
    let mut actions = Vec::new();
    // Keep tool registration compatible with hosts that only accept flat
    // schemas. Operation::validate enforces the exact fields for each action.
    let mut signatures = Vec::new();
    let mut properties = Map::new();
    for op in OPERATIONS.iter().filter(|op| op.tool == tool) {
        actions.push(op.action);
        let mut fields = Vec::new();
        for key in op.fields() {
            properties.entry(key).or_insert_with(|| property(tool, key));
            fields.push(if op.required().any(|k| k == key) {
                key.to_string()
            } else {
                format!("[{key}]")
            });
        }
        signatures.push(format!("{}({})", op.action, fields.join(", ")));
    }
    let usage = format!(
        "Use only the fields listed for the action. Brackets mark optional fields. {}",
        signatures.join(", ")
    );
    properties.insert(
        "action".into(),
        json!({"type":"string", "enum": actions, "description": usage}),
    );
    let required: Names = if tool == STATUS { &[] } else { &["action"] };
    json!({
        "name": tool,
        "description": description,
        "inputSchema":{
            "type":"object",
            "properties": properties,
            "required": required,
            "additionalProperties": false
        }
    })
}

pub fn tools() -> Value {
    let tools: Vec<_> = TOOLS
        .iter()
        .map(|&(name, description)| tool_schema(name, description))
        .collect();
    json!({"tools":tools})
}
