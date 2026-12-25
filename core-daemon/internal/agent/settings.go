package agent

import (
	"encoding/json"
	"errors"
	"net/netip"
	"slices"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/agentmcp"
)

var (
	ErrDenied       = errors.New("permission denied")
	ErrInvalid      = errors.New("invalid parameters")
	ErrConfig       = errors.New("candidate configuration rejected")
	ErrAmbiguous    = errors.New("ambiguous name, use an ID")
	ErrPortConflict = errors.New("mixed port conflicts with an enabled controller")
)

func AllowedSetting(key string) bool {
	switch key {
	case "localDnsDomainSuffixes", "bypassLanCidrs", "mixedPort", "tunMtu", "urlTestConcurrency", "systemProxyEnabled", "tunEnabled", "winBridgeEnabled", "allowLan", "strictRoute", "sniffEnabled", "resolveDestination", "bypassLan", "bypassLanInCore", "enableDnsRouting", "enableFakeDns", "perAppEnabled", "policyGroupsEnabled", "ipv6Mode", "tunStack", "ruleSetSource", "remoteDns", "directDns", "remoteDnsStrategy", "directDnsStrategy", "serverDomainStrategy", "tailscaleDetourMode", "tailscaleAcceptRoutes", "tailscaleExitNodeAllowLanAccess":
		return true
	}
	return false
}

func PatchSettings(current model.AppSettings, patch map[string]json.RawMessage) (model.AppSettings, error) {
	if len(patch) == 0 {
		return current, ErrInvalid
	}
	flat := make(map[string]json.RawMessage, len(patch))
	for key, v := range patch {
		if !AllowedSetting(key) {
			return current, ErrDenied
		}
		if string(v) == "null" {
			return current, ErrConfig
		}
		switch key {
		case "tailscaleDetourMode", "tailscaleAcceptRoutes", "tailscaleExitNodeAllowLanAccess":
		default:
			flat[key] = v
		}
	}
	next := current
	if len(flat) > 0 {
		b, err := json.Marshal(flat)
		if err != nil || json.Unmarshal(b, &next) != nil {
			return current, ErrConfig
		}
	}
	if _, ok := patch["localDnsDomainSuffixes"]; ok {
		v := agentmcp.DomainListLabel(next.LocalDnsDomainSuffixes)
		if v == "[redacted]" {
			return current, ErrConfig
		}
		parts := []string{}
		for _, part := range strings.Split(v, ", ") {
			if part != "" {
				parts = append(parts, strings.ToLower(strings.Trim(part, ".")))
			}
		}
		next.LocalDnsDomainSuffixes = strings.Join(parts, ", ")
	}
	if _, ok := patch["bypassLanCidrs"]; ok {
		v := agentmcp.CIDRListLabel(next.BypassLanCidrs)
		parts := []string{}
		for _, part := range strings.Split(v, ", ") {
			if part == "" {
				continue
			}
			p, err := netip.ParsePrefix(part)
			if err != nil || p.Bits() == 0 || p.Addr().Is4In6() {
				return current, ErrConfig
			}
			parts = append(parts, p.Masked().String())
		}
		next.BypassLanCidrs = strings.Join(parts, ", ")
	}
	if raw, ok := patch["tailscaleDetourMode"]; ok {
		var mode string
		if json.Unmarshal(raw, &mode) != nil {
			return current, ErrConfig
		}
		mode = strings.ToUpper(strings.TrimSpace(mode))
		if mode != "DIRECT" && mode != "PROXY" {
			return current, ErrConfig
		}
		next.Tailscale.DetourMode = mode
	}
	if raw, ok := patch["tailscaleAcceptRoutes"]; ok {
		var flag bool
		if json.Unmarshal(raw, &flag) != nil {
			return current, ErrConfig
		}
		next.Tailscale.AcceptRoutes = flag
	}
	if raw, ok := patch["tailscaleExitNodeAllowLanAccess"]; ok {
		var flag bool
		if json.Unmarshal(raw, &flag) != nil {
			return current, ErrConfig
		}
		next.Tailscale.ExitNodeAllowLanAccess = flag
	}
	if next.TunEnabled && next.WinBridgeEnabled {
		if patch["tunEnabled"] != nil && patch["winBridgeEnabled"] != nil {
			return current, ErrConfig
		}
		if patch["tunEnabled"] != nil {
			next.WinBridgeEnabled = false
		} else {
			next.TunEnabled = false
		}
	}
	if next.MixedPort < 1024 || next.MixedPort > 65535 || next.TunMtu < 1280 || next.TunMtu > 9000 || next.UrlTestConcurrency < 1 || next.UrlTestConcurrency > 64 {
		return current, ErrConfig
	}
	controller := next.ExternalController
	if (controller.Enabled && controller.Port == next.MixedPort) || (controller.Native.Enabled && controller.Native.Port == next.MixedPort) {
		return current, ErrPortConflict
	}
	if controller.Validate(next.MixedPort) != nil {
		return current, ErrConfig
	}
	if patch["ipv6Mode"] != nil && !slices.Contains([]string{"DISABLE", "ENABLE", "PREFER", "ONLY"}, next.Ipv6Mode) {
		return current, ErrConfig
	}
	if patch["tunStack"] != nil && !slices.Contains([]string{"system", "gvisor", "mixed"}, next.TunStack) {
		return current, ErrConfig
	}
	if patch["ruleSetSource"] != nil && !slices.Contains([]string{"JSDELIVR_FIRST", "GITHUB_FIRST"}, next.RuleSetSource) {
		return current, ErrConfig
	}
	for k, v := range map[string]string{"remoteDns": next.RemoteDns, "directDns": next.DirectDns} {
		if patch[k] != nil {
			trimmed := strings.TrimSpace(v)
			if trimmed == "" || agentmcp.RedactDNS(trimmed) != trimmed {
				return current, ErrConfig
			}
			if k == "remoteDns" {
				next.RemoteDns = trimmed
			} else {
				next.DirectDns = trimmed
			}
		}
	}
	for k, v := range map[string]string{"remoteDnsStrategy": next.RemoteDnsStrategy, "directDnsStrategy": next.DirectDnsStrategy, "serverDomainStrategy": next.ServerDomainStrategy} {
		if patch[k] != nil && !slices.Contains([]string{"AUTO", "PREFER_IPV4", "PREFER_IPV6", "IPV4_ONLY", "IPV6_ONLY"}, v) {
			return current, ErrConfig
		}
	}
	return next, nil
}
