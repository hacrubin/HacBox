//go:build with_quic && with_gvisor

package masqueoutbound_test

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/exec"
	"sync"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-shared/outboundgroup"
	"github.com/sagernet/gvisor/pkg/buffer"
	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/sagernet/gvisor/pkg/tcpip/header"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv4"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/tcp"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/udp"
	"github.com/sagernet/gvisor/pkg/waiter"
	"github.com/sagernet/quic-go"
	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/quic-go/quicvarint"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/include"
	"github.com/sagernet/sing-box/option"
	tun "github.com/sagernet/sing-tun"
	singjson "github.com/sagernet/sing/common/json"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service/pause"
	"golang.org/x/net/http2"
)

func generateECDSAPair(t *testing.T) (privB64, pubB64 string, tlsCert tls.Certificate) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	privDER, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	pubDER, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "masque.example"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
		DNSNames:     []string{"masque.example"},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: privDER})
	tlsCert, err = tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		t.Fatal(err)
	}
	return base64.StdEncoding.EncodeToString(privDER), base64.StdEncoding.EncodeToString(pubDER), tlsCert
}

type serverLink struct {
	mu         sync.RWMutex
	dispatcher stack.NetworkDispatcher
	sendIP     func(pkt []byte)
}

func (l *serverLink) MTU() uint32                                  { return 1280 }
func (l *serverLink) SetMTU(uint32)                                {}
func (l *serverLink) MaxHeaderLength() uint16                      { return 0 }
func (l *serverLink) LinkAddress() tcpip.LinkAddress               { return "" }
func (l *serverLink) SetLinkAddress(tcpip.LinkAddress)             {}
func (l *serverLink) Capabilities() stack.LinkEndpointCapabilities { return stack.CapabilityNone }
func (l *serverLink) Attach(d stack.NetworkDispatcher) {
	l.mu.Lock()
	l.dispatcher = d
	l.mu.Unlock()
}
func (l *serverLink) IsAttached() bool {
	l.mu.RLock()
	ok := l.dispatcher != nil
	l.mu.RUnlock()
	return ok
}
func (l *serverLink) Wait()                                   {}
func (l *serverLink) ARPHardwareType() header.ARPHardwareType { return header.ARPHardwareNone }
func (l *serverLink) AddHeader(*stack.PacketBuffer)           {}
func (l *serverLink) ParseHeader(*stack.PacketBuffer) bool    { return true }
func (l *serverLink) Close()                                  {}
func (l *serverLink) SetOnCloseAction(func())                 {}
func (l *serverLink) WritePackets(list stack.PacketBufferList) (int, tcpip.Error) {
	sent := 0
	for _, pb := range list.AsSlice() {
		v := pb.ToView()
		l.sendIP(append([]byte(nil), v.AsSlice()...))
		v.Release()
		sent++
	}
	return sent, nil
}
func (l *serverLink) inject(pkt []byte) {
	if len(pkt) < 1 || (pkt[0]>>4) != 4 {
		return
	}
	l.mu.RLock()
	d := l.dispatcher
	l.mu.RUnlock()
	if d == nil {
		return
	}
	pb := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(pkt)})
	d.DeliverNetworkPacket(header.IPv4ProtocolNumber, pb)
	pb.DecRef()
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

// startMasqueEchoServer runs a real RFC 9484 HTTP/3 CONNECT-IP server backed by gVisor,
// echoing all TCP streams and UDP datagrams sent to 198.51.100.10.
func startMasqueEchoServer(t *testing.T, srvCert tls.Certificate, enableDatagrams bool) int {
	return startMasqueEchoServerWithProto(t, srvCert, enableDatagrams, "connect-ip", http.StatusMethodNotAllowed, nil)
}

func startMasqueEchoServerWithProto(
	t *testing.T,
	srvCert tls.Certificate,
	enableDatagrams bool,
	expectedProto string,
	rejectStatus int,
	seenProtos *[]string,
) int {
	t.Helper()
	udpConn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = udpConn.Close() })

	var protoMu sync.Mutex
	srv := &http3.Server{
		EnableDatagrams: enableDatagrams,
		QUICConfig: &quic.Config{
			EnableDatagrams: enableDatagrams,
		},
		TLSConfig: &tls.Config{
			Certificates: []tls.Certificate{srvCert},
			NextProtos:   []string{http3.NextProtoH3},
		},
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if seenProtos != nil {
				protoMu.Lock()
				*seenProtos = append(*seenProtos, r.Proto)
				protoMu.Unlock()
			}
			if r.Method != http.MethodConnect || r.Proto != expectedProto {
				w.WriteHeader(rejectStatus)
				return
			}
			if ua := r.Header.Get("User-Agent"); ua != "" {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			w.Header().Set(http3.CapsuleProtocolHeader, "?1")
			w.WriteHeader(http.StatusOK)
			str := w.(http3.HTTPStreamer).HTTPStream()

			var writeMu sync.Mutex
			link := &serverLink{
				sendIP: func(pkt []byte) {
					payload := make([]byte, 1+len(pkt))
					payload[0] = 0x00
					copy(payload[1:], pkt)
					if enableDatagrams {
						if err := str.SendDatagram(payload); err == nil {
							return
						}
					}
					var capBuf bytes.Buffer
					_ = http3.WriteCapsule(&capBuf, 0x00, payload)
					writeMu.Lock()
					_, _ = str.Write(capBuf.Bytes())
					writeMu.Unlock()
				},
			}
			ipStack, err := tun.NewGVisorStackWithOptions(link, stack.NICOptions{}, true)
			if err != nil {
				return
			}
			defer ipStack.Close()
			peerIP := netip.MustParseAddr("198.51.100.10")
			_ = ipStack.AddProtocolAddress(tun.DefaultNIC, tcpip.ProtocolAddress{
				Protocol: ipv4.ProtocolNumber,
				AddressWithPrefix: tcpip.AddressWithPrefix{
					Address:   tun.AddressFromAddr(peerIP),
					PrefixLen: 32,
				},
			}, stack.AddressProperties{})

			// TCP echo handler on gVisor stack
			tcpFwd := tcp.NewForwarder(ipStack, 0, 16, func(req *tcp.ForwarderRequest) {
				var wq waiter.Queue
				ep, gErr := req.CreateEndpoint(&wq)
				if gErr != nil {
					req.Complete(true)
					return
				}
				req.Complete(false)
				c := gonet.NewTCPConn(&wq, ep)
				go func() {
					defer c.Close()
					_, _ = io.Copy(c, c)
				}()
			})
			ipStack.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpFwd.HandlePacket)

			// UDP echo handler on gVisor stack
			udpFwd := udp.NewForwarder(ipStack, func(req *udp.ForwarderRequest) bool {
				var wq waiter.Queue
				ep, gErr := req.CreateEndpoint(&wq)
				if gErr != nil {
					return false
				}
				c := gonet.NewUDPConn(&wq, ep)
				go func() {
					defer c.Close()
					buf := make([]byte, 2048)
					for {
						n, err := c.Read(buf)
						if err != nil {
							return
						}
						if _, err := c.Write(buf[:n]); err != nil {
							return
						}
					}
				}()
				return true
			})
			ipStack.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)

			if enableDatagrams {
				go func() {
					for {
						raw, err := str.ReceiveDatagram(r.Context())
						if err != nil {
							return
						}
						ctxID, n, err := quicvarint.Parse(raw)
						if err == nil && ctxID == 0 && n < len(raw) {
							link.inject(raw[n:])
						}
					}
				}()
			}

			parser := http3.NewCapsuleParser(str)
			for {
				ct, cr, err := parser.Next()
				if err != nil {
					return
				}
				data, err := io.ReadAll(io.LimitReader(cr, 65536))
				if err != nil {
					return
				}
				if ct == 0x00 {
					ctxID, n, err := quicvarint.Parse(data)
					if err == nil && ctxID == 0 && n < len(data) {
						link.inject(data[n:])
					}
				}
			}
		}),
	}
	go func() { _ = srv.Serve(udpConn) }()
	t.Cleanup(func() { _ = srv.Close() })
	return udpConn.LocalAddr().(*net.UDPAddr).Port
}

func TestMasqueOutboundDatagramAndCapsuleModes(t *testing.T) {
	clientPriv, _, _ := generateECDSAPair(t)
	_, srvPub, srvCert := generateECDSAPair(t)
	_, wrongPub, _ := generateECDSAPair(t)

	for _, tc := range []struct {
		name            string
		enableDatagrams bool
	}{
		{"QUICDatagram", true},
		{"CapsuleFallback", false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			port := startMasqueEchoServer(t, srvCert, tc.enableDatagrams)

			clientBox := newTestBox(t, map[string]any{
				"log": map[string]any{"disabled": true},
				"outbounds": []any{
					map[string]any{
						"type":               "masque",
						"tag":                "masque-ok",
						"server":             "127.0.0.1",
						"server_port":        port,
						"private_key":        clientPriv,
						"public_key":         srvPub,
						"local_address":      []string{"172.16.0.2/32"},
						"uri":                "https://masque.example/",
						"mtu":                1280,
						"congestion_control": "bbr",
						"tls": map[string]any{
							"enabled":     true,
							"server_name": "masque.example",
						},
					},
					map[string]any{
						"type":          "masque",
						"tag":           "masque-bad-key",
						"server":        "127.0.0.1",
						"server_port":   port,
						"private_key":   clientPriv,
						"public_key":    wrongPub,
						"local_address": []string{"172.16.0.2/32"},
						"uri":           "https://masque.example/",
						"tls": map[string]any{
							"enabled":     true,
							"server_name": "masque.example",
						},
					},
				},
			})

			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()

			out, ok := clientBox.Outbound().Outbound("masque-ok")
			if !ok {
				t.Fatal("missing masque-ok")
			}

			// 1. TCP echo through CONNECT-IP + gVisor
			conn, err := out.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddrHostPort("198.51.100.10", 8080))
			if err != nil {
				t.Fatalf("DialContext TCP (%s): %v", tc.name, err)
			}
			msg := []byte("hello-masque-connect-ip-tcp-" + tc.name)
			if _, err := conn.Write(msg); err != nil {
				t.Fatalf("Write TCP (%s): %v", tc.name, err)
			}
			got := make([]byte, len(msg))
			if _, err := io.ReadFull(conn, got); err != nil {
				t.Fatalf("ReadFull TCP (%s): %v", tc.name, err)
			}
			_ = conn.Close()
			if !bytes.Equal(got, msg) {
				t.Fatalf("TCP mismatch (%s): got %q want %q", tc.name, got, msg)
			}

			// 2. UDP echo through CONNECT-IP + gVisor
			pc, err := out.ListenPacket(ctx, M.ParseSocksaddrHostPort("198.51.100.10", 5353))
			if err != nil {
				t.Fatalf("ListenPacket UDP (%s): %v", tc.name, err)
			}
			defer pc.Close()
			_ = pc.SetDeadline(time.Now().Add(8 * time.Second))
			udpMsg := []byte("hello-masque-udp-" + tc.name)
			if _, err := pc.WriteTo(udpMsg, &net.UDPAddr{IP: net.IPv4(198, 51, 100, 10), Port: 5353}); err != nil {
				t.Fatalf("WriteTo UDP (%s): %v", tc.name, err)
			}
			rbuf := make([]byte, 512)
			n, _, err := pc.ReadFrom(rbuf)
			if err != nil {
				t.Fatalf("ReadFrom UDP (%s): %v", tc.name, err)
			}
			if !bytes.Equal(rbuf[:n], udpMsg) {
				t.Fatalf("UDP mismatch (%s): got %q want %q", tc.name, rbuf[:n], udpMsg)
			}

			// 3. Wrong pinned server public_key must fail TLS verification.
			badOut, _ := clientBox.Outbound().Outbound("masque-bad-key")
			if c, err := badOut.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddrHostPort("198.51.100.10", 8080)); err == nil {
				_ = c.Close()
				t.Fatal("expected wrong server public_key to fail")
			}
		})
	}
}

func startServfailDNSServer(t *testing.T) int {
	t.Helper()
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = pc.Close() })
	go func() {
		buf := make([]byte, 2048)
		for {
			n, addr, err := pc.ReadFrom(buf)
			if err != nil {
				return
			}
			if n < 12 {
				continue
			}
			// Walk first question so we emit a valid RFC 1035 SERVFAIL with 0 answers/additionals.
			idx := 12
			for idx < n && buf[idx] != 0 {
				idx += 1 + int(buf[idx])
			}
			if idx+5 > n {
				continue
			}
			resp := make([]byte, idx+5)
			copy(resp, buf[:idx+5])
			resp[2] = 0x80 | (buf[2] & 0x01)
			resp[3] = 0x82 // RA=1, RCODE=SERVFAIL
			resp[6], resp[7], resp[8], resp[9], resp[10], resp[11] = 0, 0, 0, 0, 0, 0
			_, _ = pc.WriteTo(resp, addr)
		}
	}()
	return pc.LocalAddr().(*net.UDPAddr).Port
}

func TestMasqueRejectsMITMLeafWithPinnedIntermediateAndNoSystemDNSFallback(t *testing.T) {
	clientPriv, _, _ := generateECDSAPair(t)
	_, pinnedPub, pinnedCert := generateECDSAPair(t)
	_, _, attackerCert := generateECDSAPair(t)

	// MITM presents its own attacker leaf cert + appends the real pinned cert as PeerCertificates[1].
	// Leaf-only pinning MUST reject this handshake!
	mitmChain := tls.Certificate{
		Certificate: [][]byte{attackerCert.Certificate[0], pinnedCert.Certificate[0]},
		PrivateKey:  attackerCert.PrivateKey,
	}
	mitmPort := startMasqueEchoServer(t, mitmChain, true)

	// Also start a legitimate server + failing DNS router to confirm resolveDest NEVER falls back to OS DNS.
	okPort := startMasqueEchoServer(t, pinnedCert, true)
	servfailPort := startServfailDNSServer(t)

	clientBox := newTestBox(t, map[string]any{
		"log": map[string]any{"disabled": true},
		"dns": map[string]any{
			"servers": []any{
				map[string]any{
					"type":        "udp",
					"tag":         "dns-fail",
					"server":      "127.0.0.1",
					"server_port": servfailPort,
				},
			},
			"final": "dns-fail",
		},
		"outbounds": []any{
			map[string]any{
				"type":          "masque",
				"tag":           "masque-mitm-check",
				"server":        "127.0.0.1",
				"server_port":   mitmPort,
				"private_key":   clientPriv,
				"public_key":    pinnedPub,
				"local_address": []string{"172.16.0.2/32"},
				"uri":           "https://masque.example/",
				"tls": map[string]any{
					"enabled":     true,
					"server_name": "masque.example",
				},
			},
			map[string]any{
				"type":          "masque",
				"tag":           "masque-dns-check",
				"server":        "127.0.0.1",
				"server_port":   okPort,
				"private_key":   clientPriv,
				"public_key":    pinnedPub,
				"local_address": []string{"172.16.0.2/32"},
				"uri":           "https://masque.example/",
				"tls": map[string]any{
					"enabled":     true,
					"server_name": "masque.example",
				},
			},
		},
	})

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()

	// 1. MITM leaf + pinned intermediate in chain[1] MUST fail verification.
	mitmOut, ok := clientBox.Outbound().Outbound("masque-mitm-check")
	if !ok {
		t.Fatal("missing masque-mitm-check")
	}
	if c, err := mitmOut.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddrHostPort("198.51.100.10", 8080)); err == nil {
		_ = c.Close()
		t.Fatal("expected MITM leaf with pinned cert at PeerCertificates[1] to fail verification")
	}

	// 2. Failing sing-box DNS router MUST fail resolution of "localhost" instead of falling back to OS DNS.
	dnsOut, ok := clientBox.Outbound().Outbound("masque-dns-check")
	if !ok {
		t.Fatal("missing masque-dns-check")
	}
	if c, err := dnsOut.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddrHostPort("localhost", 80)); err == nil {
		_ = c.Close()
		t.Fatal("expected MASQUE resolveDest to fail when sing-box DNSRouter returns SERVFAIL instead of falling back to system DNS")
	}
}

func TestMasqueCloudflareWarpAndProtocolFallback(t *testing.T) {
	clientPriv, _, _ := generateECDSAPair(t)
	_, srvPub, srvCert := generateECDSAPair(t)

	cases := []struct {
		name          string
		uri           string
		sni           string
		expectedProto string
		rejectStatus  int
		wantProtos    []string
	}{
		{
			name:          "CloudflareWarpPrimaryCfConnectIP",
			uri:           "https://cloudflareaccess.com",
			sni:           "consumer-masque.cloudflareclient.com",
			expectedProto: "cf-connect-ip",
			rejectStatus:  http.StatusForbidden,
			wantProtos:    []string{"cf-connect-ip"},
		},
		{
			name:          "CustomURIFallbackToCfConnectIPOn403",
			uri:           "https://masque.example/",
			sni:           "masque.example",
			expectedProto: "cf-connect-ip",
			rejectStatus:  http.StatusForbidden,
			wantProtos:    []string{"connect-ip", "cf-connect-ip"},
		},
		{
			name:          "CloudflareURIFallbackToStandardConnectIPOn405",
			uri:           "https://cloudflareaccess.com",
			sni:           "consumer-masque.cloudflareclient.com",
			expectedProto: "connect-ip",
			rejectStatus:  http.StatusMethodNotAllowed,
			wantProtos:    []string{"cf-connect-ip", "connect-ip"},
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var seen []string
			port := startMasqueEchoServerWithProto(t, srvCert, true, tc.expectedProto, tc.rejectStatus, &seen)
			clientBox := newTestBox(t, map[string]any{
				"log": map[string]any{"disabled": true},
				"outbounds": []any{
					map[string]any{
						"type":          "masque",
						"tag":           "masque-warp",
						"server":        "127.0.0.1",
						"server_port":   port,
						"private_key":   clientPriv,
						"public_key":    srvPub,
						"local_address": []string{"172.16.0.2/32"},
						"uri":           tc.uri,
						"tls": map[string]any{
							"enabled":     true,
							"server_name": tc.sni,
						},
					},
				},
			})

			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			out, ok := clientBox.Outbound().Outbound("masque-warp")
			if !ok {
				t.Fatal("missing masque-warp")
			}
			conn, err := out.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddrHostPort("198.51.100.10", 8080))
			if err != nil {
				t.Fatalf("DialContext TCP (%s): %v", tc.name, err)
			}
			msg := []byte("warp-masque-" + tc.name)
			if _, err := conn.Write(msg); err != nil {
				t.Fatalf("Write TCP (%s): %v", tc.name, err)
			}
			got := make([]byte, len(msg))
			if _, err := io.ReadFull(conn, got); err != nil {
				t.Fatalf("ReadFull TCP (%s): %v", tc.name, err)
			}
			_ = conn.Close()
			if !bytes.Equal(got, msg) {
				t.Fatalf("TCP echo mismatch: got %q want %q", got, msg)
			}
			if len(seen) != len(tc.wantProtos) {
				t.Fatalf("expected :protocol attempts %v, got %v", tc.wantProtos, seen)
			}
			for i := range tc.wantProtos {
				if seen[i] != tc.wantProtos[i] {
					t.Fatalf("attempt %d: got %q want %q (all=%v)", i, seen[i], tc.wantProtos[i], seen)
				}
			}
		})
	}
}

func startMasqueH2EchoServer(t *testing.T, srvCert tls.Certificate, expectCFHeaders bool, path string) int {
	t.Helper()
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodConnect {
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		if ua := r.Header.Get("User-Agent"); ua != "" {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		if expectCFHeaders {
			if r.Header.Get("cf-connect-proto") != "cf-connect-ip" || r.Header.Get("pq-enabled") != "false" {
				w.WriteHeader(http.StatusForbidden)
				return
			}
		} else if r.Header.Get(":protocol") != "connect-ip" || r.URL.Path != path ||
			r.Header.Get(http3.CapsuleProtocolHeader) != "?1" || r.Header.Get("cf-connect-proto") != "" {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		flusher, ok := w.(http.Flusher)
		if !ok {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		w.WriteHeader(http.StatusOK)
		flusher.Flush()

		var writeMu sync.Mutex
		link := &serverLink{
			sendIP: func(pkt []byte) {
				var capBuf bytes.Buffer
				if !expectCFHeaders {
					pkt = append([]byte{0}, pkt...)
				}
				capBuf.Write(quicvarint.Append(nil, 0))
				capBuf.Write(quicvarint.Append(nil, uint64(len(pkt))))
				capBuf.Write(pkt)
				writeMu.Lock()
				_, _ = w.Write(capBuf.Bytes())
				flusher.Flush()
				writeMu.Unlock()
			},
		}
		ipStack, err := tun.NewGVisorStackWithOptions(link, stack.NICOptions{}, true)
		if err != nil {
			return
		}
		defer ipStack.Close()
		peerIP := netip.MustParseAddr("198.51.100.10")
		_ = ipStack.AddProtocolAddress(tun.DefaultNIC, tcpip.ProtocolAddress{
			Protocol: ipv4.ProtocolNumber,
			AddressWithPrefix: tcpip.AddressWithPrefix{
				Address:   tun.AddressFromAddr(peerIP),
				PrefixLen: 32,
			},
		}, stack.AddressProperties{})

		tcpFwd := tcp.NewForwarder(ipStack, 0, 16, func(req *tcp.ForwarderRequest) {
			var wq waiter.Queue
			ep, gErr := req.CreateEndpoint(&wq)
			if gErr != nil {
				req.Complete(true)
				return
			}
			req.Complete(false)
			c := gonet.NewTCPConn(&wq, ep)
			go func() {
				defer c.Close()
				_, _ = io.Copy(c, c)
			}()
		})
		ipStack.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpFwd.HandlePacket)

		udpFwd := udp.NewForwarder(ipStack, func(req *udp.ForwarderRequest) bool {
			var wq waiter.Queue
			ep, gErr := req.CreateEndpoint(&wq)
			if gErr != nil {
				return false
			}
			c := gonet.NewUDPConn(&wq, ep)
			go func() {
				defer c.Close()
				buf := make([]byte, 2048)
				for {
					n, err := c.Read(buf)
					if err != nil {
						return
					}
					if _, err := c.Write(buf[:n]); err != nil {
						return
					}
				}
			}()
			return true
		})
		ipStack.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)

		br := quicvarint.NewReader(r.Body)
		for {
			ct, err := quicvarint.Read(br)
			if err != nil {
				return
			}
			clen, err := quicvarint.Read(br)
			if err != nil || clen > 65536 {
				return
			}
			payload := make([]byte, clen)
			if _, err := io.ReadFull(r.Body, payload); err != nil {
				return
			}
			if ct == 0 && len(payload) > 0 {
				if payload[0] == 0x00 && len(payload) > 1 && ((payload[1]>>4) == 4 || (payload[1]>>4) == 6) {
					payload = payload[1:]
				}
				link.inject(payload)
			}
		}
	})
	return startMasqueH2Server(t, srvCert, handler)
}

func startMasqueH2Server(t *testing.T, srvCert tls.Certificate, handler http.Handler) int {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ln.Close() })

	tlsCfg := &tls.Config{
		Certificates: []tls.Certificate{srvCert},
		NextProtos:   []string{"h2"},
	}
	h2Srv := &http2.Server{}
	go func() {
		for {
			rawConn, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				tc := tls.Server(c, tlsCfg)
				if err := tc.Handshake(); err != nil {
					return
				}
				h2Srv.ServeConn(tc, &http2.ServeConnOpts{Handler: handler})
			}(rawConn)
		}
	}()
	return ln.Addr().(*net.TCPAddr).Port
}

func TestMasqueOutboundHTTP2Transport(t *testing.T) {
	testHTTP2Transport(t, true, "")
}

func TestMasqueStandardHTTP2(t *testing.T) {
	// x/net's test server reads this opt-in only at process startup.
	if os.Getenv("HACBOX_TEST_EXTENDED_CONNECT") != "1" {
		cmd := exec.Command(os.Args[0], "-test.run=^TestMasqueStandardHTTP2$", "-test.timeout=25s")
		cmd.Env = append(os.Environ(), "GODEBUG="+os.Getenv("GODEBUG")+",http2xconnect=1", "HACBOX_TEST_EXTENDED_CONNECT=1")
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("extended CONNECT: %v\n%s", err, out)
		}
		return
	}
	testHTTP2Transport(t, false, "/tunnel")
	testHTTP2Transport(t, false, "")
}

func testHTTP2Transport(t *testing.T, cloudflare bool, path string) {
	clientPriv, _, _ := generateECDSAPair(t)
	_, srvPub, srvCert := generateECDSAPair(t)
	_, wrongPub, _ := generateECDSAPair(t)
	uri, sni := "https://masque.example"+path, "masque.example"
	if path == "" {
		path = "/"
	}
	port := startMasqueH2EchoServer(t, srvCert, cloudflare, path)
	if cloudflare {
		uri, sni = "https://cloudflareaccess.com", "consumer-masque.cloudflareclient.com"
	}

	clientBox := newTestBox(t, map[string]any{
		"log": map[string]any{"disabled": true},
		"outbounds": []any{
			map[string]any{
				"type":          "masque",
				"tag":           "masque-h2-ok",
				"server":        "127.0.0.1",
				"server_port":   port,
				"private_key":   clientPriv,
				"public_key":    srvPub,
				"local_address": []string{"172.16.0.2/32"},
				"uri":           uri, "transport": "h2", "mtu": 1280,
				"tls": map[string]any{"enabled": true, "server_name": sni},
			},
			map[string]any{
				"type":          "masque",
				"tag":           "masque-h2-bad-key",
				"server":        "127.0.0.1",
				"server_port":   port,
				"private_key":   clientPriv,
				"public_key":    wrongPub,
				"local_address": []string{"172.16.0.2/32"},
				"uri":           "https://cloudflareaccess.com",
				"transport":     "h2",
				"tls": map[string]any{
					"enabled": true,
				},
			},
		},
	})

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	out, ok := clientBox.Outbound().Outbound("masque-h2-ok")
	if !ok {
		t.Fatal("missing masque-h2-ok")
	}

	// 1. TCP echo over HTTP/2 CONNECT-IP (Cloudflare cf-connect-ip)
	conn, err := out.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddrHostPort("198.51.100.10", 8080))
	if err != nil {
		t.Fatalf("DialContext TCP (h2): %v", err)
	}
	msg := []byte("hello-masque-h2-tcp")
	if _, err := conn.Write(msg); err != nil {
		t.Fatalf("Write TCP (h2): %v", err)
	}
	got := make([]byte, len(msg))
	if _, err := io.ReadFull(conn, got); err != nil {
		t.Fatalf("ReadFull TCP (h2): %v", err)
	}
	defer conn.Close()
	if !bytes.Equal(got, msg) {
		t.Fatalf("TCP mismatch (h2): got %q want %q", got, msg)
	}

	// 2. UDP echo over HTTP/2 CONNECT-IP
	pc, err := out.ListenPacket(ctx, M.ParseSocksaddrHostPort("198.51.100.10", 5353))
	if err != nil {
		t.Fatalf("ListenPacket UDP (h2): %v", err)
	}
	defer pc.Close()
	_ = pc.SetDeadline(time.Now().Add(8 * time.Second))
	udpMsg := []byte("hello-masque-h2-udp")
	if _, err := pc.WriteTo(udpMsg, &net.UDPAddr{IP: net.IPv4(198, 51, 100, 10), Port: 5353}); err != nil {
		t.Fatalf("WriteTo UDP (h2): %v", err)
	}
	rbuf := make([]byte, 512)
	n, _, err := pc.ReadFrom(rbuf)
	if err != nil {
		t.Fatalf("ReadFrom UDP (h2): %v", err)
	}
	if !bytes.Equal(rbuf[:n], udpMsg) {
		t.Fatalf("UDP mismatch (h2): got %q want %q", rbuf[:n], udpMsg)
	}

	// Force a stack reset while TCP is still established.
	done := make(chan struct{})
	go func() {
		out.(interface{ InterfaceUpdated(context.Context) }).InterfaceUpdated(ctx)
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("H2 shutdown blocked on active TCP")
	}

	// 3. Wrong pinned server public_key must fail TLS verification on HTTP/2 too.
	badOut, _ := clientBox.Outbound().Outbound("masque-h2-bad-key")
	if c, err := badOut.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddrHostPort("198.51.100.10", 8080)); err == nil {
		_ = c.Close()
		t.Fatal("expected wrong server public_key to fail on HTTP/2")
	}
}

func TestMasqueH2NetworkChangeCancelsPendingHeaders(t *testing.T) {
	_, pub, cert := generateECDSAPair(t)
	started := make(chan struct{}, 2)
	port := startMasqueH2Server(t, cert, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		started <- struct{}{}
		<-r.Context().Done()
	}))
	testPendingHeaders(t, started, port, pub, "h2", "cloudflareaccess.com")
}

func TestMasqueNetworkChangeCancelsPendingHeaders(t *testing.T) {
	_, pub, cert := generateECDSAPair(t)
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer pc.Close()
	started := make(chan struct{}, 2)
	srv := &http3.Server{
		TLSConfig: &tls.Config{Certificates: []tls.Certificate{cert}, NextProtos: []string{http3.NextProtoH3}},
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			started <- struct{}{}
			<-r.Context().Done()
		}),
	}
	go srv.Serve(pc)
	defer srv.Close()
	testPendingHeaders(t, started, pc.LocalAddr().(*net.UDPAddr).Port, pub, "h3", "masque.example")
}

func testPendingHeaders(t *testing.T, started <-chan struct{}, port int, pub, transport, host string) {
	t.Helper()
	clientBox := newTestBox(t, map[string]any{
		"log": map[string]any{"disabled": true},
		"outbounds": []any{map[string]any{
			"type": "masque", "tag": "pending", "server": "127.0.0.1", "server_port": port,
			"public_key": pub, "transport": transport, "uri": "https://" + host + "/tunnel",
			"tls": map[string]any{"enabled": true, "server_name": host},
		}},
	})
	out, _ := clientBox.Outbound().Outbound("pending")
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	for i := 0; i < 2; i++ {
		result := make(chan error, 1)
		go func() {
			_, err := out.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddrHostPort("198.51.100.10", 8080))
			result <- err
		}()
		select {
		case <-started:
		case err := <-result:
			t.Fatalf("handshake exited early: %v", err)
		case <-ctx.Done():
			t.Fatal("no fresh handshake")
		}
		if i == 0 {
			out.(interface{ InterfaceUpdated(context.Context) }).InterfaceUpdated(ctx)
		} else {
			_ = out.(io.Closer).Close()
		}
		select {
		case err := <-result:
			if err == nil {
				t.Fatal("stale connection published")
			}
		case <-time.After(2 * time.Second):
			t.Fatal("header read was not interrupted")
		}
	}
}
