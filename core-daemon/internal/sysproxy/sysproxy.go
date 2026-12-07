package sysproxy

import (
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

const maxCustomBypassEntries = 64

var DefaultBypassDomains = []string{
	"*jd.com",
	"*360buyimg.com",
	"*zhihu.com",
	"*zhimg.com",
	"100ime-iat-api.xfyun.cn",
	"localhost",
	"127.*",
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

// BuildBypassDomains merges DefaultBypassDomains with user-defined manual direct domain/suffix
// routing rules so browsers using System Proxy bypass the proxy and resolve intranet/campus
// hosts directly via OS native DNS.
func BuildBypassDomains(rules []model.RoutingRule) []string {
	var extra []string
	for _, r := range rules {
		if !r.Enabled || !strings.EqualFold(strings.TrimSpace(r.Outbound), "direct") {
			continue
		}
		if r.OriginGroupId != 0 ||
			strings.TrimSpace(r.RuleSets) != "" ||
			strings.TrimSpace(r.Ports) != "" ||
			strings.TrimSpace(r.Network) != "" ||
			strings.TrimSpace(r.ProcessNames) != "" ||
			strings.TrimSpace(r.ProcessPaths) != "" ||
			strings.TrimSpace(r.ProcessPathRegexes) != "" {
			continue
		}
		for _, d := range splitRuleTokens(r.Domains) {
			clean := strings.TrimPrefix(strings.TrimSpace(d), ".")
			if clean != "" {
				extra = append(extra, clean)
			}
		}
		for _, s := range splitRuleTokens(r.DomainSuffixes) {
			clean := strings.TrimPrefix(strings.TrimSpace(s), ".")
			if clean != "" {
				extra = append(extra, clean, "*."+clean)
			}
		}
	}
	return MergeBypassDomains(extra)
}

func splitRuleTokens(raw string) []string {
	if strings.TrimSpace(raw) == "" {
		return nil
	}
	return strings.FieldsFunc(raw, func(r rune) bool {
		return r == ',' || r == ';' || r == '\n' || r == '\r'
	})
}
