//go:build windows

package sysproxy

import (
	"context"
	"errors"
	"net"
	"strconv"
	"strings"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

var (
	getUserProxy = windows.NewLazySystemDLL("winhttp.dll").NewProc("WinHttpGetIEProxyConfigForCurrentUser")
	globalFree   = windows.NewLazySystemDLL("kernel32.dll").NewProc("GlobalFree")
)

type userProxyState struct {
	enabled bool
	server  string
	current string
	bypass  string
	pac     bool
	lan     lanProxy
}

// Check both the default LAN settings and the active connection. A VPN may
// select a different proxy even when the registry still points at HacBox.
func readUserProxy() (userProxyState, error) {
	var state userProxyState
	k, err := registry.OpenKey(registry.CURRENT_USER, internetSettingsPath, registry.QUERY_VALUE)
	if err != nil {
		return state, err
	}
	defer k.Close()
	enabled, _, err := k.GetIntegerValue("ProxyEnable")
	if err != nil && !errors.Is(err, registry.ErrNotExist) {
		return state, err
	}
	state.enabled = enabled != 0
	server, _, err := k.GetStringValue("ProxyServer")
	if err != nil && !errors.Is(err, registry.ErrNotExist) {
		return state, err
	}
	state.server = strings.TrimSpace(server)

	state.lan, err = readLANProxy()
	if err != nil {
		return state, err
	}

	var cfg struct {
		autoDetect         int32
		pac, proxy, bypass *uint16
	}
	ok, _, err := getUserProxy.Call(uintptr(unsafe.Pointer(&cfg)))
	if ok == 0 {
		return state, err
	}
	state.current = strings.TrimSpace(windows.UTF16PtrToString(cfg.proxy))
	state.bypass = windows.UTF16PtrToString(cfg.bypass)
	state.pac = windows.UTF16PtrToString(cfg.pac) != "" || state.lan.flags&proxyTypeAutoURL != 0
	for _, ptr := range []*uint16{cfg.pac, cfg.proxy, cfg.bypass} {
		if ptr != nil {
			globalFree.Call(uintptr(unsafe.Pointer(ptr)))
		}
	}
	return state, nil
}

func (s userProxyState) matches(target string) bool {
	return s.enabled && s.server == target && s.current == target && !s.pac
}

func (s userProxyState) changedOwner(target string) bool {
	// ProxyServer survives a manual disable. WPAD can coexist with a manual
	// endpoint, while an explicit PAC script controls routing itself.
	return s.pac || (s.enabled && s.server != "" && s.server != target) ||
		(s.lan.flags&proxyTypeProxy != 0 && s.lan.server != "" && s.lan.server != target) ||
		(s.current != "" && s.current != target)
}

// SyncUserProxy is only used in the interactive session. A wake can clear
// WinINet without changing the running core's settings or mixed port.
func SyncUserProxy(ctx context.Context, target string, bypass []string, clear bool) error {
	host, rawPort, err := net.SplitHostPort(target)
	port, portErr := strconv.Atoi(rawPort)
	if err != nil || host != "127.0.0.1" || portErr != nil || port < 1 || port > 65535 {
		return errors.New("invalid local proxy target")
	}
	if !clear {
		// A stale snapshot must not restore the proxy to a closed listener.
		dialer := net.Dialer{Timeout: time.Second}
		conn, err := dialer.DialContext(ctx, "tcp4", target)
		if err != nil {
			return errProxyUnavailable
		}
		conn.Close()
	}
	// Serialize the read and write with explicit changes from the stdio core.
	mu.Lock()
	defer mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	if clear {
		return clearLocked("", target)
	}
	state, err := readUserProxy()
	if err != nil {
		return err
	}
	if state.changedOwner(target) {
		return ErrProxyChanged
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	if state.matches(target) && state.bypass == strings.Join(bypass, ";") {
		notifyWinINet()
		return nil
	}
	flags := proxyTypeDirect | proxyTypeProxy | (state.lan.flags & proxyTypeAutoDetect)
	if err := setWinINetPerConnectionProxy(flags, target, strings.Join(bypass, ";")); err != nil {
		return err
	}
	activeServer = target
	state, err = readUserProxy()
	if err != nil {
		return err
	}
	if !state.matches(target) {
		return errProxyNotApplied
	}
	return nil
}
