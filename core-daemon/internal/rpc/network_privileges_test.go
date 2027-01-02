package rpc

import (
	"strings"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestMacOSNetworkAuthorization(t *testing.T) {
	yes := true
	tun := model.AppSettings{TunEnabled: true}
	bridge := model.AppSettings{WinBridgeEnabled: true}
	approved := model.PrivilegeStatus{TunSupported: true, TunReady: true, WinBridgeSupported: &yes, WinBridgeAvailable: true}
	for _, tc := range []struct {
		name string
		st   model.AppSettings
		priv model.PrivilegeStatus
		want string
	}{
		{"local", model.AppSettings{}, model.PrivilegeStatus{}, ""},
		{"system", model.AppSettings{SystemProxyEnabled: true}, model.PrivilegeStatus{}, ""},
		{"root-alone", tun, model.PrivilegeStatus{IsElevated: true, TunReady: true}, "unavailable"},
		{"no-extension", bridge, model.PrivilegeStatus{WinBridgeAvailable: true}, "unavailable"},
		{"pending-tun", tun, model.PrivilegeStatus{TunSupported: true}, "approve"},
		{"only-tun", tun, model.PrivilegeStatus{TunSupported: true, TunReady: true}, ""},
		{"only-bridge", bridge, model.PrivilegeStatus{WinBridgeSupported: &yes, WinBridgeAvailable: true}, "unavailable"},
		{"conflict", model.AppSettings{TunEnabled: true, WinBridgeEnabled: true}, approved, "mutually exclusive"},
		{"tun-with-system", model.AppSettings{TunEnabled: true, SystemProxyEnabled: true}, approved, ""},
		{"bridge-with-system", model.AppSettings{WinBridgeEnabled: true, SystemProxyEnabled: true}, approved, "unavailable"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			err := macOSNetworkModeError(tc.st, tc.priv)
			if (err == nil) != (tc.want == "") || err != nil && !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("error = %v, want %q", err, tc.want)
			}
		})
	}
}
