package agentmcp

import (
	"bytes"
	"context"
	"crypto/subtle"
	"encoding/json"
	"io"
	"mime"
	"net/http"
	"net/netip"
	"sync"
	"time"
	"unicode/utf8"
)

const maxBody = 1 << 20

type sourceKey struct{}

type bucket struct {
	last, banned time.Time
	tokens       float64
	failures     int
}

type limiter struct {
	mu      sync.Mutex
	sources map[netip.Addr]bucket
}

func (l *limiter) admit(ip netip.Addr, authorized bool) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := time.Now()
	b, ok := l.sources[ip]
	if !ok {
		if len(l.sources) >= 1024 {
			for addr, entry := range l.sources {
				if now.Sub(entry.last) > time.Minute {
					delete(l.sources, addr)
				}
			}
			if len(l.sources) >= 1024 {
				return false
			}
		}
		b = bucket{last: now, tokens: 20}
	}
	if now.Before(b.banned) {
		return false
	}
	b.tokens = min(20, b.tokens+now.Sub(b.last).Seconds())
	if b.tokens < 1 {
		return false
	}
	b.tokens--
	b.last = now
	if authorized {
		b.failures = 0
	} else {
		b.failures++
		if b.failures >= 5 {
			b.banned = now.Add(time.Second << min(6, b.failures-5))
		}
	}
	l.sources[ip] = b
	return true
}

type endpoint struct {
	manager *Manager
	kind    string
	verify  func(context.Context, string) bool
	limit   *limiter
}

func (ep *endpoint) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	m := ep.manager
	state := m.auth.Load()
	if state == nil || r.Context().Err() != nil ||
		(ep.kind == "local" && !state.cfg.Local) || (ep.kind == "tailnet" && !state.cfg.Tailnet) || (ep.kind == "funnel" && !state.cfg.Funnel) {
		rejectHTTP(w, r, 404)
		return
	}
	path := "/mcp"
	if ep.kind == "funnel" {
		path += "/" + state.keys.FunnelPathSlug
	}
	if r.URL.EscapedPath() != path || r.URL.RawQuery != "" || r.URL.ForceQuery {
		rejectHTTP(w, r, 404)
		return
	}
	if _, ok := r.Header["Origin"]; ok {
		rejectHTTP(w, r, 403)
		return
	}
	if r.Method != "POST" {
		w.Header().Set("Allow", "POST")
		rejectHTTP(w, r, 405)
		return
	}
	auth := len(r.Header.Values("Authorization")) == 1 && subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+state.keys.BearerToken)) == 1
	if ep.limit != nil {
		ip, ok := r.Context().Value(sourceKey{}).(netip.Addr)
		if !ok {
			addr, _ := netip.ParseAddrPort(r.RemoteAddr)
			ip = addr.Addr().Unmap()
		}
		if !ip.IsValid() || !ep.limit.admit(ip, auth) {
			rejectHTTP(w, r, 429)
			return
		}
	}
	if !auth {
		w.Header().Set("WWW-Authenticate", "Bearer")
		rejectHTTP(w, r, 401)
		return
	}
	if ep.kind == "tailnet" && (ep.verify == nil || !ep.verify(r.Context(), r.RemoteAddr)) {
		rejectHTTP(w, r, 403)
		return
	}
	media, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || len(r.Header.Values("Content-Type")) != 1 || media != "application/json" {
		rejectHTTP(w, r, 415)
		return
	}
	if v := r.Header.Get("MCP-Protocol-Version"); v != "" && !protocol(v) {
		rejectHTTP(w, r, 400)
		return
	}
	if id := r.Header.Get("Mcp-Session-Id"); len(id) > 128 {
		rejectHTTP(w, r, 400)
		return
	}
	m.requests.Add(1)
	if m.active.Add(1) > 16 {
		m.active.Add(-1)
		rejectHTTP(w, r, 429)
		return
	}
	defer m.active.Add(-1)
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxBody))
	if err != nil {
		w.WriteHeader(413)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Type", "application/json")
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	obj, ok := parseObject(dec, 0)
	if !ok || !utf8.Valid(raw) || !json.Valid(raw) {
		rpcError(w, nil, -32700, "invalid JSON")
		return
	}
	id, hasID := obj["id"]
	if obj["jsonrpc"] != "2.0" {
		rpcError(w, nil, -32600, "invalid request")
		return
	}
	method, ok := obj["method"].(string)
	if !ok || method == "" {
		rpcError(w, nil, -32600, "invalid request")
		return
	}
	if !hasID {
		w.WriteHeader(202)
		return
	}
	switch id.(type) {
	case string, json.Number:
	default:
		rpcError(w, nil, -32600, "invalid id")
		return
	}
	params, _ := obj["params"].(object)
	var result any
	switch method {
	case "initialize":
		version, _ := params["protocolVersion"].(string)
		if !protocol(version) {
			version = "2025-06-18"
		}
		result = object{"protocolVersion": version, "capabilities": object{"tools": object{}, "resources": object{}}, "serverInfo": object{"name": "hacbox", "version": "1"}}
	case "ping":
		result = object{}
	case "tools/list":
		result = object{"tools": catalog()}
	case "resources/list":
		list := []object{}
		for _, res := range resources {
			list = append(list, object{"uri": res.uri, "name": res.name, "mimeType": "application/json"})
		}
		result = object{"resources": list}
	case "tools/call", "resources/read":
		args := object{}
		var op string
		if method == "tools/call" {
			for key := range obj {
				if key != "jsonrpc" && key != "id" && key != "method" && key != "params" {
					rpcError(w, id, -32602, "invalid tool call")
					return
				}
			}
			for key := range params {
				if key != "name" && key != "arguments" && key != "_meta" {
					rpcError(w, id, -32602, "invalid tool call")
					return
				}
			}
			name, _ := params["name"].(string)
			if p, present := params["arguments"]; present {
				args, _ = p.(object)
				if args == nil {
					rpcError(w, id, -32602, "invalid arguments")
					return
				}
			}
			op, _ = resolve(name, args)
		} else {
			for _, res := range resources {
				if res.uri == params["uri"] {
					op = res.method
					if op == "agent/diag/recent" {
						args["failuresOnly"] = true
					}
					break
				}
			}
		}
		need := Required(op)
		if op == "agent/override/set" && args["jsonMergePatch"] != nil {
			need = Admin
		}
		if need == 0 {
			rpcError(w, id, -32602, "invalid parameters")
			return
		}
		scope := state.cfg.scope()
		valid := func() bool {
			current := m.auth.Load()
			return current != nil && current.epoch == state.epoch && Level(current.cfg.scope()) >= max(need, Level(scope)) &&
				!(state.cfg.Android && op == "agent/core/start") && (op != "agent/core/stop" || current.cfg.AllowRemoteStop)
		}
		if !valid() {
			operationFailed(w, id, method, RPCFailure(-32003))
			return
		}
		argJSON, _ := json.Marshal(args)
		call := &Call{Ctx: r.Context(), Method: op, Scope: scope, Params: argJSON, valid: valid}
		value, err := m.handler(call)
		if err != nil {
			if !valid() {
				err = RPCFailure(-32003)
			}
			operationFailed(w, id, method, err)
			return
		}
		if need == Read && !valid() {
			operationFailed(w, id, method, RPCFailure(-32003))
			return
		}
		if call.AfterFlush != nil {
			defer func() {
				_ = http.NewResponseController(w).Flush()
				time.AfterFunc(150*time.Millisecond, call.AfterFlush)
			}()
		}
		b, err := json.Marshal(value)
		var public any
		reader := json.NewDecoder(bytes.NewReader(b))
		reader.UseNumber()
		if err != nil || reader.Decode(&public) != nil {
			rpcError(w, id, -32603, "invalid result")
			return
		}
		b, _ = json.Marshal(scrub(public, state.keys))
		if method == "resources/read" {
			result = object{"contents": []object{{"uri": params["uri"], "mimeType": "application/json", "text": string(b)}}}
		} else {
			result = object{"content": []object{{"type": "text", "text": string(b)}}, "isError": false}
		}
	default:
		rpcError(w, id, -32601, "method not found")
		return
	}
	_ = json.NewEncoder(w).Encode(object{"jsonrpc": "2.0", "id": id, "result": result})
}

func protocol(v string) bool { return v == "2025-03-26" || v == "2025-06-18" }

// Drain a small buffered body before early-rejecting so Windows HTTP/1.1
// clients read the 4xx status cleanly instead of seeing a TCP RST (10054).
func rejectHTTP(w http.ResponseWriter, r *http.Request, code int) {
	if r.Body != nil && r.ContentLength > 0 && r.ContentLength <= 8192 {
		_ = http.NewResponseController(w).SetReadDeadline(time.Now().Add(50 * time.Millisecond))
		_, _ = io.CopyN(io.Discard, r.Body, r.ContentLength)
	}
	w.WriteHeader(code)
}

func rpcError(w http.ResponseWriter, id any, code int, msg string) {
	_ = json.NewEncoder(w).Encode(object{"jsonrpc": "2.0", "id": id, "error": object{"code": code, "message": msg}})
}

// Reject duplicate fields before decoding dryRun and nested settings. Tool
// arrays retain their original JSON values for action-specific validation.
func parseObject(d *json.Decoder, depth int) (object, bool) {
	if first, e := d.Token(); e != nil || first != json.Delim('{') {
		return nil, false
	}
	return objectBody(d, depth)
}

func objectBody(d *json.Decoder, depth int) (object, bool) {
	if depth > 32 {
		return nil, false
	}
	out := object{}
	for d.More() {
		k, e := d.Token()
		key, ok := k.(string)
		if e != nil || !ok || len(key) > 256 {
			return nil, false
		}
		if _, exists := out[key]; exists || len(out) >= 256 {
			return nil, false
		}
		v, e := d.Token()
		if e != nil {
			return nil, false
		}
		switch v {
		case json.Delim('{'):
			v, ok = objectBody(d, depth+1)
			if !ok {
				return nil, false
			}
		case json.Delim('['):
			items := []json.RawMessage{}
			for d.More() {
				if len(items) >= 256 {
					return nil, false
				}
				var item json.RawMessage
				if d.Decode(&item) != nil {
					return nil, false
				}
				items = append(items, item)
			}
			if _, e = d.Token(); e != nil {
				return nil, false
			}
			v = items
		}
		out[key] = v
	}
	_, e := d.Token()
	return out, e == nil
}
