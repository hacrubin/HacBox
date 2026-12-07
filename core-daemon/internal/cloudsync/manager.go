package cloudsync

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"runtime"
	"strings"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

func DeviceName() string {
	h, err := os.Hostname()
	if err != nil || strings.TrimSpace(h) == "" {
		return "HacBox-" + runtime.GOOS
	}
	return strings.TrimSpace(h)
}

// NewHTTPClient creates an HTTP client that optionally dials via sing-box's proxy outbound.
func NewHTTPClient(proxyDialer N.Dialer, timeout time.Duration) *http.Client {
	if timeout <= 0 {
		timeout = 25 * time.Second
	}
	tr := &http.Transport{
		Proxy:                 http.ProxyFromEnvironment,
		ForceAttemptHTTP2:     true,
		MaxIdleConns:          4,
		IdleConnTimeout:       30 * time.Second,
		TLSHandshakeTimeout:   12 * time.Second,
		ResponseHeaderTimeout: 20 * time.Second,
	}
	if proxyDialer != nil {
		tr.Proxy = nil
		tr.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
			return proxyDialer.DialContext(ctx, network, M.ParseSocksaddr(addr))
		}
	}
	return &http.Client{Transport: tr, Timeout: timeout}
}

func BuildPayload(
	settings model.AppSettings,
	groups []model.ProxyGroup,
	profiles []model.ProxyProfile,
	rules []model.RoutingRule,
	existingSnapshots map[string]json.RawMessage,
	policyGroups ...[]model.PolicyGroup,
) SyncPayload {
	var pgs []model.PolicyGroup
	if len(policyGroups) > 0 && len(policyGroups[0]) > 0 {
		pgs = append([]model.PolicyGroup(nil), policyGroups[0]...)
	}
	stripEmojis := settings.StripGroupEmojis
	snaps := make(map[string]json.RawMessage, len(existingSnapshots)+1)
	for k, v := range existingSnapshots {
		if len(v) > 0 {
			snaps[k] = v
		}
	}
	plat := runtime.GOOS
	deskSnap := DesktopPlatformSnapshot{
		PerAppEnabled:    settings.PerAppEnabled,
		PerAppBypassMode: settings.PerAppBypassMode,
		PerAppEntries:    append([]model.PerAppEntry(nil), settings.PerAppEntries...),
		TunAppBundles:    append([]string(nil), settings.TunAppBundles...),
	}
	if plat == "windows" {
		deskSnap.WinBridgeBundles = append([]string(nil), settings.WinBridgeBundles...)
		deskSnap.WinBridgeEntries = append([]model.PerAppEntry(nil), settings.WinBridgeEntries...)
	}
	if raw, err := json.Marshal(deskSnap); err == nil {
		snaps[plat] = raw
	}

	return SyncPayload{
		SchemaVersion: SchemaVersion,
		UpdatedAtMs:   model.NowMs(),
		DeviceName:    DeviceName(),
		Platform:      plat,
		Groups:        append([]model.ProxyGroup(nil), groups...),
		Profiles:      append([]model.ProxyProfile(nil), profiles...),
		Rules:         append([]model.RoutingRule(nil), rules...),
		PolicyGroups:  pgs,
		SharedSettings: SharedSettings{
			OutboundMode:         settings.OutboundMode,
			AllowLan:             settings.AllowLan,
			StrictRoute:          settings.StrictRoute,
			Ipv6Mode:             settings.Ipv6Mode,
			TunMtu:               settings.TunMtu,
			TunStack:             settings.TunStack,
			SniffEnabled:         settings.SniffEnabled,
			ResolveDestination:   settings.ResolveDestination,
			BypassLan:            settings.BypassLan,
			BypassLanInCore:      settings.BypassLanInCore,
			RuleSetSource:        settings.RuleSetSource,
			RemoteDns:            settings.RemoteDns,
			RemoteDnsStrategy:    settings.RemoteDnsStrategy,
			DirectDns:            settings.DirectDns,
			DirectDnsStrategy:    settings.DirectDnsStrategy,
			ServerDomainStrategy: settings.ServerDomainStrategy,
			EnableDnsRouting:     settings.EnableDnsRouting,
			EnableFakeDns:        settings.EnableFakeDns,
			UrlTestUrl:           settings.UrlTestUrl,
			UrlTestConcurrency:   settings.UrlTestConcurrency,
			ThemeMode:            settings.ThemeMode,
			PureBlackDark:        settings.PureBlackDark,
			SeedColorIndex:       settings.SeedColorIndex,
			Language:             settings.Language,
			ProxySortMode:        settings.ProxySortMode,
			PolicyGroupsEnabled:  settings.PolicyGroupsEnabled,
			StripGroupEmojis:     &stripEmojis,
			OverrideJson:         settings.OverrideJson,
		},
		PlatformSnapshots: snaps,
	}
}

// MergePayloadIntoSettings applies portable shared settings and the current OS's platform snapshot
// while keeping machine-local transport modes, ports, startup prefs, and sync credentials untouched.
func MergePayloadIntoSettings(local model.AppSettings, payload *SyncPayload) model.AppSettings {
	merged := local
	s := payload.SharedSettings
	if s.OutboundMode != "" {
		merged.OutboundMode = s.OutboundMode
	}
	merged.AllowLan = s.AllowLan
	merged.StrictRoute = s.StrictRoute
	if s.Ipv6Mode != "" {
		merged.Ipv6Mode = s.Ipv6Mode
	}
	if s.TunMtu >= 1280 && s.TunMtu <= 9000 {
		merged.TunMtu = s.TunMtu
	}
	if s.TunStack != "" {
		merged.TunStack = s.TunStack
	}
	merged.SniffEnabled = s.SniffEnabled
	merged.ResolveDestination = s.ResolveDestination
	merged.BypassLan = s.BypassLan
	merged.BypassLanInCore = s.BypassLanInCore
	if s.RuleSetSource != "" {
		merged.RuleSetSource = s.RuleSetSource
	}
	if s.RemoteDns != "" {
		merged.RemoteDns = s.RemoteDns
	}
	if s.RemoteDnsStrategy != "" {
		merged.RemoteDnsStrategy = s.RemoteDnsStrategy
	}
	if s.DirectDns != "" {
		merged.DirectDns = s.DirectDns
	}
	if s.DirectDnsStrategy != "" {
		merged.DirectDnsStrategy = s.DirectDnsStrategy
	}
	if s.ServerDomainStrategy != "" {
		merged.ServerDomainStrategy = s.ServerDomainStrategy
	}
	merged.EnableDnsRouting = s.EnableDnsRouting
	merged.EnableFakeDns = s.EnableFakeDns
	if s.UrlTestUrl != "" {
		merged.UrlTestUrl = s.UrlTestUrl
	}
	if s.UrlTestConcurrency > 0 {
		merged.UrlTestConcurrency = s.UrlTestConcurrency
	}
	if s.ThemeMode != "" {
		merged.ThemeMode = s.ThemeMode
	}
	merged.PureBlackDark = s.PureBlackDark
	merged.SeedColorIndex = s.SeedColorIndex
	if s.Language != "" {
		merged.Language = s.Language
	}
	if s.ProxySortMode != "" {
		merged.ProxySortMode = s.ProxySortMode
	}
	if len(payload.PolicyGroups) > 0 || s.PolicyGroupsEnabled {
		merged.PolicyGroupsEnabled = s.PolicyGroupsEnabled
	}
	if s.StripGroupEmojis != nil {
		merged.StripGroupEmojis = *s.StripGroupEmojis
	}
	if s.OverrideJson != "" {
		merged.OverrideJson = s.OverrideJson
	}

	// Restore per-app lists only if snapshot matches current OS
	if raw, ok := payload.PlatformSnapshots[runtime.GOOS]; ok && len(raw) > 0 {
		var ds DesktopPlatformSnapshot
		if err := json.Unmarshal(raw, &ds); err == nil {
			merged.PerAppEnabled = ds.PerAppEnabled
			merged.PerAppBypassMode = ds.PerAppBypassMode
			if ds.PerAppEntries != nil {
				merged.PerAppEntries = ds.PerAppEntries
			}
			if ds.TunAppBundles != nil {
				merged.TunAppBundles = ds.TunAppBundles
			}
			if runtime.GOOS == "windows" {
				if ds.WinBridgeBundles != nil {
					merged.WinBridgeBundles = ds.WinBridgeBundles
				}
				if ds.WinBridgeEntries != nil {
					merged.WinBridgeEntries = ds.WinBridgeEntries
				}
			}
		}
	}

	merged.SyncLastAtMs = model.NowMs()
	merged.SyncLastDevice = payload.DeviceName
	return merged
}

// DownloadRaw fetches the raw envelope bytes from WebDAV.
func DownloadRaw(
	ctx context.Context,
	settings *model.AppSettings,
	proxyDialer N.Dialer,
) ([]byte, error) {
	if strings.TrimSpace(settings.WebdavUrl) == "" {
		return nil, fmt.Errorf("configure a WebDAV server first")
	}
	cfg := WebDAVConfig{
		BaseURL:  settings.WebdavUrl,
		Username: settings.WebdavUsername,
		Password: settings.WebdavPassword,
		FileName: settings.SyncFileName,
	}
	directClient := NewHTTPClient(nil, 20*time.Second)
	raw, err := WebDAVDownload(ctx, directClient, cfg)
	if err != nil && !errors.Is(err, ErrRemoteNotFound) && proxyDialer != nil {
		proxyClient := NewHTTPClient(proxyDialer, 25*time.Second)
		if raw2, err2 := WebDAVDownload(ctx, proxyClient, cfg); err2 == nil || errors.Is(err2, ErrRemoteNotFound) {
			return raw2, err2
		}
	}
	return raw, err
}

func UploadRaw(
	ctx context.Context,
	settings *model.AppSettings,
	proxyDialer N.Dialer,
	data []byte,
) error {
	if strings.TrimSpace(settings.WebdavUrl) == "" {
		return fmt.Errorf("configure a WebDAV server first")
	}
	cfg := WebDAVConfig{
		BaseURL:  settings.WebdavUrl,
		Username: settings.WebdavUsername,
		Password: settings.WebdavPassword,
		FileName: settings.SyncFileName,
	}
	directClient := NewHTTPClient(nil, 25*time.Second)
	err := WebDAVUpload(ctx, directClient, cfg, data)
	if err != nil && proxyDialer != nil {
		proxyClient := NewHTTPClient(proxyDialer, 25*time.Second)
		if err2 := WebDAVUpload(ctx, proxyClient, cfg, data); err2 == nil {
			return nil
		}
	}
	return err
}

func TestProvider(
	ctx context.Context,
	settings *model.AppSettings,
	proxyDialer N.Dialer,
) (string, error) {
	if strings.TrimSpace(settings.WebdavUrl) == "" {
		return "", fmt.Errorf("configure a WebDAV server first")
	}
	cfg := WebDAVConfig{
		BaseURL:  settings.WebdavUrl,
		Username: settings.WebdavUsername,
		Password: settings.WebdavPassword,
		FileName: settings.SyncFileName,
	}
	directClient := NewHTTPClient(nil, 15*time.Second)
	err := WebDAVTest(ctx, directClient, cfg)
	if err != nil && proxyDialer != nil {
		proxyClient := NewHTTPClient(proxyDialer, 20*time.Second)
		if err2 := WebDAVTest(ctx, proxyClient, cfg); err2 == nil {
			return "WebDAV OK (via proxy)", nil
		}
	}
	if err != nil {
		return "", err
	}
	return "WebDAV OK", nil
}
