package agentmcp

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"regexp"
	"strings"
	"sync"
	"time"
)

type Config struct {
	Local             bool   `json:"local"`
	Tailnet           bool   `json:"tailnet"`
	Funnel            bool   `json:"funnel"`
	LocalPort         int    `json:"localPort"`
	TailnetPort       int    `json:"tailnetPort"`
	FunnelPort        int    `json:"funnelPort"`
	Permission        string `json:"permission"`
	WriteLeaseUntilMs int64  `json:"writeLeaseUntilMs"`
	WriteLeaseLevel   string `json:"writeLeaseLevel"`
	AllowRemoteStop   bool   `json:"allowRemoteStop"`
	NotifyOnWrite     bool   `json:"notifyOnWrite"`
	Android           bool   `json:"-"`
}

type Secrets struct {
	BearerToken    string `json:"bearerToken"`
	FunnelPathSlug string `json:"funnelPathSlug"`
}

func NewSecrets() (Secrets, error) {
	var raw [48]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return Secrets{}, err
	}
	return Secrets{"hb_mcp_" + hex.EncodeToString(raw[:32]), hex.EncodeToString(raw[32:])}, nil
}

func (s Secrets) Valid() bool {
	if len(s.BearerToken) != 71 || !strings.HasPrefix(s.BearerToken, "hb_mcp_") || len(s.FunnelPathSlug) != 32 {
		return false
	}
	_, e := hex.DecodeString(s.BearerToken[7:] + s.FunnelPathSlug)
	return e == nil
}

func (c Config) Enabled() bool { return c.Local || c.Tailnet || c.Funnel }

func (c *Config) defaults() {
	if c.LocalPort == 0 {
		c.LocalPort = 19890
	}
	if c.TailnetPort == 0 {
		c.TailnetPort = 443
	}
	if c.FunnelPort == 0 {
		c.FunnelPort = 8443
	}
	if c.Permission == "" {
		c.Permission = "readonly"
	}
}

func httpsPort(port int) bool { return port == 443 || port == 8443 || port == 10000 }

var ErrInvalid = errors.New("invalid remote configuration")

func (c Config) Validate(mixed, controller int) error {
	c.defaults()
	if c.Local && (c.LocalPort < 1 || c.LocalPort > 65535 || c.LocalPort == mixed || c.LocalPort == controller) ||
		c.Tailnet && !httpsPort(c.TailnetPort) || c.Funnel && !httpsPort(c.FunnelPort) || c.Tailnet && c.Funnel && c.FunnelPort == c.TailnetPort ||
		(c.Permission != "readonly" && c.Permission != "control" && c.Permission != "admin") ||
		(c.WriteLeaseLevel != "" && c.WriteLeaseLevel != "readonly" && c.WriteLeaseLevel != "control" && c.WriteLeaseLevel != "admin") {
		return ErrInvalid
	}
	return nil
}

func (c Config) scope() string {
	if time.Now().UnixMilli() < c.WriteLeaseUntilMs && Level(c.WriteLeaseLevel) > Level(c.Permission) {
		return c.WriteLeaseLevel
	}
	return c.Permission
}

type Call struct {
	Ctx           context.Context
	Method, Scope string
	Params        json.RawMessage
	AfterFlush    func()
	valid         func() bool
}

// Valid must be checked again after waiting for a writer or preparing a candidate.
func (c *Call) Valid() bool { return c.valid != nil && c.valid() }

var normalizeKey = sync.OnceValue(func() *strings.Replacer { return strings.NewReplacer("_", "", "-", "", ".", "") })
var auditID = sync.OnceValue(func() *regexp.Regexp { return regexp.MustCompile("^[0-9]{19}-[0-9a-f]{16}$") })
var connectionID = sync.OnceValue(func() *regexp.Regexp {
	return regexp.MustCompile("^[0-9a-fA-F]{8}-([0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}$")
})

// Hosts project records to public fields first. Guard the remaining labels,
// nested keys and identifiers on both HTTP response paths.
func scrub(v any, secret Secrets) any { return scrubField(v, secret, "") }

func (s Secrets) contains(value string) bool {
	return s.BearerToken != "" && strings.Contains(value, s.BearerToken) || s.FunnelPathSlug != "" && strings.Contains(value, s.FunnelPathSlug)
}

func scrubField(v any, secret Secrets, field string) any {
	switch x := v.(type) {
	case map[string]any:
		for k, item := range x {
			if field == "hosts" {
				if secret.contains(k) || DomainLabel(k) != k {
					delete(x, k)
					continue
				}
			} else {
				key := strings.ToLower(normalizeKey().Replace(k))
				if secret.contains(k) || Label(k) != k || strings.Contains(key, "token") || strings.Contains(key, "password") || strings.Contains(key, "secret") || strings.Contains(key, "privatekey") || strings.Contains(key, "authkey") || strings.Contains(key, "subscriptionurl") || strings.Contains(key, "slug") || key == "url" || key == "uuid" || key == "psk" || key == "authorization" || key == "credentials" || key == "cloudsync" || key == "config" || key == "externalcontroller" || key == "headers" {
					delete(x, k)
					continue
				}
			}
			if id, ok := item.(string); ok && !secret.contains(id) && ((k == "id" || k == "snapshotId") && auditID().MatchString(id) || k == "id" && x["network"] != nil && x["ruleType"] != nil && connectionID().MatchString(id)) {
				continue
			}
			if s, ok := item.(string); ok && k == "tag" && x["sourceType"] != nil {
				if secret.contains(s) {
					x[k] = "[redacted]"
				} else {
					x[k] = RuleSetLabel(s)
				}
				continue
			}
			x[k] = scrubField(item, secret, k)
		}
	case []any:
		for i := range x {
			x[i] = scrubField(x[i], secret, field)
		}
	case string:
		if secret.contains(x) {
			return "[redacted]"
		}
		switch field {
		case "prependRules", "appendRules":
			return ruleLabel(x)
		case "remoteDns", "directDns":
			return RedactDNS(x)
		case "domains", "domainSuffixes":
			return DomainLabel(x)
		case "localDnsDomainSuffixes":
			return DomainListLabel(x)
		case "bypassLanCidrs", "tunInet4Address", "tunInet6Address":
			return CIDRListLabel(x)
		case "ruleSets", "matchedRuleSet":
			return RuleSetLabel(x)
		}
		return Label(x)
	}
	return v
}

const (
	Read    = 1
	Control = 2
	Admin   = 3
)

func Level(permission string) int {
	switch permission {
	case "admin":
		return Admin
	case "control":
		return Control
	default:
		return Read
	}
}

func Required(method string) int {
	switch method {
	case "agent/override/get", "agent/override/preview", "agent/diag/httpProbe", "agent/diag/trafficStats", "agent/mode/get", "agent/appProxy/installed", "agent/diag/recent", "agent/diag/dns", "agent/diag/udp", "agent/tailscale/status", "agent/tailscale/ping", "agent/ping", "agent/status", "agent/nodes/list", "agent/groups/list", "agent/policy/list",
		"agent/routing/get", "agent/route/explain", "agent/ruleset/list", "agent/appProxy/list", "agent/settings/get",
		"agent/diag/logs", "agent/diag/connections", "agent/diag/egress", "agent/diag/traffic", "agent/rollback/list", "agent/audit/list":
		return Read
	case "agent/nodes/delete", "agent/nodes/removeFailed", "agent/nodes/deduplicate", "agent/nodes/chainSave", "agent/nodes/detourSet", "agent/policy/save", "agent/policy/delete", "agent/override/set", "agent/routing/ruleEdit", "agent/routing/profileCreate", "agent/routing/profileDelete", "agent/routing/profileBind", "agent/diag/closeAll", "agent/tailscale/exitNodeSet", "agent/core/start", "agent/core/reload", "agent/core/resetNetwork",
		"agent/mode/set", "agent/nodes/select", "agent/nodes/test", "agent/policy/select", "agent/policy/test",
		"agent/routing/ruleSave", "agent/routing/ruleDelete", "agent/routing/ruleToggle", "agent/routing/ruleMove", "agent/routing/profileSelect", "agent/routing/dryRun",
		"agent/appProxy/update", "agent/settings/update", "agent/diag/closeConnection", "agent/rollback/apply":
		return Control
	case "agent/groups/create", "agent/groups/delete", "agent/ruleset/add", "agent/ruleset/delete", "agent/core/stop", "agent/subscription/add", "agent/subscription/refresh", "agent/subscription/refreshAll", "agent/subscription/importText", "agent/ruleset/update", "agent/ruleset/updateAll":
		return Admin
	}
	return 0
}
