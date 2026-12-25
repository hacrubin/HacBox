package libcore

import (
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-shared/agentmcp"
	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	tun "github.com/sagernet/sing-tun"
	N "github.com/sagernet/sing/common/network"
)

type fixtureHost struct {
	received chan string
	resume   chan struct{}
	reload   chan struct{}
}

func (h *fixtureHost) HandleRpc(method, params string) (string, error) {
	switch method {
	case "agent/runtime/audit":
		return `{"_agentError":"operation_failed"}`, nil
	case "agent/nodes/list":
		return `[{"name":"_agentError"}]`, nil
	case "agent/routing/get":
		return `{"rules":[{"name":"_agentError"}]}`, nil
	case "agent/status":
		return `{"state":"running","password":"private-fixture"}`, nil
	case "agent/settings/get":
		return `{"_agentError":"core_stopped"}`, nil
	case "agent/route/explain":
		return `{"outboundMode":"RULE","config":{"route":{"final":"fallback","rules":[{"domain":["probe.test"],"outbound":"direct"}]}}}`, nil
	case "agent/mode/set":
		var p struct {
			Ticket string
			DryRun bool
		}
		if json.Unmarshal([]byte(params), &p) != nil || !AgentCommitAllowed(p.Ticket) {
			return "", errors.New("denied")
		}
		if !p.DryRun {
			h.received <- p.Ticket
			<-h.resume
		}
		if !AgentCommitAllowed(p.Ticket) {
			return "", errors.New("revoked")
		}
		return `{"success":true,"_reload":true}`, nil
	case "agent/deferred/reload":
		h.reload <- struct{}{}
		return "{}", nil
	}
	return "", errors.New("unexpected")
}

func TestMobileRemoteMcpLifecycle(t *testing.T) {
	_ = setupTempDirs(t)
	core := `{"log":{"level":"error"},"inbounds":[{"type":"mixed","listen":"127.0.0.1","listen_port":0}],"dns":{"servers":[{"type":"hosts","tag":"other"},{"type":"hosts","tag":"dns-remote","predefined":{"remote.test":"198.51.100.7"}},{"type":"hosts","tag":"dns-direct","predefined":{"probe.test":"127.0.0.1"}}],"rules":[{"domain":"remote.test","server":"dns-remote"},{"domain":"probe.test","server":"dns-direct"}],"final":"other"},"outbounds":[{"type":"direct","tag":"direct"}],"route":{"final":"direct"}}`
	if err := Start(core, -1, nil); err != nil {
		t.Fatal(err)
	}
	defer Stop()
	if remote.current.Load() != nil {
		t.Fatal("unexpected remote listener")
	}
	host := &fixtureHost{make(chan string, 1), make(chan struct{}, 1), make(chan struct{}, 2)}
	SetAgentHostBridge(host)
	defer SetAgentHostBridge(nil)
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	addr := "http://" + ln.Addr().String() + "/mcp"
	_ = ln.Close()
	var keys agentmcp.Secrets
	configure := func() {
		if json.Unmarshal([]byte(NewAgentSecretsJson()), &keys) != nil || !keys.Valid() {
			t.Fatal("invalid keys")
		}
		cfg, _ := json.Marshal(struct {
			agentmcp.Config
			agentmcp.Secrets
		}{agentmcp.Config{Local: true, LocalPort: port, Permission: "control"}, keys})
		if err := ConfigureRemoteMcp(string(cfg)); err != nil {
			t.Fatal(err)
		}
	}
	configure()
	client := http.Client{Transport: &http.Transport{DisableKeepAlives: true}, Timeout: 4 * time.Second}
	post := func(token, name, args string) string {
		body := `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"hacbox_` + name + `","arguments":` + args + `}}`
		req, _ := http.NewRequest("POST", addr, strings.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+token)
		res, e := client.Do(req)
		if e != nil {
			return ""
		}
		defer res.Body.Close()
		b, _ := io.ReadAll(res.Body)
		return string(b)
	}
	validReply := func(body string, isError bool) bool {
		var reply struct {
			Result *struct{ IsError *bool }
		}
		return json.Unmarshal([]byte(body), &reply) == nil && reply.Result != nil && reply.Result.IsError != nil && *reply.Result.IsError == isError
	}
	for _, test := range [][3]string{
		{"status", "{}", "goroutines"},
		{"diagnostics", `{"action":"close-conn","id":"absent"}`, "operation_failed"},
		{"diagnostics", `{"action":"dns-lookup","domain":"invalid input"}`, "invalid_parameters"},
		{"routing", `{"action":"explain","host":"invalid input"}`, "invalid_parameters"},
		{"settings", `{"action":"get"}`, "core_stopped"},
		{"routing", `{"action":"explain","host":"probe.test"}`, "direct"},
		{"diagnostics", `{"action":"dns-lookup","domain":"probe.test"}`, "dns-direct"},
		{"diagnostics", `{"action":"dns-lookup","domain":"remote.test"}`, "dns-remote"},
		{"diagnostics", `{"action":"dns-lookup","domain":"remote.test","server":"remote"}`, "dns-remote"},
		{"diagnostics", `{"action":"dns-lookup","domain":"probe.test","server":"invalid-server"}`, "invalid_parameters"},
		{"proxy_control", `{"action":"stop"}`, "permission_denied"},
		{"proxy_control", `{"action":"mode-set","mode":"RULE","dryRun":true}`, "success"},
	} {
		body := post(keys.BearerToken, test[0], test[1])
		if test[2] == "dns-remote" && (!strings.Contains(body, "198.51.*.*") || !strings.Contains(body, "public")) {
			t.Fatal("missing remote DNS prefix or class")
		}
		if test[2] == "dns-direct" && (!strings.Contains(body, "127.0.*.*") || !strings.Contains(body, "loopback")) {
			t.Fatal("missing direct DNS prefix or class")
		}
		if !validReply(body, test[2] == "permission_denied" || test[2] == "core_stopped" || test[2] == "operation_failed" || test[2] == "invalid_parameters") || strings.Contains(body, "_agentError") ||
			!strings.Contains(body, test[2]) || strings.Contains(body, "private-fixture") || strings.Contains(body, "127.0.0.1") || strings.Contains(body, "198.51.100.7") || strings.Contains(body, "_reload") {
			t.Fatalf("invalid mobile result for %s, expected %s", test[0], test[2])
		}
	}
	for _, tool := range []struct{ name, args string }{
		{"nodes", `{"action":"list"}`}, {"routing", `{"action":"list"}`},
	} {
		body := post(keys.BearerToken, tool.name, tool.args)
		if !validReply(body, false) || !strings.Contains(body, "_agentError") {
			t.Fatal("a literal label was mistaken for an error")
		}
	}
	tracker := newTrafficTracker(nil)
	for i := range 10000 {
		e := tracker.buildEntry(adapter.InboundContext{Network: "tcp"}, nil, nil, new(atomic.Int64), new(atomic.Int64), nil)
		e.destination = "probe.test:443"
		e.process = "org.example.app"
		if i%2 == 0 {
			e.failure.Store(agentmcp.ResetFailure())
		}
		tracker.removeEntry(e)
	}
	ring := remote.current.Load().manager.Recent()
	if tracker.Count() != 0 || len(ring.List(0, false)) != 200 || len(ring.List(0, true)) != 100 {
		t.Fatal("mobile leave path")
	}
	last := ring.List(1, true)[0]
	if last.ProcessName != "org.example.app" || last.DestinationHostMasked != "***" || last.DestinationPort != 443 || last.ReasonCode != "connection_reset" || last.RuleType != "final" {
		t.Fatal("incomplete mobile failure details")
	}
	left, right := net.Pipe()
	defer right.Close()
	c := tracker.RoutedConnection(nil, left, adapter.InboundContext{Network: "tcp"}, nil, nil)
	_ = N.CloseOnHandshakeFailure(c, nil, errors.New("timeout hidden-value"))
	if tracker.Count() != 0 || ring.List(1, true)[0].ReasonCode != "timeout" {
		t.Fatal("handshake failure not recorded")
	}
	for _, rotate := range []bool{true, false} {
		result := make(chan string, 1)
		go func(token string) { result <- post(token, "proxy_control", `{"action":"mode-set","mode":"RULE"}`) }(keys.BearerToken)
		var ticket string
		select {
		case ticket = <-host.received:
		case <-time.After(3 * time.Second):
			t.Fatal("no bridge call")
		}
		if rotate {
			configure()
		}
		host.resume <- struct{}{}
		response := <-result
		if !validReply(response, rotate) || AgentCommitAllowed(ticket) {
			t.Fatal("stale ticket")
		}
	}
	select {
	case <-host.reload:
	case <-time.After(2 * time.Second):
		t.Fatal("no reload")
	}
	select {
	case <-host.reload:
		t.Fatal("unexpected additional reload")
	case <-time.After(50 * time.Millisecond):
	}
	if Stop() != nil || remote.current.Load() != nil || post(keys.BearerToken, "status", "{}") != "" {
		t.Fatal("listener outlived VPN")
	}
}

func TestMobileTrackedFlowAttachClose(t *testing.T) {
	tracker := newTrafficTracker(nil)
	for range 1000 {
		f := tracker.RoutedFlow(nil, adapter.InboundContext{Network: "udp"}, nil, nil)
		done := make(chan struct{})
		go func() { f.AttachFlow(nil); close(done) }()
		f.CloseFlow(tun.FlowCloseReset)
		<-done
		if tracker.Count() != 0 {
			t.Fatal("late attach leaked a closed flow")
		}
	}
}

type mockPhysicalPlatform struct {
	boundHandle atomic.Int64
}

func (m *mockPhysicalPlatform) ProtectFd(int32) bool { return true }
func (m *mockPhysicalPlatform) BindPhysicalSocket(_ int32, handle int64) bool {
	m.boundHandle.Store(handle)
	return true
}
func (m *mockPhysicalPlatform) FindConnectionOwner(int32, string, int32, string, int32) int32 {
	return -1
}
func (m *mockPhysicalPlatform) PackageNameByUid(int32) string { return "" }
func (m *mockPhysicalPlatform) OnLog(int32, string)           {}

func TestMobilePhysicalDNSFallbackProbe(t *testing.T) {
	_ = setupTempDirs(t)
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer pc.Close()
	go func() {
		var buf [1500]byte
		for {
			n, addr, rerr := pc.ReadFrom(buf[:])
			if rerr != nil {
				return
			}
			var req mDNS.Msg
			if req.Unpack(buf[:n]) != nil || len(req.Question) == 0 {
				continue
			}
			rep := new(mDNS.Msg).SetReply(&req)
			q := req.Question[0]
			if q.Qtype == mDNS.TypeA && strings.EqualFold(q.Name, "mail.campus.example.") {
				rep.Answer = append(rep.Answer, &mDNS.A{
					Hdr: mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 60},
					A:   net.IPv4(10, 202, 5, 9),
				})
			}
			if raw, perr := rep.Pack(); perr == nil {
				_, _ = pc.WriteTo(raw, addr)
			}
		}
	}()

	// Deliberately omit dns-physical from sing-box config (simulates empty localDnsDomainSuffixes).
	core := `{"log":{"level":"error"},"inbounds":[{"type":"mixed","listen":"127.0.0.1","listen_port":0}],"dns":{"servers":[{"type":"hosts","tag":"dns-direct","predefined":{"mail.campus.example":"198.51.100.20"}}],"final":"dns-direct"},"outbounds":[{"type":"direct","tag":"direct"}],"route":{"final":"direct"}}`
	plat := &mockPhysicalPlatform{}
	if err := Start(core, -1, plat); err != nil {
		t.Fatal(err)
	}
	defer Stop()
	defer currentPhysicalNetwork.Store(nil)
	addrPort := netip.MustParseAddrPort(pc.LocalAddr().String())
	currentPhysicalNetwork.Store(newPhysicalNetwork(4242, []netip.AddrPort{addrPort}))

	directRes, err := lookupRemoteDNS("mail.campus.example", "direct")
	if err != nil {
		t.Fatalf("direct probe failed: %v", err)
	}
	directRaw, _ := json.Marshal(directRes)
	if !strings.Contains(string(directRaw), "198.51.*.*") || !strings.Contains(string(directRaw), `"server":"dns-direct"`) {
		t.Fatalf("unexpected direct probe result: %s", directRaw)
	}

	physRes, err := lookupRemoteDNS("mail.campus.example", "physical")
	if err != nil {
		t.Fatalf("physical fallback probe failed: %v", err)
	}
	physRaw, _ := json.Marshal(physRes)
	if !strings.Contains(string(physRaw), "10.202.*.*") || !strings.Contains(string(physRaw), `"category":"private"`) || !strings.Contains(string(physRaw), `"server":"dns-physical"`) {
		t.Fatalf("unexpected physical probe result: %s", physRaw)
	}
	if plat.boundHandle.Load() != 4242 {
		t.Fatalf("expected BindPhysicalSocket handle 4242, got %d", plat.boundHandle.Load())
	}
}
func TestAgentOverrideWarningsDoNotEchoConfig(t *testing.T) {
	candidate, err := AgentApplyOverride(`{"route":{},"outbounds":[{"type":"direct","tag":"direct"}]}`, `{"enabled":true,"prependRules":["INVALID,example.test,direct"]}`, "", "direct", "RULE")
	if err != nil {
		t.Fatal(err)
	}
	if candidate.WarningsJson == "[]" || strings.Contains(candidate.WarningsJson, "example.test") {
		t.Fatal("unsafe or missing warning")
	}
}

func TestOverridePolicyTargets(t *testing.T) {
	for raw, want := range map[string]bool{
		`{"enabled":true,"prependRules":null,"appendNodeGroups":null,"appendRules":["# demo,AI","DOMAIN-KEYWORD,AI,DIRECT"]}`: false,
		`{"enabled":true,"appendRules":["MATCH,AI"]}`:                                         true,
		`{"enabled":true,"prependRules":["DOMAIN-REGEX,^[a-z]{2,4}$,pg:AI,no-resolve"]}`:      true,
		`{"enabled":true,"prependRules":["{\"outbound\":\"AI\"}"]}`:                           true,
		`{"enabled":false,"appendRules":["MATCH,AI"]}`:                                        false,
		`{"enabled":true,"appendNodeGroups":[{"targetGroupTag":"*","memberRefs":["pg:AI"]}]}`: true,
	} {
		got, err := AgentOverrideReferencesPolicy(raw, "AI")
		if err != nil || got != want {
			t.Fatal(raw, err)
		}
	}
}
