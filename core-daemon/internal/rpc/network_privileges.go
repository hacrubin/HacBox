package rpc

import (
	"errors"
	"runtime"

	"github.com/hacrubin/hacbox/core-daemon/internal/elevate"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy"
)

// Report packaging separately from approval. The Mac core runs as a normal
// user and authenticates the installed network service over XPC.
func desktopPrivileges(exe string) model.PrivilegeStatus {
	p := elevate.Status(exe)
	if runtime.GOOS == "darwin" {
		p.WinBridgeSupported = new(bool)
	}
	return p
}

func macOSNetworkModeError(st model.AppSettings, p model.PrivilegeStatus) error {
	switch {
	case st.TunEnabled && st.WinBridgeEnabled:
		return errors.New("TUN and transparent proxy are mutually exclusive")
	case st.TunEnabled && !p.TunSupported:
		return errors.New("TUN is unavailable on macOS in this build. Use the complete HacBox app with its network helper")
	case st.TunEnabled && !p.TunReady:
		return errors.New("install or reapprove the HacBox network service with administrator permission before enabling TUN")
	case st.WinBridgeEnabled:
		return errors.New("transparent proxy is unavailable on macOS")
	}
	return nil
}

func (s *Server) checkMacOSModeChange(prev, next model.AppSettings) error {
	if !prev.SystemProxyEnabled && next.SystemProxyEnabled && isolatedMacDesktop() {
		return sysproxy.ErrMacProxyIsolated
	}
	if runtime.GOOS != "darwin" || (!next.TunEnabled && !next.WinBridgeEnabled) ||
		(prev.TunEnabled == next.TunEnabled && prev.WinBridgeEnabled == next.WinBridgeEnabled) {
		return nil
	}
	return macOSNetworkModeError(next, desktopPrivileges(s.execPath))
}

func (s *Server) checkNetworkPrivileges(st model.AppSettings, useBridge bool) error {
	if runtime.GOOS == "darwin" {
		// Starting an isolated copy can inherit a normal desktop's proxy
		// preset. Only an explicit change requests permission to enable it.
		if !st.TunEnabled && !st.WinBridgeEnabled {
			return nil
		}
		return macOSNetworkModeError(st, desktopPrivileges(s.execPath))
	}
	if (st.TunEnabled || (useBridge && runtime.GOOS == "windows")) && !elevate.IsElevated() {
		if runtime.GOOS == "windows" {
			return errors.New("Requires HacBoxCoreService (Administrator). Click 'Enable Service Mode' first.")
		}
		return errors.New("TUN mode requires root authorization (setuid). Click 'Grant TUN Permission' first.")
	}
	return nil
}

var errNetworkServiceChanging = errors.New("network service installation or removal in progress")

// Reserve the service while the administrator prompt is open without
// blocking snapshots, power events, local-only connections or shutdown.
func (s *Server) beginNetworkServiceChange() error {
	s.opMu.Lock()
	defer s.opMu.Unlock()
	if s.networkServiceChanging {
		return errNetworkServiceChanging
	}
	if s.tunActive || s.sysProxyOps().isActive() {
		return errors.New("disconnect TUN and the system proxy before changing the network service")
	}
	s.networkServiceChanging = true
	return nil
}

func (s *Server) endNetworkServiceChange() {
	s.opMu.Lock()
	defer s.opMu.Unlock()
	s.networkServiceChanging = false
}
