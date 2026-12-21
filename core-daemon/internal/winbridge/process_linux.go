//go:build linux

package winbridge

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/cilium/ebpf"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"golang.org/x/sys/unix"
)

type linuxMatcher struct {
	*processMatcher
	flatpakRoots []fs.FileInfo
	rules        []model.PerAppEntry
}

// The scanner records package roots as executable paths. Snap uses a revision
// symlink. Flatpak can expose different directories as /app in different mount
// namespaces, so a bare /app prefix cannot establish package identity.
func newLinuxMatcher(bypass bool, entries []model.PerAppEntry) *linuxMatcher {
	var result linuxMatcher
	rules := append([]model.PerAppEntry(nil), entries...)
	for _, entry := range entries {
		if !entry.Enabled || (entry.MatchMode != model.MatchModeExactPath && entry.MatchMode != model.MatchModeDirPrefix) {
			continue
		}
		root := strings.TrimSpace(entry.Pattern)
		if root == "" {
			root = strings.TrimSpace(entry.ExecPath)
		}
		root = filepath.Clean(root)
		snap := filepath.Dir(filepath.Dir(root)) == "/snap" && filepath.Base(root) == "current"
		flatpak := strings.Contains(root, "/flatpak/app/") && strings.HasSuffix(root, "/current/active/files")
		if !snap && !flatpak {
			continue
		}
		real, err := filepath.EvalSymlinks(root)
		if err != nil || (snap && !strings.HasPrefix(real, filepath.Dir(root)+"/")) {
			continue
		}
		if flatpak && (!strings.Contains(real, "/flatpak/app/") || !strings.HasSuffix(real, "/files")) {
			continue
		}
		info, err := os.Stat(real)
		if err != nil || !info.IsDir() {
			continue
		}
		if flatpak {
			result.flatpakRoots = append(result.flatpakRoots, info)
		}
		entry.Pattern = real
		entry.MatchMode = model.MatchModeDirPrefix
		rules = append(rules, entry)
	}
	result.rules = rules
	result.processMatcher = newProcessMatcher(bypass, rules)
	return &result
}

func (m *linuxMatcher) permitsExe(dir, path string, pid, self uint32) bool {
	if len(m.flatpakRoots) > 0 && strings.HasPrefix(path, "/app/") && pid != self && pid != 0 && !isProtectedBridgePeer(path) {
		if root, err := os.Stat(dir + "/root/app"); err == nil {
			for _, selected := range m.flatpakRoots {
				if os.SameFile(root, selected) {
					return !m.bypassMode
				}
			}
		}
	}
	return m.permits(pid, self, path)
}

// An executable may be replaced between readlink and stat. Compare the file
// before and after so a path match never authorizes the replacement by mistake.
func inspectProcess(dir string, matcher *linuxMatcher, pid, self, epoch uint32) (processID, bool, error) {
	exe := dir + "/exe"
	var before, after unix.Stat_t
	if err := unix.Stat(exe, &before); err != nil {
		return processID{}, false, err
	}
	path, err := os.Readlink(exe)
	if err != nil || !matcher.permitsExe(dir, strings.TrimSuffix(path, " (deleted)"), pid, self) {
		return processID{}, false, err
	}
	raw, err := os.ReadFile(dir + "/stat")
	if err != nil {
		return processID{}, false, err
	}
	birth, err := startTicks(string(raw))
	if err != nil {
		return processID{}, false, err
	}
	if err := unix.Stat(exe, &after); err != nil {
		return processID{}, false, err
	}
	if before.Ino != after.Ino || before.Dev != after.Dev {
		return processID{}, false, nil
	}
	// Kernel dev_t uses a 12/20 split, unlike the userspace stat encoding.
	dev := unix.Major(after.Dev)<<20 | unix.Minor(after.Dev)
	return processID{Birth: birth, Inode: after.Ino, Device: dev, Epoch: epoch, PID: pid}, true, nil
}

// Only matching PIDs occupy the bounded kernel map. Refresh under one lock
// so a sweep using old rules cannot reinsert entries after a hot update.
func (s *linuxSession) refresh(m *linuxMatcher, epoch uint32) error {
	dirs, err := os.ReadDir("/proc")
	if err != nil {
		return err
	}
	next := make(map[processID]uint32)
	limited := false
	for _, d := range dirs {
		n, err := strconv.ParseUint(d.Name(), 10, 32)
		pid := uint32(n)
		if err != nil || pid == s.config.Self {
			continue
		}
		dir := "/proc/" + d.Name()
		var stat unix.Stat_t
		if err := unix.Stat(dir, &stat); err != nil || stat.Uid != s.config.UID {
			continue
		}
		id, ok, err := inspectProcess(dir, m, pid, s.config.Self, epoch)
		if err != nil {
			if errors.Is(err, fs.ErrNotExist) || errors.Is(err, unix.ESRCH) {
				continue
			}
			if errors.Is(err, fs.ErrPermission) {
				if !s.warnedProc {
					s.warnedProc = true
					s.cfg.warn(errors.New("inaccessible desktop executables bypass eBPF; check procfs and CAP_SYS_PTRACE"))
				}
				continue
			}
			return fmt.Errorf("inspect executable: %w", err)
		}
		if ok {
			// A namespace alias is only consulted for nested TGIDs. Normal
			// desktop processes keep distinct keys even within one clock tick.
			// Half of the 16K keys remain available for a staged rule change.
			if len(next)+2 > 8192 {
				limited = true
				break
			}
			next[id] = pid
			id.PID = 0
			next[id] = pid
		}
	}
	if limited && !s.warnedLimit {
		s.cfg.warn(errors.New("eBPF process table full; additional applications require a preselected executable"))
	}
	s.warnedLimit = limited
	files := s.executables
	rescan := epoch != s.config.Ready || !time.Now().Before(s.nextExecutableScan)
	if rescan {
		var truncated bool
		files, truncated = m.indexExecutables(epoch)
		if truncated && !s.warnedFiles {
			s.cfg.warn(errors.New("eBPF executable index full; remaining applications use process discovery"))
		}
		s.warnedFiles = truncated
		for id := range files {
			if _, found := s.executables[id]; !found {
				if err := s.obj.Executables.Put(id, uint32(1)); err != nil {
					return err
				}
			}
		}
	}
	for id, pid := range next {
		if s.ids[id] != pid {
			if err := s.obj.Owners.Put(id, pid); err != nil {
				return err
			}
		}
	}
	// Publish a complete epoch before reclaiming the previous one. A
	// failed staging pass never exposes a partially populated allowlist.
	if epoch != s.config.Ready {
		cfg := s.config
		cfg.Ready = epoch
		if err := s.obj.Config.Put(uint32(0), cfg); err != nil {
			return err
		}
		s.config.Ready = epoch
	}
	for id := range s.ids {
		if _, ok := next[id]; !ok {
			if err := s.obj.Owners.Delete(id); err != nil && !errors.Is(err, ebpf.ErrKeyNotExist) {
				return err
			}
		}
	}
	if rescan {
		for id := range s.executables {
			if _, ok := files[id]; !ok {
				if err := s.obj.Executables.Delete(id); err != nil && !errors.Is(err, ebpf.ErrKeyNotExist) {
					return err
				}
			}
		}
		s.nextExecutableScan = time.Now().Add(30 * time.Second)
		s.executables = files
	}
	s.ids = next
	return nil
}

func (s *linuxSession) monitor() {
	// Re-read /proc on a coarse cadence to catch execve without per-packet
	// userspace work. The kernel validates identity between scans.
	t := time.NewTicker(time.Second)
	defer t.Stop()
	var last uint64
	for {
		select {
		case <-s.ctx.Done():
			return
		case <-t.C:
			s.rules.Lock()
			err := s.refresh(s.matcher, s.config.Ready)
			s.rules.Unlock()
			if err != nil {
				s.fail(fmt.Errorf("eBPF process refresh: %w", err))
				return
			}
			s.udpMu.Lock()
			s.reapReleasedUDPLocked()
			s.udpMu.Unlock()
			s.failures.flush(s.cfg)
			var drops uint64
			if err := s.obj.Drops.Lookup(uint32(0), &drops); err != nil {
				s.fail(err)
				return
			}
			if drops != last {
				s.cfg.warn(fmt.Errorf("eBPF relay port or route allocation failed for %d requests", drops-last))
				last = drops
			}
		}
	}
}
