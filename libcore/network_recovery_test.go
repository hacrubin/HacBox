package libcore

import (
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing/service"
)

func TestCellularResumeReopensSharedDNSPool(t *testing.T) {
	setupTempDirs(t)
	var connections atomic.Int32
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		data, err := io.ReadAll(r.Body)
		var query mDNS.Msg
		if err != nil || query.Unpack(data) != nil {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		answer, _ := new(mDNS.Msg).SetReply(&query).Pack()
		w.Header().Set("Content-Type", "application/dns-message")
		_, _ = w.Write(answer)
	}))
	srv.Config.ConnState = func(_ net.Conn, state http.ConnState) {
		if state == http.StateNew {
			connections.Add(1)
		}
	}
	srv.EnableHTTP2 = true
	srv.StartTLS()
	defer srv.Close()
	port := srv.Listener.Addr().(*net.TCPAddr).Port
	cfg := fmt.Sprintf(`{
		"dns":{"servers":[
			{"type":"https","tag":"dns-direct","server":"127.0.0.1","server_port":%[1]d,"tls":{"insecure":true}},
			{"type":"https","tag":"dns-node-default","server":"127.0.0.1","server_port":%[1]d,"tls":{"insecure":true}},
			{"type":"https","tag":"dns-direct-eval","server":"127.0.0.1","server_port":%[1]d,"tls":{"insecure":true}},
			{"type":"udp","tag":"dns-remote","server":"127.0.0.1"}
		],"final":"dns-direct"},
		"outbounds":[{"type":"direct","tag":"direct"}],
		"route":{"final":"direct","default_domain_resolver":"dns-node-default"}
	}`, port)
	if err := Start(cfg, -1, nil); err != nil {
		t.Fatal(err)
	}
	defer Stop()
	manager := service.FromContext[adapter.DNSTransportManager](mainCtx)
	for _, tag := range []string{directDNSTag, nodeDefaultDNSTag, directEvalDNSTag, "dns-remote"} {
		tr, found := manager.Transport(tag)
		_, ownsPool := tr.(adapter.IdleConnectionKeeper)
		if !found || ownsPool != (tag == directDNSTag || tag == "dns-remote") {
			t.Fatalf("%s found=%v ownsPool=%v", tag, found, ownsPool)
		}
	}
	query := func(tag string, want int32) {
		t.Helper()
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		tr, _ := manager.Transport(tag)
		if _, err := tr.Exchange(ctx, new(mDNS.Msg).SetQuestion("host.example.", mDNS.TypeA)); err != nil {
			t.Fatal(err)
		}
		if got := connections.Load(); got != want {
			t.Fatalf("%s opened %d TLS connections, want %d", tag, got, want)
		}
	}
	query(directDNSTag, 1)
	query(nodeDefaultDNSTag, 1)
	CloseIdleConnections()
	query(nodeDefaultDNSTag, 2)
	query(directEvalDNSTag, 2)
	DevicePause()
	query(directDNSTag, 3)
	DeviceWake()
	query(directDNSTag, 4)
}

func TestBootstrapDNSIsScopedToResolverHosts(t *testing.T) {
	setupTempDirs(t)
	cfg := `{
		"dns":{"servers":[
			{"type":"android-physical","tag":"dns-bootstrap"},
			{"type":"https","tag":"dns-direct","server":"resolver.example","domain_resolver":"dns-bootstrap"},
			{"type":"https","tag":"dns-node-default","server":"resolver.example","domain_resolver":"dns-bootstrap"}
		],"final":"dns-direct"},
		"outbounds":[{"type":"direct","tag":"direct"}],
		"route":{"final":"direct","default_domain_resolver":"dns-node-default"}
	}`
	if err := CheckConfig(cfg); err != nil {
		t.Fatal(err)
	}
	SetPhysicalDnsServers(0, "")
	q := new(mDNS.Msg).SetQuestion("192.0.2.1.", mDNS.TypeA)
	for _, tc := range []struct {
		bridge      *platformBridge
		tag         string
		allowSystem bool
	}{
		{newPlatformBridge(nil, -1), "dns-bootstrap", true},
		{newPrimaryPlatformBridge(&testPhysicalPlatform{}, -1), "dns-bootstrap", true},
		{newPlatformBridge(&testPhysicalPlatform{}, -1), "dns-bootstrap", false},
		{newPrimaryPlatformBridge(&testPhysicalPlatform{}, 3), "dns-bootstrap", false},
		{newPlatformBridge(nil, -1), physicalDNSTag, false},
	} {
		ctx := service.ContextWith[adapter.PlatformInterface](service.ContextWithDefaultRegistry(context.Background()), tc.bridge)
		tr, err := newPhysicalDNS(ctx, nil, tc.tag, struct{}{})
		if err != nil {
			t.Fatal(err)
		}
		reply, err := tr.Exchange(ctx, q)
		if tc.allowSystem {
			if err != nil || len(reply.Answer) != 1 || reply.Answer[0].(*mDNS.A).A.String() != "192.0.2.1" {
				t.Fatalf("offline bootstrap = %v, %v", reply, err)
			}
		} else if err == nil {
			t.Fatalf("%s used system DNS without a physical network", tc.tag)
		}
	}
}
