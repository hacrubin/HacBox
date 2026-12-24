package agentmcp

import (
	"encoding/json"
	"strings"
)

type object = map[string]any
type action struct{ name, method, required, optional string }

type tool struct {
	name, description string
	actions           []action
}

var tools = []tool{
	{"hacbox_status", "Core, VPN, mode, selected node, memory and remote transports.", []action{{"status", "status", "", ""}}},
	{"hacbox_nodes", "Nodes, groups and policies. Select by id or group + target. Refresh by groupId (admin).", []action{
		{"list", "nodes/list", "", "group search"}, {"group-list", "groups/list", "", ""}, {"policy-list", "policy/list", "", ""},
		{"select", "nodes/select", "id", ""}, {"test", "nodes/test", "", "id group"}, {"policy-select", "policy/select", "group target", ""}, {"policy-test", "policy/test", "group", ""},
		{"subscription-refresh", "subscription/refresh", "groupId", ""}, {"subscription-refresh-all", "subscription/refreshAll", "", ""},
	}},
	{"hacbox_routing", "Static explain by host or ip. Add requires matchType, value and outbound. Toggle by id + enabled. Move by id + position. Ruleset list (read) and updates (admin).", []action{
		{"list", "routing/get", "", "profile"}, {"explain", "route/explain", "", "host ip port protocol process"}, {"profile-select", "routing/profileSelect", "profile", ""},
		{"add", "routing/ruleSave", "matchType value outbound", "name"}, {"remove", "routing/ruleDelete", "id", ""}, {"toggle", "routing/ruleToggle", "id enabled", ""}, {"move", "routing/ruleMove", "id position", ""},
		{"ruleset-list", "ruleset/list", "", ""}, {"ruleset-update", "ruleset/update", "tag", ""}, {"ruleset-update-all", "ruleset/updateAll", "", ""},
	}},
	{"hacbox_proxy_control", "Core lifecycle (start on desktop only) and mode (RULE, GLOBAL, DIRECT).", []action{
		{"start", "core/start", "", ""}, {"stop", "core/stop", "", ""}, {"reload", "core/reload", "", ""}, {"reset-network", "core/resetNetwork", "", ""}, {"mode-get", "mode/get", "", ""}, {"mode-set", "mode/set", "mode", ""},
	}},
	{"hacbox_app_proxy", "Search installed apps by keyword. Add/remove by app. Mode depends on platform.", []action{
		{"list", "appProxy/list", "", ""}, {"installed", "appProxy/installed", "keyword", "offset limit"}, {"add", "appProxy/update", "app", "mode"}, {"remove", "appProxy/update", "app", "mode"}, {"mode-set", "appProxy/update", "mode", ""},
	}},
	{"hacbox_diagnostics", "Redacted diagnostics. DNS by domain and optional server (auto/direct/remote/local/physical/tailscale), UDP via optional outbound. Close a connection by id.", []action{
		{"logs", "diag/logs", "", "level limit"}, {"connections", "diag/connections", "", "limit"}, {"recent-connections", "diag/recent", "", "limit failuresOnly"},
		{"dns-lookup", "diag/dns", "domain", "server"}, {"udp-test", "diag/udp", "", "outbound"}, {"egress", "diag/egress", "", ""}, {"traffic", "diag/traffic", "", ""}, {"close-conn", "diag/closeConnection", "id", ""},
	}},
	{"hacbox_tailscale", "Peer status and disco ping by peer IP. Set exit node by stable id or none.", []action{
		{"status", "tailscale/status", "", ""}, {"ping", "tailscale/ping", "peer", ""}, {"exit-node-set", "tailscale/exitNodeSet", "id", ""},
	}},
	{"hacbox_settings", "Read safe network settings or set an allowlisted settings object.", []action{
		{"get", "settings/get", "", ""}, {"set", "settings/update", "settings", ""},
	}},
	{"hacbox_rollback", "Audit and snapshots. Apply by snapshotId or omit to restore latest.", []action{
		{"audit", "audit/list", "", "limit"}, {"list", "rollback/list", "", "limit"}, {"apply", "rollback/apply", "", "snapshotId"},
	}},
}

var resources = []struct{ uri, name, method string }{
	{"hacbox://status", "Status", "agent/status"}, {"hacbox://routing", "Routing", "agent/routing/get"}, {"hacbox://recent-failures", "Recent failures", "agent/diag/recent"},
}

func property(k string) object {
	switch k {
	case "limit":
		return object{"type": "integer", "minimum": 1, "maximum": 200}
	case "offset", "groupId", "port", "position":
		return object{"type": "integer", "minimum": 0}
	case "server":
		return object{"type": "string", "description": "DNS server: auto, direct, remote, local, physical, or tailscale."}
	case "settings":
		return object{"type": "object", "minProperties": 1}
	case "dryRun":
		return object{"type": "boolean", "description": "Validate without changing state."}
	case "enabled", "failuresOnly":
		return object{"type": "boolean"}
	default:
		return object{"type": "string"}
	}
}

func catalog() []object {
	result := make([]object, 0, len(tools))
	for _, t := range tools {
		var names []string
		props := object{}
		for _, a := range t.actions {
			names = append(names, a.name)
			for _, k := range strings.Fields(a.required + " " + a.optional) {
				props[k] = property(k)
			}
			if Required("agent/"+a.method) > Read {
				props["dryRun"] = property("dryRun")
			}
		}
		props["action"] = object{"type": "string", "enum": names}
		req := []string{"action"}
		if t.name == "hacbox_status" {
			req = []string{}
		}
		result = append(result, object{"name": t.name, "description": t.description, "inputSchema": object{"type": "object", "properties": props, "required": req, "additionalProperties": false}})
	}
	return result
}

func resolve(name string, args object) (string, bool) {
	act, _ := args["action"].(string)
	if name == "hacbox_status" && args["action"] == nil {
		act = "status"
	}
	for _, t := range tools {
		if name != t.name {
			continue
		}
		for _, a := range t.actions {
			if act != a.name {
				continue
			}
			method := "agent/" + a.method
			delete(args, "action")
			for _, key := range strings.Fields(a.required) {
				if args[key] == nil {
					return "", false
				}
			}
			for k, v := range args {
				if k == "dryRun" && Required(method) > Read {
					if _, ok := v.(bool); !ok {
						return "", false
					}
					continue
				}
				if !strings.Contains(" "+a.required+" "+a.optional+" ", " "+k+" ") {
					return "", false
				}
				switch property(k)["type"] {
				case "object":
					if o, ok := v.(object); !ok || len(o) == 0 {
						return "", false
					}
				case "integer":
					n, ok := v.(json.Number)
					i, e := n.Int64()
					if !ok || e != nil || i < 0 || k == "limit" && (i < 1 || i > 200) || k == "port" && i > 65535 {
						return "", false
					}
				case "boolean":
					if _, ok := v.(bool); !ok {
						return "", false
					}
				default:
					if s, ok := v.(string); !ok || len(s) > 4096 || strings.TrimSpace(s) == "" {
						return "", false
					}
				}
			}
			if method == "agent/appProxy/update" {
				args["action"] = act
			}
			return method, true
		}
	}
	return "", false
}
