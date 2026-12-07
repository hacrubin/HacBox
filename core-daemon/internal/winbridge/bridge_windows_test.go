//go:build windows

package winbridge

import (
	"context"
	"crypto/tls"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strconv"
	"testing"
	"time"
	"unsafe"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"golang.org/x/sys/windows"
)

func TestWinDivertAddressLayoutAndIPHelper(t *testing.T) {
	var addr WinDivertAddress
	if got := unsafe.Sizeof(addr); got != 80 {
		t.Fatalf("sizeof(WinDivertAddress) = %d, want 80", got)
	}
	if got := unsafe.Offsetof(addr.Flags); got != 8 {
		t.Fatalf("offsetof(Flags) = %d, want 8", got)
	}
	if got := unsafe.Offsetof(addr.Data); got != 16 {
		t.Fatalf("offsetof(Data) = %d, want 16", got)
	}

	// Verify live GetExtendedTcpTable finds our own test listener's PID accurately
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	port := uint16(ln.Addr().(*net.TCPAddr).Port)
	gotPID := findTCPOwnerPID(false, netip.MustParseAddr("127.0.0.1"), port)
	if gotPID != uint32(os.Getpid()) {
		t.Fatalf("findTCPOwnerPID(127.0.0.1:%d) = %d, want self PID %d", port, gotPID, os.Getpid())
	}

	// Verify multi-process bundle matcher
	pm := newProcessMatcher(false, []model.PerAppEntry{
		{Name: "Antigravity", MatchMode: model.MatchModeProcessName, Pattern: "language_server_windows_x64.exe", Enabled: true},
		{Name: "Antigravity", MatchMode: model.MatchModeDirPrefix, Pattern: `C:\Users\demo\AppData\Local\Programs\Antigravity`, Enabled: true},
	})
	if !pm.shouldIntercept(`C:\Users\demo\AppData\Local\Programs\Antigravity\Antigravity.exe`) {
		t.Fatal("expected Antigravity main exe to match")
	}
	if !pm.shouldIntercept(`C:\Users\demo\.gemini\antigravity\bin\language_server_windows_x64.exe`) {
		t.Fatal("expected Antigravity language server to match")
	}
	if pm.shouldIntercept(`C:\Program Files\WeChat\WeChat.exe`) {
		t.Fatal("expected WeChat NOT to match allowlist")
	}
}

func TestPeekTLSSNIAndHTTPHost(t *testing.T) {
	// Build a minimal valid TLS 1.2/1.3 ClientHello with SNI = daily-cloudcode-pa.googleapis.com
	sni := "daily-cloudcode-pa.googleapis.com"
	sniExt := make([]byte, 0, 9+len(sni))
	sniExt = append(sniExt, 0x00, 0x00)                                        // extension type: server_name
	sniExt = append(sniExt, byte((len(sni)+5)>>8), byte((len(sni)+5)&0xff))    // extension len
	sniExt = append(sniExt, byte((len(sni)+3)>>8), byte((len(sni)+3)&0xff))    // server_name_list len
	sniExt = append(sniExt, 0x00)                                              // host_name type
	sniExt = append(sniExt, byte(len(sni)>>8), byte(len(sni)&0xff))            // host_name len
	sniExt = append(sniExt, []byte(sni)...)

	// Add a preceding dummy 1500-byte post-quantum key_share extension to verify multi-segment ClientHello handling
	dummyExt := make([]byte, 4+1500)
	dummyExt[0], dummyExt[1] = 0x00, 0x33 // key_share
	dummyExt[2], dummyExt[3] = byte(1500>>8), byte(1500&0xff)
	allExts := append(dummyExt, sniExt...)

	body := make([]byte, 0, 64+len(allExts))
	body = append(body, 0x03, 0x03)              // TLS 1.2 legacy version
	body = append(body, make([]byte, 32)...)     // random
	body = append(body, 0x00)                    // session id len = 0
	body = append(body, 0x00, 0x02, 0x13, 0x01)  // cipher suites
	body = append(body, 0x01, 0x00)              // compression
	body = append(body, byte(len(allExts)>>8), byte(len(allExts)&0xff))
	body = append(body, allExts...)

	hs := make([]byte, 0, 4+len(body))
	hs = append(hs, 0x01, byte(len(body)>>16), byte(len(body)>>8), byte(len(body)&0xff))
	hs = append(hs, body...)

	rec := make([]byte, 0, 5+len(hs))
	rec = append(rec, 0x16, 0x03, 0x01, byte(len(hs)>>8), byte(len(hs)&0xff))
	rec = append(rec, hs...)

	// Simulate 2-segment TCP delivery via net.Pipe
	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()
	go func() {
		_, _ = c1.Write(rec[:1200])
		_, _ = c1.Write(rec[1200:])
	}()

	gotHost, initial := peekClientDomain(c2, 2*1e9)
	if gotHost != sni {
		t.Fatalf("peekClientDomain TLS SNI = %q, want %q", gotHost, sni)
	}
	if len(initial) != len(rec) {
		t.Fatalf("peekClientDomain preserved %d bytes, want %d", len(initial), len(rec))
	}

	// Verify HTTP Host extraction
	httpReq := "GET /v1/models HTTP/1.1\r\nHost: generativelanguage.googleapis.com:80\r\nUser-Agent: test\r\n\r\n"
	if got := extractHTTPHost([]byte(httpReq)); got != "generativelanguage.googleapis.com" {
		t.Fatalf("extractHTTPHost = %q, want generativelanguage.googleapis.com", got)
	}
}

// TestLiveWinBridgeSNIOverrideToAntigravity verifies end-to-end that even when local DNS
// returns a GFW-poisoned IP (31.13.112.9), winbridge.handleTCPConn peeks TLS SNI
// (daily-cloudcode-pa.googleapis.com), dials HacBox's local mixed SOCKS5 with ATYP=domain,
// completes a verified TLS 1.3 handshake with Google's authentic certificate, and gets a live HTTP response.
func TestLiveWinBridgeSNIOverrideToAntigravity(t *testing.T) {
	socksPortStr := os.Getenv("HACBOX_LIVE_SOCKS_PORT")
	if socksPortStr == "" {
		t.Skip("set HACBOX_LIVE_SOCKS_PORT to run live end-to-end Antigravity SNI verification")
	}
	socksPort, err := strconv.Atoi(socksPortStr)
	if err != nil || socksPort <= 0 {
		t.Fatalf("invalid HACBOX_LIVE_SOCKS_PORT: %q", socksPortStr)
	}

	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()

	b := New()
	b.cfg.MixedPort = socksPort

	// Accept one connection and inject a deliberately GFW-poisoned NAT entry (31.13.112.9:443)
	// so the ONLY way TLS verification for daily-cloudcode-pa.googleapis.com can succeed is via
	// our winbridge TLS SNI override (SendDomainToProxy).
	done := make(chan struct{})
	go func() {
		defer close(done)
		srvConn, err := ln.Accept()
		if err != nil {
			return
		}
		ra := srvConn.RemoteAddr().(*net.TCPAddr)
		rip, _ := netip.AddrFromSlice(ra.IP)
		key := natKey{remoteIP: rip.Unmap(), clientPort: uint16(ra.Port)}
		ne := &tcpNatEntry{origDstPort: 443}
		ne.lastSeen.Store(time.Now().Unix())
		b.natMu.Lock()
		b.tcpNat[key] = ne
		b.natMu.Unlock()
		b.handleTCPConn(context.Background(), srvConn)
	}()

	const targetHost = "daily-cloudcode-pa.googleapis.com"
	tr := &http.Transport{
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			return (&net.Dialer{Timeout: 8 * time.Second}).DialContext(ctx, "tcp4", ln.Addr().String())
		},
		TLSClientConfig: &tls.Config{
			ServerName: targetHost,
		},
	}
	client := &http.Client{Transport: tr, Timeout: 12 * time.Second}
	resp, err := client.Get("https://" + targetHost + "/")
	if err != nil {
		t.Fatalf("live Antigravity TLS request through winbridge SNI override failed: %v", err)
	}
	defer resp.Body.Close()

	if resp.TLS == nil || len(resp.TLS.PeerCertificates) == 0 {
		t.Fatalf("expected verified Google TLS certificate")
	}
	t.Logf("LIVE VERIFIED: host=%s status=%d tls=0x%x certCN=%q",
		targetHost, resp.StatusCode, resp.TLS.Version, resp.TLS.PeerCertificates[0].Subject.CommonName)
	_ = resp.Body.Close()
	tr.CloseIdleConnections()
	_ = ln.Close()
	<-done
}

func TestWinDivertSCMErrorClassification(t *testing.T) {
	if !isRecoverableWinDivertSCMError(windows.ERROR_SERVICE_DISABLED) {
		t.Fatal("expected ERROR_SERVICE_DISABLED (1058) to be classified as recoverable")
	}
	if !isRecoverableWinDivertSCMError(windows.ERROR_SERVICE_MARKED_FOR_DELETE) {
		t.Fatal("expected ERROR_SERVICE_MARKED_FOR_DELETE (1072) to be classified as recoverable")
	}
	if !isRecoverableWinDivertSCMError(windows.ERROR_SERVICE_CANNOT_ACCEPT_CTRL) {
		t.Fatal("expected ERROR_SERVICE_CANNOT_ACCEPT_CTRL (1061) to be classified as recoverable")
	}
	if isRecoverableWinDivertSCMError(windows.ERROR_ACCESS_DENIED) {
		t.Fatal("ERROR_ACCESS_DENIED must not be classified as transient SCM error")
	}
	if isRecoverableWinDivertSCMError(nil) {
		t.Fatal("nil error must not be classified as recoverable")
	}
}
