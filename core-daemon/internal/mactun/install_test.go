//go:build linux || darwin

package mactun

import (
	"crypto/sha256"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"testing"
)

const testHash = "ab0123456789abcdef0123456789abcdef012345"

func testBundle(t *testing.T) (string, string) {
	t.Helper()
	dir := filepath.Join(t.TempDir(), "test ' $() 网络.app", "Contents")
	exe := filepath.Join(dir, "MacOS", "hacbox-core")
	source := filepath.Join(dir, "Library", "LaunchServices", "hacbox-tun-helper")
	for _, name := range []string{exe, source} {
		if err := os.MkdirAll(filepath.Dir(name), 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(name, []byte("test build"), 0755); err != nil {
			t.Fatal(err)
		}
	}
	return exe, source
}

func TestAuthorizationUsesFixedScriptAndExactBundle(t *testing.T) {
	exe, source := testBundle(t)
	args, err := serviceArgs(true, exe, testHash, 501)
	if err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(args, []string{"-e", authorizeScript, serviceScript, "HacBox-Network", "install", source, fmt.Sprintf("%x", sha256.Sum256([]byte("test build"))), "501", testHash}) {
		t.Fatal("unexpected arguments for administrator approval")
	}
	for _, bad := range []struct {
		path, hash string
		uid        int
	}{
		{exe, testHash, 0}, {exe, testHash, -1}, {exe, "bad", 501},
		{exe, strings.Repeat("x", 40), 501}, {exe + "-other", testHash, 501},
		{"/tmp/MacOS/hacbox-core", testHash, 501}, {"Contents/MacOS/hacbox-core", testHash, 501},
	} {
		if _, err := serviceArgs(true, bad.path, bad.hash, bad.uid); err == nil {
			t.Fatalf("accepted %+v", bad)
		}
	}
	if err := os.Remove(source); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(exe, source); err != nil {
		t.Fatal(err)
	}
	if _, err := serviceArgs(true, exe, testHash, 501); err == nil {
		t.Fatal("accepted symlink")
	}
	args, err = serviceArgs(false, exe, testHash, 501)
	if err != nil || !slices.Equal(args[4:], []string{"remove"}) {
		t.Fatalf("removal: %v %v", args, err)
	}
}

// Replace all system destinations and service operations with temporary files.
// The test never contacts launchd, requests approval or opens a network device.
func TestServiceLifecycleInTemporaryDirectory(t *testing.T) {
	exe, source := testBundle(t)
	root := t.TempDir()
	for _, d := range []string{"PrivilegedHelperTools", "LaunchDaemons"} {
		if err := os.Mkdir(filepath.Join(root, d), 0755); err != nil {
			t.Fatal(err)
		}
	}
	// The real authorization dialog is deliberately excluded. On a Mac also
	// exercise AppleScript's exact argument quoting and native plist parser.
	script := strings.NewReplacer(
		"/Library/", "\"${FIXTURE}\"/",
		"/private/var/db/", "\"${FIXTURE}\"/",
		"/usr/bin/id -u", "echo 0",
		"/usr/bin/stat -f '%u'", "echo_uid",
		"/usr/bin/stat -f '%Lp'", "echo_mode",
		"-o root -g wheel ", "",
		"/usr/bin/codesign", "true",
		"/usr/bin/plutil", "check_plist",
		"/bin/launchctl", "mock_launchctl",
	).Replace(serviceScript)
	if strings.Contains(script, "/Library/") || strings.Contains(script, "/private/var/db/") || strings.Contains(script, "/bin/launchctl") || strings.Contains(script, "-o root") {
		t.Fatal("unsubstituted system operation")
	}
	script = `echo_uid() { echo 0; }
echo_mode() { case "$1" in *.network) echo 700 ;; *) echo 755 ;; esac; }
check_plist() {
    if [ "$(uname)" = Darwin ]; then /usr/bin/plutil "$@"; else test -s "$2" && ! grep -q "^broken" "$2"; fi
}
mock_launchctl() {
    case "$1" in
        print) test -f "$FIXTURE/loaded" ;;
        bootout) /bin/rm "$FIXTURE/loaded" ;;
        bootstrap)
            if [ -f "$FIXTURE/fail" ]; then /bin/rm "$FIXTURE/fail"; return 1; fi
            test -s "$3" && /usr/bin/touch "$FIXTURE/loaded" ;;
        *) exit 3 ;;
    esac
}
` + script
	run := func(args []string, ok bool) {
		t.Helper()
		params := append([]string{"-c", script}, args[3:]...)
		cmd := exec.Command("/bin/sh", params...)
		if runtime.GOOS == "darwin" {
			promptFree := strings.Replace(authorizeScript, "do shell script cmd with prompt reason with administrator privileges", "return cmd", 1)
			if strings.Contains(promptFree, "do shell script") || strings.Contains(promptFree, "administrator privileges") {
				t.Fatal("test must never request authorization")
			}
			quoted, err := exec.Command("/usr/bin/osascript", append([]string{"-e", promptFree, script}, args[3:]...)...).Output()
			if err != nil {
				t.Fatal(err)
			}
			cmd = exec.Command("/bin/sh", "-c", string(quoted))
		}
		cmd.Env = []string{"PATH=/usr/bin:/bin", "FIXTURE=" + root}
		out, err := cmd.CombinedOutput()
		if (err == nil) != ok {
			t.Fatalf("operation %s: %v, %s", args[4], err, out)
		}
	}
	args, err := serviceArgs(true, exe, testHash, 501)
	if err != nil {
		t.Fatal(err)
	}
	helper := filepath.Join(root, "PrivilegedHelperTools", label)
	job := filepath.Join(root, "LaunchDaemons", label+".plist")
	read := func(path string) string {
		t.Helper()
		b, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		return string(b)
	}
	run(args, true)
	manifest := read(job)
	if !strings.Contains(manifest, helper) || strings.Contains(manifest, source) ||
		!strings.Contains(manifest, "<key>KeepAlive</key><dict><key>SuccessfulExit</key><false/></dict>") ||
		!strings.Contains(manifest, "<string>501</string>") || !strings.Contains(manifest, testHash) || read(helper) != "test build" {
		t.Fatal("launchd does not pin the approved installation")
	}
	if err := os.WriteFile(source, []byte("new build"), 0755); err != nil {
		t.Fatal(err)
	}
	run(args, false) // Replaced between the request and administrator approval.
	if read(helper) != "test build" {
		t.Fatal("changed helper installed")
	}
	next, err := serviceArgs(true, exe, strings.Repeat("3", 40), 501)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "fail"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	run(next, false) // Simulated launchd failure. Restore both files and old job.
	if read(helper) != "test build" || read(job) != manifest {
		t.Fatal("previous job not restored")
	}
	if _, err := os.Stat(filepath.Join(root, "loaded")); err != nil {
		t.Fatal(err)
	}
	run(next, true)
	if read(helper) != "new build" || read(job) == manifest {
		t.Fatal("upgrade not applied")
	}
	remove, err := serviceArgs(false, exe, testHash, 501)
	if err != nil {
		t.Fatal(err)
	}
	state := filepath.Join(root, "com.hacrubin.hacbox.network")
	journal := filepath.Join(state, "macos-proxy.json")
	if err := os.Mkdir(state, 0700); err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{journal, journal + ".lock"} {
		if err := os.WriteFile(path, []byte(`{"port":2080,"before":{"wifi":{}}}`), 0600); err != nil {
			t.Fatal(err)
		}
	}
	run(remove, false)
	run(next, false)
	if read(journal) != `{"port":2080,"before":{"wifi":{}}}` || read(helper) != "new build" {
		t.Fatal("service or recovery state changed while the proxy was active")
	}
	if _, err := os.Stat(filepath.Join(root, "loaded")); err != nil {
		t.Fatal("stopped the recovery owner")
	}
	if err := os.Remove(journal); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(helper, journal); err != nil {
		t.Fatal(err)
	}
	run(remove, false)
	if err := os.Remove(journal); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(journal, []byte("broken{"), 0600); err != nil {
		t.Fatal(err)
	}
	run(next, false)
	run(remove, true)
	backups, err := filepath.Glob(filepath.Join(state, "invalid.*", "macos-proxy.json"))
	if err != nil || len(backups) != 1 || read(backups[0]) != "broken{" {
		t.Fatalf("missing quarantined recovery record: %v", backups)
	}
	if err := os.RemoveAll(filepath.Dir(backups[0])); err != nil {
		t.Fatal(err)
	}
	run(remove, true)
	run(remove, true)
	for _, path := range []string{job, helper, filepath.Join(root, "loaded"), state} {
		if _, err := os.Stat(path); !os.IsNotExist(err) {
			t.Fatalf("service remains at %s", path)
		}
	}
}
