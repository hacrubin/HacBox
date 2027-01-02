//go:build darwin

package sysproxy

import (
	"context"
	"errors"
	"os"
	"sync"

	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy/macproxy"
)

var (
	macMu    sync.Mutex
	macProxy = macproxy.New("")
)

func SetDataDir(dir string) {
	macMu.Lock()
	defer macMu.Unlock()
	configDir, _ := os.UserConfigDir()
	macProxy.SetDataDir(configDir, dir)
}

func Enable(host string, port int, bypass []string, _ string) error {
	// The one-shot --set-sysproxy command cannot hold a daemon lease.
	return enableMacProxy(host, port, bypass, nil)
}

func enableMacProxy(host string, port int, bypass []string, acquire macproxy.Acquire) error {
	if (host != "" && host != "127.0.0.1") || port < 1 || port > 65535 {
		return errors.New("invalid local proxy target")
	}
	if len(bypass) == 0 {
		bypass = DefaultBypassDomains
	}
	macMu.Lock()
	defer macMu.Unlock()
	return macProxy.EnableWithService(context.Background(), port, bypass, acquire)
}

func Disable(_ string) error {
	macMu.Lock()
	defer macMu.Unlock()
	port := macProxy.ActivePort()
	if port == 0 {
		return nil // an idle core must not clear a background core's proxy
	}
	return macProxy.Clear(context.Background(), false, port)
}

func IsActive() bool {
	macMu.Lock()
	defer macMu.Unlock()
	return macProxy.ActivePort() != 0
}

func Clear(_ string) error {
	macMu.Lock()
	defer macMu.Unlock()
	return macProxy.Clear(context.Background(), false, 0)
}

func RecoverStaleProxy(ctx context.Context, _ string, _ bool) error {
	macMu.Lock()
	defer macMu.Unlock()
	return macProxy.Clear(ctx, true, 0)
}

func CheckUserProxy(ctx context.Context, target string) error {
	port, err := macproxy.TargetPort(target)
	if err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	return macproxy.Check(port)
}

func SyncUserProxy(ctx context.Context, target string, bypass []string, clear bool) error {
	if os.Getenv("HACBOX_ISOLATED_DESKTOP") == "1" {
		if clear {
			return nil
		}
		return ErrMacProxyIsolated
	}
	port, err := macproxy.TargetPort(target)
	if err != nil {
		return err
	}
	macMu.Lock()
	defer macMu.Unlock()
	if clear {
		return macProxy.Clear(ctx, false, port)
	}
	if !macproxy.ListenerReachable(ctx, port) {
		return errProxyUnavailable
	}
	if err := CheckUserProxy(ctx, target); err == nil || errors.Is(err, ErrProxyChanged) {
		return err
	} else if !errors.Is(err, errProxyNotApplied) {
		return err
	}
	return macProxy.Refresh(ctx, port, bypass)
}
