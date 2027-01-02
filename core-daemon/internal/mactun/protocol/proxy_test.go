package protocol

import (
	"context"
	"encoding/json"
	"errors"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy/proxyerr"
)

type testProxy struct {
	calls               []string
	enableErr, clearErr error
}

func (p *testProxy) Enable(_ context.Context, port int, _ []string) error {
	p.calls = append(p.calls, "enable")
	return p.enableErr
}

func (p *testProxy) Refresh(_ context.Context, _ int, _ []string) error {
	p.calls = append(p.calls, "refresh")
	return nil
}

func (p *testProxy) Clear(_ context.Context, stale bool, port int) error {
	if stale || port != 0 {
		return errors.New("the service must restore its own journal")
	}
	p.calls = append(p.calls, "clear")
	return p.clearErr
}

func testNetworkServer() (*Server, *testProxy, *fakeDevice) {
	s, d := fakeServer("")
	p := &testProxy{}
	s.Proxy = p
	s.OwnsListener = func(pid, port int) bool { return pid == 101 && port == 2080 }
	return s, p, d
}

var validProxy = []byte(`{"port":2080,"bypass":["<local>","*.local","10.*","::1","192.168.1.0/24"]}`)

func TestProxyRequestBoundToAuthenticatedListener(t *testing.T) {
	s, p, _ := testNetworkServer()
	for _, raw := range []string{
		"", "{}", "null", `{"port":1023}`, `{"port":65536}`, `{"port":2080} {}`,
		`{"port":2080,"host":"elsewhere"}`, `{"port":2080,"restore":{}}`,
		`{"port":2080,"pid":101}`, `{"port":2080,"service":"Wi-Fi"}`,
		`{"port":2080,"path":"/tmp/example"}`, strings.Repeat(" ", MaxPayload) + string(validProxy),
	} {
		if _, err := s.Handle(1, 101, EnableProxy, []byte(raw)); err == nil {
			t.Errorf("accepted %q", raw)
		}
	}
	for _, name := range []string{"", "*", ".*", "file:///tmp/proxy", "10.0.0.0/0", "::/0", "fe80::1%lo0", "a\nb", "<all>", strings.Repeat("d", 256)} {
		if (ProxyConfig{Port: 2080, Bypass: []string{name}}).Validate() == nil {
			t.Errorf("invalid exception accepted %q", name)
		}
	}
	if (ProxyConfig{Port: 2080, Bypass: make([]string, 129)}).Validate() == nil {
		t.Fatal("unbounded bypass list")
	}
	for _, tc := range []struct {
		peer    uint64
		pid, op int
	}{
		{0, 101, EnableProxy}, {1, 0, EnableProxy}, {1, 102, EnableProxy},
		{1, 101, Ping}, {1, 101, Release}, {1, 101, RefreshProxy},
	} {
		if _, err := s.Handle(tc.peer, tc.pid, tc.op, validProxy); err == nil {
			t.Errorf("accepted %+v", tc)
		}
	}
	if _, err := s.Handle(1, 101, EnableProxy, []byte(`{"port":2081}`)); err == nil {
		t.Fatal("accepted another core's listener")
	}
	if len(p.calls) != 0 {
		t.Fatalf("unexpected proxy mutations %v", p.calls)
	}
}

func TestNetworkLeasesHaveIndependentOwners(t *testing.T) {
	s, p, d := testNetworkServer()
	tun, _ := json.Marshal(Config{MTU: 1500})
	call := func(peer uint64, op int, raw []byte) {
		t.Helper()
		fd, err := s.Handle(peer, 101, op, raw)
		if err != nil || (op != Prepare && fd != -1) {
			t.Fatalf("operation %d: fd=%d, %v", op, fd, err)
		}
	}
	call(1, Prepare, tun)
	call(1, Activate, nil)
	if _, err := s.Handle(1, 101, EnableProxy, validProxy); err == nil {
		t.Fatal("reused the TUN connection for proxy changes")
	}
	call(2, EnableProxy, validProxy)
	if _, err := s.Handle(3, 101, EnableProxy, validProxy); !errors.Is(err, proxyerr.Deferred) {
		t.Fatalf("second owner: %v", err)
	}
	if _, err := s.Handle(3, 101, RefreshProxy, validProxy); !errors.Is(err, proxyerr.Changed) {
		t.Fatalf("foreign refresh: %v", err)
	}
	call(3, Release, nil)
	call(1, Release, nil)
	if d.dns["helper"] != "" || s.StopIfIdle(time.Now().Add(time.Hour)) {
		t.Fatal("stopping TUN dropped the proxy lease")
	}
	if _, err := s.Handle(2, 101, Prepare, tun); err == nil {
		t.Fatal("reused the proxy connection for TUN")
	}
	if err := s.RecoverProxy(true); err != nil {
		t.Fatal(err)
	}
	call(2, RefreshProxy, validProxy)
	s.OwnsListener = func(int, int) bool { return false }
	if _, err := s.Handle(2, 101, RefreshProxy, validProxy); err == nil {
		t.Fatal("republished without listener")
	}
	call(4, Prepare, tun)
	call(4, Activate, nil)
	// XPC invalidation has no sender PID and may follow an explicit release.
	if _, err := s.Handle(2, 0, Release, nil); err != nil {
		t.Fatal(err)
	}
	call(2, Release, nil)
	call(4, Check, nil)
	if !slices.Equal(p.calls, []string{"enable", "refresh", "clear"}) {
		t.Fatalf("unexpected proxy mutations %v", p.calls)
	}
	if err := s.Shutdown(); err != nil || d.dns["helper"] != "" {
		t.Fatalf("shutdown: %v", err)
	}
}

func TestProxyRecoveryBlocksIdleAndNewWritesUntilRestored(t *testing.T) {
	s, p, _ := testNetworkServer()
	failed := errors.New("publication failed")
	p.clearErr = failed
	if err := s.RecoverProxy(true); !errors.Is(err, failed) {
		t.Fatalf("startup: %v", err)
	}
	if s.StopIfIdle(time.Now().Add(time.Hour)) {
		t.Fatal("stopped during recovery")
	}
	if _, err := s.Handle(1, 101, EnableProxy, validProxy); !errors.Is(err, failed) {
		t.Fatalf("new write: %v", err)
	}
	p.clearErr = nil
	if err := s.RecoverProxy(false); err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(p.calls, []string{"clear", "clear", "clear"}) {
		t.Fatalf("lost the original proxy settings %v", p.calls)
	}
	p.enableErr = failed
	if _, err := s.Handle(2, 101, EnableProxy, validProxy); !errors.Is(err, failed) {
		t.Fatalf("failed enable: %v", err)
	}
	p.enableErr = nil
	if _, err := s.Handle(3, 101, EnableProxy, validProxy); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Handle(2, 0, Release, nil); err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(p.calls[3:], []string{"enable", "clear", "enable"}) {
		t.Fatalf("wrong recovery order %v", p.calls)
	}
	p.clearErr = failed
	if _, err := s.Handle(3, 0, Release, nil); !errors.Is(err, failed) {
		t.Fatalf("release: %v", err)
	}
	p.clearErr = nil
	if err := s.RecoverProxy(false); err != nil {
		t.Fatal(err)
	}
	if !s.StopIfIdle(time.Now().Add(time.Hour)) {
		t.Fatal("recovered helper did not idle")
	}
}

func TestNetworkShutdownReleasesBothLeases(t *testing.T) {
	s, p, d := testNetworkServer()
	if _, err := s.Handle(1, 101, Prepare, []byte(`{"MTU":1500}`)); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Handle(2, 101, EnableProxy, validProxy); err != nil {
		t.Fatal(err)
	}
	if err := s.Shutdown(); err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(p.calls, []string{"enable", "clear"}) || !slices.Contains(d.log, "close") {
		t.Fatalf("leaked leases %v %v", d.log, p.calls)
	}
	if _, err := s.Handle(3, 101, EnableProxy, validProxy); err == nil {
		t.Fatal("acquired after shutdown")
	}
}
