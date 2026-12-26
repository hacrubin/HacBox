//go:build linux

package winbridge

import (
	"context"
	"encoding/binary"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	"golang.org/x/sys/unix"

	"github.com/cilium/ebpf"
	"github.com/cilium/ebpf/btf"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestBtrfsLayout(t *testing.T) {
	root := &btf.Struct{Members: []btf.Member{{Name: "anon_dev", Offset: 8 * 24}}}
	for _, tc := range []struct{ vfs, ptr, want int }{{48, 0, -48}, {0, 64, 64}} {
		inode := &btf.Struct{Members: []btf.Member{
			{Name: "vfs_inode", Offset: btf.Bits(tc.vfs * 8)},
			{Name: "root", Offset: btf.Bits(tc.ptr * 8)},
		}}
		var cfg hookConfig
		if err := cfg.setBtrfsLayout(inode, root); err != nil || int(cfg.BtrfsRootDelta) != tc.want || cfg.BtrfsAnonDev != 24 {
			t.Fatalf("unexpected offsets: %d %d (%v)", cfg.BtrfsRootDelta, cfg.BtrfsAnonDev, err)
		}
	}
	var cfg hookConfig
	if cfg.setBtrfsLayout(&btf.Struct{}, root) == nil || cfg.BtrfsRootDelta != 0 {
		t.Fatal("missing layout must not enable a guessed Btrfs offset")
	}
}

func TestBridgeObject(t *testing.T) {
	spec, err := loadBridge()
	if err != nil {
		t.Fatal(err)
	}
	if len(spec.Programs) != 9 {
		t.Fatalf("hooks: %d", len(spec.Programs))
	}
	for name, p := range spec.Programs {
		if name == "release_udp" && p.Type == ebpf.CGroupSock && p.AttachType == ebpf.AttachCgroupInetSockRelease {
			continue
		}
		if p.Type != ebpf.CGroupSockAddr || p.AttachType == ebpf.AttachNone {
			t.Errorf("unexpected attach type for %s: %v", name, p.AttachType)
		}
	}
	if spec.Maps["executables"].KeySize != uint32(binary.Size(executableID{})) || spec.Maps["owners"].KeySize != uint32(binary.Size(processID{})) || spec.Maps["routes"].KeySize != uint32(binary.Size(routeKey{})) {
		t.Fatal("key layout does not match eBPF object")
	}
	for name, size := range map[string]int{"config": binary.Size(hookConfig{}), "executables": 4, "owners": 4, "routes": 40, "datagrams": 40} {
		if int(spec.Maps[name].ValueSize) != size {
			t.Fatalf("%s: %d, want %d", name, spec.Maps[name].ValueSize, size)
		}
	}
}

// Optional verifier check only. Loading the collection never attaches a hook.
func TestBridgeVerifier(t *testing.T) {
	if os.Getenv("HACBOX_VERIFY_BPF") != "1" {
		t.Skip("set HACBOX_VERIFY_BPF=1 on a BPF-capable test kernel")
	}
	var obj bridgeObjects
	if err := loadBridgeObjects(&obj, nil); err != nil {
		var verifier *ebpf.VerifierError
		if errors.As(err, &verifier) {
			t.Fatalf("%+v", verifier)
		}
		t.Fatal(err)
	}
	if err := obj.Close(); err != nil {
		t.Fatal(err)
	}
}

func TestFlatpakMountIdentity(t *testing.T) {
	base := t.TempDir()
	files := filepath.Join(base, "flatpak", "app", "test", "current", "active", "files")
	for _, dir := range []string{files, filepath.Join(base, "selected", "root"), filepath.Join(base, "other", "root", "app")} {
		if err := os.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.Symlink(files, filepath.Join(base, "selected", "root", "app")); err != nil {
		t.Fatal(err)
	}
	m := newLinuxMatcher(false, []model.PerAppEntry{{Enabled: true, MatchMode: model.MatchModeExactPath, Pattern: files}})
	if !m.permitsExe(base+"/selected", "/app/bin/editor", 42, 1) || m.permitsExe(base+"/other", "/app/bin/editor", 43, 1) || !m.permitsExe(base, files+"/bin/editor", 42, 1) {
		t.Fatal("package root must identify both the host path and its own mount")
	}
}

func TestLinuxStandby(t *testing.T) {
	b := New()
	if err := b.Start(Config{}); err != nil {
		t.Fatal(err)
	}
	if !b.IsStandby() || b.IsActive() {
		t.Fatal("empty allowlist must not attach hooks")
	}
	b.Stop()
	b.Stop()
	if b.IsStandby() {
		t.Fatal("stopped generation still in standby")
	}
}

func TestHookProbeRetriesTransientFailures(t *testing.T) {
	var p hookProbe
	var calls int
	probe := func() bool {
		calls++
		return calls == 2
	}
	now := time.Now()
	if p.ready(now, probe) || p.ready(now.Add(time.Second), probe) ||
		!p.ready(now.Add(6*time.Second), probe) || !p.ready(now.Add(time.Minute), probe) || calls != 2 {
		t.Fatalf("expected one retry and cached success, got %d probes", calls)
	}
}

func TestListenerRetry(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	s := &linuxSession{ctx: ctx, cancel: cancel}
	var delay time.Duration
	if !s.retryListener(os.NewSyscallError("accept", unix.EMFILE), &delay) || delay == 0 || ctx.Err() != nil {
		t.Fatal("transient listener failure terminated the session")
	}
	first := delay
	if !s.retryListener(unix.ENOBUFS, &delay) || delay <= first {
		t.Fatal("missing retry backoff")
	}
	cancel()
	if s.retryListener(unix.EMFILE, &delay) {
		t.Fatal("retry after shutdown")
	}
}

func TestExecutableIndexScope(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("PATH", dir)
	tool := filepath.Join(dir, "selected")
	aux := filepath.Join(dir, "interpreter")
	for _, name := range []string{tool, aux} {
		if err := os.WriteFile(name, nil, 0700); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.Symlink(aux, filepath.Join(dir, "launcher")); err != nil {
		t.Fatal(err)
	}
	entries := []model.PerAppEntry{
		{Enabled: true, MatchMode: model.MatchModeProcessName, Pattern: "launcher"},
		{Enabled: false, MatchMode: model.MatchModeExactPath, Pattern: aux},
		{Enabled: true, MatchMode: model.MatchModeExactPath, Pattern: "/proc/self/exe"},
		{Enabled: true, MatchMode: model.MatchModeProcessName, Pattern: "selected"},
	}
	index, truncated := newLinuxMatcher(false, entries).indexExecutables(7)
	var st unix.Stat_t
	if err := unix.Stat(tool, &st); err != nil {
		t.Fatal(err)
	}
	id := executableID{Inode: st.Ino, Device: unix.Major(st.Dev)<<20 | unix.Minor(st.Dev), Epoch: 7}
	copy(id.Name[:], "selected")
	if _, ok := index[id]; !ok || truncated || len(index) != 1 {
		t.Fatalf("unexpected executable identities: %v", index)
	}
	if files, _ := newLinuxMatcher(true, entries).indexExecutables(7); len(files) != 0 {
		t.Fatal("exclusion rules authorized a static executable")
	}
}
