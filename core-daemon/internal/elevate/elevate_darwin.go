//go:build darwin

package elevate

import (
	"fmt"
	"os"
	"os/exec"
	"strings"
	"syscall"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func CurrentUserSID() string { return "" }

func IsElevated() bool {
	return os.Geteuid() == 0
}

func IsRunningAsService() bool {
	return false
}

func hasSetuidRoot(path string) bool {
	st, err := os.Stat(path)
	if err != nil {
		return false
	}
	if st.Mode()&os.ModeSetuid == 0 {
		return false
	}
	if sys, ok := st.Sys().(*syscall.Stat_t); ok {
		return sys.Uid == 0
	}
	return false
}

func Status(coreExecPath string) model.PrivilegeStatus {
	if coreExecPath == "" {
		coreExecPath, _ = os.Executable()
	}
	setuid := hasSetuidRoot(coreExecPath)
	elevated := IsElevated()
	st := model.PrivilegeStatus{
		Platform:           "darwin",
		IsElevated:         elevated,
		MacSetuidGranted:   setuid,
		TunReady:           elevated || setuid,
		CoreExecutablePath: coreExecPath,
	}
	if setuid || elevated {
		st.Message = "macOS TUN permission granted (setuid root)"
	} else {
		st.Message = "Grant 1-time administrator permission (FlClash setuid mode) to enable TUN"
	}
	return st
}

// RequestInstallService aligns with FlClash's zero-certificate macOS approach:
// prompts once via osascript to set chown root:admin && chmod +sx on hacbox-core.
func RequestInstallService(coreExecPath, _, _ string) error {
	if coreExecPath == "" {
		exe, err := os.Executable()
		if err != nil {
			return err
		}
		coreExecPath = exe
	}
	escaped := strings.ReplaceAll(coreExecPath, `'`, `'\''`)
	shellCmd := fmt.Sprintf(`chown root:admin '%s' && chmod +sx '%s'`, escaped, escaped)
	script := fmt.Sprintf(`do shell script "%s" with administrator privileges`, strings.ReplaceAll(shellCmd, `"`, `\"`))
	cmd := exec.Command("/usr/bin/osascript", "-e", script)
	if out, err := cmd.CombinedOutput(); err != nil {
		return fmt.Errorf("macOS authorization failed: %s (%w)", strings.TrimSpace(string(out)), err)
	}
	if !hasSetuidRoot(coreExecPath) {
		return fmt.Errorf("setuid root bit not applied to %s", coreExecPath)
	}
	return nil
}

func RequestUninstallService(coreExecPath string) error {
	if coreExecPath == "" {
		exe, err := os.Executable()
		if err != nil {
			return err
		}
		coreExecPath = exe
	}
	escaped := strings.ReplaceAll(coreExecPath, `'`, `'\''`)
	shellCmd := fmt.Sprintf(`chmod -s '%s'`, escaped)
	script := fmt.Sprintf(`do shell script "%s" with administrator privileges`, strings.ReplaceAll(shellCmd, `"`, `\"`))
	cmd := exec.Command("/usr/bin/osascript", "-e", script)
	if out, err := cmd.CombinedOutput(); err != nil {
		return fmt.Errorf("revoke setuid failed: %s (%w)", strings.TrimSpace(string(out)), err)
	}
	return nil
}

func InstallAndStartServiceDirect(_, _, _, _ string) error { return nil }
func UninstallServiceDirect() error                        { return nil }
func RunWindowsService(_ func(stopCh <-chan struct{}) error, _ func(), _ func(event string)) error {
	return fmt.Errorf("windows service unsupported on darwin")
}
func RunWindowsServiceWithPower(_ func(stopCh <-chan struct{}) error, _ func(), _ func(event, source string), _ func(level int, msg string)) error {
	return fmt.Errorf("windows service unsupported on darwin")
}
