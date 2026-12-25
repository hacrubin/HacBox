package agentmcp

import (
	"bytes"
	"encoding/json"
	"net/netip"
	"regexp"
	"slices"
	"strings"

	"github.com/hacrubin/hacbox/core-shared/override"
	parser "github.com/hacrubin/hacbox/core-shared/subscription"
)

var sensitiveRule = regexp.MustCompile(`(?i)\bbearer\s+|tskey-|hb_mcp_|(?:^|[\s,;:{\["'^])(?:auth(?:orization|key)|password|private[-_ ]?key|psk|uuid|secret|token)\s*[:=]|://|[a-z]:[\\/]|\\\\|(?:^|[,\s])/`)

// Regex syntax is allowed only inside a parsed matcher. Never project a raw
// JSON rule, a path, or a credential disguised as a target or matcher.
func ruleLabel(line string) string {
	const hidden = "[redacted]"
	line = strings.TrimSpace(line)
	if len(line) > 4096 || strings.HasPrefix(line, "{") || sensitiveRule.MatchString(line) {
		return hidden
	}
	atom, ok := parser.ParseMihomoRuleLine(line)
	if !ok || strings.HasPrefix(atom.Kind, "PROCESS-PATH") || Label(atom.Outbound) != atom.Outbound {
		return hidden
	}
	switch atom.Kind {
	case "DOMAIN-REGEX", "PACKAGE-NAME-REGEX", "PROCESS-NAME-REGEX":
		if strings.Contains(line, "/") || strings.ContainsAny(atom.Outbound, "/\\") {
			return hidden
		}
		check := strings.NewReplacer("\\", " ", "?", " ", "=", " ").Replace(line)
		if unsafeLabel().MatchString(check) || emailOrUserInfo().MatchString(check) {
			return hidden
		}
		for _, tok := range longToken().FindAllString(check, -1) {
			if opaqueToken(tok, false) {
				return hidden
			}
		}
		return line
	}
	if strings.ContainsAny(line, "{}") {
		return hidden
	}
	return Label(line)
}

// Only project recognized fields. In particular raw rules and merge patches
// may carry arbitrary dialer credentials, even inside nested objects.
func OverrideView(raw string) (map[string]any, error) {
	var c override.Config
	if strings.TrimSpace(raw) != "" && json.Unmarshal([]byte(raw), &c) != nil {
		return nil, ErrInvalid
	}
	rules := func(lines []string) []string {
		out := []string{}
		for _, line := range lines {
			out = append(out, ruleLabel(line))
		}
		return out
	}
	groups := []override.GroupNodeAppend{}
	for _, g := range c.AppendNodeGroups {
		g.TargetGroupTag = Label(g.TargetGroupTag)
		for i, ref := range g.MemberRefs {
			g.MemberRefs[i] = Label(ref)
		}
		groups = append(groups, g)
	}
	hosts := map[string][]string{}
	for key, values := range c.Hosts {
		addrs := []string{}
		for _, value := range values {
			if ip, err := netip.ParseAddr(value); err == nil && ip.Zone() == "" {
				addrs = append(addrs, ip.String())
			}
		}
		hosts[DomainLabel(key)] = addrs
	}
	return map[string]any{"enabled": c.Enabled, "prependRules": rules(c.PrependRules), "appendRules": rules(c.AppendRules), "hosts": hosts, "appendNodeGroups": groups, "directDns": RedactDNS(c.DirectDns), "remoteDns": RedactDNS(c.RemoteDns), "hasJsonMergePatch": strings.TrimSpace(c.JsonMergePatch) != ""}, nil
}

// Replace resets the editable fields, never implicitly removes an Admin patch.
func PatchOverride(raw string, patch json.RawMessage, admin bool) (string, error) {
	var args map[string]json.RawMessage
	if json.Unmarshal(patch, &args) != nil {
		return "", ErrInvalid
	}
	var replace bool
	if flag, ok := args["replace"]; ok && json.Unmarshal(flag, &replace) != nil {
		return "", ErrInvalid
	}
	delete(args, "replace")
	delete(args, "dryRun")
	if len(args) == 0 && !replace {
		return "", ErrInvalid
	}
	next := map[string]json.RawMessage{}
	if strings.TrimSpace(raw) != "" && (json.Unmarshal([]byte(raw), &next) != nil || next == nil) {
		return "", ErrInvalid
	}
	fields := []string{"enabled", "prependRules", "appendRules", "hosts", "appendNodeGroups", "directDns", "remoteDns", "jsonMergePatch"}
	for k := range next {
		for _, key := range fields {
			if strings.EqualFold(key, k) && k != key {
				return "", ErrInvalid
			}
		}
	}
	if replace {
		for _, k := range fields[:len(fields)-1] {
			delete(next, k)
		}
	}
	for k, v := range args {
		switch k {
		case "enabled", "prependRules", "appendRules", "hosts", "appendNodeGroups", "directDns", "remoteDns":
		case "jsonMergePatch":
			if !admin {
				return "", ErrInvalid
			}
		default:
			return "", ErrInvalid
		}
		if bytes.Equal(v, []byte("null")) {
			return "", ErrInvalid
		}
		next[k] = v
	}
	data, err := json.Marshal(next)
	var c override.Config
	if err != nil || json.Unmarshal(data, &c) != nil {
		return "", ErrInvalid
	}
	if strings.TrimSpace(c.JsonMergePatch) != "" {
		var obj map[string]json.RawMessage
		if json.Unmarshal([]byte(c.JsonMergePatch), &obj) != nil || obj == nil {
			return "", ErrInvalid
		}
	}
	return string(data), nil
}

// The compiler's original messages quote user-supplied rules and DNS URLs.
func OverrideWarnings(messages []string) []string {
	out := []string{}
	for _, message := range messages {
		var category string
		switch {
		case strings.HasPrefix(message, "ignored invalid directDns"), strings.HasPrefix(message, "ignored invalid remoteDns"):
			category = "Invalid DNS override ignored"
		case strings.HasPrefix(message, "ignored invalid host IP"):
			category = "Invalid host address ignored"
		case strings.HasPrefix(message, "appendNodeGroups["):
			category = "Unresolved group injection"
		case strings.HasPrefix(message, "override rule target"), strings.HasPrefix(message, "override MATCH"):
			category = "Override target unavailable"
		case strings.HasPrefix(message, "ignored "), strings.HasPrefix(message, "override rule "):
			category = "Unsupported or invalid override rule ignored"
		default:
			continue
		}
		if !slices.Contains(out, category) {
			out = append(out, category)
		}
	}
	return out
}
