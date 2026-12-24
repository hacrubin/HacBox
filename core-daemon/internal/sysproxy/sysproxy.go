package sysproxy

import (
	"errors"
	"fmt"
	"strings"
	"syscall"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

const maxCustomBypassEntries = 64

// Cross-session helpers cannot inherit stderr. Return only the failure class
// or a Win32 error number, never command-line arguments or bypass domains.
const (
	ProxyChangedExitCode          = 3
	proxyUnavailableExit          = 4
	proxyNotAppliedExit           = 5
	ProxyRecoveryDeferredExitCode = 6
	win32ExitBase                 = 1 << 16
)

var (
	ErrProxyChanged          = errors.New("another proxy configuration is active")
	errProxyUnavailable      = errors.New("local proxy listener is unavailable")
	errProxyNotApplied       = errors.New("system proxy did not take effect after wake")
	ErrProxyRecoveryDeferred = errors.New("system proxy recovery deferred while core state settles")
)

func HelperExitCode(err error) int {
	var errno syscall.Errno
	switch {
	case err == nil:
		return 0
	case errors.Is(err, ErrProxyChanged):
		return ProxyChangedExitCode
	case errors.Is(err, errProxyUnavailable):
		return proxyUnavailableExit
	case errors.Is(err, errProxyNotApplied):
		return proxyNotAppliedExit
	case errors.Is(err, ErrProxyRecoveryDeferred):
		return ProxyRecoveryDeferredExitCode
	case errors.As(err, &errno) && errno > 0 && errno < win32ExitBase:
		return win32ExitBase + int(errno)
	default:
		return 1
	}
}

func HelperError(code uint32) error {
	switch code {
	case 0:
		return nil
	case ProxyChangedExitCode:
		return ErrProxyChanged
	case proxyUnavailableExit:
		return errProxyUnavailable
	case proxyNotAppliedExit:
		return errProxyNotApplied
	case ProxyRecoveryDeferredExitCode:
		return ErrProxyRecoveryDeferred
	}
	if code > win32ExitBase && code < 2*win32ExitBase {
		return fmt.Errorf("proxy helper Win32 error %d: %w", code-win32ExitBase, syscall.Errno(code-win32ExitBase))
	}
	return fmt.Errorf("desktop proxy helper exited with code %d", code)
}

var DefaultBypassDomains = []string{
	"*jd.com",
	"*360buyimg.com",
	"*zhihu.com",
	"*zhimg.com",
	"100ime-iat-api.xfyun.cn",
	"localhost",
	"127.*",
	"::1",
	"169.254.*",
	"10.*",
	"172.16.*",
	"172.17.*",
	"172.18.*",
	"172.19.*",
	"172.20.*",
	"172.21.*",
	"172.22.*",
	"172.23.*",
	"172.24.*",
	"172.25.*",
	"172.26.*",
	"172.27.*",
	"172.28.*",
	"172.29.*",
	"172.30.*",
	"172.31.*",
	"192.168.*",
	"*.local",
	"<local>",
}

// MergeBypassDomains returns DefaultBypassDomains merged with deduplicated extra entries.
func MergeBypassDomains(extra []string) []string {
	out := make([]string, 0, len(DefaultBypassDomains)+len(extra))
	seen := make(map[string]bool, len(DefaultBypassDomains)+len(extra))
	add := func(raw string) bool {
		t := strings.TrimSpace(raw)
		if t == "" {
			return false
		}
		key := strings.ToLower(t)
		if seen[key] {
			return false
		}
		seen[key] = true
		out = append(out, t)
		return true
	}
	for _, d := range DefaultBypassDomains {
		add(d)
	}
	added := 0
	for _, d := range extra {
		if added >= maxCustomBypassEntries {
			break
		}
		if add(d) {
			added++
		}
	}
	return out
}

// SplitBypassArg splits a semicolon/comma-separated CLI bypass argument.
func SplitBypassArg(raw string) []string {
	if strings.TrimSpace(raw) == "" {
		return nil
	}
	parts := strings.FieldsFunc(raw, func(r rune) bool {
		return r == ';' || r == ',' || r == '\n' || r == '\r'
	})
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		if t := strings.TrimSpace(p); t != "" {
			out = append(out, t)
		}
	}
	return out
}

// ExtractManualDirectBypassDomains extracts safe OS system-proxy exception entries from an
// already-scoped ordered list of active routing rules. Higher-priority non-direct rules shadow
// matching domains/suffixes so OS exceptions never bypass a host that the core intends to proxy
// or block.
func ExtractManualDirectBypassDomains(rules []model.RoutingRule) []string {
	shadowedExact := make(map[string]struct{})
	var shadowedSuffixes []string
	var shadowedKeywords []string

	isShadowed := func(host string) bool {
		h := strings.ToLower(strings.TrimPrefix(strings.TrimSpace(host), "."))
		if h == "" {
			return true
		}
		if _, ok := shadowedExact[h]; ok {
			return true
		}
		for _, sfx := range shadowedSuffixes {
			if h == sfx || strings.HasSuffix(h, "."+sfx) {
				return true
			}
		}
		for _, kw := range shadowedKeywords {
			if strings.Contains(h, kw) {
				return true
			}
		}
		return false
	}

	seen := make(map[string]struct{})
	extra := make([]string, 0)
	add := func(raw string) {
		clean := strings.TrimPrefix(strings.TrimSpace(raw), ".")
		if clean == "" {
			return
		}
		key := strings.ToLower(clean)
		if _, exists := seen[key]; exists || len(extra) >= 64 {
			return
		}
		seen[key] = struct{}{}
		extra = append(extra, clean)
	}

	for _, r := range rules {
		if !r.Enabled {
			continue
		}
		if !strings.EqualFold(strings.TrimSpace(r.Outbound), "direct") {
			// OS system proxy cannot evaluate rule-sets, processes, ports, network, CIDRs, or packages.
			// Once any higher-priority non-direct rule depends on an opaque matcher, stop emitting
			// further OS bypass exceptions so subsequent direct rules are evaluated safely in-core.
			if strings.TrimSpace(r.RuleSets) != "" ||
				strings.TrimSpace(r.Ports) != "" ||
				strings.TrimSpace(r.Network) != "" ||
				strings.TrimSpace(r.IpCidrs) != "" ||
				strings.TrimSpace(r.Packages) != "" ||
				strings.TrimSpace(r.ProcessNames) != "" ||
				strings.TrimSpace(r.ProcessPaths) != "" ||
				strings.TrimSpace(r.ProcessPathRegexes) != "" {
				break
			}
			for _, d := range splitRuleTokens(r.Domains) {
				if clean := strings.ToLower(strings.TrimPrefix(strings.TrimSpace(d), ".")); clean != "" {
					shadowedExact[clean] = struct{}{}
				}
			}
			for _, s := range splitRuleTokens(r.DomainSuffixes) {
				if clean := strings.ToLower(strings.TrimPrefix(strings.TrimSpace(s), ".")); clean != "" {
					shadowedSuffixes = append(shadowedSuffixes, clean)
				}
			}
			for _, kw := range splitRuleTokens(r.DomainKeywords) {
				if clean := strings.ToLower(strings.TrimSpace(kw)); clean != "" {
					shadowedKeywords = append(shadowedKeywords, clean)
				}
			}
			continue
		}
		if r.OriginGroupId != 0 ||
			strings.TrimSpace(r.RuleSets) != "" ||
			strings.TrimSpace(r.DomainRegexes) != "" ||
			strings.TrimSpace(r.Ports) != "" ||
			strings.TrimSpace(r.Network) != "" ||
			strings.TrimSpace(r.IpCidrs) != "" ||
			strings.TrimSpace(r.Packages) != "" ||
			strings.TrimSpace(r.ProcessNames) != "" ||
			strings.TrimSpace(r.ProcessPaths) != "" ||
			strings.TrimSpace(r.ProcessPathRegexes) != "" {
			continue
		}
		for _, d := range splitRuleTokens(r.Domains) {
			clean := strings.TrimPrefix(strings.TrimSpace(d), ".")
			if clean != "" && !isShadowed(clean) {
				add(clean)
			}
		}
		for _, s := range splitRuleTokens(r.DomainSuffixes) {
			clean := strings.TrimPrefix(strings.TrimSpace(s), ".")
			if clean != "" && !isShadowed(clean) {
				// Any earlier non-direct domain_keyword can match a subdomain like <kw>.<suffix>,
				// so wildcard *.clean cannot safely bypass OS system proxy.
				if len(shadowedKeywords) > 0 {
					continue
				}
				// Also reject wildcard suffix if any shadowed exact/suffix is a subdomain of clean.
				subShadowed := false
				lc := strings.ToLower(clean)
				for ex := range shadowedExact {
					if ex == lc || strings.HasSuffix(ex, "."+lc) {
						subShadowed = true
						break
					}
				}
				if !subShadowed {
					for _, sfx := range shadowedSuffixes {
						if sfx == lc || strings.HasSuffix(sfx, "."+lc) {
							subShadowed = true
							break
						}
					}
				}
				if !subShadowed {
					add(clean)
					add("*." + clean)
				}
			}
		}
	}
	return extra
}

// BuildBypassDomains merges DefaultBypassDomains with user-defined manual direct domain/suffix
// routing rules from the active rule list so browsers using System Proxy bypass the proxy and
// resolve intranet/campus hosts directly via OS native DNS.
func BuildBypassDomains(rules []model.RoutingRule) []string {
	return MergeBypassDomains(ExtractManualDirectBypassDomains(rules))
}

func splitRuleTokens(raw string) []string {
	if strings.TrimSpace(raw) == "" {
		return nil
	}
	return strings.FieldsFunc(raw, func(r rune) bool {
		return r == ',' || r == ';' || r == '\n' || r == '\r'
	})
}
