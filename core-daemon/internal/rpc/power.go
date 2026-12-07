package rpc

import (
	"fmt"
	"net"
	"strings"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

const (
	sleepWallGapThreshold = 20 * time.Second
	resumeRecoveryMinGap  = 10 * time.Second
	resumeSettleDelay     = 1500 * time.Millisecond
	resumeNetworkWaitMax  = 12 * time.Second
	bridgeHealMinGap      = 10 * time.Second
	bridgeHealMaxRetries  = 3
)

type powerResumeGate struct {
	recovering   bool
	suspendedAt  time.Time
	lastResumeAt time.Time
}

func (g *powerResumeGate) markSuspended(now time.Time) {
	g.suspendedAt = now
}

func (g *powerResumeGate) tryBeginResume(now time.Time) bool {
	if g.recovering {
		return false
	}
	freshSuspend := !g.suspendedAt.IsZero() && (g.lastResumeAt.IsZero() || g.suspendedAt.After(g.lastResumeAt))
	if !freshSuspend && !g.lastResumeAt.IsZero() && now.Sub(g.lastResumeAt) < resumeRecoveryMinGap {
		return false
	}
	g.recovering = true
	return true
}

func (g *powerResumeGate) finishResume(now time.Time) {
	g.recovering = false
	g.lastResumeAt = now
}

func shouldTreatAsSleepGap(gap time.Duration) bool {
	return gap >= sleepWallGapThreshold
}

// HandlePowerEvent processes OS suspend/resume notifications from Windows Service SCM,
// Electron powerMonitor, or wall-clock sleep-gap detection in monitorLoop.
func (s *Server) HandlePowerEvent(event, source string) {
	ev := strings.ToLower(strings.TrimSpace(event))
	if source == "" {
		source = "unknown"
	}
	now := time.Now().Round(0)
	switch ev {
	case "suspend", "sleep":
		s.powerMu.Lock()
		s.powerGate.markSuspended(now)
		s.powerMu.Unlock()
		if s.engine.IsRunning() {
			s.engine.DevicePause()
			s.engine.LogHub().AppendSystem(4, fmt.Sprintf("[power] system suspended (%s); paused idle pools", source))
		}
	case "resume", "wake":
		s.powerMu.Lock()
		accepted := s.powerGate.tryBeginResume(now)
		s.powerMu.Unlock()
		if !accepted {
			return
		}
		go s.recoverAfterResume(source)
	}
}

func (s *Server) recoverAfterResume(source string) {
	defer func() {
		s.powerMu.Lock()
		s.powerGate.finishResume(time.Now().Round(0))
		s.powerMu.Unlock()
	}()

	s.engine.DeviceWake()

	s.opMu.Lock()
	wasRunning := s.state == model.StateRunning
	origSince := s.connectedSinceMs
	startStopGen := s.stopGen
	s.opMu.Unlock()

	if !wasRunning {
		return
	}

	s.engine.LogHub().AppendSystem(4, fmt.Sprintf("[power] system resumed (%s); recycling network stack", source))

	// Release any potentially wedged WinDivert handle immediately before waiting for NIC DHCP/NCSI
	// so Windows can re-establish Wi-Fi/Ethernet connectivity without kernel callout stalls.
	if s.winBridge != nil && s.winBridge.IsActive() {
		s.winBridge.Stop()
	}

	if !sleepWithStop(s.stopCh, resumeSettleDelay) {
		return
	}
	if !waitForUsableNetwork(s.stopCh, resumeNetworkWaitMax) {
		return
	}

	var lastErr error
	for attempt := 0; attempt < 2; attempt++ {
		if attempt > 0 {
			if !sleepWithStop(s.stopCh, 3*time.Second) {
				return
			}
		}
		s.opMu.Lock()
		if s.stopGen != startStopGen {
			s.opMu.Unlock()
			return
		}
		if attempt == 0 && s.state != model.StateRunning {
			s.opMu.Unlock()
			return
		}
		lastErr = s.startCoreLocked()
		if lastErr == nil {
			if origSince > 0 {
				s.connectedSinceMs = origSince
			}
			status := s.currentStatus()
			s.opMu.Unlock()

			s.powerMu.Lock()
			s.bridgeHealCount = 0
			s.powerMu.Unlock()

			s.engine.LogHub().AppendSystem(4, fmt.Sprintf("[power] post-sleep recovery complete (%s)", source))
			s.broadcast("event/coreState", status)
			s.broadcast("event/networkResumed", map[string]any{
				"source":      source,
				"timestampMs": model.NowMs(),
			})
			return
		}
		s.opMu.Unlock()
		s.engine.LogHub().AppendSystem(3, fmt.Sprintf("[power] post-sleep reload attempt %d failed: %v", attempt+1, lastErr))
	}
}

func (s *Server) scheduleBridgeRecovery(reason string) {
	now := time.Now().Round(0)
	s.powerMu.Lock()
	if s.powerGate.recovering {
		s.powerMu.Unlock()
		return
	}
	if !s.lastBridgeHealAt.IsZero() && now.Sub(s.lastBridgeHealAt) < bridgeHealMinGap {
		s.powerMu.Unlock()
		return
	}
	if s.bridgeHealCount >= bridgeHealMaxRetries {
		s.powerMu.Unlock()
		s.engine.LogHub().AppendSystem(2, fmt.Sprintf("[winbridge] auto-recovery paused after %d retries (%s)", bridgeHealMaxRetries, reason))
		return
	}
	s.lastBridgeHealAt = now
	s.bridgeHealCount++
	attempt := s.bridgeHealCount
	s.powerMu.Unlock()

	go func() {
		s.engine.LogHub().AppendSystem(3, fmt.Sprintf("[winbridge] scheduling auto-recovery #%d (%s)", attempt, reason))
		if !sleepWithStop(s.stopCh, 1200*time.Millisecond) {
			return
		}
		s.opMu.Lock()
		defer s.opMu.Unlock()
		if s.state != model.StateRunning {
			return
		}
		origSince := s.connectedSinceMs
		if err := s.startCoreLocked(); err != nil {
			s.engine.LogHub().AppendSystem(2, fmt.Sprintf("[winbridge] auto-recovery #%d failed: %v", attempt, err))
			return
		}
		if origSince > 0 {
			s.connectedSinceMs = origSince
		}
		s.broadcast("event/coreState", s.currentStatus())
		s.broadcast("event/networkResumed", map[string]any{
			"source":      "winbridge-heal",
			"timestampMs": model.NowMs(),
		})
	}()
}

func sleepWithStop(stopCh <-chan struct{}, d time.Duration) bool {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-stopCh:
		return false
	case <-timer.C:
		return true
	}
}

func waitForUsableNetwork(stopCh <-chan struct{}, maxWait time.Duration) bool {
	if hasUsableNetworkInterface() {
		return true
	}
	deadline := time.Now().Add(maxWait)
	ticker := time.NewTicker(500 * time.Millisecond)
	defer ticker.Stop()
	for time.Now().Before(deadline) {
		select {
		case <-stopCh:
			return false
		case <-ticker.C:
			if hasUsableNetworkInterface() {
				return true
			}
		}
	}
	return true
}

func hasUsableNetworkInterface() bool {
	ifaces, err := net.Interfaces()
	if err != nil {
		return true
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			var ip net.IP
			switch v := a.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip == nil || ip.IsLoopback() || ip.IsUnspecified() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() {
				continue
			}
			return true
		}
	}
	return false
}
