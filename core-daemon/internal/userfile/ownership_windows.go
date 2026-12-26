//go:build windows

package userfile

import (
	"os"
	"path/filepath"
	"strings"
	"sync"

	"golang.org/x/sys/windows/registry"
)

var (
	targetSIDMu sync.RWMutex
	targetSID   string
)

func SetTargetOwner(int, int) {}

// SetTargetOwnerFromSpec records the interactive Windows user SID passed via --user-sid
// so LocalSystem service code can still resolve the user's profile directory even when
// a custom portable --data-dir outside %APPDATA% is used.
func SetTargetOwnerFromSpec(spec string) {
	trimmed := strings.TrimSpace(spec)
	if !isSafeWindowsSID(trimmed) {
		trimmed = ""
	}
	targetSIDMu.Lock()
	targetSID = trimmed
	targetSIDMu.Unlock()
}

func isSafeWindowsSID(s string) bool {
	if !strings.HasPrefix(s, "S-1-") || len(s) < 6 || len(s) > 128 {
		return false
	}
	for _, r := range s[4:] {
		if (r < '0' || r > '9') && r != '-' {
			return false
		}
	}
	return true
}

// DesktopUserDirs prefers the service's explicit --user-sid, falls back to the
// exact default %APPDATA%\HacBox layout for older services registered without
// --user-sid, and never infers the owner from a nested or portable custom dir.
func DesktopUserDirs(dataDir string) (home, roaming string) {
	targetSIDMu.RLock()
	sid := targetSID
	targetSIDMu.RUnlock()
	if sid != "" {
		home = profileHome(sid)
		if home == "" {
			return "", ""
		}
	} else {
		if h, r, ok := standardWindowsProfileFromDataDir(dataDir); ok {
			return h, r
		}
		home, _ = os.UserHomeDir()
		roaming, _ = os.UserConfigDir()
	}
	if roaming == "" && home != "" {
		roaming = filepath.Join(home, "AppData", "Roaming")
	}
	return home, roaming
}

func standardWindowsProfileFromDataDir(dataDir string) (home, roaming string, ok bool) {
	clean := filepath.Clean(strings.TrimSpace(dataDir))
	if clean == "" || !filepath.IsAbs(clean) {
		return "", "", false
	}
	const suffix = `\appdata\roaming\hacbox`
	lower := strings.ToLower(clean)
	if !strings.HasSuffix(lower, suffix) || len(clean) <= len(suffix) {
		return "", "", false
	}
	candidate := clean[:len(clean)-len(suffix)]
	if st, err := os.Stat(candidate); err != nil || !st.IsDir() {
		return "", "", false
	}
	return candidate, filepath.Join(candidate, "AppData", "Roaming"), true
}

// profileHome resolves the interactive user's profile directory from the Windows
// ProfileList registry key for the configured --user-sid.
func profileHome(sid string) string {
	if sid == "" {
		return ""
	}
	keyPath := `SOFTWARE\Microsoft\Windows NT\CurrentVersion\ProfileList\` + sid
	k, err := registry.OpenKey(registry.LOCAL_MACHINE, keyPath, registry.QUERY_VALUE)
	if err != nil {
		return ""
	}
	defer k.Close()
	val, _, err := k.GetStringValue("ProfileImagePath")
	if err != nil || strings.TrimSpace(val) == "" {
		return ""
	}
	if expanded, err := registry.ExpandString(val); err == nil && strings.TrimSpace(expanded) != "" {
		val = expanded
	}
	clean := filepath.Clean(strings.TrimSpace(val))
	if st, err := os.Stat(clean); err == nil && st.IsDir() {
		return clean
	}
	return ""
}

func ChownNewFile(*os.File, string) error  { return nil }
func RestoreOwnership(string) error        { return nil }
func RestoreRuntimeOwnership(string) error { return nil }
