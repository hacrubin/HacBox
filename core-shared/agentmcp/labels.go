package agentmcp

import (
	"net/netip"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"sync"
)

// Labels can contain connection links, credentials or provider metadata.
// Keep unstructured tokens masked even when embedded in an otherwise safe name.
var (
	ruleTag     = sync.OnceValue(func() *regexp.Regexp { return regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9._@!-]{0,63}$`) })
	unsafeLabel = sync.OnceValue(func() *regexp.Regexp {
		return regexp.MustCompile(`(?i)://|[\\?\x00-\x1f\x7f]|-----begin |bearer\s+|tskey-|hb_mcp_|(?:authorization|authkey|auth|password|passwd|private[-_ ]?key|psk|uuid|secret|token|apikey|api_key|pass|pwd|cookie|session|sig|signature|key)\s*[:=]|&[a-z0-9_.-]+=|[a-z0-9_+/=-]{16,}=|[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}|[a-f0-9]{32,}`)
	})
	emailOrUserInfo = sync.OnceValue(func() *regexp.Regexp {
		return regexp.MustCompile(`(?i)[^\s@:/]+@[^\s@:/]+\.[a-z]{2,}|[^\s@:/]+:[^\s@:/]+@[^\s@:/]+`)
	})
	dohPath   = sync.OnceValue(func() *regexp.Regexp { return regexp.MustCompile(`^/[a-zA-Z0-9._/-]*$`) })
	longToken = sync.OnceValue(func() *regexp.Regexp { return regexp.MustCompile(`[a-zA-Z0-9_+/-]{32,}`) })
	namePart       = sync.OnceValue(func() *regexp.Regexp {
		return regexp.MustCompile(`^(?:[A-Z]?[a-z]+(?:[A-Z][a-z]+)*|[A-Z]{1,12}|[0-9]{1,4}[A-Za-z]{0,6})[0-9]{0,4}$`)
	})
	domainPart = sync.OnceValue(func() *regexp.Regexp { return regexp.MustCompile(`^[\pL\pN_](?:[\pL\pN_-]{0,61}[\pL\pN_])?$`) })
)

// Human-readable hyphenated names have word, region and speed components.
// Preserve a single long word only in a validated domain or rule-set tag.
func opaqueToken(token string, rule bool) bool {
	parts := strings.Split(strings.ReplaceAll(token, "_", "-"), "-")
	if len(parts) == 1 && !rule {
		return true
	}
	for _, part := range parts {
		if !namePart().MatchString(part) || len(part) >= 32 && !rule {
			return true
		}
	}
	return false
}

func safeLabel(s string, rule bool) string {
	if len(s) > 512 || unsafeLabel().MatchString(s) || strings.HasPrefix(s, "/") || emailOrUserInfo().MatchString(s) {
		return "[redacted]"
	}
	for _, token := range longToken().FindAllString(s, -1) {
		if opaqueToken(token, rule) {
			return "[redacted]"
		}
	}
	return s
}

func Label(s string) string { return safeLabel(s, false) }

func DomainLabel(s string) string {
	host := strings.TrimSuffix(s, ".")
	for _, prefix := range []string{"*.", "+.", "."} {
		if rest, ok := strings.CutPrefix(host, prefix); ok {
			host = rest
			break
		}
	}
	if len(host) > 253 {
		return "[redacted]"
	}
	for _, part := range strings.Split(host, ".") {
		if !domainPart().MatchString(part) {
			return "[redacted]"
		}
	}
	return safeLabel(s, true)
}

func RuleSetLabel(tag string) string {
	if !ruleTag().MatchString(tag) || strings.Contains(tag, "..") {
		return "[redacted]"
	}
	return safeLabel(tag, true)
}

func DomainListLabel(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return ""
	}
	parts := strings.FieldsFunc(trimmed, func(r rune) bool { return r == ',' || r == ';' || r == '\n' || r == '\r' })
	if len(parts) > 64 {
		return "[redacted]"
	}
	out := make([]string, 0, len(parts))
	for _, part := range parts {
		token := strings.TrimSpace(part)
		if token == "" {
			continue
		}
		if DomainLabel(token) != token {
			return "[redacted]"
		}
		out = append(out, token)
	}
	return strings.Join(out, ", ")
}

func CIDRListLabel(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return ""
	}
	parts := strings.FieldsFunc(trimmed, func(r rune) bool { return r == ',' || r == ';' || r == '\n' || r == '\r' })
	if len(parts) > 64 {
		return "[redacted]"
	}
	out := make([]string, 0, len(parts))
	for _, part := range parts {
		token := strings.TrimSpace(part)
		if token == "" {
			continue
		}
		prefix, err := netip.ParsePrefix(token)
		if err != nil || !prefix.IsValid() {
			return "[redacted]"
		}
		out = append(out, token)
	}
	return strings.Join(out, ", ")
}

// ValidDNSAddress validates a user-supplied DNS resolver written via CLI/MCP.
// Unlike RedactDNS (which masks custom DoH paths on read so secret profile paths are never leaked),
// writes permit clean custom-path HTTPS/H3 DoH URLs (e.g. NextDNS, Control D, AliDNS /resolve).
func ValidDNSAddress(raw string) bool {
	value := strings.TrimSpace(raw)
	if value == "" || len(value) > 300 {
		return false
	}
	if value == "local" {
		return true
	}
	if addr, err := netip.ParseAddr(value); err == nil && addr.Zone() == "" {
		return true
	}
	if strings.ContainsAny(value, "?#%\r\n\t ") {
		return false
	}
	u, err := url.Parse(value)
	if err != nil || u.User != nil || u.Hostname() == "" || strings.HasSuffix(u.Host, ":") {
		return false
	}
	switch u.Scheme {
	case "https", "h3", "tls", "tcp", "quic", "udp", "dhcp":
	default:
		return false
	}
	host := u.Hostname()
	if _, err := netip.ParseAddr(host); err != nil && (DomainLabel(host) != host || strings.HasPrefix(host, ".") || strings.ContainsAny(host, "*+") || strings.Contains(u.Host, "[")) {
		return false
	}
	if p := u.Port(); p != "" {
		if n, e := strconv.ParseUint(p, 10, 16); e != nil || n == 0 {
			return false
		}
	}
	if u.Path != "" && u.Path != "/" {
		if u.Scheme != "https" && u.Scheme != "h3" {
			return false
		}
		if strings.Contains(u.Path, "..") || !dohPath().MatchString(u.Path) {
			return false
		}
	}
	return true
}

// RedactDNS is only for the two resolver settings. Never extend the URL
// exception to node names, subscriptions, arbitrary paths or query strings.
func RedactDNS(raw string) string {
	value := strings.TrimSpace(raw)
	if value == "" || value == "local" {
		return value
	}
	if addr, err := netip.ParseAddr(value); err == nil && addr.Zone() == "" {
		return addr.String()
	}
	if strings.ContainsAny(value, "?#%") {
		return "[redacted]"
	}
	u, err := url.Parse(value)
	if err != nil || u.User != nil || u.Hostname() == "" || strings.HasSuffix(u.Host, ":") {
		return "[redacted]"
	}
	switch u.Scheme {
	case "https", "h3", "tls", "tcp", "quic", "udp", "dhcp":
	default:
		return "[redacted]"
	}
	host := u.Hostname()
	if _, err := netip.ParseAddr(host); err != nil && (DomainLabel(host) != host || strings.HasPrefix(host, ".") || strings.ContainsAny(host, "*+") || strings.Contains(u.Host, "[")) {
		return "[redacted]"
	}
	if p := u.Port(); p != "" {
		if n, e := strconv.ParseUint(p, 10, 16); e != nil || n == 0 {
			return "[redacted]"
		}
	}
	if u.Path != "" && u.Path != "/" && (u.Path != "/dns-query" || u.Scheme != "https" && u.Scheme != "h3") {
		return "[redacted]"
	}
	return u.String()
}
