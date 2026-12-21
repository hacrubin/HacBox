package engine

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/winbridge"
	M "github.com/sagernet/sing/common/metadata"
)

// Exercise the same mixed inbound as the bridge, with a loopback-only
// destination. A positive control distinguishes a rule hit from a dead relay.
func TestBridgeUDPRouting(t *testing.T) {
	listen := func() *net.UDPConn {
		t.Helper()
		c, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { c.Close() })
		return c
	}
	allowed, blocked := listen(), listen()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	ln.Close()

	e := New(t.TempDir(), t.TempDir())
	cfg := fmt.Sprintf(`{
		"inbounds": [{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":%d}],
		"outbounds": [{"type":"direct","tag":"proxy"}],
		"route": {"rules":[{"network":"udp","port":%d,"action":"reject","no_drop":true}]}
	}`, port, blocked.LocalAddr().(*net.UDPAddr).Port)
	if err := e.Start(cfg); err != nil {
		t.Fatal(err)
	}
	defer e.Stop()

	d := winbridge.MixedUDPDialer(port)
	for _, target := range []*net.UDPConn{allowed, blocked} {
		dst := target.LocalAddr()
		c, err := d.ListenPacket(context.Background(), M.SocksaddrFromNet(dst))
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		if _, err := c.WriteTo([]byte("ping"), dst); err != nil {
			t.Fatal(err)
		}
		wait := 2 * time.Second
		if target == blocked {
			wait = 300 * time.Millisecond
		}
		_ = target.SetReadDeadline(time.Now().Add(wait))
		var buf [128]byte
		n, peer, err := target.ReadFromUDP(buf[:])
		if target == blocked {
			if !errors.Is(err, os.ErrDeadlineExceeded) {
				t.Fatalf("rejected UDP reached listener: n=%d err=%v", n, err)
			}
			continue
		}
		if err != nil || string(buf[:n]) != "ping" {
			t.Fatalf("allowed request: %q %v", buf[:n], err)
		}
		if _, err := target.WriteToUDP([]byte("pong"), peer); err != nil {
			t.Fatal(err)
		}
		_ = c.SetReadDeadline(time.Now().Add(wait))
		n, from, err := c.ReadFrom(buf[:])
		if err != nil || from.String() != dst.String() || string(buf[:n]) != "pong" {
			t.Fatalf("reply: %v %q %v", from, buf[:n], err)
		}
	}
}
