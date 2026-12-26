//go:build linux

package sysproxy

import (
	"context"
	"errors"
	"net"
	"os"
	"path/filepath"
	"reflect"
	"strconv"
	"testing"
)

func TestNormalizeLinuxBypassAndGSettingsFormat(t *testing.T) {
	got := normalizeLinuxBypass([]string{"localhost", "127.*", "10.*", "192.168.*", "<local>", "*jd.com", "::1"})
	want := []string{"localhost", "127.0.0.0/8", "10.0.0.0/8", "192.168.0.0/16", "*.jd.com", "::1"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("normalizeLinuxBypass=%v, want %v", got, want)
	}
	encoded := formatGSettingsIgnoreHosts([]string{"localhost", "it's.local"})
	parsed := parseGSettingsStringArray(encoded)
	if !reflect.DeepEqual(parsed, []string{"localhost", "it's.local"}) {
		t.Fatalf("roundtrip GVariant mismatch: encoded=%s parsed=%v", encoded, parsed)
	}
}

func TestParseKDEProxyEndpoint(t *testing.T) {
	cases := []struct {
		raw  string
		host string
		port int
	}{
		{"http://127.0.0.1:2080", "127.0.0.1", 2080},
		{"socks://127.0.0.1:2080", "127.0.0.1", 2080},
		{"http://127.0.0.1 2080", "127.0.0.1", 2080},
		{"127.0.0.1:7890", "127.0.0.1", 7890},
	}
	for _, tc := range cases {
		h, p := parseKDEProxyEndpoint(tc.raw)
		if h != tc.host || p != tc.port {
			t.Fatalf("parseKDEProxyEndpoint(%q)=(%q,%d), want (%q,%d)", tc.raw, h, p, tc.host, tc.port)
		}
	}
}

func withMockLinuxSysProxy(t *testing.T, initial linuxProxyState) (*linuxProxyState, *int) {
	t.Helper()
	dir := t.TempDir()
	SetDataDir(dir)
	origDriver := activeOwnDriver
	origActive := activeServer
	state := initial
	recoveryArmed := 0
	t.Cleanup(func() {
		activeOwnDriver = origDriver
		activeServer = origActive
		SetDataDir("")
	})
	activeServer = ""
	activeOwnDriver = ownershipDriver{
		loadRecord:   loadOwnershipRecordFile,
		saveRecord:   saveOwnershipRecordFile,
		deleteRecord: deleteOwnershipRecordFile,
		setRecovery: func(string, string) error {
			recoveryArmed++
			return nil
		},
		deleteRecovery: func() error {
			recoveryArmed = 0
			return nil
		},
		executablePath: func() (string, error) { return "/usr/local/bin/hacbox-core", nil },
		readState: func(context.Context) (linuxProxyState, error) {
			return state, nil
		},
		applyState: func(_ context.Context, next linuxProxyState) error {
			state = next
			return nil
		},
		probeLiveCore: func(context.Context, string) (bool, bool) { return false, false },
		probePortOpen: func(context.Context, string) bool { return false },
		lockCrossProc: acquireSysProxyFlock,
		nowUnixMs:     func() int64 { return 1700000000000 },
	}
	return &state, &recoveryArmed
}

func TestLinuxSysProxyEnableDisableAndThirdPartyProtection(t *testing.T) {
	state, armed := withMockLinuxSysProxy(t, linuxProxyState{
		Backend:   "gnome",
		Mode:      "manual",
		HTTPHost:  "10.0.0.5",
		HTTPPort:  8080,
		HTTPSHost: "10.0.0.5",
		HTTPSPort: 8080,
		SOCKSHost: "10.0.0.5",
		SOCKSPort: 8080,
	})

	if err := Enable("127.0.0.1", 2080, []string{"localhost", "<local>"}, ""); err != nil {
		t.Fatalf("Enable failed: %v", err)
	}
	if state.Mode != "manual" || state.HTTPPort != 2080 || *armed == 0 {
		t.Fatalf("unexpected enabled state: %+v armed=%d", *state, *armed)
	}
	if _, err := os.Stat(filepath.Join(currentDataDir(), "proxy.env")); err != nil {
		t.Fatalf("expected proxy.env created: %v", err)
	}

	// Simulate another tool taking over proxy before Disable.
	state.HTTPHost = "127.0.0.1"
	state.HTTPPort = 9999
	state.HTTPSPort = 9999
	state.SOCKSPort = 9999

	if err := Disable(""); err != nil {
		t.Fatalf("Disable failed: %v", err)
	}
	// Third-party proxy on :9999 must NOT be clobbered.
	if state.Mode != "manual" || state.HTTPPort != 9999 {
		t.Fatalf("third-party proxy clobbered: %+v", *state)
	}

	// Now test normal Enable -> Disable restores previous manual proxy (10.0.0.5:8080).
	*state = linuxProxyState{
		Backend:   "kde6",
		Mode:      "manual",
		HTTPHost:  "10.0.0.5",
		HTTPPort:  8080,
		HTTPSHost: "10.0.0.5",
		HTTPSPort: 8080,
		SOCKSHost: "10.0.0.5",
		SOCKSPort: 8080,
	}
	if err := Enable("127.0.0.1", 2081, []string{"localhost"}, ""); err != nil {
		t.Fatalf("Enable 2 failed: %v", err)
	}
	if err := Disable(""); err != nil {
		t.Fatalf("Disable 2 failed: %v", err)
	}
	if state.Mode != "manual" || state.HTTPHost != "10.0.0.5" || state.HTTPPort != 8080 {
		t.Fatalf("expected restore to 10.0.0.5:8080, got %+v", *state)
	}
}

func TestLinuxSyncUserProxyRefusesTakeoverAndMigratesDeadOwnedPort(t *testing.T) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	defer ln.Close()
	target := ln.Addr().String()
	_, portStr, _ := net.SplitHostPort(target)
	port, _ := strconv.Atoi(portStr)

	state, _ := withMockLinuxSysProxy(t, linuxProxyState{
		Backend:   "gnome",
		Mode:      "manual",
		HTTPHost:  "127.0.0.1",
		HTTPPort:  7890,
		HTTPSHost: "127.0.0.1",
		HTTPSPort: 7890,
		SOCKSHost: "127.0.0.1",
		SOCKSPort: 7890,
	})

	// Unowned :7890 must return ErrProxyChanged.
	if err := SyncUserProxy(context.Background(), target, []string{"localhost"}, false); !errors.Is(err, ErrProxyChanged) {
		t.Fatalf("expected ErrProxyChanged for unowned proxy, got %v", err)
	}

	// Persist ownership for dead :7890 -> SyncUserProxy should migrate to live target.
	if err := saveOwnershipRecordFile(&OwnershipRecord{
		Backend: "gnome",
		Target:  "127.0.0.1:7890",
		DataDir: currentDataDir(),
	}); err != nil {
		t.Fatalf("save ownership: %v", err)
	}
	if err := SyncUserProxy(context.Background(), target, []string{"localhost"}, false); err != nil {
		t.Fatalf("expected migration from dead owned port to succeed, got %v", err)
	}
	if state.HTTPPort != port {
		t.Fatalf("expected migrated port %d, got %d", port, state.HTTPPort)
	}
}

func TestLinuxRecoverStaleProxyClearsDeadOwnedAndDefersWhenStarting(t *testing.T) {
	state, _ := withMockLinuxSysProxy(t, linuxProxyState{
		Backend: "gnome",
		Mode:    "none",
	})
	if err := Enable("127.0.0.1", 2080, []string{"localhost"}, ""); err != nil {
		t.Fatalf("Enable: %v", err)
	}
	// Simulate crash: in-process activeServer cleared, DE still holds :2080.
	activeServer = ""

	// 1. Core starting -> must defer without clearing.
	activeOwnDriver.probeLiveCore = func(context.Context, string) (bool, bool) { return true, true }
	if err := RecoverStaleProxy(context.Background(), currentDataDir(), true); !errors.Is(err, ErrProxyRecoveryDeferred) {
		t.Fatalf("expected ErrProxyRecoveryDeferred, got %v", err)
	}
	if state.Mode != "manual" {
		t.Fatalf("proxy should not be cleared while deferred: %+v", *state)
	}

	// 2. Core dead -> must clear and remove ownership record.
	activeOwnDriver.probeLiveCore = func(context.Context, string) (bool, bool) { return false, false }
	if err := RecoverStaleProxy(context.Background(), currentDataDir(), true); err != nil {
		t.Fatalf("RecoverStaleProxy failed: %v", err)
	}
	if state.Mode != "none" {
		t.Fatalf("expected proxy mode=none after stale recovery, got %+v", *state)
	}
	if rec, err := loadOwnershipRecordFile(); err != nil || rec != nil {
		t.Fatalf("expected ownership record removed, got rec=%+v err=%v", rec, err)
	}
}

func TestInactiveProxyFieldsSurviveSwitchAndRecovery(t *testing.T) {
	for _, mode := range []string{"none", "auto"} {
		t.Run(mode, func(t *testing.T) {
			before := linuxProxyState{
				Backend: "gnome", Mode: mode,
				HTTPPort: 8080, HTTPSHost: "test.invalid", HTTPSPort: 8443,
				SOCKSHost: "localhost", SOCKSPort: 1080, IgnoreHosts: []string{"example.org"},
			}
			state, _ := withMockLinuxSysProxy(t, before)
			for _, port := range []int{2080, 2081} {
				if err := Enable("127.0.0.1", port, []string{"localhost"}, ""); err != nil {
					t.Fatal(err)
				}
			}
			// Enabling manual mode leaves the existing PAC URL untouched.
			state.AutoConfigURL = "https://example.org/proxy.pac"
			before.AutoConfigURL = state.AutoConfigURL
			activeServer = ""
			if err := RecoverStaleProxy(context.Background(), currentDataDir(), true); err != nil {
				t.Fatal(err)
			}
			before.restoreManual = true
			if !reflect.DeepEqual(*state, before) {
				t.Fatalf("got %+v, want %+v", *state, before)
			}
		})
	}
}

func TestKDEProxySnapshotPreservesMissingKeysAndLiveEdits(t *testing.T) {
	state, _ := withMockLinuxSysProxy(t, linuxProxyState{
		Backend: "kde6", Mode: "none",
		KDE: map[string]string{"httpProxy": "http://localhost 8118", "ReversedException": "true", "httpsProxy": ""},
	})
	if err := Enable("127.0.0.1", 2080, []string{"localhost"}, ""); err != nil {
		t.Fatal(err)
	}
	state.SOCKSPort = 9999
	state.IgnoreHosts = []string{"test.invalid"}
	state.KDE = map[string]string{
		"ProxyType": "1", "ReversedException": "false", "httpProxy": "http://127.0.0.1:2080",
		"socksProxy": "socks://127.0.0.1:9999", "NoProxyFor": "test.invalid",
	}
	if err := Disable(""); err != nil {
		t.Fatal(err)
	}
	want := map[string]string{
		"httpProxy": "http://localhost 8118", "httpsProxy": "", "ReversedException": "true",
		"socksProxy": "socks://127.0.0.1:9999", "NoProxyFor": "test.invalid",
	}
	if !state.restoreManual || !reflect.DeepEqual(state.KDE, want) {
		t.Fatalf("restored KDE keys: %#v", state.KDE)
	}
}

func TestProxySnapshotNeverRestoresOverAnotherOwner(t *testing.T) {
	state, _ := withMockLinuxSysProxy(t, linuxProxyState{Backend: "gnome", Mode: "none"})
	if err := Enable("127.0.0.1", 2080, nil, ""); err != nil {
		t.Fatal(err)
	}
	state.HTTPPort = 9090
	if err := Clear(""); err != nil || state.Mode != "manual" || state.HTTPPort != 9090 {
		t.Fatalf("changed third-party proxy: %+v (%v)", state, err)
	}
}

func TestLegacyRecordWithoutSnapshotDoesNotClearDormantKeys(t *testing.T) {
	state, _ := withMockLinuxSysProxy(t, linuxProxyState{
		Backend: "kde6", Mode: "manual", HTTPHost: "127.0.0.1", HTTPPort: 2080,
	})
	if err := saveOwnershipRecordFile(&OwnershipRecord{Backend: "kde6", Target: "127.0.0.1:2080", PrevMode: "none"}); err != nil {
		t.Fatal(err)
	}
	if err := Clear(""); err != nil || state.Mode != "none" || state.restoreManual {
		t.Fatalf("unexpected legacy restore: %+v (%v)", state, err)
	}
}
