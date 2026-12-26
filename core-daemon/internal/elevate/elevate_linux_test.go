//go:build linux

package elevate

import (
	"os"
	"strings"
	"testing"

	"github.com/godbus/dbus/v5"
)

func TestRunningServiceRejectsSelfRemoval(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("service request tests run as the desktop user")
	}
	t.Setenv("PATH", t.TempDir())
	t.Setenv("HACBOX_SYSTEMD_SERVICE", "1")
	if err := RequestUninstallService(""); err == nil || !strings.Contains(err.Error(), "desktop session") {
		t.Fatalf("expected service removal to require a separate process, got %v", err)
	}
}

func TestParseCapEffNetAdmin(t *testing.T) {
	statusWithout := "Name:\thacbox-core\nCapInh:\t0000000000000000\nCapEff:\t0000000000000000\n"
	if ParseCapEffNetAdmin(statusWithout) {
		t.Fatal("expected CapEff=0 to report false")
	}
	// Bit 12 (0x1000) = CAP_NET_ADMIN
	statusWith := "Name:\thacbox-core\nCapEff:\t0000000000001000\n"
	if !ParseCapEffNetAdmin(statusWith) {
		t.Fatal("expected CapEff=0x1000 (CAP_NET_ADMIN) to report true")
	}
	// Full root capabilities mask
	statusRoot := "CapEff:\t000001ffffffffff\n"
	if !ParseCapEffNetAdmin(statusRoot) {
		t.Fatal("expected full capability mask to include CAP_NET_ADMIN")
	}
}

func TestRenderSystemdUnitAndValidation(t *testing.T) {
	unit, err := renderSystemdUnit(
		"/usr/local/libexec/hacbox/hacbox-core",
		"/home/alice/.config/HacBox",
		"/usr/local/libexec/hacbox/rulesets",
		"1000:1000",
	)
	if err != nil {
		t.Fatalf("renderSystemdUnit failed: %v", err)
	}
	for _, want := range []string{
		"Environment=HACBOX_SYSTEMD_SERVICE=1",
		`ExecStart="/usr/local/libexec/hacbox/hacbox-core" --service --data-dir "/home/alice/.config/HacBox" --ruleset-dir "/usr/local/libexec/hacbox/rulesets" --user-sid "1000:1000"`,
		"CAP_NET_ADMIN",
		"CAP_BPF",
		"CAP_PERFMON",
		"LimitMEMLOCK=64M",
		"RuntimeDirectory=hacbox",
	} {
		if !strings.Contains(unit, want) {
			t.Fatalf("unit missing %q:\n%s", want, unit)
		}
	}

	if _, err := renderSystemdUnit("/bin/x", "/home/alice\nExecStartPost=/evil", "", "1000:1000"); err == nil {
		t.Fatal("expected newline injection in dataDir to be rejected")
	}
}

func TestLogindSignalMapping(t *testing.T) {
	ev, ok := mapPrepareForSleepSignal(&dbus.Signal{
		Name: logindManagerIface + ".PrepareForSleep",
		Body: []any{true},
	})
	if !ok || ev != "suspend" {
		t.Fatalf("expected suspend, got (%q, %v)", ev, ok)
	}
	ev, ok = mapPrepareForSleepSignal(&dbus.Signal{
		Name: logindManagerIface + ".PrepareForSleep",
		Body: []any{false},
	})
	if !ok || ev != "resume" {
		t.Fatalf("expected resume, got (%q, %v)", ev, ok)
	}
	if _, ok := mapPrepareForSleepSignal(&dbus.Signal{Name: "other.Signal", Body: []any{true}}); ok {
		t.Fatal("unrelated signal must be ignored")
	}
	if !isPrepareForShutdownActive(&dbus.Signal{
		Name: logindManagerIface + ".PrepareForShutdown",
		Body: []any{true},
	}) {
		t.Fatal("expected active PrepareForShutdown to match")
	}
	if isPrepareForShutdownActive(&dbus.Signal{
		Name: logindManagerIface + ".PrepareForShutdown",
		Body: []any{false},
	}) {
		t.Fatal("expected inactive PrepareForShutdown to be ignored")
	}
}
