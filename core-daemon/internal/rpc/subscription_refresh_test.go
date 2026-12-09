package rpc

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
)

func newTestRPCServer(t *testing.T) *Server {
	t.Helper()
	dataDir := t.TempDir()
	st, err := store.Open(dataDir)
	if err != nil {
		t.Fatalf("store.Open: %v", err)
	}
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen free port: %v", err)
	}
	freePort := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()
	if _, err := st.UpdateSettings(func(s *model.AppSettings) {
		s.MixedPort = freePort
		s.SystemProxyEnabled = false
		s.TunEnabled = false
		s.WinBridgeEnabled = false
	}); err != nil {
		t.Fatalf("UpdateSettings: %v", err)
	}
	return &Server{
		dataDir:             dataDir,
		store:               st,
		engine:              engine.New(dataDir, t.TempDir()),
		rules:               engine.NewRuleSetManager(dataDir, ""),
		clients:             make(map[*clientConn]struct{}),
		refreshingGroups:    make(map[int64]bool),
		autoUpdateAttemptMs: make(map[int64]int64),
		stopCh:              make(chan struct{}),
	}
}

func TestRefreshPreservesExistingNodesWhenProxyProviderReturns503(t *testing.T) {
	var failProvider atomic.Bool
	var srv *httptest.Server
	srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/provider.yaml" {
			if failProvider.Load() {
				http.Error(w, "temporary outage", http.StatusServiceUnavailable)
				return
			}
			_, _ = w.Write([]byte(`
proxies:
  - name: Provider-Node-1
    type: socks5
    server: 198.51.100.31
    port: 1080
`))
			return
		}
		_, _ = fmt.Fprintf(w, `
proxy-providers:
  subA:
    type: http
    url: %s/provider.yaml
proxy-groups:
  - name: Proxy
    type: select
    use:
      - subA
rules:
  - MATCH,Proxy
`, srv.URL)
	}))
	defer srv.Close()

	s := newTestRPCServer(t)
	if _, err := s.importSubscriptionURLWithOptions(srv.URL+"/main.yaml", "FullSub", "FULL_CONFIG", "", true, 1); err != nil {
		t.Fatalf("initial import failed: %v", err)
	}
	var subGrp model.ProxyGroup
	for _, g := range s.store.Groups() {
		if g.Type == model.GroupSubscription {
			subGrp = g
			break
		}
	}
	if subGrp.ID == 0 {
		t.Fatalf("expected created subscription group")
	}
	if got := s.groupProfiles(subGrp.ID); len(got) != 1 {
		t.Fatalf("expected 1 initial node, got %d", len(got))
	}

	// Simulate stale timestamp so auto-update considers it due, then fail the remote provider with HTTP 503.
	staleTs := model.NowMs() - 2*3_600_000
	subGrp.LastUpdatedMs = staleTs
	if _, err := s.store.UpdateGroup(subGrp); err != nil {
		t.Fatalf("UpdateGroup: %v", err)
	}
	failProvider.Store(true)

	if updated := s.checkAndAutoUpdateDueSubscriptions(); updated != 0 {
		t.Fatalf("expected auto-update to count 0 successes on provider 503, got %d", updated)
	}
	if got := s.groupProfiles(subGrp.ID); len(got) != 1 || got[0].Name != "Provider-Node-1" {
		t.Fatalf("existing node was wiped on provider 503: %+v", got)
	}
	afterGrp, ok := s.store.GetGroup(subGrp.ID)
	if !ok {
		t.Fatalf("group missing after failed refresh")
	}
	if afterGrp.LastUpdatedMs != staleTs {
		t.Fatalf("LastUpdatedMs must not advance on failed refresh: got %d want %d", afterGrp.LastUpdatedMs, staleTs)
	}
}

func TestRefreshSkipsCoreReloadWhenEffectiveConfigUnchanged(t *testing.T) {
	var serverPort atomic.Int32
	serverPort.Store(1080)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = fmt.Fprintf(w, `
proxies:
  - name: Stable-SOCKS
    type: socks5
    server: 198.51.100.40
    port: %d
`, serverPort.Load())
	}))
	defer srv.Close()

	s := newTestRPCServer(t)
	if _, err := s.importSubscriptionURLWithOptions(srv.URL, "StableSub", "NODES_ONLY", "", false, 24); err != nil {
		t.Fatalf("initial import failed: %v", err)
	}
	var subGrp model.ProxyGroup
	for _, g := range s.store.Groups() {
		if g.Type == model.GroupSubscription {
			subGrp = g
			break
		}
	}
	if err := s.startCore(); err != nil {
		t.Fatalf("startCore failed: %v", err)
	}
	defer func() { _ = s.stopCore() }()

	s.opMu.Lock()
	initialSince := s.connectedSinceMs
	initialCfg := s.activeConfigJSON
	s.opMu.Unlock()

	time.Sleep(15 * time.Millisecond)

	// 1. Refresh with identical content must NOT restart the running core.
	if _, err := s.refreshSubscriptionGroup(subGrp); err != nil {
		t.Fatalf("unchanged refresh failed: %v", err)
	}
	s.opMu.Lock()
	afterUnchangedSince := s.connectedSinceMs
	afterUnchangedCfg := s.activeConfigJSON
	s.opMu.Unlock()
	if afterUnchangedSince != initialSince || afterUnchangedCfg != initialCfg {
		t.Fatalf("unchanged refresh unnecessarily restarted core: since %d->%d", initialSince, afterUnchangedSince)
	}

	// 2. Refresh with changed port MUST reload the running core with the new config.
	serverPort.Store(2080)
	time.Sleep(15 * time.Millisecond)
	if _, err := s.refreshSubscriptionGroup(subGrp); err != nil {
		t.Fatalf("changed refresh failed: %v", err)
	}
	s.opMu.Lock()
	afterChangedSince := s.connectedSinceMs
	afterChangedCfg := s.activeConfigJSON
	s.opMu.Unlock()
	if afterChangedCfg == initialCfg || afterChangedSince == initialSince {
		t.Fatalf("expected core reload when active node port changed")
	}
}

func TestRefreshDiscardsStaleResponseWhenGroupEditedMidFlight(t *testing.T) {
	startedCh := make(chan struct{})
	releaseCh := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-startedCh:
		default:
			close(startedCh)
		}
		<-releaseCh
		_, _ = w.Write([]byte(`
proxies:
  - name: Stale-Node-From-Old-URL
    type: socks5
    server: 198.51.100.99
    port: 1080
`))
	}))
	defer srv.Close()

	s := newTestRPCServer(t)
	grp, err := s.store.CreateGroup(model.ProxyGroup{
		Name:            "RaceSub",
		Type:            model.GroupSubscription,
		SubscriptionUrl: srv.URL + "/old",
		ImportMode:      "NODES_ONLY",
	})
	if err != nil {
		t.Fatalf("CreateGroup: %v", err)
	}
	origCfg := model.DefaultProxyConfig()
	origCfg.Protocol = model.ProtocolSOCKS5
	origCfg.Server = "198.51.100.10"
	origCfg.ServerPort = 1080
	if _, err := s.store.ReplaceGroupProfiles(grp.ID, []model.ProxyProfile{{
		Name:     "Original-Node",
		Protocol: model.ProtocolSOCKS5,
		Config:   origCfg,
	}}); err != nil {
		t.Fatalf("ReplaceGroupProfiles: %v", err)
	}

	errCh := make(chan error, 1)
	go func() {
		_, rErr := s.refreshSubscriptionGroup(grp)
		errCh <- rErr
	}()

	<-startedCh
	// Simulate concurrent edit changing SubscriptionUrl while refresh is in flight.
	edited, ok := s.store.GetGroup(grp.ID)
	if !ok {
		t.Fatalf("group missing")
	}
	edited.SubscriptionUrl = srv.URL + "/new-url"
	if _, err := s.store.UpdateGroup(edited); err != nil {
		t.Fatalf("UpdateGroup: %v", err)
	}
	close(releaseCh)

	if err := <-errCh; err == nil {
		t.Fatalf("expected stale refresh to be rejected after mid-flight URL change")
	}
	gotProfiles := s.groupProfiles(grp.ID)
	if len(gotProfiles) != 1 || gotProfiles[0].Name != "Original-Node" {
		t.Fatalf("stale refresh overwrote profiles: %+v", gotProfiles)
	}
	afterGrp, _ := s.store.GetGroup(grp.ID)
	if afterGrp.SubscriptionUrl != srv.URL+"/new-url" {
		t.Fatalf("edited SubscriptionUrl was lost: %q", afterGrp.SubscriptionUrl)
	}
}

func TestImportOfficialTrustTunnelSubscriptionJSONWithBasicAuth(t *testing.T) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.CreateCertificate(rand.Reader, &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "vpn.example.com"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(24 * time.Hour),
		DNSNames:     []string{"vpn.example.com"},
	}, &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "vpn.example.com"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(24 * time.Hour),
	}, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))

	var corruptCert atomic.Bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		u, p, ok := r.BasicAuth()
		if !ok || u != "ttsubuser" || p != "ttsubpass" {
			w.Header().Set("WWW-Authenticate", `Basic realm="TrustTunnel"`)
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		certVal := certPEM
		if corruptCert.Load() {
			certVal = "-----BEGIN CERTIFICATE-----\nCORRUPT\n-----END CERTIFICATE-----"
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"version":           1,
			"hostname":          "vpn.example.com",
			"address":           "198.51.100.30:8443",
			"username":          "ttnodeuser",
			"password":          "ttnodepass+1",
			"has_ipv6":          true,
			"upstream_protocol": "http3",
			"anti_dpi":          false,
			"skip_verification": false,
			"certificate":       certVal,
			"custom_sni":        "cdn.example.org",
			"tls_profile":       "firefox",
			"name":              "TT-Official-Sub",
			"dns_upstreams":     []string{"1.1.1.1"},
		})
	}))
	defer srv.Close()

	authURL := strings.Replace(srv.URL, "http://", "http://ttsubuser:ttsubpass@", 1) + "/subscription"
	s := newTestRPCServer(t)
	if _, err := s.importSubscriptionURLWithOptions(authURL, "", "NODES_ONLY", "", false, 24); err != nil {
		t.Fatalf("import official TrustTunnel subscription JSON failed: %v", err)
	}
	var subGrp model.ProxyGroup
	for _, g := range s.store.Groups() {
		if g.Type == model.GroupSubscription {
			subGrp = g
			break
		}
	}
	if subGrp.ID == 0 {
		t.Fatal("expected subscription group to be created")
	}
	profiles := s.groupProfiles(subGrp.ID)
	if len(profiles) != 1 {
		t.Fatalf("expected 1 TrustTunnel node from official subscription response, got %d", len(profiles))
	}
	node := profiles[0]
	if node.Name != "TT-Official-Sub" || node.Protocol != model.ProtocolTrustTunnel ||
		node.Config.Server != "198.51.100.30" || node.Config.ServerPort != 8443 ||
		node.Config.Username != "ttnodeuser" || node.Config.Password != "ttnodepass+1" ||
		node.Config.Sni != "cdn.example.org" || !node.Config.TrustTunnelQuic ||
		node.Config.UtlsFingerprint != "firefox" || node.Config.AllowInsecure ||
		!strings.Contains(node.Config.TlsCertificate, "-----BEGIN CERTIFICATE-----") {
		t.Fatalf("imported TrustTunnel node mismatch: %+v", node)
	}

	// Corrupted certificate in subscription JSON MUST fail closed instead of dropping cert pinning.
	corruptCert.Store(true)
	if _, err := s.importSubscriptionURLWithOptions(authURL, "", "NODES_ONLY", "", false, 24); err == nil {
		t.Fatal("expected official TrustTunnel subscription with corrupted certificate to fail closed")
	}
}
