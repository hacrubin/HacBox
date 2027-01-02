//go:build darwin && cgo

package engine

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"os/exec"
	"syscall"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	"golang.org/x/sys/unix"
)

type macProcessTestRouter struct {
	adapter.Router
	enabled bool
}

func (r macProcessTestRouter) NeedFindProcess() bool { return r.enabled }

func TestMacClientOwnerExternalTCP(t *testing.T) {
	// Exercise a different process. A same-process loopback client succeeds
	// even on kernels that hide other processes from net.inet.tcp.pcblist_n.
	router := &macClientRouter{Router: macProcessTestRouter{enabled: true}}
	check := make(chan *adapter.ConnectionOwner, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		source := netip.MustParseAddrPort(req.RemoteAddr)
		listener := req.Context().Value(http.LocalAddrContextKey).(*net.TCPAddr).AddrPort()
		metadata := adapter.InboundContext{
			Source: M.SocksaddrFromNetIP(source), OriginDestination: M.SocksaddrFromNetIP(listener),
			Destination: M.Socksaddr{Fqdn: "example.invalid", Port: 80},
		}
		router.identify(&metadata, "tcp")
		check <- metadata.ProcessInfo
		fmt.Fprint(w, "local")
	}))
	defer server.Close()
	for i := 0; i < 2; i++ {
		cmd := exec.CommandContext(t.Context(), "/usr/bin/curl", "--disable", "--silent", "--fail", "--max-time", "5", "--noproxy", "*", server.URL)
		if out, err := cmd.Output(); err != nil || string(out) != "local" {
			t.Fatalf("loopback curl returned %q, %v", out, err)
		}
		owner := <-check
		if owner == nil || owner.ProcessPath != "/usr/bin/curl" || owner.ProcessID != uint32(cmd.Process.Pid) || owner.UserId != int32(os.Geteuid()) {
			t.Fatalf("curl pid %d: unexpected owner %+v", cmd.Process.Pid, owner)
		}
	}
}

func TestMacSocketOwnerChecksLiveTuple(t *testing.T) {
	for _, addr := range []string{"127.0.0.1:0", "[::1]:0"} {
		t.Run(addr, func(t *testing.T) {
			listener, err := net.Listen("tcp", addr)
			if err != nil {
				t.Fatal(err)
			}
			defer listener.Close()
			client, err := net.DialTimeout("tcp", listener.Addr().String(), time.Second)
			if err != nil {
				t.Fatal(err)
			}
			defer client.Close()
			source := client.LocalAddr().(*net.TCPAddr).AddrPort()
			peer := client.RemoteAddr().(*net.TCPAddr).AddrPort()
			finder := new(macSocketFinder)
			if info := finder.find("tcp", source, peer); info == nil || info.ProcessID != uint32(os.Getpid()) {
				t.Fatalf("expected the test process, got %+v", info)
			}
			if info := finder.find("tcp", source, netip.AddrPortFrom(peer.Addr(), 1)); info != nil {
				t.Fatalf("claimed a different destination: %+v", info)
			}
			client.Close()
			if info := finder.find("tcp", source, peer); info != nil {
				t.Fatalf("claimed a closed socket: %+v", info)
			}
		})
	}
}

func TestMacSocketOwnerUDP(t *testing.T) {
	receiver, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer receiver.Close()
	peer := receiver.LocalAddr().(*net.UDPAddr)
	for _, connected := range []bool{true, false} {
		var sender *net.UDPConn
		if connected {
			sender, err = net.DialUDP("udp4", nil, peer)
		} else {
			sender, err = net.ListenUDP("udp4", nil)
		}
		if err != nil {
			t.Fatal(err)
		}
		defer sender.Close()
		if connected {
			_, err = sender.Write([]byte("test"))
		} else {
			_, err = sender.WriteToUDP([]byte("test"), peer)
		}
		if err != nil {
			t.Fatal(err)
		}
		receiver.SetReadDeadline(time.Now().Add(time.Second))
		_, source, err := receiver.ReadFromUDPAddrPort(make([]byte, 4))
		if err != nil {
			t.Fatal(err)
		}
		finder := new(macSocketFinder)
		if info := finder.find("udp", source, peer.AddrPort()); info == nil || info.ProcessID != uint32(os.Getpid()) {
			t.Fatalf("connected=%v: expected the test process, got %+v", connected, info)
		}
		if connected {
			if info := finder.find("udp", source, netip.MustParseAddrPort("127.0.0.1:1")); info != nil {
				t.Fatalf("claimed another UDP peer: %+v", info)
			}
		}
	}
}

func TestMacClientOwnerScope(t *testing.T) {
	router := &macClientRouter{Router: macProcessTestRouter{enabled: true}}
	metadata := adapter.InboundContext{
		Source:      M.SocksaddrFromNetIP(netip.MustParseAddrPort("192.0.2.55:54001")),
		Destination: M.SocksaddrFromNetIP(netip.MustParseAddrPort("127.0.0.1:2080")),
	}
	router.identify(&metadata, "tcp")
	if metadata.ProcessInfo != nil {
		t.Fatal("ran a local process lookup for a LAN client")
	}
	metadata.Source = M.SocksaddrFromNetIP(netip.MustParseAddrPort("127.0.0.1:54001"))
	trusted := &adapter.ConnectionOwner{ProcessID: 12}
	metadata.ProcessInfo = trusted
	router.identify(&metadata, "tcp")
	if metadata.ProcessInfo != trusted {
		t.Fatal("overrode an existing process attribution")
	}
	router.Router = macProcessTestRouter{}
	metadata.ProcessInfo = nil
	router.identify(&metadata, "tcp")
	if metadata.ProcessInfo != nil {
		t.Fatal("ignored disabled process lookup")
	}
}

func TestMacClientOwnerTunnelSource(t *testing.T) {
	inbound := macClientInbound(func(_ context.Context, router adapter.Router, _ log.ContextLogger, _ string, _ option.TunInboundOptions) (adapter.Inbound, error) {
		local := router.(*macClientRouter)
		if !local.isLocal(netip.MustParseAddr("172.19.0.1")) || local.isLocal(netip.MustParseAddr("172.19.0.2")) {
			t.Fatal("unexpected TUN address scope")
		}
		return nil, nil
	})
	_, err := inbound(t.Context(), macProcessTestRouter{enabled: true}, nil, "tun-in", option.TunInboundOptions{
		Address: []netip.Prefix{netip.MustParsePrefix("172.19.0.1/30")},
	})
	if err != nil {
		t.Fatal(err)
	}
}

func TestMacSocketOwnerRejectsReusableUDP(t *testing.T) {
	cfg := net.ListenConfig{Control: func(_, _ string, c syscall.RawConn) error {
		var err error
		if controlErr := c.Control(func(fd uintptr) {
			err = unix.SetsockoptInt(int(fd), unix.SOL_SOCKET, unix.SO_REUSEPORT, 1)
		}); controlErr != nil {
			return controlErr
		}
		return err
	}}
	socket, err := cfg.ListenPacket(t.Context(), "udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer socket.Close()
	source := socket.LocalAddr().(*net.UDPAddr).AddrPort()
	router := &macClientRouter{Router: macProcessTestRouter{enabled: true}}
	metadata := adapter.InboundContext{
		Source:      M.SocksaddrFromNetIP(source),
		Destination: M.SocksaddrFromNetIP(netip.MustParseAddrPort("127.0.0.1:2080")),
	}
	router.identify(&metadata, "udp")
	if owner := metadata.ProcessInfo; owner == nil || owner.UserId != -1 || owner.ProcessPath != "" || owner.ProcessID != 0 {
		t.Fatalf("expected explicit unknown owner for a reusable socket, got %+v", owner)
	}
}
