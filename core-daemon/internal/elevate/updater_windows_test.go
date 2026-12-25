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

func TestCleanupLegacyElectronRuntimeAfterRuneUpgrade(t *testing.T) {
	// 1. Electron -> pure-Rust Rune cleans only allowlisted Electron regular files and empty runtime dirs.
	src := t.TempDir()
	dst := t.TempDir()

	// Seed legacy Electron installDir + user note + uninstaller + core binaries.
	for _, rel := range []string{
		"HacBox.exe",
		"ffmpeg.dll",
		"vulkan-1.dll",
		"icudtl.dat",
		"chrome_100_percent.pak",
		"LICENSE.electron.txt",
		"Uninstall HacBox.exe",
		"user-notes.txt",
		filepath.Join("locales", "en-US.pak"),
		filepath.Join("locales", "zh-CN.pak"),
		filepath.Join("swiftshader", "libEGL.dll"),
		filepath.Join("resources", "app.asar"),
		filepath.Join("resources", "bin", "hacbox-core.exe"),
	} {
		p := filepath.Join(dst, rel)
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte("old-"+rel), 0o644); err != nil {
			t.Fatal(err)
		}
	}

	// Seed pure-Rust Rune sourceDir (no resources/app.asar).
	for _, rel := range []string{
		"HacBox.exe",
		"hacbox-cli.exe",
		filepath.Join("resources", "bin", "hacbox-core.exe"),
	} {
		p := filepath.Join(src, rel)
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte("rune-"+rel), 0o644); err != nil {
			t.Fatal(err)
		}
	}

	planPath := filepath.Join(t.TempDir(), "plan-electron-to-rune.json")
	raw, _ := json.Marshal(WindowsUpdatePlan{
		SourceDir:     src,
		InstallDir:    dst,
		TargetVersion: "0.3.0",
		KeepSource:    true,
	})
	if err := os.WriteFile(planPath, raw, 0o644); err != nil {
		t.Fatal(err)
	}
	if err := ApplyWindowsUpdate(planPath, false); err != nil {
		t.Fatalf("ApplyWindowsUpdate Electron->Rune failed: %v", err)
	}

	// Electron artifacts and emptied runtime dirs must be removed.
	for _, gone := range []string{
		"ffmpeg.dll",
		"vulkan-1.dll",
		"icudtl.dat",
		"chrome_100_percent.pak",
		"LICENSE.electron.txt",
		"locales",
		"swiftshader",
		filepath.Join("resources", "app.asar"),
	} {
		if _, err := os.Stat(filepath.Join(dst, gone)); !os.IsNotExist(err) {
			t.Fatalf("expected legacy Electron entry %q to be removed", gone)
		}
	}
	// Rune binaries, uninstaller, and user files must remain intact.
	for _, keep := range []struct {
		rel  string
		want string
	}{
		{"HacBox.exe", "rune-HacBox.exe"},
		{"hacbox-cli.exe", "rune-hacbox-cli.exe"},
		{filepath.Join("resources", "bin", "hacbox-core.exe"), "rune-" + filepath.Join("resources", "bin", "hacbox-core.exe")},
		{"Uninstall HacBox.exe", "old-Uninstall HacBox.exe"},
		{"user-notes.txt", "old-user-notes.txt"},
	} {
		b, err := os.ReadFile(filepath.Join(dst, keep.rel))
		if err != nil || string(b) != keep.want {
			t.Fatalf("expected %q=%q, got %q err=%v", keep.rel, keep.want, string(b), err)
		}
	}

	// 2. User files inside locales/ and user-created directory named `version/` MUST be preserved.
	safeSrc := t.TempDir()
	safeDst := t.TempDir()
	_ = os.WriteFile(filepath.Join(safeSrc, "HacBox.exe"), []byte("rune"), 0o644)
	for _, rel := range []string{
		"HacBox.exe",
		filepath.Join("resources", "app.asar"),
		filepath.Join("locales", "zh-CN.pak"),
		filepath.Join("locales", "custom.txt"),
		filepath.Join("locales", "custom-language.pak"),
		filepath.Join("locales", "fr.pak"),
		filepath.Join("resources", "app-update.yml"),
		filepath.Join("version", "notes.txt"),
		filepath.Join("swiftshader", "user.cfg"),
	} {
		p := filepath.Join(safeDst, rel)
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte("keep-"+rel), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	cleanupLegacyElectronRuntime(safeSrc, safeDst, &updateLogger{})
	if _, err := os.Stat(filepath.Join(safeDst, "locales", "zh-CN.pak")); !os.IsNotExist(err) {
		t.Fatal("expected locales/zh-CN.pak to be removed")
	}
	for _, preserved := range []string{
		filepath.Join("locales", "custom.txt"),
		filepath.Join("locales", "custom-language.pak"),
		filepath.Join("locales", "fr.pak"),
		filepath.Join("resources", "app-update.yml"),
		filepath.Join("version", "notes.txt"),
		filepath.Join("swiftshader", "user.cfg"),
	} {
		if b, err := os.ReadFile(filepath.Join(safeDst, preserved)); err != nil || string(b) != "keep-"+preserved {
			t.Fatalf("expected user file %q preserved, got %q err=%v", preserved, string(b), err)
		}
	}

	// 3. Invalid sourceDir (file instead of dir, or intermediate `resources` is a file) must fail closed.
	badSrcFile := filepath.Join(t.TempDir(), "not-a-dir")
	_ = os.WriteFile(badSrcFile, []byte("x"), 0o644)
	guardDst := t.TempDir()
	_ = os.MkdirAll(filepath.Join(guardDst, "resources"), 0o755)
	_ = os.WriteFile(filepath.Join(guardDst, "HacBox.exe"), []byte("exe"), 0o644)
	_ = os.WriteFile(filepath.Join(guardDst, "resources", "app.asar"), []byte("asar"), 0o644)
	_ = os.WriteFile(filepath.Join(guardDst, "ffmpeg.dll"), []byte("dll"), 0o644)
	cleanupLegacyElectronRuntime(badSrcFile, guardDst, &updateLogger{})
	if _, err := os.Stat(filepath.Join(guardDst, "ffmpeg.dll")); err != nil {
		t.Fatalf("expected non-dir sourceDir to abort cleanup, err=%v", err)
	}

	badResSrc := t.TempDir()
	_ = os.WriteFile(filepath.Join(badResSrc, "HacBox.exe"), []byte("exe"), 0o644)
	_ = os.WriteFile(filepath.Join(badResSrc, "resources"), []byte("file-not-dir"), 0o644)
	cleanupLegacyElectronRuntime(badResSrc, guardDst, &updateLogger{})
	if _, err := os.Stat(filepath.Join(guardDst, "ffmpeg.dll")); err != nil {
		t.Fatalf("expected file-shaped sourceDir/resources to fail closed, err=%v", err)
	}

	// 4. Rune -> Rune (no resources/app.asar in installDir) must NOT delete coincidental names like `version`.
	runeDst := t.TempDir()
	runeSrc := t.TempDir()
	_ = os.WriteFile(filepath.Join(runeDst, "HacBox.exe"), []byte("old-rune"), 0o644)
	_ = os.WriteFile(filepath.Join(runeDst, "version"), []byte("custom-user-file"), 0o644)
	_ = os.WriteFile(filepath.Join(runeSrc, "HacBox.exe"), []byte("new-rune"), 0o644)
	cleanupLegacyElectronRuntime(runeSrc, runeDst, &updateLogger{})
	if b, err := os.ReadFile(filepath.Join(runeDst, "version")); err != nil || string(b) != "custom-user-file" {
		t.Fatalf("Rune->Rune cleanup unexpectedly mutated version file: %q err=%v", string(b), err)
	}
}

func TestLegacyCleanupKeepsAmbiguousNamesAndNewBundleContents(t *testing.T) {
	src, dst := t.TempDir(), t.TempDir()
	for _, dir := range []string{src, dst} {
		if err := os.Mkdir(filepath.Join(dir, "resources"), 0755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, "HacBox.exe"), []byte("exe"), 0644); err != nil {
			t.Fatal(err)
		}
	}
	put := func(dir, name string) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, name), []byte("preserve"), 0644); err != nil {
			t.Fatal(err)
		}
	}
	put(dst, filepath.Join("resources", "app.asar"))
	put(dst, "version")
	put(dst, "ffmpeg.dll")
	put(src, "ffmpeg.dll")
	put(dst, "chrome_200_percent.pak")
	cleanupLegacyElectronRuntime(src, dst, nil)
	if _, err := os.Stat(filepath.Join(dst, "chrome_200_percent.pak")); !os.IsNotExist(err) {
		t.Fatal("cleanup was not exercised")
	}
	for _, rel := range []string{"version", "ffmpeg.dll"} {
		if data, err := os.ReadFile(filepath.Join(dst, rel)); err != nil || string(data) != "preserve" {
			t.Fatalf("lost %s: %v", rel, err)
		}
	}
}
