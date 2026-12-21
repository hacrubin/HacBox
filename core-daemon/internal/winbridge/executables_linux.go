//go:build linux

package winbridge

import (
	"io/fs"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"golang.org/x/sys/unix"
)

// Keep half the kernel table free for a replacement epoch. Broad directory
// rules fall back to procfs once the bounded startup scan is exhausted.
const (
	maxExecutables = 4096
	maxCandidates  = 16384
)

func (m *linuxMatcher) indexExecutables(epoch uint32) (map[executableID]struct{}, bool) {
	files := make(map[executableID]struct{})
	// An exclusion list cannot prove that an unseen process is eligible.
	if m.bypassMode {
		return files, false
	}
	var self unix.Stat_t
	if unix.Stat("/proc/self/exe", &self) != nil {
		return files, false
	}
	add := func(path string) {
		if !filepath.IsAbs(path) || isProtectedBridgePeer(path) || len(files) >= maxExecutables {
			return
		}
		var st unix.Stat_t
		if unix.Lstat(path, &st) != nil {
			return
		}
		// A launcher can point at a shared interpreter or multicall binary.
		// Only preselect its target when the resolved path is selected too.
		if st.Mode&unix.S_IFMT == unix.S_IFLNK {
			real, err := filepath.EvalSymlinks(path)
			if err != nil || !m.shouldIntercept(real) || isProtectedBridgePeer(real) || unix.Lstat(real, &st) != nil {
				return
			}
			path = real
		}
		if st.Mode&unix.S_IFMT != unix.S_IFREG || st.Mode&0111 == 0 {
			return
		}
		// Avoid widening an exact-path rule to unrelated hard links.
		if (st.Nlink > 1 && !m.names[filepath.Base(path)]) || (st.Dev == self.Dev && st.Ino == self.Ino) {
			return
		}
		dev := unix.Major(st.Dev)<<20 | unix.Minor(st.Dev)
		id := executableID{Inode: st.Ino, Device: dev, Epoch: epoch}
		// Longer names use procfs. A truncated name must never grant access.
		name := filepath.Base(path)
		if len(name) < len(id.Name)-1 {
			copy(id.Name[:], name)
			files[id] = struct{}{}
		}
	}

	// Resolve specific selections before expanding directory prefixes. Git's
	// transport helpers normally live outside the service's search path.
	search := append(filepath.SplitList(os.Getenv("PATH")), "/usr/lib/git-core", "/usr/libexec/git-core")
	for _, name := range slices.Sorted(maps.Keys(m.names)) {
		if name != filepath.Base(name) || name == "." || name == ".." {
			continue
		}
		for _, dir := range search {
			if filepath.IsAbs(dir) {
				add(filepath.Join(dir, name))
			}
		}
	}
	dirs := make(map[string]struct{})
	for _, rule := range m.rules {
		if !rule.Enabled {
			continue
		}
		path, exe := strings.TrimSpace(rule.Pattern), strings.TrimSpace(rule.ExecPath)
		switch rule.MatchMode {
		case model.MatchModeProcessName:
			if m.names[filepath.Base(exe)] {
				add(exe)
			}
		case model.MatchModeExactPath:
			if path == "" {
				path = exe
			}
			add(path)
		case model.MatchModeDirPrefix:
			if path == "" {
				path = filepath.Dir(exe)
			}
			if filepath.IsAbs(path) && filepath.Clean(path) == strings.TrimRight(path, "/") {
				dirs[filepath.Clean(path)] = struct{}{}
			}
		}
	}
	remaining := maxCandidates
	for _, root := range slices.Sorted(maps.Keys(dirs)) {
		_ = filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
			if remaining == 0 || len(files) == maxExecutables {
				return fs.SkipAll
			}
			remaining--
			if err == nil && d.Type().IsRegular() {
				add(path)
			}
			return nil
		})
		if remaining == 0 || len(files) == maxExecutables {
			break
		}
	}
	return files, remaining == 0 || len(files) == maxExecutables
}
