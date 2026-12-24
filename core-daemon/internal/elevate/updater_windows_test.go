//go:build windows

package elevate

import (
	"archive/zip"
	"encoding/json"
	"os"
	"path/filepath"
	"runtime"
	"testing"
	"unsafe"

	"golang.org/x/sys/windows"
)

func TestShellExecuteInfoWLayout(t *testing.T) {
	size := unsafe.Sizeof(shellExecuteInfoW{})
	if runtime.GOARCH == "amd64" || runtime.GOARCH == "arm64" {
		if size != 112 {
			t.Fatalf("expected 64-bit SHELLEXECUTEINFOW size 112, got %d", size)
		}
	}
}

func TestExtractZipAndZipSlipGuard(t *testing.T) {
	dir := t.TempDir()
	goodZip := filepath.Join(dir, "good.zip")
	f, err := os.Create(goodZip)
	if err != nil {
		t.Fatal(err)
	}
	zw := zip.NewWriter(f)
	w, err := zw.Create("HacBox/resources/app.asar")
	if err != nil {
		t.Fatal(err)
	}
	_, _ = w.Write([]byte("payload"))
	_ = zw.Close()
	_ = f.Close()

	dest := filepath.Join(dir, "out")
	if err := ExtractZip(goodZip, dest); err != nil {
		t.Fatalf("ExtractZip failed: %v", err)
	}
	got, err := os.ReadFile(filepath.Join(dest, "HacBox", "resources", "app.asar"))
	if err != nil || string(got) != "payload" {
		t.Fatalf("unexpected extracted payload: %q err=%v", string(got), err)
	}

	// Verify Zip-Slip is rejected
	badZip := filepath.Join(dir, "bad.zip")
	bf, err := os.Create(badZip)
	if err != nil {
		t.Fatal(err)
	}
	bzw := zip.NewWriter(bf)
	bw, _ := bzw.Create("../escape.txt")
	_, _ = bw.Write([]byte("evil"))
	_ = bzw.Close()
	_ = bf.Close()

	if err := ExtractZip(badZip, filepath.Join(dir, "out-bad")); err == nil {
		t.Fatal("expected Zip-Slip path to be rejected")
	}

	// Verify symlink entries are rejected
	symZip := filepath.Join(dir, "sym.zip")
	sf, err := os.Create(symZip)
	if err != nil {
		t.Fatal(err)
	}
	szw := zip.NewWriter(sf)
	hdr := &zip.FileHeader{Name: "link.exe"}
	hdr.SetMode(os.ModeSymlink | 0o777)
	sw, _ := szw.CreateHeader(hdr)
	_, _ = sw.Write([]byte("C:\\Windows\\System32\\cmd.exe"))
	_ = szw.Close()
	_ = sf.Close()
	if err := ExtractZip(symZip, filepath.Join(dir, "out-sym")); err == nil {
		t.Fatal("expected symlink zip entry to be rejected")
	}
}

func TestExtractServiceExecutablePathExactMatching(t *testing.T) {
	got := extractServiceExecutablePath(`"C:\Program Files\HacBox\resources\bin\hacbox-core.exe" --service --data-dir "C:\Data"`)
	if got != `C:\Program Files\HacBox\resources\bin\hacbox-core.exe` {
		t.Fatalf("unexpected quoted exe path: %q", got)
	}
	gotUnquoted := extractServiceExecutablePath(`C:\Program Files\HacBox\resources\bin\hacbox-core.exe --service`)
	if gotUnquoted != `C:\Program Files\HacBox\resources\bin\hacbox-core.exe` {
		t.Fatalf("unexpected unquoted exe path: %q", gotUnquoted)
	}
	// Substring lookalikes (both quoted and unquoted) must NOT equal the target executable path.
	lookalike := extractServiceExecutablePath(`"C:\Program Files\HacBox\resources\bin\hacbox-core.exe.old" --service`)
	if filepath.Clean(lookalike) == filepath.Clean(`C:\Program Files\HacBox\resources\bin\hacbox-core.exe`) {
		t.Fatalf("quoted substring lookalike falsely matched target")
	}
	unquotedLookalike := extractServiceExecutablePath(`C:\Program Files\HacBox\resources\bin\hacbox-core.exe.bak --service`)
	if filepath.Clean(unquotedLookalike) == filepath.Clean(`C:\Program Files\HacBox\resources\bin\hacbox-core.exe`) {
		t.Fatalf("unquoted substring lookalike falsely matched target: %q", unquotedLookalike)
	}
}

func TestDiffCoreBinariesAndMirrorDirectory(t *testing.T) {
	src := t.TempDir()
	dst := t.TempDir()

	srcBin := filepath.Join(src, "resources", "bin")
	dstBin := filepath.Join(dst, "resources", "bin")
	_ = os.MkdirAll(srcBin, 0o755)
	_ = os.MkdirAll(dstBin, 0o755)

	_ = os.WriteFile(filepath.Join(srcBin, "WinDivert.dll"), []byte("same-dll"), 0o644)
	_ = os.WriteFile(filepath.Join(dstBin, "WinDivert.dll"), []byte("same-dll"), 0o644)
	_ = os.WriteFile(filepath.Join(srcBin, "hacbox-core.exe"), []byte("core-v2"), 0o644)
	_ = os.WriteFile(filepath.Join(dstBin, "hacbox-core.exe"), []byte("core-v1"), 0o644)
	_ = os.WriteFile(filepath.Join(src, "resources", "app.asar"), []byte("asar-v2"), 0o644)

	changed, skipRel := diffCoreBinaries(src, dst)
	if len(changed) != 1 || changed[0] != "hacbox-core.exe" {
		t.Fatalf("expected only hacbox-core.exe changed, got %v", changed)
	}
	if !skipRel[filepath.Join("resources", "bin", "windivert.dll")] {
		t.Fatalf("expected identical WinDivert.dll to be skipped, got %v", skipRel)
	}

	logger := &updateLogger{}
	if err := mirrorDirectory(src, dst, skipRel, true, logger); err != nil {
		t.Fatalf("mirrorDirectory failed: %v", err)
	}
	gotCore, _ := os.ReadFile(filepath.Join(dstBin, "hacbox-core.exe"))
	gotAsar, _ := os.ReadFile(filepath.Join(dst, "resources", "app.asar"))
	if string(gotCore) != "core-v2" || string(gotAsar) != "asar-v2" {
		t.Fatalf("mirror mismatch: core=%q asar=%q", string(gotCore), string(gotAsar))
	}

	// Verify ApplyWindowsUpdate non-elevated mirror path with KeepSource & no relaunch exe
	planPath := filepath.Join(t.TempDir(), "plan.json")
	plan := WindowsUpdatePlan{
		SourceDir:  src,
		InstallDir: dst,
		KeepSource: true,
	}
	b, _ := json.Marshal(plan)
	_ = os.WriteFile(planPath, b, 0o644)
	if err := ApplyWindowsUpdate(planPath, false); err != nil {
		t.Fatalf("ApplyWindowsUpdate failed: %v", err)
	}
}

func TestMirrorDirectoryRollsBackOnMidMirrorConflict(t *testing.T) {
	src := t.TempDir()
	dst := t.TempDir()

	// Pre-populate original v1 files in dst plus a directory colliding with a later file in src.
	_ = os.WriteFile(filepath.Join(dst, "A_HacBox.exe"), []byte("old-exe-v1"), 0o644)
	_ = os.MkdirAll(filepath.Join(dst, "Z_conflict"), 0o755)

	_ = os.WriteFile(filepath.Join(src, "A_HacBox.exe"), []byte("new-exe-v2"), 0o644)
	_ = os.WriteFile(filepath.Join(src, "B_brand_new.dll"), []byte("new-dll"), 0o644)
	_ = os.WriteFile(filepath.Join(src, "Z_conflict"), []byte("file-colliding-with-dir"), 0o644)

	err := mirrorDirectory(src, dst, map[string]bool{}, false, &updateLogger{})
	if err == nil {
		t.Fatalf("expected mirrorDirectory to fail on file/directory collision")
	}
	gotExe, readErr := os.ReadFile(filepath.Join(dst, "A_HacBox.exe"))
	if readErr != nil || string(gotExe) != "old-exe-v1" {
		t.Fatalf("expected A_HacBox.exe preserved/rolled back to v1, got %q err=%v", string(gotExe), readErr)
	}
	if _, statErr := os.Stat(filepath.Join(dst, "B_brand_new.dll")); !os.IsNotExist(statErr) {
		t.Fatalf("expected partial new file B_brand_new.dll to be rolled back")
	}
}

func TestRollbackPreservesBackupWhenRestoreFails(t *testing.T) {
	src := t.TempDir()
	dst := t.TempDir()
	target := filepath.Join(dst, "HacBox.exe")
	if err := os.WriteFile(target, []byte("old-v1"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(src, "HacBox.exe"), []byte("new-v2"), 0o600); err != nil {
		t.Fatal(err)
	}
	journal, err := mirrorDirectoryTransactional(src, dst, nil, &updateLogger{})
	if err != nil {
		t.Fatal(err)
	}
	defer journal.commit()

	// Lock replaced file read-only so rollback restore fails.
	if err := os.Chmod(target, 0o400); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(target, 0o600)

	rbErr := journal.rollback(&updateLogger{})
	if rbErr == nil {
		t.Fatal("expected rollback error when target file is read-only")
	}
	saved, readErr := os.ReadFile(filepath.Join(journal.backupDir, "HacBox.exe"))
	if readErr != nil || string(saved) != "old-v1" {
		t.Fatalf("expected backup preserved after failed rollback, got %q err=%v", string(saved), readErr)
	}
}

func TestApplyWindowsUpdateWritesStructuredResultOnSuccessAndFailure(t *testing.T) {
	// 1. Success writes ok=true result JSON.
	src := t.TempDir()
	dst := t.TempDir()
	_ = os.WriteFile(filepath.Join(src, "HacBox.exe"), []byte("exe-v2"), 0o644)
	_ = os.WriteFile(filepath.Join(dst, "HacBox.exe"), []byte("exe-v1"), 0o644)

	resultPath := filepath.Join(t.TempDir(), "last-apply-result.json")
	planPath := filepath.Join(t.TempDir(), "plan-ok.json")
	plan := WindowsUpdatePlan{
		SourceDir:     src,
		InstallDir:    dst,
		TargetVersion: "0.3.1",
		ResultPath:    resultPath,
		KeepSource:    true,
	}
	raw, _ := json.Marshal(plan)
	_ = os.WriteFile(planPath, raw, 0o644)
	if err := ApplyWindowsUpdate(planPath, false); err != nil {
		t.Fatalf("ApplyWindowsUpdate success path failed: %v", err)
	}
	resBytes, err := os.ReadFile(resultPath)
	if err != nil {
		t.Fatalf("expected result file written: %v", err)
	}
	var okRes UpdateApplyResult
	if err := json.Unmarshal(resBytes, &okRes); err != nil {
		t.Fatalf("unmarshal result: %v", err)
	}
	if !okRes.OK || okRes.TargetVersion != "0.3.1" || okRes.Error != "" {
		t.Fatalf("unexpected success result: %+v", okRes)
	}

	// 2. Failure (file colliding with directory) writes ok=false + rolledBack=true + error reason.
	failSrc := t.TempDir()
	failDst := t.TempDir()
	_ = os.WriteFile(filepath.Join(failDst, "HacBox.exe"), []byte("exe-v1"), 0o644)
	_ = os.MkdirAll(filepath.Join(failDst, "Z_dir"), 0o755)
	_ = os.WriteFile(filepath.Join(failSrc, "HacBox.exe"), []byte("exe-v2"), 0o644)
	_ = os.WriteFile(filepath.Join(failSrc, "Z_dir"), []byte("collide"), 0o644)

	failResultPath := filepath.Join(t.TempDir(), "last-apply-fail.json")
	failPlanPath := filepath.Join(t.TempDir(), "plan-fail.json")
	failPlan := WindowsUpdatePlan{
		SourceDir:     failSrc,
		InstallDir:    failDst,
		TargetVersion: "0.3.2",
		ResultPath:    failResultPath,
		KeepSource:    true,
	}
	rawFail, _ := json.Marshal(failPlan)
	_ = os.WriteFile(failPlanPath, rawFail, 0o644)
	if err := ApplyWindowsUpdate(failPlanPath, false); err == nil {
		t.Fatal("expected ApplyWindowsUpdate to fail on file/dir collision")
	}
	failBytes, err := os.ReadFile(failResultPath)
	if err != nil {
		t.Fatalf("expected failure result file written: %v", err)
	}
	var failRes UpdateApplyResult
	if err := json.Unmarshal(failBytes, &failRes); err != nil {
		t.Fatalf("unmarshal failure result: %v", err)
	}
	if failRes.OK || failRes.Error == "" || failRes.TimestampMs <= 0 {
		t.Fatalf("unexpected failure result: %+v", failRes)
	}
}

// Simulate a long-lived reader without starting a process or applying an update.
func holdCLIImage(t *testing.T, path string) *os.File {
	t.Helper()
	ptr, err := windows.UTF16PtrFromString(path)
	if err != nil {
		t.Fatal(err)
	}
	h, err := windows.CreateFile(ptr, windows.GENERIC_READ, windows.FILE_SHARE_READ|windows.FILE_SHARE_DELETE,
		nil, windows.OPEN_EXISTING, windows.FILE_ATTRIBUTE_NORMAL, 0)
	if err != nil {
		t.Fatal(err)
	}
	f := os.NewFile(uintptr(h), path)
	t.Cleanup(func() { f.Close() })
	return f
}

func TestMirrorRunningCLIAndRollback(t *testing.T) {
	src, dst := t.TempDir(), t.TempDir()
	target := filepath.Join(dst, cliExecutable)
	if err := os.WriteFile(target, []byte("v1"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(src, cliExecutable), []byte("v2"), 0600); err != nil {
		t.Fatal(err)
	}
	old := holdCLIImage(t, target)
	journal, err := mirrorDirectoryTransactional(src, dst, nil, &updateLogger{})
	if journal != nil {
		defer journal.commit()
	}
	if err != nil {
		t.Fatal(err)
	}
	if b, err := os.ReadFile(target); err != nil || string(b) != "v2" {
		t.Fatalf("new image missing: %q, %v", b, err)
	}
	updated := holdCLIImage(t, target)
	if err := journal.rollback(&updateLogger{}); err != nil {
		t.Fatal(err)
	}
	if b, err := os.ReadFile(target); err != nil || string(b) != "v1" {
		t.Fatalf("old image not restored: %q, %v", b, err)
	}
	for handle, want := range map[*os.File]string{old: "v1", updated: "v2"} {
		b := make([]byte, 2)
		if _, err := handle.ReadAt(b, 0); err != nil || string(b) != want {
			t.Fatalf("live reader lost %s: %q, %v", want, b, err)
		}
	}
}

func TestMirrorCleansOnlyRetiredRootCLI(t *testing.T) {
	src, dst := t.TempDir(), t.TempDir()
	if err := os.WriteFile(filepath.Join(src, cliExecutable), []byte("v3"), 0600); err != nil {
		t.Fatal(err)
	}
	retired := "HacBox-CLI.exe.hacbox-old-1797920000000000000"
	keep := []string{
		"hacbox-cli.exe.hacbox-old-", "hacbox-cli.exe.hacbox-old-user",
		"hacbox-cli.exe.hacbox-old-123.txt", "hacbox-cli.exe.hacbox-new-123",
		"HacBox.exe.hacbox-old-123", "user.old", filepath.Join("other", retired),
	}
	for _, name := range append(keep, retired) {
		path := filepath.Join(dst, name)
		if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, []byte("untouched"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	keepDir := filepath.Join(dst, "hacbox-cli.exe.hacbox-old-1234")
	if err := os.Mkdir(keepDir, 0700); err != nil {
		t.Fatal(err)
	}
	cleanupStaleCLIBackups(dst)
	if _, err := os.Stat(filepath.Join(dst, retired)); err != nil {
		t.Fatal("retired CLI removed while primary was missing")
	}
	if err := mirrorDirectory(src, dst, nil, false, &updateLogger{}); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(dst, retired)); !os.IsNotExist(err) {
		t.Fatal("retired CLI backup remained")
	}
	if _, err := os.Stat(keepDir); err != nil {
		t.Fatal(err)
	}
	for _, name := range keep {
		if b, err := os.ReadFile(filepath.Join(dst, name)); err != nil || string(b) != "untouched" {
			t.Fatalf("removed unrelated file %s", name)
		}
	}
}

func TestReplaceFileViaRenameReplacesExisting(t *testing.T) {
	dir := t.TempDir()
	src := filepath.Join(dir, "src.bin")
	dst := filepath.Join(dir, "dst.bin")
	_ = os.WriteFile(src, []byte("new-binary-payload"), 0o644)
	_ = os.WriteFile(dst, []byte("old-binary-payload"), 0o644)

	if err := replaceFileViaRename(src, dst); err != nil {
		t.Fatalf("replaceFileViaRename failed: %v", err)
	}
	got, err := os.ReadFile(dst)
	if err != nil || string(got) != "new-binary-payload" {
		t.Fatalf("expected replaced content, got %q err=%v", string(got), err)
	}
}
