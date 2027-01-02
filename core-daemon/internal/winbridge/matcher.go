package winbridge

import (
	"net/netip"
	"path/filepath"
	"regexp"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

type processMatcher struct {
	bypassMode bool
	regexes    []*regexp.Regexp
	names      map[string]bool
}

func newProcessMatcher(bypassMode bool, entries []model.PerAppEntry) *processMatcher {
	pm := &processMatcher{
		bypassMode: bypassMode,
		names:      make(map[string]bool),
	}
	for _, e := range entries {
		if !e.Enabled {
			continue
		}
		rx, pn := config.CompilePerAppEntryRegex(e)
		if rx != "" {
			if compiled, err := regexp.Compile(rx); err == nil {
				pm.regexes = append(pm.regexes, compiled)
			}
		}
		if pn != "" {
			pm.names[pn] = true
		}
	}
	return pm
}

func (pm *processMatcher) isEmpty() bool {
	return len(pm.regexes) == 0 && len(pm.names) == 0
}

func (pm *processMatcher) shouldIntercept(execPath string) bool {
	if execPath == "" {
		return pm.bypassMode
	}
	matched := false
	base := filepath.Base(execPath)
	if pm.names[base] {
		matched = true
	} else {
		for _, rx := range pm.regexes {
			if rx.MatchString(execPath) {
				matched = true
				break
			}
		}
	}
	if pm.bypassMode {
		return !matched
	}
	return matched
}

func isBypassDestination(ip netip.Addr) bool {
	ip = ip.Unmap()
	if !ip.IsValid() || ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsMulticast() || ip.IsUnspecified() {
		return true
	}
	if ip.Is4() {
		b := ip.As4()
		if b[0] == 255 || (b[0] == 100 && b[1] >= 64 && b[1] <= 127) {
			return true
		}
	}
	return false
}

func isProtectedBridgePeer(execPath string) bool {
	if execPath == "" {
		return false
	}
	base := strings.ToLower(filepath.Base(execPath))
	return base == "proxybridgesvc.exe" || base == "proxybridge.exe"
}

// Unknown owners must never cause the relay to intercept its own upstream sockets.
func (pm *processMatcher) permits(pid, self uint32, path string) bool {
	return pid != 0 && pid != self && pm != nil && !isProtectedBridgePeer(path) && pm.shouldIntercept(path)
}
