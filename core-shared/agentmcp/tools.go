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
	{"hacbox_nodes", "Manage nodes, chains, groups, policies and subscriptions. Imports, group changes and refresh require Admin. Use node:<id> or pg:<tag> for hops.", []action{
		{"subscription-add", "subscription/add", "name url importMode", "userAgent autoUpdate intervalHours"},
		{"import-text", "subscription/importText", "text", "groupId groupName"},
		{"group-create", "groups/create", "name", ""},
		{"group-delete", "groups/delete", "groupId", ""},
		{"node-delete", "nodes/delete", "id", ""},
		{"remove-failed", "nodes/removeFailed", "groupId", ""},
		{"deduplicate", "nodes/deduplicate", "groupId", ""},
		{"chain-save", "nodes/chainSave", "name groupId hops", "id"},
		{"detour-set", "nodes/detourSet", "id detour", ""},
		{"policy-save", "policy/save", "tag", "id type includeAllNodes sourceGroupIds memberRefs includeRegex excludeRegex urlTestIntervalSec hidden originGroupId"},
		{"policy-delete", "policy/delete", "id", ""},
		{"list", "nodes/list", "", "group search offset limit"}, {"group-list", "groups/list", "", "offset limit"}, {"policy-list", "policy/list", "", "offset limit"},
		{"select", "nodes/select", "id", ""}, {"test", "nodes/test", "", "id group"}, {"policy-select", "policy/select", "group target", ""}, {"policy-test", "policy/test", "group", ""},
		{"subscription-refresh", "subscription/refresh", "groupId", ""}, {"subscription-refresh-all", "subscription/refreshAll", "", ""},
	}},
	{"hacbox_routing", "Static explain by host or ip. Add requires matchType, value and outbound. Toggle by id + enabled. Move by id + position. Ruleset list (read) and updates (admin).", []action{
		{"rule-edit", "routing/ruleEdit", "id", "name matchType value outbound enabled"},
		{"profile-create", "routing/profileCreate", "name", "defaultOutbound"},
		{"profile-delete", "routing/profileDelete", "profile", ""},
		{"profile-bind", "routing/profileBind", "groupId profile", ""},
		{"ruleset-add", "ruleset/add", "tag name url format", ""},
		{"ruleset-delete", "ruleset/delete", "tag", ""},
		{"list", "routing/get", "", "profile offset limit"}, {"explain", "route/explain", "", "host ip port protocol process"}, {"profile-select", "routing/profileSelect", "profile", ""},
		{"add", "routing/ruleSave", "matchType value outbound", "name"}, {"remove", "routing/ruleDelete", "id", ""}, {"toggle", "routing/ruleToggle", "id enabled", ""}, {"move", "routing/ruleMove", "id position", ""},
		{"ruleset-list", "ruleset/list", "", "offset limit"}, {"ruleset-update", "ruleset/update", "tag", ""}, {"ruleset-update-all", "ruleset/updateAll", "", ""},
	}},
	{"hacbox_proxy_control", "Core lifecycle (start on desktop only) and mode (RULE, GLOBAL, DIRECT).", []action{
		{"start", "core/start", "", ""}, {"stop", "core/stop", "", ""}, {"reload", "core/reload", "", ""}, {"reset-network", "core/resetNetwork", "", ""}, {"mode-get", "mode/get", "", ""}, {"mode-set", "mode/set", "mode", ""},
	}},
	{"hacbox_app_proxy", "Search installed apps by keyword. Add/remove by app. Mode depends on platform.", []action{
		{"list", "appProxy/list", "", ""}, {"installed", "appProxy/installed", "keyword", "offset limit"}, {"add", "appProxy/update", "app", "mode"}, {"remove", "appProxy/update", "app", "mode"}, {"mode-set", "appProxy/update", "mode", ""},
	}},
	{"hacbox_diagnostics", "Test DNS, UDP or public HTTP. Egress and HTTP accept direct, node:<id> or pg:<tag>. Traffic history returns up to 50 rows.", []action{
		{"logs", "diag/logs", "", "level limit"}, {"connections", "diag/connections", "", "limit"}, {"recent-connections", "diag/recent", "", "limit failuresOnly"},
		{"dns-lookup", "diag/dns", "domain", "server"}, {"udp-test", "diag/udp", "", "outbound"}, {"http-probe", "diag/httpProbe", "url", "outbound method"},
		{"traffic-stats", "diag/trafficStats", "period", "tab limit"},
		{"close-all-conns", "diag/closeAll", "", ""},
		{"egress", "diag/egress", "", "outbound"}, {"traffic", "diag/traffic", "", ""}, {"close-conn", "diag/closeConnection", "id", ""},
	}},
	{"hacbox_tailscale", "Peer status and disco ping by peer IP. Set exit node by stable id or none.", []action{
		{"status", "tailscale/status", "", ""}, {"ping", "tailscale/ping", "peer", ""}, {"exit-node-set", "tailscale/exitNodeSet", "id", ""},
	}},
	{"hacbox_override", "Safe override view, RULE preview and patch. replace resets ordinary fields. jsonMergePatch requires admin.", []action{
		{"get", "override/get", "", ""},
		{"preview", "override/preview", "", ""},
		{"set", "override/set", "", "enabled prependRules appendRules hosts appendNodeGroups directDns remoteDns jsonMergePatch replace"},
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
	case "port":
		return object{"type": "integer", "minimum": 1, "maximum": 65535}
	case "offset", "groupId", "position", "originGroupId", "urlTestIntervalSec", "intervalHours":
		return object{"type": "integer", "minimum": 0}
	case "method":
		return object{"type": "string", "enum": []string{"HEAD", "GET"}}
	case "period":
		return object{"type": "string", "enum": []string{"day", "week", "month"}}
	case "tab":
		return object{"type": "string", "enum": []string{"summary", "apps", "domains", "nodes"}}
	case "importMode":
		return object{"type": "string", "enum": []string{"NODES_ONLY", "FULL_CONFIG"}}
	case "type":
		return object{"type": "string", "enum": []string{"selector", "urltest", "fallback"}}
	case "format":
		return object{"type": "string", "enum": []string{"source", "binary"}}
	case "server":
		return object{"type": "string", "description": "DNS server: auto, direct, remote, local, physical, or tailscale."}
	case "settings":
		return object{"type": "object", "minProperties": 1}
	case "dryRun":
		return object{"type": "boolean", "description": "Validate without changing state."}
	case "hops", "memberRefs", "prependRules", "appendRules":
		return object{"type": "array", "items": object{"type": "string"}, "maxItems": 256}
	case "sourceGroupIds":
		return object{"type": "array", "items": object{"type": "integer"}, "maxItems": 256}
	case "appendNodeGroups":
		return object{"type": "array", "items": object{"type": "object", "properties": object{"targetGroupTag": property("tag"), "memberRefs": property("memberRefs")}, "required": []string{"targetGroupTag", "memberRefs"}, "additionalProperties": false}}
	case "hosts":
		return object{"type": "object", "additionalProperties": property("memberRefs")}
	case "enabled", "failuresOnly", "includeAllNodes", "autoUpdate", "hidden", "replace":
		return object{"type": "boolean"}
	default:
		return object{"type": "string"}
	}
}

func catalog() []object {
	result := make([]object, 0, len(tools))
	for _, t := range tools {
		var names, signatures []string
		props := object{}
		for _, a := range t.actions {
			names = append(names, a.name)
			signatures = append(signatures, a.name+"("+strings.TrimSpace(a.required+func() string {
				if a.optional != "" {
					return " [" + a.optional + "]"
				}
				return ""
			}())+")")
			for _, k := range strings.Fields(a.required + " " + a.optional) {
				props[k] = property(k)
			}
			if Required("agent/"+a.method) > Read {
				props["dryRun"] = property("dryRun")
			}
		}
		props["action"] = object{"type": "string", "enum": names, "description": strings.Join(signatures, ", ")}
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
					if o, ok := v.(object); !ok || k != "hosts" && len(o) == 0 {
						return "", false
					}
				case "array":
					items, ok := v.([]json.RawMessage)
					if !ok || len(items) > 256 {
						return "", false
					}
					for _, item := range items {
						switch k {
						case "sourceGroupIds":
							var n int64
							if json.Unmarshal(item, &n) != nil || n == 0 || n < -1 {
								return "", false
							}
						case "appendNodeGroups":
							var g struct {
								TargetGroupTag string
								MemberRefs     []string
							}
							if json.Unmarshal(item, &g) != nil || g.TargetGroupTag == "" || g.MemberRefs == nil {
								return "", false
							}
						default:
							var s string
							if json.Unmarshal(item, &s) != nil || s == "" || len(s) > 4096 {
								return "", false
							}
						}
					}
				case "integer":
					n, ok := v.(json.Number)
					i, e := n.Int64()
					if !ok || e != nil || i < 0 || k == "intervalHours" && (i < 1 || i > 720) || k == "urlTestIntervalSec" && i < 1 || i > 9007199254740991 || k == "groupId" && i == 0 || k == "limit" && act == "traffic-stats" && i > 50 || k == "limit" && (i < 1 || i > 200) || k == "port" && (i < 1 || i > 65535) {
						return "", false
					}
				case "boolean":
					if _, ok := v.(bool); !ok {
						return "", false
					}
				default:
					maxLen := 4096
					if k == "text" || k == "jsonMergePatch" {
						maxLen = maxBody
					}
					allowEmpty := strings.Contains(" detour profile includeRegex excludeRegex jsonMergePatch directDns remoteDns ", " "+k+" ")
					if s, ok := v.(string); !ok || len(s) > maxLen || !allowEmpty && strings.TrimSpace(s) == "" {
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
