//go:build linux

package userfile

import (
	"errors"
	"io/fs"
	"os"
	"os/user"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
)

var (
	targetOwnerMu  sync.RWMutex
	targetOwnerUID int
	targetOwnerGID int
)

// SetTargetOwner pins the non-root desktop owner UID/GID for files written
// while running elevated (for example as a root systemd service).
func SetTargetOwner(uid, gid int) {
	targetOwnerMu.Lock()
	defer targetOwnerMu.Unlock()
	if uid > 0 {
		targetOwnerUID = uid
		if gid > 0 {
			targetOwnerGID = gid
		} else {
			targetOwnerGID = -1
		}
		return
	}
	targetOwnerUID = 0
	targetOwnerGID = 0
}

// SetTargetOwnerFromSpec parses an owner specification formatted as "uid:gid"
// or "uid" (the Linux --user-sid convention).
func SetTargetOwnerFromSpec(spec string) {
	uid, gid, ok := ParseOwnerSpec(spec)
	if !ok {
		return
	}
	SetTargetOwner(uid, gid)
}

// DesktopUserDirs uses the service's explicit owner first. For older launches
// without one, keep the standard profile layout and elevation fallbacks.
func DesktopUserDirs(dataDir string) (home, config string) {
	targetOwnerMu.RLock()
	uid := targetOwnerUID
	targetOwnerMu.RUnlock()
	if uid > 0 {
		if usr, err := user.LookupId(strconv.Itoa(uid)); err == nil {
			home = usr.HomeDir
		}
	}
	if home == "" && dataDir != "" {
		clean := filepath.Clean(dataDir)
		var candidate string
		if idx := strings.Index(clean, "/.config/"); idx > 0 {
			candidate = clean[:idx]
		} else if filepath.Base(clean) == ".hacbox" {
			candidate = filepath.Dir(clean)
		}
		if candidate != "" {
			if st, err := os.Stat(candidate); err == nil && st.IsDir() {
				home = candidate
			}
		}
	}
	if home == "" {
		for _, env := range []string{"PKEXEC_UID", "SUDO_UID"} {
			if uid, _, ok := ownerFromEnv(env, ""); ok {
				if usr, err := user.LookupId(strconv.Itoa(uid)); err == nil && usr.HomeDir != "" {
					home = usr.HomeDir
					break
				}
			}
		}
	}
	if home == "" {
		home, _ = os.UserHomeDir()
	}
	return home, filepath.Join(home, ".config")
}

// ParseOwnerSpec parses "uid:gid" or "uid" requiring a positive non-root UID.
func ParseOwnerSpec(spec string) (uid, gid int, ok bool) {
	trimmed := strings.TrimSpace(spec)
	if trimmed == "" {
		return 0, 0, false
	}
	uidStr, gidStr, hasColon := strings.Cut(trimmed, ":")
	u, err := strconv.Atoi(strings.TrimSpace(uidStr))
	if err != nil || u <= 0 {
		return 0, 0, false
	}
	g := -1
	if hasColon && strings.TrimSpace(gidStr) != "" {
		parsedG, gErr := strconv.Atoi(strings.TrimSpace(gidStr))
		if gErr != nil || parsedG < 0 {
			return 0, 0, false
		}
		g = parsedG
	} else if usr, lErr := user.LookupId(strconv.Itoa(u)); lErr == nil {
		if parsedG, gErr := strconv.Atoi(usr.Gid); gErr == nil && parsedG >= 0 {
			g = parsedG
		}
	}
	return u, g, true
}

// ResolveTargetOwner determines the non-root desktop owner for elevated writes.
func ResolveTargetOwner(dir string) (uid, gid int, ok bool) {
	targetOwnerMu.RLock()
	pinnedUID := targetOwnerUID
	pinnedGID := targetOwnerGID
	targetOwnerMu.RUnlock()
	if pinnedUID > 0 {
		return pinnedUID, pinnedGID, true
	}

	if u, g, found := ownerFromEnv("PKEXEC_UID", ""); found {
		return u, g, true
	}
	if u, g, found := ownerFromEnv("SUDO_UID", "SUDO_GID"); found {
		return u, g, true
	}

	if u, g, found := ownerFromDirTree(dir); found {
		return u, g, true
	}

	if os.Getuid() != os.Geteuid() && os.Getuid() > 0 {
		return os.Getuid(), os.Getgid(), true
	}
	return 0, 0, false
}

func ownerFromEnv(uidEnv, gidEnv string) (int, int, bool) {
	rawUID := strings.TrimSpace(os.Getenv(uidEnv))
	if rawUID == "" {
		return 0, 0, false
	}
	u, err := strconv.Atoi(rawUID)
	if err != nil || u <= 0 {
		return 0, 0, false
	}
	g := -1
	if gidEnv != "" {
		if rawGID := strings.TrimSpace(os.Getenv(gidEnv)); rawGID != "" {
			if parsed, gErr := strconv.Atoi(rawGID); gErr == nil && parsed >= 0 {
				g = parsed
			}
		}
	}
	if g < 0 {
		if usr, err := user.LookupId(strconv.Itoa(u)); err == nil {
			if parsed, gErr := strconv.Atoi(usr.Gid); gErr == nil && parsed >= 0 {
				g = parsed
			}
		}
	}
	return u, g, true
}

func ownerFromDirTree(dir string) (int, int, bool) {
	cur := filepath.Clean(strings.TrimSpace(dir))
	if cur == "" || cur == "." || cur == "/" {
		return 0, 0, false
	}
	for depth := 0; depth < 5 && cur != "/" && cur != "."; depth++ {
		if st, err := os.Stat(cur); err == nil {
			if sys, ok := st.Sys().(*syscall.Stat_t); ok && sys.Uid > 0 {
				return int(sys.Uid), int(sys.Gid), true
			}
		}
		parent := filepath.Dir(cur)
		if parent == cur {
			break
		}
		cur = parent
	}
	return 0, 0, false
}

// ChownNewFile transfers ownership of a newly created file descriptor when running
// as root so non-root desktop sessions can continue reading and updating app data.
func ChownNewFile(f *os.File, parentDir string) error {
	if f == nil || os.Geteuid() != 0 {
		return nil
	}
	uid, gid, ok := ResolveTargetOwner(parentDir)
	if !ok || uid <= 0 {
		return nil
	}
	return f.Chown(uid, gid)
}

// RestoreOwnership reclaims root-owned desktop data files below a user-owned
// dataDir after an elevated systemd or pkexec run.
func RestoreOwnership(dataDir string) error {
	dirs := []string{"app-icons", "logs", "rulesets", "runtime", "tmp"}
	targets := make([]string, 0, len(dirs)+4)
	targets = append(targets, dirs...)
	targets = append(targets, "agent-snapshots", "hacbox-traffic.json", "hacbox-state.json", "service-endpoint.json", "background-endpoint.json")
	return restorePaths(dataDir, dirs, targets)
}

// RestoreRuntimeOwnership reclaims runtime files created by sing-box (such as
// cache.db) or dashboard extraction while running as root so non-root runs can
// still open them RW.
func RestoreRuntimeOwnership(dataDir string) error {
	return restorePaths(dataDir, []string{"runtime"}, []string{"runtime"})
}

func restorePaths(dataDir string, createDirs, targets []string) error {
	if os.Geteuid() != 0 {
		return nil
	}
	uid, gid, ok := ResolveTargetOwner(dataDir)
	if !ok || uid <= 0 {
		return nil
	}
	root, err := os.OpenRoot(dataDir)
	if err != nil {
		return err
	}
	defer root.Close()
	base, err := root.Stat(".")
	if err != nil {
		return err
	}
	baseSys, ok := base.Sys().(*syscall.Stat_t)
	if !ok || baseSys.Uid != uint32(uid) {
		return nil
	}

	for _, dir := range createDirs {
		if err := root.Mkdir(dir, 0o755); err != nil && !os.IsExist(err) {
			return err
		}
	}
	for _, path := range targets {
		err := fs.WalkDir(root.FS(), path, func(name string, entry fs.DirEntry, walkErr error) error {
			if walkErr != nil {
				return walkErr
			}
			dashboard := name == "runtime/sb-dashboard" || strings.HasPrefix(name, "runtime/sb-dashboard/")
			if entry.IsDir() && name != path && !dashboard {
				return fs.SkipDir
			}
			// Leave unrelated files in the shared runtime directory untouched.
			if path == "runtime" && !entry.IsDir() && !dashboard && name != "runtime/cache.db" && name != "runtime/sb-dashboard.manifest" {
				return nil
			}
			if !entry.IsDir() && !entry.Type().IsRegular() {
				return nil
			}
			info, err := entry.Info()
			if err != nil {
				return err
			}
			st, ok := info.Sys().(*syscall.Stat_t)
			if !ok {
				return nil
			}
			if st.Uid != 0 || (!info.IsDir() && (st.Nlink != 1 || info.Mode().Perm()&0o111 != 0)) {
				return nil
			}
			// A path may be replaced while walking. Change only the exact inode we checked.
			f, err := root.OpenFile(name, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
			if err != nil {
				return err
			}
			defer f.Close()
			current, err := f.Stat()
			if err != nil || !os.SameFile(info, current) {
				return err
			}
			return f.Chown(uid, gid)
		})
		if err != nil && !errors.Is(err, fs.ErrNotExist) {
			return err
		}
	}
	return nil
}
