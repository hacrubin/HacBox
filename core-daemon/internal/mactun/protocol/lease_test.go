package protocol

import (
	"encoding/json"
	"errors"
	"net/netip"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestRequestIsBounded(t *testing.T) {
	for _, payload := range []string{
		"", "{}", "{\"MTU\":1279}", "{\"MTU\":9001}", "{\"MTU\":1500}{}",
		"{\"MTU\":1500,\"name\":\"en0\"}", "{\"MTU\":1500,\"command\":\"unknown\"}",
		"{\"MTU\":1500,\"DNS\":\"1.2.3.4\"}", strings.Repeat(" ", MaxPayload+1),
	} {
		if _, err := Decode([]byte(payload)); err == nil {
			t.Fatalf("accepted malformed payload %q", payload)
		}
	}
	for _, prefix := range []string{"0.0.0.0/0", "::/0", "fdfe:dcba:9877::2/128", "172.19.0.0/16", "192.168.0.1/16", "::ffff:1.2.3.4/128"} {
		cfg := Config{MTU: 1500, IPv6: true, Exclude: []netip.Prefix{netip.MustParsePrefix(prefix)}}
		if err := cfg.Validate(); err == nil {
			t.Fatalf("accepted %s", prefix)
		}
	}
	if err := (Config{MTU: 1500, Exclude: make([]netip.Prefix, MaxExclusions+1)}).Validate(); err == nil {
		t.Fatal("unbounded route exclusions")
	}
}

func TestSplitRouteCoverage(t *testing.T) {
	for _, v6 := range []bool{false, true} {
		cfg := Config{MTU: 1280, IPv6: v6, Exclude: []netip.Prefix{netip.MustParsePrefix("192.168.0.0/16"), netip.MustParsePrefix("10.0.0.0/8")}}
		list, err := cfg.Routes()
		if err != nil {
			t.Fatal(err)
		}
		for _, p := range list {
			if p.Bits() == 0 {
				t.Fatal("physical default would be replaced")
			}
		}
		for raw, want := range map[string]bool{
			"192.168.1.5": false, "10.2.0.1": false, "1.1.1.1": true, "198.18.0.1": true, "172.19.0.2": true,
			"2001:db8:2::4": v6, "fdfe:dcba:9877::2": v6, "::1": false,
		} {
			addr := netip.MustParseAddr(raw)
			got := slices.ContainsFunc(list, func(p netip.Prefix) bool { return p.Contains(addr) })
			if got != want {
				t.Fatalf("unexpected route for %s, IPv6 enabled=%v: %v", raw, v6, list)
			}
		}
	}
}

type fakeDevice struct {
	step string
	log  []string
	dns  map[string]string
}

func (*fakeDevice) Descriptor() int { return 42 }
func (d *fakeDevice) AddRoutes([]netip.Prefix) error {
	d.log = append(d.log, "route")
	if d.step == "route" {
		return errors.New("collision")
	}
	return nil
}
func (d *fakeDevice) PublishDNS() error {
	d.log = append(d.log, "dns")
	if d.step == "dns" || d.dns["helper"] != "" {
		return errors.New("occupied DNS session")
	}
	d.dns["helper"] = "our lease"
	return nil
}
func (d *fakeDevice) Close() error {
	d.log = append(d.log, "close")
	if d.dns["helper"] == "our lease" {
		delete(d.dns, "helper")
	}
	return nil
}

func (d *fakeDevice) Check() error {
	if d.dns["helper"] != "our lease" {
		return errors.New("temporary DNS changed")
	}
	return nil
}

func TestLeaseHealthLossKeepsForeignResolvers(t *testing.T) {
	s, d := fakeServer("")
	raw, _ := json.Marshal(Config{MTU: 1500})
	if _, err := s.Handle(1, 101, Prepare, raw); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Handle(1, 101, Activate, nil); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Handle(2, 101, Check, nil); err == nil {
		t.Fatal("foreign lease health check accepted")
	}
	if _, err := s.Handle(1, 101, Check, nil); err != nil {
		t.Fatal(err)
	}
	d.dns["helper"] = "other VPN"
	if _, err := s.Handle(1, 101, Check, nil); err == nil {
		t.Fatal("missed DNS ownership loss")
	}
	if s.active || d.dns["helper"] != "other VPN" || d.dns["system"] != "user" || d.dns["corporate"] != "vpn" {
		t.Fatalf("failed to release only our state: %+v", d)
	}
}

func fakeServer(step string) (*Server, *fakeDevice) {
	device := &fakeDevice{step: step, dns: map[string]string{"system": "user", "corporate": "vpn"}}
	return &Server{Open: func(Config) (Device, error) {
		device.log = append(device.log, "open")
		if step == "open" {
			return nil, errors.New("denied")
		}
		return device, nil
	}}, device
}

func TestRollbackOnPartialFailure(t *testing.T) {
	request, _ := json.Marshal(Config{MTU: 1500})
	for _, tc := range []struct {
		failed string
		want   []string
	}{
		{"open", []string{"open"}},
		{"route", []string{"open", "route", "close"}},
		{"dns", []string{"open", "route", "dns", "close"}},
		{"", []string{"open", "route", "dns", "close"}},
	} {
		s, d := fakeServer(tc.failed)
		fd, err := s.Handle(1, 101, Prepare, request)
		if err == nil {
			if fd != 42 || !slices.Equal(d.log, []string{"open"}) {
				t.Fatalf("early interception: %v", d.log)
			}
			_, err = s.Handle(1, 101, Activate, nil)
		}
		if (err != nil) != (tc.failed != "") {
			t.Fatalf("%s: %v", tc.failed, err)
		}
		_, _ = s.Handle(1, 101, Release, nil)
		_, _ = s.Handle(1, 101, Release, nil)
		if !slices.Equal(d.log, tc.want) || len(d.dns) != 2 || d.dns["system"] != "user" || d.dns["corporate"] != "vpn" {
			t.Fatalf("unexpected rollback after %s: %v, %v", tc.failed, d.log, d.dns)
		}
	}
}

func TestConnectionOwnsLease(t *testing.T) {
	s, d := fakeServer("")
	raw, _ := json.Marshal(Config{MTU: 9000})
	if _, err := s.Handle(1, 101, Activate, nil); err == nil {
		t.Fatal("activate without a lease")
	}
	if _, err := s.Handle(1, 101, Prepare, raw); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Handle(2, 101, Prepare, raw); err == nil {
		t.Fatal("concurrent lease")
	}
	if _, err := s.Handle(2, 101, Activate, nil); err == nil {
		t.Fatal("foreign activation")
	}
	if _, err := s.Handle(1, 101, Release, nil); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Handle(2, 101, Prepare, raw); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Handle(2, 101, Activate, nil); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Handle(2, 101, Activate, nil); err == nil {
		t.Fatal("duplicate activation")
	}
	_, _ = s.Handle(1, 101, Release, nil)
	if !s.active || s.owner != 2 {
		t.Fatal("a stale disconnect released the new owner")
	}
	d.dns["helper"] = "replacement"
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Go(func() { _, _ = s.Handle(2, 101, Release, nil) })
		wg.Go(func() { _ = s.Shutdown() })
	}
	wg.Wait()
	if !slices.Equal(d.log, []string{"open", "close", "open", "route", "dns", "close"}) || d.dns["helper"] != "replacement" {
		t.Fatalf("double release or overwritten replacement: %+v", d)
	}
	if _, err := s.Handle(3, 101, Prepare, raw); err == nil {
		t.Fatal("accepted lease after shutdown")
	}
}

func TestInvalidPeerAndCommandsNeverOpenDevice(t *testing.T) {
	s, d := fakeServer("")
	for _, op := range []int{Ping, Prepare, Release, Activate, 0, 5} {
		if _, err := s.Handle(0, 101, op, nil); err == nil {
			t.Fatalf("accepted unauthenticated op %d", op)
		}
		if _, err := s.Handle(1, 101, op, []byte("invalid")); err == nil {
			t.Fatalf("accepted bad payload for op %d", op)
		}
	}
	if len(d.log) != 0 {
		t.Fatal("opened device for invalid peer")
	}
}

func TestLaunchDaemonIdleExitRespectsPreparedLease(t *testing.T) {
	s, _ := fakeServer("")
	raw, _ := json.Marshal(Config{MTU: 1500})
	if _, err := s.Handle(1, 101, Prepare, raw); err != nil {
		t.Fatal(err)
	}
	if s.StopIfIdle(time.Now().Add(time.Hour)) {
		t.Fatal("retired a prepared descriptor")
	}
	if _, err := s.Handle(1, 101, Activate, nil); err != nil {
		t.Fatal(err)
	}
	if s.StopIfIdle(time.Now().Add(time.Hour)) {
		t.Fatal("retired an active descriptor")
	}
	if _, err := s.Handle(1, 101, Release, nil); err != nil {
		t.Fatal(err)
	}
	if s.StopIfIdle(time.Now().Add(-time.Hour)) {
		t.Fatal("ignored recent requests")
	}
	if !s.StopIfIdle(time.Now().Add(time.Hour)) {
		t.Fatal("idle service stayed resident")
	}
	if _, err := s.Handle(2, 101, Prepare, raw); err == nil {
		t.Fatal("accepted a lease during exit")
	}
}
