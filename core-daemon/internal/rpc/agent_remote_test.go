package rpc

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func desktopRemote(t *testing.T, s *Server, op string, p any) any {
	t.Helper()
	raw, _ := json.Marshal(p)
	v, err := s.dispatch("agent/remote/"+op, raw)
	if err != nil {
		t.Fatal(op, err)
	}
	return v
}

type remoteClient struct {
	url, key string
	http     *http.Client
}

func remoteLoopback(t *testing.T, s *Server) *remoteClient {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	ln.Close()
	st := desktopRemote(t, s, "update", map[string]any{"localEnabled": true, "localPort": port}).(map[string]any)
	t.Cleanup(s.closeRemote)
	if st["localState"] != "ready" || st["permission"] != "readonly" {
		t.Fatal("incorrect default remote access")
	}
	client := &remoteClient{
		url:  desktopRemote(t, s, "copy", map[string]string{"target": "local"}).(string),
		key:  desktopRemote(t, s, "copy", map[string]string{"target": "token"}).(string),
		http: &http.Client{Transport: &http.Transport{}, Timeout: 10 * time.Second},
	}
	t.Cleanup(client.http.CloseIdleConnections)
	return client
}

func (c *remoteClient) post(method string, params any) (int, []byte, error) {
	b, _ := json.Marshal(map[string]any{"method": method, "id": 7, "jsonrpc": "2.0", "params": params})
	req, err := http.NewRequest(http.MethodPost, c.url, bytes.NewReader(b))
	if err != nil {
		return 0, nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+c.key)
	resp, err := c.http.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	return resp.StatusCode, body, err
}

func (c *remoteClient) rpc(t *testing.T, method string, params any) string {
	t.Helper()
	code, body, err := c.post(method, params)
	if err != nil || code != 200 || bytes.Contains(body, []byte(c.key)) || bytes.Contains(body, []byte("hidden-value")) {
		t.Fatal(method, "unsafe or incomplete HTTP response", code)
	}
	var response struct {
		ID     int
		Error  *RPCError
		Result json.RawMessage
	}
	if json.Unmarshal(body, &response) != nil || response.ID != 7 || response.Error != nil || !json.Valid(response.Result) {
		t.Fatal(method, "invalid result", response.Error)
	}
	if method == "tools/call" || method == "resources/read" {
		type text struct{ Text string }
		var payload struct {
			Content, Contents []text
			IsError           bool
		}
		if json.Unmarshal(response.Result, &payload) != nil || payload.IsError {
			t.Fatal("bad envelope")
		}
		contents := append(payload.Content, payload.Contents...)
		if len(contents) != 1 || !json.Valid([]byte(contents[0].Text)) {
			t.Fatal("missing JSON content")
		}
		return contents[0].Text
	}
	return string(response.Result)
}

func invocation(name string, args map[string]any) map[string]any {
	return map[string]any{"name": "hacbox_" + name, "arguments": args}
}

func (c *remoteClient) tool(t *testing.T, name string, args map[string]any) string {
	t.Helper()
	return c.rpc(t, "tools/call", invocation(name, args))
}

// This SOCKS endpoint terminates one UDP probe locally. It never forwards
// the request to the address in the datagram header.
func localProbeRelay(t *testing.T) int {
	t.Helper()
	tcp, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		tcp.Close()
		t.Fatal(err)
	}
	done := make(chan struct{})
	t.Cleanup(func() { tcp.Close(); udp.Close(); <-done })
	go func() {
		defer close(done)
		c, err := tcp.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		deadline := time.Now().Add(6 * time.Second)
		_ = c.SetDeadline(deadline)
		_ = udp.SetDeadline(deadline)
		var buf [512]byte
		if _, err = io.ReadFull(c, buf[:2]); err != nil || buf[0] != 5 {
			return
		}
		if _, err = io.ReadFull(c, buf[:int(buf[1])]); err != nil {
			return
		}
		if _, err = c.Write([]byte{5, 0}); err != nil {
			return
		}
		if _, err = io.ReadFull(c, buf[:10]); err != nil || buf[1] != 3 || buf[3] != 1 {
			return
		}
		reply := []byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 0}
		binary.BigEndian.PutUint16(reply[8:], uint16(udp.LocalAddr().(*net.UDPAddr).Port))
		if _, err = c.Write(reply); err != nil {
			return
		}
		n, src, err := udp.ReadFrom(buf[:])
		if err != nil || n < 27 || buf[3] != 1 || binary.BigEndian.Uint16(buf[8:]) != 53 {
			return
		}
		buf[12] |= 0x80
		_, _ = udp.WriteTo(buf[:n], src)
		_, _ = io.Copy(io.Discard, c)
	}()
	return tcp.Addr().(*net.TCPAddr).Port
}

func (s *Server) testRuntimeGeneration() uint64 {
	s.opMu.Lock()
	defer s.opMu.Unlock()
	return s.runtimeGen
}

func waitRemoteReload(t *testing.T, s *Server, before uint64) {
	t.Helper()
	end := time.Now().Add(10 * time.Second)
	for s.testRuntimeGeneration() == before && time.Now().Before(end) {
		time.Sleep(10 * time.Millisecond)
	}
	if s.testRuntimeGeneration() == before || !s.engine.IsRunning() {
		t.Fatal("scheduled reload did not complete")
	}
}

func TestRemoteAgentHTTPWorkflow(t *testing.T) {
	s, group, first, second := newPolicySelectionServer(t, "")
	st, err := s.store.UpdateSettings(func(st *model.AppSettings) {
		st.Tailscale.AuthKey = "hidden-value"
		st.WebdavPassword = "hidden-value"
	})
	if err != nil {
		t.Fatal(err)
	}
	cfg := fmt.Sprintf(`{
        "dns":{"servers":[{"type":"hosts","tag":"other"},{"type":"hosts","tag":"fixture","predefined":{"probe.test":"127.0.0.1"}}],"rules":[{"domain":"probe.test","server":"fixture"}],"final":"other"},
        "inbounds":[{"type":"mixed","listen":"127.0.0.1","listen_port":%d}],
        "outbounds":[{"type":"direct","tag":"direct"},{"type":"socks","tag":"fixture","server":"127.0.0.1","server_port":%d}],
        "route":{"final":"direct"}
    }`, st.MixedPort, localProbeRelay(t))
	if err := s.engine.Start(cfg); err != nil {
		t.Fatal(err)
	}
	s.state = model.StateRunning
	s.activeProfileID = first.ID
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(204) }))
	defer server.Close()
	proxy, _ := url.Parse(fmt.Sprintf("http://127.0.0.1:%d", st.MixedPort))
	loop := http.Client{Transport: &http.Transport{Proxy: http.ProxyURL(proxy), DisableKeepAlives: true}, Timeout: 4 * time.Second}
	res, err := loop.Get(server.URL)
	if err != nil {
		t.Fatal(err)
	}
	res.Body.Close()
	end := time.Now().Add(time.Second)
	for len(s.engine.RecentConnections(1, false)) == 0 && time.Now().Before(end) {
		time.Sleep(time.Millisecond)
	}
	c := remoteLoopback(t, s)
	c.rpc(t, "initialize", map[string]string{"protocolVersion": "2025-06-18"})
	tools := c.rpc(t, "tools/list", nil)
	if strings.Count(tools, `"name":"hacbox_`) != 10 {
		t.Fatal("unexpected tool count")
	}
	for _, resource := range []string{"status", "routing", "recent-failures"} {
		c.rpc(t, "resources/read", map[string]string{"uri": "hacbox://" + resource})
	}
	if recent := c.tool(t, "diagnostics", map[string]any{"action": "recent-connections"}); !strings.Contains(recent, `"durationMs"`) {
		t.Fatal("missing closed connection")
	}
	for _, args := range []map[string]any{
		{"action": "dns-lookup", "domain": "probe.test"}, {"action": "udp-test", "outbound": "fixture"},
	} {
		value := c.tool(t, "diagnostics", args)
		if args["action"] == "dns-lookup" && !strings.Contains(value, `"server":"fixture"`) {
			t.Fatal("wrong DNS route")
		}
		if !strings.Contains(value, `"success":true`) || strings.Contains(value, "127.0.0.1") {
			t.Fatal(args["action"], "failed or unmasked")
		}
	}
	c.tool(t, "routing", map[string]any{"action": "explain", "host": "probe.test"})
	for tool, action := range map[string]string{"status": "status", "nodes": "list", "proxy_control": "mode-get", "app_proxy": "list", "tailscale": "status", "settings": "get", "rollback": "list"} {
		c.tool(t, tool, map[string]any{"action": action})
	}
	body := map[string]any{"action": "set", "settings": map[string]any{"sniffEnabled": !st.SniffEnabled}}
	if _, denied, _ := c.post("tools/call", invocation("settings", body)); !bytes.Contains(denied, []byte("-32003")) {
		t.Fatal("readonly allowed write")
	}
	desktopRemote(t, s, "update", map[string]int{"leaseMinutes": 15})
	body["dryRun"] = true
	c.tool(t, "settings", body)
	if s.store.Settings().SniffEnabled != st.SniffEnabled || len(s.history().IDs()) != 0 {
		t.Fatal("dry run mutated state")
	}
	delete(body, "dryRun")
	before := s.testRuntimeGeneration()
	result := c.tool(t, "settings", body)
	var receipt struct {
		Scheduled  bool
		SnapshotID string
	}
	if json.Unmarshal([]byte(result), &receipt) != nil || !receipt.Scheduled || len(receipt.SnapshotID) != 36 || s.store.Settings().SniffEnabled == st.SniffEnabled || s.testRuntimeGeneration() != before {
		t.Fatal("expected a flushed response before reload")
	}
	waitRemoteReload(t, s, before)
	audit := c.tool(t, "rollback", map[string]any{"action": "audit"})
	if !strings.Contains(audit, receipt.SnapshotID) {
		t.Fatal("missing audit or redacted snapshot identifier")
	}
	before = s.testRuntimeGeneration()
	c.tool(t, "rollback", map[string]any{"action": "apply", "snapshotId": receipt.SnapshotID})
	waitRemoteReload(t, s, before)
	if s.store.Settings().SniffEnabled != st.SniffEnabled {
		t.Fatal("rollback failed")
	}
	before = s.testRuntimeGeneration()
	for _, sel := range []map[string]any{
		{"action": "select", "id": formatID(second.ID)},
		{"action": "policy-select", "group": group.Tag, "target": formatID(first.ID)},
	} {
		if !strings.Contains(c.tool(t, "nodes", sel), `"wouldReload":false`) {
			t.Fatal("live selector scheduled a restart")
		}
	}
	checkPolicySelection(t, s, first)
	if s.testRuntimeGeneration() != before {
		t.Fatal("selector restarted runtime")
	}
	desktopRemote(t, s, "update", map[string]int{"leaseMinutes": 0})
	if _, denied, _ := c.post("tools/call", invocation("settings", body)); !bytes.Contains(denied, []byte("-32003")) {
		t.Fatal("revoked write lease still active")
	}
	t.Log("loopback MCP initialize, 10 tools, 3 resources, closed TCP, core DNS, SOCKS UDP, routing, dry run, lease, flushed write, audit, rollback and hot selections passed")
}

func TestRemoteAgentOwnershipAndIsolation(t *testing.T) {
	s := newTestRPCServer(t)
	defaults := desktopRemote(t, s, "status", nil).(map[string]any)
	if defaults["localEnabled"] != false || s.remote.manager.Load() != nil {
		t.Fatal("remote default enabled")
	}
	if _, err := os.Stat(filepath.Join(s.dataDir, remoteSecretFile)); !os.IsNotExist(err) {
		t.Fatal("status created credentials")
	}
	occupied, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer occupied.Close()
	for _, p := range []string{
		fmt.Sprintf(`{"localEnabled":true,"localPort":%d}`, occupied.Addr().(*net.TCPAddr).Port),
		fmt.Sprintf(`{"localEnabled":true,"localPort":%d}`, s.store.Settings().MixedPort),
		`{"funnelEnabled":true}`, `{"funnelEnabled":true,"confirmFunnel":true}`,
		`{"tailnetEnabled":true,"tailnetPort":444}`, `{"permission":"root"}`,
	} {
		if _, err := s.dispatch("agent/remote/update", json.RawMessage(p)); err == nil {
			t.Fatal("invalid grant accepted")
		}
	}
	if _, err := os.Stat(filepath.Join(s.dataDir, remoteSecretFile)); !os.IsNotExist(err) {
		t.Fatal("invalid grants persisted")
	}
	c := remoteLoopback(t, s)
	peer := &Server{dataDir: s.dataDir, store: s.store, engine: s.engine}
	if _, err := peer.dispatch("agent/remote/rotate", json.RawMessage(`{"target":"token"}`)); err == nil {
		t.Fatal("concurrent owner rewrote active credentials")
	}
	if agent.Required("agent/remote/copy") != 0 || agent.Required("agent/remote/update") != 0 {
		t.Fatal("management capability exposed to agent")
	}
	if runtime.GOOS != "windows" {
		info, err := os.Stat(filepath.Join(s.dataDir, remoteSecretFile))
		if err != nil || info.Mode().Perm() != 0600 {
			t.Fatal("credential file is not private")
		}
	}
	f := s.remote.file
	b, _ := json.Marshal(desktopRemote(t, s, "status", nil))
	if bytes.Contains(b, []byte(c.key)) || bytes.Contains(b, []byte(f.FunnelPathSlug)) {
		t.Fatal("sensitive status")
	}
	desktopRemote(t, s, "rotate", map[string]any{"target": "path"})
	if s.remote.file.FunnelPathSlug == f.FunnelPathSlug || s.remote.file.BearerToken != c.key {
		t.Fatal("path rotation affected bearer")
	}
	desktopRemote(t, s, "rotate", map[string]any{"target": "token"})
	if code, _, _ := c.post("ping", nil); code != 401 {
		t.Fatal("old token accepted")
	}
	c.key = desktopRemote(t, s, "copy", map[string]any{"target": "token"}).(string)
	c.rpc(t, "ping", nil)
	state, err := os.ReadFile(filepath.Join(s.dataDir, "hacbox-state.json"))
	if err != nil || bytes.Contains(state, []byte(c.key)) || bytes.Contains(state, []byte(s.remote.file.FunnelPathSlug)) {
		t.Fatal("credentials included in state")
	}
	backup, err := s.store.ExportBackupJSON()
	if err != nil || strings.Contains(backup, c.key) || strings.Contains(backup, s.remote.file.FunnelPathSlug) {
		t.Fatal("credentials included in exported backup")
	}
	if _, err := s.dispatch("settings/update", json.RawMessage(`{"fields":["sniffEnabled"],"settings":{"sniffEnabled":false}}`)); err != nil {
		t.Fatal(err)
	}
	if cfg := s.remote.file.Config; cfg != f.Config {
		t.Fatal("ordinary settings rewrote remote settings")
	}
	c.http.CloseIdleConnections()
	s.closeRemote()
	s.startRemote()
	if s.remote.manager.Load() == nil || s.remote.manager.Load().Status().Local != "ready" {
		t.Fatal("stored grant did not rebind")
	}
	c.rpc(t, "ping", nil)
	desktopRemote(t, s, "update", map[string]bool{"localEnabled": false})
	if _, _, err := c.post("ping", nil); err == nil {
		t.Fatal("listener remained active")
	}
}

func TestRemoteAgentQueuedPublicationRevoked(t *testing.T) {
	for _, revocation := range []string{"rotate", "revoke"} {
		t.Run(revocation, func(t *testing.T) {
			s := newTestRPCServer(t)
			before, err := s.store.UpdateSettings(func(st *model.AppSettings) { st.OutboundMode = "DIRECT" })
			if err != nil {
				t.Fatal(err)
			}
			s.state = model.StateStopped
			c := remoteLoopback(t, s)
			desktopRemote(t, s, "update", map[string]int{"leaseMinutes": 15})
			s.opMu.Lock()
			done := make(chan bool, 1)
			go func() {
				code, body, err := c.post("tools/call", invocation("settings", map[string]any{"action": "set", "settings": map[string]bool{"sniffEnabled": !before.SniffEnabled}}))
				done <- err == nil && code == 200 && bytes.Contains(body, []byte(`"isError":true`)) && bytes.Contains(body, []byte("permission_denied"))
			}()
			deadline := time.Now().Add(4 * time.Second)
			for s.agent.writes.TryLock() {
				s.agent.writes.Unlock()
				if time.Now().After(deadline) {
					s.opMu.Unlock()
					t.Fatal("remote writer never reached the gate")
				}
				time.Sleep(time.Millisecond)
			}
			if revocation == "rotate" {
				_, err = s.dispatch("agent/remote/rotate", json.RawMessage(`{"target":"token"}`))
			} else {
				_, err = s.dispatch("agent/remote/update", json.RawMessage(`{"leaseMinutes":0}`))
			}
			s.opMu.Unlock()
			if ok := <-done; err != nil || !ok || s.store.Settings().SniffEnabled != before.SniffEnabled || len(s.history().IDs()) != 0 {
				t.Fatal("queued operation survived revocation")
			}
		})
	}
}

func TestRemoteAgentInstalledUsesVisibleNamesOnly(t *testing.T) {
	s := newTestRPCServer(t)
	s.installedPathsCacheValid = true
	s.installedPathsCacheAt = time.Now()
	s.installedPathsCache = []model.InstalledAppInfo{
		{Name: "Fixture One", ExecPath: filepath.Join("hidden-value", "first"), BundleID: "test.first"},
		{Name: "Fixture Two", ExecPath: filepath.Join("hidden-value", "second"), BundleID: "test.second"},
		{Name: "Fixture Three", ExecPath: filepath.Join("hidden-value", "third")},
	}
	result, err := s.agentRequest(nil, "agent/appProxy/installed", json.RawMessage(`{"keyword":"fixture","limit":1,"offset":1}`))
	data, _ := json.Marshal(result)
	if err != nil || !bytes.Contains(data, []byte("second")) || bytes.Contains(data, []byte("third")) || bytes.Contains(data, []byte("hidden-value")) {
		t.Fatal("unexpected app projection")
	}
	result, err = s.agentRequest(nil, "agent/appProxy/installed", json.RawMessage(`{"keyword":"hidden-value"}`))
	data, _ = json.Marshal(result)
	if err != nil || string(data) != "[]" {
		t.Fatal("search revealed a hidden path")
	}
}

func TestRemoteAgentRotationAtSubscriptionCommit(t *testing.T) {
	s := newTestRPCServer(t)
	s.state = model.StateStopped
	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, "proxies:\n  - {name: Fixture, type: socks5, server: entry.example, port: 1080}\n")
	}))
	defer provider.Close()
	g, err := s.store.CreateGroup(model.ProxyGroup{Name: "Fixture", Type: model.GroupSubscription, SubscriptionUrl: provider.URL})
	if err != nil {
		t.Fatal(err)
	}
	c := remoteLoopback(t, s)
	desktopRemote(t, s, "update", map[string]string{"permission": "admin"})
	s.trafficMu.Lock()
	done := make(chan bool, 1)
	go func() {
		code, body, err := c.post("tools/call", invocation("nodes", map[string]any{"action": "subscription-refresh", "groupId": g.ID}))
		done <- err == nil && code == 200 && bytes.Contains(body, []byte(`"isError":true`)) && bytes.Contains(body, []byte("permission_denied"))
	}()
	deadline := time.Now().Add(5 * time.Second)
	for len(s.history().IDs()) == 0 && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	prepared := len(s.history().IDs()) > 0
	_, err = s.dispatch("agent/remote/rotate", json.RawMessage(`{"target":"token"}`))
	s.trafficMu.Unlock()
	if denied := <-done; !prepared || err != nil || !denied || len(s.store.Profiles()) != 0 || len(s.history().IDs()) != 0 {
		t.Fatal("staged remote mutation failed at publication boundary")
	}
}

func TestRemoteStoppedCoreError(t *testing.T) {
	c := remoteLoopback(t, newTestRPCServer(t))
	code, body, err := c.post("tools/call", invocation("diagnostics", map[string]any{"action": "dns-lookup", "domain": "probe.test"}))
	if err != nil || code != 200 || !bytes.Contains(body, []byte(`"isError":true`)) || !bytes.Contains(body, []byte("core_stopped")) || bytes.Contains(body, []byte("probe.test")) {
		t.Fatal("missing safe stopped-core result")
	}
}
