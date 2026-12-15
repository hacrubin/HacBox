package rpc

import (
	"encoding/json"
	"io"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestBackgroundHandoff(t *testing.T) {
	s := newTestRPCServer(t)
	s.sysProxy = &sysProxyDriver{
		isActive: func() bool { return false },
		enable:   func(string, int, []string, string) error { return nil },
		disable:  func(string) error { return nil },
	}
	defer s.Shutdown()
	s.execPath = filepath.Join(s.dataDir, "test-core")
	if err := os.WriteFile(s.execPath, []byte("test core"), 0600); err != nil {
		t.Fatal(err)
	}
	service := filepath.Join(s.dataDir, "service-endpoint.json")
	if err := os.WriteFile(service, []byte("existing service"), 0600); err != nil {
		t.Fatal(err)
	}
	endpoint := filepath.Join(s.dataDir, "background-endpoint.json")
	owner, daemon := net.Pipe()
	defer owner.Close()
	defer daemon.Close()
	done := make(chan error, 1)
	go func() { done <- s.ServeStdio(daemon, daemon) }()

	call := func(conn net.Conn, method, token string, wantError bool) {
		t.Helper()
		_ = conn.SetDeadline(time.Now().Add(4 * time.Second))
		req := Request{JSONRPC: "2.0", ID: 1, Method: method, Token: token}
		if err := json.NewEncoder(conn).Encode(req); err != nil {
			t.Fatal(err)
		}
		var response Response
		if err := json.NewDecoder(conn).Decode(&response); err != nil {
			t.Fatal(err)
		}
		if response.ID != float64(1) || (response.Error != nil) != wantError {
			t.Fatalf("unexpected result for %s: %v", method, response.Error)
		}
	}
	call(owner, "core/prepareBackground", "", true)
	s.opMu.Lock()
	s.state = model.StateRunning
	s.opMu.Unlock()
	call(owner, "core/prepareBackground", "", false)
	s.broadcast("event/stats", nil)
	call(owner, "core/cancelBackground", "", false)
	s.broadcast("event/stats", nil)
	var event Notification
	if err := json.NewDecoder(owner).Decode(&event); err != nil || event.Method != "event/stats" {
		t.Fatal("cancelled handoff did not resume notifications")
	}
	if _, err := os.Stat(endpoint); !os.IsNotExist(err) {
		t.Fatal("cancelled handoff left an endpoint")
	}
	call(owner, "core/prepareBackground", "", false)
	raw, err := os.ReadFile(endpoint)
	if err != nil {
		t.Fatal(err)
	}
	var ep ServiceEndpointFile
	if json.Unmarshal(raw, &ep) != nil || ep.Token == "" || ep.PID != os.Getpid() {
		t.Fatal("invalid endpoint")
	}
	_ = owner.Close()
	dial := func() net.Conn {
		c, err := net.DialTimeout("tcp4", ep.Addr, 2*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		return c
	}
	unknown := dial()
	call(unknown, "core/exitBackground", "", true)
	_ = unknown.Close()
	resumed := dial()
	defer resumed.Close()
	call(resumed, "auth", ep.Token, false)
	call(resumed, "ping", "", false)
	call(resumed, "core/exitBackground", "", false)
	select {
	case err := <-done:
		if err != nil && err != io.EOF {
			t.Fatal(err)
		}
	case <-time.After(4 * time.Second):
		t.Fatal("user daemon did not exit")
	}
	if _, err := os.Stat(endpoint); !os.IsNotExist(err) {
		t.Fatal("background endpoint leaked")
	}
	if raw, err := os.ReadFile(service); err != nil || string(raw) != "existing service" {
		t.Fatal("user daemon must not replace the installed service endpoint")
	}
}

func TestBackgroundShutdownOwnership(t *testing.T) {
	for _, replace := range []bool{false, true} {
		s := newTestRPCServer(t)
		s.execPath = filepath.Join(s.dataDir, "test-core")
		if err := os.WriteFile(s.execPath, []byte("test core"), 0600); err != nil {
			t.Fatal(err)
		}
		path := filepath.Join(s.dataDir, "background-endpoint.json")
		ln, err := s.openEndpoint(path)
		if err != nil {
			t.Fatal(err)
		}
		if replace {
			if err := publishEndpoint(path, []byte("replacement")); err != nil {
				t.Fatal(err)
			}
		}
		s.Shutdown()
		raw, err := os.ReadFile(path)
		if replace && (err != nil || string(raw) != "replacement") {
			t.Fatal("shutdown removed another owner's endpoint")
		}
		if !replace && !os.IsNotExist(err) {
			t.Fatal("shutdown left its own endpoint on disk")
		}
		if err := ln.Close(); err == nil {
			t.Fatal("shutdown leaked the reserved listener")
		}
		if _, err := s.openEndpoint(path); err == nil {
			t.Fatal("published another endpoint during shutdown")
		}
	}
}
