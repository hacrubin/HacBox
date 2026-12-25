package rpc

import (
	"context"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestBootstrapOverrideOnlyAndCancel(t *testing.T) {
	server := newTestRPCServer(t)
	server.state = model.StateStopped
	entered := make(chan struct{}, 1)
	release := make(chan struct{})
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case entered <- struct{}{}:
		default:
		}
		<-release
		w.WriteHeader(http.StatusBadGateway)
	}))
	defer proxy.Close()
	defer close(release)
	group, err := server.store.CreateGroup(model.ProxyGroup{Name: "test", Type: model.GroupManual})
	if err != nil {
		t.Fatal(err)
	}
	node, err := server.store.SaveProfile(model.ProxyProfile{
		Name: "test", GroupID: group.ID, Protocol: model.ProtocolHTTP,
		Config: model.ProxyConfig{Protocol: model.ProtocolHTTP, Server: "127.0.0.1", ServerPort: proxy.Listener.Addr().(*net.TCPAddr).Port},
	})
	if err != nil {
		t.Fatal(err)
	}
	_, err = server.store.SaveCustomRuleSet(model.RuleSetEntry{
		Tag: "bootstrap", Name: "bootstrap", Format: "source", SourceType: "REMOTE_URL", URL: "http://127.0.0.1:1/missing.json",
	})
	if err != nil {
		t.Fatal(err)
	}
	st, err := server.store.UpdateSettings(func(st *model.AppSettings) {
		st.SelectedProfileId = node.ID
		st.SelectedGroupId = group.ID
		st.PolicyGroupsEnabled = true
		st.OutboundMode = "RULE"
		st.OverrideJson = `{"enabled":true,"prependRules":["RULE-SET,bootstrap,REJECT"]}`
	})
	if err != nil {
		t.Fatal(err)
	}
	_, err = server.buildRuntimeFromStore(server.store, node.ID, st, st.OverrideJson)
	var missing *config.MissingRuleSetsError
	if !errors.As(err, &missing) || len(server.findRulesReferencingRuleSet("BOOTSTRAP")) == 0 {
		t.Fatalf("expected an explicit missing override dependency: %v", err)
	}
	builder := server.previewBuilder()
	builder.deferredRuleSets = []string{"bootstrap"}
	built, err := builder.build(server.store, node.ID, st, st.OverrideJson)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(built.ConfigJSON, "preview.invalid") || !strings.Contains(built.ConfigJSON, "reject") {
		t.Fatal("deferred preview dropped the override")
	}
	if err := server.engine.CheckConfigWithController(built.ConfigJSON, st.ExternalController); err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { done <- server.startCore() }()
	select {
	case <-entered:
	case err := <-done:
		t.Fatalf("start returned without trying the selected node: %v", err)
	case <-time.After(5 * time.Second):
		t.Fatal("bootstrap did not reach local test proxy")
	}
	stopped := make(chan error, 1)
	go func() { stopped <- server.stopCore() }()
	select {
	case err := <-stopped:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("stop blocked behind rule-set download")
	}
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("unexpected start result: %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("canceled start did not exit")
	}
	if server.engine.IsRunning() {
		t.Fatal("stop was followed by a stale start")
	}
}
