//go:build linux

package sysproxy

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/sys/unix"
)

const (
	ownershipFileName    = "sysproxy-ownership.json"
	sysProxyLockFileName = "sysproxy.lock"
	recoveryDesktopName  = "hacbox-proxy-recovery.desktop"
)

// OwnershipRecord persists per-user Linux desktop proxy ownership across crashes,
// forced termination, power loss, port switches, and fresh application restarts.
type OwnershipRecord struct {
	Backend         string            `json:"backend,omitempty"`
	Target          string            `json:"target"`
	PendingTarget   string            `json:"pendingTarget,omitempty"`
	Bypass          []string          `json:"bypass,omitempty"`
	DataDir         string            `json:"dataDir,omitempty"`
	HasSnapshot     bool              `json:"hasSnapshot,omitempty"`
	PrevKDE         map[string]string `json:"prevKDE,omitempty"`
	PrevMode        string            `json:"prevMode,omitempty"`
	PrevHTTPHost    string            `json:"prevHttpHost,omitempty"`
	PrevHTTPPort    int               `json:"prevHttpPort,omitempty"`
	PrevHTTPSHost   string            `json:"prevHttpsHost,omitempty"`
	PrevHTTPSPort   int               `json:"prevHttpsPort,omitempty"`
	PrevSOCKSHost   string            `json:"prevSocksHost,omitempty"`
	PrevSOCKSPort   int               `json:"prevSocksPort,omitempty"`
	PrevIgnoreHosts []string          `json:"prevIgnoreHosts,omitempty"`
	PrevAutoConfig  string            `json:"prevAutoConfig,omitempty"`
	UpdatedAtUnixMs int64             `json:"updatedAtUnixMs"`
}

func (r *OwnershipRecord) ownsEndpoint(addr string) bool {
	if r == nil || addr == "" {
		return false
	}
	return r.Target == addr || (r.PendingTarget != "" && r.PendingTarget == addr)
}

type ownershipDriver struct {
	loadRecord     func() (*OwnershipRecord, error)
	saveRecord     func(rec *OwnershipRecord) error
	deleteRecord   func() error
	setRecovery    func(exe, dataDir string) error
	deleteRecovery func() error
	executablePath func() (string, error)
	readState      func(ctx context.Context) (linuxProxyState, error)
	applyState     func(ctx context.Context, state linuxProxyState) error
	probeLiveCore  func(ctx context.Context, dataDir string) (active bool, reachable bool)
	probePortOpen  func(ctx context.Context, target string) bool
	lockCrossProc  func(ctx context.Context) (func(), error)
	nowUnixMs      func() int64
}

var (
	dataDirMu              sync.RWMutex
	configuredDir          string
	activeOwnDriver        = defaultOwnershipDriver()
	lastProbeRunningTarget string
)

func defaultOwnershipDriver() ownershipDriver {
	return ownershipDriver{
		loadRecord:     loadOwnershipRecordFile,
		saveRecord:     saveOwnershipRecordFile,
		deleteRecord:   deleteOwnershipRecordFile,
		setRecovery:    writeAutostartRecoveryDesktop,
		deleteRecovery: removeAutostartRecoveryDesktop,
		executablePath: os.Executable,
		readState: func(ctx context.Context) (linuxProxyState, error) {
			b, err := detectLinuxProxyBackend(ctx)
			if err != nil {
				return linuxProxyState{}, err
			}
			return b.Read(ctx)
		},
		applyState: func(ctx context.Context, state linuxProxyState) error {
			b, err := detectLinuxProxyBackend(ctx)
			if err != nil {
				return err
			}
			return b.Apply(ctx, state)
		},
		probeLiveCore: probeLiveCoreStatus,
		probePortOpen: probeLoopbackPortOpen,
		lockCrossProc: acquireSysProxyFlock,
		nowUnixMs: func() int64 {
			return time.Now().UnixMilli()
		},
	}
}

func SetDataDir(dir string) {
	dataDirMu.Lock()
	configuredDir = strings.TrimSpace(dir)
	dataDirMu.Unlock()
}

func defaultUserDataDir() string {
	cfgDir, err := os.UserConfigDir()
	if err == nil && cfgDir != "" {
		return filepath.Join(cfgDir, "HacBox")
	}
	home, _ := os.UserHomeDir()
	if home != "" {
		return filepath.Join(home, ".hacbox")
	}
	return ""
}

func currentDataDir() string {
	dataDirMu.RLock()
	dir := configuredDir
	dataDirMu.RUnlock()
	if dir != "" {
		return dir
	}
	return defaultUserDataDir()
}

func ownershipRecordPath() string {
	dir := currentDataDir()
	if dir == "" {
		return ""
	}
	return filepath.Join(dir, ownershipFileName)
}

func writeAtomicPrivateFile(path string, raw []byte) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	f, err := os.CreateTemp(dir, "."+filepath.Base(path)+"-*")
	if err != nil {
		return err
	}
	if _, err = f.Write(raw); err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err == nil {
		err = os.Rename(f.Name(), path)
	}
	if err != nil {
		_ = os.Remove(f.Name())
	}
	return err
}

func loadOwnershipRecordFile() (*OwnershipRecord, error) {
	path := ownershipRecordPath()
	if path == "" {
		return nil, nil
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, nil
		}
		return nil, err
	}
	if len(strings.TrimSpace(string(raw))) == 0 {
		return nil, nil
	}
	var rec OwnershipRecord
	if err := json.Unmarshal(raw, &rec); err != nil {
		_ = deleteOwnershipRecordFile()
		return nil, nil
	}
	if rec.Target == "" && rec.PendingTarget == "" {
		return nil, nil
	}
	return &rec, nil
}

func saveOwnershipRecordFile(rec *OwnershipRecord) error {
	path := ownershipRecordPath()
	if path == "" {
		return errors.New("data directory unavailable for proxy ownership record")
	}
	raw, err := json.MarshalIndent(rec, "", "  ")
	if err != nil {
		return err
	}
	return writeAtomicPrivateFile(path, raw)
}

func deleteOwnershipRecordFile() error {
	path := ownershipRecordPath()
	if path == "" {
		return nil
	}
	if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return nil
}

func autostartRecoveryPath() string {
	cfgDir := strings.TrimSpace(os.Getenv("XDG_CONFIG_HOME"))
	if cfgDir == "" {
		home, err := os.UserHomeDir()
		if err != nil || home == "" {
			return ""
		}
		cfgDir = filepath.Join(home, ".config")
	}
	return filepath.Join(cfgDir, "autostart", recoveryDesktopName)
}

func quoteDesktopExecArg(arg string) string {
	replacer := strings.NewReplacer(
		`\`, `\\`,
		`"`, `\"`,
		`$`, `\$`,
		"`", "\\`",
		`%`, `%%`,
	)
	return `"` + replacer.Replace(arg) + `"`
}

func writeAutostartRecoveryDesktop(exe, dataDir string) error {
	// Skip writing user autostart desktop entry when running as root without desktop ownership.
	if os.Geteuid() == 0 {
		return nil
	}
	// Ephemeral AppImage mount paths vanish across reboots; skip creating a dead path.
	if strings.HasPrefix(exe, "/tmp/.mount_") {
		return nil
	}
	path := autostartRecoveryPath()
	if path == "" || strings.TrimSpace(exe) == "" {
		return nil
	}
	execLine := fmt.Sprintf("%s --recover-sysproxy --from-runonce", quoteDesktopExecArg(exe))
	if strings.TrimSpace(dataDir) != "" {
		execLine += " --data-dir " + quoteDesktopExecArg(dataDir)
	}
	content := strings.Join([]string{
		"[Desktop Entry]",
		"Type=Application",
		"Name=HacBox Proxy Recovery",
		"Comment=Cleans up stale HacBox system proxy after an unclean shutdown",
		"Exec=" + execLine,
		"NoDisplay=true",
		"Terminal=false",
		"X-GNOME-Autostart-enabled=true",
		"",
	}, "\n")
	return writeAtomicPrivateFile(path, []byte(content))
}

func removeAutostartRecoveryDesktop() error {
	path := autostartRecoveryPath()
	if path == "" {
		return nil
	}
	if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return nil
}

func acquireSysProxyFlock(ctx context.Context) (func(), error) {
	dir := currentDataDir()
	if dir == "" {
		dir = os.TempDir()
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, fmt.Errorf("prepare sysproxy lock dir: %w", err)
	}
	lockPath := filepath.Join(dir, sysProxyLockFileName)
	f, err := os.OpenFile(lockPath, os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return nil, fmt.Errorf("open sysproxy lock: %w", err)
	}
	deadline := time.Now().Add(4 * time.Second)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	for {
		err := unix.Flock(int(f.Fd()), unix.LOCK_EX|unix.LOCK_NB)
		if err == nil {
			return func() {
				_ = unix.Flock(int(f.Fd()), unix.LOCK_UN)
				_ = f.Close()
			}, nil
		}
		if !errors.Is(err, unix.EWOULDBLOCK) && !errors.Is(err, unix.EAGAIN) {
			_ = f.Close()
			return nil, fmt.Errorf("acquire sysproxy flock: %w", err)
		}
		if time.Now().After(deadline) {
			_ = f.Close()
			return nil, errors.New("timed out waiting for sysproxy lock")
		}
		select {
		case <-ctx.Done():
			_ = f.Close()
			return nil, ctx.Err()
		case <-time.After(25 * time.Millisecond):
		}
	}
}

func buildOwnershipRecord(
	existing *OwnershipRecord,
	prior linuxProxyState,
	target string,
	bypass []string,
	dataDir string,
	nowMs int64,
	allowInheritWhenDisabled bool,
) *OwnershipRecord {
	rec := &OwnershipRecord{
		Backend:         prior.Backend,
		Target:          target,
		Bypass:          append([]string(nil), bypass...),
		DataDir:         strings.TrimSpace(dataDir),
		UpdatedAtUnixMs: nowMs,
	}
	priorEndpoint := prior.primaryEndpoint()
	continuousActive := existing != nil && prior.Mode == "manual" && priorEndpoint != "" && existing.ownsEndpoint(priorEndpoint)
	continuousDisabled := existing != nil && existing.Target != "" && allowInheritWhenDisabled && prior.Mode == "none"
	if (continuousActive || continuousDisabled) && existing.Backend == prior.Backend {
		rec.HasSnapshot = existing.HasSnapshot
		rec.PrevKDE = existing.PrevKDE
		rec.PrevMode = existing.PrevMode
		rec.PrevHTTPHost = existing.PrevHTTPHost
		rec.PrevHTTPPort = existing.PrevHTTPPort
		rec.PrevHTTPSHost = existing.PrevHTTPSHost
		rec.PrevHTTPSPort = existing.PrevHTTPSPort
		rec.PrevSOCKSHost = existing.PrevSOCKSHost
		rec.PrevSOCKSPort = existing.PrevSOCKSPort
		rec.PrevIgnoreHosts = append([]string(nil), existing.PrevIgnoreHosts...)
		rec.PrevAutoConfig = existing.PrevAutoConfig
		if rec.DataDir == "" {
			rec.DataDir = existing.DataDir
		}
		// Keep active endpoint as Target and stage new target as PendingTarget until applied.
		if continuousActive && priorEndpoint != target {
			rec.Target = priorEndpoint
			rec.PendingTarget = target
		}
		return rec
	}

	rec.PrevMode = prior.Mode
	// Disabled and PAC desktops retain manual fields. Capture them before
	// replacing them, but never restore our own orphaned live endpoint.
	if priorEndpoint != target {
		rec.HasSnapshot = true
		rec.PrevKDE = prior.KDE
		rec.PrevHTTPHost = prior.HTTPHost
		rec.PrevHTTPPort = prior.HTTPPort
		rec.PrevHTTPSHost = prior.HTTPSHost
		rec.PrevHTTPSPort = prior.HTTPSPort
		rec.PrevSOCKSHost = prior.SOCKSHost
		rec.PrevSOCKSPort = prior.SOCKSPort
		rec.PrevIgnoreHosts = append([]string(nil), prior.IgnoreHosts...)
	}
	if prior.Mode == "auto" {
		rec.PrevAutoConfig = prior.AutoConfigURL
	}
	return rec
}

func prepareOwnershipWriteAheadLocked(
	prior linuxProxyState,
	target string,
	bypass []string,
	allowInheritWhenDisabled bool,
) (commit func(), rollback func(), err error) {
	existing, err := activeOwnDriver.loadRecord()
	if err != nil {
		return nil, nil, fmt.Errorf("read proxy ownership record: %w", err)
	}
	dataDir := currentDataDir()
	rec := buildOwnershipRecord(
		existing,
		prior,
		target,
		bypass,
		dataDir,
		activeOwnDriver.nowUnixMs(),
		allowInheritWhenDisabled,
	)
	if err := activeOwnDriver.saveRecord(rec); err != nil {
		return nil, nil, fmt.Errorf("persist proxy ownership record: %w", err)
	}
	if activeOwnDriver.setRecovery != nil {
		if exe, eErr := activeOwnDriver.executablePath(); eErr == nil && exe != "" {
			_ = activeOwnDriver.setRecovery(exe, rec.DataDir)
		}
	}
	commit = func() {
		if rec.PendingTarget == "" {
			return
		}
		finalized := *rec
		finalized.Target = target
		finalized.PendingTarget = ""
		finalized.UpdatedAtUnixMs = activeOwnDriver.nowUnixMs()
		_ = activeOwnDriver.saveRecord(&finalized)
	}
	rollback = func() {
		if existing != nil {
			_ = activeOwnDriver.saveRecord(existing)
			return
		}
		_ = activeOwnDriver.deleteRecord()
		if activeOwnDriver.deleteRecovery != nil {
			_ = activeOwnDriver.deleteRecovery()
		}
	}
	return commit, rollback, nil
}

func clearOwnershipIfMatchesLocked(owner string, rec *OwnershipRecord, live linuxProxyState) {
	if owner != "" && rec != nil {
		if !rec.ownsEndpoint(owner) {
			return
		}
		liveEndpoint := live.primaryEndpoint()
		if live.Mode == "manual" && liveEndpoint != "" && liveEndpoint != owner && rec.ownsEndpoint(liveEndpoint) {
			remaining := *rec
			remaining.Target = liveEndpoint
			remaining.PendingTarget = ""
			remaining.UpdatedAtUnixMs = activeOwnDriver.nowUnixMs()
			_ = activeOwnDriver.saveRecord(&remaining)
			return
		}
	}
	_ = activeOwnDriver.deleteRecord()
	if activeOwnDriver.deleteRecovery != nil {
		_ = activeOwnDriver.deleteRecovery()
	}
}

// Restore each protocol as a pair. A user can change just the SOCKS
// endpoint or exception list without taking over the primary HTTP proxy.
func (r *OwnershipRecord) restoreSnapshot(live linuxProxyState) linuxProxyState {
	s := linuxProxyState{
		Backend: live.Backend, Mode: r.PrevMode, restoreManual: true,
		HTTPHost: r.PrevHTTPHost, HTTPPort: r.PrevHTTPPort,
		HTTPSHost: r.PrevHTTPSHost, HTTPSPort: r.PrevHTTPSPort,
		SOCKSHost: r.PrevSOCKSHost, SOCKSPort: r.PrevSOCKSPort,
		IgnoreHosts: r.PrevIgnoreHosts, AutoConfigURL: live.AutoConfigURL,
		KDE: maps.Clone(r.PrevKDE),
	}
	keep := func(key string) {
		if value, ok := live.KDE[key]; ok {
			if s.KDE == nil {
				s.KDE = make(map[string]string)
			}
			s.KDE[key] = value
		} else {
			delete(s.KDE, key)
		}
	}
	if !r.ownsEndpoint(net.JoinHostPort(live.HTTPHost, strconv.Itoa(live.HTTPPort))) {
		s.HTTPHost, s.HTTPPort = live.HTTPHost, live.HTTPPort
		keep("httpProxy")
	}
	if !r.ownsEndpoint(net.JoinHostPort(live.HTTPSHost, strconv.Itoa(live.HTTPSPort))) {
		s.HTTPSHost, s.HTTPSPort = live.HTTPSHost, live.HTTPSPort
		keep("httpsProxy")
	}
	if !r.ownsEndpoint(net.JoinHostPort(live.SOCKSHost, strconv.Itoa(live.SOCKSPort))) {
		s.SOCKSHost, s.SOCKSPort = live.SOCKSHost, live.SOCKSPort
		keep("socksProxy")
	}
	if !stringSlicesEqualCI(live.IgnoreHosts, r.Bypass) {
		s.IgnoreHosts = live.IgnoreHosts
		keep("NoProxyFor")
	}
	if live.KDE["ReversedException"] != "false" {
		keep("ReversedException")
	}
	return s
}

func restoreOrClearProxyLocked(ctx context.Context, owner string) error {
	live, err := activeOwnDriver.readState(ctx)
	if err != nil {
		return err
	}
	rec, err := activeOwnDriver.loadRecord()
	if err != nil {
		return fmt.Errorf("read proxy ownership record during clear: %w", err)
	}

	if owner != "" {
		hasPersistedProof := rec.ownsEndpoint(owner)
		hasInProcessProof := activeServer != "" && activeServer == owner
		if !hasPersistedProof && !hasInProcessProof {
			return nil
		}
	}

	liveEndpoint := live.primaryEndpoint()
	if live.Mode != "manual" || (owner != "" && liveEndpoint != owner) {
		clearOwnershipIfMatchesLocked(owner, rec, live)
		return nil
	}

	recMatches := rec.ownsEndpoint(liveEndpoint) && (rec.Backend == "" || rec.Backend == live.Backend)
	if rec != nil && !recMatches {
		clearOwnershipIfMatchesLocked(owner, rec, live)
		return nil
	}
	var restored linuxProxyState
	restored.Backend = live.Backend
	switch {
	case recMatches && rec.HasSnapshot:
		restored = rec.restoreSnapshot(live)
	case recMatches && rec.PrevMode == "manual" && rec.PrevHTTPHost != "" && rec.PrevHTTPPort > 0 &&
		net.JoinHostPort(rec.PrevHTTPHost, strconv.Itoa(rec.PrevHTTPPort)) != liveEndpoint:
		restored.Mode = "manual"
		restored.HTTPHost = rec.PrevHTTPHost
		restored.HTTPPort = rec.PrevHTTPPort
		restored.HTTPSHost = rec.PrevHTTPSHost
		restored.HTTPSPort = rec.PrevHTTPSPort
		restored.SOCKSHost = rec.PrevSOCKSHost
		restored.SOCKSPort = rec.PrevSOCKSPort
		restored.IgnoreHosts = append([]string(nil), rec.PrevIgnoreHosts...)
	case recMatches && rec.PrevMode == "auto":
		restored.Mode = "auto"
		restored.AutoConfigURL = rec.PrevAutoConfig
	default:
		restored.Mode = "none"
	}

	if err := activeOwnDriver.applyState(ctx, restored); err != nil {
		return err
	}
	_ = activeOwnDriver.deleteRecord()
	if activeOwnDriver.deleteRecovery != nil {
		_ = activeOwnDriver.deleteRecovery()
	}
	return nil
}

func isValidLoopbackTarget(target string) bool {
	host, rawPort, err := net.SplitHostPort(strings.TrimSpace(target))
	if err != nil || host != "127.0.0.1" {
		return false
	}
	port, err := strconv.Atoi(rawPort)
	return err == nil && port >= 1 && port <= 65535
}

func probeLoopbackPortOpen(ctx context.Context, target string) bool {
	if !isValidLoopbackTarget(target) {
		return false
	}
	dialCtx, cancel := context.WithTimeout(ctx, 300*time.Millisecond)
	defer cancel()
	conn, err := (&net.Dialer{Timeout: 300 * time.Millisecond}).DialContext(dialCtx, "tcp4", target)
	if err != nil {
		return false
	}
	_ = conn.Close()
	return true
}

func probeLiveCoreStatus(ctx context.Context, dataDir string) (active bool, reachable bool) {
	if strings.TrimSpace(dataDir) == "" {
		return false, false
	}
	for _, name := range []string{"service-endpoint.json", "background-endpoint.json"} {
		epPath := filepath.Join(dataDir, name)
		raw, err := os.ReadFile(epPath)
		if err != nil {
			continue
		}
		var ep struct {
			Addr       string `json:"addr"`
			SocketPath string `json:"socketPath"`
			Token      string `json:"token"`
		}
		if err := json.Unmarshal(raw, &ep); err != nil || ep.Token == "" {
			continue
		}
		var epDeferred, epReachable bool
		if strings.TrimSpace(ep.SocketPath) != "" {
			epDeferred, epReachable = queryCoreProbeStatus(ctx, "unix", strings.TrimSpace(ep.SocketPath), ep.Token)
		}
		if !epReachable && isValidLoopbackTarget(ep.Addr) {
			epDeferred, epReachable = queryCoreProbeStatus(ctx, "tcp4", ep.Addr, ep.Token)
		}
		if epDeferred {
			return true, true
		}
		if epReachable {
			reachable = true
		}
	}
	return false, reachable
}

func queryCoreProbeStatus(ctx context.Context, network, addr, token string) (active bool, reachable bool) {
	dialCtx, cancel := context.WithTimeout(ctx, 400*time.Millisecond)
	defer cancel()
	conn, err := (&net.Dialer{Timeout: 400 * time.Millisecond}).DialContext(dialCtx, network, addr)
	if err != nil {
		return false, false
	}
	defer conn.Close()
	deadline := time.Now().Add(400 * time.Millisecond)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	_ = conn.SetDeadline(deadline)

	reqRaw, err := json.Marshal(map[string]any{
		"jsonrpc": "2.0",
		"id":      1,
		"method":  "core/probeStatus",
		"params":  map[string]string{"token": token},
	})
	if err != nil {
		return false, false
	}
	if _, err := conn.Write(append(reqRaw, '\n')); err != nil {
		return false, false
	}
	line, err := bufio.NewReader(conn).ReadBytes('\n')
	if err != nil {
		return false, false
	}
	var resp struct {
		Result *struct {
			State              string `json:"state"`
			SystemProxyEnabled bool   `json:"systemProxyEnabled"`
			SystemProxyActive  bool   `json:"systemProxyActive"`
			SystemProxyTarget  string `json:"systemProxyTarget"`
			SystemProxyWaiting bool   `json:"systemProxyWaiting"`
			OpInProgress       bool   `json:"opInProgress"`
		} `json:"result"`
		Error *struct {
			Code int `json:"code"`
		} `json:"error"`
	}
	if err := json.Unmarshal(line, &resp); err != nil || resp.Error != nil || resp.Result == nil {
		return false, false
	}
	st := strings.ToUpper(strings.TrimSpace(resp.Result.State))
	if st == "STARTING" || resp.Result.SystemProxyWaiting || resp.Result.OpInProgress {
		return true, true
	}
	if st == "RUNNING" && resp.Result.SystemProxyEnabled && resp.Result.SystemProxyActive {
		if target := strings.TrimSpace(resp.Result.SystemProxyTarget); target != "" {
			lastProbeRunningTarget = target
		}
	}
	return false, true
}

// RecoverStaleProxy cleans up a persisted HacBox Linux desktop system proxy
// after an unclean shutdown, power loss, crash, or interrupted port switch.
func RecoverStaleProxy(ctx context.Context, dataDir string, _ bool) error {
	if ctx == nil {
		ctx = context.Background()
	}
	if strings.TrimSpace(dataDir) != "" {
		SetDataDir(dataDir)
	}
	unlock, err := activeOwnDriver.lockCrossProc(ctx)
	if err != nil {
		return err
	}
	defer unlock()

	mu.Lock()
	defer mu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}

	rec, err := activeOwnDriver.loadRecord()
	if err != nil {
		return fmt.Errorf("read proxy ownership record during recovery: %w", err)
	}
	if rec == nil {
		if activeOwnDriver.deleteRecovery != nil {
			_ = activeOwnDriver.deleteRecovery()
		}
		return nil
	}

	live, err := activeOwnDriver.readState(ctx)
	if err != nil {
		return err
	}
	liveEndpoint := live.primaryEndpoint()
	if live.Mode != "manual" || liveEndpoint == "" || !rec.ownsEndpoint(liveEndpoint) {
		_ = activeOwnDriver.deleteRecord()
		if activeOwnDriver.deleteRecovery != nil {
			_ = activeOwnDriver.deleteRecovery()
		}
		writeManagedProxyEnvFile(currentDataDir(), "", nil)
		return nil
	}

	probeDir := strings.TrimSpace(dataDir)
	if probeDir == "" {
		probeDir = strings.TrimSpace(rec.DataDir)
	}
	if probeDir == "" {
		probeDir = defaultUserDataDir()
	}

	lastProbeRunningTarget = ""
	coreTransitional, _ := activeOwnDriver.probeLiveCore(ctx, probeDir)
	if coreTransitional {
		return ErrProxyRecoveryDeferred
	}
	if activeOwnDriver.probePortOpen(ctx, liveEndpoint) {
		return nil
	}
	if lastProbeRunningTarget != "" && lastProbeRunningTarget == liveEndpoint {
		return ErrProxyRecoveryDeferred
	}
	if err := ctx.Err(); err != nil {
		return err
	}

	// Re-read DE state after network probes (TOCTOU check) so we never clobber a
	// third-party proxy or newly activated PAC configured while probing.
	latest, err := activeOwnDriver.readState(ctx)
	if err != nil {
		return err
	}
	if latest.Mode != "manual" || latest.primaryEndpoint() != liveEndpoint {
		if !rec.ownsEndpoint(latest.primaryEndpoint()) {
			_ = activeOwnDriver.deleteRecord()
			if activeOwnDriver.deleteRecovery != nil {
				_ = activeOwnDriver.deleteRecovery()
			}
		}
		return nil
	}
	if err := restoreOrClearProxyLocked(ctx, liveEndpoint); err != nil {
		return err
	}
	if activeServer == liveEndpoint {
		activeServer = ""
	}
	writeManagedProxyEnvFile(currentDataDir(), "", nil)
	return nil
}
