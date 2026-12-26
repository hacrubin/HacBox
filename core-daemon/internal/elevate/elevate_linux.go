//go:build linux

package elevate

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
	"github.com/hacrubin/hacbox/core-daemon/internal/winbridge"
)

const (
	LinuxServiceName       = "hacbox-core.service"
	LinuxUnitPath          = "/etc/systemd/system/hacbox-core.service"
	LinuxInstalledDir      = "/usr/local/libexec/hacbox"
	LinuxInstalledBinPath  = "/usr/local/libexec/hacbox/hacbox-core"
	LinuxInstalledRulesDir = "/usr/local/libexec/hacbox/rulesets"

	capNetAdminBit = 12
)

func CurrentUserSID() string {
	return fmt.Sprintf("%d:%d", os.Getuid(), os.Getgid())
}

// ParseCapEffNetAdmin inspects Linux /proc/self/status text and returns true
// when CAP_NET_ADMIN (bit 12) is set in CapEff.
func ParseCapEffNetAdmin(procStatus string) bool {
	for _, line := range strings.Split(procStatus, "\n") {
		if !strings.HasPrefix(line, "CapEff:") {
			continue
		}
		hexVal := strings.TrimSpace(strings.TrimPrefix(line, "CapEff:"))
		mask, err := strconv.ParseUint(hexVal, 16, 64)
		if err != nil {
			return false
		}
		return (mask & (uint64(1) << capNetAdminBit)) != 0
	}
	return false
}

func hasCapNetAdmin() bool {
	raw, err := os.ReadFile("/proc/self/status")
	if err != nil {
		return false
	}
	return ParseCapEffNetAdmin(string(raw))
}

func IsElevated() bool {
	return os.Geteuid() == 0 || hasCapNetAdmin()
}

func IsRunningAsService() bool {
	if os.Getenv("HACBOX_SYSTEMD_SERVICE") == "1" {
		return true
	}
	if os.Getenv("INVOCATION_ID") == "" {
		return false
	}
	raw, err := os.ReadFile("/proc/self/cgroup")
	if err != nil {
		return false
	}
	return strings.Contains(string(raw), LinuxServiceName)
}

func hasSystemd() bool {
	st, err := os.Stat("/run/systemd/system")
	if err != nil || !st.IsDir() {
		return false
	}
	_, err = exec.LookPath("systemctl")
	return err == nil
}

func queryLinuxServiceState() (installed bool, running bool) {
	if _, err := os.Stat(LinuxUnitPath); err == nil {
		installed = true
	}
	if !hasSystemd() {
		return installed, false
	}
	if err := exec.Command("systemctl", "is-active", "--quiet", LinuxServiceName).Run(); err == nil {
		return true, true
	}
	return installed, false
}

func fileSHA256Hex(path string) string {
	if strings.TrimSpace(path) == "" {
		return ""
	}
	f, err := os.Open(path)
	if err != nil {
		return ""
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return ""
	}
	return hex.EncodeToString(h.Sum(nil))
}

func Status(coreExecPath string) model.PrivilegeStatus {
	if strings.TrimSpace(coreExecPath) == "" {
		coreExecPath, _ = os.Executable()
	}
	elevated := IsElevated()
	asService := IsRunningAsService()
	installed, running := queryLinuxServiceState()
	bridgeSupported := winbridge.KernelSupported()

	st := model.PrivilegeStatus{
		Platform:           "linux",
		IsElevated:         elevated,
		ServiceInstalled:   installed,
		ServiceRunning:     running,
		TunReady:           elevated || asService,
		WinBridgeSupported: &bridgeSupported,
		WinBridgeAvailable: bridgeSupported && winbridge.Available(coreExecPath),
		CoreExecutablePath: coreExecPath,
	}

	switch {
	case asService:
		st.Message = "hacbox-core.service is active"
	case os.Geteuid() == 0:
		st.Message = "Running with root privileges (TUN ready)"
	case elevated:
		st.Message = "Linux CAP_NET_ADMIN capability granted (TUN ready)"
	case running:
		st.Message = "hacbox-core.service needs restart to match updated HacBox"
	case installed:
		st.Message = "hacbox-core.service is installed but stopped"
	default:
		if hasSystemd() {
			if _, err := exec.LookPath("pkexec"); err == nil {
				st.Message = "Install hacbox-core.service (1-time pkexec authorization) to enable TUN mode"
			} else {
				st.Message = "pkexec not found; run 'sudo " + coreExecPath + " --install-service' or install polkit to enable TUN"
			}
		} else {
			st.Message = "TUN requires root/CAP_NET_ADMIN (systemd unavailable; grant cap_net_admin,cap_net_raw,cap_sys_ptrace,cap_dac_read_search+ep)"
		}
	}
	return st
}

func endpointReachable(dataDir string, minStartedAt int64, expectedSHA256 string) bool {
	if strings.TrimSpace(dataDir) == "" {
		return true
	}
	raw, err := os.ReadFile(filepath.Join(dataDir, "service-endpoint.json"))
	if err != nil {
		return false
	}
	var ep struct {
		Addr         string `json:"addr"`
		SocketPath   string `json:"socketPath"`
		Token        string `json:"token"`
		StartedAt    int64  `json:"startedAt"`
		BinarySHA256 string `json:"binarySha256"`
	}
	if err := json.Unmarshal(raw, &ep); err != nil || ep.Token == "" {
		return false
	}
	if minStartedAt > 0 && ep.StartedAt < minStartedAt {
		return false
	}
	if expectedSHA256 != "" && !strings.EqualFold(strings.TrimSpace(ep.BinarySHA256), expectedSHA256) {
		return false
	}
	if sock := strings.TrimSpace(ep.SocketPath); sock != "" {
		conn, err := net.DialTimeout("unix", sock, 400*time.Millisecond)
		if err == nil {
			_ = conn.Close()
			return true
		}
	}
	if strings.TrimSpace(ep.Addr) != "" {
		conn, err := net.DialTimeout("tcp4", ep.Addr, 400*time.Millisecond)
		if err == nil {
			_ = conn.Close()
			return true
		}
	}
	return false
}

func isTransientMountPath(p string) bool {
	clean := filepath.Clean(strings.TrimSpace(p))
	return strings.HasPrefix(clean, "/tmp/.mount_") || strings.HasPrefix(clean, "/run/user/")
}

func stageForPkexec(coreExecPath, dataDir string) (stagedPath string, cleanup func(), err error) {
	stageDir := filepath.Join(dataDir, "tmp")
	if strings.TrimSpace(dataDir) == "" {
		stageDir = os.TempDir()
	}
	if err := os.MkdirAll(stageDir, 0o755); err != nil {
		return "", nil, err
	}
	tmp, err := os.CreateTemp(stageDir, "hacbox-core-install-*")
	if err != nil {
		return "", nil, err
	}
	dst := tmp.Name()
	src, err := os.Open(coreExecPath)
	if err != nil {
		_ = tmp.Close()
		_ = os.Remove(dst)
		return "", nil, err
	}
	_, copyErr := io.Copy(tmp, src)
	_ = src.Close()
	chmodErr := tmp.Chmod(0o755)
	closeErr := tmp.Close()
	if copyErr != nil || chmodErr != nil || closeErr != nil {
		_ = os.Remove(dst)
		if copyErr != nil {
			return "", nil, copyErr
		}
		if chmodErr != nil {
			return "", nil, chmodErr
		}
		return "", nil, closeErr
	}
	return dst, func() { _ = os.Remove(dst) }, nil
}

func RequestInstallService(coreExecPath, dataDir, rulesetDir string) error {
	if strings.TrimSpace(coreExecPath) == "" {
		exe, err := os.Executable()
		if err != nil {
			return err
		}
		coreExecPath = exe
	}
	if !hasSystemd() {
		return errors.New("systemd is not active on this host; grant CAP_NET_ADMIN via setcap or run hacbox-core as root")
	}
	userSpec := CurrentUserSID()
	expectedSHA := fileSHA256Hex(coreExecPath)
	triggerAt := model.NowMs() - 1000

	if os.Geteuid() == 0 {
		if err := InstallAndStartServiceDirect(coreExecPath, dataDir, rulesetDir, userSpec); err != nil {
			return err
		}
	} else {
		pkexecBin, err := exec.LookPath("pkexec")
		if err != nil {
			return fmt.Errorf("pkexec not found; install polkit or run sudo %q --install-service --data-dir %q --ruleset-dir %q --user-sid %q",
				coreExecPath, dataDir, rulesetDir, userSpec)
		}
		execForPkexec := coreExecPath
		var cleanups []func()
		defer func() {
			for _, fn := range cleanups {
				fn()
			}
		}()
		// Standard Linux FUSE mounts (such as AppImage /tmp/.mount_*) block root access
		// unless allow_other is set; stage a readable copy on the real filesystem first.
		if isTransientMountPath(coreExecPath) {
			staged, fn, err := stageForPkexec(coreExecPath, dataDir)
			if err != nil {
				return fmt.Errorf("stage core binary for pkexec: %w", err)
			}
			execForPkexec = staged
			cleanups = append(cleanups, fn)
		}
		effectiveRulesetDir := rulesetDir
		if isTransientMountPath(rulesetDir) && strings.TrimSpace(dataDir) != "" {
			// RuleSetManager.EnsureBundled copies bundled .srs assets into <dataDir>/rulesets.
			candidate := filepath.Join(dataDir, "rulesets")
			if st, err := os.Stat(candidate); err == nil && st.IsDir() {
				effectiveRulesetDir = candidate
			}
		}

		args := []string{
			execForPkexec,
			"--install-service",
			"--data-dir", dataDir,
			"--ruleset-dir", effectiveRulesetDir,
			"--user-sid", userSpec,
		}
		cmd := exec.Command(pkexecBin, args...)
		if out, err := cmd.CombinedOutput(); err != nil {
			msg := strings.TrimSpace(string(out))
			if msg != "" {
				return fmt.Errorf("pkexec service installation failed: %s (%w)", msg, err)
			}
			return fmt.Errorf("pkexec service installation failed or was cancelled: %w", err)
		}
	}

	deadline := time.Now().Add(15 * time.Second)
	for time.Now().Before(deadline) {
		_, running := queryLinuxServiceState()
		if running && endpointReachable(dataDir, triggerAt, expectedSHA) {
			return nil
		}
		time.Sleep(300 * time.Millisecond)
	}
	installed, running := queryLinuxServiceState()
	if running {
		return nil
	}
	if installed {
		return errors.New("hacbox-core.service installed, but failed to enter active state")
	}
	return errors.New("hacbox-core.service installation did not complete")
}

func RequestUninstallService(coreExecPath string) error {
	// The unit cannot remove its own read-only files or outlive disable --now.
	if IsRunningAsService() {
		return errors.New("request service removal from the Linux desktop session")
	}
	if os.Geteuid() == 0 {
		return UninstallServiceDirect()
	}
	if !hasSystemd() {
		return errors.New("systemd is not active on this host")
	}
	pkexecBin, err := exec.LookPath("pkexec")
	if err != nil {
		return errors.New("pkexec not found; run 'sudo systemctl disable --now hacbox-core.service' manually")
	}
	bin := LinuxInstalledBinPath
	if _, err := os.Stat(bin); err != nil {
		if strings.TrimSpace(coreExecPath) == "" {
			coreExecPath, _ = os.Executable()
		}
		bin = coreExecPath
		if isTransientMountPath(bin) {
			staged, fn, stageErr := stageForPkexec(bin, "")
			if stageErr != nil {
				return fmt.Errorf("stage uninstall helper for pkexec: %w", stageErr)
			}
			defer fn()
			bin = staged
		}
	}
	cmd := exec.Command(pkexecBin, bin, "--uninstall-service")
	if out, err := cmd.CombinedOutput(); err != nil {
		msg := strings.TrimSpace(string(out))
		if msg != "" {
			return fmt.Errorf("pkexec service uninstall failed: %s (%w)", msg, err)
		}
		return fmt.Errorf("pkexec service uninstall failed or was cancelled: %w", err)
	}
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		installed, running := queryLinuxServiceState()
		if !installed && !running {
			if _, err := os.Stat(LinuxInstalledBinPath); errors.Is(err, os.ErrNotExist) {
				return nil
			}
		}
		time.Sleep(250 * time.Millisecond)
	}
	return errors.New("systemd service removal did not complete")
}

func validateUnitPathArg(label, p string) error {
	if strings.ContainsAny(p, "\r\n\x00") {
		return fmt.Errorf("invalid %s path: contains control characters", label)
	}
	return nil
}

func systemdQuoteArg(s string) string {
	replacer := strings.NewReplacer(`\`, `\\`, `"`, `\"`, `%`, `%%`)
	return `"` + replacer.Replace(s) + `"`
}

func renderSystemdUnit(binPath, dataDir, rulesetDir, userSID string) (string, error) {
	if err := validateUnitPathArg("binary", binPath); err != nil {
		return "", err
	}
	if err := validateUnitPathArg("data-dir", dataDir); err != nil {
		return "", err
	}
	if err := validateUnitPathArg("ruleset-dir", rulesetDir); err != nil {
		return "", err
	}
	if err := validateUnitPathArg("user-sid", userSID); err != nil {
		return "", err
	}

	execParts := []string{
		systemdQuoteArg(binPath),
		"--service",
		"--data-dir", systemdQuoteArg(dataDir),
	}
	if strings.TrimSpace(rulesetDir) != "" {
		execParts = append(execParts, "--ruleset-dir", systemdQuoteArg(rulesetDir))
	}
	if strings.TrimSpace(userSID) != "" {
		execParts = append(execParts, "--user-sid", systemdQuoteArg(strings.TrimSpace(userSID)))
	}

	rwPaths := []string{"/run/hacbox"}
	if strings.TrimSpace(dataDir) != "" {
		rwPaths = append(rwPaths, systemdQuoteArg(dataDir))
	}
	rwPaths = append(rwPaths, "-/etc/resolv.conf")

	lines := []string{
		"[Unit]",
		"Description=HacBox Core Network Service",
		"After=network-online.target systemd-resolved.service",
		"Wants=network-online.target",
		"",
		"[Service]",
		"Type=simple",
		"Environment=HACBOX_SYSTEMD_SERVICE=1",
		"ExecStart=" + strings.Join(execParts, " "),
		"Restart=on-failure",
		"RestartSec=2s",
		"RuntimeDirectory=hacbox",
		"RuntimeDirectoryMode=0750",
		"CapabilityBoundingSet=CAP_NET_ADMIN CAP_NET_RAW CAP_SYS_PTRACE CAP_DAC_READ_SEARCH CAP_CHOWN CAP_FOWNER CAP_DAC_OVERRIDE CAP_BPF CAP_PERFMON",
		"ProtectSystem=strict",
		"ReadWritePaths=" + strings.Join(rwPaths, " "),
		"PrivateTmp=yes",
		"LimitNOFILE=65535",
		// Older kernels charge BPF maps against the service's locked-memory limit.
		"LimitMEMLOCK=64M",
		"",
		"[Install]",
		"WantedBy=multi-user.target",
		"",
	}
	return strings.Join(lines, "\n"), nil
}

func installBinaryAtomically(srcPath, dstPath string) error {
	cleanSrc := filepath.Clean(srcPath)
	cleanDst := filepath.Clean(dstPath)
	if cleanSrc == cleanDst {
		return os.Chmod(cleanDst, 0o755)
	}
	if err := os.MkdirAll(filepath.Dir(cleanDst), 0o755); err != nil {
		return err
	}
	src, err := os.Open(cleanSrc)
	if err != nil {
		return err
	}
	defer src.Close()

	tmp, err := os.CreateTemp(filepath.Dir(cleanDst), ".hacbox-core-*")
	if err != nil {
		return err
	}
	tmpPath := tmp.Name()
	if _, err := io.Copy(tmp, src); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpPath)
		return err
	}
	if err := tmp.Chmod(0o755); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpPath)
		return err
	}
	if err := tmp.Chown(0, 0); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpPath)
		return err
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpPath)
		return err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}
	if err := os.Rename(tmpPath, cleanDst); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}
	return nil
}

func copyRulesetsIfTransient(rulesetDir string) string {
	clean := filepath.Clean(strings.TrimSpace(rulesetDir))
	if clean == "" || clean == "." {
		return ""
	}
	if !isTransientMountPath(clean) && !strings.HasPrefix(clean, "/tmp/") {
		return clean
	}
	entries, err := os.ReadDir(clean)
	if err != nil {
		return clean
	}
	if err := os.MkdirAll(LinuxInstalledRulesDir, 0o755); err != nil {
		return clean
	}
	for _, entry := range entries {
		if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".srs") {
			continue
		}
		src := filepath.Join(clean, entry.Name())
		dst := filepath.Join(LinuxInstalledRulesDir, entry.Name())
		if raw, err := os.ReadFile(src); err == nil {
			_ = os.WriteFile(dst, raw, 0o644)
		}
	}
	return LinuxInstalledRulesDir
}

func InstallAndStartServiceDirect(coreExecPath, dataDir, rulesetDir, userSID string) error {
	if os.Geteuid() != 0 {
		return errors.New("--install-service requires root privileges")
	}
	if !hasSystemd() {
		return errors.New("systemd is not active on this host")
	}
	if strings.TrimSpace(coreExecPath) == "" {
		exe, err := os.Executable()
		if err != nil {
			return err
		}
		coreExecPath = exe
	}
	if strings.TrimSpace(dataDir) == "" {
		return errors.New("--data-dir is required for --install-service")
	}
	if err := installBinaryAtomically(coreExecPath, LinuxInstalledBinPath); err != nil {
		return fmt.Errorf("install core binary to %s: %w", LinuxInstalledBinPath, err)
	}
	effectiveRulesetDir := copyRulesetsIfTransient(rulesetDir)
	effectiveUserSID := strings.TrimSpace(userSID)
	if effectiveUserSID == "" {
		if uid, gid, ok := userfile.ResolveTargetOwner(dataDir); ok && uid > 0 {
			if gid < 0 {
				gid = uid
			}
			effectiveUserSID = fmt.Sprintf("%d:%d", uid, gid)
		}
	}

	unitBody, err := renderSystemdUnit(LinuxInstalledBinPath, dataDir, effectiveRulesetDir, effectiveUserSID)
	if err != nil {
		return err
	}
	if err := os.WriteFile(LinuxUnitPath, []byte(unitBody), 0o644); err != nil {
		return fmt.Errorf("write systemd unit %s: %w", LinuxUnitPath, err)
	}

	for _, args := range [][]string{
		{"daemon-reload"},
		{"enable", LinuxServiceName},
		{"restart", LinuxServiceName},
	} {
		out, err := exec.Command("systemctl", args...).CombinedOutput()
		if err != nil {
			return fmt.Errorf("systemctl %s: %w (%s)", strings.Join(args, " "), err, strings.TrimSpace(string(out)))
		}
	}
	return nil
}

func UninstallServiceDirect() error {
	if os.Geteuid() != 0 {
		return errors.New("--uninstall-service requires root privileges")
	}
	if hasSystemd() {
		_ = exec.Command("systemctl", "disable", "--now", LinuxServiceName).Run()
	}
	if err := os.Remove(LinuxUnitPath); err != nil && !errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("remove systemd unit: %w", err)
	}
	_ = os.Remove(LinuxInstalledBinPath)
	_ = os.RemoveAll(LinuxInstalledRulesDir)
	_ = os.Remove(LinuxInstalledDir)
	if hasSystemd() {
		_ = exec.Command("systemctl", "daemon-reload").Run()
	}
	return nil
}

func RunWindowsService(_ func(stopCh <-chan struct{}) error, _ func(), _ func(event string)) error {
	return errors.New("windows service unsupported on linux")
}

func RunWindowsServiceWithPower(_ func(stopCh <-chan struct{}) error, _ func(), _ func(event, source string), _ func(level int, msg string)) error {
	return errors.New("windows service unsupported on linux")
}
