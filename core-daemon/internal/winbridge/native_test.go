package winbridge

import (
	"bytes"
	"crypto/tls"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"reflect"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestNativeContracts(t *testing.T) {
	for _, tc := range []struct {
		status string
		ok     bool
	}{
		{"", false}, {"CapEff: 00001000", false}, {"CapEff: 000000c000001000", true}, {"CapEff: 00201000", true}, {"CapEff: 00200000", false}, {"CapEff: invalid", false},
	} {
		if (checkLinuxCaps(tc.status) == nil) != tc.ok {
			t.Errorf("unexpected capabilities: %s", tc.status)
		}
	}
	if v, err := startTicks("42 (a b) c) S 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 999"); err != nil || v != 999 {
		t.Fatal(v, err)
	}
	if _, err := startTicks("broken"); err == nil {
		t.Error("accepted truncated stat")
	}
	m := newProcessMatcher(false, []model.PerAppEntry{{Enabled: true, MatchMode: model.MatchModeProcessName, Pattern: "editor"}})
	if !m.permits(42, 41, "/opt/editor") || m.permits(41, 41, "/opt/editor") || m.permits(42, 41, "/opt/other") {
		t.Fatal("shared cgroup membership affected owner selection")
	}
	if binary.Size(hookConfig{}) != 160 || binary.Size(originalTarget{}) != 40 || binary.Size(processID{}) != 32 || binary.Size(routeKey{}) != 16 {
		t.Fatal("hook layouts drifted")
	}
	dest := originalTarget{Port: 0xbb01, Addr: [16]byte{192, 0, 2, 5}, Cookie: 1}
	if got, err := dest.destination(2); err != nil || got.String() != "192.0.2.5:443" {
		t.Fatal(got, err)
	}
	dest.Addr[0] = 127
	if _, err := dest.destination(2); err == nil {
		t.Fatal("loopback route accepted")
	}
}

type closeFunc func() error

func (f closeFunc) Close() error { return f() }

func TestPartialAttachCleanup(t *testing.T) {
	var r resources
	var calls []int
	failure := errors.New("close failed")
	for i := range 4 {
		r.add(closeFunc(func() error {
			calls = append(calls, i)
			if i == 2 {
				return failure
			}
			return nil
		}))
	}
	if !errors.Is(r.close(), failure) || r.close() != nil || !reflect.DeepEqual(calls, []int{3, 2, 1, 0}) {
		t.Fatal(calls)
	}
}

func TestSegmentedHelloReplay(t *testing.T) {
	// Capture the real Go ClientHello offline, then split the handshake header
	// and key share across TLS records and TCP reads.
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	go func() { _ = tls.Client(a, &tls.Config{ServerName: "relay.invalid"}).Handshake() }()
	_ = b.SetDeadline(time.Now().Add(2 * time.Second))
	hdr := make([]byte, 5)
	if _, err := io.ReadFull(b, hdr); err != nil {
		t.Fatal(err)
	}
	data := make([]byte, binary.BigEndian.Uint16(hdr[3:]))
	if _, err := io.ReadFull(b, data); err != nil {
		t.Fatal(err)
	}
	var raw []byte
	for _, chunk := range [][]byte{data[:2], data[2:50], data[50:]} {
		binary.BigEndian.PutUint16(hdr[3:], uint16(len(chunk)))
		raw = append(raw, hdr...)
		raw = append(raw, chunk...)
	}
	for _, wire := range [][]byte{raw, []byte("GET / HTTP/1.1\r\nHost: relay.invalid:80\r\n\r\n")} {
		left, right := net.Pipe()
		go func() {
			defer left.Close()
			for _, p := range [][]byte{wire[:1], wire[1:6], wire[6:]} {
				_, _ = left.Write(p)
			}
		}()
		host, got := peekClientDomain(right, time.Second)
		right.Close()
		if host != "relay.invalid" || !bytes.Equal(wire, got) {
			t.Fatalf("host %q, replay %d/%d bytes", host, len(got), len(wire))
		}
	}
}

func TestBufferBudget(t *testing.T) {
	p := newBufferPool(2048, 1)
	first := p.take(0)
	overflow := p.take(1024)
	if cap(first) != p.size || cap(overflow) == p.size {
		t.Fatal("overflow must be unpooled")
	}
	p.put(overflow)
	p.put(first)
	for range 32 {
		b := p.take(2048)
		b[len(b)-1] = 42
		p.put(b)
	}
}
