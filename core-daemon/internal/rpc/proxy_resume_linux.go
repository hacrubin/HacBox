//go:build linux

package rpc

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
)

// In core-only mode there is no desktop process to consume networkResumed.
// Give Linux networking a brief settle window before checking/restoring proxy.
func (s *Server) restoreBackgroundProxy(gen, epoch uint64, clear bool) {
	delay := 2500 * time.Millisecond
	if clear {
		delay = 0
	}
	for _, wait := range []time.Duration{delay, time.Second, 3 * time.Second} {
		select {
		case <-s.stopCh:
			return
		case <-time.After(wait):
		}
		err := s.syncBackgroundProxy(gen, epoch, clear, s.syncUserProxy)
		if err == nil || errors.Is(err, sysproxy.ErrProxyChanged) || errors.Is(err, context.Canceled) {
			return
		}
		s.logDiagnostic(3, "[sysproxy] background wake check failed: "+err.Error())
	}
}

func (s *Server) beginBackgroundProxyLocked(clear bool) (context.Context, context.CancelFunc, string, []string) {
	settings := s.store.Settings()
	if !s.activeSysProxy || !settings.SystemProxyEnabled || !settings.AutoLightweight || settings.LightweightMode != "CORE" {
		return nil, nil, "", nil
	}
	target := fmt.Sprintf("127.0.0.1:%d", settings.MixedPort)
	var extra []string
	if !clear {
		extra = s.effectiveSysProxyBypassExtras(settings)
	}
	s.clientsMu.Lock()
	defer s.clientsMu.Unlock()
	for client := range s.clients {
		if client.authed {
			return nil, nil, "", nil
		}
	}
	if s.proxyCancel != nil {
		s.proxyCancel()
	}
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	s.proxyCancel = cancel
	return ctx, cancel, target, extra
}

type proxySyncFunc func(context.Context, string, []string, bool) error

func (s *Server) syncBackgroundProxy(gen, epoch uint64, clear bool, syncProxy proxySyncFunc) error {
	s.opMu.Lock()
	select {
	case <-s.stopCh:
		s.opMu.Unlock()
		return context.Canceled
	default:
	}
	expected := model.StateRunning
	if clear {
		expected = model.StateStopped
	}
	if s.state != expected || s.deviceSuspended || s.runtimeGen != gen || s.powerEpoch != epoch ||
		(clear && (s.wantRunningAfterRecovery || s.pendingResume.active)) {
		s.opMu.Unlock()
		return nil
	}
	ctx, cancel, target, extra := s.beginBackgroundProxyLocked(clear)
	s.opMu.Unlock()
	if ctx == nil {
		return nil
	}
	defer cancel()

	go func() {
		select {
		case <-s.stopCh:
			cancel()
		case <-ctx.Done():
		}
	}()
	err := syncProxy(ctx, target, extra, clear)
	if clear && err == nil {
		s.opMu.Lock()
		if ctx.Err() == nil && s.runtimeGen == gen && s.powerEpoch == epoch && s.state == model.StateStopped {
			s.activeSysProxy = false
			s.activeSysProxyTarget = ""
		}
		s.opMu.Unlock()
	}
	return err
}

func (s *Server) beginShutdownProxyCleanupLocked() (context.Context, context.CancelFunc, string) {
	if !s.activeSysProxy {
		return nil, nil, ""
	}
	target := strings.TrimSpace(s.activeSysProxyTarget)
	if target == "" {
		settings := s.store.Settings()
		if !settings.SystemProxyEnabled || settings.MixedPort <= 0 {
			return nil, nil, ""
		}
		target = fmt.Sprintf("127.0.0.1:%d", settings.MixedPort)
	}
	s.clientsMu.Lock()
	if s.proxyCancel != nil {
		s.proxyCancel()
	}
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	s.proxyCancel = cancel
	s.clientsMu.Unlock()
	return ctx, cancel, target
}

// Service shutdown cleans up any Linux desktop proxy owned by this core instance
// so system shutdown/restart or systemctl stop never leaves dead local proxy settings.
func (s *Server) clearDetachedProxyOnShutdown() {
	if s.manageSysProxyInCore() || s.store == nil {
		return
	}
	s.opMu.Lock()
	ctx, cancel, target := s.beginShutdownProxyCleanupLocked()
	s.opMu.Unlock()
	if ctx == nil {
		return
	}
	defer cancel()
	if err := s.syncUserProxy(ctx, target, nil, true); err != nil {
		s.logDiagnostic(3, "[sysproxy] service shutdown cleanup failed: "+err.Error())
		return
	}
	s.opMu.Lock()
	if s.activeSysProxyTarget == "" || s.activeSysProxyTarget == target {
		s.activeSysProxy = false
		s.activeSysProxyTarget = ""
	}
	s.opMu.Unlock()
}

func (s *Server) syncUserProxy(ctx context.Context, target string, extra []string, clear bool) error {
	if s.manageSysProxyInCore() {
		return s.sysProxyOps().syncUser(ctx, target, sysproxy.MergeBypassDomains(extra), clear)
	}
	if os.Geteuid() != 0 {
		return errors.New("root privileges required to spawn user-session proxy helper from service")
	}
	uid, gid, ok := userfile.ParseOwnerSpec(s.userSID)
	if !ok {
		uid, gid, ok = userfile.ResolveTargetOwner(s.dataDir)
	}
	if !ok || uid <= 0 {
		return errors.New("service has no desktop user UID")
	}
	if gid < 0 {
		gid = uid
	}
	if strings.TrimSpace(s.execPath) == "" {
		return errors.New("core executable path unavailable for proxy helper")
	}

	args := []string{"--sync-sysproxy", target}
	if clear {
		args = append(args, "--clear-sysproxy")
	} else if len(extra) > 0 {
		args = append(args, "--sysproxy-bypass", strings.Join(extra, ";"))
	}
	if strings.TrimSpace(s.dataDir) != "" {
		args = append(args, "--data-dir", s.dataDir)
	}

	cmd := exec.CommandContext(ctx, s.execPath, args...)
	cmd.Env = buildLinuxDesktopUserEnv(uid)
	cmd.SysProcAttr = &syscall.SysProcAttr{
		Credential: &syscall.Credential{
			Uid: uint32(uid),
			Gid: uint32(gid),
		},
	}
	err := cmd.Run()
	if err == nil {
		return nil
	}
	var exitErr *exec.ExitError
	if errors.As(err, &exitErr) && exitErr.ExitCode() > 0 {
		return sysproxy.HelperError(uint32(exitErr.ExitCode()))
	}
	return err
}

func buildLinuxDesktopUserEnv(uid int) []string {
	envMap := map[string]string{
		"PATH": "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
	}
	if usr, err := user.LookupId(strconv.Itoa(uid)); err == nil {
		if usr.Username != "" {
			envMap["USER"] = usr.Username
			envMap["LOGNAME"] = usr.Username
		}
		if usr.HomeDir != "" {
			envMap["HOME"] = usr.HomeDir
			envMap["XDG_CONFIG_HOME"] = filepath.Join(usr.HomeDir, ".config")
		}
	}
	runtimeDir := fmt.Sprintf("/run/user/%d", uid)
	if st, err := os.Stat(runtimeDir); err == nil && st.IsDir() {
		envMap["XDG_RUNTIME_DIR"] = runtimeDir
		busPath := filepath.Join(runtimeDir, "bus")
		if _, err := os.Stat(busPath); err == nil {
			envMap["DBUS_SESSION_BUS_ADDRESS"] = "unix:path=" + busPath
		}
	}

	// Best-effort discovery of active desktop session env vars (XDG_CURRENT_DESKTOP,
	// KDE_FULL_SESSION, DBUS_SESSION_BUS_ADDRESS) from processes owned by uid.
	wantedKeys := map[string]bool{
		"XDG_CURRENT_DESKTOP":      true,
		"XDG_SESSION_DESKTOP":      true,
		"KDE_FULL_SESSION":         true,
		"DBUS_SESSION_BUS_ADDRESS": true,
		"XDG_CONFIG_HOME":          true,
		"DISPLAY":                  true,
		"WAYLAND_DISPLAY":          true,
	}
	if entries, err := os.ReadDir("/proc"); err == nil {
		foundDesktop := false
		for _, entry := range entries {
			if !entry.IsDir() {
				continue
			}
			if _, err := strconv.Atoi(entry.Name()); err != nil {
				continue
			}
			info, err := entry.Info()
			if err != nil {
				continue
			}
			st, ok := info.Sys().(*syscall.Stat_t)
			if !ok || int(st.Uid) != uid {
				continue
			}
			raw, err := os.ReadFile(filepath.Join("/proc", entry.Name(), "environ"))
			if err != nil || len(raw) == 0 {
				continue
			}
			hasDesktop := false
			for _, kv := range bytes.Split(raw, []byte{0}) {
				k, v, ok := strings.Cut(string(kv), "=")
				if !ok || !wantedKeys[k] || strings.TrimSpace(v) == "" {
					continue
				}
				if k == "XDG_CURRENT_DESKTOP" || k == "KDE_FULL_SESSION" {
					hasDesktop = true
				}
				if _, exists := envMap[k]; !exists || hasDesktop {
					envMap[k] = v
				}
			}
			if hasDesktop {
				foundDesktop = true
				break
			}
		}
		_ = foundDesktop
	}

	out := make([]string, 0, len(envMap))
	for k, v := range envMap {
		out = append(out, k+"="+v)
	}
	return out
}
