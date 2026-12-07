//go:build windows

package sysproxy

import (
	"fmt"
	"runtime"
	"strings"
	"sync"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows/registry"
)

const (
	internetSettingsPath = `Software\Microsoft\Windows\CurrentVersion\Internet Settings`

	internetOptionRefresh             = 37
	internetOptionSettingsChanged     = 39
	internetOptionPerConnectionOption = 75

	internetPerConnectionFlags       = 1
	internetPerConnectionProxyServer = 2
	internetPerConnectionProxyBypass = 3

	proxyTypeDirect = 0x00000001
	proxyTypeProxy  = 0x00000002
)

// Win32 INTERNET_PER_CONNECTION_OPTIONW (16 bytes on amd64/arm64, value offset 8).
type internetPerConnectionOption struct {
	dwOption uint32
	value    uintptr
}

// Win32 INTERNET_PER_CONNECTION_OPTION_LISTW (32 bytes on amd64/arm64).
type internetPerConnectionOptionList struct {
	dwSize        uint32
	pszConnection *uint16
	dwOptionCount uint32
	dwOptionError uint32
	pOptions      *internetPerConnectionOption
}

var (
	wininetDLL          = syscall.NewLazyDLL("wininet.dll")
	procInternetSetOptW = wininetDLL.NewProc("InternetSetOptionW")

	mu     sync.Mutex
	active bool
)

// Enable configures Windows per-user WinINet proxy using INTERNET_OPTION_PER_CONNECTION_OPTION.
// Unlike raw registry writes, WinINet atomically updates ProxyEnable, ProxyServer, ProxyOverride,
// clears stale PAC flags, rebuilds Connections\DefaultConnectionSettings, and broadcasts
// WM_SETTINGCHANGE to Chrome, Edge, Electron, and Windows Settings in the calling user session.
func Enable(host string, port int, bypass []string, userSID string) error {
	mu.Lock()
	defer mu.Unlock()

	if host == "" {
		host = "127.0.0.1"
	}
	if len(bypass) == 0 {
		bypass = DefaultBypassDomains
	}
	serverStr := fmt.Sprintf("%s:%d", host, port)
	overrideStr := strings.Join(bypass, ";")

	if strings.TrimSpace(userSID) == "" {
		if err := setWinINetPerConnectionProxy(true, serverStr, overrideStr); err != nil {
			return err
		}
		active = true
		return nil
	}

	// Fallback path when explicitly targeting a remote user SID via registry
	k, err := registry.OpenKey(registry.USERS, strings.TrimSpace(userSID)+`\`+internetSettingsPath, registry.QUERY_VALUE|registry.SET_VALUE)
	if err != nil {
		return fmt.Errorf("open internet settings registry: %w", err)
	}
	defer k.Close()

	if err := k.SetDWordValue("ProxyEnable", 1); err != nil {
		return err
	}
	if err := k.SetStringValue("ProxyServer", serverStr); err != nil {
		return err
	}
	if err := k.SetStringValue("ProxyOverride", overrideStr); err != nil {
		return err
	}
	notifyWinINet()
	active = true
	return nil
}

func Disable(userSID string) error {
	mu.Lock()
	defer mu.Unlock()

	if strings.TrimSpace(userSID) == "" {
		if err := setWinINetPerConnectionProxy(false, "", ""); err != nil {
			active = false
			return err
		}
		active = false
		return nil
	}

	k, err := registry.OpenKey(registry.USERS, strings.TrimSpace(userSID)+`\`+internetSettingsPath, registry.QUERY_VALUE|registry.SET_VALUE)
	if err != nil {
		active = false
		return err
	}
	defer k.Close()
	_ = k.SetDWordValue("ProxyEnable", 0)
	notifyWinINet()
	active = false
	return nil
}

func IsActive() bool {
	mu.Lock()
	defer mu.Unlock()
	return active
}

func setWinINetPerConnectionProxy(enable bool, serverStr, overrideStr string) error {
	var options []internetPerConnectionOption
	var serverUTF16, bypassUTF16 *uint16

	if enable {
		var err error
		serverUTF16, err = syscall.UTF16PtrFromString(serverStr)
		if err != nil {
			return err
		}
		bypassUTF16, err = syscall.UTF16PtrFromString(overrideStr)
		if err != nil {
			return err
		}
		options = []internetPerConnectionOption{
			{dwOption: internetPerConnectionFlags, value: uintptr(proxyTypeDirect | proxyTypeProxy)},
			{dwOption: internetPerConnectionProxyServer, value: uintptr(unsafe.Pointer(serverUTF16))},
			{dwOption: internetPerConnectionProxyBypass, value: uintptr(unsafe.Pointer(bypassUTF16))},
		}
	} else {
		options = []internetPerConnectionOption{
			{dwOption: internetPerConnectionFlags, value: uintptr(proxyTypeDirect)},
		}
	}

	list := internetPerConnectionOptionList{
		dwSize:        uint32(unsafe.Sizeof(internetPerConnectionOptionList{})),
		pszConnection: nil, // Default LAN connection
		dwOptionCount: uint32(len(options)),
		dwOptionError: 0,
		pOptions:      &options[0],
	}

	ret, _, callErr := procInternetSetOptW.Call(
		0,
		internetOptionPerConnectionOption,
		uintptr(unsafe.Pointer(&list)),
		uintptr(list.dwSize),
	)
	runtime.KeepAlive(serverUTF16)
	runtime.KeepAlive(bypassUTF16)
	runtime.KeepAlive(options)
	runtime.KeepAlive(&list)

	if ret == 0 {
		return fmt.Errorf("InternetSetOptionW(PER_CONNECTION_OPTION) failed (err=%v, optErr=%d)", callErr, list.dwOptionError)
	}
	notifyWinINet()
	return nil
}

func notifyWinINet() {
	_, _, _ = procInternetSetOptW.Call(0, internetOptionSettingsChanged, 0, 0)
	_, _, _ = procInternetSetOptW.Call(0, internetOptionRefresh, 0, 0)
}
