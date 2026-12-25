//go:build windows

package elevate

import (
	"encoding/json"
	"errors"
	"fmt"
	"hash/fnv"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/svc"
	"golang.org/x/sys/windows/svc/mgr"
)

var (
	procShellExecuteExW = shell32DLL.NewProc("ShellExecuteExW")
	procSHChangeNotify  = shell32DLL.NewProc("SHChangeNotify")
	errElevatedTimeout  = errors.New("elevated updater timed out")
)

const (
	cliExecutable         = "hacbox-cli.exe"
	seeMaskNoCloseProcess = 0x00000040
	seeMaskNoAsync        = 0x00000100
	shcneAssocChanged     = 0x08000000
)

type shellExecuteInfoW struct {
	cbSize         uint32
	fMask          uint32
	hwnd           uintptr
	lpVerb         *uint16
	lpFile         *uint16
	lpParameters   *uint16
	lpDirectory    *uint16
	nShow          int32
	hInstApp       uintptr
	lpIDList       uintptr
	lpClass        *uint16
	hkeyClass      uintptr
	dwHotKey       uint32
	hIconOrMonitor uintptr
	hProcess       windows.Handle
}

type updateLogger struct {
	path string
}

func (l *updateLogger) logf(format string, args ...any) {
	if strings.TrimSpace(l.path) == "" {
		return
	}
	_ = os.MkdirAll(filepath.Dir(l.path), 0o755)
	f, err := os.OpenFile(l.path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		return
	}
	defer f.Close()
	_, _ = fmt.Fprintf(f, "%s %s\r\n", time.Now().Format("2006-01-02 15:04:05"), fmt.Sprintf(format, args...))
}

type mirrorBackupEntry struct {
	dstPath    string
	backupPath string
}

type mirrorJournal struct {
	installDir string
	backupDir  string
	replaced   []mirrorBackupEntry
	created    []string
}

// A long-lived MCP host can keep the original or the updated image mapped.
// Leave that process running and use the same rename fallback in both directions.
func (j *mirrorJournal) isRootCLI(path string) bool {
	return j.installDir != "" && strings.EqualFold(filepath.Join(j.installDir, cliExecutable), path)
}

func (j *mirrorJournal) removeCreated(path string) error {
	if !j.isRootCLI(path) {
		return os.RemoveAll(path)
	}
	err := os.Remove(path)
	if err == nil || os.IsNotExist(err) {
		return nil
	}
	if st, statErr := os.Lstat(path); statErr != nil || !st.Mode().IsRegular() {
		return err
	}
	retired := fmt.Sprintf("%s.hacbox-old-%d", path, time.Now().UnixNano())
	if err := os.Rename(path, retired); err != nil {
		return err
	}
	_ = os.Remove(retired)
	return nil
}

func (j *mirrorJournal) rollback(logger *updateLogger) error {
	if j == nil {
		return nil
	}
	logger.logf("Rolling back partial update (created=%d replaced=%d)", len(j.created), len(j.replaced))
	var errs []string
	for i := len(j.created) - 1; i >= 0; i-- {
		if err := j.removeCreated(j.created[i]); err != nil && !os.IsNotExist(err) {
			logger.logf("Rollback remove warning for %s: %v", j.created[i], err)
			errs = append(errs, fmt.Sprintf("remove %s: %v", j.created[i], err))
		}
	}
	restoreFailed := false
	for i := len(j.replaced) - 1; i >= 0; i-- {
		entry := j.replaced[i]
		_ = os.MkdirAll(filepath.Dir(entry.dstPath), 0o755)
		var err error
		if j.isRootCLI(entry.dstPath) {
			err = copyFileWithRetry(entry.backupPath, entry.dstPath)
		} else {
			for attempt := 0; attempt < 4; attempt++ {
				err = copyFileDirect(entry.backupPath, entry.dstPath)
				if err == nil {
					break
				}
				time.Sleep(100 * time.Millisecond)
			}
		}
		if err != nil {
			restoreFailed = true
			logger.logf("Rollback restore failed for %s (backup kept at %s): %v", entry.dstPath, entry.backupPath, err)
			errs = append(errs, fmt.Sprintf("restore %s: %v", entry.dstPath, err))
		}
	}
	if !restoreFailed && j.backupDir != "" {
		_ = os.RemoveAll(j.backupDir)
	} else if restoreFailed && j.backupDir != "" {
		logger.logf("Preserving rollback backup directory for manual recovery: %s", j.backupDir)
	}
	if len(errs) > 0 {
		return fmt.Errorf("rollback incomplete (backup=%s): %s", j.backupDir, strings.Join(errs, "; "))
	}
	return nil
}

func (j *mirrorJournal) commit() {
	if j != nil && j.backupDir != "" {
		_ = os.RemoveAll(j.backupDir)
		cleanupStaleCLIBackups(j.installDir)
		cleanupStaleRenameBackups(filepath.Join(j.installDir, "resources", "bin"))
	}
}

func cleanupStaleRenameBackups(dir string) {
	if strings.TrimSpace(dir) == "" {
		return
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	for _, entry := range entries {
		if !entry.Type().IsRegular() {
			continue
		}
		lower := strings.ToLower(entry.Name())
		idx := strings.LastIndex(lower, ".hacbox-old-")
		if idx <= 0 {
			continue
		}
		suffix := lower[idx+len(".hacbox-old-"):]
		if suffix == "" || strings.Trim(suffix, "0123456789") != "" {
			continue
		}
		_ = os.Remove(filepath.Join(dir, entry.Name()))
	}
}

// Retry deletion only after a successful mirror. Windows may keep an older
// image mapped until its MCP client exits. Never sweep arbitrary root files.
func cleanupStaleCLIBackups(installDir string) {
	if installDir == "" {
		return
	}
	if st, err := os.Lstat(filepath.Join(installDir, cliExecutable)); err != nil || !st.Mode().IsRegular() {
		return
	}
	entries, err := os.ReadDir(installDir)
	if err != nil {
		return
	}
	for _, entry := range entries {
		suffix, ok := strings.CutPrefix(strings.ToLower(entry.Name()), cliExecutable+".hacbox-old-")
		if !ok || suffix == "" || strings.Trim(suffix, "0123456789") != "" || !entry.Type().IsRegular() {
			continue
		}
		_ = os.Remove(filepath.Join(installDir, entry.Name()))
	}
}

func writeApplyResult(plan *WindowsUpdatePlan, ok bool, applyErr error) {
	resultPath := strings.TrimSpace(plan.ResultPath)
	if resultPath == "" && strings.TrimSpace(plan.LogPath) != "" {
		resultPath = filepath.Join(filepath.Dir(plan.LogPath), "last-apply-result.json")
	}
	if resultPath == "" {
		return
	}
	res := UpdateApplyResult{
		OK:            ok,
		TargetVersion: strings.TrimSpace(plan.TargetVersion),
		TimestampMs:   time.Now().UnixMilli(),
		LogPath:       plan.LogPath,
	}
	if applyErr != nil {
		res.Error = applyErr.Error()
	}
	if raw, err := json.MarshalIndent(res, "", "  "); err == nil {
		_ = os.MkdirAll(filepath.Dir(resultPath), 0o755)
		_ = os.WriteFile(resultPath, raw, 0o644)
	}
}

// ApplyWindowsUpdate performs an in-place Windows upgrade natively via Win32 APIs
// without invoking PowerShell, VBScript, or wscript.exe.
//
// Invariants enforced:
//   - Single writer only: when elevation is required, UAC cancellation/failure/timeout aborts
//     cleanly without falling back to a competing unprivileged write.
//   - Transactional mirror: replaced files are backed up before mutation and rolled back
//     completely if any copy error or service restart failure occurs.
//   - Non-elevated relaunch: the normal-privilege parent relaunches HacBox.exe --show detached.
func ApplyWindowsUpdate(planPath string, privilegedOnly bool) (result error) {
	raw, err := os.ReadFile(planPath)
	if err != nil {
		return fmt.Errorf("read update plan: %w", err)
	}
	var plan WindowsUpdatePlan
	if err := json.Unmarshal(raw, &plan); err != nil {
		return fmt.Errorf("parse update plan: %w", err)
	}
	if strings.TrimSpace(plan.InstallDir) == "" {
		return fmt.Errorf("update plan missing installDir")
	}

	logger := &updateLogger{path: plan.LogPath}
	// Keep a handle in both processes so the install remains exclusive even
	// if the GUI exits or the parent times out while waiting for elevation.
	lease, err := acquireUpdateLease(plan.InstallDir, privilegedOnly)
	if err != nil {
		logger.logf("ERROR: acquire update lease (privileged=%v): %v", privilegedOnly, err)
		return err
	}
	defer windows.CloseHandle(lease)
	if privilegedOnly {
		return runPrivilegedUpdateStep(&plan, logger)
	}
	defer func() {
		if errors.Is(result, errElevatedTimeout) {
			return
		}
		// Windows holds the executable open until exit. The next preparation
		// may reclaim this task only after the helper reports completion.
		if exe, err := os.Executable(); err == nil {
			dir := filepath.Dir(exe)
			if strings.HasPrefix(filepath.Base(dir), "task-") && strings.HasPrefix(filepath.Base(exe), "hacbox-updater-") {
				marker, err := os.OpenFile(filepath.Join(dir, ".hacbox-finished"), os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
				if err == nil {
					_ = marker.Close()
				}
			}
		}
	}()
	logger.logf("=== Native HacBox update start pid=%d installDir=%s ===", plan.PidToWait, plan.InstallDir)

	if plan.PidToWait > 0 {
		waitForPIDExit(uint32(plan.PidToWait), 20*time.Second)
	}
	binExePath := filepath.Join(plan.InstallDir, "resources", "bin", "hacbox-core.exe")
	svcRunning, svcPointsHere, _ := inspectServiceBinding(binExePath)
	terminateInstallDirProcesses(plan.InstallDir, plan.ExePath, uint32(plan.PidToWait), !(svcRunning && svcPointsHere), logger)
	time.Sleep(350 * time.Millisecond)

	// MSI direct passive upgrade flow
	if strings.TrimSpace(plan.MsiPath) != "" {
		logger.logf("Running native MSI upgrade: %s", plan.MsiPath)
		msiClean := strings.ReplaceAll(plan.MsiPath, `"`, "")
		dirClean := strings.ReplaceAll(strings.TrimRight(plan.InstallDir, `\`), `"`, "")
		cmd := exec.Command("msiexec.exe")
		// msiexec requires property value quoting as PROPERTY="value with spaces", not "PROPERTY=value".
		cmd.SysProcAttr = &syscall.SysProcAttr{
			CmdLine: fmt.Sprintf(`msiexec.exe /i "%s" /passive APPLICATIONFOLDER="%s"`, msiClean, dirClean),
		}
		if err := cmd.Run(); err != nil {
			logger.logf("msiexec failed: %v", err)
			writeApplyResult(&plan, false, fmt.Errorf("msiexec failed: %w", err))
			relaunchHacBox(&plan, logger)
			return fmt.Errorf("msiexec failed: %w", err)
		}
		writeApplyResult(&plan, true, nil)
		notifyShellIconsChanged()
		relaunchHacBox(&plan, logger)
		logger.logf("=== Native MSI update finished ===")
		return nil
	}

	if strings.TrimSpace(plan.SourceDir) == "" {
		err := fmt.Errorf("update plan missing sourceDir")
		writeApplyResult(&plan, false, err)
		relaunchHacBox(&plan, logger)
		return err
	}

	writable := isDirWritableNative(plan.InstallDir)
	changedCore, _ := diffCoreBinaries(plan.SourceDir, plan.InstallDir)
	coreChanged := len(changedCore) > 0
	needElevation := !writable || (svcRunning && svcPointsHere && coreChanged)

	logger.logf("State writable=%v svcRunning=%v svcPointsHere=%v coreChanged=%v isElevated=%v",
		writable, svcRunning, svcPointsHere, coreChanged, IsElevated())

	var applyErr error
	if needElevation && !IsElevated() {
		selfExe, exeErr := os.Executable()
		if exeErr != nil {
			return fmt.Errorf("resolve updater executable: %w", exeErr)
		}
		params := fmt.Sprintf(`--apply-update-privileged "%s"`, planPath)
		logger.logf("Requesting single native UAC on HacBox Core binary: %s", filepath.Base(selfExe))
		applyErr = runElevatedAndWait(selfExe, params, 120*time.Second)
		if applyErr == nil {
			logger.logf("Privileged update step succeeded")
		} else {
			// Strictly abort on UAC cancellation, failure, or timeout — never launch a second
			// unprivileged writer or leave service/binary versions mismatched.
			logger.logf("Privileged update step aborted: %v", applyErr)
		}
	} else {
		applyErr = runPrivilegedUpdateStep(&plan, logger)
	}

	if applyErr != nil {
		logger.logf("ERROR: update apply failed (preserving package for retry): %v", applyErr)
		writeApplyResult(&plan, false, applyErr)
		// Never remove StageDir if the elevated child timed out and may still be reading from it.
		if !plan.KeepSource && strings.TrimSpace(plan.StageDir) != "" && !errors.Is(applyErr, errElevatedTimeout) {
			_ = os.RemoveAll(plan.StageDir)
		}
		// Always relaunch HacBox after a clean abort/rollback so the user sees the failure banner
		// and can retry immediately instead of experiencing a silent dead-end exit.
		relaunchHacBox(&plan, logger)
		return applyErr
	}

	writeApplyResult(&plan, true, nil)
	if !plan.KeepSource && strings.TrimSpace(plan.StageDir) != "" {
		_ = os.RemoveAll(plan.StageDir)
	}
	if strings.TrimSpace(plan.PkgPath) != "" {
		_ = os.Remove(plan.PkgPath)
	}

	notifyShellIconsChanged()
	relaunchHacBox(&plan, logger)
	logger.logf("=== Native HacBox update complete ===")
	return nil
}

// A named kernel object is released automatically if the updater exits.
func acquireUpdateLease(installDir string, child bool) (windows.Handle, error) {
	h := fnv.New64a()
	_, _ = io.WriteString(h, strings.ToLower(filepath.Clean(installDir)))
	name, err := windows.UTF16PtrFromString(fmt.Sprintf("Local\\HacBox.Update.%016x", h.Sum64()))
	if err != nil {
		return 0, err
	}
	if child {
		return windows.OpenMutex(windows.SYNCHRONIZE, false, name)
	}
	var sa *windows.SecurityAttributes
	// Allow a separate Administrator account (over-the-shoulder UAC from a
	// standard user session) to open the session-local lease with SYNCHRONIZE.
	if tu, tuErr := windows.GetCurrentProcessToken().GetTokenUser(); tuErr == nil && tu != nil && tu.User.Sid != nil {
		if sid := tu.User.Sid.String(); sid != "" {
			sddl := fmt.Sprintf("D:(A;;GA;;;SY)(A;;GA;;;%s)(A;;0x00100000;;;BA)", sid)
			if sd, sdErr := windows.SecurityDescriptorFromString(sddl); sdErr == nil {
				sa = &windows.SecurityAttributes{
					Length:             uint32(unsafe.Sizeof(windows.SecurityAttributes{})),
					SecurityDescriptor: sd,
				}
			}
		}
	}
	handle, err := windows.CreateMutex(sa, false, name)
	if errors.Is(err, windows.ERROR_ALREADY_EXISTS) {
		_ = windows.CloseHandle(handle)
		return 0, fmt.Errorf("an update for this installation is already running")
	}
	return handle, err
}

func runPrivilegedUpdateStep(plan *WindowsUpdatePlan, logger *updateLogger) error {
	binDir := filepath.Join(plan.InstallDir, "resources", "bin")
	binExePath := filepath.Join(binDir, "hacbox-core.exe")
	svcRunning, svcPointsHere, svcDataDir := inspectServiceBinding(binExePath)
	changedCore, skipRel := diffCoreBinaries(plan.SourceDir, plan.InstallDir)
	coreChanged := len(changedCore) > 0
	manageService := svcRunning && svcPointsHere && coreChanged

	if manageService && !IsElevated() {
		return fmt.Errorf("administrator privileges required to update running %s", ServiceName)
	}

	// Pre-flight structural validation before stopping service or mutating any files.
	if err := preflightMirrorCompatibility(plan.SourceDir, plan.InstallDir, skipRel); err != nil {
		return err
	}

	if manageService {
		logger.logf("Stopping %s via SCM", ServiceName)
		if err := stopServiceNative(ServiceName, 12*time.Second); err != nil {
			return fmt.Errorf("failed to stop %s before update: %w", ServiceName, err)
		}
	}

	cleanupStaleBinBackups(binDir)

	journal, err := mirrorDirectoryTransactional(plan.SourceDir, plan.InstallDir, skipRel, logger)
	if err != nil {
		rbErr := journal.rollback(logger)
		var svcErr error
		if manageService && rbErr == nil {
			svcErr = startServiceNative(ServiceName, 10*time.Second)
		}
		if rbErr != nil {
			return fmt.Errorf("%w (%v)", err, rbErr)
		}
		if svcErr != nil {
			return fmt.Errorf("%w (previous %s restart failed: %v)", err, ServiceName, svcErr)
		}
		return err
	}

	if manageService {
		rollbackServiceUpdate := func(reason string, cause error) error {
			stopErr := stopServiceNative(ServiceName, 8*time.Second)
			rbErr := journal.rollback(logger)
			var restartErr error
			if rbErr == nil {
				restartErr = startServiceNative(ServiceName, 10*time.Second)
			}
			var details []string
			if stopErr != nil {
				details = append(details, fmt.Sprintf("stop failed service: %v", stopErr))
			}
			if rbErr != nil {
				details = append(details, rbErr.Error())
			}
			if restartErr != nil {
				details = append(details, fmt.Sprintf("restart previous %s: %v", ServiceName, restartErr))
			}
			if len(details) > 0 {
				if cause != nil {
					return fmt.Errorf("%s: %w (recovery incomplete: %s)", reason, cause, strings.Join(details, "; "))
				}
				return fmt.Errorf("%s (recovery incomplete: %s)", reason, strings.Join(details, "; "))
			}
			if cause != nil {
				return fmt.Errorf("%s (previous version restored): %w", reason, cause)
			}
			return fmt.Errorf("%s (previous version restored)", reason)
		}
		cleanupStaleBinBackups(binDir)
		logger.logf("Starting %s via SCM", ServiceName)
		if startErr := startServiceNative(ServiceName, 12*time.Second); startErr != nil {
			logger.logf("Start service failed, rolling back: %v", startErr)
			return rollbackServiceUpdate(fmt.Sprintf("failed to start updated %s", ServiceName), startErr)
		}
		newHash := fileSHA256Hex(binExePath)
		dataDir := strings.TrimSpace(svcDataDir)
		if dataDir == "" && strings.TrimSpace(plan.EndpointPath) != "" {
			dataDir = filepath.Dir(plan.EndpointPath)
		}
		ready := true
		if dataDir != "" && newHash != "" {
			ready = false
			deadline := time.Now().Add(12 * time.Second)
			for time.Now().Before(deadline) {
				if endpointReachable(dataDir, 0, newHash) {
					ready = true
					break
				}
				time.Sleep(250 * time.Millisecond)
			}
		}
		logger.logf("Restarted %s ready=%v", ServiceName, ready)
		if !ready {
			logger.logf("Updated %s failed readiness check, rolling back", ServiceName)
			return rollbackServiceUpdate(fmt.Sprintf("updated %s failed readiness verification", ServiceName), nil)
		}
	}

	journal.commit()
	cleanupLegacyElectronRuntime(plan.SourceDir, plan.InstallDir, logger)
	return nil
}

// Legacy Electron 35 regular files removed post-commit ONLY when upgrading
// from an Electron install (installDir has regular resources/app.asar) to a
// pure-Rust Rune package (sourceDir strictly lacks resources/app.asar).
// Directories and symlinks are never removed via this list. Generic names
// like "version" or "app-update.yml" cannot establish ownership and are kept.
var legacyElectronRegularFiles = []string{
	"chrome_100_percent.pak",
	"chrome_200_percent.pak",
	"d3dcompiler_47.dll",
	"ffmpeg.dll",
	"icudtl.dat",
	"libEGL.dll",
	"libGLESv2.dll",
	"LICENSE.electron.txt",
	"LICENSES.chromium.html",
	"resources.pak",
	"snapshot_blob.bin",
	"v8_context_snapshot.bin",
	"vk_swiftshader.dll",
	"vk_swiftshader_icd.json",
	"vulkan-1.dll",
	filepath.Join("resources", "app.asar"),
}

type legacyElectronDirRule struct {
	relDir        string
	allowFilename func(lowerName string) bool
}

var legacyElectronDirRules = []legacyElectronDirRule{
	{
		relDir: "locales",
		allowFilename: func(lowerName string) bool {
			// v0.2.8 through v0.2.9.1 ship only these Windows locales.
			switch lowerName {
			case "en-us.pak", "en-gb.pak", "zh-cn.pak", "zh-tw.pak":
				return true
			}
			return false
		},
	},
	{
		relDir: "swiftshader",
		allowFilename: func(lowerName string) bool {
			return lowerName == "libegl.dll" || lowerName == "libglesv2.dll"
		},
	},
}

func isStrictNotExistInDir(rootDir, rel string) bool {
	// Walk parent segments inside rootDir first so a file-vs-dir conflict or access error
	// on an intermediate component (which Windows reports as ERROR_PATH_NOT_FOUND and maps
	// to os.ErrNotExist) is never mistaken for a clean missing file.
	parentRel := filepath.Dir(rel)
	if parentRel != "." && parentRel != "" {
		cur := rootDir
		for _, seg := range strings.Split(filepath.Clean(parentRel), string(os.PathSeparator)) {
			if seg == "" || seg == "." {
				continue
			}
			cur = filepath.Join(cur, seg)
			info, err := os.Lstat(cur)
			if err != nil {
				if errors.Is(err, windows.ERROR_FILE_NOT_FOUND) || errors.Is(err, windows.ERROR_PATH_NOT_FOUND) {
					return true
				}
				return false
			}
			if !info.IsDir() {
				// Intermediate component is a file/symlink, not a directory: fail closed.
				return false
			}
		}
	}
	_, err := os.Lstat(filepath.Join(rootDir, rel))
	return errors.Is(err, windows.ERROR_FILE_NOT_FOUND)
}

func cleanupLegacyElectronRuntime(sourceDir, installDir string, logger *updateLogger) {
	if strings.TrimSpace(sourceDir) == "" || strings.TrimSpace(installDir) == "" {
		return
	}
	// Verify sourceDir is a valid, readable Rune bundle directory before checking absence of app.asar.
	srcInfo, err := os.Stat(sourceDir)
	if err != nil || !srcInfo.IsDir() {
		return
	}
	srcExeInfo, err := os.Lstat(filepath.Join(sourceDir, "HacBox.exe"))
	if err != nil || !srcExeInfo.Mode().IsRegular() {
		return
	}
	// Only run when migrating from Electron -> pure-Rust Rune.
	if !isStrictNotExistInDir(sourceDir, filepath.Join("resources", "app.asar")) {
		return
	}
	// Lstat of an individual file does not protect its parent directory.
	res, err := os.Lstat(filepath.Join(installDir, "resources"))
	if err != nil || !res.IsDir() || res.Mode()&os.ModeSymlink != 0 {
		return
	}
	dstAsarInfo, err := os.Lstat(filepath.Join(installDir, "resources", "app.asar"))
	if err != nil || !dstAsarInfo.Mode().IsRegular() {
		return
	}
	dstExeInfo, err := os.Lstat(filepath.Join(installDir, "HacBox.exe"))
	if err != nil || !dstExeInfo.Mode().IsRegular() {
		return
	}
	removed := 0
	for _, rel := range legacyElectronRegularFiles {
		if !isStrictNotExistInDir(sourceDir, rel) {
			continue
		}
		target := filepath.Join(installDir, rel)
		st, err := os.Lstat(target)
		if err != nil || !st.Mode().IsRegular() {
			continue
		}
		if err := os.Remove(target); err != nil {
			if logger != nil {
				logger.logf("Legacy Electron cleanup warning for %s: %v", rel, err)
			}
			continue
		}
		removed++
	}
	for _, rule := range legacyElectronDirRules {
		if !isStrictNotExistInDir(sourceDir, rule.relDir) {
			continue
		}
		dirPath := filepath.Join(installDir, rule.relDir)
		st, err := os.Lstat(dirPath)
		if err != nil || !st.IsDir() || st.Mode()&os.ModeSymlink != 0 {
			continue
		}
		entries, err := os.ReadDir(dirPath)
		if err != nil {
			continue
		}
		for _, entry := range entries {
			if !entry.Type().IsRegular() {
				continue
			}
			lower := strings.ToLower(entry.Name())
			if !rule.allowFilename(lower) {
				continue
			}
			relChild := filepath.Join(rule.relDir, entry.Name())
			if !isStrictNotExistInDir(sourceDir, relChild) {
				continue
			}
			target := filepath.Join(dirPath, entry.Name())
			child, err := os.Lstat(target)
			if err != nil || !child.Mode().IsRegular() {
				continue
			}
			if err := os.Remove(target); err != nil {
				if logger != nil {
					logger.logf("Legacy Electron cleanup warning for %s: %v", relChild, err)
				}
				continue
			}
			removed++
		}
		// Non-recursive os.Remove deletes the directory ONLY when it is completely empty,
		// preserving any user-created files or subdirectories inside.
		if err := os.Remove(dirPath); err == nil {
			removed++
		}
	}
	if removed > 0 && logger != nil {
		logger.logf("Cleaned %d legacy Electron runtime entries after Rune upgrade", removed)
	}
}

func waitForPIDExit(pid uint32, timeout time.Duration) {
	if pid == 0 {
		return
	}
	h, err := windows.OpenProcess(windows.SYNCHRONIZE, false, pid)
	if err != nil {
		return
	}
	defer windows.CloseHandle(h)
	_, _ = windows.WaitForSingleObject(h, uint32(timeout/time.Millisecond))
}

func terminateInstallDirProcesses(installDir, exePath string, pidToWait uint32, includeStdioCore bool, logger *updateLogger) {
	normDir := strings.ToLower(filepath.Clean(installDir))
	normExe := strings.ToLower(filepath.Clean(exePath))
	selfPID := uint32(os.Getpid())

	snap, err := windows.CreateToolhelp32Snapshot(windows.TH32CS_SNAPPROCESS, 0)
	if err != nil {
		return
	}
	defer windows.CloseHandle(snap)

	var entry windows.ProcessEntry32
	entry.Size = uint32(unsafe.Sizeof(entry))
	if err := windows.Process32First(snap, &entry); err != nil {
		return
	}
	for {
		pid := entry.ProcessID
		name := strings.ToLower(windows.UTF16ToString(entry.ExeFile[:]))
		targetMatch := name == "hacbox.exe" || (pidToWait > 0 && pid == pidToWait) || (includeStdioCore && name == "hacbox-core.exe")
		if pid != 0 && pid != selfPID && targetMatch {
			if img := strings.ToLower(filepath.Clean(queryProcessImagePath(pid))); img != "" {
				if img == normExe || strings.HasPrefix(img, normDir+string(os.PathSeparator)) {
					if h, openErr := windows.OpenProcess(windows.PROCESS_TERMINATE|windows.SYNCHRONIZE, false, pid); openErr == nil {
						// Give non-service core a brief grace window to exit on its own after GUI exit.
						if name == "hacbox-core.exe" {
							if waitSt, _ := windows.WaitForSingleObject(h, 1500); waitSt == uint32(windows.WAIT_OBJECT_0) {
								_ = windows.CloseHandle(h)
								goto nextProc
							}
						}
						if logger != nil {
							logger.logf("Terminating residual installDir process pid=%d name=%s", pid, name)
						}
						_ = windows.TerminateProcess(h, 0)
						_, _ = windows.WaitForSingleObject(h, 3000)
						_ = windows.CloseHandle(h)
					}
				}
			}
		}
	nextProc:
		if err := windows.Process32Next(snap, &entry); err != nil {
			break
		}
	}
}

func queryProcessImagePath(pid uint32) string {
	h, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION, false, pid)
	if err != nil {
		return ""
	}
	defer windows.CloseHandle(h)
	buf := make([]uint16, 1024)
	n := uint32(len(buf))
	if err := windows.QueryFullProcessImageName(h, 0, &buf[0], &n); err != nil {
		return ""
	}
	return windows.UTF16ToString(buf[:n])
}

func isDirWritableNative(dir string) bool {
	probe := filepath.Join(dir, fmt.Sprintf(".hacbox-write-probe-%d", time.Now().UnixNano()))
	if err := os.WriteFile(probe, []byte("ok"), 0o644); err != nil {
		return false
	}
	_ = os.Remove(probe)
	return true
}

func extractServiceDataDir(binLine string) string {
	idx := strings.Index(strings.ToLower(binLine), "--data-dir")
	if idx < 0 {
		return ""
	}
	rest := strings.TrimSpace(binLine[idx+len("--data-dir"):])
	rest = strings.TrimSpace(strings.TrimPrefix(rest, "="))
	if rest == "" {
		return ""
	}
	if strings.HasPrefix(rest, `"`) {
		rest = rest[1:]
		if end := strings.IndexByte(rest, '"'); end >= 0 {
			return strings.TrimSpace(rest[:end])
		}
		return strings.TrimSpace(rest)
	}
	if end := strings.IndexAny(rest, " \t"); end >= 0 {
		return strings.TrimSpace(rest[:end])
	}
	return strings.TrimSpace(rest)
}

func extractServiceExecutablePath(binLine string) string {
	s := strings.TrimSpace(binLine)
	if s == "" {
		return ""
	}
	if strings.HasPrefix(s, `"`) {
		s = s[1:]
		if end := strings.IndexByte(s, '"'); end >= 0 {
			return strings.TrimSpace(s[:end])
		}
		return strings.TrimSpace(s)
	}
	lower := strings.ToLower(s)
	searchFrom := 0
	for {
		idx := strings.Index(lower[searchFrom:], ".exe")
		if idx < 0 {
			break
		}
		end := searchFrom + idx + 4
		if end == len(s) || s[end] == ' ' || s[end] == '\t' {
			return strings.TrimSpace(s[:end])
		}
		searchFrom = end
	}
	if end := strings.IndexAny(s, " \t"); end >= 0 {
		return strings.TrimSpace(s[:end])
	}
	return s
}

func inspectServiceBinding(expectedCoreExe string) (running bool, pointsHere bool, svcDataDir string) {
	scm, err := windows.OpenSCManager(nil, nil, windows.SC_MANAGER_CONNECT)
	if err != nil {
		return false, false, ""
	}
	defer windows.CloseServiceHandle(scm)

	namePtr, err := windows.UTF16PtrFromString(ServiceName)
	if err != nil {
		return false, false, ""
	}
	svcHandle, err := windows.OpenService(scm, namePtr, windows.SERVICE_QUERY_STATUS|windows.SERVICE_QUERY_CONFIG)
	if err != nil {
		return false, false, ""
	}
	defer windows.CloseServiceHandle(svcHandle)

	var st windows.SERVICE_STATUS
	if err := windows.QueryServiceStatus(svcHandle, &st); err == nil {
		running = st.CurrentState == windows.SERVICE_RUNNING ||
			st.CurrentState == windows.SERVICE_START_PENDING ||
			st.CurrentState == windows.SERVICE_STOP_PENDING ||
			st.CurrentState == windows.SERVICE_CONTINUE_PENDING ||
			st.CurrentState == windows.SERVICE_PAUSE_PENDING
	}

	var needed uint32
	_ = windows.QueryServiceConfig(svcHandle, nil, 0, &needed)
	if needed > 0 {
		buf := make([]byte, needed)
		cfg := (*windows.QUERY_SERVICE_CONFIG)(unsafe.Pointer(&buf[0]))
		if err := windows.QueryServiceConfig(svcHandle, cfg, needed, &needed); err == nil && cfg.BinaryPathName != nil {
			rawLine := windows.UTF16PtrToString(cfg.BinaryPathName)
			svcExe := extractServiceExecutablePath(rawLine)
			if svcExe != "" {
				pointsHere = strings.EqualFold(filepath.Clean(svcExe), filepath.Clean(expectedCoreExe))
			}
			svcDataDir = extractServiceDataDir(rawLine)
		}
	}
	return running, pointsHere, svcDataDir
}

func stopServiceNative(name string, timeout time.Duration) error {
	m, err := mgr.Connect()
	if err != nil {
		return err
	}
	defer m.Disconnect()

	s, err := m.OpenService(name)
	if err != nil {
		return nil
	}
	defer s.Close()

	_, _ = s.Control(svc.Stop)
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		st, qErr := s.Query()
		if qErr != nil || st.State == svc.Stopped {
			return nil
		}
		time.Sleep(200 * time.Millisecond)
	}
	return fmt.Errorf("service %s did not stop within %v", name, timeout)
}

func startServiceNative(name string, timeout time.Duration) error {
	m, err := mgr.Connect()
	if err != nil {
		return err
	}
	defer m.Disconnect()

	s, err := m.OpenService(name)
	if err != nil {
		return err
	}
	defer s.Close()

	if err := s.Start(); err != nil {
		if st, qErr := s.Query(); qErr != nil || st.State != svc.Running {
			return err
		}
	}
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		st, qErr := s.Query()
		if qErr == nil && st.State == svc.Running {
			return nil
		}
		time.Sleep(200 * time.Millisecond)
	}
	return fmt.Errorf("service %s did not enter RUNNING within %v", name, timeout)
}

func diffCoreBinaries(sourceDir, installDir string) (changed []string, skipRel map[string]bool) {
	skipRel = make(map[string]bool)
	for _, fname := range []string{"hacbox-core.exe", "WinDivert.dll", "WinDivert64.sys"} {
		rel := strings.ToLower(filepath.Join("resources", "bin", fname))
		srcPath := filepath.Join(sourceDir, "resources", "bin", fname)
		dstPath := filepath.Join(installDir, "resources", "bin", fname)
		if _, err := os.Stat(srcPath); err != nil {
			continue
		}
		if _, err := os.Stat(dstPath); err == nil {
			srcHash := fileSHA256Hex(srcPath)
			dstHash := fileSHA256Hex(dstPath)
			if srcHash != "" && strings.EqualFold(srcHash, dstHash) {
				skipRel[rel] = true
				continue
			}
		}
		changed = append(changed, fname)
	}
	return changed, skipRel
}

func preflightMirrorCompatibility(sourceDir, installDir string, skipRel map[string]bool) error {
	return filepath.WalkDir(sourceDir, func(srcPath string, d fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		rel, err := filepath.Rel(sourceDir, srcPath)
		if err != nil || rel == "." {
			return err
		}
		if skipRel[strings.ToLower(rel)] {
			return nil
		}
		dstPath := filepath.Join(installDir, rel)
		st, statErr := os.Stat(dstPath)
		if statErr != nil {
			return nil
		}
		if d.IsDir() && !st.IsDir() {
			return fmt.Errorf("mirror conflict: destination %s is a file, expected directory", rel)
		}
		if !d.IsDir() && st.IsDir() {
			return fmt.Errorf("mirror conflict: destination %s is a directory, expected file", rel)
		}
		return nil
	})
}

func mirrorDirectoryTransactional(sourceDir, installDir string, skipRel map[string]bool, logger *updateLogger) (*mirrorJournal, error) {
	if err := preflightMirrorCompatibility(sourceDir, installDir, skipRel); err != nil {
		return nil, err
	}
	backupDir, err := os.MkdirTemp("", "hacbox-update-backup-*")
	if err != nil {
		return nil, fmt.Errorf("create rollback backup dir: %w", err)
	}
	journal := &mirrorJournal{installDir: installDir, backupDir: backupDir}

	walkErr := filepath.WalkDir(sourceDir, func(srcPath string, d fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		rel, err := filepath.Rel(sourceDir, srcPath)
		if err != nil || rel == "." {
			return err
		}
		dstPath := filepath.Join(installDir, rel)
		if d.IsDir() {
			if _, statErr := os.Stat(dstPath); os.IsNotExist(statErr) {
				if err := os.MkdirAll(dstPath, 0o755); err != nil {
					return err
				}
				journal.created = append(journal.created, dstPath)
			}
			return nil
		}
		if skipRel[strings.ToLower(rel)] {
			return nil
		}
		if err := os.MkdirAll(filepath.Dir(dstPath), 0o755); err != nil {
			return err
		}

		// Snapshot existing file into backupDir before overwriting so rollback can restore 100% faithfully.
		if st, statErr := os.Stat(dstPath); statErr == nil {
			if st.IsDir() {
				return fmt.Errorf("mirror %s: destination is a directory", rel)
			}
			backupPath := filepath.Join(backupDir, rel)
			if err := os.MkdirAll(filepath.Dir(backupPath), 0o755); err != nil {
				return fmt.Errorf("backup dir %s: %w", rel, err)
			}
			if err := copyFileDirect(dstPath, backupPath); err != nil {
				return fmt.Errorf("backup %s: %w", rel, err)
			}
			journal.replaced = append(journal.replaced, mirrorBackupEntry{
				dstPath:    dstPath,
				backupPath: backupPath,
			})
		} else {
			journal.created = append(journal.created, dstPath)
		}

		if err := copyFileWithRetry(srcPath, dstPath); err != nil {
			return fmt.Errorf("mirror %s: %w", rel, err)
		}
		return nil
	})
	if walkErr != nil {
		return journal, walkErr
	}
	return journal, nil
}

// mirrorDirectory wraps mirrorDirectoryTransactional with automatic rollback on failure.
func mirrorDirectory(sourceDir, installDir string, skipRel map[string]bool, _ bool, logger *updateLogger) error {
	journal, err := mirrorDirectoryTransactional(sourceDir, installDir, skipRel, logger)
	if err != nil {
		journal.rollback(logger)
		return err
	}
	journal.commit()
	return nil
}

func copyFileWithRetry(srcPath, dstPath string) error {
	if strings.EqualFold(filepath.Base(dstPath), cliExecutable) {
		// A failed replacement can leave the original in use and unchanged.
		// Avoid retrying writes to a file that is already the requested version.
		if hash := fileSHA256Hex(dstPath); hash != "" && hash == fileSHA256Hex(srcPath) {
			return nil
		}
	}
	var lastErr error
	for attempt := 0; attempt < 16; attempt++ {
		if err := copyFileDirect(srcPath, dstPath); err == nil {
			return nil
		} else {
			lastErr = err
		}
		// Fallback: rename-aside replacement works even when Explorer or antivirus holds a brief
		// read/image-mapping handle on an old binary.
		if attempt >= 2 {
			if err := replaceFileViaRename(srcPath, dstPath); err == nil {
				return nil
			} else {
				lastErr = err
			}
		}
		sleepMs := 200 + attempt*40
		if sleepMs > 500 {
			sleepMs = 500
		}
		time.Sleep(time.Duration(sleepMs) * time.Millisecond)
	}
	return lastErr
}

func replaceFileViaRename(srcPath, dstPath string) error {
	tmpNew := fmt.Sprintf("%s.hacbox-new-%d", dstPath, time.Now().UnixNano())
	tmpOld := fmt.Sprintf("%s.hacbox-old-%d", dstPath, time.Now().UnixNano())
	if err := copyFileDirect(srcPath, tmpNew); err != nil {
		_ = os.Remove(tmpNew)
		return err
	}
	hadDst := false
	if _, statErr := os.Stat(dstPath); statErr == nil {
		hadDst = true
		if err := os.Rename(dstPath, tmpOld); err != nil {
			_ = os.Remove(tmpNew)
			return err
		}
	}
	if err := os.Rename(tmpNew, dstPath); err != nil {
		_ = os.Remove(tmpNew)
		if hadDst {
			_ = os.Rename(tmpOld, dstPath)
		}
		return err
	}
	if hadDst {
		_ = os.Remove(tmpOld)
	}
	return nil
}

func copyFileDirect(srcPath, dstPath string) error {
	in, err := os.Open(srcPath)
	if err != nil {
		return err
	}
	defer in.Close()

	info, err := in.Stat()
	if err != nil {
		return err
	}
	out, err := os.OpenFile(dstPath, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, info.Mode())
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(out, in)
	closeErr := out.Close()
	if copyErr != nil {
		return copyErr
	}
	return closeErr
}

func runElevatedAndWait(exe, params string, timeout time.Duration) error {
	verbPtr, err := syscall.UTF16PtrFromString("runas")
	if err != nil {
		return err
	}
	exePtr, err := syscall.UTF16PtrFromString(exe)
	if err != nil {
		return err
	}
	paramPtr, err := syscall.UTF16PtrFromString(params)
	if err != nil {
		return err
	}
	sei := shellExecuteInfoW{
		cbSize:       uint32(unsafe.Sizeof(shellExecuteInfoW{})),
		fMask:        seeMaskNoCloseProcess | seeMaskNoAsync,
		lpVerb:       verbPtr,
		lpFile:       exePtr,
		lpParameters: paramPtr,
		nShow:        0, // SW_HIDE
	}
	ok, _, callErr := procShellExecuteExW.Call(uintptr(unsafe.Pointer(&sei)))
	if ok == 0 {
		return fmt.Errorf("UAC elevation failed or cancelled: %v", callErr)
	}
	if sei.hProcess == 0 {
		return nil
	}
	defer windows.CloseHandle(sei.hProcess)

	waitStatus, waitErr := windows.WaitForSingleObject(sei.hProcess, uint32(timeout/time.Millisecond))
	if waitErr != nil {
		return fmt.Errorf("wait elevated updater: %w", waitErr)
	}
	if waitStatus == uint32(windows.WAIT_TIMEOUT) {
		return fmt.Errorf("%w after %v", errElevatedTimeout, timeout)
	}
	var exitCode uint32
	if err := windows.GetExitCodeProcess(sei.hProcess, &exitCode); err == nil && exitCode != 0 {
		return fmt.Errorf("elevated updater exited with code %d", exitCode)
	}
	return nil
}

func notifyShellIconsChanged() {
	_, _, _ = procSHChangeNotify.Call(shcneAssocChanged, 0, 0, 0)
}

func relaunchHacBox(plan *WindowsUpdatePlan, logger *updateLogger) {
	if strings.TrimSpace(plan.ExePath) == "" {
		return
	}
	if _, err := os.Stat(plan.ExePath); err != nil {
		logger.logf("ERROR: exePath missing after update: %s", plan.ExePath)
		return
	}
	args := plan.RelaunchArgs
	if len(args) == 0 {
		args = []string{"--show"}
	}
	logger.logf("Relaunching %s %v", plan.ExePath, args)

	// Detach cleanly into a new process group (breaking away from parent job objects when allowed)
	// so the relaunched Electron GUI never inherits the updater's console, pipes, or lifetime.
	baseFlags := uint32(windows.DETACHED_PROCESS | windows.CREATE_NEW_PROCESS_GROUP)
	for _, flags := range []uint32{baseFlags | windows.CREATE_BREAKAWAY_FROM_JOB, baseFlags} {
		cmd := exec.Command(plan.ExePath, args...)
		cmd.Dir = plan.InstallDir
		cmd.SysProcAttr = &syscall.SysProcAttr{CreationFlags: flags}
		if err := cmd.Start(); err == nil {
			return
		} else if flags == baseFlags {
			logger.logf("Relaunch failed: %v", err)
		}
	}
}
