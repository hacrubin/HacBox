//go:build with_quic && with_gvisor

package masqueoutbound

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"testing"
	"time"
)

func TestResolveMasqueSNI(t *testing.T) {
	// Pinned WARP public key with domain server (e.g. engage.cloudflareclient.com) defaults to WARP SNI.
	if got := resolveMasqueSNI("", "engage.cloudflareclient.com", "PUBKEY"); got != DefaultCloudflareSNI {
		t.Fatalf("domain server with public_key: got %q want %q", got, DefaultCloudflareSNI)
	}
	// IP literal mistakenly placed in SNI is ignored in favor of WARP SNI.
	if got := resolveMasqueSNI("162.159.198.1", "162.159.198.1", "PUBKEY"); got != DefaultCloudflareSNI {
		t.Fatalf("IP SNI with public_key: got %q want %q", got, DefaultCloudflareSNI)
	}
	// Explicit domain SNI is honored verbatim.
	if got := resolveMasqueSNI("zero-trust-client.cloudflareclient.com", "162.159.198.1", "PUBKEY"); got != "zero-trust-client.cloudflareclient.com" {
		t.Fatalf("explicit SNI: got %q", got)
	}
	// Non-pinned standard MASQUE server uses domain server as SNI.
	if got := resolveMasqueSNI("", "masque.example", ""); got != "masque.example" {
		t.Fatalf("non-pinned domain server: got %q", got)
	}
	// Non-pinned IP server never emits illegal IP literal SNI.
	if got := resolveMasqueSNI("", "198.51.100.14", ""); got != "" {
		t.Fatalf("non-pinned IP server: got %q want empty", got)
	}
}

func TestPrepareOutgoingIPPacketTTLAndChecksum(t *testing.T) {
	// Minimal IPv4 packet (TTL=64)
	v4 := make([]byte, 28)
	v4[0] = 0x45
	binary.BigEndian.PutUint16(v4[2:4], uint16(len(v4)))
	v4[8] = 64
	v4[9] = 17
	copy(v4[12:16], []byte{172, 16, 0, 2})
	copy(v4[16:20], []byte{1, 1, 1, 1})
	binary.BigEndian.PutUint16(v4[10:12], computeIPv4HeaderChecksum(v4[:20]))

	out, ok := prepareOutgoingIPPacket(v4)
	if !ok {
		t.Fatal("expected valid IPv4 packet")
	}
	if out[8] != 63 {
		t.Fatalf("expected IPv4 TTL decremented to 63, got %d", out[8])
	}
	if v4[8] != 64 {
		t.Fatal("input packet must not be mutated in place")
	}
	if want := computeIPv4HeaderChecksum(out[:20]); binary.BigEndian.Uint16(out[10:12]) != want {
		t.Fatalf("invalid IPv4 header checksum after TTL decrement")
	}

	// TTL=1 must be dropped
	v4[8] = 1
	if _, ok := prepareOutgoingIPPacket(v4); ok {
		t.Fatal("expected IPv4 TTL<=1 to be dropped")
	}

	// Minimal IPv6 packet (Hop Limit=64)
	v6 := make([]byte, 48)
	v6[0] = 0x60
	v6[6] = 17
	v6[7] = 64
	out6, ok := prepareOutgoingIPPacket(v6)
	if !ok || out6[7] != 63 {
		t.Fatalf("expected IPv6 hop limit 63, got ok=%v hl=%d", ok, out6[7])
	}
	v6[7] = 1
	if _, ok := prepareOutgoingIPPacket(v6); ok {
		t.Fatal("expected IPv6 HopLimit<=1 to be dropped")
	}
}

func TestBuildICMPPacketTooBig(t *testing.T) {
	v4 := make([]byte, 40)
	v4[0] = 0x45
	binary.BigEndian.PutUint16(v4[2:4], 40)
	v4[8] = 64
	v4[9] = 6
	copy(v4[12:16], []byte{172, 16, 0, 2})
	copy(v4[16:20], []byte{198, 51, 100, 10})
	icmp4 := buildICMPPacketTooBig(v4, 1200)
	if len(icmp4) != 20+8+28 {
		t.Fatalf("unexpected ICMPv4 length: %d", len(icmp4))
	}
	if icmp4[9] != 1 || icmp4[20] != 3 || icmp4[21] != 4 {
		t.Fatalf("unexpected ICMPv4 header: proto=%d type=%d code=%d", icmp4[9], icmp4[20], icmp4[21])
	}
	if gotMTU := binary.BigEndian.Uint16(icmp4[26:28]); gotMTU != 1200 {
		t.Fatalf("ICMPv4 next-hop MTU=%d want 1200", gotMTU)
	}
	if internetChecksum(icmp4[20:]) != 0 {
		t.Fatal("ICMPv4 checksum verification failed")
	}

	v6 := make([]byte, 60)
	v6[0] = 0x60
	v6[6] = 6
	v6[7] = 64
	v6[8], v6[23] = 0x26, 0x02
	v6[24], v6[39] = 0x26, 0x01
	icmp6 := buildICMPPacketTooBig(v6, 1280)
	if len(icmp6) != 40+8+60 {
		t.Fatalf("unexpected ICMPv6 length: %d", len(icmp6))
	}
	if icmp6[6] != 58 || icmp6[40] != 2 || icmp6[41] != 0 {
		t.Fatalf("unexpected ICMPv6 header: next=%d type=%d code=%d", icmp6[6], icmp6[40], icmp6[41])
	}
	if gotMTU := binary.BigEndian.Uint32(icmp6[44:48]); gotMTU != 1280 {
		t.Fatalf("ICMPv6 MTU=%d want 1280", gotMTU)
	}
}

func TestRotatingClientCertRefreshesNearExpiry(t *testing.T) {
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	rot := &rotatingClientCert{priv: priv}
	c1, err := rot.get(nil)
	if err != nil {
		t.Fatal(err)
	}
	c2, err := rot.get(nil)
	if err != nil || c1 != c2 {
		t.Fatal("expected cached cert while fresh")
	}
	rot.expiresAt = time.Now().Add(2 * time.Hour)
	c3, err := rot.get(nil)
	if err != nil || c3 == c1 {
		t.Fatal("expected certificate rotation when <6h remaining")
	}
}

func TestLateHandshakeCannotReplaceNewAttempt(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	old := &dialAttempt{done: make(chan struct{}), cancel: cancel}
	h := &Outbound{dialing: old}
	h.InterfaceUpdated(ctx)
	if ctx.Err() == nil || h.dialing != nil {
		t.Fatal("pending dial not detached")
	}
	next := &dialAttempt{done: make(chan struct{})}
	h.dialing = next
	h.finishDial(context.Background(), old, nil, nil)
	if h.dialing != next || !errors.Is(old.err, context.Canceled) {
		t.Fatal("stale handshake took ownership")
	}
}
