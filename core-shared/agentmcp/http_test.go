package agentmcp

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"runtime"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
	"unsafe"

	"github.com/sagernet/sing-box/adapter"
)

func credentials(t *testing.T) Secrets {
	t.Helper()
	s, e := NewSecrets()
	if e != nil || !s.Valid() {
		t.Fatal("secret generation failed")
	}
	return s
}

func request(ep http.Handler, path, token, body string, modify func(*http.Request)) *httptest.ResponseRecorder {
	r := httptest.NewRequest("POST", path, strings.NewReader(body))
	r.Header.Set("Content-Type", "application/json")
	if token != "" {
		r.Header.Set("Authorization", "Bearer "+token)
	}
	if modify != nil {
		modify(r)
	}
	w := httptest.NewRecorder()
	ep.ServeHTTP(w, r)
	return w
}

const ping = `{"jsonrpc":"2.0","method":"ping","id":1}`
const stop = `{"jsonrpc":"2.0","method":"tools/call","id":2,"params":{"name":"hacbox_proxy_control","arguments":{"action":"stop"}}}`
const readStatus = `{"jsonrpc":"2.0","method":"tools/call","id":2,"params":{"name":"hacbox_status","arguments":{}}}`

func TestHTTPBoundary(t *testing.T) {
	keys := credentials(t)
	m := New(func(c *Call) (any, error) { return nil, errors.New("sensitive cause") })
	defer m.Close()
	if err := m.Configure(Config{Funnel: true, Tailnet: true}, keys, nil); err != nil {
		t.Fatal(err)
	}
	path := "/mcp/" + keys.FunnelPathSlug
	ep := &endpoint{kind: "funnel", manager: m, limit: &limiter{sources: map[netip.Addr]bucket{}}}
	for _, test := range []struct {
		path, token, body string
		modify            func(*http.Request)
		want              int
	}{
		{"/mcp", "", ping, nil, 404}, {"/unknown", keys.BearerToken, ping, nil, 404}, {path + "?key=x", keys.BearerToken, ping, nil, 404},
		{path, "", ping, nil, 401}, {path, "bad", ping, nil, 401},
		{path, keys.BearerToken, ping, func(r *http.Request) { r.Header.Set("Origin", "") }, 403},
		{path, keys.BearerToken, ping, func(r *http.Request) { r.Header.Set("Origin", "https://example.invalid") }, 403},
		{path, keys.BearerToken, ping, func(r *http.Request) { r.Method = "GET" }, 405},
		{path, keys.BearerToken, ping, func(r *http.Request) { r.Header.Set("Content-Type", "text/plain") }, 415},
		{path, keys.BearerToken, ping, func(r *http.Request) { r.Header.Set("Mcp-Protocol-Version", "invalid") }, 400},
		{path, keys.BearerToken, strings.Repeat(" ", maxBody+1), nil, 413},
		{path, keys.BearerToken, `{"jsonrpc":"2.0","method":"notifications/initialized"}`, nil, 202},
		{path, keys.BearerToken, ping, nil, 200},
	} {
		w := request(ep, test.path, test.token, test.body, test.modify)
		if w.Code != test.want || w.Code == 404 && w.Body.Len() != 0 {
			t.Fatalf("status %d want %d", w.Code, test.want)
		}
	}
	for _, version := range []string{"2025-03-26", "2025-06-18"} {
		w := request(ep, path, keys.BearerToken, `{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"`+version+`"}}`, nil)
		if !strings.Contains(w.Body.String(), version) {
			t.Fatal("protocol negotiation")
		}
	}
	private := &endpoint{kind: "tailnet", manager: m, verify: func(context.Context, string) bool { return false }}
	if request(private, "/mcp", keys.BearerToken, ping, nil).Code != 403 {
		t.Fatal("missing WhoIs check")
	}
	for range 22 {
		_ = request(ep, path, keys.BearerToken, ping, nil)
	}
	if request(ep, path, keys.BearerToken, ping, nil).Code != 429 {
		t.Fatal("missing rate limit")
	}
	other := func(r *http.Request) { r.RemoteAddr = "127.0.0.2:4567" }
	if request(ep, path, keys.BearerToken, ping, other).Code != 200 {
		t.Fatal("source isolation")
	}
	for range 5 {
		request(ep, path, "wrong", ping, other)
	}
	if request(ep, path, keys.BearerToken, ping, other).Code != 429 {
		t.Fatal("no auth backoff")
	}
}

func TestPermissionsAndEpoch(t *testing.T) {
	keys := credentials(t)
	cfg := Config{Android: true, Funnel: true}
	var count atomic.Int32
	waiting := make(chan struct{})
	resume := make(chan struct{})
	m := New(func(c *Call) (any, error) {
		if count.Load() == 1 {
			close(waiting)
			<-resume
		}
		if !c.Valid() {
			return nil, errors.New("denied")
		}
		count.Add(1)
		return true, nil
	})
	defer m.Close()
	ep := &endpoint{kind: "funnel", manager: m}
	configure := func() {
		t.Helper()
		if err := m.Configure(cfg, keys, nil); err != nil {
			t.Fatal(err)
		}
	}
	configure()
	call := func(payload string) bool {
		return strings.Contains(request(ep, "/mcp/"+keys.FunnelPathSlug, keys.BearerToken, payload, nil).Body.String(), `"isError":false`)
	}
	if call(stop) {
		t.Fatal("readonly write")
	}
	cfg.WriteLeaseLevel = "control"
	cfg.WriteLeaseUntilMs = time.Now().Add(time.Hour).UnixMilli()
	configure()
	if call(stop) {
		t.Fatal("remote stop requires explicit grant")
	}
	cfg.AllowRemoteStop = true
	configure()
	if call(stop) {
		t.Fatal("control must not stop a remote core")
	}
	cfg.WriteLeaseLevel = "admin"
	configure()
	for _, extra := range []string{`,"dryRun":false,"dryRun":true`, `,"dryrun":true`, `,"dryRun":null`, `,"dryRun":"true"`} {
		if call(strings.Replace(stop, `"stop"`, `"stop"`+extra, 1)) {
			t.Fatal("invalid preview")
		}
	}
	if !call(stop) {
		t.Fatal("lease not honored")
	}
	cfg.WriteLeaseUntilMs = time.Now().UnixMilli()
	configure()
	if call(stop) {
		t.Fatal("expired lease")
	}
	cfg.Permission = "admin"
	configure()
	result := make(chan bool, 1)
	go func() { result <- call(stop) }()
	<-waiting
	old := keys
	keys = credentials(t)
	configure()
	close(resume)
	if <-result || count.Load() != 1 {
		t.Fatal("stale commit")
	}
	if request(ep, "/mcp/"+old.FunnelPathSlug, keys.BearerToken, ping, nil).Code != 404 || request(ep, "/mcp/"+keys.FunnelPathSlug, old.BearerToken, ping, nil).Code != 401 {
		t.Fatal("rotation")
	}
}

func TestCatalogAndRedaction(t *testing.T) {
	keys := credentials(t)
	m := New(func(c *Call) (any, error) {
		return object{"id": "42", "name": "https://example.invalid/private", "password": "fixture", "authKey": "fixture", "private_key": "fixture", "uuid": "fixture", "psk": "fixture", "user": keys.BearerToken, "more": []any{keys.FunnelPathSlug, object{"cloudSync": "fixture", "externalController": "fixture", "subscriptionUrl": "fixture"}}}, nil
	})
	defer m.Close()
	if err := m.Configure(Config{Tailnet: true, Permission: "admin", AllowRemoteStop: true}, keys, nil); err != nil {
		t.Fatal(err)
	}
	ep := &endpoint{manager: m, kind: "tailnet", verify: func(context.Context, string) bool { return true }}
	check := func(payload string) {
		t.Helper()
		w := request(ep, "/mcp", keys.BearerToken, payload, nil)
		if w.Code != 200 || !strings.Contains(w.Body.String(), "redacted") {
			t.Fatal("missing result")
		}
		for _, v := range []string{"example.invalid", "fixture", keys.BearerToken, keys.FunnelPathSlug} {
			if strings.Contains(w.Body.String(), v) {
				t.Fatal("sensitive result")
			}
		}
	}
	if len(catalog()) != 10 || len(resources) != 3 {
		t.Fatal("catalog size")
	}
	raw, _ := json.Marshal(catalog())
	t.Logf("tools schema %d bytes", len(raw))
	for _, tool := range tools {
		for _, a := range tool.actions {
			args := object{"action": a.name}
			for _, key := range strings.Fields(a.required) {
				args[key] = "x"
				switch key {
				case "hops":
					args[key] = []string{"node:1", "node:2"}
				case "groupId", "position":
					args[key] = 1
				case "enabled":
					args[key] = true
				case "settings":
					args[key] = object{"mixedPort": 8080}
				}
			}
			if Required("agent/"+a.method) > Read {
				args["dryRun"] = true
			}
			data, _ := json.Marshal(object{"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": object{"name": tool.name, "arguments": args}})
			check(string(data))
		}
	}
	for _, r := range resources {
		check(`{"jsonrpc":"2.0","id":1,"method":"resources/read","params":{"uri":"` + r.uri + `"}}`)
	}
}

func TestResponsePrecedesReload(t *testing.T) {
	fired := make(chan time.Time, 1)
	m := New(func(c *Call) (any, error) {
		c.AfterFlush = func() { fired <- time.Now() }
		return object{"ok": true}, nil
	})
	defer m.Close()
	keys := credentials(t)
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := ln.Addr().String()
	port := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()
	if err = m.Configure(Config{Local: true, LocalPort: port, Permission: "admin", AllowRemoteStop: true}, keys, nil); err != nil {
		t.Fatal(err)
	}
	req, _ := http.NewRequest("POST", "http://"+addr+"/mcp", strings.NewReader(stop))
	req.Header.Set("Authorization", "Bearer "+keys.BearerToken)
	req.Header.Set("Content-Type", "application/json")
	start := time.Now()
	client := &http.Client{Transport: &http.Transport{DisableKeepAlives: true}, Timeout: 3 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal("POST failed")
	}
	b, err := io.ReadAll(resp.Body)
	_ = resp.Body.Close()
	if err != nil || resp.StatusCode != 200 || !json.Valid(b) || !bytes.Contains(b, []byte("result")) {
		t.Fatal("truncated response")
	}
	select {
	case when := <-fired:
		if when.Sub(start) < 140*time.Millisecond {
			t.Fatal("early reload")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("missing deferred work")
	}
}

func TestMobileConnectionBudget(t *testing.T) {
	var r Ring
	for i := range 10000 {
		r.Add("tcp", "domain=private", strconv.Itoa(i), time.Now(), int64(i), 3, i%2 == 0)
	}
	got := r.List(0, false)
	if len(got) != 200 || got[0].Upload != 9999 || got[199].Upload != 9800 || len(r.List(0, true)) != 100 || got[0].Rule != "domain" {
		t.Fatal("ring order or size")
	}
	size := unsafe.Sizeof(r)
	if size >= 64<<10 {
		t.Fatal("memory budget exceeded")
	}
	t.Logf("ring=%d bytes including inline labels", size)
	before := runtime.NumGoroutine()
	m := New(nil)
	for range 10 {
		m.Close()
	}
	if m.Recent() != nil || m.loop != nil || m.stopRemote != nil {
		t.Fatal("disabled allocation")
	}
	t.Logf("disabled goroutines delta=%d", runtime.NumGoroutine()-before)
}

func TestNeedsLoginAndListenerGeneration(t *testing.T) {
	var count atomic.Int32
	cfg := Config{Tailnet: true, Funnel: true}
	m := New(nil)
	for range 2 {
		publish := make(chan func(*adapter.TailscaleEndpointStatus), 1)
		sub := func(ctx context.Context, cb func(*adapter.TailscaleEndpointStatus)) error {
			publish <- cb
			<-ctx.Done()
			return ctx.Err()
		}
		bind := func(ctx context.Context, _ *adapter.TailscaleEndpointStatus, kind string, port int) (net.Listener, func(context.Context, string) bool, error) {
			ln, e := net.Listen("tcp4", "127.0.0.1:0")
			if e != nil {
				return nil, nil, e
			}
			count.Add(1)
			return &trackedListener{ln, &count}, nil, nil
		}
		stop := m.watchStatus(context.Background(), sub, bind, cfg, func(context.Context) bool { return true })
		cb := <-publish
		cb(&adapter.TailscaleEndpointStatus{BackendState: "NeedsLogin"})
		waitFor := func(state string) {
			deadline := time.Now().Add(3 * time.Second)
			for m.Status().Funnel != state {
				if time.Now().After(deadline) {
					t.Fatal("state transition timeout")
				}
				time.Sleep(time.Millisecond)
			}
		}
		waitFor("waiting")
		if count.Load() != 0 {
			t.Fatal("premature bind")
		}
		cb(&adapter.TailscaleEndpointStatus{BackendState: "Running", CertDomains: []string{"device.example.invalid"}})
		waitFor("ready")
		if count.Load() != 2 {
			t.Fatal("missing listeners")
		}
		stop()
		if count.Load() != 0 {
			t.Fatal("stale listeners")
		}
	}
}

type trackedListener struct {
	net.Listener
	n *atomic.Int32
}

func (l *trackedListener) Close() error { l.n.Add(-1); return l.Listener.Close() }

func TestLeaseExpiresAtCommit(t *testing.T) {
	keys := credentials(t)
	expiredAt := time.Now().Add(120 * time.Millisecond)
	entered := false
	m := New(func(c *Call) (any, error) {
		entered = true
		time.Sleep(time.Until(expiredAt) + time.Millisecond)
		if c.Valid() {
			t.Fatal("grant still valid after expiry")
		}
		return nil, errors.New("denied")
	})
	defer m.Close()
	cfg := Config{Funnel: true, Permission: "readonly", AllowRemoteStop: true, WriteLeaseLevel: "admin", WriteLeaseUntilMs: expiredAt.UnixMilli()}
	if e := m.Configure(cfg, keys, nil); e != nil {
		t.Fatal(e)
	}
	w := request(&endpoint{kind: "funnel", manager: m}, "/mcp/"+keys.FunnelPathSlug, keys.BearerToken, stop, nil)
	if !entered || !strings.Contains(w.Body.String(), `"isError":true`) {
		t.Fatal("missing in-flight downgrade")
	}
}

func TestFailedLocalRebindKeepsListeners(t *testing.T) {
	reserve := func() net.Listener {
		ln, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		return ln
	}
	busy := reserve()
	defer busy.Close()
	previous := reserve()
	url := "http://" + previous.Addr().String() + "/mcp"
	cfg := Config{Android: true, Local: true, LocalPort: previous.Addr().(*net.TCPAddr).Port, Tailnet: true}
	previous.Close()
	keys := credentials(t)
	m := New(nil)
	defer m.Close()
	if err := m.Configure(cfg, keys, nil); err != nil {
		t.Fatal(err)
	}
	auth, ln, ring := m.auth.Load(), m.loop, m.Recent()
	cfg.LocalPort = busy.Addr().(*net.TCPAddr).Port
	if err := m.Configure(cfg, keys, nil); err == nil {
		t.Fatal("accepted occupied port")
	}
	if m.auth.Load() != auth || m.loop != ln || m.Recent() != ring || m.Status().Tailnet != "waiting" {
		t.Fatal("failed rebind changed active generation")
	}
	client := http.Client{Transport: &http.Transport{DisableKeepAlives: true}, Timeout: 3 * time.Second}
	req, _ := http.NewRequest("POST", url, strings.NewReader(ping))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+keys.BearerToken)
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	if err != nil || resp.StatusCode != 200 || !bytes.Contains(body, []byte(`"result"`)) {
		t.Fatal("original listener unavailable")
	}
}
func TestOverrideArgumentsAndEmptyArrays(t *testing.T) {
	keys := credentials(t)
	calls := 0
	m := New(func(c *Call) (any, error) {
		calls++
		if !strings.Contains(string(c.Params), `"appendRules":[]`) {
			t.Fatal("lost explicit clear")
		}
		return object{"success": true}, nil
	})
	defer m.Close()
	if err := m.Configure(Config{Tailnet: true, Permission: "control"}, keys, nil); err != nil {
		t.Fatal(err)
	}
	ep := &endpoint{manager: m, kind: "tailnet", verify: func(context.Context, string) bool { return true }}
	for _, extra := range []string{`,"jsonMergePatch":""`, ""} {
		payload := `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"hacbox_override","arguments":{"action":"set","appendRules":[]` + extra + `}}}`
		w := request(ep, "/mcp", keys.BearerToken, payload, nil)
		if strings.Contains(w.Body.String(), `"isError":true`) != (extra != "") {
			t.Fatal("wrong patch permission")
		}
	}
	if calls != 1 {
		t.Fatal("privileged patch reached handler")
	}
}
