//go:build with_clash_api

package libcore

import (
	"encoding/json"
	"net"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/hacrubin/hacbox/core-shared/controller"
)

// Exercise the same string boundary and platform context as CoreBridge.start.
func TestExternalControllerMobileBridge(t *testing.T) {
	_ = setupTempDirs(t)
	defer Stop()
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	settings := controller.Defaults()
	settings.Port = listener.Addr().(*net.TCPAddr).Port
	listener.Close()
	settings.Enabled = true
	settings.Secret = strings.Repeat("3", 32)
	encoded, err := json.Marshal(settings)
	if err != nil {
		t.Fatal(err)
	}
	const cfg = `{"log":{"level":"info"},"outbounds":[{"type":"selector","tag":"region","outbounds":["first","second"]},{"type":"direct","tag":"first"},{"type":"direct","tag":"second"}]}`
	if err := StartWithController(cfg, -1, nil, string(encoded)); err != nil {
		t.Fatal(err)
	}
	client := &http.Client{Transport: &http.Transport{DisableKeepAlives: true}, Timeout: 3 * time.Second}
	req, err := http.NewRequest(http.MethodPut, "http://"+settings.Address()+"/proxies/region", strings.NewReader(`{"name":"second"}`))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+settings.Secret)
	res, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	res.Body.Close()
	if res.StatusCode != http.StatusNoContent {
		t.Fatalf("selector change: %s", res.Status)
	}
	var groups []struct{ Tag, Selected string }
	if err := json.Unmarshal([]byte(GetOutboundGroupsJson()), &groups); err != nil {
		t.Fatal(err)
	}
	if len(groups) != 1 || groups[0].Tag != "region" || groups[0].Selected != "second" {
		t.Fatalf("selection not reflected in mobile snapshot: %+v", groups)
	}
	if err := Stop(); err != nil {
		t.Fatal(err)
	}
	listener, err = net.Listen("tcp4", settings.Address())
	if err != nil {
		t.Fatalf("controller port not released: %v", err)
	}
	listener.Close()
}

func TestSingleEndpointFallbackPreservesHealthyClash(t *testing.T) {
	_ = setupTempDirs(t)
	defer Stop()

	clashLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	clashPort := clashLn.Addr().(*net.TCPAddr).Port
	clashLn.Close()

	busyNativeLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer busyNativeLn.Close()
	nativePort := busyNativeLn.Addr().(*net.TCPAddr).Port

	settings := controller.Defaults()
	settings.Enabled = true
	settings.Port = clashPort
	settings.Secret = strings.Repeat("a", 32)
	settings.Native = controller.NativeSettings{
		Enabled:   true,
		Port:      nativePort,
		Secret:    strings.Repeat("b", 32),
		Dashboard: false,
	}
	const cfg = `{"log":{"level":"info"},"outbounds":[{"type":"direct","tag":"direct"}]}`
	encodedBoth, _ := json.Marshal(settings)
	if err := StartWithController(cfg, -1, nil, string(encodedBoth)); err == nil {
		t.Fatal("expected failure when native API port is occupied")
	}

	// Targeted fallback disables only the conflicting native endpoint while preserving Clash API.
	settings.Native.Enabled = false
	encodedClashOnly, _ := json.Marshal(settings)
	if err := StartWithController(cfg, -1, nil, string(encodedClashOnly)); err != nil {
		t.Fatalf("targeted fallback with Clash only failed: %v", err)
	}
	client := &http.Client{Transport: &http.Transport{DisableKeepAlives: true}, Timeout: 3 * time.Second}
	req, err := http.NewRequest(http.MethodGet, "http://"+settings.Address()+"/version", nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+settings.Secret)
	res, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	res.Body.Close()
	if res.StatusCode != http.StatusOK {
		t.Fatalf("preserved Clash API returned %s", res.Status)
	}
}
