// Package macproxy implements macOS proxy ownership and recovery for both
// the ordinary user process and the privileged network service.
package macproxy

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"net"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strconv"
	"syscall"

	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy/proxyerr"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
)

// The native adapter projects only the proxy fields we change. Service UUIDs
// survive localized names, renames and changes to the current Network Location.
// Keep the journal and restore policy independent of the host for unit tests.
type macProxyConfig map[string]any

type macNetworkService struct {
	Enabled bool           `json:"enabled"`
	Proxy   macProxyConfig `json:"proxy"`
}

type macProxyChange struct {
	From macProxyConfig `json:"from"`
	To   macProxyConfig `json:"to"`
}

type macProxyRecord struct {
	RestorePending bool                      `json:"restorePending,omitempty"`
	Port           int                       `json:"port"`
	Bypass         []string                  `json:"bypass"`
	Before         map[string]macProxyConfig `json:"before"`
}

// Session keeps a single system proxy lease alive on its authenticated peer.
// The helper takes its own snapshot. No recovery data crosses the connection.
type Session interface {
	Refresh(port int, bypass []string) error
	Alive() bool
	Close() error
}

// Acquire returns (nil, nil) only if no compatible service is available
// before any change was requested. An ambiguous write must never be replayed.
type Acquire func(port int, bypass []string) (Session, error)

// Manager is serialized by its caller. A one-shot tool and the network
// service both write locally. Only a long-lived core can hold a session.
type Manager struct {
	session    Session
	dir        string // user-wide, or a private system directory in the helper
	legacyPath string
	owner      *os.File
	active     int
	services   func() (map[string]macNetworkService, error)
	apply      func(map[string]macProxyChange) error
	reachable  func(context.Context, int) bool
}

var macProtocols = []string{"HTTP", "HTTPS", "SOCKS"}

func TargetPort(target string) (int, error) {
	host, raw, err := net.SplitHostPort(target)
	port, e := strconv.Atoi(raw)
	if err != nil || e != nil || host != "127.0.0.1" || port < 1 || port > 65535 {
		return 0, errors.New("invalid local proxy target")
	}
	return port, nil
}

// Only allow the same property-list types we get from SystemConfiguration.
// A malformed backup must never be written to network preferences.
func (r *macProxyRecord) valid() bool {
	if r.Port < 1 || r.Port > 65535 || len(r.Before) == 0 {
		return false
	}
	for id, cfg := range r.Before {
		if id == "" || cfg == nil {
			return false
		}
		for key, value := range cfg {
			switch key {
			case "ExceptionsList":
				entries, ok := value.([]any)
				if !ok {
					return false
				}
				for _, entry := range entries {
					if _, ok := entry.(string); !ok {
						return false
					}
				}
			case "HTTPProxy", "HTTPSProxy", "SOCKSProxy":
				if _, ok := value.(string); !ok {
					return false
				}
			case "HTTPPort", "HTTPSPort", "SOCKSPort":
				port, ok := value.(float64)
				if !ok || port < 0 || port > 65535 || port != float64(int(port)) {
					return false
				}
			case "HTTPEnable", "HTTPSEnable", "SOCKSEnable", "ProxyAutoConfigEnable", "ProxyAutoDiscoveryEnable", "ExcludeSimpleHostnames":
				if value != true && value != false && value != 0.0 && value != 1.0 {
					return false
				}
			default:
				return false
			}
		}
	}
	return true
}

func (r *macProxyRecord) desired() macProxyConfig {
	// JSON numbers decode as float64, including the CFNumber flags and ports.
	cfg := macProxyConfig{"ProxyAutoConfigEnable": 0.0, "ProxyAutoDiscoveryEnable": 0.0, "ExcludeSimpleHostnames": 0.0}
	for _, p := range macProtocols {
		cfg[p+"Enable"] = 1.0
		cfg[p+"Proxy"] = "127.0.0.1"
		cfg[p+"Port"] = float64(r.Port)
	}
	var domains []any
	for _, entry := range r.Bypass {
		if entry == "<local>" {
			cfg["ExcludeSimpleHostnames"] = 1.0
		} else if entry != "" {
			domains = append(domains, entry)
		}
	}
	if len(domains) != 0 {
		cfg["ExceptionsList"] = domains
	}
	return cfg
}

func (cfg macProxyConfig) enabled(key string) bool {
	return cfg[key] == 1.0 || cfg[key] == true
}

func (cfg macProxyConfig) targets(proto string, port int) bool {
	return cfg[proto+"Proxy"] == "127.0.0.1" && cfg[proto+"Port"] == float64(port)
}

func (cfg macProxyConfig) check(port int) error {
	if cfg.enabled("ProxyAutoConfigEnable") || cfg.enabled("ProxyAutoDiscoveryEnable") {
		return proxyerr.Changed
	}
	var err error
	for _, p := range macProtocols {
		if !cfg.enabled(p + "Enable") {
			err = proxyerr.NotApplied
		} else if !cfg.targets(p, port) {
			return proxyerr.Changed
		}
	}
	return err
}

// Restore each protocol as a unit. A new endpoint, a changed bypass list or
// an explicitly disabled switch belongs to the user, even after a crash.
func (r *macProxyRecord) restore(before, live macProxyConfig) macProxyConfig {
	result := maps.Clone(live)
	restore := func(key string) {
		if value, ok := before[key]; ok {
			result[key] = value
		} else {
			delete(result, key)
		}
	}
	owned := 0
	for _, p := range macProtocols {
		if !live.targets(p, r.Port) || !live.enabled(p+"Enable") {
			continue
		}
		owned++
		for _, field := range []string{"Enable", "Proxy", "Port"} {
			restore(p + field)
		}
	}
	// PAC, discovery and exclusions are shared by the whole service.
	// One edited protocol does not relinquish the other protocols' claim
	// on unchanged shared fields. Leave a complete takeover untouched.
	if owned > 0 {
		expected := r.desired()
		if reflect.DeepEqual(live["ExceptionsList"], expected["ExceptionsList"]) {
			restore("ExceptionsList")
		}
		for _, key := range []string{"ExcludeSimpleHostnames", "ProxyAutoConfigEnable", "ProxyAutoDiscoveryEnable"} {
			// SystemConfiguration may represent these as CFBoolean or CFNumber.
			if live[key] == expected[key] || live[key] == expected.enabled(key) {
				restore(key)
			}
		}
	}
	return result
}

// Every core of the same user controls the same network preferences. Older
// builds stored the journal in the selected profile. Recover it in place.
func (m *Manager) SetDataDir(configDir, profile string) {
	if m.owner != nil {
		return // Never move a live session away from its locked journal.
	}
	m.dir, m.legacyPath = "", ""
	if filepath.IsAbs(configDir) {
		m.dir = filepath.Join(configDir, "HacBox")
	}
	if profile != "" && filepath.Clean(profile) != m.dir {
		m.legacyPath = filepath.Join(profile, "macos-proxy.json")
	}
}

func (m *Manager) recordPath() string {
	return filepath.Join(m.dir, "macos-proxy.json")
}

func (m *Manager) recoveryPath() string {
	path := m.recordPath()
	if m.active == 0 && m.legacyPath != "" {
		if _, err := os.Stat(path); os.IsNotExist(err) {
			return m.legacyPath
		}
	}
	return path
}

func readMacProxyRecord(path string) (macProxyRecord, error) {
	var record macProxyRecord
	raw, err := os.ReadFile(path)
	if err != nil {
		return record, err
	}
	if json.Unmarshal(raw, &record) != nil || !record.valid() {
		return record, errors.New("invalid macOS proxy recovery record")
	}
	return record, nil
}

func (r *macProxyRecord) save(path string) error {
	raw, err := json.Marshal(r)
	if err != nil {
		return err
	}
	return userfile.Replace(path, raw)
}

func (m *Manager) releaseOwner() {
	if m.owner != nil {
		_ = m.owner.Close()
		m.owner = nil
	}
}

func (m *Manager) ActivePort() int {
	if m.session != nil && !m.session.Alive() {
		// A terminated service recovers from its own private journal.
		_ = m.session.Close()
		m.session, m.active = nil, 0
		m.releaseOwner()
	}
	return m.active
}

// macMu serializes calls in this process. Hold the cross-process lock for
// the whole session, including any gap while a listener is being restarted.
// On a crash the OS releases it and the next core can recover the journal.
func (m *Manager) locked(fn func() error) error {
	if m.owner == nil {
		if m.dir == "" {
			return errors.New("missing macOS proxy configuration directory")
		}
		if err := os.MkdirAll(m.dir, 0700); err != nil {
			return err
		}
		lock, err := userfile.Lock(m.recordPath()+".lock", true)
		if errors.Is(err, syscall.EWOULDBLOCK) {
			return fmt.Errorf("another HacBox core owns the macOS system proxy: %w", proxyerr.Deferred)
		}
		if err != nil {
			return err
		}
		m.owner = lock
	}
	defer func() {
		if m.active == 0 {
			m.releaseOwner()
		}
	}()
	return fn()
}

func (m *Manager) Enable(ctx context.Context, port int, bypass []string) error {
	return m.EnableWithService(ctx, port, bypass, nil)
}

func (m *Manager) EnableWithService(ctx context.Context, port int, bypass []string, acquire Acquire) error {
	if os.Getenv("HACBOX_ISOLATED_DESKTOP") == "1" {
		return proxyerr.Isolated
	}
	return m.locked(func() error {
		// Finish interrupted operations before taking another snapshot. Never
		// replace the original settings with a second copy of our own proxy.
		if err := m.restoreLocked(ctx, m.active == 0, m.active); err != nil {
			return err
		}
		if acquire != nil {
			session, err := acquire(port, bypass)
			if err != nil {
				return err
			}
			if session != nil {
				m.session, m.active = session, port
				return nil
			}
		}
		services, err := m.services()
		if err != nil {
			return err
		}
		record := macProxyRecord{Port: port, Bypass: bypass, Before: make(map[string]macProxyConfig)}
		changes := make(map[string]macProxyChange)
		desired := record.desired()
		for id, service := range services {
			if !service.Enabled {
				continue
			}
			record.Before[id] = service.Proxy
			changes[id] = macProxyChange{From: service.Proxy, To: desired}
		}
		if len(changes) == 0 {
			return errors.New("no enabled macOS network services with proxy support")
		}
		if !record.valid() {
			return errors.New("unsupported macOS proxy configuration")
		}
		if err := record.save(m.recordPath()); err != nil {
			return fmt.Errorf("save original macOS proxies: %w", err)
		}
		if err := m.apply(changes); err != nil {
			if errors.Is(err, proxyerr.Changed) {
				// The locked comparison in stageChanges failed before commit.
				// A coincidentally matching endpoint belongs to the other writer.
				return errors.Join(err, os.Remove(m.recordPath()))
			}
			// Keep the owner lock and the listener if both Apply and rollback fail.
			// A successful restore clears active again.
			m.active = port
			return errors.Join(err, m.restoreLocked(ctx, false, port))
		}
		m.active = port
		return nil
	})
}

// A wake can leave the dynamic store empty while the saved network service
// preferences are intact. Republish only those preferences we still own.
// A user edit, location change or delayed request for an old port requires
// an explicit enable before HacBox may take control again.
func (m *Manager) Refresh(ctx context.Context, port int, bypass []string) error {
	if os.Getenv("HACBOX_ISOLATED_DESKTOP") == "1" {
		return proxyerr.Isolated
	}
	return m.locked(func() error {
		if m.session != nil {
			if err := ctx.Err(); err != nil {
				return err
			}
			if port != m.active {
				return proxyerr.Changed
			}
			return m.session.Refresh(port, bypass)
		}
		record, err := readMacProxyRecord(m.recordPath())
		if os.IsNotExist(err) {
			return proxyerr.Changed
		}
		if err != nil {
			return err
		}
		if record.RestorePending || record.Port != port || (len(bypass) != 0 && !slices.Equal(bypass, record.Bypass)) {
			return proxyerr.Changed
		}
		services, err := m.services()
		if err != nil {
			return err
		}
		desired := record.desired()
		changes := make(map[string]macProxyChange)
		for id, service := range services {
			if !service.Enabled {
				continue
			}
			live := service.Proxy
			if _, owned := record.Before[id]; !owned || live.check(port) != nil ||
				live.enabled("ExcludeSimpleHostnames") != desired.enabled("ExcludeSimpleHostnames") ||
				!reflect.DeepEqual(live["ExceptionsList"], desired["ExceptionsList"]) {
				return proxyerr.Changed
			}
			changes[id] = macProxyChange{From: live, To: live}
		}
		if len(changes) == 0 {
			return proxyerr.NotApplied
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		return m.apply(changes)
	})
}

func (m *Manager) Clear(ctx context.Context, staleOnly bool, targetPort int) error {
	// An isolated profile may contain a copied journal. Leave both it and
	// the host's network preferences untouched, including during startup.
	if os.Getenv("HACBOX_ISOLATED_DESKTOP") == "1" {
		return nil
	}
	if m.owner == nil && m.dir != "" {
		if _, err := os.Stat(m.recoveryPath()); os.IsNotExist(err) {
			return nil
		}
	}
	return m.locked(func() error { return m.restoreLocked(ctx, staleOnly, targetPort) })
}

func (m *Manager) restoreLocked(ctx context.Context, staleOnly bool, targetPort int) error {
	if m.session != nil {
		if targetPort != 0 && targetPort != m.active {
			return proxyerr.Changed
		}
		if staleOnly {
			return proxyerr.Deferred
		}
		err := m.session.Close()
		if err != nil && m.session.Alive() {
			return err
		}
		m.session, m.active = nil, 0
		return err
	}
	path := m.recoveryPath()
	record, err := readMacProxyRecord(path)
	if os.IsNotExist(err) {
		m.active = 0
		return nil
	}
	if err != nil {
		return err
	}
	if targetPort != 0 && targetPort != record.Port {
		return proxyerr.Changed
	}
	if staleOnly && m.reachable(ctx, record.Port) {
		return proxyerr.Deferred
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	services, err := m.services()
	if err != nil {
		return err
	}
	changes := make(map[string]macProxyChange)
	for id, before := range record.Before {
		service, exists := services[id]
		if !exists {
			continue // service was deleted
		}
		next := record.restore(before, service.Proxy)
		if !reflect.DeepEqual(next, service.Proxy) {
			changes[id] = macProxyChange{From: service.Proxy, To: next}
		}
	}
	// Commit changes the stored preferences before Apply publishes them.
	// Mark the restore first so a crash between those calls is retryable
	// even when the next read shows no remaining on-disk differences.
	if len(changes) > 0 && !record.RestorePending {
		record.RestorePending = true
		if err := record.save(path); err != nil {
			return fmt.Errorf("journal macOS proxy restoration: %w", err)
		}
	}
	if record.RestorePending {
		if err := m.apply(changes); err != nil {
			return err // leave the journal intact for the next recovery attempt
		}
	}
	m.active = 0
	return os.Remove(path)
}
