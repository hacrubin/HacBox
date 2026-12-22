package rpc

import (
	"errors"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestAgentBootstrapFailedStartReleasesEndpoints(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped
	disabled := 0
	s.sysProxy = &sysProxyDriver{
		isActive: func() bool { return false },
		disable:  func(string) error { disabled++; return nil },
	}
	t.Cleanup(s.ShutdownHeadless)
	s.execPath = filepath.Join(s.dataDir, "test-core")
	if err := os.WriteFile(s.execPath, []byte("test core"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.OutboundMode = "RULE"
		st.AgentControl.Enabled = true
		st.AgentControl.Permission = "control"
		st.AgentControl.AllowHeadlessStart = true
	}); err != nil {
		t.Fatal(err)
	}
	if err := s.resetAgent(false); err != nil {
		t.Fatal(err)
	}
	if _, err := s.openEndpoint(filepath.Join(s.dataDir, "background-endpoint.json")); err != nil {
		t.Fatal(err)
	}
	cli := loginAgent(t, s)
	if err := s.startCore(); err == nil || !strings.Contains(err.Error(), "No proxy node") {
		t.Fatalf("expected missing node: %v", err)
	}
	before := disabled
	s.ExpireUnusedBootstrap(0)
	select {
	case <-s.stopCh:
	case <-time.After(5 * time.Second):
		t.Fatal("agent authentication or failed start retained the daemon")
	}
	s.Shutdown() // Wait until the timer has completed endpoint cleanup.
	cli.disconnected(t)
	if s.claimBootstrap() || !errors.Is(s.startCore(), net.ErrClosed) {
		t.Fatal("expired daemon was reclaimed")
	}
	if disabled != before {
		t.Fatal("expired daemon changed the proxy on shutdown")
	}
	for _, name := range []string{"agent-endpoint.json", "background-endpoint.json"} {
		if _, err := os.Stat(filepath.Join(s.dataDir, name)); !os.IsNotExist(err) {
			t.Fatalf("endpoint %s still exists: %v", name, err)
		}
	}
}

func TestAgentBootstrapDesktopClaimSurvivesTimeout(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := &Server{stopCh: make(chan struct{}), requireAuth: true, authToken: "desktop"}
		s.ExpireUnusedBootstrap(30 * time.Second)
		c := &clientConn{}
		if err := s.serveStream(c, strings.NewReader(`{"method":"auth","token":"desktop"}`)); err != nil || !c.authed {
			t.Fatalf("desktop authentication: %v", err)
		}
		time.Sleep(time.Minute)
		synctest.Wait()
		if s.bootstrap.Load() != bootstrapClaimed || !s.claimBootstrap() {
			t.Fatal("timer lost the desktop claim")
		}
		select {
		case <-s.stopCh:
			t.Fatal("desktop was shut down")
		default:
		}
	})
}

func TestAgentBootstrapEarlyShutdown(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := &Server{stopCh: make(chan struct{}), state: model.StateStopped, requireAuth: true, authToken: "desktop"}
		s.sysProxy = &sysProxyDriver{disable: func(string) error { t.Error("touched proxy on setup failure"); return nil }}
		s.ExpireUnusedBootstrap(time.Minute)
		s.ShutdownHeadless()
		synctest.Wait()
		c := &clientConn{}
		if err := s.serveStream(c, strings.NewReader(`{"method":"auth","token":"desktop"}`)); !errors.Is(err, net.ErrClosed) || c.authed {
			t.Fatalf("late desktop attached to expired daemon: %v", err)
		}
	})
}

func TestAgentBootstrapStartAtDeadline(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := &Server{stopCh: make(chan struct{})}
		s.ExpireUnusedBootstrap(30 * time.Second)
		// startCoreWithOptionsLocked owns opMu through the transition to Running.
		s.opMu.Lock()
		time.Sleep(30 * time.Second)
		claimed := s.claimBootstrap()
		s.opMu.Unlock()
		synctest.Wait()
		if !claimed || s.bootstrap.Load() != bootstrapClaimed {
			t.Fatal("timeout interrupted an in-progress start")
		}
		select {
		case <-s.stopCh:
			t.Fatal("successful start was shut down")
		default:
		}
	})
}
