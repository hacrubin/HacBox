package engine

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/override"
)

// startMockSOCKS5TagServer starts a minimal RFC 1928 SOCKS5 TCP + UDP ASSOCIATE server
// that responds to every TCP payload / UDP datagram with "<tag>:<payload>" so tests can
// prove with 100% certainty which outbound handled each process's traffic.
func startMockSOCKS5TagServer(t *testing.T, tag string) (int, func()) {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("mock socks5 %s listen tcp: %v", tag, err)
	}
	udpConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		_ = ln.Close()
		t.Fatalf("mock socks5 %s listen udp: %v", tag, err)
	}
	udpPort := udpConn.LocalAddr().(*net.UDPAddr).Port

	stop := make(chan struct{})
	// UDP relay: unwrap SOCKS5 UDP header, reply with "<tag>:<payload>" wrapped in SOCKS5 UDP header.
	go func() {
		buf := make([]byte, 4096)
		for {
			n, from, err := udpConn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			if n < 10 || buf[2] != 0 {
				continue
			}
			hdrLen := 0
			switch buf[3] {
			case 0x01:
				hdrLen = 4 + 4 + 2
			case 0x03:
				if n < 5 {
					continue
				}
				hdrLen = 4 + 1 + int(buf[4]) + 2
			case 0x04:
				hdrLen = 4 + 16 + 2
			default:
				continue
			}
			if n < hdrLen {
				continue
			}
			replyPayload := append([]byte(tag+":"), buf[hdrLen:n]...)
			resp := make([]byte, 0, hdrLen+len(replyPayload))
			resp = append(resp, buf[:hdrLen]...)
			resp = append(resp, replyPayload...)
			_, _ = udpConn.WriteToUDP(resp, from)
		}
	}()

	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				var greet [2]byte
				if _, err := io.ReadFull(conn, greet[:]); err != nil || greet[0] != 0x05 {
					return
				}
				methods := make([]byte, greet[1])
				if _, err := io.ReadFull(conn, methods); err != nil {
					return
				}
				if _, err := conn.Write([]byte{0x05, 0x00}); err != nil {
					return
				}
				var req [4]byte
				if _, err := io.ReadFull(conn, req[:]); err != nil || req[0] != 0x05 {
					return
				}
				switch req[3] {
				case 0x01:
					var skip [6]byte
					if _, err := io.ReadFull(conn, skip[:]); err != nil {
						return
					}
				case 0x03:
					var lb [1]byte
					if _, err := io.ReadFull(conn, lb[:]); err != nil {
						return
					}
					skip := make([]byte, int(lb[0])+2)
					if _, err := io.ReadFull(conn, skip); err != nil {
						return
					}
				case 0x04:
					var skip [18]byte
					if _, err := io.ReadFull(conn, skip[:]); err != nil {
						return
					}
				default:
					return
				}

				switch req[1] {
				case 0x01: // CONNECT
					if _, err := conn.Write([]byte{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0}); err != nil {
						return
					}
					buf := make([]byte, 1024)
					n, err := conn.Read(buf)
					if err != nil || n == 0 {
						return
					}
					_, _ = conn.Write(append([]byte(tag+":"), buf[:n]...))
				case 0x03: // UDP ASSOCIATE
					var resp [10]byte
					resp[0] = 0x05
					resp[3] = 0x01
					resp[4], resp[5], resp[6], resp[7] = 127, 0, 0, 1
					binary.BigEndian.PutUint16(resp[8:10], uint16(udpPort))
					if _, err := conn.Write(resp[:]); err != nil {
						return
					}
					// Keep TCP control connection open until client closes or server stops.
					doneRead := make(chan struct{})
					go func() {
						defer close(doneRead)
						_, _ = io.Copy(io.Discard, conn)
					}()
					select {
					case <-doneRead:
					case <-stop:
					}
				}
			}(c)
		}
	}()

	return ln.Addr().(*net.TCPAddr).Port, func() {
		close(stop)
		_ = ln.Close()
		_ = udpConn.Close()
	}
}

func TestPerProcessRoutingPolicyGroupsAndOverridesE2E(t *testing.T) {
	proxyAPort, stopA := startMockSOCKS5TagServer(t, "PROXY-A")
	defer stopA()
	proxyBPort, stopB := startMockSOCKS5TagServer(t, "PROXY-B")
	defer stopB()

	// Local direct TCP echo server ("DIRECT-TCP:<payload>")
	directTCP, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer directTCP.Close()
	go func() {
		for {
			c, err := directTCP.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				buf := make([]byte, 1024)
				n, err := conn.Read(buf)
				if err != nil || n == 0 {
					return
				}
				_, _ = conn.Write(append([]byte("DIRECT-TCP:"), buf[:n]...))
			}(c)
		}
	}()

	// Local direct UDP echo server ("DIRECT-UDP:<payload>")
	directUDP, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer directUDP.Close()
	go func() {
		buf := make([]byte, 2048)
		for {
			n, from, err := directUDP.ReadFromUDP(buf)
			if err != nil {
				return
			}
			_, _ = directUDP.WriteToUDP(append([]byte("DIRECT-UDP:"), buf[:n]...), from)
		}
	}()

	// Create a local sing-box source rule-set referenced ONLY by Clash override (not any GUI rule)
	// to verify ExtractReferencedRuleSetTags + topology_bridge auto-mounting end-to-end.
	rsDir := t.TempDir()
	rsPath := filepath.Join(rsDir, "override-only-rs.json")
	if err := os.WriteFile(rsPath, []byte(`{"version":3,"rules":[{"domain_suffix":["override-rs.example"]}]}`), 0o600); err != nil {
		t.Fatal(err)
	}

	profiles := []model.ProxyProfile{
		{
			ID:       1,
			GroupID:  1,
			Name:     "Node-A",
			Protocol: model.ProtocolSOCKS5,
			Config: model.ProxyConfig{
				Protocol:   model.ProtocolSOCKS5,
				Server:     "127.0.0.1",
				ServerPort: proxyAPort,
			},
		},
		{
			ID:       2,
			GroupID:  1,
			Name:     "Node-B",
			Protocol: model.ProtocolSOCKS5,
			Config: model.ProxyConfig{
				Protocol:   model.ProtocolSOCKS5,
				Server:     "127.0.0.1",
				ServerPort: proxyBPort,
			},
		},
	}

	policyGroups := []model.PolicyGroup{
		{ID: 1, Tag: "Main", Type: "selector", MemberRefs: []string{"pg:GroupA", "pg:GroupB", "direct"}, Selected: "pg:GroupA", OrderIndex: 0},
		{ID: 2, Tag: "GroupA", Type: "selector", MemberRefs: []string{"node:1"}, Selected: "node:1", OrderIndex: 1},
		{ID: 3, Tag: "GroupB", Type: "selector", MemberRefs: []string{"node:2"}, Selected: "node:2", OrderIndex: 2},
	}

	// Windows uses case-insensitive path regexes. Linux matches exact process names and paths.
	alphaPath := "/opt/Alpha/AppAlpha.exe"
	betaPath := "/opt/Beta/AppBeta.exe"
	specialPath := "/opt/Tools/SpecialApp.exe"
	directPath := "/opt/Direct/AppDirect.exe"
	browserPath := "/opt/Browser/browser.exe"
	specialRule := specialPath
	if runtime.GOOS == "windows" {
		alphaPath = `C:\Program Files\Alpha\appalpha.EXE`
		betaPath = `C:\Users\Dev\APPBETA.EXE`
		specialPath = `C:\Tools\specialapp.exe`
		directPath = `C:\Windows\System32\appdirect.exe`
		browserPath = `C:\Other\browser.exe`
		specialRule = `C:\Tools\SpecialApp.exe`
	}

	ovCfg := override.Config{
		Enabled: true,
		PrependRules: []string{
			"PROCESS-NAME,AppBeta.exe,GroupB",
			"PROCESS-PATH," + specialRule + ",node:2",
			"PROCESS-NAME,AppDirect.exe,DIRECT",
			"RULE-SET,override-only-rs,GroupA",
		},
	}
	ovRaw, _ := json.Marshal(ovCfg)

	// GUI routing rule routes AppAlpha.exe -> pg:GroupA; Clash overrides route AppBeta -> GroupB,
	// SpecialApp -> node:2, AppDirect -> direct, and override-rs.example -> GroupA.
	guiRules := []model.RoutingRule{
		{
			ID:           1,
			Name:         "Alpha GUI Rule",
			Enabled:      true,
			ProcessNames: "AppAlpha.exe",
			Outbound:     "pg:GroupA",
		},
	}

	settings := model.DefaultAppSettings()
	settings.PolicyGroupsEnabled = true
	settings.OutboundMode = "RULE"
	settings.BypassLanInCore = false // Allow 127.0.0.1 test targets to evaluate process/domain rules
	settings.TunEnabled = false
	settings.MixedPort = 0
	settings.OverrideJson = string(ovRaw)

	// Mimic rpc/fullsub.go resolving rule-set tags from both GUI rules and override rules.
	rsMap := map[string]string{}
	for _, tag := range override.ExtractReferencedRuleSetTags(settings.OverrideJson) {
		if tag == "override-only-rs" {
			rsMap[tag] = rsPath
		}
	}

	built, err := config.BuildRuntimeConfigWithScopedTopology(
		1,
		profiles,
		policyGroups,
		policyGroups,
		settings,
		guiRules,
		rsMap,
		"",
	)
	if err != nil {
		t.Fatalf("BuildRuntimeConfigWithScopedTopology: %v", err)
	}
	if err := config.ApplyOverridesToRuntimeBuild(built, settings.OverrideJson, ""); err != nil {
		t.Fatalf("ApplyOverridesToRuntimeBuild: %v", err)
	}

	// Pick an ephemeral free mixed port for sing-box mixed-in so box.Start() never collides.
	tmpLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	freePort := tmpLn.Addr().(*net.TCPAddr).Port
	_ = tmpLn.Close()
	built.ConfigJSON = strings.Replace(built.ConfigJSON, `"listen_port": 1024`, `"listen_port": `+strconv.Itoa(freePort), 1)

	workDir := t.TempDir()
	eng := New(workDir, workDir)
	if err := eng.Start(built.ConfigJSON); err != nil {
		t.Fatalf("Engine.Start failed: %v\nConfig:\n%s", err, built.ConfigJSON)
	}
	defer func() { _ = eng.Stop() }()

	directTCPAddr := directTCP.Addr().(*net.TCPAddr).AddrPort()
	directUDPAddr := directUDP.LocalAddr().(*net.UDPAddr).AddrPort()
	srcAddr := netip.MustParseAddrPort("127.0.0.1:54321")

	sendBridgeTCP := func(t *testing.T, execPath, host, payload string) string {
		t.Helper()
		clientConn, bridgeConn := net.Pipe()
		defer clientConn.Close()

		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()

		errCh := make(chan error, 1)
		go func() {
			defer bridgeConn.Close()
			errCh <- eng.RouteBridgeTCP(ctx, bridgeConn, srcAddr, directTCPAddr, host, []byte(payload), 1234, execPath)
		}()

		_ = clientConn.SetReadDeadline(time.Now().Add(4 * time.Second))
		buf := make([]byte, 256)
		n, err := clientConn.Read(buf)
		if err != nil {
			t.Fatalf("RouteBridgeTCP(%s) read reply failed: %v (route err=%v)", execPath, err, <-errCh)
		}
		_ = clientConn.Close()
		<-errCh
		return string(buf[:n])
	}

	// 1. TCP per-process routing with native path separators and case rules.
	if got := sendBridgeTCP(t, alphaPath, "", "hello-alpha"); got != "PROXY-A:hello-alpha" {
		t.Fatalf("AppAlpha (GUI rule) routed to %q, want PROXY-A:hello-alpha", got)
	}
	if got := sendBridgeTCP(t, betaPath, "", "hello-beta"); got != "PROXY-B:hello-beta" {
		t.Fatalf("AppBeta (Clash PROCESS-NAME override) routed to %q, want PROXY-B:hello-beta", got)
	}
	if got := sendBridgeTCP(t, specialPath, "", "hello-special"); got != "PROXY-B:hello-special" {
		t.Fatalf("SpecialApp (Clash PROCESS-PATH + node:2 override) routed to %q, want PROXY-B:hello-special", got)
	}
	if got := sendBridgeTCP(t, directPath, "", "hello-direct"); got != "DIRECT-TCP:hello-direct" {
		t.Fatalf("AppDirect (Clash PROCESS-NAME DIRECT override) routed to %q, want DIRECT-TCP:hello-direct", got)
	}
	if runtime.GOOS == "linux" {
		if got := sendBridgeTCP(t, "/opt/Beta/APPBETA.EXE", "", "other-case"); got != "PROXY-A:other-case" {
			t.Fatalf("Linux process name match ignored case: %q", got)
		}
	}
	// 2. Override-only RULE-SET (auto-mounted without any GUI rule referencing it!)
	if got := sendBridgeTCP(t, browserPath, "api.override-rs.example", "hello-rs"); got != "PROXY-A:hello-rs" {
		t.Fatalf("override-only RULE-SET routed to %q, want PROXY-A:hello-rs", got)
	}

	// 3. UDP per-process routing across Direct, Proxy A, and Proxy B via RouteBridgeUDP
	sendBridgeUDP := func(t *testing.T, execPath, payload string) string {
		t.Helper()
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		pc, err := eng.RouteBridgeUDP(ctx, srcAddr, directUDPAddr, 2345, execPath)
		if err != nil {
			t.Fatalf("RouteBridgeUDP(%s) failed: %v", execPath, err)
		}
		defer pc.Close()
		_ = pc.SetDeadline(time.Now().Add(4 * time.Second))
		if _, err := pc.WriteTo([]byte(payload), net.UDPAddrFromAddrPort(directUDPAddr)); err != nil {
			t.Fatalf("RouteBridgeUDP(%s) WriteTo failed: %v", execPath, err)
		}
		buf := make([]byte, 256)
		n, _, err := pc.ReadFrom(buf)
		if err != nil {
			t.Fatalf("RouteBridgeUDP(%s) ReadFrom failed: %v", execPath, err)
		}
		return string(buf[:n])
	}

	if got := sendBridgeUDP(t, directPath, "udp-direct"); got != "DIRECT-UDP:udp-direct" {
		t.Fatalf("AppDirect UDP routed to %q, want DIRECT-UDP:udp-direct", got)
	}
	if got := sendBridgeUDP(t, alphaPath, "udp-alpha"); got != "PROXY-A:udp-alpha" {
		t.Fatalf("AppAlpha UDP routed to %q, want PROXY-A:udp-alpha", got)
	}
	if got := sendBridgeUDP(t, betaPath, "udp-beta"); got != "PROXY-B:udp-beta" {
		t.Fatalf("AppBeta UDP routed to %q, want PROXY-B:udp-beta", got)
	}

	// 4. Verify TrafficTracker / recent ring captured the REAL process names (never hacbox-core.exe!)
	recent := eng.RecentConnections(20, false)
	seenProcs := map[string]bool{}
	for _, rec := range recent {
		if strings.EqualFold(rec.ProcessName, "hacbox-core.exe") {
			t.Fatalf("unexpected hacbox-core.exe process attribution in recent connections: %+v", rec)
		}
		seenProcs[strings.ToLower(rec.ProcessName)] = true
	}
	for _, want := range []string{"appalpha.exe", "appbeta.exe", "specialapp.exe", "appdirect.exe"} {
		if !seenProcs[want] {
			t.Fatalf("expected process %q in TrafficTracker recent connections, got: %v", want, seenProcs)
		}
	}
}
