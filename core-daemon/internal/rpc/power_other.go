//go:build !windows && !linux

package rpc

import (
	"runtime"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

// macOS keeps its proxy while the listener is recycled. Its read-only watcher
// reports external changes, so waking never silently reclaims someone else's
// proxy. Only the exhausted recovery that still owns this core can release it.
func (s *Server) restoreBackgroundProxy(gen, epoch uint64, clear bool) {
	if !platformSupportsPowerProxySync() || !clear {
		return
	}
	s.opMu.Lock()
	defer s.opMu.Unlock()
	if !s.activeSysProxy || s.state != model.StateStopped || s.runtimeGen != gen ||
		s.powerEpoch != epoch || s.deviceSuspended || s.wantRunningAfterRecovery || s.pendingResume.active {
		return
	}
	if err := s.sysProxyOps().disable(s.userSID); err != nil {
		s.logDiagnostic(3, "[sysproxy] recovery cleanup failed: "+err.Error())
		return
	}
	s.activeSysProxy = false
	s.activeSysProxyTarget = ""
	s.activeSysProxyBypass = nil
}

func (*Server) clearDetachedProxyOnShutdown() {}

func platformServiceDelegatesSysProxy() bool { return false }
func platformSupportsPowerProxySync() bool   { return runtime.GOOS == "darwin" }
