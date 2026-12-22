package agent

import (
	"encoding/json"
	"errors"
	"slices"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

var (
	ErrDenied       = errors.New("permission denied")
	ErrInvalid      = errors.New("invalid parameters")
	ErrConfig       = errors.New("candidate configuration rejected")
	ErrAmbiguous    = errors.New("ambiguous name, use an ID")
	ErrPortConflict = errors.New("mixed port conflicts with an enabled controller")
)

func AllowedSetting(key string) bool {
	switch key {
	case "mixedPort", "tunMtu", "urlTestConcurrency", "systemProxyEnabled", "tunEnabled", "winBridgeEnabled", "allowLan", "strictRoute", "sniffEnabled", "resolveDestination", "bypassLan", "bypassLanInCore", "enableDnsRouting", "enableFakeDns", "perAppEnabled", "policyGroupsEnabled", "ipv6Mode", "tunStack", "remoteDns", "directDns", "remoteDnsStrategy", "directDnsStrategy", "serverDomainStrategy":
		return true
	}
	return false
}

func PatchSettings(current model.AppSettings, patch map[string]json.RawMessage) (model.AppSettings, error) {
	if len(patch) == 0 {
		return current, ErrInvalid
	}
	for key, v := range patch {
		if !AllowedSetting(key) {
			return current, ErrDenied
		}
		if string(v) == "null" {
			return current, ErrConfig
		}
	}
	b, err := json.Marshal(patch)
	next := current
	if err != nil || json.Unmarshal(b, &next) != nil {
		return current, ErrConfig
	}
	if next.TunEnabled && next.WinBridgeEnabled {
		if patch["tunEnabled"] != nil && patch["winBridgeEnabled"] != nil {
			return current, ErrConfig
		}
		if patch["tunEnabled"] != nil {
			next.WinBridgeEnabled = false
		} else {
			next.TunEnabled = false
		}
	}
	if next.MixedPort < 1024 || next.MixedPort > 65535 || next.TunMtu < 1280 || next.TunMtu > 9000 || next.UrlTestConcurrency < 1 || next.UrlTestConcurrency > 64 {
		return current, ErrConfig
	}
	controller := next.ExternalController
	if (controller.Enabled && controller.Port == next.MixedPort) || (controller.Native.Enabled && controller.Native.Port == next.MixedPort) {
		return current, ErrPortConflict
	}
	if controller.Validate(next.MixedPort) != nil {
		return current, ErrConfig
	}
	if patch["ipv6Mode"] != nil && !slices.Contains([]string{"DISABLE", "ENABLE", "PREFER", "ONLY"}, next.Ipv6Mode) {
		return current, ErrConfig
	}
	if patch["tunStack"] != nil && !slices.Contains([]string{"system", "gvisor", "mixed"}, next.TunStack) {
		return current, ErrConfig
	}
	for k, v := range map[string]string{"remoteDnsStrategy": next.RemoteDnsStrategy, "directDnsStrategy": next.DirectDnsStrategy, "serverDomainStrategy": next.ServerDomainStrategy} {
		if patch[k] != nil && !slices.Contains([]string{"AUTO", "PREFER_IPV4", "PREFER_IPV6", "IPV4_ONLY", "IPV6_ONLY"}, v) {
			return current, ErrConfig
		}
	}
	return next, nil
}
