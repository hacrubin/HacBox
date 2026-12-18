//go:build windows

package rpc

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"
	"unsafe"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy"
	"golang.org/x/sys/windows"
)

// In core-only mode there is no Electron process to consume networkResumed.
// Give Windows time to settle the network profile before restoring a listener.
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

// The desktop takes over as soon as it authenticates. Register cancellation
// under clientsMu so an attachment cannot race the detached-client check.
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

	// No control-plane lock is held during the TCP probe, WinINet or process wait.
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
		}
		s.opMu.Unlock()
	}
	return err
}

// A detached service has no Electron shutdown hook. Use a separate, bounded
// cleanup after canceling the wake worker and before the service exits.
func (s *Server) clearDetachedProxyOnShutdown() {
	if s.manageSysProxyInCore() || s.store == nil {
		return
	}
	s.opMu.Lock()
	ctx, cancel, target, _ := s.beginBackgroundProxyLocked(true)
	s.opMu.Unlock()
	if ctx == nil {
		return
	}
	defer cancel()
	if err := s.syncUserProxy(ctx, target, nil, true); err != nil {
		s.logDiagnostic(3, "[sysproxy] service shutdown cleanup failed: "+err.Error())
	}
}

func (s *Server) syncUserProxy(ctx context.Context, target string, extra []string, clear bool) error {
	if s.manageSysProxyInCore() {
		return s.sysProxyOps().syncUser(ctx, target, sysproxy.MergeBypassDomains(extra), clear)
	}

	// WinINet belongs to the desktop session. Use only the account recorded
	// at service installation and never inherit handles from Session 0.
	token, err := proxySessionToken(s.userSID)
	if err != nil {
		return err
	}
	defer token.Close()
	args := []string{s.execPath, "--sync-sysproxy", target}
	if clear {
		args = append(args, "--clear-sysproxy")
	} else if len(extra) > 0 {
		args = append(args, "--sysproxy-bypass", strings.Join(extra, ";"))
	}
	return runProxyHelper(ctx, token, args)
}

func runProxyHelper(ctx context.Context, token windows.Token, args []string) error {
	exe, err := windows.UTF16PtrFromString(args[0])
	if err != nil {
		return err
	}
	line, err := windows.UTF16PtrFromString(windows.ComposeCommandLine(args))
	if err != nil {
		return err
	}
	var env *uint16
	if err := windows.CreateEnvironmentBlock(&env, token, false); err != nil {
		return fmt.Errorf("create user environment: %w", err)
	}
	defer windows.DestroyEnvironmentBlock(env)
	if err := ctx.Err(); err != nil {
		return err
	}
	var si windows.StartupInfo
	si.Cb = uint32(unsafe.Sizeof(si))
	si.Desktop = windows.StringToUTF16Ptr(`winsta0\default`)
	var proc windows.ProcessInformation
	flags := uint32(windows.CREATE_NO_WINDOW | windows.CREATE_UNICODE_ENVIRONMENT)
	if err := windows.CreateProcessAsUser(token, exe, line, nil, nil, false, flags, env, nil, &si, &proc); err != nil {
		return fmt.Errorf("start desktop proxy helper: %w", err)
	}
	windows.CloseHandle(proc.Thread)
	defer windows.CloseHandle(proc.Process)
	return waitProxyHelper(ctx, proc.Process)
}

func waitProxyHelper(ctx context.Context, process windows.Handle) error {
	for {
		if err := ctx.Err(); err != nil {
			_ = windows.TerminateProcess(process, 1)
			return err
		}
		status, err := windows.WaitForSingleObject(process, 50)
		if err != nil {
			return fmt.Errorf("wait for proxy helper: %w", err)
		}
		if status == windows.WAIT_OBJECT_0 {
			break
		}
	}
	var code uint32
	if err := windows.GetExitCodeProcess(process, &code); err != nil {
		return fmt.Errorf("read proxy helper exit code: %w", err)
	}
	return sysproxy.HelperError(code)
}

func proxySessionToken(ownerSID string) (windows.Token, error) {
	if ownerSID == "" {
		return 0, errors.New("service has no desktop account")
	}
	var sessions *windows.WTS_SESSION_INFO
	var count uint32
	if err := windows.WTSEnumerateSessions(0, 0, 1, &sessions, &count); err != nil {
		return 0, err
	}
	defer windows.WTSFreeMemory(uintptr(unsafe.Pointer(sessions)))
	var queryErr error
	for _, session := range unsafe.Slice(sessions, count) {
		if session.State != windows.WTSActive || session.SessionID == 0 {
			continue
		}
		var token windows.Token
		if err := windows.WTSQueryUserToken(session.SessionID, &token); err != nil {
			queryErr = fmt.Errorf("query desktop token: %w", err)
			continue
		}
		user, err := token.GetTokenUser()
		if err != nil {
			queryErr = fmt.Errorf("read desktop token owner: %w", err)
		} else if user.User.Sid.String() == ownerSID {
			return token, nil
		}
		token.Close()
	}
	if queryErr != nil {
		return 0, queryErr
	}
	return 0, errors.New("desktop account is not active")
}
