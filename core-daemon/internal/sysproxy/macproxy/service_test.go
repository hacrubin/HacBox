package macproxy

import (
	"encoding/json"
	"errors"
	"maps"
	"os"
	"reflect"
	"runtime"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/mactun/protocol"
	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy/proxyerr"
)

// Exercise the real dispatch and both managers, replacing only XPC transport
// and the native system preferences. Client and service use different journals.
type testSession struct {
	server    *protocol.Server
	connected bool
}

func (c *testSession) request(op, port int, bypass []string) error {
	msg, err := json.Marshal(protocol.ProxyConfig{Port: port, Bypass: bypass})
	if err != nil {
		return err
	}
	_, err = c.server.Handle(1, 101, op, msg)
	return err
}
func (c *testSession) acquire(port int, bypass []string) (Session, error) {
	if err := c.request(protocol.EnableProxy, port, bypass); err != nil {
		return nil, err
	}
	c.connected = true
	return c, nil
}
func (c *testSession) Alive() bool { return c.connected }
func (c *testSession) Refresh(port int, bypass []string) error {
	return c.request(protocol.RefreshProxy, port, bypass)
}
func (c *testSession) Close() error {
	if !c.connected {
		return nil
	}
	_, err := c.server.Handle(1, 101, protocol.Release, nil)
	c.connected = err != nil
	return err
}

func TestServiceOwnsJournalAndRestoresOnlyUnchangedPreferences(t *testing.T) {
	core, _ := fakeMacProxy(t)
	service, live := fakeMacProxy(t)
	original := maps.Clone(live)
	core.apply = func(map[string]macProxyChange) error { t.Fatal("core requested a second write"); return nil }
	c := &testSession{server: &protocol.Server{Proxy: service, OwnsListener: func(pid, port int) bool { return pid == 101 && port == 2080 }}}
	ctx := t.Context()
	bypass := []string{"localhost", "<local>", "*.example.org"}
	if err := core.EnableWithService(ctx, 2080, bypass, c.acquire); err != nil {
		t.Fatal(err)
	}
	if core.ActivePort() != 2080 || service.ActivePort() != 2080 {
		t.Fatal("missing active proxy")
	}
	if _, err := os.Stat(core.recordPath()); !os.IsNotExist(err) {
		t.Fatal("client has privileged recovery state")
	}
	if _, err := readMacProxyRecord(service.recordPath()); err != nil {
		t.Fatal(err)
	}
	if runtime.GOOS != "windows" {
		other, _ := fakeMacProxy(t)
		other.dir = core.dir
		if err := other.Enable(ctx, 3090, nil); !errors.Is(err, proxyerr.Deferred) {
			t.Fatalf("client lock not held: %v", err)
		}
	}
	if err := core.Clear(ctx, true, 2080); !errors.Is(err, proxyerr.Deferred) {
		t.Fatalf("stale recovery: %v", err)
	}
	if err := core.Clear(ctx, false, 2081); !errors.Is(err, proxyerr.Changed) {
		t.Fatalf("obsolete clear: %v", err)
	}
	if err := core.Refresh(ctx, 2080, bypass); err != nil {
		t.Fatal(err)
	}
	if err := core.Refresh(ctx, 2081, bypass); !errors.Is(err, proxyerr.Changed) {
		t.Fatalf("obsolete refresh: %v", err)
	}
	if err := core.Refresh(ctx, 2080, []string{"old.example.org"}); !errors.Is(err, proxyerr.Changed) {
		t.Fatalf("stale bypass list: %v", err)
	}
	live["wifi-id"].Proxy["HTTPProxy"] = "manual.example.org"
	if err := core.Refresh(ctx, 2080, bypass); !errors.Is(err, proxyerr.Changed) {
		t.Fatalf("overrode a user edit: %v", err)
	}
	if err := core.Clear(ctx, false, 2080); err != nil {
		t.Fatal(err)
	}
	if core.ActivePort() != 0 || service.ActivePort() != 0 || core.owner != nil || service.owner != nil {
		t.Fatal("held session after close")
	}
	if _, err := os.Stat(service.recordPath()); !os.IsNotExist(err) {
		t.Fatal("stale journal after restore")
	}
	want := original["wifi-id"].Proxy
	want["HTTPProxy"] = "manual.example.org"
	want["HTTPPort"] = 2080.0
	if !reflect.DeepEqual(live, original) {
		t.Fatalf("restore clobbered edits or did not restore PAC/bypass: %#v", live)
	}
}

func TestServiceRecoveryAfterClientOrServiceExit(t *testing.T) {
	for _, clientExit := range []bool{true, false} {
		core, _ := fakeMacProxy(t)
		service, live := fakeMacProxy(t)
		original := maps.Clone(live)
		c := &testSession{server: &protocol.Server{Proxy: service, OwnsListener: func(int, int) bool { return true }}}
		if err := core.EnableWithService(t.Context(), 2080, nil, c.acquire); err != nil {
			t.Fatal(err)
		}
		c.connected = false
		if clientExit {
			// The listener receives an invalidation even without a Close RPC.
			if _, err := c.server.Handle(1, 0, protocol.Release, nil); err != nil {
				t.Fatal(err)
			}
		} else {
			// Simulate launchd relaunch. Only the service journal remains.
			service.releaseOwner()
			service.active = 0
			restarted := &protocol.Server{Proxy: service}
			if err := restarted.RecoverProxy(true); err != nil {
				t.Fatal(err)
			}
		}
		if !reflect.DeepEqual(live, original) || core.ActivePort() != 0 || core.owner != nil {
			t.Fatalf("failed recovery, client exit=%v: %#v", clientExit, live)
		}
	}
}

func TestNoAuthorizationFallbackAfterServiceWrite(t *testing.T) {
	core, live := fakeMacProxy(t)
	original := maps.Clone(live)
	failure := errors.New("service request timed out")
	fail := func(int, []string) (Session, error) { return nil, failure }
	if err := core.EnableWithService(t.Context(), 2080, nil, fail); !errors.Is(err, failure) {
		t.Fatalf("lost service error: %v", err)
	}
	if !reflect.DeepEqual(live, original) || core.owner != nil {
		t.Fatal("replayed failed request directly")
	}
	// A missing or incompatible service is detected before any write.
	absent := func(int, []string) (Session, error) { return nil, nil }
	if err := core.EnableWithService(t.Context(), 2080, nil, absent); err != nil {
		t.Fatal(err)
	}
	if err := live["wifi-id"].Proxy.check(2080); err != nil {
		t.Fatal(err)
	}
	if err := core.Clear(t.Context(), false, 2080); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(live, original) {
		t.Fatal("direct fallback failed to restore")
	}
	t.Setenv("HACBOX_ISOLATED_DESKTOP", "1")
	if err := core.EnableWithService(t.Context(), 2080, nil, fail); !errors.Is(err, proxyerr.Isolated) {
		t.Fatal("contacted the service while isolated")
	}
}

func TestServiceReleaseFailureRetainsBothOwners(t *testing.T) {
	core, _ := fakeMacProxy(t)
	service, live := fakeMacProxy(t)
	before := maps.Clone(live)
	c := &testSession{server: &protocol.Server{Proxy: service, OwnsListener: func(int, int) bool { return true }}}
	if err := core.EnableWithService(t.Context(), 2080, nil, c.acquire); err != nil {
		t.Fatal(err)
	}
	apply := service.apply
	service.apply = func(map[string]macProxyChange) error { return errors.New("busy") }
	if err := core.Clear(t.Context(), false, 2080); err == nil || !c.connected || core.ActivePort() != 2080 || core.owner == nil {
		t.Fatal("lost live proxy on failed release")
	}
	service.apply = apply
	if err := c.server.RecoverProxy(false); err != nil || service.ActivePort() != 2080 {
		t.Fatalf("ticker stole a live session: %v", err)
	}
	if err := core.Clear(t.Context(), false, 2080); err != nil || !reflect.DeepEqual(live, before) || core.ActivePort() != 0 {
		t.Fatalf("retry failed: %v", err)
	}
}
