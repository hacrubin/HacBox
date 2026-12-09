package mieruoutbound_test

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net"
	"testing"
	"time"

	mierucommon "github.com/enfein/mieru/v3/apis/common"
	mierumodel "github.com/enfein/mieru/v3/apis/model"
	mieruserver "github.com/enfein/mieru/v3/apis/server"
	mierupb "github.com/enfein/mieru/v3/pkg/appctl/appctlpb"
	"github.com/hacrubin/hacbox/core-shared/outboundgroup"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/include"
	"github.com/sagernet/sing-box/option"
	singjson "github.com/sagernet/sing/common/json"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service/pause"
	"google.golang.org/protobuf/proto"
)

func reservePort(t *testing.T, network string) int {
	t.Helper()
	if network == "udp" {
		pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		port := pc.LocalAddr().(*net.UDPAddr).Port
		_ = pc.Close()
		return port
	}
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()
	return port
}

func newTestBox(t *testing.T, doc map[string]any) *box.Box {
	t.Helper()
	raw, err := json.Marshal(doc)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	ctx = pause.WithDefaultManager(ctx)
	ctx = box.Context(
		ctx,
		include.InboundRegistry(),
		outboundgroup.NewOutboundRegistry(),
		include.EndpointRegistry(),
		include.DNSTransportRegistry(),
		include.ServiceRegistry(),
		include.CertificateProviderRegistry(),
	)
	opts, err := singjson.UnmarshalExtendedContext[option.Options](ctx, raw)
	if err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	inst, err := box.New(box.Options{Context: ctx, Options: opts})
	if err != nil {
		t.Fatalf("box.New: %v", err)
	}
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		t.Fatalf("box.Start: %v", err)
	}
	t.Cleanup(func() { _ = inst.Close() })
	return inst
}

func startMieruEchoServer(t *testing.T, transport mierupb.TransportProtocol, port int, user, pass string) {
	t.Helper()
	srv := mieruserver.NewServer()
	err := srv.Store(&mieruserver.ServerConfig{
		Config: &mierupb.ServerConfig{
			PortBindings: []*mierupb.PortBinding{
				{
					Port:     proto.Int32(int32(port)),
					Protocol: transport.Enum(),
				},
			},
			Users: []*mierupb.User{
				{
					Name:     proto.String(user),
					Password: proto.String(pass),
				},
			},
			Mtu: proto.Int32(1400),
		},
	})
	if err != nil {
		t.Fatalf("mieru server Store: %v", err)
	}
	if err := srv.Start(); err != nil {
		t.Fatalf("mieru server Start: %v", err)
	}
	t.Cleanup(func() { _ = srv.Stop() })

	go func() {
		for {
			conn, req, err := srv.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				resp := &mierumodel.Response{
					Reply:    0x00,
					BindAddr: mierumodel.AddrSpec{IP: net.IPv4zero, Port: 0},
				}
				if err := resp.WriteToSocks5(conn); err != nil {
					return
				}
				if req.Command == 3 { // SOCKS5 UDP ASSOCIATE
					pkt := mierucommon.NewUDPAssociateWrapper(
						mierucommon.NewPacketOverStreamTunnel(conn),
						mierucommon.UDPAssociateReadFromFQDN{},
					)
					buf := make([]byte, 4096)
					for {
						n, dst, err := pkt.ReadFrom(buf)
						if err != nil {
							return
						}
						if _, err := pkt.WriteTo(buf[:n], dst); err != nil {
							return
						}
					}
				}
				_, _ = io.Copy(conn, conn)
			}()
		}
	}()
}

func TestMieruOutboundTCPAndUDPTransports(t *testing.T) {
	for _, tc := range []struct {
		name      string
		transport string
		pbProto   mierupb.TransportProtocol
		netKind   string
	}{
		{"TCP", "TCP", mierupb.TransportProtocol_TCP, "tcp"},
		{"UDP", "UDP", mierupb.TransportProtocol_UDP, "udp"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			port := reservePort(t, tc.netKind)
			startMieruEchoServer(t, tc.pbProto, port, "alice", "mieru-secret-password")

			clientBox := newTestBox(t, map[string]any{
				"log": map[string]any{"disabled": true},
				"outbounds": []any{
					map[string]any{
						"type":           "mieru",
						"tag":            "mieru-out",
						"server":         "127.0.0.1",
						"server_port":    port,
						"transport":      tc.transport,
						"username":       "alice",
						"password":       "mieru-secret-password",
						"multiplexing":   "MULTIPLEXING_LOW",
						"handshake_mode": "HANDSHAKE_STANDARD",
					},
				},
			})

			out, ok := clientBox.Outbound().Outbound("mieru-out")
			if !ok {
				t.Fatal("missing mieru-out")
			}

			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()

			// 1. TCP tunnel echo through Mieru
			conn, err := out.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddrHostPort("example.com", 443))
			if err != nil {
				t.Fatalf("DialContext TCP: %v", err)
			}
			payload := []byte("hello-mieru-tcp-" + tc.name)
			if _, err := conn.Write(payload); err != nil {
				t.Fatalf("Write TCP: %v", err)
			}
			got := make([]byte, len(payload))
			if _, err := io.ReadFull(conn, got); err != nil {
				t.Fatalf("ReadFull TCP: %v", err)
			}
			_ = conn.Close()
			if !bytes.Equal(got, payload) {
				t.Fatalf("TCP mismatch: got %q want %q", got, payload)
			}

			// 2. UDP tunnel echo through Mieru
			pc, err := out.ListenPacket(ctx, M.ParseSocksaddrHostPort("1.1.1.1", 53))
			if err != nil {
				t.Fatalf("ListenPacket UDP: %v", err)
			}
			defer pc.Close()
			_ = pc.SetDeadline(time.Now().Add(8 * time.Second))
			udpMsg := []byte("hello-mieru-udp-" + tc.name)
			if _, err := pc.WriteTo(udpMsg, &net.UDPAddr{IP: net.IPv4(1, 1, 1, 1), Port: 53}); err != nil {
				t.Fatalf("WriteTo UDP: %v", err)
			}
			rbuf := make([]byte, 512)
			n, _, err := pc.ReadFrom(rbuf)
			if err != nil {
				t.Fatalf("ReadFrom UDP: %v", err)
			}
			if !bytes.Equal(rbuf[:n], udpMsg) {
				t.Fatalf("UDP mismatch: got %q want %q", rbuf[:n], udpMsg)
			}
		})
	}
}
