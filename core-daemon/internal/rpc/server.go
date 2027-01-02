package rpc

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"maps"
	"net"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"slices"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/agent"
	"github.com/hacrubin/hacbox/core-daemon/internal/appbundle"
	"github.com/hacrubin/hacbox/core-daemon/internal/appscan"
	"github.com/hacrubin/hacbox/core-daemon/internal/cloudsync"
	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/elevate"
	"github.com/hacrubin/hacbox/core-daemon/internal/engine"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/parser"
	"github.com/hacrubin/hacbox/core-daemon/internal/store"
	"github.com/hacrubin/hacbox/core-daemon/internal/sysproxy"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
	"github.com/hacrubin/hacbox/core-daemon/internal/winbridge"
	"github.com/hacrubin/hacbox/core-shared/controller"
	"github.com/hacrubin/hacbox/core-shared/override"
	"github.com/hacrubin/hacbox/core-shared/subscription"
	"github.com/hacrubin/hacbox/core-shared/topology"
	N "github.com/sagernet/sing/common/network"
)

type Request struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      any             `json:"id,omitempty"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params,omitempty"`
	Token   string          `json:"token,omitempty"`
}

type Response struct {
	JSONRPC string    `json:"jsonrpc"`
	ID      any       `json:"id,omitempty"`
	Result  any       `json:"result,omitempty"`
	Error   *RPCError `json:"error,omitempty"`
}

type Notification struct {
	JSONRPC string `json:"jsonrpc"`
	Method  string `json:"method"`
	Params  any    `json:"params,omitempty"`
}

type RPCError struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
}

const (
	clientNotifyQueueCap   = 64
	clientWriteTimeout     = 2 * time.Second
	statusFlushGraceWindow = 5 * time.Millisecond
)

type sysProxyDriver struct {
	isActive func() bool
	enable   func(host string, port int, bypass []string, userSID string) error
	disable  func(userSID string) error
	syncUser func(ctx context.Context, target string, bypass []string, clear bool) error
}

var defaultSysProxyDriver = sysProxyDriver{
	isActive: sysproxy.IsActive,
	enable:   sysproxy.EnableForCore,
	disable:  sysproxy.Disable,
	syncUser: sysproxy.SyncUserProxy,
}

type outboundFrame struct {
	raw      []byte
	critical bool
	flushed  chan struct{}
}

type clientConn struct {
	isAgent bool
	// Only the original stdio owner may hand off the core. An installed
	// system service never exposes these lifecycle operations.
	prepareBackground func() error
	cancelBackground  func()
	exitBackground    func()

	mu        sync.Mutex
	writer    io.Writer
	closer    io.Closer
	broken    bool
	authed    bool
	logStream atomic.Bool
	muted     atomic.Bool

	stalled   atomic.Bool
	queueMu   sync.Mutex
	queue     []outboundFrame
	notifySig chan struct{}
	closedCh  chan struct{}
	closed    bool
	drainerOn sync.Once
	closeOnce sync.Once
}

func (c *clientConn) writeRaw(raw []byte, notification bool) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.broken {
		return io.ErrClosedPipe
	}
	if c.writer == nil || (notification && c.muted.Load()) {
		return nil
	}
	if conn, ok := c.closer.(net.Conn); ok {
		_ = conn.SetWriteDeadline(time.Now().Add(clientWriteTimeout))
		defer func() { _ = conn.SetWriteDeadline(time.Time{}) }()
	}
	n, err := c.writer.Write(raw)
	if err == nil && n != len(raw) {
		err = io.ErrShortWrite
	}
	if err != nil {
		// Any failed or partial write permanently desynchronizes a line-delimited JSON stream;
		// fail closed, sever the transport, and terminate async draining before releasing c.mu.
		c.broken = true
		c.stalled.Store(true)
		if c.closer != nil {
			_ = c.closer.Close()
		}
		c.closeAsync()
		return err
	}
	return nil
}

func (c *clientConn) send(v any) error {
	raw, err := json.Marshal(v)
	if err != nil {
		return err
	}
	raw = append(raw, '\n')
	return c.writeRaw(raw, false)
}

func (c *clientConn) closeAsync() {
	c.closeOnce.Do(func() {
		c.queueMu.Lock()
		c.closed = true
		for i := range c.queue {
			if c.queue[i].flushed != nil {
				close(c.queue[i].flushed)
			}
		}
		c.queue = nil
		ch := c.closedCh
		c.queueMu.Unlock()
		if ch != nil {
			close(ch)
		}
	})
}

func (c *clientConn) enqueueNotification(raw []byte, critical bool, serverStop <-chan struct{}, wantFlush bool) <-chan struct{} {
	if c.writer == nil || c.muted.Load() {
		return nil
	}
	c.queueMu.Lock()
	if c.closed {
		c.queueMu.Unlock()
		return nil
	}
	if c.notifySig == nil {
		c.notifySig = make(chan struct{}, 1)
	}
	if c.closedCh == nil {
		c.closedCh = make(chan struct{})
	}
	if len(c.queue) >= clientNotifyQueueCap {
		if !critical {
			c.queueMu.Unlock()
			return nil
		}
		// Evict the oldest non-critical frame first; fall back to oldest critical frame so latest status wins.
		evictIdx := 0
		for i := range c.queue {
			if !c.queue[i].critical {
				evictIdx = i
				break
			}
		}
		if c.queue[evictIdx].flushed != nil {
			close(c.queue[evictIdx].flushed)
		}
		copy(c.queue[evictIdx:], c.queue[evictIdx+1:])
		c.queue[len(c.queue)-1] = outboundFrame{}
		c.queue = c.queue[:len(c.queue)-1]
	}
	var flushed chan struct{}
	if wantFlush && !c.stalled.Load() {
		flushed = make(chan struct{})
	}
	c.queue = append(c.queue, outboundFrame{
		raw:      raw,
		critical: critical,
		flushed:  flushed,
	})
	sig := c.notifySig
	c.queueMu.Unlock()

	c.drainerOn.Do(func() {
		go c.drainLoop(serverStop)
	})
	select {
	case sig <- struct{}{}:
	default:
	}
	return flushed
}

func (c *clientConn) drainLoop(serverStop <-chan struct{}) {
	for {
		c.queueMu.Lock()
		if c.closed {
			for i := range c.queue {
				if c.queue[i].flushed != nil {
					close(c.queue[i].flushed)
				}
			}
			c.queue = nil
			c.queueMu.Unlock()
			return
		}
		if len(c.queue) == 0 {
			sig := c.notifySig
			closedCh := c.closedCh
			c.queueMu.Unlock()
			select {
			case <-sig:
				continue
			case <-closedCh:
				return
			case <-serverStop:
				c.closeAsync()
				return
			}
		}
		frame := c.queue[0]
		c.queue[0] = outboundFrame{}
		c.queue = c.queue[1:]
		if len(c.queue) == 0 {
			c.queue = nil
		}
		c.queueMu.Unlock()

		err := c.writeRaw(frame.raw, true)
		if frame.flushed != nil {
			close(frame.flushed)
		}
		if err != nil {
			c.stalled.Store(true)
			if c.closer != nil {
				_ = c.closer.Close()
			}
			c.closeAsync()
			return
		}
		c.stalled.Store(false)
	}
}

type Server struct {
	localToolMu sync.Mutex
	agent       agentManager
	remote      remoteAccess
	dataDir     string
	rulesetDir  string
	userSID     string
	execPath    string
	authToken   string
	requireAuth bool
	instanceID  string

	store     *store.Store
	traffic   *store.TrafficStore
	engine    *engine.Engine
	diagLog   *engine.DiagnosticLog
	rules     *engine.RuleSetManager
	winBridge *winbridge.Bridge

	stateRev  atomic.Uint64
	bootstrap atomic.Uint32

	syncMu                   sync.Mutex
	rulesMu                  sync.Mutex
	settingsMu               sync.Mutex
	opMu                     sync.Mutex
	pendingStart             *coreStartRequest
	state                    model.CoreState
	statusRev                uint64
	activeProfileID          int64
	activeProfile            string
	activeConfigJSON         string
	activeBuilt              *config.RuntimeBuildOutput
	activeProfiles           controller.RuntimeProfiles
	activeController         controller.Settings
	activeNativeDashReady    bool
	controllerEpoch          uint64
	activeWinBridge          bool
	activeWinBridgeEntries   []model.PerAppEntry
	activeSysProxy           bool
	activeSysProxyTarget     string
	sessionProxyVerified     bool // Linux service: confirmed by the desktop session.
	activeSysProxyBypass     []string
	connectedSinceMs         int64
	tunActive                bool
	networkServiceChanging   bool // protected by opMu
	lastError                string
	stopGen                  uint64
	runtimeGen               uint64
	powerEpoch               uint64
	deviceSuspended          bool
	wantRunningAfterRecovery bool
	recoveryOrigSince        int64
	recoveryWantBridge       bool
	pendingResume            pendingResumeState
	pendingHeal              pendingHealState
	recoveryCycleEpoch       uint64
	recoveryCycleActive      bool
	recoveryCycleRecovered   bool
	recoveryCycleExhausted   bool
	recoveryCycleAttempts    int
	winBridgeWaiting         bool
	winBridgeRecovering      bool
	winBridgeFailed          bool
	winBridgeFailureMsg      string
	stuckPauseStreak         int
	lastStuckProbeAt         time.Time
	lastStuckRecoverAt       time.Time

	statusEmitMu         sync.Mutex
	lastEmittedStatusRev uint64
	lastStatus           atomic.Pointer[model.CoreStatus]

	trafficMu             sync.Mutex
	stagedTrafficPaused   bool
	historyResetGen       uint64
	profileResetGen       uint64
	pendingProfileTraffic map[int64][2]int64

	powerEngineMu     sync.Mutex
	powerMu           sync.Mutex
	powerGate         powerResumeGate
	bridgeHealHistory []time.Time

	// Test hooks (nil/zero in production)
	sysProxy                 *sysProxyDriver
	nowFn                    func() time.Time
	networkProbeFn           func() networkReadiness
	corePauseStateFn         func() (networkPaused, devicePaused bool)
	recoverCoreLockedFn      func() error
	stopWinBridgeFn          func()
	winBridgeActiveFn        func() bool
	winBridgeStandbyFn       func() bool
	powerTimings             powerTimingOverrides
	onBeforeStagedCommitHook func()

	appsCacheMu               sync.Mutex
	appsScanSeq               uint64
	installedCache            []model.InstalledAppInfo
	installedCacheValid       bool
	installedCacheAt          time.Time
	installedCacheDoneSeq     uint64
	installedScanRun          *appScanRun
	installedScanTimedOutSeq  uint64
	installedPathsCache       []model.InstalledAppInfo
	installedPathsCacheValid  bool
	installedPathsCacheAt     time.Time
	installedPathsAppliedSeq  uint64
	installedPathsPartial     []model.InstalledAppInfo
	installedPathsPartialSeq  uint64
	installedPathsScanRun     *appScanRun
	installedPathsScanDone    chan struct{}
	installedPathsTimedOutSeq uint64
	pendingCatchupRuntimeGen  uint64
	pendingCatchupAppliedSeq  uint64
	pendingCatchupPartialSeq  uint64
	pendingCatchupVerified    bool
	coreAppsScanWaitTimeout   time.Duration
	scanInstalledAppsFn       func(string) ([]model.InstalledAppInfo, error)
	scanInstalledAppPathsFn   func(string) ([]model.InstalledAppInfo, error)
	onAppsScanWaitHook        func()
	onLateScanReconcileHook   func(runtimeGen uint64, updated bool)

	urlTestMu     sync.Mutex
	urlTestCancel context.CancelFunc
	urlTestRefs   map[int64]int

	refreshMu           sync.Mutex
	refreshingGroups    map[int64]bool
	autoUpdateAttemptMs map[int64]int64

	endpointMu sync.Mutex
	endpoint   *rpcEndpoint

	clientsMu   sync.RWMutex
	clients     map[*clientConn]struct{}
	proxyCancel context.CancelFunc

	stopCh   chan struct{}
	stopOnce sync.Once
}

func NewServer(dataDir, rulesetDir, userSID string) (*Server, error) {
	userfile.SetTargetOwnerFromSpec(userSID)
	rsm := engine.NewRuleSetManager(dataDir, rulesetDir)
	publication, err := rsm.LockPublication()
	if err != nil {
		return nil, fmt.Errorf("lock rule-set publication: %w", err)
	}
	defer publication.Close()
	exe, _ := os.Executable()
	st, err := store.OpenWithNetworkCheck(dataDir, func(settings model.AppSettings) bool {
		return macOSNetworkModeError(settings, desktopPrivileges(exe)) == nil
	})
	if err != nil {
		return nil, err
	}
	eng := engine.New(filepath.Join(dataDir, "runtime"), filepath.Join(dataDir, "tmp"))
	// P1-11 (T28): Recover any interrupted rule-set publish journal BEFORE core start or RPC serving.
	if _, recErr := rsm.RecoverPendingJournal(st.LastSyncTxID()); recErr != nil {
		return nil, fmt.Errorf("recover rule-set publish journal: %w", recErr)
	}
	_ = rsm.EnsureBundled()

	// The native controller verifies and installs its dashboard when enabled.
	// Avoid scanning the entire bundle before the first RPC.
	if err := userfile.RestoreOwnership(dataDir); err != nil {
		eng.LogHub().AppendSystem(3, "restore desktop file ownership: "+err.Error())
	}
	instBytes := make([]byte, 16)
	_, _ = rand.Read(instBytes)
	srv := &Server{
		dataDir:             dataDir,
		rulesetDir:          rulesetDir,
		userSID:             userSID,
		execPath:            exe,
		instanceID:          hex.EncodeToString(instBytes),
		store:               st,
		traffic:             store.OpenTrafficStore(dataDir),
		engine:              eng,
		diagLog:             engine.NewDiagnosticLog(dataDir),
		rules:               rsm,
		winBridge:           winbridge.New(),
		state:               model.StateStopped,
		statusRev:           1,
		activeProfileID:     -1,
		refreshingGroups:    make(map[int64]bool),
		autoUpdateAttemptMs: make(map[int64]int64),
		clients:             make(map[*clientConn]struct{}),
		stopCh:              make(chan struct{}),
	}
	srv.stateRev.Store(1)
	if srv.traffic != nil {
		srv.traffic.SetProfileLookup(func(id int64) (store.NodeMeta, bool) {
			p, ok := srv.store.GetProfile(id)
			if !ok {
				return store.NodeMeta{}, false
			}
			return store.NodeMetaFromProfile(p), true
		})
		if srv.traffic.BackfillNodeMetadata(st.Profiles()) {
			_ = srv.traffic.Flush()
		}
	}
	initialStatus := srv.currentStatus()
	srv.lastStatus.Store(&initialStatus)
	sysproxy.SetDataDir(dataDir)
	st.SetOnMutate(func() {
		srv.stateRev.Add(1)
	})

	eng.LogHub().SetListener(func(entry model.CoreLogEntry) {
		srv.broadcastLog(entry)
	})
	eng.SetTailscaleStatusListener(func(snap model.TailscaleStatusSnapshot) {
		srv.broadcast("event/tailscaleStatus", snap)
	})

	go srv.monitorLoop()
	go srv.autoUpdateLoop()
	return srv, nil
}

func (s *Server) Shutdown() {
	s.stopOnce.Do(func() {
		close(s.stopCh)
		s.closeRemote()
		if s.store != nil {
			_ = s.resetAgent(false)
		}
		s.cancelBackgroundProxy()
		s.clearDetachedProxyOnShutdown()
		s.clientsMu.Lock()
		for c := range s.clients {
			c.closeAsync()
		}
		s.clientsMu.Unlock()
		_ = s.stopCore()
		if s.traffic != nil {
			s.trafficMu.Lock()
			now := time.Now()
			if s.engine != nil {
				s.traffic.Record(now, s.engine.DrainAppTrafficDeltas())
				s.traffic.RecordDomains(now, s.engine.DrainDomainTrafficDeltas())
			}
			_ = s.traffic.Flush()
			s.trafficMu.Unlock()
		}
		s.closeEndpoint()
	})
}

func (s *Server) ServeStdio(r io.Reader, w io.Writer) error {
	s.startAgent()
	// Reserve the authenticated loopback endpoint before acknowledging the
	// handoff. Only start accepting clients once all stdio RPCs have drained.
	var listener net.Listener
	var unixListener net.Listener
	path := filepath.Join(s.dataDir, "background-endpoint.json")
	cc := &clientConn{writer: w, authed: true}
	cc.prepareBackground = func() error {
		if listener != nil {
			return nil
		}
		s.opMu.Lock()
		running := s.state == model.StateRunning
		s.opMu.Unlock()
		if !running {
			return errors.New("background mode requires a running core")
		}
		var err error
		listener, unixListener, err = s.openEndpointWithMode(path, false)
		if err == nil {
			s.muteNotifications(cc, true)
		}
		return err
	}
	cc.cancelBackground = func() {
		if listener != nil {
			s.closeEndpoint()
			listener = nil
			unixListener = nil
			s.muteNotifications(cc, false)
		}
	}
	defer cc.cancelBackground()
	// Only the spawning desktop requests this notification. Keep legacy stdio
	// streams and authenticated service transports unchanged.
	if os.Getenv("HACBOX_STDIO_READY") == "1" {
		frame, err := marshalNotificationFrame("event/stdioReady", struct{}{})
		if err != nil {
			return err
		}
		if err := cc.writeRaw(frame, true); err != nil {
			return err
		}
	}
	s.addClient(cc)
	err := s.serveStream(cc, r)
	s.removeClient(cc)
	if listener == nil {
		return err
	}
	return s.serveListeners(listener, unixListener, nil, true)
}

func (s *Server) ServeTCPService(stopCh <-chan struct{}) error {
	s.startAgent()
	path := filepath.Join(s.dataDir, "service-endpoint.json")
	listener, unixListener, err := s.openEndpointWithMode(path, true)
	if err != nil {
		return err
	}
	defer s.closeEndpoint()
	// A restarting desktop can connect once the listeners and their new
	// authenticated endpoint have been published, even before Accept runs.
	if err := notifyServiceReady(); err != nil {
		return fmt.Errorf("notify service readiness: %w", err)
	}
	return s.serveListeners(listener, unixListener, stopCh, false)
}

func (s *Server) serveListeners(ln, unixLn net.Listener, stopCh <-chan struct{}, background bool) error {
	s.clientsMu.Lock()
	s.requireAuth = true
	s.clientsMu.Unlock()

	if stopCh != nil {
		go func() {
			select {
			case <-stopCh:
				s.Shutdown()
			case <-s.stopCh:
			}
		}()
	}

	acceptConn := func(c net.Conn) {
		defer c.Close()
		cc := &clientConn{writer: c, closer: c, authed: false}
		if background {
			cc.exitBackground = s.Shutdown
		}
		s.addClient(cc)
		defer s.removeClient(cc)
		_ = s.serveStream(cc, c)
	}

	if unixLn != nil {
		go func() {
			for {
				conn, err := unixLn.Accept()
				if err != nil {
					return
				}
				go acceptConn(conn)
			}
		}()
	}

	for {
		conn, err := ln.Accept()
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return nil
			}
			select {
			case <-stopCh:
				return nil
			case <-s.stopCh:
				return nil
			default:
				return err
			}
		}
		go acceptConn(conn)
	}
}

func (s *Server) cancelBackgroundProxy() {
	s.clientsMu.Lock()
	defer s.clientsMu.Unlock()
	if s.proxyCancel != nil {
		s.proxyCancel()
		s.proxyCancel = nil
	}
}

func (s *Server) addClient(c *clientConn) {
	if c.isAgent {
		return
	}
	s.clientsMu.Lock()
	s.clients[c] = struct{}{}
	s.clientsMu.Unlock()
}

func (s *Server) removeClient(c *clientConn) {
	s.clientsMu.Lock()
	delete(s.clients, c)
	s.syncLogStreamGateLocked()
	s.clientsMu.Unlock()
	c.closeAsync()
}

func (s *Server) setClientLogStream(c *clientConn, enabled bool) {
	s.clientsMu.Lock()
	c.logStream.Store(enabled)
	s.syncLogStreamGateLocked()
	s.clientsMu.Unlock()
}

func (s *Server) muteNotifications(c *clientConn, muted bool) {
	s.clientsMu.Lock()
	c.muted.Store(muted)
	s.syncLogStreamGateLocked()
	s.clientsMu.Unlock()
}

func (s *Server) syncLogStreamGateLocked() {
	anySubscribed := false
	for c := range s.clients {
		if (!s.requireAuth || c.authed) && c.logStream.Load() && !c.muted.Load() {
			anySubscribed = true
			break
		}
	}
	s.engine.LogHub().SetStreamEnabled(anySubscribed)
}

func marshalNotificationFrame(method string, params any) ([]byte, error) {
	raw, err := json.Marshal(Notification{JSONRPC: "2.0", Method: method, Params: params})
	if err != nil {
		return nil, err
	}
	return append(raw, '\n'), nil
}

func (s *Server) broadcastLog(entry model.CoreLogEntry) {
	raw, err := marshalNotificationFrame("event/log", entry)
	if err != nil {
		return
	}
	s.clientsMu.RLock()
	var targets []*clientConn
	for c := range s.clients {
		if (!s.requireAuth || c.authed) && c.logStream.Load() && !c.muted.Load() {
			targets = append(targets, c)
		}
	}
	s.clientsMu.RUnlock()
	for _, c := range targets {
		c.enqueueNotification(raw, false, s.stopCh, false)
	}
}

func (s *Server) broadcast(method string, params any) {
	s.broadcastExcept(nil, method, params)
}
func (s *Server) broadcastExcept(sender *clientConn, method string, params any) {
	critical := method == "agent/statusSummary" || method == "agent/action" || method == "event/coreState" || method == "event/stateSync" || method == "event/networkResumed" || method == "event/tailscaleStatus"
	s.clientsMu.RLock()
	targets := make([]*clientConn, 0, len(s.clients))
	for c := range s.clients {
		if c != sender && (!s.requireAuth || c.authed) {
			targets = append(targets, c)
		}
	}
	s.clientsMu.RUnlock()
	if len(targets) == 0 {
		return
	}
	raw, err := marshalNotificationFrame(method, params)
	if err != nil {
		return
	}

	for _, c := range targets {
		c.enqueueNotification(raw, critical, s.stopCh, false)
	}
}

func (s *Server) serveStream(cc *clientConn, r io.Reader) error {
	if cc.isAgent {
		return errors.New("agent transport cannot enter the desktop dispatcher")
	}
	scanner := bufio.NewScanner(r)
	// Leave room for JSON escapes around a bounded UTF-8 file.
	scanner.Buffer(make([]byte, 64*1024), 2*maxGroupFileSize+(64<<10))
	var wg sync.WaitGroup
	defer wg.Wait()
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var req Request
		if err := json.Unmarshal([]byte(line), &req); err != nil {
			_ = cc.send(Response{JSONRPC: "2.0", Error: &RPCError{Code: -32700, Message: "parse error"}})
			continue
		}
		if req.Method == "core/probeStatus" {
			var p struct {
				Token string `json:"token"`
			}
			_ = json.Unmarshal(req.Params, &p)
			if !s.requireAuth || p.Token == s.authToken || req.Token == s.authToken {
				// Read-only status probe for login/startup stale-proxy recovery:
				// never authenticates the client or cancels detached wake workers.
				_ = cc.send(Response{JSONRPC: "2.0", ID: req.ID, Result: s.probeStatusSnapshot()})
				continue
			}
			_ = cc.send(Response{JSONRPC: "2.0", ID: req.ID, Error: &RPCError{Code: -32001, Message: "unauthorized"}})
			if cc.closer != nil {
				_ = cc.closer.Close()
			}
			return fmt.Errorf("unauthorized client")
		}
		if s.requireAuth && !cc.authed {
			if req.Method == "auth" {
				var p struct {
					Token           string `json:"token"`
					IsolatedDesktop bool   `json:"isolatedDesktop"`
				}
				_ = json.Unmarshal(req.Params, &p)
				if p.Token == s.authToken || req.Token == s.authToken {
					// A detached core keeps the system integration policy of its
					// original GUI. Check it before claiming the background session.
					isolated := isolatedMacDesktop()
					if runtime.GOOS == "darwin" && p.IsolatedDesktop != isolated {
						_ = cc.send(Response{JSONRPC: "2.0", ID: req.ID, Error: &RPCError{
							Code: -32000, Message: "The background core uses a different desktop isolation mode",
						}})
						return errors.New("desktop isolation mismatch")
					}
					s.clientsMu.Lock()
					if !s.claimBootstrap() {
						s.clientsMu.Unlock()
						return net.ErrClosed
					}
					cc.authed = true
					s.clientsMu.Unlock()
					s.cancelBackgroundProxy()
					_ = cc.send(Response{JSONRPC: "2.0", ID: req.ID, Result: map[string]any{
						"ok":              true,
						"background":      cc.exitBackground != nil,
						"pid":             os.Getpid(),
						"isolatedDesktop": isolated,
					}})
					continue
				}
			}
			_ = cc.send(Response{JSONRPC: "2.0", ID: req.ID, Error: &RPCError{Code: -32001, Message: "unauthorized"}})
			if cc.closer != nil {
				_ = cc.closer.Close()
			}
			return fmt.Errorf("unauthorized client")
		}

		if req.Method == "core/prepareBackground" && cc.prepareBackground != nil {
			wg.Wait()
			resp := Response{JSONRPC: "2.0", ID: req.ID, Result: true}
			if err := cc.prepareBackground(); err != nil {
				resp.Result = nil
				resp.Error = &RPCError{Code: -32000, Message: "cannot prepare background endpoint"}
			}
			if err := cc.send(resp); err != nil {
				cc.cancelBackground()
				return err
			}
			continue
		}
		if req.Method == "core/cancelBackground" && cc.cancelBackground != nil {
			cc.cancelBackground()
			_ = cc.send(Response{JSONRPC: "2.0", ID: req.ID, Result: true})
			continue
		}
		if req.Method == "core/exitBackground" && cc.exitBackground != nil {
			wg.Wait()
			_ = cc.send(Response{JSONRPC: "2.0", ID: req.ID, Result: true})
			cc.exitBackground()
			return nil
		}
		if req.Method == "logs/setStream" {
			// Handle synchronously inside the stream reader loop to preserve strict FIFO ordering
			// across rapid toggle sequences (e.g. React StrictMode mount/unmount/remount).
			var p struct {
				Enabled bool `json:"enabled"`
			}
			_ = json.Unmarshal(req.Params, &p)
			s.setClientLogStream(cc, p.Enabled)
			_ = cc.send(Response{JSONRPC: "2.0", ID: req.ID, Result: map[string]any{"enabled": p.Enabled}})
			continue
		}

		wg.Add(1)
		go func(rq Request) {
			defer wg.Done()
			defer func() {
				// P1-13: Isolate unexpected panics inside RPC handlers so a malformed input
				// can never terminate the core daemon process.
				if rec := recover(); rec != nil {
					s.engine.LogHub().AppendSystem(4, fmt.Sprintf("recovered panic in RPC %s: %v", rq.Method, rec))
					_ = cc.send(Response{
						JSONRPC: "2.0",
						ID:      rq.ID,
						Error:   &RPCError{Code: -32603, Message: fmt.Sprintf("internal error: %v", rec)},
					})
				}
			}()
			res, err := s.dispatchFrom(cc, rq.Method, rq.Params)
			resp := Response{JSONRPC: "2.0", ID: rq.ID}
			if err != nil {
				resp.Error = &RPCError{Code: -32000, Message: err.Error()}
			} else {
				resp.Result = res
			}
			_ = cc.send(resp)
		}(req)
	}
	return scanner.Err()
}

func (s *Server) accumulateProfileTraffic(profileID, txDelta, rxDelta int64) {
	s.trafficMu.Lock()
	gen := s.profileResetGen
	s.trafficMu.Unlock()
	s.accumulateProfileTrafficForGen(profileID, txDelta, rxDelta, gen)
}

func (s *Server) accumulateProfileTrafficForGen(profileID, txDelta, rxDelta int64, expectedProfileGen uint64) {
	if txDelta <= 0 && rxDelta <= 0 {
		return
	}
	s.trafficMu.Lock()
	defer s.trafficMu.Unlock()
	if s.stagedTrafficPaused || s.profileResetGen != expectedProfileGen {
		return
	}
	if s.pendingProfileTraffic == nil {
		s.pendingProfileTraffic = make(map[int64][2]int64)
	}
	// Best-effort flush of any other node's pending bytes; if disk write fails, keep them
	// queued per node ID so switching nodes during a transient write error never drops bytes.
	for otherID, pair := range s.pendingProfileTraffic {
		if otherID == profileID || (pair[0] <= 0 && pair[1] <= 0) {
			continue
		}
		if err := s.store.AddProfileTraffic(otherID, pair[0], pair[1]); err == nil {
			delete(s.pendingProfileTraffic, otherID)
		}
	}
	if profileID > 0 {
		cur := s.pendingProfileTraffic[profileID]
		cur[0] += txDelta
		cur[1] += rxDelta
		s.pendingProfileTraffic[profileID] = cur
	}
}

func (s *Server) settleTrafficSnapshot(now time.Time, flushProfile, flushDisk bool) error {
	s.trafficMu.Lock()
	defer s.trafficMu.Unlock()
	if s.stagedTrafficPaused {
		return nil
	}
	var profileErr error
	if flushProfile && len(s.pendingProfileTraffic) > 0 {
		for pid, pair := range s.pendingProfileTraffic {
			if pid <= 0 || (pair[0] <= 0 && pair[1] <= 0) {
				delete(s.pendingProfileTraffic, pid)
				continue
			}
			if err := s.store.AddProfileTraffic(pid, pair[0], pair[1]); err != nil {
				if profileErr == nil {
					profileErr = err
				}
			} else {
				delete(s.pendingProfileTraffic, pid)
			}
		}
	}
	if s.traffic != nil {
		appDeltas := s.engine.DrainAppTrafficDeltas()
		domDeltas := s.engine.DrainDomainTrafficDeltas()
		s.traffic.Record(now, appDeltas)
		s.traffic.RecordDomains(now, domDeltas)
		if flushDisk {
			if err := s.traffic.Flush(); err != nil {
				return err
			}
		}
	}
	return profileErr
}

// Publish node history only for a validated, committed subscription. A failed
// traffic flush remains dirty for the next poll and cannot undo a config commit.
func (s *Server) commitSubscription(commit func() error, remap map[int64]int64) error {
	return s.commitWithTraffic(commit, true, remap, nil)
}

func (s *Server) commitWithTraffic(
	commit func() error,
	drainBefore bool,
	remap map[int64]int64,
	reconcile func(ts *store.TrafficStore, beforeProfiles, afterProfiles []model.ProxyProfile),
) error {
	s.trafficMu.Lock()
	defer s.trafficMu.Unlock()

	var beforeProfiles []model.ProxyProfile
	if s.traffic != nil {
		if drainBefore && s.engine != nil {
			now := time.Now()
			s.traffic.Record(now, s.engine.DrainAppTrafficDeltas())
			s.traffic.RecordDomains(now, s.engine.DrainDomainTrafficDeltas())
		}
		if s.store != nil {
			beforeProfiles = s.store.Profiles()
		}
	}
	if err := commit(); err != nil {
		return err
	}
	if s.traffic != nil {
		var afterProfiles []model.ProxyProfile
		if s.store != nil {
			afterProfiles = s.store.Profiles()
		}
		if reconcile != nil {
			reconcile(s.traffic, beforeProfiles, afterProfiles)
		} else {
			s.traffic.ReconcileSubscriptionNodes(beforeProfiles, afterProfiles, remap, diffDeletedProfileIDs(beforeProfiles, afterProfiles))
		}
		if !drainBefore {
			// Core was already restarted onto the new store IDs before commit();
			// clear redirects immediately while holding trafficMu so new-core traffic
			// on reused or swapped IDs never routes onto tombstones or old targets.
			s.traffic.BeginSession()
		}
		if err := s.traffic.Flush(); err != nil && s.engine != nil {
			s.engine.LogHub().AppendSystem(3, "failed to persist remapped node traffic: "+err.Error())
		}
	}
	return nil
}

func (s *Server) resetTrafficAll(resetAppHistory, resetProfileCounters bool) error {
	s.trafficMu.Lock()
	defer s.trafficMu.Unlock()

	var prevProfileTraffic map[int64][2]int64
	if resetProfileCounters {
		prevProfileTraffic = s.store.SnapshotProfileTraffic()
		if err := s.store.ResetAllProfileTraffic(); err != nil {
			return err
		}
	}
	if resetAppHistory && s.traffic != nil {
		if err := s.traffic.Reset(); err != nil {
			if resetProfileCounters {
				if rbErr := s.store.RestoreProfileTraffic(prevProfileTraffic); rbErr != nil {
					return fmt.Errorf("%w (rollback profile traffic failed: %v)", err, rbErr)
				}
			}
			return err
		}
	}
	// Commit in-memory generations and pending buffers only after persistent writes succeed.
	if resetAppHistory {
		s.historyResetGen++
		_ = s.engine.DrainAppTrafficDeltas()
		_ = s.engine.DrainDomainTrafficDeltas()
	}
	if resetProfileCounters {
		s.profileResetGen++
		s.pendingProfileTraffic = nil
	}
	return nil
}

func (s *Server) monitorLoop() {
	ticker := time.NewTicker(1 * time.Second)
	defer ticker.Stop()

	var lastProxyUp, lastProxyDown, lastDirectUp, lastDirectDown int64
	lastTick := time.Now()
	lastWall := lastTick.Round(0)
	tickCount := 0
	var lastSmartTag string
	var lastSmartDelay int

	for {
		select {
		case <-s.stopCh:
			return
		case now := <-ticker.C:
			wallNow := now.Round(0)
			wallGap := wallNow.Sub(lastWall)
			lastWall = wallNow
			if shouldTreatAsSleepGap(wallGap) {
				s.HandlePowerEvent("resume", fmt.Sprintf("clock-gap-%ds", int(wallGap.Seconds())))
			}
			s.tickRecoveryWatchdog(wallNow)

			s.trafficMu.Lock()
			profGen := s.profileResetGen
			s.trafficMu.Unlock()
			s.opMu.Lock()
			pidBefore := s.activeProfileID
			smartRunning := s.engine.SmartRunning()
			if smartRunning {
				pidBefore = 0
			}
			s.opMu.Unlock()

			stats := s.engine.Stats()
			dtMs := now.Sub(lastTick).Milliseconds()
			if dtMs < 100 {
				dtMs = 1000
			}
			lastTick = now

			if !stats.Running {
				lastProxyUp, lastProxyDown, lastDirectUp, lastDirectDown = 0, 0, 0, 0
				continue
			}

			puDelta := maxInt64(0, stats.ProxyUplinkTotal-lastProxyUp)
			pdDelta := maxInt64(0, stats.ProxyDownlinkTotal-lastProxyDown)
			duDelta := maxInt64(0, stats.DirectUplinkTotal-lastDirectUp)
			ddDelta := maxInt64(0, stats.DirectDownlinkTotal-lastDirectDown)

			lastProxyUp = stats.ProxyUplinkTotal
			lastProxyDown = stats.ProxyDownlinkTotal
			lastDirectUp = stats.DirectUplinkTotal
			lastDirectDown = stats.DirectDownlinkTotal

			stats.ProxyUpRate = (puDelta * 1000) / dtMs
			stats.ProxyDownRate = (pdDelta * 1000) / dtMs
			stats.DirectUpRate = (duDelta * 1000) / dtMs
			stats.DirectDownRate = (ddDelta * 1000) / dtMs
			stats.UplinkRate = stats.ProxyUpRate + stats.DirectUpRate
			stats.DownlinkRate = stats.ProxyDownRate + stats.DirectDownRate

			s.broadcast("event/stats", stats)
			// A probe or completed flow can change the primary without a state mutation.
			if smartRunning {
				groups := s.filteredRuntimeGroups(s.engine.OutboundGroups(), nil)
				for _, group := range groups {
					if group.Type == "smart" && (group.Resolved != lastSmartTag || group.DelayMs != lastSmartDelay) {
						lastSmartTag, lastSmartDelay = group.Resolved, group.DelayMs
						s.broadcast("event/runtimeGroups", groups)
					}
				}
			} else {
				lastSmartTag, lastSmartDelay = "", 0
			}

			s.opMu.Lock()
			pidAfter := s.activeProfileID
			s.opMu.Unlock()
			if pidBefore > 0 && pidBefore == pidAfter {
				s.accumulateProfileTrafficForGen(pidBefore, puDelta, pdDelta, profGen)
			}

			tickCount++
			if tickCount%3 == 0 {
				_ = s.settleTrafficSnapshot(wallNow, tickCount%10 == 0, tickCount%60 == 0)
			} else if tickCount%10 == 0 {
				_ = s.settleTrafficSnapshot(wallNow, true, false)
			}
		}
	}
}

func isolatedMacDesktop() bool {
	return runtime.GOOS == "darwin" && os.Getenv("HACBOX_ISOLATED_DESKTOP") == "1"
}

// An isolated desktop can open a copy of a normal profile with the proxy
// preset enabled. Respect isolation without clearing the saved preference.
func systemProxyRequested(settings model.AppSettings) bool {
	return settings.SystemProxyEnabled && !isolatedMacDesktop()
}

func (s *Server) manageSysProxyInCore() bool {
	// On platforms where an elevated system service runs outside the interactive
	// desktop user session (Windows Session 0, Linux root systemd service, or
	// future macOS LaunchDaemon), delegate system proxy mutations to the user session.
	return !(platformServiceDelegatesSysProxy() && elevate.IsRunningAsService())
}

type appScanRun struct {
	seq  uint64
	full bool
	done chan struct{}
	apps []model.InstalledAppInfo
	err  error
}

func stripInstalledAppIcons(apps []model.InstalledAppInfo) []model.InstalledAppInfo {
	if len(apps) == 0 {
		return nil
	}
	out := make([]model.InstalledAppInfo, len(apps))
	for i, a := range apps {
		a.IconData = ""
		out[i] = a
	}
	return out
}

func (s *Server) startAppScanLocked(full bool) *appScanRun {
	s.appsScanSeq++
	seq := s.appsScanSeq
	run := &appScanRun{
		seq:  seq,
		full: full,
		done: make(chan struct{}),
	}
	var scanFn func(string) ([]model.InstalledAppInfo, error)
	if full {
		s.installedScanRun = run
		scanFn = s.scanInstalledAppsFn
	} else {
		s.installedPathsScanRun = run
		s.installedPathsScanDone = run.done
		scanFn = s.scanInstalledAppPathsFn
	}
	dataDir := s.dataDir

	go func() {
		if scanFn == nil {
			if full {
				scanFn = appscan.ScanInstalledApps
			} else {
				scanFn = appscan.ScanInstalledAppPaths
			}
		}
		var (
			apps      []model.InstalledAppInfo
			err       error
			succeeded bool
		)
		defer func() {
			var catchupRuntimeGen uint64
			var catchupTargetSeq uint64
			s.appsCacheMu.Lock()
			run.apps = append([]model.InstalledAppInfo(nil), apps...)
			run.err = err
			if succeeded {
				now := time.Now()
				if full {
					s.installedCache = append([]model.InstalledAppInfo(nil), apps...)
					s.installedCacheValid = true
					s.installedCacheAt = now
					s.installedCacheDoneSeq = seq
				}
				// Monotonic path freshness: either full or path-only scan updates the shared
				// path cache without retaining redundant base64 icon payloads.
				if seq >= s.installedPathsAppliedSeq {
					s.installedPathsCache = stripInstalledAppIcons(apps)
					s.installedPathsCacheValid = true
					s.installedPathsCacheAt = now
					s.installedPathsAppliedSeq = seq
					s.installedPathsPartial = nil
				}
			} else if len(apps) > 0 && !s.installedPathsCacheValid && seq >= s.installedPathsPartialSeq {
				// Preserve non-authoritative partial discovery (e.g. Registry succeeded while
				// Start Menu timed out) when no valid complete snapshot exists yet, so running
				// rules can still pick up known install dirs while keeping catch-up pending.
				s.installedPathsPartial = stripInstalledAppIcons(apps)
				s.installedPathsPartialSeq = seq
			}
			if full {
				if s.installedScanRun == nil || s.installedScanRun == run {
					s.installedScanRun = nil
				}
			} else {
				if s.installedPathsScanRun == nil || s.installedPathsScanRun == run {
					s.installedPathsScanRun = nil
					s.installedPathsScanDone = nil
				}
			}
			// Wake pending late-scan catch-up whenever a newer complete snapshot (or cold partial
			// snapshot) is available. Never clear pending catch-up on a failed scan before a
			// reconciliation has actually verified a complete snapshot!
			if s.pendingCatchupRuntimeGen != 0 {
				if s.installedPathsAppliedSeq > s.pendingCatchupAppliedSeq {
					catchupRuntimeGen = s.pendingCatchupRuntimeGen
					catchupTargetSeq = s.installedPathsAppliedSeq
				} else if !s.installedPathsCacheValid && s.installedPathsPartialSeq > s.pendingCatchupPartialSeq {
					catchupRuntimeGen = s.pendingCatchupRuntimeGen
					catchupTargetSeq = s.installedPathsPartialSeq
				} else if s.pendingCatchupVerified && s.installedScanRun == nil && s.installedPathsScanRun == nil {
					s.pendingCatchupRuntimeGen = 0
					s.pendingCatchupAppliedSeq = 0
					s.pendingCatchupPartialSeq = 0
					s.pendingCatchupVerified = false
				}
			}
			close(run.done)
			s.appsCacheMu.Unlock()

			if catchupRuntimeGen != 0 {
				go s.reconcileLateAppScanForGen(catchupRuntimeGen, catchupTargetSeq)
			}
		}()
		apps, err = scanFn(dataDir)
		if err == nil {
			succeeded = true
		}
	}()

	return run
}

func (s *Server) bestCoreInstalledSnapshotLocked() ([]model.InstalledAppInfo, uint64, bool) {
	apps, seq, complete, ok := s.bestCoreInstalledSnapshotWithCompleteLocked()
	if !ok || !complete {
		return nil, 0, false
	}
	return apps, seq, true
}

func (s *Server) bestCoreInstalledSnapshotWithCompleteLocked() ([]model.InstalledAppInfo, uint64, bool, bool) {
	if s.installedPathsCacheValid {
		return append([]model.InstalledAppInfo(nil), s.installedPathsCache...), s.installedPathsAppliedSeq, true, true
	}
	if s.installedCacheValid {
		return stripInstalledAppIcons(s.installedCache), s.installedCacheDoneSeq, true, true
	}
	if len(s.installedPathsPartial) > 0 {
		return append([]model.InstalledAppInfo(nil), s.installedPathsPartial...), s.installedPathsPartialSeq, false, true
	}
	return nil, 0, false, false
}

func (s *Server) getInstalledAppsCachedWithErr(forceRefresh bool) ([]model.InstalledAppInfo, error) {
	s.appsCacheMu.Lock()
	seenSeq := s.installedCacheDoneSeq
	if s.installedScanRun != nil && s.installedScanRun.seq > seenSeq {
		seenSeq = s.installedScanRun.seq
	}
	for {
		// Non-forced UI callers (such as apps/bundles) reuse a valid <60s cache when idle,
		// but wait for an in-flight forced scan so bundles and installed apps stay consistent.
		if (!forceRefresh && s.installedScanRun == nil && s.installedCacheValid && time.Since(s.installedCacheAt) < 60*time.Second) ||
			(forceRefresh && s.installedCacheDoneSeq > seenSeq) {
			cp := append([]model.InstalledAppInfo(nil), s.installedCache...)
			s.appsCacheMu.Unlock()
			return cp, nil
		}
		if s.installedScanRun != nil {
			run := s.installedScanRun
			hook := s.onAppsScanWaitHook
			s.appsCacheMu.Unlock()
			if hook != nil {
				hook()
			}
			<-run.done
			s.appsCacheMu.Lock()
			// If a non-forced waiter waited for a failed cold scan, surface its partial/error result without looping.
			if !forceRefresh && run.err != nil && !s.installedCacheValid {
				if len(run.apps) > 0 {
					cp := append([]model.InstalledAppInfo(nil), run.apps...)
					s.appsCacheMu.Unlock()
					return cp, nil
				}
				err := run.err
				s.appsCacheMu.Unlock()
				return nil, err
			}
			continue
		}
		run := s.startAppScanLocked(true)
		s.appsCacheMu.Unlock()
		<-run.done
		s.appsCacheMu.Lock()
		if run.err == nil {
			// Return this scan's exact snapshot rather than re-reading s.installedCache,
			// which may already have been superseded by a concurrent follow-up scan.
			cp := append([]model.InstalledAppInfo(nil), run.apps...)
			s.appsCacheMu.Unlock()
			return cp, nil
		}
		// Preserve prior complete cache when a refresh fails; on cold cache, return partial
		// discovered apps (without caching as complete) or surface the error when empty.
		if s.installedCacheValid {
			cp := append([]model.InstalledAppInfo(nil), s.installedCache...)
			s.appsCacheMu.Unlock()
			return cp, nil
		}
		if len(run.apps) > 0 {
			cp := append([]model.InstalledAppInfo(nil), run.apps...)
			s.appsCacheMu.Unlock()
			return cp, nil
		}
		err := run.err
		s.appsCacheMu.Unlock()
		return nil, err
	}
}

func (s *Server) getInstalledAppsCached(forceRefresh bool) []model.InstalledAppInfo {
	apps, _ := s.getInstalledAppsCachedWithErr(forceRefresh)
	return apps
}

// getInstalledAppsForCoreWithMeta serves core control paths (start/reload under opMu) using
// fast icon-free path discovery when available, bounding cold waits, avoiding repeated waits on
// the same hung scan, and returning (apps, appliedSeq, degraded) so startCoreWithOptionsLocked
// can register a unified late-scan catch-up whenever discovery was incomplete or in flight.
func (s *Server) getInstalledAppsForCoreWithMeta() ([]model.InstalledAppInfo, uint64, bool) {
	s.appsCacheMu.Lock()
	noScansInFlight := s.installedScanRun == nil && s.installedPathsScanRun == nil
	if noScansInFlight && s.installedPathsCacheValid && time.Since(s.installedPathsCacheAt) < 60*time.Second {
		cp := append([]model.InstalledAppInfo(nil), s.installedPathsCache...)
		seq := s.installedPathsAppliedSeq
		s.appsCacheMu.Unlock()
		return cp, seq, false
	}
	if noScansInFlight && s.installedCacheValid && time.Since(s.installedCacheAt) < 60*time.Second && s.installedCacheDoneSeq >= s.installedPathsAppliedSeq {
		cp := stripInstalledAppIcons(s.installedCache)
		seq := s.installedCacheDoneSeq
		s.appsCacheMu.Unlock()
		return cp, seq, false
	}

	// If a full UI scan is already running, reuse any valid snapshot immediately (zero opMu stall),
	// or wait at most once up to waitTimeout when completely cold.
	if s.installedScanRun != nil {
		run := s.installedScanRun
		if best, seq, ok := s.bestCoreInstalledSnapshotLocked(); ok {
			s.appsCacheMu.Unlock()
			return best, seq, true
		}
		if s.installedScanTimedOutSeq == run.seq {
			s.appsCacheMu.Unlock()
			return nil, 0, true
		}
		waitTimeout := s.effectiveCoreAppsWaitTimeoutLocked()
		s.appsCacheMu.Unlock()
		return s.waitCoreScanRun(run, waitTimeout)
	}

	// Cold or stale cache with no UI scan running: prefer fast icon-free path discovery in production
	// (or when scanInstalledAppPathsFn is injected); share full scan when only scanInstalledAppsFn is injected.
	usePathOnly := s.scanInstalledAppPathsFn != nil || s.scanInstalledAppsFn == nil
	var run *appScanRun
	if usePathOnly {
		if s.installedPathsScanRun != nil {
			run = s.installedPathsScanRun
			if best, seq, ok := s.bestCoreInstalledSnapshotLocked(); ok {
				s.appsCacheMu.Unlock()
				return best, seq, true
			}
			if s.installedPathsTimedOutSeq == run.seq {
				s.appsCacheMu.Unlock()
				return nil, 0, true
			}
		} else {
			run = s.startAppScanLocked(false)
		}
	} else {
		run = s.startAppScanLocked(true)
	}
	waitTimeout := s.effectiveCoreAppsWaitTimeoutLocked()
	s.appsCacheMu.Unlock()
	return s.waitCoreScanRun(run, waitTimeout)
}

func (s *Server) effectiveCoreAppsWaitTimeoutLocked() time.Duration {
	if s.coreAppsScanWaitTimeout > 0 {
		return s.coreAppsScanWaitTimeout
	}
	return 3 * time.Second
}

func (s *Server) waitCoreScanRun(run *appScanRun, waitTimeout time.Duration) ([]model.InstalledAppInfo, uint64, bool) {
	timer := time.NewTimer(waitTimeout)
	timedOut := false
	select {
	case <-run.done:
	case <-timer.C:
		timedOut = true
	}
	timer.Stop()

	s.appsCacheMu.Lock()
	best, seq, hasComplete := s.bestCoreInstalledSnapshotLocked()
	if timedOut {
		if run.full {
			s.installedScanTimedOutSeq = run.seq
		} else {
			s.installedPathsTimedOutSeq = run.seq
		}
	}
	// Degraded if timed out, failed without a strictly newer complete snapshot, or another scan is still running.
	degraded := timedOut || (run.err != nil && !(hasComplete && seq > run.seq)) || s.installedScanRun != nil || s.installedPathsScanRun != nil
	// On cold partial failure (no valid complete snapshot yet, scan failed with partial Registry entries),
	// still supply partial Registry entries for immediate matching while keeping degraded=true.
	if !timedOut && !hasComplete && run.err != nil && len(run.apps) > 0 {
		best = stripInstalledAppIcons(run.apps)
	}
	s.appsCacheMu.Unlock()
	return best, seq, degraded
}

func (s *Server) getInstalledAppsForCore() []model.InstalledAppInfo {
	apps, _, _ := s.getInstalledAppsForCoreWithMeta()
	return apps
}

func (s *Server) registerLateAppScanCatchup(runtimeGen uint64, appliedSeq uint64, partialSeq uint64) {
	if runtimeGen == 0 {
		return
	}
	var triggerSeq uint64
	s.appsCacheMu.Lock()
	s.pendingCatchupRuntimeGen = runtimeGen
	s.pendingCatchupAppliedSeq = appliedSeq
	s.pendingCatchupPartialSeq = partialSeq
	s.pendingCatchupVerified = false
	if s.installedPathsAppliedSeq > appliedSeq {
		// A newer complete scan already finished before startCoreWithOptionsLocked returned.
		triggerSeq = s.installedPathsAppliedSeq
	} else if !s.installedPathsCacheValid && s.installedPathsPartialSeq > partialSeq {
		triggerSeq = s.installedPathsPartialSeq
	}
	s.appsCacheMu.Unlock()

	if triggerSeq != 0 {
		go s.reconcileLateAppScanForGen(runtimeGen, triggerSeq)
	}
}

func (s *Server) clearPendingAppScanCatchup() {
	s.appsCacheMu.Lock()
	s.pendingCatchupRuntimeGen = 0
	s.pendingCatchupAppliedSeq = 0
	s.pendingCatchupPartialSeq = 0
	s.pendingCatchupVerified = false
	s.appsCacheMu.Unlock()
}

func (s *Server) isPowerSuspendedOrRecoveringLocked() bool {
	return s.deviceSuspended ||
		s.pendingResume.active ||
		s.pendingHeal.active ||
		s.recoveryCycleActive ||
		s.wantRunningAfterRecovery ||
		s.winBridgeWaiting ||
		s.winBridgeRecovering ||
		s.isPowerRecovering()
}

func (s *Server) finishCatchupAttempt(expectedRuntimeGen, reconciledSeq uint64, isComplete bool, keepPending bool) {
	s.appsCacheMu.Lock()
	defer s.appsCacheMu.Unlock()
	if s.pendingCatchupRuntimeGen != expectedRuntimeGen {
		return
	}
	if isComplete {
		if reconciledSeq > s.pendingCatchupAppliedSeq {
			s.pendingCatchupAppliedSeq = reconciledSeq
		}
		if !keepPending {
			s.pendingCatchupVerified = true
		}
		if !keepPending && s.installedScanRun == nil && s.installedPathsScanRun == nil && s.installedPathsAppliedSeq <= reconciledSeq {
			s.pendingCatchupRuntimeGen = 0
			s.pendingCatchupAppliedSeq = 0
			s.pendingCatchupPartialSeq = 0
			s.pendingCatchupVerified = false
		}
	} else {
		if reconciledSeq > s.pendingCatchupPartialSeq {
			s.pendingCatchupPartialSeq = reconciledSeq
		}
		// Partial snapshot applied: keep catch-up pending until a complete scan succeeds.
	}
}

func (s *Server) reconcileLateAppScanForGen(expectedRuntimeGen, targetSeq uint64) {
	s.opMu.Lock()
	defer s.opMu.Unlock()

	notify := func(updated bool) {
		if hook := s.onLateScanReconcileHook; hook != nil {
			hook(expectedRuntimeGen, updated)
		}
	}

	if s.state != model.StateRunning || s.runtimeGen != expectedRuntimeGen || s.store == nil {
		s.finishCatchupAttempt(expectedRuntimeGen, targetSeq, true, false)
		notify(false)
		return
	}

	// Never interrupt device suspend or post-wake network recovery; keep the refreshed
	// path cache so the recovery flow applies it automatically when the network returns.
	if s.isPowerSuspendedOrRecoveringLocked() {
		notify(false)
		return
	}

	s.appsCacheMu.Lock()
	if s.pendingCatchupRuntimeGen != expectedRuntimeGen {
		s.appsCacheMu.Unlock()
		notify(false)
		return
	}
	latestApps, snapSeq, snapIsComplete, hasSnap := s.bestCoreInstalledSnapshotWithCompleteLocked()
	alreadyApplied := (snapIsComplete && snapSeq <= s.pendingCatchupAppliedSeq) ||
		(!snapIsComplete && snapSeq <= s.pendingCatchupPartialSeq)
	s.appsCacheMu.Unlock()

	if !hasSnap || alreadyApplied {
		if snapIsComplete {
			s.finishCatchupAttempt(expectedRuntimeGen, snapSeq, true, false)
		}
		notify(false)
		return
	}

	settings := s.store.Settings()
	isDirect := strings.EqualFold(settings.OutboundMode, "DIRECT")
	useWinBridge := winbridge.Supported() && settings.WinBridgeEnabled && !settings.TunEnabled && !isDirect

	// 1. WinBridge transparent proxy: hot-swap matcher atomically when live; only fall back to
	//    a rollback-protected restart if transitioning out of standby (0 prior entries).
	if useWinBridge && s.activeWinBridge && len(settings.WinBridgeBundles) > 0 {
		latestEntries := s.resolveWinBridgeEntriesWithInstalled(settings, latestApps)
		if reflect.DeepEqual(latestEntries, s.activeWinBridgeEntries) {
			s.finishCatchupAttempt(expectedRuntimeGen, snapSeq, snapIsComplete, false)
			notify(false)
			return
		}
		if s.winBridge != nil && s.winBridge.UpdateMatcher(false, latestEntries) {
			s.activeWinBridgeEntries = latestEntries
			s.logDiagnostic(4, fmt.Sprintf("[appscan] hot-updated WinBridge matcher after late scan (seq=%d, complete=%v, entries=%d)", snapSeq, snapIsComplete, len(latestEntries)))
			s.finishCatchupAttempt(expectedRuntimeGen, snapSeq, snapIsComplete, false)
			notify(true)
			return
		}
		if s.engine == nil || !s.engine.IsRunning() {
			s.finishCatchupAttempt(expectedRuntimeGen, snapSeq, snapIsComplete, false)
			notify(false)
			return
		}
		updated := s.reloadWithRollbackForLateScanLocked(settings, s.activeBuilt, latestEntries, true, snapSeq, snapIsComplete)
		s.finishCatchupAttempt(expectedRuntimeGen, snapSeq, snapIsComplete, !updated)
		notify(updated)
		return
	}

	// 2. TUN per-app routing: build with latest snapshot, skip if effective JSON is identical,
	//    validate before stopping current core, and roll back to previous built config on start failure.
	if settings.TunEnabled && settings.PerAppEnabled && !useWinBridge && len(settings.TunAppBundles) > 0 {
		if s.engine == nil || !s.engine.IsRunning() {
			s.finishCatchupAttempt(expectedRuntimeGen, snapSeq, snapIsComplete, false)
			notify(false)
			return
		}
		activeID := int64(-1)
		if !isDirect {
			if prof, ok := s.store.GetProfile(settings.SelectedProfileId); ok {
				activeID = prof.ID
			} else if all := s.store.Profiles(); len(all) > 0 {
				activeID = all[0].ID
			} else {
				s.finishCatchupAttempt(expectedRuntimeGen, snapSeq, snapIsComplete, false)
				notify(false)
				return
			}
		}
		coreSettings := s.resolveTunPerAppWithInstalled(settings, latestApps)
		built, err := s.buildActiveRuntimeWithOverrides(activeID, coreSettings, settings.OverrideJson)
		if err != nil {
			s.logDiagnostic(3, fmt.Sprintf("[appscan] late TUN catch-up config build failed (seq=%d): %v", snapSeq, err))
			s.finishCatchupAttempt(expectedRuntimeGen, snapSeq, snapIsComplete, false)
			notify(false)
			return
		}
		if s.activeConfigJSON != "" && built.ConfigJSON == s.activeConfigJSON {
			s.finishCatchupAttempt(expectedRuntimeGen, snapSeq, snapIsComplete, false)
			notify(false)
			return
		}
		if err := s.engine.CheckConfigWithController(built.ConfigJSON, settings.ExternalController); err != nil {
			s.logDiagnostic(3, fmt.Sprintf("[appscan] late TUN catch-up config validation failed (seq=%d): %v", snapSeq, err))
			s.finishCatchupAttempt(expectedRuntimeGen, snapSeq, snapIsComplete, false)
			notify(false)
			return
		}
		updated := s.reloadWithRollbackForLateScanLocked(settings, built, nil, false, snapSeq, snapIsComplete)
		s.finishCatchupAttempt(expectedRuntimeGen, snapSeq, snapIsComplete, false)
		notify(updated)
		return
	}

	s.finishCatchupAttempt(expectedRuntimeGen, snapSeq, snapIsComplete, false)
	notify(false)
}

// reloadWithRollbackForLateScanLocked applies a late-scan candidate config while preserving
// controller degradation state and restoring the previous known-good runtime if startup fails.
// builtSnapSeq / builtIsComplete record the exact snapshot that candidateBuilt was compiled from
// so any newer scan finishing during CheckConfig or Start immediately schedules follow-up catch-up.
func (s *Server) reloadWithRollbackForLateScanLocked(
	settings model.AppSettings,
	candidateBuilt *config.RuntimeBuildOutput,
	candidateBridgeEntries []model.PerAppEntry,
	useFixedBridge bool,
	builtSnapSeq uint64,
	builtIsComplete bool,
) bool {
	prevBuilt := s.activeBuilt
	prevBridgeEntries := append([]model.PerAppEntry(nil), s.activeWinBridgeEntries...)
	prevSysProxy := s.activeSysProxy
	keepClashDegraded := settings.ExternalController.Enabled && !s.activeController.Enabled
	keepNativeDegraded := settings.ExternalController.Native.Enabled && !s.activeController.Native.Enabled
	prevWarning := ""
	if keepClashDegraded || keepNativeDegraded {
		prevWarning = s.lastError
	}

	startErr := s.startCoreWithOptionsLocked(candidateBuilt, startCoreOptions{
		allowControllerFallback:  true,
		preserveSystemProxy:      settings.SystemProxyEnabled && prevSysProxy,
		keepClashDegraded:        keepClashDegraded,
		keepNativeDegraded:       keepNativeDegraded,
		preservedWarning:         prevWarning,
		fixedWinBridgeEntries:    candidateBridgeEntries,
		useFixedWinBridgeEntries: useFixedBridge,
		skipLateAppScanCatchup:   true,
	})
	if startErr == nil {
		// Compare against the exact snapshot sequence baked into candidateBuilt, NOT the
		// current cache sequence, so scans completing during validation or startup are never missed.
		s.appsCacheMu.Lock()
		anyInFlight := s.installedScanRun != nil || s.installedPathsScanRun != nil
		newerComplete := !builtIsComplete && s.installedPathsCacheValid || (builtIsComplete && s.installedPathsAppliedSeq > builtSnapSeq)
		newerPartial := !builtIsComplete && !s.installedPathsCacheValid && s.installedPathsPartialSeq > builtSnapSeq
		s.appsCacheMu.Unlock()
		if !builtIsComplete || anyInFlight || newerComplete || newerPartial {
			appliedSeq := uint64(0)
			partialSeq := uint64(0)
			if builtIsComplete {
				appliedSeq = builtSnapSeq
			} else {
				partialSeq = builtSnapSeq
			}
			s.registerLateAppScanCatchup(s.runtimeGen, appliedSeq, partialSeq)
		}
		return true
	}

	s.logDiagnostic(2, fmt.Sprintf("[appscan] late-scan reload failed (%v); restoring previous working core", startErr))
	if prevBuilt != nil {
		rbErr := s.startCoreWithOptionsLocked(prevBuilt, startCoreOptions{
			allowControllerFallback:  true,
			preserveSystemProxy:      prevSysProxy,
			keepClashDegraded:        keepClashDegraded,
			keepNativeDegraded:       keepNativeDegraded,
			preservedWarning:         prevWarning,
			fixedWinBridgeEntries:    prevBridgeEntries,
			useFixedWinBridgeEntries: useFixedBridge,
			skipLateAppScanCatchup:   true,
		})
		if rbErr != nil {
			s.logDiagnostic(2, fmt.Sprintf("[appscan] rollback after late-scan reload failure also failed: %v", rbErr))
		}
	}
	return false
}

func (s *Server) resolveTunPerAppWithInstalled(settings model.AppSettings, installed []model.InstalledAppInfo) model.AppSettings {
	out := settings
	if !settings.TunEnabled || !settings.PerAppEnabled || len(settings.TunAppBundles) == 0 {
		return out
	}
	out.PerAppEntries = appbundle.CombineScopeEntries(s.dataDir, settings.TunAppBundles, settings.PerAppEntries, installed)
	return out
}

func (s *Server) resolveWinBridgeEntriesWithInstalled(settings model.AppSettings, installed []model.InstalledAppInfo) []model.PerAppEntry {
	if len(settings.WinBridgeBundles) == 0 {
		return append([]model.PerAppEntry(nil), settings.WinBridgeEntries...)
	}
	return appbundle.CombineScopeEntries(s.dataDir, settings.WinBridgeBundles, settings.WinBridgeEntries, installed)
}

func (s *Server) resolveTunPerApp(settings model.AppSettings) model.AppSettings {
	out := settings
	if !settings.TunEnabled || !settings.PerAppEnabled || len(settings.TunAppBundles) == 0 {
		return out
	}
	return s.resolveTunPerAppWithInstalled(settings, s.getInstalledAppsForCore())
}

func (s *Server) resolveWinBridgeEntries(settings model.AppSettings) []model.PerAppEntry {
	if len(settings.WinBridgeBundles) == 0 {
		return append([]model.PerAppEntry(nil), settings.WinBridgeEntries...)
	}
	return s.resolveWinBridgeEntriesWithInstalled(settings, s.getInstalledAppsForCore())
}

func (s *Server) enabledBundlesForScope(settings model.AppSettings, scope string) []string {
	if scope == "" {
		if runtime.GOOS == "windows" {
			scope = "winbridge"
		} else {
			scope = "tun"
		}
	}
	if scope == "tun" {
		return settings.TunAppBundles
	}
	return settings.WinBridgeBundles
}

func (s *Server) commitStatusLocked() model.CoreStatus {
	if s.stateRev.Load() == 0 {
		s.stateRev.CompareAndSwap(0, 1)
	}
	s.statusRev = s.stateRev.Add(1)
	st := s.currentStatus()
	s.lastStatus.Store(&st)
	return st
}

func (s *Server) probeStatusSnapshot() map[string]any {
	if s.opMu.TryLock() {
		st := s.currentStatus()
		var sysProxyEnabled bool
		if s.store != nil {
			sysProxyEnabled = systemProxyRequested(s.store.Settings())
		}
		sysProxyActive := s.activeSysProxy
		sysProxyTarget := s.activeSysProxyTarget
		s.opMu.Unlock()
		return map[string]any{
			"state":              string(st.State),
			"systemProxyEnabled": sysProxyEnabled,
			"systemProxyActive":  sysProxyActive,
			"systemProxyTarget":  sysProxyTarget,
			"systemProxyWaiting": st.SystemProxyWaiting,
			"opInProgress":       false,
		}
	}
	stateStr := string(model.StateStarting)
	waiting := false
	if st := s.lastStatus.Load(); st != nil {
		stateStr = string(st.State)
		waiting = st.SystemProxyWaiting
	}
	return map[string]any{
		"state":              stateStr,
		"systemProxyWaiting": waiting,
		"opInProgress":       true,
	}
}

type statusFlushWaiter struct {
	client  *clientConn
	flushed <-chan struct{}
}

func (s *Server) broadcastStatus(st model.CoreStatus) {
	var waiters []statusFlushWaiter

	s.statusEmitMu.Lock()
	if st.StatusRevision > 0 && st.StatusRevision <= s.lastEmittedStatusRev {
		s.statusEmitMu.Unlock()
		return
	}
	if st.StatusRevision > s.lastEmittedStatusRev {
		s.lastEmittedStatusRev = st.StatusRevision
	}
	raw, err := marshalNotificationFrame("event/coreState", st)
	if err == nil {
		s.clientsMu.RLock()
		for c := range s.clients {
			if !s.requireAuth || c.authed {
				if ch := c.enqueueNotification(raw, true, s.stopCh, true); ch != nil {
					waiters = append(waiters, statusFlushWaiter{client: c, flushed: ch})
				}
			}
		}
		s.clientsMu.RUnlock()
	}
	s.statusEmitMu.Unlock()

	if len(waiters) == 0 {
		return
	}
	timer := time.NewTimer(statusFlushGraceWindow)
	defer timer.Stop()
	for i, w := range waiters {
		select {
		case <-w.flushed:
		case <-s.stopCh:
			return
		case <-timer.C:
			w.client.stalled.Store(true)
			for _, rest := range waiters[i+1:] {
				select {
				case <-rest.flushed:
				default:
					rest.client.stalled.Store(true)
				}
			}
			return
		}
	}
}

func (s *Server) sysProxyOps() sysProxyDriver {
	if s.sysProxy != nil {
		return *s.sysProxy
	}
	return defaultSysProxyDriver
}

func (s *Server) currentStatus() model.CoreStatus {
	var settings model.AppSettings
	if s.store != nil {
		settings = s.store.Settings()
	}
	return s.currentStatusWithSettings(settings)
}

func (s *Server) currentStatusWithSettings(settings model.AppSettings) model.CoreStatus {
	return s.currentStatusWithSettingsAndRev(settings, s.stateRev.Load())
}

func (s *Server) currentStatusWithSettingsAndRev(settings model.AppSettings, rev uint64) model.CoreStatus {
	return s.statusWithPrivilege(settings, rev, elevate.Status(s.execPath))
}

func (s *Server) statusWithPrivilege(settings model.AppSettings, rev uint64, priv model.PrivilegeStatus) model.CoreStatus {
	requested := systemProxyRequested(settings)
	sysProxyActive := s.state == model.StateRunning && requested
	if s.manageSysProxyInCore() {
		sysProxyActive = s.sysProxyOps().isActive()
	} else if runtime.GOOS == "linux" {
		sysProxyActive = sysProxyActive && s.activeSysProxy && s.sessionProxyVerified
	}
	winBridgeActive := s.isWinBridgeActive()
	winBridgeStandby := s.isWinBridgeStandby()
	wantWinBridge := winbridge.Supported() && settings.WinBridgeEnabled && !settings.TunEnabled && !strings.EqualFold(settings.OutboundMode, "DIRECT")
	winBridgeState := model.WinBridgeStateOff
	winBridgeMsg := ""
	if s.state == model.StateRunning && (wantWinBridge || s.activeWinBridge) {
		switch {
		case winBridgeActive:
			winBridgeState = model.WinBridgeStateActive
		case winBridgeStandby:
			winBridgeState = model.WinBridgeStateStandby
			winBridgeMsg = "no apps selected"
		case s.winBridgeRecovering:
			winBridgeState = model.WinBridgeStateRecovering
			winBridgeMsg = s.winBridgeFailureMsg
		case s.winBridgeWaiting:
			winBridgeState = model.WinBridgeStateWaitingNetwork
			winBridgeMsg = s.winBridgeFailureMsg
		case s.winBridgeFailed:
			winBridgeState = model.WinBridgeStateFailed
			winBridgeMsg = s.winBridgeFailureMsg
		default:
			winBridgeState = model.WinBridgeStateFailed
			winBridgeMsg = s.winBridgeFailureMsg
		}
	} else if s.state == model.StateStarting && (wantWinBridge || s.recoveryWantBridge) && s.winBridgeRecovering {
		winBridgeState = model.WinBridgeStateRecovering
		winBridgeMsg = s.winBridgeFailureMsg
	} else if s.state == model.StateStopped && (wantWinBridge || s.recoveryWantBridge) {
		switch {
		case s.winBridgeRecovering:
			winBridgeState = model.WinBridgeStateRecovering
			winBridgeMsg = s.winBridgeFailureMsg
		case s.winBridgeWaiting:
			winBridgeState = model.WinBridgeStateWaitingNetwork
			winBridgeMsg = s.winBridgeFailureMsg
		case s.winBridgeFailed:
			winBridgeState = model.WinBridgeStateFailed
			winBridgeMsg = s.winBridgeFailureMsg
		}
	}
	if rev < s.statusRev {
		rev = s.statusRev
	}
	if rev == 0 {
		rev = 1
	}
	activeClashHost := ""
	activeClashPort := 0
	activeNativePort := 0
	nativeDashReady := false
	if s.state == model.StateRunning {
		if s.activeController.Enabled {
			activeClashHost = s.activeController.EffectiveHost()
			activeClashPort = s.activeController.Port
		}
		if s.activeController.Native.Enabled {
			activeNativePort = s.activeController.Native.Port
			nativeDashReady = s.activeNativeDashReady
		}
	}
	return model.CoreStatus{
		State:                s.state,
		StatusRevision:       rev,
		ServerInstanceId:     s.instanceID,
		ActiveProfileId:      s.activeProfileID,
		ActiveProfileName:    s.activeProfile,
		ConnectedSinceMs:     s.connectedSinceMs,
		SystemProxyActive:    sysProxyActive,
		SystemProxyWaiting:   platformSupportsPowerProxySync() && requested && (s.pendingResume.active || s.wantRunningAfterRecovery),
		TunActive:            s.tunActive,
		WinBridgeActive:      winBridgeActive,
		WinBridgeState:       winBridgeState,
		WinBridgeMessage:     winBridgeMsg,
		MixedPort:            settings.MixedPort,
		LastError:            s.lastError,
		CoreVersion:          engine.Version(),
		SingBoxVersion:       engine.SingBoxVersion(),
		RunningAsService:     elevate.IsRunningAsService(),
		PrivilegeAvailable:   priv.TunReady,
		ActiveClashHost:      activeClashHost,
		ActiveClashPort:      activeClashPort,
		ActiveNativePort:     activeNativePort,
		NativeDashboardReady: nativeDashReady,
		ControllerEpoch:      s.controllerEpoch,
	}
}

func (s *Server) stateSnapshot() model.StateSnapshot {
	// The service manager can block independently of the core's revision.
	priv := desktopPrivileges(s.execPath)
	s.opMu.Lock()
	defer s.opMu.Unlock()
	return s.stateSnapshotLocked(priv)
}

// Keep the live selector and its persisted reference under the same revision.
func (s *Server) stateSnapshotLocked(priv model.PrivilegeStatus) model.StateSnapshot {
	var (
		ss          store.StoreSnapshot
		capturedRev uint64
	)
	if s.store != nil {
		// Capture stateRev while holding store.mu.RLock so concurrent store mutations cannot
		// advance stateRev between copying persisted data and reading its revision.
		ss, capturedRev = s.store.SnapshotWithRev(s.stateRev.Load)
	} else {
		capturedRev = s.stateRev.Load()
	}
	ss.Settings.SystemProxyEnabled = systemProxyRequested(ss.Settings)
	status := s.statusWithPrivilege(ss.Settings, capturedRev, priv)
	instID := s.instanceID

	var runtimeGroups []model.OutboundGroupSnapshot
	var tailscaleStatus model.TailscaleStatusSnapshot
	if s.engine != nil {
		runtimeGroups = s.filteredRuntimeGroups(s.engine.OutboundGroups(), ss.Profiles)
		tailscaleStatus = s.engine.TailscaleStatus()
	} else {
		tailscaleStatus = model.TailscaleStatusSnapshot{Peers: []model.TailscalePeerStatus{}}
	}
	return model.StateSnapshot{
		SnapshotRevision: status.StatusRevision,
		ServerInstanceId: instID,
		Settings:         ss.Settings,
		Groups:           ss.Groups,
		Profiles:         ss.Profiles,
		Rules:            ss.Rules,
		RoutingProfiles:  ss.RoutingProfiles,
		// Manual DIRECT rules need mixed-in for DNS, route matching and accounting.
		EffectiveSysProxyBypass: []string{},
		PolicyGroups:            ss.PolicyGroups,
		RuntimeGroups:           runtimeGroups,
		Status:                  status,
		TailscaleStatus:         tailscaleStatus,
		Privilege:               priv,
		Timestamp:               model.NowMs(),
	}
}

func (s *Server) activeRoutingGroupID(settings model.AppSettings) int64 {
	return s.activeRoutingGroupIDFromStore(s.store, settings)
}

func (s *Server) activeRoutingGroupIDFromStore(source *store.Store, settings model.AppSettings) int64 {
	if source == nil {
		return 0
	}
	if settings.SelectedProfileId > 0 {
		if prof, ok := source.GetProfile(settings.SelectedProfileId); ok && prof.GroupID > 0 {
			if _, exists := source.GetGroup(prof.GroupID); exists {
				return prof.GroupID
			}
		}
	}
	if settings.SelectedGroupId > 0 {
		if _, exists := source.GetGroup(settings.SelectedGroupId); exists {
			return settings.SelectedGroupId
		}
	}
	if groups := source.Groups(); len(groups) > 0 {
		return groups[0].ID
	}
	return 0
}

type coreStartRequest struct {
	done   chan struct{}
	cancel context.CancelFunc
	err    error
}

func (s *Server) startCore() error { return s.startCoreChecked(nil) }

// Coalesce concurrent starts. Stop can cancel the download without waiting for
// network I/O under opMu. Authorization is checked again before publication.
func (s *Server) startCoreChecked(check func() error) (err error) {
	s.opMu.Lock()
	if check != nil {
		if err = check(); err != nil {
			s.opMu.Unlock()
			return err
		}
	}
	if current := s.pendingStart; current != nil {
		s.opMu.Unlock()
		<-current.done
		return current.err
	}
	ctx, cancel := context.WithCancel(context.Background())
	req := &coreStartRequest{done: make(chan struct{}), cancel: cancel}
	s.pendingStart = req
	gen := s.stopGen
	running := s.state == model.StateRunning
	s.opMu.Unlock()
	defer func() {
		cancel()
		s.opMu.Lock()
		if s.pendingStart == req {
			s.pendingStart = nil
		}
		req.err = err
		close(req.done)
		s.opMu.Unlock()
	}()
	if !running {
		s.bootstrapPendingCustomRuleSetsBeforeStart(ctx)
	}
	s.opMu.Lock()
	defer s.opMu.Unlock()
	if ctx.Err() != nil || gen != s.stopGen {
		return context.Canceled
	}
	if check != nil {
		if err = check(); err != nil {
			return err
		}
		if s.state == model.StateRunning {
			return nil
		}
		if err = s.agentCheck(s.store, false); err != nil {
			return err
		}
	}
	return s.startRequestedCoreLocked()
}

// pendingBootstrapRuleSets is read-only. A start preview and the actual start
// must agree on which missing dependencies the selected node can fetch.
func (s *Server) pendingBootstrapRuleSets(source *store.Store, settings model.AppSettings) (int64, []model.RuleSetEntry) {
	if s.rules == nil || !strings.EqualFold(settings.OutboundMode, "RULE") {
		return 0, nil
	}
	custom := source.CustomRuleSets()
	if len(custom) == 0 {
		return 0, nil
	}
	active, ok := source.GetProfile(settings.SelectedProfileId)
	if !ok {
		all := source.Profiles()
		if len(all) == 0 {
			return 0, nil
		}
		active = all[0]
	}
	// Raw custom configurations own their listeners and cannot be repurposed
	// as a loopback-only bootstrap proxy.
	if active.Config.Protocol == model.ProtocolCustom {
		return 0, nil
	}

	// Match runtimeBuilder.build even when the selected profile was removed.
	groupID := active.GroupID
	if groupID <= 0 {
		groupID = settings.SelectedGroupId
	}
	rules, _ := source.EffectiveRoutingForGroup(groupID, settings.PolicyGroupsEnabled, settings.ActiveRoutingProfileID)
	requested := make(map[string]bool)
	for _, r := range rules {
		if r.Enabled {
			for _, tag := range config.SplitTokens(r.RuleSets) {
				requested[strings.ToLower(tag)] = true
			}
		}
	}
	if settings.PolicyGroupsEnabled {
		for _, tag := range override.ExtractReferencedRuleSetTags(settings.OverrideJson) {
			requested[tag] = true
		}
	}

	var missing []model.RuleSetEntry
	for _, rs := range custom {
		if !requested[strings.ToLower(rs.Tag)] || engine.IsBundledRuleSetTag(rs.Tag) || rs.LastUpdatedMs > 0 {
			continue
		}
		if _, ready := s.rules.LocalFileInfo(rs.Tag, rs.Format); !ready {
			missing = append(missing, rs)
		}
	}
	return active.ID, missing
}

// No host integration or user-supplied listeners run during bootstrap.
func (s *Server) bootstrapPendingCustomRuleSetsBeforeStart(ctx context.Context) {
	settings := s.store.Settings()
	activeID, missing := s.pendingBootstrapRuleSets(s.store, settings)
	if len(missing) == 0 || ctx.Err() != nil {
		return
	}
	var missingErr *config.MissingRuleSetsError
	if _, err := s.buildRuntimeFromStore(s.store, activeID, settings, settings.OverrideJson); !errors.As(err, &missingErr) {
		return
	}

	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return
	}
	ephemeralPort := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()

	tempSettings := settings
	tempSettings.OutboundMode = "GLOBAL"
	tempSettings.MixedPort = ephemeralPort
	tempSettings.AllowLan = false
	tempSettings.TunEnabled = false
	tempSettings.WinBridgeEnabled = false
	tempSettings.SystemProxyEnabled = false
	tempSettings.ExternalController = controller.Settings{}
	// Pin the active node. A policy group's GLOBAL default may be DIRECT.
	tempSettings.PolicyGroupsEnabled = false
	tempSettings.Tailscale.Enabled = false
	tempSettings.OverrideJson = ""
	tempSettings.PerAppEnabled = false
	tempBuilt, err := s.buildRuntimeFromStore(s.store, activeID, tempSettings, "")
	if err != nil {
		return
	}
	tempDir, err := os.MkdirTemp("", "hacbox-rs-bootstrap-*")
	if err != nil {
		return
	}
	defer os.RemoveAll(tempDir)

	tempEng := engine.New(tempDir, filepath.Join(tempDir, "tmp"))
	if err := tempEng.Start(tempBuilt.ConfigJSON); err != nil {
		return
	}

	s.engine.LogHub().AppendSystem(2, fmt.Sprintf("bootstrapping %d pending custom rule-set(s) through temporary GLOBAL proxy", len(missing)))
	fetchCtx, cancel := context.WithTimeout(ctx, 45*time.Second)
	defer cancel()

	type fetchedItem struct {
		entry model.RuleSetEntry
		file  engine.RuleSetFileBackup
	}
	var fetched []fetchedItem
	for _, entry := range missing {
		if fetchCtx.Err() != nil {
			break
		}
		entryCtx, entryCancel := context.WithTimeout(fetchCtx, 20*time.Second)
		updated, file, dlErr := s.rules.FetchViaProxy(entryCtx, entry, settings.RuleSetSource, ephemeralPort)
		entryCancel()
		if dlErr == nil {
			fetched = append(fetched, fetchedItem{entry: updated, file: file})
		}
	}
	if err := tempEng.Stop(); err != nil {
		s.engine.LogHub().AppendSystem(3, "failed to stop temporary rule-set proxy")
		return
	}
	if len(fetched) == 0 || ctx.Err() != nil {
		return
	}

	release, err := s.lockRuleSetWriter()
	if err != nil {
		return
	}
	defer release()
	curByTag := make(map[string]model.RuleSetEntry, len(s.store.CustomRuleSets()))
	for _, rs := range s.store.CustomRuleSets() {
		curByTag[strings.ToLower(strings.TrimSpace(rs.Tag))] = rs
	}
	for _, item := range fetched {
		if ctx.Err() != nil {
			return
		}
		key := strings.ToLower(strings.TrimSpace(item.entry.Tag))
		cur, exists := curByTag[key]
		if !exists || cur.LastUpdatedMs > 0 {
			continue
		}
		if cur.URL != item.entry.URL || !strings.EqualFold(cur.Format, item.entry.Format) {
			continue
		}
		backup := s.rules.BackupLocalFiles(cur.Tag)
		if backup.Err() != nil {
			continue
		}
		err := s.rules.RestoreLocalFiles(item.file)
		if err == nil {
			_, err = s.store.SaveCustomRuleSet(item.entry)
		}
		if err != nil {
			if rb := s.rules.RestoreLocalFiles(backup); rb != nil {
				err = errors.Join(err, rb)
			}
			s.engine.LogHub().AppendSystem(3, fmt.Sprintf("bootstrap publish %q: %v", cur.Tag, err))
		}
	}
}

func (s *Server) startRequestedCoreLocked() error {
	s.wantRunningAfterRecovery = false
	s.recoveryOrigSince = 0
	s.recoveryWantBridge = false
	s.resetRecoveryCycleLocked()
	s.powerMu.Lock()
	s.bridgeHealHistory = nil
	s.powerMu.Unlock()
	return s.startCoreLocked()
}

type startCoreOptions struct {
	allowControllerFallback  bool
	preserveSystemProxy      bool
	requireSystemProxy       bool
	keepClashDegraded        bool
	keepNativeDegraded       bool
	preservedWarning         string
	sourceStore              *store.Store
	fixedWinBridgeEntries    []model.PerAppEntry
	useFixedWinBridgeEntries bool
	skipLateAppScanCatchup   bool
	builtPathsSeq            uint64
	hasBuiltPathsSeq         bool
	builtAppsDegraded        bool
	deferTrafficCommit       bool
}

func (s *Server) startCoreLocked() error {
	return s.startCoreWithOptionsLocked(nil, startCoreOptions{allowControllerFallback: true})
}

// Compare the effective proxy state, since an isolated macOS desktop can
// have a saved proxy preset without requesting a system proxy.
func (s *Server) sameSysProxyLocked(settings model.AppSettings) bool {
	if !s.activeSysProxy {
		return !systemProxyRequested(settings)
	}
	return s.canPreserveSysProxyOnReloadLocked(settings)
}

// canPreserveSysProxyOnReloadLocked returns true when the live core already holds the exact same
// system proxy endpoint and bypass list as the target reload settings. Skipping disable+enable
// across hot reloads prevents Windows from repeatedly broadcasting proxy-change notifications and
// disrupting active browser sockets.
func (s *Server) canPreserveSysProxyOnReloadLocked(settings model.AppSettings) bool {
	if s.state != model.StateRunning || !s.activeSysProxy || !systemProxyRequested(settings) || settings.MixedPort <= 0 {
		return false
	}
	target := fmt.Sprintf("127.0.0.1:%d", settings.MixedPort)
	if s.activeSysProxyTarget != target {
		return false
	}
	return slices.Equal(s.activeSysProxyBypass, sysproxy.DefaultBypassDomains)
}

func (s *Server) clearPreservedSysProxyOnStartFailureLocked(preserved bool) {
	if !preserved || s.wantRunningAfterRecovery {
		return
	}
	if s.manageSysProxyInCore() && s.activeSysProxy {
		if err := s.sysProxyOps().disable(s.userSID); err != nil {
			s.engine.LogHub().AppendSystem(3, "system proxy disable warning: "+err.Error())
		}
	}
	s.sessionProxyVerified = false
	s.activeSysProxy = false
	s.activeSysProxyTarget = ""
	s.activeSysProxyBypass = nil
}

// Only the Clash controller bakes names into its API. Tracker labels can
// change in place when the compiled configuration is otherwise identical.
func (s *Server) sameRuntimeProfiles(next controller.RuntimeProfiles, clashEnabled bool) bool {
	return next.ActiveID == s.activeProfiles.ActiveID && (!clashEnabled || maps.Equal(next.Names, s.activeProfiles.Names))
}

func (s *Server) refreshProfileNamesLocked(next controller.RuntimeProfiles) {
	if !maps.Equal(next.Names, s.activeProfiles.Names) {
		s.engine.UpdateProfileNames(next.Names)
		s.activeProfiles = next
	}
}

func runtimeProfiles(source *store.Store, built *config.RuntimeBuildOutput, activeID int64, clashEnabled bool) controller.RuntimeProfiles {
	var result controller.RuntimeProfiles
	if !built.MultiGroupMode {
		result.ActiveID = activeID
	}
	// Always populate compiled node_<id> display names so ActiveConnection chains
	// and MCP diagnostics show human-readable node names even when Clash API is off.
	// Build the lookup once; GetProfile scans the whole subscription per call.
	if len(built.TagToProfileID) > 0 || (clashEnabled && result.ActiveID > 0) {
		names := make(map[int64]string)
		for _, profile := range source.Profiles() {
			names[profile.ID] = profile.Name
		}
		result.Names = make(map[string]string, len(built.TagToProfileID)+1)
		for tag, id := range built.TagToProfileID {
			if n := names[id]; n != "" {
				result.Names[tag] = n
			}
		}
		if clashEnabled && result.ActiveID > 0 {
			result.Names["proxy"] = names[result.ActiveID]
		}
	}
	return result
}

func (s *Server) startCoreWithOptionsLocked(built *config.RuntimeBuildOutput, opts startCoreOptions) error {
	if s.bootstrap.Load() == bootstrapExpired {
		return net.ErrClosed
	}
	srcStore := opts.sourceStore
	if srcStore == nil {
		srcStore = s.store
	}
	settings := srcStore.Settings()
	if s.networkServiceChanging && (settings.TunEnabled || systemProxyRequested(settings)) {
		return errNetworkServiceChanging
	}
	// Restore before invalidating the old generation or stopping its listener.
	if !opts.preserveSystemProxy && s.manageSysProxyInCore() {
		if err := s.sysProxyOps().disable(s.userSID); err != nil {
			if s.state == model.StateRunning || s.sysProxyOps().isActive() {
				return fmt.Errorf("cannot release system proxy before reload: %w", err)
			}
			s.engine.LogHub().AppendSystem(3, "system proxy disable warning: "+err.Error())
		}
		s.sessionProxyVerified = false
		s.activeSysProxy = false
		s.activeSysProxyTarget = ""
		s.activeSysProxyBypass = nil
	}
	s.cancelBackgroundProxy()
	s.runtimeGen++
	ownerGen := s.runtimeGen
	s.deviceSuspended = false
	s.pendingResume = pendingResumeState{}
	s.pendingHeal = pendingHealState{}
	s.winBridgeWaiting = false
	s.winBridgeRecovering = false
	s.winBridgeFailed = false
	s.winBridgeFailureMsg = ""
	s.stuckPauseStreak = 0
	s.state = model.StateStarting
	s.lastError = ""
	s.broadcastStatus(s.commitStatusLocked())

	if s.winBridge != nil {
		s.winBridge.Stop()
	}
	_ = s.settleTrafficSnapshot(time.Now(), true, true)
	_ = s.stopAgentRuntimeLocked()
	if opts.deferTrafficCommit {
		// Pause traffic settlement after draining/stopping the old core and BEFORE
		// starting the candidate core on staged IDs so concurrent polls cannot
		// settle new-core deltas against pre-commit s.store / s.traffic.
		s.trafficMu.Lock()
		s.stagedTrafficPaused = true
		s.trafficMu.Unlock()
	}
	s.tunActive = false

	isDirect := strings.EqualFold(settings.OutboundMode, "DIRECT")

	var prof model.ProxyProfile
	var hasProf bool
	if !isDirect {
		prof, hasProf = srcStore.GetProfile(settings.SelectedProfileId)
		if !hasProf {
			if picked, ok := store.PickDefaultProfile(srcStore.Profiles(), 0); ok {
				prof = picked
				hasProf = true
				_, _ = srcStore.UpdateSettings(func(st *model.AppSettings) {
					st.SelectedProfileId = prof.ID
					st.SelectedGroupId = prof.GroupID
				})
				settings = srcStore.Settings()
			}
		}
		if !hasProf {
			s.clearPreservedSysProxyOnStartFailureLocked(opts.preserveSystemProxy)
			s.state = model.StateStopped
			s.lastError = "No proxy node selected. Please import a subscription or add a node first."
			s.broadcastStatus(s.commitStatusLocked())
			return fmt.Errorf("%s", s.lastError)
		}
	}

	useWinBridge := winbridge.Supported() && settings.WinBridgeEnabled && !settings.TunEnabled && !isDirect

	if err := s.checkNetworkPrivileges(settings, useWinBridge); err != nil {
		s.clearPreservedSysProxyOnStartFailureLocked(opts.preserveSystemProxy)
		s.state = model.StateStopped
		s.lastError = err.Error()
		s.broadcastStatus(s.commitStatusLocked())
		return err
	}

	s.clearPendingAppScanCatchup()
	needTunBundles := settings.TunEnabled && settings.PerAppEnabled && !useWinBridge && len(settings.TunAppBundles) > 0
	needBridgeBundles := useWinBridge && !opts.useFixedWinBridgeEntries && len(settings.WinBridgeBundles) > 0
	var (
		coreInstalled    []model.InstalledAppInfo
		coreAppliedSeq   uint64
		coreAppsDegraded bool
	)
	if !opts.skipLateAppScanCatchup {
		if built != nil && opts.hasBuiltPathsSeq && needTunBundles {
			// Candidate TUN config was pre-compiled against opts.builtPathsSeq; post-start
			// reconciliation below compares this exact seq against the live cache after startup.
			coreAppliedSeq = opts.builtPathsSeq
			coreAppsDegraded = opts.builtAppsDegraded
		} else if needTunBundles || needBridgeBundles {
			coreInstalled, coreAppliedSeq, coreAppsDegraded = s.getInstalledAppsForCoreWithMeta()
		}
	}

	coreSettings := s.resolveTunPerAppWithInstalled(settings, coreInstalled)
	if useWinBridge {
		// The native bridge handles per-app filtering in strict allowlist mode before forwarding to mixed-in;
		// keep sing-box per-app rules off so loopback connections from hacbox-core.exe aren't double-filtered.
		coreSettings.PerAppEnabled = false
	}

	activeID := int64(-1)
	if !isDirect {
		activeID = prof.ID
	}
	if !isDirect && built == nil && settings.PolicyGroupsEnabled && len(srcStore.Profiles()) > 0 {
		if err := s.repairDanglingSelectorsForGroup(srcStore, s.activeRoutingGroupIDFromStore(srcStore, settings), nil, true); err != nil {
			s.clearPreservedSysProxyOnStartFailureLocked(opts.preserveSystemProxy)
			s.state = model.StateStopped
			s.lastError = err.Error()
			s.broadcastStatus(s.commitStatusLocked())
			return err
		}
		settings = srcStore.Settings()
		if updatedProf, ok := srcStore.GetProfile(settings.SelectedProfileId); ok {
			prof = updatedProf
			activeID = prof.ID
		}
		coreSettings = s.resolveTunPerAppWithInstalled(settings, coreInstalled)
		if useWinBridge {
			coreSettings.PerAppEnabled = false
		}
	}
	if built == nil {
		var err error
		built, err = s.buildRuntimeFromStore(srcStore, activeID, coreSettings, settings.OverrideJson)
		if err != nil {
			s.clearPreservedSysProxyOnStartFailureLocked(opts.preserveSystemProxy)
			s.state = model.StateStopped
			s.lastError = err.Error()
			s.broadcastStatus(s.commitStatusLocked())
			return err
		}
	}

	effectiveController := settings.ExternalController
	effectiveController.SuppressCustom = false
	effectiveController.Native.SuppressCustom = false
	if opts.keepClashDegraded && effectiveController.Enabled {
		effectiveController.Enabled = false
		effectiveController.SuppressCustom = true
	}
	if opts.keepNativeDegraded && effectiveController.Native.Enabled {
		effectiveController.Native.Enabled = false
		effectiveController.Native.SuppressCustom = true
	}
	nativeDashReady := false
	if effectiveController.Native.Enabled && effectiveController.Native.Dashboard {
		workDir := filepath.Join(s.dataDir, "runtime")
		if dashSrc := engine.ResolveBundledDashboardDir(s.rulesetDir, s.execPath); dashSrc != "" {
			nativeDashReady = engine.EnsureBundledDashboard(workDir, dashSrc)
		} else {
			nativeDashReady = engine.VerifyInstalledDashboardDir(workDir)
		}
		if !nativeDashReady {
			// Keep native gRPC API running without enabling an incomplete/missing offline dashboard.
			effectiveController.Native.Dashboard = false
			s.engine.LogHub().AppendSystem(3, "sing-box dashboard assets missing or incomplete; disabling built-in dashboard for this session")
		}
	}
	controllerWarning := ""
	if opts.keepClashDegraded || opts.keepNativeDegraded {
		controllerWarning = opts.preservedWarning
	}
	profiles := runtimeProfiles(srcStore, built, activeID, effectiveController.Enabled)
	var onTunLost func(error)
	if runtime.GOOS == "darwin" && settings.TunEnabled {
		onTunLost = func(err error) { go s.handleTunLost(ownerGen, err) }
	}
	startErr := s.engine.StartWithProfiles(built.ConfigJSON, effectiveController, profiles, onTunLost)
	if startErr != nil && opts.allowControllerFallback && (effectiveController.Enabled || effectiveController.Native.Enabled) {
		firstMsg := startErr.Error()
		hadClash := effectiveController.Enabled
		hadNative := effectiveController.Native.Enabled
		for _, candidate := range controller.BuildFallbackPlan(effectiveController, firstMsg) {
			s.engine.LogHub().AppendSystem(3, fmt.Sprintf(
				"external controller start failed (%s); retrying with clash=%t, native=%t",
				firstMsg, candidate.Enabled, candidate.Native.Enabled,
			))
			if retryErr := s.engine.StartWithProfiles(built.ConfigJSON, candidate, profiles, onTunLost); retryErr == nil {
				effectiveController = candidate
				if !candidate.Native.Enabled || !candidate.Native.Dashboard {
					nativeDashReady = false
				}
				clashDropped := hadClash && !candidate.Enabled
				nativeDropped := hadNative && !candidate.Native.Enabled
				switch {
				case clashDropped && !nativeDropped:
					controllerWarning = "Clash API disabled for this session: " + firstMsg
				case nativeDropped && !clashDropped:
					controllerWarning = "sing-box API disabled for this session: " + firstMsg
				default:
					controllerWarning = "External API disabled for this session: " + firstMsg
				}
				s.engine.LogHub().AppendSystem(3, controllerWarning)
				startErr = nil
				break
			}
		}
	}
	if startErr != nil {
		err := tagControllerBindError(startErr, effectiveController)
		s.clearPreservedSysProxyOnStartFailureLocked(opts.preserveSystemProxy)
		s.state = model.StateStopped
		s.activeController = controller.Settings{}
		s.activeNativeDashReady = false
		s.lastError = err.Error()
		s.broadcastStatus(s.commitStatusLocked())
		return err
	}
	s.engine.SetPrimaryTag(built.PrimaryTag)
	if len(built.DesiredSelections) > 0 {
		s.engine.ApplySelections(built.DesiredSelections)
	}
	for _, w := range built.Warnings {
		s.engine.LogHub().AppendSystem(3, "topology warning: "+w)
	}

	var activeBridgeEntries []model.PerAppEntry
	if useWinBridge && s.winBridge != nil {
		if opts.useFixedWinBridgeEntries {
			activeBridgeEntries = append([]model.PerAppEntry(nil), opts.fixedWinBridgeEntries...)
		} else {
			activeBridgeEntries = s.resolveWinBridgeEntriesWithInstalled(settings, coreInstalled)
		}
		err := s.winBridge.Start(winbridge.Config{
			OwnerSpec:    s.userSID,
			CoreExecPath: s.execPath,
			MixedPort:    settings.MixedPort,
			ProxyDialer:  winbridge.MixedUDPDialer(settings.MixedPort),
			RouteTCP:     s.engine.RouteBridgeTCP,
			RouteUDP:     s.engine.RouteBridgeUDP,
			BypassMode:   false, // Transparent Proxy is strictly Allowlist ("proxy selected apps only")
			Entries:      activeBridgeEntries,
			LogFunc:      s.logDiagnostic,
			OnFatalError: func(reason string) {
				s.scheduleBridgeRecoveryForGen(ownerGen, reason)
			},
			OnStateChange: func(active bool, reason string) {
				s.handleWinBridgeStateChangeForGen(ownerGen, active, reason)
			},
		})
		if err != nil {
			_ = s.stopAgentRuntimeLocked()
			s.clearPreservedSysProxyOnStartFailureLocked(opts.preserveSystemProxy)
			s.state = model.StateStopped
			s.lastError = err.Error()
			s.winBridgeFailed = true
			s.winBridgeFailureMsg = err.Error()
			s.logDiagnostic(2, "[winbridge] startup failed: "+err.Error())
			s.broadcastStatus(s.commitStatusLocked())
			return err
		}
	}

	var effectiveBypass []string
	s.activeSysProxy = systemProxyRequested(settings)
	if s.activeSysProxy && settings.MixedPort > 0 {
		s.activeSysProxyTarget = fmt.Sprintf("127.0.0.1:%d", settings.MixedPort)
		effectiveBypass = sysproxy.DefaultBypassDomains
		s.activeSysProxyBypass = slices.Clone(effectiveBypass)
	} else {
		s.activeSysProxyTarget = ""
		s.activeSysProxyBypass = nil
	}
	var proxyStartErr error
	if s.activeSysProxy && !opts.preserveSystemProxy && s.manageSysProxyInCore() {
		if err := s.sysProxyOps().enable("127.0.0.1", settings.MixedPort, effectiveBypass, s.userSID); err != nil {
			s.sessionProxyVerified = false
			s.activeSysProxy = false
			s.activeSysProxyTarget = ""
			s.activeSysProxyBypass = nil
			if opts.requireSystemProxy {
				// Record the running candidate before rollback so a pending
				// restore can still protect its listener.
				proxyStartErr = fmt.Errorf("enable system proxy on new port: %w", err)
			}
			warning := "system proxy enable warning: " + err.Error()
			s.engine.LogHub().AppendSystem(3, warning)
			controllerWarning = strings.TrimSpace(controllerWarning + "\n" + warning)
		}
	}

	s.claimBootstrap()
	s.state = model.StateRunning
	s.attachRemoteRuntime()
	s.wantRunningAfterRecovery = false
	s.recoveryOrigSince = 0
	s.recoveryWantBridge = false
	s.tunActive = settings.TunEnabled
	s.activeConfigJSON = built.ConfigJSON
	s.activeBuilt = built
	s.activeProfiles = profiles
	if s.traffic != nil && !opts.deferTrafficCommit {
		s.trafficMu.Lock()
		s.traffic.BeginSession()
		s.trafficMu.Unlock()
	}
	s.activeController = effectiveController
	s.activeNativeDashReady = nativeDashReady
	s.lastError = controllerWarning
	s.controllerEpoch++
	s.sessionProxyVerified = false
	s.activeWinBridge = useWinBridge
	s.activeWinBridgeEntries = activeBridgeEntries
	s.connectedSinceMs = model.NowMs()
	if isDirect {
		s.activeProfileID = -1
		s.activeProfile = "Direct"
	} else {
		s.activeProfileID = prof.ID
		s.activeProfile = prof.Name
	}
	if !opts.skipLateAppScanCatchup && (needTunBundles || needBridgeBundles) {
		// Re-check AFTER engine/bridge startup completes so any scan started or finished
		// during validation or startup is reconciled against the exact seq baked into this core.
		s.appsCacheMu.Lock()
		anyInFlight := s.installedScanRun != nil || s.installedPathsScanRun != nil
		newerComplete := s.installedPathsCacheValid && s.installedPathsAppliedSeq > coreAppliedSeq
		newerPartial := !s.installedPathsCacheValid && s.installedPathsPartialSeq > 0
		s.appsCacheMu.Unlock()
		if coreAppsDegraded || anyInFlight || newerComplete || newerPartial {
			s.registerLateAppScanCatchup(ownerGen, coreAppliedSeq, 0)
		}
	}
	s.broadcastStatus(s.commitStatusLocked())
	return proxyStartErr
}

func (s *Server) stopCore() error {
	s.opMu.Lock()
	defer s.opMu.Unlock()
	return s.stopCoreLocked()
}

func (s *Server) stopCoreLocked() error {
	if s.pendingStart != nil {
		s.pendingStart.cancel()
		s.pendingStart = nil
	}
	if s.bootstrap.Load() == bootstrapExpired {
		return nil
	}
	hadPendingRecovery := s.wantRunningAfterRecovery ||
		s.recoveryWantBridge ||
		s.pendingResume.active ||
		s.pendingHeal.active ||
		s.winBridgeWaiting ||
		s.winBridgeRecovering ||
		s.winBridgeFailed
	// Restoring network preferences can require interactive approval. Do it
	// before invalidating the running generation or releasing the TUN/bridge.
	wasRunning := s.state == model.StateRunning
	if s.state != model.StateStopped {
		s.state = model.StateStopping
		s.broadcastStatus(s.commitStatusLocked())
	}
	var proxyErr error
	if s.manageSysProxyInCore() {
		driver := s.sysProxyOps()
		proxyErr = driver.disable(s.userSID)
		if proxyErr != nil && wasRunning && driver.isActive() {
			select {
			case <-s.stopCh:
				// Shutdown must finish. Keep the driver's recovery journal.
			default:
				s.state = model.StateRunning
				s.broadcastStatus(s.commitStatusLocked())
				return fmt.Errorf("system proxy is still active, keeping the local listener running. Retry disconnect: %w", proxyErr)
			}
		}
	}
	s.cancelBackgroundProxy()
	s.stopGen++
	s.runtimeGen++
	s.clearPendingAppScanCatchup()
	s.activeWinBridgeEntries = nil
	s.wantRunningAfterRecovery = false
	s.recoveryOrigSince = 0
	s.recoveryWantBridge = false
	s.pendingResume = pendingResumeState{}
	s.pendingHeal = pendingHealState{}
	s.resetRecoveryCycleLocked()
	s.winBridgeWaiting = false
	s.winBridgeRecovering = false
	s.winBridgeFailed = false
	s.winBridgeFailureMsg = ""
	s.stuckPauseStreak = 0
	s.powerMu.Lock()
	s.bridgeHealHistory = nil
	s.powerMu.Unlock()
	if s.winBridge != nil {
		s.winBridge.Stop()
	}
	if s.state == model.StateStopped {
		s.sessionProxyVerified = false
		s.activeSysProxy = false
		s.activeSysProxyTarget = ""
		s.activeSysProxyBypass = nil
		if hadPendingRecovery {
			s.broadcastStatus(s.commitStatusLocked())
		}
		return proxyErr
	}
	_ = s.settleTrafficSnapshot(time.Now(), true, true)
	err := errors.Join(proxyErr, s.stopAgentRuntimeLocked())
	s.state = model.StateStopped
	s.tunActive = false
	s.activeConfigJSON = ""
	s.activeBuilt = nil
	s.activeProfiles = controller.RuntimeProfiles{}
	s.activeController = controller.Settings{}
	s.activeNativeDashReady = false
	s.activeWinBridge = false
	s.sessionProxyVerified = false
	s.activeSysProxy = false
	s.activeSysProxyTarget = ""
	s.activeSysProxyBypass = nil
	s.connectedSinceMs = 0
	s.broadcastStatus(s.commitStatusLocked())
	return err
}

func (s *Server) reloadCoreIfRunning() error {
	s.opMu.Lock()
	defer s.opMu.Unlock()
	return s.reloadCoreIfRunningLocked()
}

func (s *Server) reloadCoreIfRunningLocked() error {
	if s.state != model.StateRunning {
		return nil
	}
	s.resetRecoveryCycleLocked()
	settings := s.store.Settings()
	return s.startCoreWithOptionsLocked(nil, startCoreOptions{
		allowControllerFallback: true,
		preserveSystemProxy:     s.canPreserveSysProxyOnReloadLocked(settings),
	})
}

// applyStagedRuntimeMutation runs mutate on an isolated Store clone, pre-validates the
// resulting runtime config BEFORE touching disk or tearing down a live core, starts the
// new core from the staged view BEFORE committing to live storage (so a late OS-level start
// failure leaves live storage, concurrent commits, and settled traffic 100% untouched), and
// commits with optimistic revision checking and config-verified rebase on concurrent writes.
func (s *Server) applyStagedRuntimeMutation(
	reason string,
	mutate func(staged *store.Store) (needReload bool, err error),
) error {
	s.opMu.Lock()
	defer s.opMu.Unlock()
	return s.applyStagedRuntimeMutationLocked(reason, mutate)
}

func (s *Server) buildAndCheckStagedRuntimeLocked(
	reason string,
	staged *store.Store,
) (*config.RuntimeBuildOutput, uint64, bool, error) {
	settings := staged.Settings()
	isDirect := strings.EqualFold(settings.OutboundMode, "DIRECT")
	activeID := int64(-1)
	if !isDirect {
		prof, ok := staged.GetProfile(settings.SelectedProfileId)
		if !ok {
			if all := staged.Profiles(); len(all) > 0 {
				prof = all[0]
				ok = true
			}
		}
		if !ok {
			return nil, 0, false, fmt.Errorf("no proxy node selected for running core")
		}
		activeID = prof.ID
	}
	useWinBridge := winbridge.Supported() && settings.WinBridgeEnabled && !settings.TunEnabled && !isDirect
	var (
		builtPathsSeq uint64
		builtDegraded bool
		coreSettings  = settings
	)
	if settings.TunEnabled && settings.PerAppEnabled && !useWinBridge && len(settings.TunAppBundles) > 0 {
		var installed []model.InstalledAppInfo
		installed, builtPathsSeq, builtDegraded = s.getInstalledAppsForCoreWithMeta()
		coreSettings = s.resolveTunPerAppWithInstalled(settings, installed)
	}
	if useWinBridge {
		coreSettings.PerAppEnabled = false
	}
	built, err := s.buildRuntimeFromStore(staged, activeID, coreSettings, settings.OverrideJson)
	if err != nil {
		return nil, 0, false, err
	}
	if err := s.engine.CheckConfigWithController(built.ConfigJSON, settings.ExternalController); err != nil {
		return nil, 0, false, fmt.Errorf("%s validation failed: %w", reason, err)
	}
	return built, builtPathsSeq, builtDegraded, nil
}

func (s *Server) applyStagedRuntimeMutationLocked(
	reason string,
	mutate func(staged *store.Store) (needReload bool, err error),
) error {
	return s.commitStagedLocked(reason, mutate, stagedOptions{})
}

type stagedOptions struct {
	endpoint         *agentEndpoint
	trafficRemap     map[int64]int64
	reconcileTraffic func(ts *store.TrafficStore, beforeProfiles, afterProfiles []model.ProxyProfile)
	// Rule files may change without changing their paths in the runtime JSON.
	restoreFiles func() error
}

func (s *Server) commitStagedLocked(reason string, mutate func(*store.Store) (bool, error), opts stagedOptions) error {
	var startedCandidate bool
	defer func() {
		if !startedCandidate {
			return
		}
		s.trafficMu.Lock()
		s.stagedTrafficPaused = false
		s.trafficMu.Unlock()
	}()
	prepare := func() (*store.Store, func(drainBefore bool) error) {
		var view *store.Store
		var commit func() error
		if opts.trafficRemap != nil {
			view, commit = s.store.PrepareAgentSubscription(opts.trafficRemap)
		} else {
			view, commit = s.store.PrepareSubscription()
		}
		publish := func() error {
			return s.publishAgentMutation(opts.endpoint, func() error {
				if s.remote.port.Load() != 0 {
					if err := s.checkRemotePort(view.Settings()); err != nil {
						return err
					}
				}
				return commit()
			})
		}
		if opts.trafficRemap != nil || opts.reconcileTraffic != nil {
			return view, func(drainBefore bool) error {
				return s.commitWithTraffic(publish, drainBefore, opts.trafficRemap, opts.reconcileTraffic)
			}
		}
		return view, func(bool) error { return publish() }
	}
	restoreCore := func() error {
		if opts.restoreFiles != nil {
			if err := opts.restoreFiles(); err != nil {
				return err
			}
		}
		return s.startCoreLocked()
	}
	for attempt := 0; attempt < 3; attempt++ {
		staged, commit := prepare()
		needReload, err := mutate(staged)
		if err != nil {
			return err
		}
		if runtime.GOOS == "darwin" {
			if err := s.checkMacOSModeChange(s.store.Settings(), staged.Settings()); err != nil {
				return err
			}
		}

		if s.remote.port.Load() != 0 {
			if err := s.checkRemotePort(staged.Settings()); err != nil {
				return err
			}
		}
		if !needReload || s.state != model.StateRunning {
			if err := commit(true); err != nil {
				if errors.Is(err, store.ErrStagedRevisionConflict) && attempt < 2 {
					continue
				}
				return err
			}
			return nil
		}

		built, builtPathsSeq, builtDegraded, err := s.buildAndCheckStagedRuntimeLocked(reason, staged)
		if err != nil {
			return err
		}

		// Skip tearing down and restarting the live core when the staged mutation produces the
		// exact same effective sing-box runtime config, controller, bridge, and sysproxy state
		// (e.g. editing a disabled rule or a rule in an inactive routing profile).
		stagedSettings := staged.Settings()
		stagedDirect := strings.EqualFold(stagedSettings.OutboundMode, "DIRECT")
		stagedActiveID, stagedActiveName := int64(-1), "Direct"
		if !stagedDirect {
			if prof, ok := staged.GetProfile(stagedSettings.SelectedProfileId); ok {
				stagedActiveID, stagedActiveName = prof.ID, prof.Name
			} else if all := staged.Profiles(); len(all) > 0 {
				stagedActiveID, stagedActiveName = all[0].ID, all[0].Name
			}
		}
		stagedUseWinBridge := winbridge.Supported() && stagedSettings.WinBridgeEnabled && !stagedSettings.TunEnabled && !stagedDirect
		stagedWinBridgeSame := stagedUseWinBridge == s.activeWinBridge &&
			(!stagedUseWinBridge || reflect.DeepEqual(s.resolveWinBridgeEntries(stagedSettings), s.activeWinBridgeEntries))
		profiles := runtimeProfiles(staged, built, stagedActiveID, stagedSettings.ExternalController.Enabled)
		if opts.restoreFiles == nil && s.activeConfigJSON != "" &&
			built.ConfigJSON == s.activeConfigJSON &&
			s.sameRuntimeProfiles(profiles, stagedSettings.ExternalController.Enabled) &&
			stagedSettings.ExternalController.RuntimeEqual(s.activeController) &&
			stagedWinBridgeSame &&
			s.sameSysProxyLocked(stagedSettings) {
			if err := commit(true); err != nil {
				if errors.Is(err, store.ErrStagedRevisionConflict) && attempt < 2 {
					continue
				}
				return err
			}
			s.activeProfileID, s.activeProfile = stagedActiveID, stagedActiveName
			s.refreshProfileNamesLocked(profiles)
			s.engine.SetPrimaryTag(built.PrimaryTag)
			if len(built.DesiredSelections) > 0 {
				s.engine.ApplySelections(built.DesiredSelections)
			}
			return nil
		}

		// Start the candidate core from staged BEFORE committing to s.store so any late start
		// failure (e.g. OS port conflict) never requires full-store rollback and never discards
		// concurrent commits or traffic settled from the previous core.
		if !s.agentActive(opts.endpoint) {
			return agent.ErrDenied
		}
		s.resetRecoveryCycleLocked()
		startedCandidate = true
		if startErr := s.startCoreWithOptionsLocked(built, startCoreOptions{
			allowControllerFallback: true,
			preserveSystemProxy:     s.canPreserveSysProxyOnReloadLocked(stagedSettings),
			sourceStore:             staged,
			builtPathsSeq:           builtPathsSeq,
			hasBuiltPathsSeq:        true,
			builtAppsDegraded:       builtDegraded,
			deferTrafficCommit:      true,
		}); startErr != nil {
			restartErr := restoreCore()
			if restartErr != nil {
				return fmt.Errorf("reload after %s failed: %w (previous core restart failed: %v)", reason, startErr, restartErr)
			}
			return fmt.Errorf("reload after %s failed (restored previous core): %w", reason, startErr)
		}

		if s.onBeforeStagedCommitHook != nil {
			s.onBeforeStagedCommitHook()
		}
		commitErr := commit(false)
		for rebase := 0; errors.Is(commitErr, store.ErrStagedRevisionConflict) && rebase < 3; rebase++ {
			freshStaged, freshCommit := prepare()
			freshNeedReload, mErr := mutate(freshStaged)
			if mErr != nil {
				commitErr = mErr
				break
			}
			if !freshNeedReload {
				// Mutation became a no-op on the latest store (e.g. target group became empty):
				// commit if needed and restore the live core to match the committed store.
				if err := freshCommit(false); err != nil {
					commitErr = err
					if errors.Is(err, store.ErrStagedRevisionConflict) {
						continue
					}
					break
				}
				if restartErr := restoreCore(); restartErr != nil {
					return fmt.Errorf("restore core after %s conflict failed: %w", reason, restartErr)
				}
				return nil
			}
			freshBuilt, freshPathsSeq, freshDegraded, bErr := s.buildAndCheckStagedRuntimeLocked(reason, freshStaged)
			if bErr != nil {
				commitErr = bErr
				break
			}
			// Only restart the core if the concurrent write actually altered the compiled runtime
			// config or selections; harmless concurrent writes (e.g. duplicating an inactive routing
			// profile) reuse the already-running instance with zero extra restart.
			if !s.agentActive(opts.endpoint) {
				commitErr = agent.ErrDenied
				break
			}
			if freshBuilt.ConfigJSON != built.ConfigJSON ||
				freshBuilt.PrimaryTag != built.PrimaryTag ||
				!reflect.DeepEqual(freshBuilt.DesiredSelections, built.DesiredSelections) {
				s.resetRecoveryCycleLocked()
				freshSettings := freshStaged.Settings()
				if startErr := s.startCoreWithOptionsLocked(freshBuilt, startCoreOptions{
					allowControllerFallback: true,
					preserveSystemProxy:     s.canPreserveSysProxyOnReloadLocked(freshSettings),
					sourceStore:             freshStaged,
					builtPathsSeq:           freshPathsSeq,
					hasBuiltPathsSeq:        true,
					builtAppsDegraded:       freshDegraded,
					deferTrafficCommit:      true,
				}); startErr != nil {
					commitErr = startErr
					break
				}
				built = freshBuilt
			}
			commitErr = freshCommit(false)
		}
		if commitErr != nil {
			if restartErr := restoreCore(); restartErr != nil {
				return fmt.Errorf("commit after %s failed: %w (previous core restore failed: %v)", reason, commitErr, restartErr)
			}
			return fmt.Errorf("commit after %s failed (restored previous core): %w", reason, commitErr)
		}
		s.trafficMu.Lock()
		if s.traffic != nil {
			s.traffic.BeginSession()
		}
		s.stagedTrafficPaused = false
		s.trafficMu.Unlock()
		startedCandidate = false
		return nil
	}
	return store.ErrStagedRevisionConflict
}

// validateAndReloadWithRollback checks the candidate before stopping the live core
// and restarts the previous configuration if the new one fails to start.
func (s *Server) validateAndReloadWithRollback(reason string, rollback func() error) error {
	s.opMu.Lock()
	defer s.opMu.Unlock()
	if s.state != model.StateRunning {
		return nil
	}
	settings := s.store.Settings()
	isDirect := strings.EqualFold(settings.OutboundMode, "DIRECT")
	activeID := int64(-1)
	if !isDirect {
		prof, ok := s.store.GetProfile(settings.SelectedProfileId)
		if !ok {
			if all := s.store.Profiles(); len(all) > 0 {
				prof = all[0]
				ok = true
			}
		}
		if !ok {
			if rollback != nil {
				if rbErr := rollback(); rbErr != nil {
					return fmt.Errorf("no proxy node selected for running core (rollback failed: %v)", rbErr)
				}
			}
			return fmt.Errorf("no proxy node selected for running core")
		}
		activeID = prof.ID
	}
	useWinBridge := winbridge.Supported() && settings.WinBridgeEnabled && !settings.TunEnabled && !isDirect
	coreSettings := s.resolveTunPerApp(settings)
	if useWinBridge {
		coreSettings.PerAppEnabled = false
	}
	built, err := s.buildActiveRuntimeWithOverrides(activeID, coreSettings, settings.OverrideJson)
	if err != nil {
		if rollback != nil {
			if rbErr := rollback(); rbErr != nil {
				return fmt.Errorf("%w (rollback failed: %v)", err, rbErr)
			}
		}
		return err
	}
	if err := s.engine.CheckConfigWithController(built.ConfigJSON, settings.ExternalController); err != nil {
		if rollback != nil {
			if rbErr := rollback(); rbErr != nil {
				return fmt.Errorf("%s validation failed: %w (rollback failed: %v)", reason, err, rbErr)
			}
		}
		return fmt.Errorf("%s validation failed: %w", reason, err)
	}
	s.resetRecoveryCycleLocked()
	if startErr := s.startCoreWithOptionsLocked(built, startCoreOptions{
		allowControllerFallback: true,
		preserveSystemProxy:     s.canPreserveSysProxyOnReloadLocked(settings),
	}); startErr != nil {
		var rbErr error
		if rollback != nil {
			rbErr = rollback()
		}
		// Explicitly restart the previously running core even though startCoreLocked set StateStopped.
		restartErr := s.startCoreLocked()
		switch {
		case rbErr != nil && restartErr != nil:
			return fmt.Errorf("reload after %s failed: %w (rollback failed: %v; core restore failed: %v)", reason, startErr, rbErr, restartErr)
		case rbErr != nil:
			return fmt.Errorf("reload after %s failed: %w (rollback failed: %v)", reason, startErr, rbErr)
		case restartErr != nil:
			return fmt.Errorf("reload after %s failed: %w (previous core restart failed: %v)", reason, startErr, restartErr)
		default:
			return fmt.Errorf("reload after %s failed (restored previous core): %w", reason, startErr)
		}
	}
	return nil
}

func (s *Server) validateAndReloadAfterRuleSetChange(rollback func() error) error {
	return s.validateAndReloadWithRollback("rule-set update", rollback)
}

func ruleSetBackupBytesChanged(before, after engine.RuleSetFileBackup) bool {
	if before.HasSrs != after.HasSrs || !bytes.Equal(before.SrsData, after.SrsData) {
		return true
	}
	if before.HasJson != after.HasJson || !bytes.Equal(before.JsonData, after.JsonData) {
		return true
	}
	return false
}

// isAnyRuleSetReferencedInActiveCore returns true when the running core's active sing-box config
// (or any enabled rule in the active routing profile) actually references at least one tag in `tags`.
func (s *Server) isAnyRuleSetReferencedInActiveCore(tags []string) bool {
	if len(tags) == 0 {
		return false
	}
	s.opMu.Lock()
	running := s.state == model.StateRunning
	activeCfg := s.activeConfigJSON
	s.opMu.Unlock()
	if !running {
		return false
	}
	want := make(map[string]struct{}, len(tags))
	for _, t := range tags {
		norm := strings.ToLower(strings.TrimSpace(t))
		if norm != "" {
			want[norm] = struct{}{}
		}
	}
	if len(want) == 0 {
		return false
	}
	if activeCfg != "" {
		lowerCfg := strings.ToLower(activeCfg)
		for tag := range want {
			if strings.Contains(lowerCfg, `"`+tag+`"`) {
				return true
			}
		}
	}
	settings := s.store.Settings()
	activeProfileID := strings.TrimSpace(settings.ActiveRoutingProfileID)
	if activeProfileID == "" {
		activeProfileID = model.DefaultRoutingProfileID
	}
	for _, r := range s.store.Rules() {
		if !r.Enabled {
			continue
		}
		rp := strings.TrimSpace(r.ProfileID)
		if rp == "" {
			rp = model.DefaultRoutingProfileID
		}
		if rp != activeProfileID {
			continue
		}
		for _, tok := range config.SplitTokens(r.RuleSets) {
			if _, ok := want[strings.ToLower(strings.TrimSpace(tok))]; ok {
				return true
			}
		}
	}
	return false
}

func (s *Server) findRulesReferencingRuleSet(tag string) []string {
	target := strings.ToLower(strings.TrimSpace(tag))
	if target == "" {
		return nil
	}
	var names []string
	for _, r := range s.store.Rules() {
		if !r.Enabled {
			continue
		}
		for _, tok := range config.SplitTokens(r.RuleSets) {
			if strings.EqualFold(strings.TrimSpace(tok), target) {
				label := strings.TrimSpace(r.Name)
				if label == "" {
					label = fmt.Sprintf("#%d", r.ID)
				}
				names = append(names, label)
				break
			}
		}
	}
	settings := s.store.Settings()
	if settings.PolicyGroupsEnabled && slices.Contains(override.ExtractReferencedRuleSetTags(settings.OverrideJson), target) {
		names = append(names, "configuration override")
	}
	return names
}

func isAddrNotAvailableError(err error) bool {
	if err == nil {
		return false
	}
	msg := strings.ToLower(err.Error())
	return strings.Contains(msg, "cannot assign requested address") ||
		strings.Contains(msg, "can't assign requested address") ||
		strings.Contains(msg, "requested address is not valid") ||
		strings.Contains(msg, "addrnotavail")
}

// A different process may claim the port after we probe it. Keep the old
// listener settings and proxy available if the new controller cannot start.
func tagControllerBindError(err error, next controller.Settings) error {
	if err == nil {
		return nil
	}
	msg := strings.ToLower(err.Error())
	addrUnavailable := isAddrNotAvailableError(err)
	isBind := addrUnavailable ||
		strings.Contains(msg, "bind:") ||
		strings.Contains(msg, "address already in use") ||
		strings.Contains(msg, "only one usage of each socket address")
	if !isBind {
		return err
	}
	if next.Enabled && (strings.Contains(msg, strings.ToLower(next.Address())) ||
		strings.Contains(msg, "external controller") ||
		strings.Contains(msg, "clash")) {
		if addrUnavailable {
			return fmt.Errorf("controller_host_unavailable:clash:%s: %w", next.EffectiveHost(), err)
		}
		return fmt.Errorf("controller_port_busy:clash:%d: %w", next.Port, err)
	}
	if next.Native.Enabled && (strings.Contains(msg, strings.ToLower(next.Native.Address())) ||
		strings.Contains(msg, "service/api")) {
		if addrUnavailable {
			return fmt.Errorf("controller_host_unavailable:native:%s: %w", controller.DefaultHost, err)
		}
		return fmt.Errorf("controller_port_busy:native:%d: %w", next.Native.Port, err)
	}
	return err
}

func settingsFieldEqual(a, b reflect.Value) bool {
	if a.Kind() == reflect.Slice && b.Kind() == reflect.Slice && a.Len() == 0 && b.Len() == 0 {
		return true
	}
	if a.Kind() == reflect.Map && b.Kind() == reflect.Map && a.Len() == 0 && b.Len() == 0 {
		return true
	}
	return reflect.DeepEqual(a.Interface(), b.Interface())
}

func cloneReflectValue(v reflect.Value) reflect.Value {
	switch v.Kind() {
	case reflect.Slice:
		if v.IsNil() {
			return reflect.Zero(v.Type())
		}
		cp := reflect.MakeSlice(v.Type(), v.Len(), v.Len())
		reflect.Copy(cp, v)
		return cp
	case reflect.Map:
		if v.IsNil() {
			return reflect.Zero(v.Type())
		}
		cp := reflect.MakeMapWithSize(v.Type(), v.Len())
		iter := v.MapRange()
		for iter.Next() {
			cp.SetMapIndex(iter.Key(), iter.Value())
		}
		return cp
	default:
		return v
	}
}

func isServerOwnedSettingsField(jsonName string) bool {
	return jsonName == "syncLastAtMs" || jsonName == "syncLastDevice"
}

// projectAppSettingsFields builds a candidate AppSettings starting from base and copying ONLY
// the JSON-tagged fields listed in fields from incoming (never touching server-owned metadata
// such as syncLastAtMs/syncLastDevice), so stale full-settings snapshots cannot overwrite
// independent commits made prior to settings/update dispatch.
func projectAppSettingsFields(base, incoming model.AppSettings, fields []string) model.AppSettings {
	out := base
	if len(fields) == 0 {
		return out
	}
	wanted := make(map[string]struct{}, len(fields))
	for _, f := range fields {
		f = strings.TrimSpace(f)
		if f != "" && !isServerOwnedSettingsField(f) {
			wanted[f] = struct{}{}
		}
	}
	if len(wanted) == 0 {
		return out
	}
	if _, ok := wanted["agentControl.enabled"]; ok {
		out.AgentControl.Enabled = incoming.AgentControl.Enabled
	}
	if _, ok := wanted["agentControl.permission"]; ok {
		out.AgentControl.Permission = incoming.AgentControl.Permission
	}
	if _, ok := wanted["agentControl.allowHeadlessStart"]; ok {
		out.AgentControl.AllowHeadlessStart = incoming.AgentControl.AllowHeadlessStart
	}
	if _, ok := wanted["agentControl.notifyGuiOnWrite"]; ok {
		out.AgentControl.NotifyGuiOnWrite = incoming.AgentControl.NotifyGuiOnWrite
	}
	var tailscaleSubFields []string
	for f := range wanted {
		if sub, ok := strings.CutPrefix(f, "tailscale."); ok && sub != "" {
			tailscaleSubFields = append(tailscaleSubFields, sub)
		}
	}
	if len(tailscaleSubFields) > 0 {
		out.Tailscale = projectTailscaleFields(out.Tailscale, incoming.Tailscale, tailscaleSubFields)
	}
	outVal := reflect.ValueOf(&out).Elem()
	inVal := reflect.ValueOf(incoming)
	t := outVal.Type()
	for i := 0; i < t.NumField(); i++ {
		sf := t.Field(i)
		tag := sf.Tag.Get("json")
		if tag == "" || tag == "-" {
			continue
		}
		name := strings.Split(tag, ",")[0]
		if _, ok := wanted[name]; !ok {
			continue
		}
		if outVal.Field(i).CanSet() {
			outVal.Field(i).Set(cloneReflectValue(inVal.Field(i)))
		}
	}
	return out
}

// projectTailscaleFields overlays only the specified JSON sub-fields of TailscaleConfig
// onto base so a settings save that only edited hostname/controlUrl cannot resurrect an
// authKey or exitNode that was cleared concurrently by logout or exit-node switching.
func projectTailscaleFields(base, incoming model.TailscaleConfig, fields []string) model.TailscaleConfig {
	if len(fields) == 0 {
		return incoming
	}
	wanted := make(map[string]struct{}, len(fields))
	for _, f := range fields {
		if f = strings.TrimSpace(f); f != "" {
			wanted[f] = struct{}{}
		}
	}
	out := base
	outVal := reflect.ValueOf(&out).Elem()
	inVal := reflect.ValueOf(incoming)
	t := outVal.Type()
	for i := 0; i < t.NumField(); i++ {
		tag := t.Field(i).Tag.Get("json")
		if tag == "" || tag == "-" {
			continue
		}
		name := strings.Split(tag, ",")[0]
		if _, ok := wanted[name]; !ok {
			continue
		}
		if outVal.Field(i).CanSet() {
			outVal.Field(i).Set(cloneReflectValue(inVal.Field(i)))
		}
	}
	return out
}

// applyAppSettingsDiff writes only fields where candidate differs from baseline onto current,
// so independent concurrent store commits (e.g. cloud sync metadata, profile selection, or
// Tailscale logout / exit-node switches) landing between snapshot read and store write are
// never overwritten.
func applyAppSettingsDiff(current *model.AppSettings, baseline, candidate model.AppSettings) {
	curVal := reflect.ValueOf(current).Elem()
	baseVal := reflect.ValueOf(baseline)
	candVal := reflect.ValueOf(candidate)
	tailscaleType := reflect.TypeOf(model.TailscaleConfig{})
	for i := 0; i < curVal.NumField(); i++ {
		cf := curVal.Field(i)
		if !cf.CanSet() {
			continue
		}
		bf := baseVal.Field(i)
		nf := candVal.Field(i)
		if settingsFieldEqual(bf, nf) {
			continue
		}
		if cf.Type() == tailscaleType {
			for j := 0; j < cf.NumField(); j++ {
				scf := cf.Field(j)
				if !scf.CanSet() {
					continue
				}
				sbf := bf.Field(j)
				snf := nf.Field(j)
				if settingsFieldEqual(sbf, snf) {
					continue
				}
				scf.Set(cloneReflectValue(snf))
			}
			continue
		}
		cf.Set(cloneReflectValue(nf))
	}
}

// An unrelated runtime failure may undo a grant, but cannot undo a revocation.
func rollbackAgentControl(previous, attempted model.AgentControl) model.AgentControl {
	previous.Enabled = previous.Enabled && attempted.Enabled
	previous.AllowHeadlessStart = previous.AllowHeadlessStart && attempted.AllowHeadlessStart
	if agent.Level(attempted.Permission) < agent.Level(previous.Permission) {
		previous.Permission = attempted.Permission
	}
	return previous
}

// rollbackAppSettingsFields reverts only fields modified by attempted (previous.F != attempted.F)
// whose stored value still equals attempted.F. Any untouched field or independent concurrent
// commit (e.g. SyncLastAtMs / SyncLastDevice / Tailscale logout) is preserved intact.
func rollbackAppSettingsFields(current *model.AppSettings, previous, attempted model.AppSettings) {
	previous.AgentControl = rollbackAgentControl(previous.AgentControl, attempted.AgentControl)
	curVal := reflect.ValueOf(current).Elem()
	prevVal := reflect.ValueOf(previous)
	attVal := reflect.ValueOf(attempted)
	tailscaleType := reflect.TypeOf(model.TailscaleConfig{})
	for i := 0; i < curVal.NumField(); i++ {
		cf := curVal.Field(i)
		if !cf.CanSet() {
			continue
		}
		pf := prevVal.Field(i)
		af := attVal.Field(i)
		if settingsFieldEqual(pf, af) {
			continue
		}
		if cf.Type() == tailscaleType {
			t := cf.Type()
			for j := 0; j < cf.NumField(); j++ {
				scf := cf.Field(j)
				if !scf.CanSet() {
					continue
				}
				spf := pf.Field(j)
				saf := af.Field(j)
				if settingsFieldEqual(spf, saf) {
					continue
				}
				fieldName := t.Field(j).Name
				// Never resurrect a cleared authKey or clobber runtime-managed exitNode on reload rollback.
				if fieldName == "ExitNode" {
					continue
				}
				if fieldName == "AuthKey" && strings.TrimSpace(scf.String()) == "" {
					continue
				}
				if settingsFieldEqual(scf, saf) {
					scf.Set(cloneReflectValue(spf))
				}
			}
			continue
		}
		if settingsFieldEqual(cf, af) {
			cf.Set(cloneReflectValue(pf))
		}
	}
}

func (s *Server) reloadControllers(previous, next controller.Settings) error {
	cur := s.store.Settings()
	prevAll := cur
	prevAll.ExternalController = previous
	nextAll := cur
	nextAll.ExternalController = next
	return s.reloadSettingsWithRollback(prevAll, nextAll)
}

func onlyWinBridgeSettingsChanged(previous, next model.AppSettings) bool {
	a := previous
	b := next
	a.WinBridgeEnabled, b.WinBridgeEnabled = false, false
	a.WinBridgeEntries, b.WinBridgeEntries = nil, nil
	a.WinBridgeBundles, b.WinBridgeBundles = nil, nil
	return reflect.DeepEqual(a, b)
}

// hotSyncWinBridgeLocked updates or starts/stops the transparent proxy driver
// against the already-running sing-box core without tearing down active
// connections or resetting embedded endpoints (e.g. Tailscale AuthURL).
func (s *Server) hotSyncWinBridgeLocked(settings model.AppSettings) error {
	isDirect := strings.EqualFold(settings.OutboundMode, "DIRECT")
	wantBridge := winbridge.Supported() && settings.WinBridgeEnabled && !settings.TunEnabled && !isDirect
	if !wantBridge {
		if s.activeWinBridge && s.winBridge != nil {
			s.winBridge.Stop()
		}
		s.activeWinBridge = false
		s.activeWinBridgeEntries = nil
		s.winBridgeFailed = false
		s.winBridgeFailureMsg = ""
		s.winBridgeWaiting = false
		s.winBridgeRecovering = false
		s.broadcastStatus(s.commitStatusLocked())
		return nil
	}
	if s.winBridge == nil {
		return nil
	}
	latestEntries := s.resolveWinBridgeEntries(settings)
	if s.activeWinBridge {
		if reflect.DeepEqual(latestEntries, s.activeWinBridgeEntries) {
			return nil
		}
		if s.winBridge.UpdateMatcher(false, latestEntries) {
			s.activeWinBridgeEntries = latestEntries
			s.winBridgeFailed = false
			s.winBridgeFailureMsg = ""
			s.broadcastStatus(s.commitStatusLocked())
			return nil
		}
		s.winBridge.Stop()
		s.activeWinBridge = false
		s.activeWinBridgeEntries = nil
	}
	ownerGen := s.runtimeGen
	err := s.winBridge.Start(winbridge.Config{
		OwnerSpec:    s.userSID,
		CoreExecPath: s.execPath,
		MixedPort:    settings.MixedPort,
		ProxyDialer:  winbridge.MixedUDPDialer(settings.MixedPort),
		RouteTCP:     s.engine.RouteBridgeTCP,
		RouteUDP:     s.engine.RouteBridgeUDP,
		BypassMode:   false,
		Entries:      latestEntries,
		LogFunc:      s.logDiagnostic,
		OnFatalError: func(reason string) {
			s.scheduleBridgeRecoveryForGen(ownerGen, reason)
		},
		OnStateChange: func(active bool, reason string) {
			s.handleWinBridgeStateChangeForGen(ownerGen, active, reason)
		},
	})
	if err != nil {
		s.winBridgeFailed = true
		s.winBridgeFailureMsg = err.Error()
		s.logDiagnostic(2, "[winbridge] hot-sync startup failed: "+err.Error())
		s.broadcastStatus(s.commitStatusLocked())
		return err
	}
	s.activeWinBridge = true
	s.activeWinBridgeEntries = latestEntries
	s.winBridgeFailed = false
	s.winBridgeFailureMsg = ""
	s.winBridgeWaiting = false
	s.winBridgeRecovering = false
	s.broadcastStatus(s.commitStatusLocked())
	return nil
}

func (s *Server) reloadSettingsWithRollback(previous, next model.AppSettings) error {
	s.opMu.Lock()
	defer s.opMu.Unlock()
	if s.state != model.StateRunning {
		return nil
	}
	if onlyWinBridgeSettingsChanged(previous, next) && s.engine.IsRunning() {
		if err := s.hotSyncWinBridgeLocked(next); err != nil {
			_, restoreStoreErr := s.store.UpdateSettings(func(st *model.AppSettings) {
				rollbackAppSettingsFields(st, previous, next)
			})
			if restoreStoreErr != nil {
				return errors.Join(err, restoreStoreErr)
			}
			_ = s.hotSyncWinBridgeLocked(previous)
			return err
		}
		return nil
	}
	clashChanged := !previous.ExternalController.ClashRuntimeEqual(next.ExternalController)
	nativeChanged := !previous.ExternalController.NativeRuntimeEqual(next.ExternalController)
	// Keep any untouched controller that is already degraded in this session degraded across
	// unrelated setting reloads (e.g. Sniff, DNS, or enabling the other API), while still
	// strictly validating and rolling back any controller the user actively edited.
	keepClashDegraded := !clashChanged && previous.ExternalController.Enabled && !s.activeController.Enabled
	keepNativeDegraded := !nativeChanged && previous.ExternalController.Native.Enabled && !s.activeController.Native.Enabled
	preservedWarning := ""
	if keepClashDegraded || keepNativeDegraded {
		preservedWarning = s.lastError
	}

	// Skip tearing down and restarting the live core when the effective compiled config,
	// active controllers, system proxy, and WinBridge state are unchanged.
	var prebuilt *config.RuntimeBuildOutput
	if s.activeConfigJSON != "" && s.engine.IsRunning() {
		curSettings := s.store.Settings()
		curDirect := strings.EqualFold(curSettings.OutboundMode, "DIRECT")
		activeID, activeName := int64(-1), "Direct"
		haveNodeOrDirect := curDirect
		if !curDirect {
			if prof, ok := s.store.GetProfile(curSettings.SelectedProfileId); ok {
				activeID, activeName = prof.ID, prof.Name
				haveNodeOrDirect = true
			} else if all := s.store.Profiles(); len(all) > 0 {
				activeID, activeName = all[0].ID, all[0].Name
				haveNodeOrDirect = true
			}
		}
		if haveNodeOrDirect {
			useWinBridge := winbridge.Supported() && curSettings.WinBridgeEnabled && !curSettings.TunEnabled && !curDirect
			coreSettings := s.resolveTunPerApp(curSettings)
			if useWinBridge {
				coreSettings.PerAppEnabled = false
			}
			if built, buildErr := s.buildActiveRuntimeWithOverrides(activeID, coreSettings, curSettings.OverrideJson); buildErr == nil {
				prebuilt = built
				expectedCtrl := curSettings.ExternalController
				if keepClashDegraded {
					expectedCtrl.Enabled = false
					expectedCtrl.SuppressCustom = true
				}
				if keepNativeDegraded {
					expectedCtrl.Native.Enabled = false
					expectedCtrl.Native.SuppressCustom = true
				}
				profiles := runtimeProfiles(s.store, built, activeID, expectedCtrl.Enabled)
				if built.ConfigJSON == s.activeConfigJSON &&
					s.sameRuntimeProfiles(profiles, expectedCtrl.Enabled) &&
					expectedCtrl.RuntimeEqual(s.activeController) &&
					s.sameSysProxyLocked(curSettings) {
					s.activeProfileID, s.activeProfile = activeID, activeName
					s.refreshProfileNamesLocked(profiles)
					s.engine.SetPrimaryTag(built.PrimaryTag)
					if len(built.DesiredSelections) > 0 {
						s.engine.ApplySelections(built.DesiredSelections)
					}
					winBridgeSame := useWinBridge == s.activeWinBridge &&
						(!useWinBridge || reflect.DeepEqual(s.resolveWinBridgeEntries(curSettings), s.activeWinBridgeEntries))
					if winBridgeSame {
						return nil
					}
					if err := s.hotSyncWinBridgeLocked(curSettings); err != nil {
						_, restoreStoreErr := s.store.UpdateSettings(func(st *model.AppSettings) {
							rollbackAppSettingsFields(st, previous, next)
						})
						if restoreStoreErr != nil {
							return errors.Join(err, restoreStoreErr)
						}
						_ = s.hotSyncWinBridgeLocked(previous)
						return err
					}
					return nil
				}
			}
		}
	}

	gen := s.runtimeGen
	s.resetRecoveryCycleLocked()
	startErr := s.startCoreWithOptionsLocked(prebuilt, startCoreOptions{
		requireSystemProxy:      previous.MixedPort != next.MixedPort,
		allowControllerFallback: false,
		preserveSystemProxy:     s.canPreserveSysProxyOnReloadLocked(next),
		keepClashDegraded:       keepClashDegraded,
		keepNativeDegraded:      keepNativeDegraded,
		preservedWarning:        preservedWarning,
	})
	if startErr == nil {
		return nil
	}
	taggedErr := tagControllerBindError(startErr, next.ExternalController)
	_, restoreStoreErr := s.store.UpdateSettings(func(st *model.AppSettings) {
		rollbackAppSettingsFields(st, previous, next)
	})
	if restoreStoreErr != nil {
		return errors.Join(taggedErr, restoreStoreErr)
	}
	if gen == s.runtimeGen {
		return taggedErr // preflight failed; the previous runtime never stopped
	}
	return errors.Join(taggedErr, s.startCoreLocked())
}

func (s *Server) buildCandidateRuntimeConfig(settings model.AppSettings, overrideJson string) (*config.RuntimeBuildOutput, bool, error) {
	return s.buildCandidateFromStore(s.store, settings, overrideJson)
}

func (s *Server) buildCandidateFromStore(source *store.Store, settings model.AppSettings, overrideJson string) (*config.RuntimeBuildOutput, bool, error) {
	return runtimeBuilder{Server: s}.buildCandidate(source, settings, overrideJson)
}

func checkRawOverrideAgainstController(overrideJson string, external controller.Settings) error {
	trimmed := strings.TrimSpace(overrideJson)
	if trimmed == "" {
		return nil
	}
	var wrapper struct {
		Enabled        bool   `json:"enabled"`
		JSONMergePatch string `json:"jsonMergePatch"`
	}
	if err := json.Unmarshal([]byte(trimmed), &wrapper); err != nil {
		return fmt.Errorf("invalid override JSON: %w", err)
	}
	if !wrapper.Enabled || strings.TrimSpace(wrapper.JSONMergePatch) == "" {
		return nil
	}
	return controller.CheckEffectiveConflicts(wrapper.JSONMergePatch, external)
}

// reloadCoreIfRunningIfChanged rebuilds the effective runtime config without stopping the live core;
// if the compiled sing-box JSON and system/bridge modes are identical, active connections remain
// completely untouched. When the effective config did change, it validates the candidate config first
// so a broken candidate never tears down a healthy running core.
func (s *Server) reloadCoreIfRunningIfChanged() (bool, error) {
	s.opMu.Lock()
	defer s.opMu.Unlock()
	return s.reloadCoreIfRunningIfChangedLocked()
}

func (s *Server) reloadCoreIfRunningIfChangedLocked() (bool, error) {
	if s.state != model.StateRunning {
		return false, nil
	}

	settings := s.store.Settings()
	isDirect := strings.EqualFold(settings.OutboundMode, "DIRECT")
	var prof model.ProxyProfile
	var hasProf bool
	if !isDirect {
		prof, hasProf = s.store.GetProfile(settings.SelectedProfileId)
		if !hasProf {
			all := s.store.Profiles()
			if len(all) > 0 {
				prof = all[0]
				hasProf = true
				_, _ = s.store.UpdateSettings(func(st *model.AppSettings) {
					st.SelectedProfileId = prof.ID
					st.SelectedGroupId = prof.GroupID
				})
				settings = s.store.Settings()
			}
		}
		if !hasProf {
			return false, fmt.Errorf("no proxy node selected for running core")
		}
	}

	useWinBridge := winbridge.Supported() && settings.WinBridgeEnabled && !settings.TunEnabled && !isDirect
	coreSettings := s.resolveTunPerApp(settings)
	if useWinBridge {
		coreSettings.PerAppEnabled = false
	}
	activeID := int64(-1)
	if !isDirect {
		activeID = prof.ID
	}
	built, err := s.buildActiveRuntimeWithOverrides(activeID, coreSettings, settings.OverrideJson)
	if err != nil {
		return false, err
	}

	profiles := runtimeProfiles(s.store, built, activeID, settings.ExternalController.Enabled)
	if s.activeConfigJSON != "" &&
		built.ConfigJSON == s.activeConfigJSON &&
		s.sameRuntimeProfiles(profiles, settings.ExternalController.Enabled) &&
		settings.ExternalController.RuntimeEqual(s.activeController) &&
		s.sameSysProxyLocked(settings) {
		s.refreshProfileNamesLocked(profiles)
		s.engine.SetPrimaryTag(built.PrimaryTag)
		if len(built.DesiredSelections) > 0 {
			s.engine.ApplySelections(built.DesiredSelections)
		}
		if isDirect {
			s.activeProfileID = -1
			s.activeProfile = "Direct"
		} else {
			s.activeProfileID = prof.ID
			s.activeProfile = prof.Name
		}
		if useWinBridge != s.activeWinBridge || (useWinBridge && !reflect.DeepEqual(s.resolveWinBridgeEntries(settings), s.activeWinBridgeEntries)) {
			if err := s.hotSyncWinBridgeLocked(settings); err != nil {
				return false, err
			}
			return true, nil
		}
		return false, nil
	}

	if err := s.engine.CheckConfigWithController(built.ConfigJSON, settings.ExternalController); err != nil {
		return false, fmt.Errorf("updated config validation failed: %w", err)
	}
	if err := s.startCoreWithOptionsLocked(built, startCoreOptions{
		allowControllerFallback: true,
		preserveSystemProxy:     s.canPreserveSysProxyOnReloadLocked(settings),
	}); err != nil {
		return false, err
	}
	return true, nil
}

func (s *Server) applyPolicyTemplate(language string) error {
	s.settingsMu.Lock()
	defer s.settingsMu.Unlock()
	s.opMu.Lock()
	defer s.opMu.Unlock()

	if language == "" {
		language = s.store.Settings().Language
	}
	view, commit := s.store.PrepareDefaultPolicyGroups(language)
	candidate := view.Settings()
	if !s.engine.IsRunning() {
		built, hasNodeOrDirect, err := s.buildCandidateFromStore(view, candidate, candidate.OverrideJson)
		if err != nil {
			if hasNodeOrDirect {
				return err
			}
			if err := checkRawOverrideAgainstController(candidate.OverrideJson, candidate.ExternalController); err != nil {
				return err
			}
		} else if err := s.engine.CheckConfigWithController(built.ConfigJSON, candidate.ExternalController); err != nil {
			return err
		}
		return commit()
	}

	built, builtPathsSeq, builtDegraded, err := s.buildAndCheckStagedRuntimeLocked("policy template", view)
	if err != nil {
		return err
	}

	s.resetRecoveryCycleLocked()
	err = s.startCoreWithOptionsLocked(built, startCoreOptions{
		allowControllerFallback: true,
		preserveSystemProxy:     s.canPreserveSysProxyOnReloadLocked(candidate),
		sourceStore:             view,
		builtPathsSeq:           builtPathsSeq,
		hasBuiltPathsSeq:        true,
		builtAppsDegraded:       builtDegraded,
	})
	if err == nil {
		err = commit()
	}
	if err != nil {
		// The live store still holds the previous groups, selections and rule targets.
		return errors.Join(err, s.startCoreLocked())
	}
	return nil
}

// Keep UI, MCP and sync writers in the same order across service handoffs.
// Never take this lock from a read-only or dry-run path.
func (s *Server) lockRuleSetWriter() (func(), error) {
	s.rulesMu.Lock()
	if s.rules == nil {
		return s.rulesMu.Unlock, nil
	}
	guard, err := s.rules.LockPublication()
	if err != nil {
		s.rulesMu.Unlock()
		return nil, err
	}
	release := func() { guard.Close(); s.rulesMu.Unlock() }
	if err = s.store.CheckCurrent(); err == nil {
		_, err = s.rules.RecoverPendingJournal(s.store.LastSyncTxID())
	}
	if err != nil {
		release()
		return nil, err
	}
	return release, nil
}

func (s *Server) lockFetchedRuleSetTag(ctx context.Context, tag string, before []model.RuleSetEntry) (func(), error) {
	release, err := s.lockRuleSetWriter()
	if err != nil {
		return nil, err
	}
	if err := ctx.Err(); err != nil {
		release()
		return nil, err
	}
	findTag := func(entries []model.RuleSetEntry) (model.RuleSetEntry, bool) {
		for _, e := range entries {
			if strings.EqualFold(e.Tag, tag) {
				return e, true
			}
		}
		return model.RuleSetEntry{}, false
	}
	prevEntry, hadPrev := findTag(before)
	curEntry, hasCur := findTag(s.store.CustomRuleSets())
	if hadPrev != hasCur || (hadPrev && !reflect.DeepEqual(prevEntry, curEntry)) {
		release()
		return nil, fmt.Errorf("rule-set %q changed during download; please retry", tag)
	}
	return release, nil
}

// Downloads must not hold the cross-process publication lock. Recheck
// the metadata snapshot after acquiring it, before backing up or publishing.
func (s *Server) lockFetchedRuleSets(ctx context.Context, before []model.RuleSetEntry) (func(), error) {
	release, err := s.lockRuleSetWriter()
	if err != nil {
		return nil, err
	}
	if err := ctx.Err(); err != nil {
		release()
		return nil, err
	}
	if !reflect.DeepEqual(before, s.store.CustomRuleSets()) {
		release()
		return nil, errors.New("custom rule-sets changed during download; please retry")
	}
	return release, nil
}

func (s *Server) dispatch(method string, rawParams json.RawMessage) (any, error) {
	return s.dispatchFrom(nil, method, rawParams)
}
func (s *Server) dispatchFrom(sender *clientConn, method string, rawParams json.RawMessage) (any, error) {
	switch method {
	case "ruleset/delete":
		release, err := s.lockRuleSetWriter()
		if err != nil {
			return nil, err
		}
		defer release()
	}
	switch method {
	case "agent/remote/status", "agent/remote/update", "agent/remote/rotate", "agent/remote/copy":
		return s.remoteCommand(method, rawParams)
	case "agent/statusSummary":
		return s.agentSummary(), nil
	case "agent/rotateToken":
		if err := s.resetAgent(true); err != nil {
			return nil, err
		}
		s.publishAgentStatus()
		return s.agentSummary(), nil
	case "agent/audit/list", "agent/rollback/list", "agent/rollback/apply":
		v, err := s.agentRequest(nil, method, rawParams)
		if err != nil {
			return nil, errors.New(err.Message)
		}
		return v, nil
	case "ping":
		return map[string]any{"pong": true, "version": engine.Version()}, nil

	case "state/get":
		return s.stateSnapshot(), nil

	case "core/start":
		if err := s.startCore(); err != nil {
			return nil, err
		}
		return s.stateSnapshot(), nil

	case "core/stop":
		if err := s.stopCore(); err != nil {
			return nil, err
		}
		return s.stateSnapshot(), nil

	case "core/reload":
		if err := s.reloadCoreIfRunning(); err != nil {
			return nil, err
		}
		return s.stateSnapshot(), nil

	case "core/reportSystemProxy":
		if runtime.GOOS != "linux" || s.manageSysProxyInCore() || sender == nil || !sender.authed || sender.isAgent {
			return nil, errAgentNeedsDesktop
		}
		var p struct {
			Target          string `json:"target"`
			ControllerEpoch uint64 `json:"controllerEpoch"`
			Active          bool   `json:"active"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		s.opMu.Lock()
		if s.state != model.StateRunning || !s.activeSysProxy || p.ControllerEpoch != s.controllerEpoch ||
			p.Target != s.activeSysProxyTarget || p.Active == s.sessionProxyVerified {
			s.opMu.Unlock()
			return nil, nil
		}
		s.sessionProxyVerified = p.Active
		st := s.commitStatusLocked()
		s.opMu.Unlock()
		s.broadcastStatus(st)
		return nil, nil

	case "core/reclaimSystemProxy":
		if isolatedMacDesktop() {
			return nil, sysproxy.ErrMacProxyIsolated
		}
		if runtime.GOOS == "linux" && !s.manageSysProxyInCore() {
			return nil, errAgentNeedsDesktop
		}
		s.opMu.Lock()
		if s.networkServiceChanging {
			s.opMu.Unlock()
			return nil, errNetworkServiceChanging
		}
		running := s.engine.IsRunning()
		settings := s.store.Settings()
		if !settings.SystemProxyEnabled {
			updated, err := s.store.UpdateSettings(func(st *model.AppSettings) {
				st.SystemProxyEnabled = true
			})
			if err != nil {
				s.opMu.Unlock()
				return nil, err
			}
			settings = updated
		}
		var applyErr error
		if running && s.manageSysProxyInCore() && settings.MixedPort > 0 {
			bypass := sysproxy.DefaultBypassDomains
			if err := s.sysProxyOps().enable("127.0.0.1", settings.MixedPort, bypass, s.userSID); err != nil {
				s.lastError = err.Error()
				applyErr = err
			} else {
				s.activeSysProxy = true
				s.activeSysProxyTarget = fmt.Sprintf("127.0.0.1:%d", settings.MixedPort)
				s.activeSysProxyBypass = slices.Clone(bypass)
				s.lastError = ""
			}
		}
		st := s.commitStatusLocked()
		s.opMu.Unlock()
		s.broadcastStatus(st)
		if applyErr != nil {
			return s.stateSnapshot(), applyErr
		}
		return s.stateSnapshot(), nil

	case "core/resetNetwork":
		s.engine.ResetNetwork()
		return map[string]any{"ok": true}, nil

	case "core/powerEvent":
		var p struct {
			Event  string `json:"event"`
			Source string `json:"source"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		s.HandlePowerEvent(p.Event, p.Source)
		return map[string]any{"ok": true}, nil

	case "core/checkConfig":
		var p struct {
			ConfigJson string `json:"configJson"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		if err := s.engine.CheckConfig(p.ConfigJson); err != nil {
			return nil, err
		}
		return map[string]any{"ok": true}, nil

	case "core/previewConfig":
		var p struct {
			OverrideJson *string `json:"overrideJson"`
		}
		_ = json.Unmarshal(rawParams, &p)
		settings := s.store.Settings()
		ovJson := settings.OverrideJson
		if p.OverrideJson != nil {
			ovJson = *p.OverrideJson
		}
		previewSettings := settings
		previewSettings.Tailscale.AuthKey = ""
		built, _, err := s.buildCandidateRuntimeConfig(previewSettings, ovJson)
		if err != nil {
			return map[string]any{"configJson": "", "valid": false, "error": err.Error()}, nil
		}
		checkErr := s.engine.CheckConfigWithController(built.ConfigJSON, settings.ExternalController)
		errMsg := ""
		if checkErr != nil {
			errMsg = checkErr.Error()
		}
		return map[string]any{
			"configJson": built.ConfigJSON,
			"valid":      checkErr == nil,
			"error":      errMsg,
			"warnings":   built.Warnings,
		}, nil

	case "settings/update":
		var p struct {
			Settings        model.AppSettings `json:"settings"`
			Fields          []string          `json:"fields,omitempty"`
			TailscaleFields []string          `json:"tailscaleFields,omitempty"`
			ReloadIfRun     bool              `json:"reloadIfRunning"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		s.settingsMu.Lock()
		defer s.settingsMu.Unlock()

		prev := s.store.Settings()
		var candidate model.AppSettings
		if len(p.Fields) > 0 {
			candidate = projectAppSettingsFields(prev, p.Settings, p.Fields)
		} else {
			candidate = p.Settings
			// Bulk settings can predate a revocation. Desktop access management
			// explicitly names agentControl or the field being changed.
			candidate.AgentControl = prev.AgentControl
			candidate.SmartMode = prev.SmartMode
			// Server-owned sync metadata is updated exclusively by cloud sync, never by stale snapshots.
			candidate.SyncLastAtMs = prev.SyncLastAtMs
			candidate.SyncLastDevice = prev.SyncLastDevice
			if strings.TrimSpace(candidate.CoreLogLevel) == "" {
				candidate.CoreLogLevel = prev.CoreLogLevel
			}
		}
		if isolatedMacDesktop() && (len(p.Fields) == 0 || slices.Contains(p.Fields, "systemProxyEnabled")) {
			if candidate.SystemProxyEnabled {
				return nil, sysproxy.ErrMacProxyIsolated
			}
			// A bulk update echoes the effective state, not the saved preset.
			if len(p.Fields) == 0 {
				candidate.SystemProxyEnabled = prev.SystemProxyEnabled
			}
		}
		candidate.CoreLogLevel = model.NormalizeCoreLogLevel(candidate.CoreLogLevel)
		if len(p.TailscaleFields) > 0 {
			candidate.Tailscale = projectTailscaleFields(prev.Tailscale, p.Settings.Tailscale, p.TailscaleFields)
		}
		if candidate.AgentControl == (model.AgentControl{}) {
			candidate.AgentControl = prev.AgentControl
		}
		candidate.AgentControl.Normalize()
		external := candidate.ExternalController
		if external == (controller.Settings{}) {
			// Settings posted by an older desktop build omit this field.
			external = prev.ExternalController
		} else if external.Native == (controller.NativeSettings{}) {
			// Older clients know only the flat Clash API settings.
			external.Native = prev.ExternalController.Native
		}
		if normHost, err := controller.NormalizeHost(external.Host); err == nil {
			external.Host = normHost
		}
		external.SuppressCustom = false
		external.Native.SuppressCustom = false
		candidate.ExternalController = external
		if err := s.checkRemotePort(candidate); err != nil {
			return nil, err
		}
		if err := external.Validate(candidate.MixedPort); err != nil {
			return nil, err
		}
		candidate.Tailscale = config.NormalizeTailscaleConfig(candidate.Tailscale)
		if candidate.Tailscale.Enabled {
			if err := config.ValidateTailscaleConfig(candidate.Tailscale); err != nil {
				return nil, err
			}
		}
		// Keep TUN and the transparent bridge mutually exclusive before validating candidate config.
		if !prev.WinBridgeEnabled && candidate.WinBridgeEnabled {
			candidate.TunEnabled = false
		} else if !prev.TunEnabled && candidate.TunEnabled {
			candidate.WinBridgeEnabled = false
		}
		if err := s.checkMacOSModeChange(prev, candidate); err != nil {
			return nil, err
		}
		// Persist independent Bypass vs Proxy-Only TUN per-app lists across mode switches.
		candidate.PerAppDualInit = true
		if candidate.PerAppBypassMode != prev.PerAppBypassMode {
			// Save previous active lists back into previous mode's slots.
			if prev.PerAppBypassMode {
				candidate.PerAppBypassEntries = append([]model.PerAppEntry(nil), prev.PerAppEntries...)
				candidate.TunBypassBundles = append([]string(nil), prev.TunAppBundles...)
			} else {
				candidate.PerAppProxyEntries = append([]model.PerAppEntry(nil), prev.PerAppEntries...)
				candidate.TunProxyBundles = append([]string(nil), prev.TunAppBundles...)
			}
			// Load target mode's persisted lists unless caller explicitly overwrote them.
			explicitEntries := false
			explicitBundles := false
			for _, f := range p.Fields {
				if f == "perAppEntries" {
					explicitEntries = true
				} else if f == "tunAppBundles" {
					explicitBundles = true
				}
			}
			if !explicitEntries {
				if candidate.PerAppBypassMode {
					candidate.PerAppEntries = append([]model.PerAppEntry(nil), candidate.PerAppBypassEntries...)
				} else {
					candidate.PerAppEntries = append([]model.PerAppEntry(nil), candidate.PerAppProxyEntries...)
				}
			} else {
				if candidate.PerAppBypassMode {
					candidate.PerAppBypassEntries = append([]model.PerAppEntry(nil), candidate.PerAppEntries...)
				} else {
					candidate.PerAppProxyEntries = append([]model.PerAppEntry(nil), candidate.PerAppEntries...)
				}
			}
			if !explicitBundles {
				if candidate.PerAppBypassMode {
					candidate.TunAppBundles = append([]string(nil), candidate.TunBypassBundles...)
				} else {
					candidate.TunAppBundles = append([]string(nil), candidate.TunProxyBundles...)
				}
			} else {
				if candidate.PerAppBypassMode {
					candidate.TunBypassBundles = append([]string(nil), candidate.TunAppBundles...)
				} else {
					candidate.TunProxyBundles = append([]string(nil), candidate.TunAppBundles...)
				}
			}
		} else {
			if candidate.PerAppBypassMode {
				candidate.PerAppBypassEntries = append([]model.PerAppEntry(nil), candidate.PerAppEntries...)
				candidate.TunBypassBundles = append([]string(nil), candidate.TunAppBundles...)
			} else {
				candidate.PerAppProxyEntries = append([]model.PerAppEntry(nil), candidate.PerAppEntries...)
				candidate.TunProxyBundles = append([]string(nil), candidate.TunAppBundles...)
			}
		}

		clashChanged := !prev.ExternalController.ClashRuntimeEqual(external)
		nativeChanged := !prev.ExternalController.NativeRuntimeEqual(external)
		ctrlChanged := clashChanged || nativeChanged
		overrideOrPolicyChanged := candidate.OverrideJson != prev.OverrideJson ||
			candidate.PolicyGroupsEnabled != prev.PolicyGroupsEnabled
		smartChanged := !candidate.SmartMode.Equal(prev.SmartMode)
		if smartChanged && candidate.SmartMode.Enabled {
			cfg := candidate.SmartMode
			if _, err := cfg.CandidateFilter(); err != nil {
				return nil, err
			}
			if cfg.Strategy == "custom" && cfg.LatencyWeight <= 0 && cfg.ThroughputWeight <= 0 && cfg.StabilityWeight <= 0 {
				return nil, fmt.Errorf("smart: custom weights must not all be zero")
			}
			if cfg.ProbeIntervalSec != 0 && cfg.ProbeIntervalSec < 60 {
				return nil, fmt.Errorf("smart: probeIntervalSec must be at least 60")
			}
			for gidStr, ov := range cfg.GroupOverrides {
				gid, parseErr := strconv.ParseInt(strings.TrimSpace(gidStr), 10, 64)
				if parseErr != nil || gid <= 0 {
					return nil, fmt.Errorf("smart: invalid group override key %q", gidStr)
				}
				eff := cfg.EffectiveForGroup(gid)
				if _, err := eff.CandidateFilter(); err != nil {
					return nil, err
				}
				if ov.Strategy == "custom" && ov.LatencyWeight <= 0 && ov.ThroughputWeight <= 0 && ov.StabilityWeight <= 0 {
					return nil, fmt.Errorf("smart: custom weights must not all be zero")
				}
				if ov.ProbeIntervalSec != 0 && ov.ProbeIntervalSec < 60 {
					return nil, fmt.Errorf("smart: probeIntervalSec must be at least 60")
				}
			}
		}
		if !candidate.SmartMode.Enabled || candidate.PolicyGroupsEnabled || candidate.SelectedProfileId != prev.SelectedProfileId || candidate.SelectedGroupId != prev.SelectedGroupId {
			candidate.SmartMode.Active = false
			candidate.SmartMode.ActiveGroupID = 0
		}
		if candidate.SmartMode.Active && (!prev.SmartMode.Active || candidate.SmartMode.ActiveGroupID != prev.SmartMode.ActiveGroupID) {
			return nil, fmt.Errorf("use smart/select to activate Smart")
		}
		smartReloadNeeded := smartChanged && smartRuntimeChanged(prev, candidate)
		// Older desktop clients request a reload for every Smart editor save.
		if len(p.Fields) == 1 && p.Fields[0] == "smartMode" {
			p.ReloadIfRun = smartReloadNeeded
		}
		runtimeRelevantChange := ctrlChanged || smartReloadNeeded ||
			overrideOrPolicyChanged ||
			candidate.CoreLogLevel != prev.CoreLogLevel ||
			candidate.Tailscale != prev.Tailscale ||
			candidate.MixedPort != prev.MixedPort ||
			candidate.AllowLan != prev.AllowLan ||
			candidate.OutboundMode != prev.OutboundMode ||
			candidate.SelectedProfileId != prev.SelectedProfileId ||
			candidate.SelectedGroupId != prev.SelectedGroupId ||
			candidate.TunEnabled != prev.TunEnabled ||
			candidate.WinBridgeEnabled != prev.WinBridgeEnabled

		perAppChanged := candidate.TunEnabled && (candidate.PerAppEnabled != prev.PerAppEnabled ||
			candidate.PerAppEnabled && (candidate.PerAppBypassMode != prev.PerAppBypassMode ||
				!slices.Equal(candidate.PerAppEntries, prev.PerAppEntries) ||
				!slices.Equal(candidate.TunAppBundles, prev.TunAppBundles)))
		// A live OS proxy must never point at a port the core hasn't bound.
		proxyPortChanged := candidate.MixedPort != prev.MixedPort && (prev.SystemProxyEnabled || candidate.SystemProxyEnabled)
		if ctrlChanged || perAppChanged || proxyPortChanged || smartReloadNeeded {
			p.ReloadIfRun = true
		}

		s.opMu.Lock()
		isRunning := s.engine.IsRunning()
		runningCfg := ""
		activeCtrl := controller.Settings{}
		if isRunning {
			runningCfg = s.activeConfigJSON
			activeCtrl = s.activeController
		}
		s.opMu.Unlock()

		if runtimeRelevantChange {
			builder := runtimeBuilder{Server: s, allowMissingOverrideNodes: candidate.OverrideJson == prev.OverrideJson}
			built, hasNodeOrDirect, buildErr := builder.buildCandidate(s.store, candidate, candidate.OverrideJson)
			if buildErr != nil {
				if hasNodeOrDirect {
					return nil, buildErr
				}
				if candidate.PolicyGroupsEnabled {
					if err := checkRawOverrideAgainstController(candidate.OverrideJson, external); err != nil {
						return nil, err
					}
				}
			} else if err := s.engine.CheckConfigWithController(built.ConfigJSON, external); err != nil {
				return nil, err
			}
			if overrideOrPolicyChanged && candidate.PolicyGroupsEnabled && strings.TrimSpace(candidate.OverrideJson) != "" &&
				(strings.EqualFold(candidate.OutboundMode, "GLOBAL") || strings.EqualFold(candidate.OutboundMode, "DIRECT")) {
				ruleCandidate := candidate
				ruleCandidate.OutboundMode = "RULE"
				ruleBuilt, ruleHasNode, ruleErr := builder.buildCandidate(s.store, ruleCandidate, ruleCandidate.OverrideJson)
				if ruleErr != nil {
					if ruleHasNode {
						return nil, ruleErr
					}
				} else if err := s.engine.CheckConfigWithController(ruleBuilt.ConfigJSON, external); err != nil {
					return nil, err
				}
			}
		}

		if ctrlChanged || overrideOrPolicyChanged || (isRunning && p.ReloadIfRun && (external.Enabled || external.Native.Enabled)) {
			clashDegraded := isRunning && prev.ExternalController.Enabled && !activeCtrl.Enabled
			nativeDegraded := isRunning && prev.ExternalController.Native.Enabled && !activeCtrl.Native.Enabled
			type targetPort struct {
				kind     string
				isNative bool
				host     string
				port     int
				addr     string
				changed  bool
				degraded bool
			}
			var targets []targetPort
			if external.Enabled {
				targets = append(targets, targetPort{
					kind:     "clash",
					isNative: false,
					host:     external.EffectiveHost(),
					port:     external.Port,
					addr:     external.Address(),
					changed:  clashChanged,
					degraded: clashDegraded,
				})
			}
			if external.Native.Enabled {
				targets = append(targets, targetPort{
					kind:     "native",
					isNative: true,
					host:     controller.DefaultHost,
					port:     external.Native.Port,
					addr:     external.Native.Address(),
					changed:  nativeChanged,
					degraded: nativeDegraded,
				})
			}
			for _, t := range targets {
				if isRunning {
					if !t.changed && t.degraded {
						continue
					}
					if controller.IsTCPPortHeldByRunningCore(runningCfg, activeCtrl, t.host, t.port) {
						continue
					}
					if !t.changed && !p.ReloadIfRun {
						continue
					}
				} else {
					// A stopped core owns zero sockets; never claim a saved port as held.
					if !t.changed && !overrideOrPolicyChanged {
						continue
					}
				}
				listener, err := net.Listen(controller.ProbeNetwork(t.host), t.addr)
				if err != nil {
					if isAddrNotAvailableError(err) {
						return nil, fmt.Errorf("controller_host_unavailable:%s:%s: external controller: %w", t.kind, t.host, err)
					}
					return nil, fmt.Errorf("controller_port_busy:%s:%d: external controller: %w", t.kind, t.port, err)
				}
				_ = listener.Close()
			}
		}

		if prev.AgentControl != candidate.AgentControl {
			release, err := s.guardAgentControl(prev.AgentControl)
			if err != nil {
				return nil, err
			}
			defer release()
		}
		updated, err := s.store.UpdateSettings(func(st *model.AppSettings) {
			applyAppSettingsDiff(st, prev, candidate)
		})
		if err != nil {
			return nil, err
		}
		if prev.AgentControl != updated.AgentControl {
			if err := s.resetAgent(false); err != nil {
				// A failed listener replacement must never grant back revoked permissions.
				if safe := rollbackAgentControl(prev.AgentControl, updated.AgentControl); safe != updated.AgentControl {
					_, _ = s.store.UpdateSettings(func(st *model.AppSettings) { st.AgentControl = safe })
					_ = s.resetAgent(false)
				}
				s.publishAgentStatus()
				s.broadcast("event/stateSync", s.stateSnapshot())
				return nil, err
			}
			s.publishAgentStatus()
		}
		// Serialize the running check and live switch with core shutdown.
		if !p.ReloadIfRun && prev.SystemProxyEnabled != updated.SystemProxyEnabled {
			s.opMu.Lock()
			running := s.engine.IsRunning()
			if running && s.manageSysProxyInCore() {
				if s.networkServiceChanging && updated.SystemProxyEnabled {
					err = errNetworkServiceChanging
				} else if updated.SystemProxyEnabled {
					err = s.sysProxyOps().enable("127.0.0.1", updated.MixedPort, sysproxy.DefaultBypassDomains, s.userSID)
				} else {
					err = s.sysProxyOps().disable(s.userSID)
				}
			}
			if err != nil {
				s.lastError = err.Error()
				_, rollbackErr := s.store.UpdateSettings(func(st *model.AppSettings) {
					st.SystemProxyEnabled = prev.SystemProxyEnabled
				})
				err = errors.Join(err, rollbackErr)
			} else if running {
				s.sessionProxyVerified = false
				s.activeSysProxy = updated.SystemProxyEnabled
				if updated.SystemProxyEnabled && updated.MixedPort > 0 {
					s.activeSysProxyTarget = fmt.Sprintf("127.0.0.1:%d", updated.MixedPort)
					s.activeSysProxyBypass = slices.Clone(sysproxy.DefaultBypassDomains)
				} else {
					s.activeSysProxyTarget = ""
					s.activeSysProxyBypass = nil
				}
			}
			st := s.commitStatusLocked()
			s.opMu.Unlock()
			s.broadcastStatus(st)
			if err != nil {
				snap := s.stateSnapshot()
				if prev.AgentControl != updated.AgentControl {
					s.broadcast("event/stateSync", snap)
				}
				return snap, err
			}
		}
		if p.ReloadIfRun && s.engine.IsRunning() {
			if err := s.reloadSettingsWithRollback(prev, candidate); err != nil {
				if s.store.Settings().AgentControl != updated.AgentControl {
					_ = s.resetAgent(false)
					s.publishAgentStatus()
				}
				snap := s.stateSnapshot()
				if prev.AgentControl != updated.AgentControl {
					s.broadcast("event/stateSync", snap)
				}
				return snap, err
			}
		}
		if prev.MixedPort != updated.MixedPort {
			// Read the newest committed port after acquiring the same lock as
			// manual sync, even if an earlier task was scheduled late.
			go func() {
				s.localToolMu.Lock()
				defer s.localToolMu.Unlock()
				appbundle.ResyncActiveLocalTools(s.dataDir, s.store.Settings().MixedPort)
			}()
		}
		snap := s.stateSnapshot()
		// A delegated proxy is applied by the observing desktop. A status
		// notification alone doesn't carry the updated proxy settings.
		proxyChanged := prev.SystemProxyEnabled != updated.SystemProxyEnabled || prev.MixedPort != updated.MixedPort
		if prev.AgentControl != updated.AgentControl || (proxyChanged && !s.manageSysProxyInCore()) {
			// The caller already receives this revision in the RPC response.
			s.broadcastExcept(sender, "event/stateSync", snap)
		}
		return snap, nil

	case "smart/probe", "smart/reset":
		if err := s.engine.SmartAction(method == "smart/reset"); err != nil {
			return nil, err
		}
		return s.stateSnapshot(), nil
	case "smart/select":
		var p struct {
			GroupID int64 `json:"groupId"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		s.opMu.Lock()
		err := s.applyStagedRuntimeMutationLocked("smart selection", func(staged *store.Store) (bool, error) {
			return true, selectSmartGroup(staged, staged.Settings(), p.GroupID)
		})
		s.opMu.Unlock()
		if err != nil {
			return nil, err
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return snap, nil
	case "profile/select":
		var p struct {
			ProfileID int64 `json:"profileId"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}

		// Evaluate active subscription, fast-path eligibility, and staged reload under a SINGLE
		// opMu acquisition so overlapping switch requests never make stale same-group decisions.
		s.opMu.Lock()
		curSettings := s.store.Settings()
		if strings.EqualFold(curSettings.OutboundMode, "DIRECT") {
			s.opMu.Unlock()
			return s.stateSnapshot(), nil
		}
		prof, ok := s.store.GetProfile(p.ProfileID)
		if !ok {
			s.opMu.Unlock()
			return nil, fmt.Errorf("profile not found")
		}
		prevGroupID := s.activeRoutingGroupID(curSettings)
		if s.state == model.StateRunning && s.engine.IsRunning() && prof.GroupID == prevGroupID && curSettings.PolicyGroupsEnabled {
			effectivePGs, _ := s.store.EffectivePolicyGroupsForSub(prof.GroupID)
			if primary := findPrimarySelector(effectivePGs, s.engine.PrimaryTag()); primary != nil {
				nodeTag := topology.NodeTag(prof.ID)
				if s.engine.HasGroupMember(primary.Tag, nodeTag) {
					prevSettings := s.store.Settings()
					prevSelected := primary.Selected
					if saveErr := s.store.SelectProfileAndPolicySelection(
						prof.ID,
						prof.GroupID,
						primary.Tag,
						fmt.Sprintf("node:%d", prof.ID),
						primary.OriginGroupId,
					); saveErr != nil {
						s.opMu.Unlock()
						snap := s.stateSnapshot()
						s.broadcast("event/stateSync", snap)
						return snap, saveErr
					}
					if selErr := s.engine.SelectOutbound(primary.Tag, nodeTag); selErr != nil {
						_ = s.store.SelectProfileAndPolicySelection(
							prevSettings.SelectedProfileId,
							prevSettings.SelectedGroupId,
							primary.Tag,
							prevSelected,
							primary.OriginGroupId,
						)
						s.opMu.Unlock()
						snap := s.stateSnapshot()
						s.broadcast("event/stateSync", snap)
						return snap, selErr
					}
					s.activeProfileID = prof.ID
					s.activeProfile = prof.Name
					s.opMu.Unlock()
					snap := s.stateSnapshot()
					s.broadcast("event/stateSync", snap)
					return snap, nil
				}
			}
		}

		switchErr := s.applyStagedRuntimeMutationLocked("node switch", func(staged *store.Store) (bool, error) {
			target, exists := staged.GetProfile(p.ProfileID)
			if !exists {
				return false, fmt.Errorf("profile not found")
			}
			if _, err := staged.UpdateSettings(func(st *model.AppSettings) {
				st.SmartMode.Active = false
				st.SmartMode.ActiveGroupID = 0
				st.SelectedProfileId = target.ID
				st.SelectedGroupId = target.GroupID
				if st.LastProfileByGroup == nil {
					st.LastProfileByGroup = map[int64]int64{}
				}
				st.LastProfileByGroup[target.GroupID] = target.ID
			}); err != nil {
				return false, err
			}
			// Keep the compiled primary selector aligned with the explicitly chosen node across reloads
			// (rejecting selection when the primary selector explicitly filters out target).
			if err := syncPrimarySelectorToNode(staged, target, true); err != nil {
				return false, err
			}
			return true, nil
		})
		s.opMu.Unlock()
		if switchErr != nil {
			snap := s.stateSnapshot()
			s.broadcast("event/stateSync", snap)
			return snap, switchErr
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return snap, nil

	case "group/activate":
		var p struct {
			GroupID int64 `json:"groupId"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		if strings.EqualFold(s.store.Settings().OutboundMode, "DIRECT") {
			return map[string]any{"ok": false, "directMode": true, "state": s.stateSnapshot()}, nil
		}
		var chosen model.ProxyProfile
		var outboundChanged, found bool
		if err := s.applyStagedRuntimeMutation("group activation", func(staged *store.Store) (bool, error) {
			var err error
			chosen, outboundChanged, found, err = staged.ActivateGroup(p.GroupID)
			if err != nil {
				return false, err
			}
			if !found {
				return false, nil
			}
			if outboundChanged {
				if err := syncPrimarySelectorToNode(staged, chosen, false); err != nil {
					return false, err
				}
			}
			return outboundChanged, nil
		}); err != nil {
			snap := s.stateSnapshot()
			s.broadcast("event/stateSync", snap)
			return map[string]any{"ok": false, "profile": chosen, "outboundChanged": false, "state": snap}, err
		}
		if !found {
			return map[string]any{"ok": false, "empty": true, "state": s.stateSnapshot()}, nil
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return map[string]any{"ok": true, "profile": chosen, "outboundChanged": outboundChanged, "state": snap}, nil

	case "profile/save":
		var p model.ProxyProfile
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		var saved model.ProxyProfile
		if err := s.applyStagedRuntimeMutation("profile save", func(staged *store.Store) (bool, error) {
			prevSt := staged.Settings()
			var prevGroupID int64
			if p.ID > 0 {
				if existing, ok := staged.GetProfile(p.ID); ok {
					prevGroupID = existing.GroupID
				}
			}
			var err error
			saved, err = staged.SaveProfile(p)
			if err != nil {
				return false, err
			}
			st := staged.Settings()
			if st.PolicyGroupsEnabled && len(staged.Profiles()) > 0 {
				strict := s.state == model.StateRunning && s.engine.IsRunning()
				if err := s.repairDanglingSelectorsForGroup(staged, s.activeRoutingGroupIDFromStore(staged, st), nil, strict); err != nil {
					return false, err
				}
			}
			smartAffected := st.SmartMode.ForGroup(saved.GroupID, false) != nil ||
				(prevGroupID > 0 && (prevSt.SmartMode.ForGroup(prevGroupID, false) != nil || st.SmartMode.ForGroup(prevGroupID, false) != nil))
			if st.SelectedProfileId == saved.ID || prevSt.SelectedProfileId == saved.ID || st.PolicyGroupsEnabled || smartAffected {
				return true, nil
			}
			return p.ID > 0 && s.activeChainUsesProfile(staged, st, saved.ID), nil
		}); err != nil {
			snap := s.stateSnapshot()
			s.broadcast("event/stateSync", snap)
			return map[string]any{"profile": saved, "state": snap}, err
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return map[string]any{"profile": saved, "state": snap}, nil

	case "profile/delete":
		var p struct {
			ProfileID int64 `json:"profileId"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		s.opMu.Lock()
		var (
			needReload  bool
			smartPrune  []string
			clearDelays []string
		)
		delErr := s.commitStagedLocked("profile delete", func(staged *store.Store) (bool, error) {
			needReload, smartPrune, clearDelays = false, nil, nil
			base := s.captureDeleteReloadBaselineLocked(staged)
			if err := staged.DeleteProfile(p.ProfileID); err != nil {
				return false, err
			}
			if len(staged.Profiles()) == 0 {
				return false, nil
			}
			if err := s.repairPolicySelections(staged, 0, nil); err != nil {
				return false, err
			}
			deletedIDs := diffDeletedProfileIDs(base.beforeProfiles, staged.Profiles())
			needReload, smartPrune, clearDelays = s.deletedProfilesAffectRunningCoreLocked(base, staged, deletedIDs)
			return needReload, nil
		}, stagedOptions{
			reconcileTraffic: func(ts *store.TrafficStore, beforeProfiles, afterProfiles []model.ProxyProfile) {
				ts.ArchiveDeletedNodes(beforeProfiles, diffDeletedProfileIDs(beforeProfiles, afterProfiles))
			},
		})
		if delErr == nil && s.state == model.StateRunning {
			if len(s.store.Profiles()) == 0 && !strings.EqualFold(s.store.Settings().OutboundMode, "DIRECT") {
				s.stopRunningCoreOnlyLocked()
			} else if !needReload && s.engine.IsRunning() {
				s.applyDeferredNodeDeletionsLocked(smartPrune, clearDelays)
			}
		}
		s.opMu.Unlock()
		if delErr != nil {
			return nil, delErr
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return snap, nil

	case "profiles/clearLatencies":
		var p struct {
			GroupID int64 `json:"groupId"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		priv := desktopPrivileges(s.execPath)
		s.opMu.Lock()
		ids, err := s.store.ClearGroupLatencies(p.GroupID)
		if err != nil {
			s.opMu.Unlock()
			return nil, err
		}
		if s.engine != nil && s.engine.IsRunning() {
			tags := make([]string, 0, len(ids)+1)
			for _, id := range ids {
				tags = append(tags, topology.NodeTag(id))
				if id == s.activeProfileID {
					tags = append(tags, "proxy")
				}
			}
			s.engine.ClearOutboundDelays(tags)
		}
		snap := s.stateSnapshotLocked(priv)
		s.opMu.Unlock()
		s.broadcastExcept(sender, "event/stateSync", snap)
		return snap, nil

	case "profiles/resetTraffic":
		if err := s.resetTrafficAll(false, true); err != nil {
			return nil, err
		}
		return s.stateSnapshot(), nil

	case "traffic/stats":
		var p struct {
			Range string `json:"range"`
		}
		_ = json.Unmarshal(rawParams, &p)
		now := time.Now()
		if s.traffic != nil {
			_ = s.settleTrafficSnapshot(now, true, true)
			return s.traffic.Query(p.Range, now), nil
		}
		return model.TrafficStatsResponse{Range: "day"}, nil

	case "traffic/reset":
		var p struct {
			IncludeProfiles bool `json:"includeProfiles"`
		}
		_ = json.Unmarshal(rawParams, &p)
		if err := s.resetTrafficAll(true, p.IncludeProfiles); err != nil {
			return nil, err
		}
		if s.traffic != nil {
			return s.traffic.Query("day", time.Now()), nil
		}
		return model.TrafficStatsResponse{Range: "day"}, nil

	case "tailscale/status":
		if s.engine == nil {
			return model.TailscaleStatusSnapshot{Peers: []model.TailscalePeerStatus{}}, nil
		}
		return s.engine.TailscaleStatus(), nil

	case "tailscale/setExitNode":
		var p struct {
			StableID string `json:"stableId"`
			ExitNode string `json:"exitNode"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		s.settingsMu.Lock()
		defer s.settingsMu.Unlock()
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		if s.engine != nil && s.engine.TailscaleStatus().EndpointActive {
			if err := s.engine.SetTailscaleExitNode(ctx, strings.TrimSpace(p.StableID)); err != nil {
				return nil, err
			}
		}
		exitVal := strings.TrimSpace(p.ExitNode)
		if strings.TrimSpace(p.StableID) == "" {
			exitVal = ""
		}
		if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
			st.Tailscale.ExitNode = exitVal
		}); err != nil {
			return nil, err
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return map[string]any{
			"status": snap.TailscaleStatus,
			"state":  snap,
		}, nil

	case "tailscale/ping":
		var p struct {
			PeerIP    string `json:"peerIp"`
			TimeoutMs int    `json:"timeoutMs"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		if s.engine == nil {
			return nil, fmt.Errorf("core is not running")
		}
		timeout := time.Duration(p.TimeoutMs) * time.Millisecond
		if timeout <= 0 || timeout > 30*time.Second {
			timeout = 8 * time.Second
		}
		ctx, cancel := context.WithTimeout(context.Background(), timeout+2*time.Second)
		defer cancel()
		return s.engine.PingTailscalePeer(ctx, p.PeerIP, timeout)

	case "tailscale/logout":
		if s.engine == nil {
			return nil, fmt.Errorf("core is not running")
		}
		s.settingsMu.Lock()
		defer s.settingsMu.Unlock()
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		if err := s.engine.LogoutTailscale(ctx); err != nil {
			return nil, err
		}
		if _, err := s.store.UpdateSettings(func(st *model.AppSettings) {
			st.Tailscale.AuthKey = ""
			st.Tailscale.ExitNode = ""
		}); err != nil {
			return nil, err
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return map[string]any{
			"status": snap.TailscaleStatus,
			"state":  snap,
		}, nil

	case "profiles/deleteTimedOut":
		var p struct {
			GroupID int64 `json:"groupId"`
		}
		_ = json.Unmarshal(rawParams, &p)
		var (
			removed     int
			needReload  bool
			smartPrune  []string
			clearDelays []string
		)
		s.opMu.Lock()
		delErr := s.commitStagedLocked("delete timed out profiles", func(staged *store.Store) (bool, error) {
			needReload, smartPrune, clearDelays = false, nil, nil
			base := s.captureDeleteReloadBaselineLocked(staged)
			var err error
			removed, err = staged.DeleteTimedOutProfiles(p.GroupID)
			if err != nil {
				return false, err
			}
			if removed == 0 {
				return false, nil
			}
			if len(staged.Profiles()) == 0 {
				return false, nil
			}
			if err := s.repairPolicySelections(staged, 0, nil); err != nil {
				return false, err
			}
			deletedIDs := diffDeletedProfileIDs(base.beforeProfiles, staged.Profiles())
			needReload, smartPrune, clearDelays = s.deletedProfilesAffectRunningCoreLocked(base, staged, deletedIDs)
			return needReload, nil
		}, stagedOptions{
			reconcileTraffic: func(ts *store.TrafficStore, beforeProfiles, afterProfiles []model.ProxyProfile) {
				ts.ArchiveDeletedNodes(beforeProfiles, diffDeletedProfileIDs(beforeProfiles, afterProfiles))
			},
		})
		if delErr == nil && s.state == model.StateRunning {
			if len(s.store.Profiles()) == 0 && !strings.EqualFold(s.store.Settings().OutboundMode, "DIRECT") {
				s.stopRunningCoreOnlyLocked()
			} else if !needReload && s.engine.IsRunning() {
				s.applyDeferredNodeDeletionsLocked(smartPrune, clearDelays)
			}
		}
		s.opMu.Unlock()
		if delErr != nil {
			return nil, delErr
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return map[string]any{"removed": removed, "state": snap}, nil

	case "profiles/deduplicate":
		targetGroupID, err := s.parseScopedGroupParam(rawParams)
		if err != nil {
			return nil, err
		}
		var (
			removed     int
			remapped    map[int64]int64
			needReload  bool
			smartPrune  []string
			clearDelays []string
		)
		s.opMu.Lock()
		dedupErr := s.commitStagedLocked("deduplicate profiles", func(staged *store.Store) (bool, error) {
			needReload, smartPrune, clearDelays = false, nil, nil
			base := s.captureDeleteReloadBaselineLocked(staged)
			var err error
			removed, remapped, _, err = staged.DeduplicateProfiles(targetGroupID)
			if err != nil {
				return false, err
			}
			if removed == 0 {
				return false, nil
			}
			if err := s.repairPolicySelections(staged, 0, nil); err != nil {
				return false, err
			}
			deletedIDs := diffDeletedProfileIDs(base.beforeProfiles, staged.Profiles())
			needReload, smartPrune, clearDelays = s.deletedProfilesAffectRunningCoreLocked(base, staged, deletedIDs)
			return needReload, nil
		}, stagedOptions{
			reconcileTraffic: func(ts *store.TrafficStore, beforeProfiles, afterProfiles []model.ProxyProfile) {
				ts.ReconcileSubscriptionNodes(beforeProfiles, afterProfiles, remapped, diffDeletedProfileIDs(beforeProfiles, afterProfiles))
			},
		})
		if dedupErr == nil && s.state == model.StateRunning && !needReload && s.engine.IsRunning() {
			s.applyDeferredNodeDeletionsLocked(smartPrune, clearDelays)
		}
		s.opMu.Unlock()
		if dedupErr != nil {
			return nil, dedupErr
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return map[string]any{"removed": removed, "state": snap}, nil

	case "profiles/exportLinks":
		targetGroupID, err := s.parseScopedGroupParam(rawParams)
		if err != nil {
			return nil, err
		}
		all := s.store.Profiles()
		filtered := make([]model.ProxyProfile, 0, len(all))
		for _, prof := range all {
			if targetGroupID <= 0 || prof.GroupID == targetGroupID {
				filtered = append(filtered, prof)
			}
		}
		sort.SliceStable(filtered, func(i, j int) bool {
			if filtered[i].GroupID != filtered[j].GroupID {
				return filtered[i].GroupID < filtered[j].GroupID
			}
			if filtered[i].OrderIndex != filtered[j].OrderIndex {
				return filtered[i].OrderIndex < filtered[j].OrderIndex
			}
			return filtered[i].ID < filtered[j].ID
		})
		links, exported, skipped := parser.ExportGroupShareLinks(filtered)
		return map[string]any{
			"links":    links,
			"exported": exported,
			"skipped":  skipped,
		}, nil

	case "subscription/refreshAll":
		groups := s.store.Groups()
		totalGroups := 0
		updatedGroups := 0
		failedGroups := 0
		totalNodes := 0
		var firstErr string
		for _, g := range groups {
			if g.Type == model.GroupSubscription && strings.TrimSpace(g.SubscriptionUrl) != "" {
				totalGroups++
				if res, err := s.refreshSubscriptionGroup(g); err == nil {
					updatedGroups++
					if m, ok := res.(map[string]any); ok {
						if c, ok := m["count"].(int); ok {
							totalNodes += c
						}
					}
				} else {
					failedGroups++
					if firstErr == "" {
						firstErr = fmt.Sprintf("%s: %v", g.Name, err)
					}
				}
			}
		}
		if totalGroups > 0 && updatedGroups == 0 {
			return nil, fmt.Errorf("all %d subscription(s) failed to refresh (%s)", failedGroups, firstErr)
		}
		return map[string]any{
			"totalGroups":   totalGroups,
			"updatedGroups": updatedGroups,
			"failedGroups":  failedGroups,
			"totalNodes":    totalNodes,
			"state":         s.stateSnapshot(),
		}, nil

	case "profile/exportLink":
		var p struct {
			ProfileID int64 `json:"profileId"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		prof, ok := s.store.GetProfile(p.ProfileID)
		if !ok {
			return nil, fmt.Errorf("profile not found")
		}
		link := parser.ExportShareLink(prof.Name, prof.Config)
		if strings.TrimSpace(link) == "" {
			return nil, fmt.Errorf("this node cannot be exported as a portable share link")
		}
		return map[string]any{"link": link}, nil

	case "import/text":
		var p struct {
			Text      string `json:"text"`
			GroupID   int64  `json:"groupId"`
			GroupName string `json:"groupName"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		raw := strings.TrimSpace(p.Text)
		if raw == "" {
			return nil, fmt.Errorf("empty import text")
		}
		// If it looks like a subscription URL (HTTP/HTTPS, sub://, clash://, sing-box://, etc.), fetch it as a subscription group
		if subURL, ok := parser.ExtractSubscriptionURL(raw); ok {
			return s.importSubscriptionURL(subURL, p.GroupName)
		}
		parsed := parser.ParseSubscriptionContent(raw)
		if len(parsed) == 0 {
			return nil, fmt.Errorf("no valid proxy nodes or subscription links recognized")
		}
		gid := p.GroupID
		if strings.TrimSpace(p.GroupName) != "" && gid <= 0 {
			grp, err := s.store.CreateGroup(model.ProxyGroup{
				Name: strings.TrimSpace(p.GroupName),
				Type: model.GroupManual,
			})
			if err != nil {
				return nil, err
			}
			gid = grp.ID
			_, _ = s.store.UpdateSettings(func(st *model.AppSettings) {
				if st.SmartMode.Active {
					return
				}
				st.SelectedGroupId = gid
			})
			_ = s.store.PruneEmptyDefaultGroup()
		} else if gid <= 0 {
			gid = s.store.Settings().SelectedGroupId
		}
		toAdd, detours := importedNodes(parsed)
		var added []model.ProxyProfile
		err := s.applyStagedRuntimeMutation("import profiles", func(staged *store.Store) (bool, error) {
			var err error
			added, err = staged.AddProfilesWithDetours(gid, toAdd, detours)
			return staged.Settings().SmartMode.ForGroup(gid, false) != nil, err
		})
		if err != nil {
			return nil, err
		}
		return map[string]any{"count": len(added), "state": s.stateSnapshot()}, nil

	case "subscription/add":
		var p struct {
			URL                  string `json:"url"`
			Name                 string `json:"name"`
			ImportMode           string `json:"importMode"`
			UserAgent            string `json:"userAgent"`
			AutoUpdate           *bool  `json:"autoUpdate"`
			AutoUpdateIntervalHr int    `json:"autoUpdateIntervalHr"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		autoUpdate := true
		if p.AutoUpdate != nil {
			autoUpdate = *p.AutoUpdate
		}
		return s.importSubscriptionURLWithOptions(p.URL, p.Name, p.ImportMode, p.UserAgent, autoUpdate, p.AutoUpdateIntervalHr)

	case "subscription/importRaw", "group/importFile":
		return s.importGroupFile(sender, rawParams)
	case "group/exportFile":
		return s.exportGroupFile(rawParams)

	case "subscription/refresh":
		var p struct {
			GroupID int64 `json:"groupId"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		grp, ok := s.store.GetGroup(p.GroupID)
		if !ok || strings.TrimSpace(grp.SubscriptionUrl) == "" {
			return nil, fmt.Errorf("subscription group not found")
		}
		return s.refreshSubscriptionGroup(grp)

	case "group/save":
		var p model.ProxyGroup
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		p.UserAgent = parser.NormalizeStoredUserAgent(p.UserAgent)
		if p.AutoUpdateIntervalHr < 1 {
			p.AutoUpdateIntervalHr = 24
		} else if p.AutoUpdateIntervalHr > 720 {
			p.AutoUpdateIntervalHr = 720
		}
		var autoUpdateResetID int64
		var upgrade bool
		if err := s.applyStagedRuntimeMutation("group save", func(staged *store.Store) (bool, error) {
			if p.ID <= 0 {
				_, err := staged.CreateGroup(p)
				return false, err
			}
			prevGrp, hasPrev := staged.GetGroup(p.ID)
			if _, err := staged.UpdateGroup(p); err != nil {
				return false, err
			}
			if p.AutoUpdate {
				autoUpdateResetID = p.ID
			}
			upgrade = hasPrev && prevGrp.Type == model.GroupSubscription && normalizeImportMode(prevGrp.ImportMode) != "FULL_CONFIG" && normalizeImportMode(p.ImportMode) == "FULL_CONFIG" && strings.TrimSpace(p.SubscriptionUrl) != ""
			needReload := hasPrev && (prevGrp.RoutingProfileID != p.RoutingProfileID ||
				!strings.EqualFold(prevGrp.ImportMode, p.ImportMode))
			return needReload, nil
		}); err != nil {
			return nil, err
		}
		if autoUpdateResetID > 0 {
			s.refreshMu.Lock()
			delete(s.autoUpdateAttemptMs, autoUpdateResetID)
			s.refreshMu.Unlock()
		}
		if upgrade {
			if _, err := s.refreshSubscriptionGroupWithOptions(p, true); err != nil {
				return nil, fmt.Errorf("group saved, subscription refresh failed: %w", err)
			}
		}
		return s.stateSnapshot(), nil

	case "group/delete":
		var p struct {
			GroupID int64 `json:"groupId"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		s.opMu.Lock()
		delErr := s.commitStagedLocked("group delete", func(staged *store.Store) (bool, error) {
			prevActiveGrp := s.activeRoutingGroupIDFromStore(staged, staged.Settings())
			if err := staged.DeleteGroup(p.GroupID); err != nil {
				return false, err
			}
			if len(staged.Profiles()) == 0 {
				return false, nil
			}
			if err := s.repairPolicySelections(staged, 0, nil); err != nil {
				return false, err
			}
			return prevActiveGrp == p.GroupID || staged.Settings().PolicyGroupsEnabled, nil
		}, stagedOptions{
			reconcileTraffic: func(ts *store.TrafficStore, beforeProfiles, afterProfiles []model.ProxyProfile) {
				ts.ArchiveDeletedNodes(beforeProfiles, diffDeletedProfileIDs(beforeProfiles, afterProfiles))
			},
		})
		if delErr == nil && s.state == model.StateRunning && len(s.store.Profiles()) == 0 && !strings.EqualFold(s.store.Settings().OutboundMode, "DIRECT") {
			s.stopRunningCoreOnlyLocked()
		}
		s.opMu.Unlock()
		if delErr != nil {
			return nil, delErr
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return snap, nil

	case "rule/save":
		var request struct {
			ID           int64  `json:"id"`
			QuickGroupID *int64 `json:"quickGroupId"`
		}
		if err := json.Unmarshal(rawParams, &request); err != nil {
			return nil, err
		}
		if err := s.applyStagedRuntimeMutation("routing rule save", func(staged *store.Store) (bool, error) {
			var rule model.RoutingRule
			if request.ID > 0 {
				// Older clients may omit matchers they cannot edit.
				for _, old := range staged.Rules() {
					if old.ID == request.ID {
						rule = old
						break
					}
				}
			}
			if err := json.Unmarshal(rawParams, &rule); err != nil {
				return false, err
			}
			rule = config.NormalizeRule(rule)
			if rule.Enabled {
				if err := config.ValidateRule(rule); err != nil {
					return false, err
				}
			}
			if request.QuickGroupID != nil {
				settings := staged.Settings()
				groupID := s.activeRoutingGroupIDFromStore(staged, settings)
				if rule.ID != 0 || *request.QuickGroupID != groupID || !strings.EqualFold(settings.OutboundMode, "RULE") {
					return false, errors.New("quick routing requires the current group in rule mode")
				}
				group, _ := staged.GetGroup(groupID)
				_, scope := store.ResolveRouting(group, staged.Rules(), staged.RoutingProfiles(), settings.PolicyGroupsEnabled, settings.ActiveRoutingProfileID)
				rule.ProfileID, rule.OriginGroupId, rule.OrderIndex = scope.ID, scope.OriginGroupId, 0
				if scope.OriginGroupId > 0 {
					rule.ProfileID = "__user__"
				}
				if tag, ok := strings.CutPrefix(rule.Outbound, "pg:"); ok {
					groups, owned := staged.EffectivePolicyGroupsForSub(groupID)
					if !settings.PolicyGroupsEnabled || (scope.OriginGroupId > 0 && !owned) || !slices.ContainsFunc(groups, func(g model.PolicyGroup) bool { return g.Tag == tag }) {
						return false, errors.New("policy group is not active")
					}
				}
			}
			if rule.Enabled {
				if tag, ok := strings.CutPrefix(rule.Outbound, "pg:"); ok {
					if !slices.ContainsFunc(staged.PolicyGroups(), func(g model.PolicyGroup) bool {
						return g.OriginGroupId == rule.OriginGroupId && g.Tag == tag
					}) {
						return false, fmt.Errorf("policy group %q does not exist in this scope", tag)
					}
				} else if idRaw, ok := strings.CutPrefix(rule.Outbound, "node:"); ok {
					id, err := strconv.ParseInt(idRaw, 10, 64)
					if err != nil || id <= 0 {
						return false, fmt.Errorf("invalid outbound node target %q", rule.Outbound)
					}
					if _, exists := staged.GetProfile(id); !exists {
						return false, fmt.Errorf("outbound node %q not found", rule.Outbound)
					}
				}
			}
			_, err := staged.SaveRule(rule)
			return true, err
		}); err != nil {
			return nil, err
		}
		return s.stateSnapshot(), nil

	case "rule/swapOrder":
		var p struct {
			RuleA model.RoutingRule `json:"ruleA"`
			RuleB model.RoutingRule `json:"ruleB"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		if err := s.applyStagedRuntimeMutation("routing rule reorder", func(staged *store.Store) (bool, error) {
			return true, staged.SwapRuleOrder(p.RuleA.ID, p.RuleB.ID)
		}); err != nil {
			return nil, err
		}
		return s.stateSnapshot(), nil

	case "rule/delete":
		var p struct {
			RuleID int64 `json:"ruleId"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		if err := s.applyStagedRuntimeMutation("routing rule delete", func(staged *store.Store) (bool, error) {
			return true, staged.DeleteRule(p.RuleID)
		}); err != nil {
			return nil, err
		}
		return s.stateSnapshot(), nil

	case "rule/resetDefaults":
		var p struct {
			ProfileID string `json:"profileId"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil && len(rawParams) > 0 {
			return nil, err
		}
		targetID := strings.TrimSpace(p.ProfileID)
		if targetID == "" {
			return nil, fmt.Errorf("profileId is required to reset routing rules")
		}
		if err := s.applyStagedRuntimeMutation("routing rule reset", func(staged *store.Store) (bool, error) {
			_, err := staged.ResetDefaultRules(targetID)
			return true, err
		}); err != nil {
			return nil, err
		}
		return s.stateSnapshot(), nil

	case "routingProfile/save":
		var p struct {
			Profile          model.RoutingProfile `json:"profile"`
			SeedDefaultRules bool                 `json:"seedDefaultRules"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		var saved model.RoutingProfile
		if err := s.applyStagedRuntimeMutation("routing profile save", func(staged *store.Store) (bool, error) {
			var err error
			saved, err = staged.SaveRoutingProfile(p.Profile, p.SeedDefaultRules)
			return true, err
		}); err != nil {
			return nil, err
		}
		return map[string]any{"profile": saved, "state": s.stateSnapshot()}, nil

	case "routingProfile/duplicate":
		var p struct {
			SourceID string `json:"sourceId"`
			Name     string `json:"name"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		created, err := s.store.DuplicateRoutingProfile(p.SourceID, p.Name)
		if err != nil {
			return nil, err
		}
		return map[string]any{"profile": created, "state": s.stateSnapshot()}, nil

	case "routingProfile/delete":
		var p struct {
			ID string `json:"id"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		if err := s.applyStagedRuntimeMutation("routing profile delete", func(staged *store.Store) (bool, error) {
			return true, staged.DeleteRoutingProfile(p.ID)
		}); err != nil {
			return nil, err
		}
		return s.stateSnapshot(), nil

	case "routingProfile/select":
		var p struct {
			ID string `json:"id"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		target := strings.TrimSpace(p.ID)
		if target == "" {
			target = model.DefaultRoutingProfileID
		}
		if err := s.applyStagedRuntimeMutation("routing profile switch", func(staged *store.Store) (bool, error) {
			_, err := staged.UpdateSettings(func(cur *model.AppSettings) {
				cur.ActiveRoutingProfileID = target
			})
			return true, err
		}); err != nil {
			return nil, err
		}
		return s.stateSnapshot(), nil

	case "ruleset/list":
		return map[string]any{
			"entries": s.rules.ListEntries(s.store.CustomRuleSets()),
			"catalog": engine.RecommendedCatalog,
		}, nil

	case "ruleset/save":
		var entry model.RuleSetEntry
		if err := json.Unmarshal(rawParams, &entry); err != nil {
			return nil, err
		}
		tag, err := engine.ValidateRuleSetTag(entry.Tag)
		if err != nil {
			return nil, err
		}
		if engine.IsBundledRuleSetTag(tag) {
			return nil, fmt.Errorf("tag %q is reserved for bundled rule-set", tag)
		}
		entry.Tag = tag
		settings := s.store.Settings()
		proxyPort := 0
		if s.engine.IsRunning() && !strings.EqualFold(settings.OutboundMode, "DIRECT") {
			proxyPort = settings.MixedPort
		}
		ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
		defer cancel()
		before := s.store.CustomRuleSets()
		downloaded, file, err := s.rules.FetchEntry(ctx, entry, settings.RuleSetSource, proxyPort)
		if err != nil {
			return nil, err
		}
		release, err := s.lockFetchedRuleSetTag(ctx, tag, before)
		if err != nil {
			return nil, err
		}
		defer release()
		prevBackup := s.rules.BackupLocalFiles(tag)
		if bkErr := prevBackup.Err(); bkErr != nil {
			return nil, fmt.Errorf("backup existing rule-set %q failed: %w", tag, bkErr)
		}
		var prevEntry *model.RuleSetEntry
		for _, rs := range s.store.CustomRuleSets() {
			if strings.EqualFold(rs.Tag, tag) {
				cp := rs
				prevEntry = &cp
				break
			}
		}
		if err := s.rules.RestoreLocalFiles(file); err != nil {
			return nil, errors.Join(err, s.rules.RestoreLocalFiles(prevBackup))
		}
		saved, err := s.store.SaveCustomRuleSet(downloaded)
		if err != nil {
			if rbErr := s.rules.RestoreLocalFiles(prevBackup); rbErr != nil {
				return nil, fmt.Errorf("%w (file rollback failed: %v)", err, rbErr)
			}
			return nil, err
		}
		rollback := func() error {
			var errs []string
			if rbErr := s.rules.RestoreLocalFiles(prevBackup); rbErr != nil {
				errs = append(errs, rbErr.Error())
			}
			if prevEntry != nil {
				if _, sErr := s.store.SaveCustomRuleSet(*prevEntry); sErr != nil {
					errs = append(errs, sErr.Error())
				}
			} else if dErr := s.store.DeleteCustomRuleSet(tag); dErr != nil {
				errs = append(errs, dErr.Error())
			}
			if len(errs) > 0 {
				return errors.New(strings.Join(errs, "; "))
			}
			return nil
		}
		if s.isAnyRuleSetReferencedInActiveCore([]string{tag}) {
			if err := s.validateAndReloadAfterRuleSetChange(rollback); err != nil {
				return nil, err
			}
		}
		return saved, nil

	case "ruleset/update":
		var p struct {
			Tag string `json:"tag"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		tag, err := engine.ValidateRuleSetTag(p.Tag)
		if err != nil {
			return nil, err
		}
		settings := s.store.Settings()
		proxyPort := 0
		if s.engine.IsRunning() && !strings.EqualFold(settings.OutboundMode, "DIRECT") {
			proxyPort = settings.MixedPort
		}
		ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
		defer cancel()
		before := s.store.CustomRuleSets()
		var target model.RuleSetEntry
		isCustom := false
		if engine.IsBundledRuleSetTag(tag) {
			target = model.RuleSetEntry{Tag: tag, Name: tag, SourceType: "BUNDLED", Format: "binary", MirrorAware: true}
		} else {
			for _, rs := range before {
				if strings.EqualFold(rs.Tag, tag) {
					target = rs
					isCustom = true
					break
				}
			}
			if !isCustom {
				return nil, fmt.Errorf("rule-set %q not found", tag)
			}
		}
		updated, file, err := s.rules.FetchEntry(ctx, target, settings.RuleSetSource, proxyPort)
		if err != nil {
			return nil, err
		}
		release, err := s.lockFetchedRuleSetTag(ctx, tag, before)
		if err != nil {
			return nil, err
		}
		defer release()
		prevBackup := s.rules.BackupLocalFiles(tag)
		if bkErr := prevBackup.Err(); bkErr != nil {
			return nil, fmt.Errorf("backup existing rule-set %q failed: %w", tag, bkErr)
		}
		if err := s.rules.RestoreLocalFiles(file); err != nil {
			return nil, errors.Join(err, s.rules.RestoreLocalFiles(prevBackup))
		}
		if isCustom {
			if _, saveErr := s.store.SaveCustomRuleSet(updated); saveErr != nil {
				if rbErr := s.rules.RestoreLocalFiles(prevBackup); rbErr != nil {
					return nil, fmt.Errorf("%w (file rollback failed: %v)", saveErr, rbErr)
				}
				return nil, saveErr
			}
		}
		rollback := func() error {
			var errs []string
			if rbErr := s.rules.RestoreLocalFiles(prevBackup); rbErr != nil {
				errs = append(errs, rbErr.Error())
			}
			if isCustom {
				if _, sErr := s.store.SaveCustomRuleSet(target); sErr != nil {
					errs = append(errs, sErr.Error())
				}
			}
			if len(errs) > 0 {
				return errors.New(strings.Join(errs, "; "))
			}
			return nil
		}
		afterBackup := s.rules.BackupLocalFiles(tag)
		changed := afterBackup.Err() != nil || ruleSetBackupBytesChanged(prevBackup, afterBackup)
		if changed && s.isAnyRuleSetReferencedInActiveCore([]string{tag}) {
			if err := s.validateAndReloadAfterRuleSetChange(rollback); err != nil {
				return nil, err
			}
		}
		return updated, nil

	case "ruleset/delete":
		var p struct {
			Tag string `json:"tag"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		tag, err := engine.ValidateRuleSetTag(p.Tag)
		if err != nil {
			return nil, err
		}
		if refs := s.findRulesReferencingRuleSet(tag); len(refs) > 0 {
			return nil, fmt.Errorf("rule-set %q is still referenced by routing rules: %s", tag, strings.Join(refs, ", "))
		}
		prevBackup := s.rules.BackupLocalFiles(tag)
		if bkErr := prevBackup.Err(); bkErr != nil {
			return nil, fmt.Errorf("backup existing rule-set %q failed: %w", tag, bkErr)
		}
		var prevEntry *model.RuleSetEntry
		for _, rs := range s.store.CustomRuleSets() {
			if strings.EqualFold(rs.Tag, tag) {
				cp := rs
				prevEntry = &cp
				break
			}
		}
		if err := s.rules.DeleteLocalFile(tag); err != nil {
			return nil, err
		}
		if err := s.store.DeleteCustomRuleSet(tag); err != nil {
			if rbErr := s.rules.RestoreLocalFiles(prevBackup); rbErr != nil {
				return nil, fmt.Errorf("%w (file rollback failed: %v)", err, rbErr)
			}
			return nil, err
		}
		rollback := func() error {
			var errs []string
			if rbErr := s.rules.RestoreLocalFiles(prevBackup); rbErr != nil {
				errs = append(errs, rbErr.Error())
			}
			if prevEntry != nil {
				if _, sErr := s.store.SaveCustomRuleSet(*prevEntry); sErr != nil {
					errs = append(errs, sErr.Error())
				}
			}
			if len(errs) > 0 {
				return errors.New(strings.Join(errs, "; "))
			}
			return nil
		}
		if s.isAnyRuleSetReferencedInActiveCore([]string{tag}) {
			if err := s.validateAndReloadAfterRuleSetChange(rollback); err != nil {
				return nil, err
			}
		}
		return map[string]any{"deleted": tag}, nil

	case "ruleset/updateAll":
		settings := s.store.Settings()
		proxyPort := 0
		if s.engine.IsRunning() && !strings.EqualFold(settings.OutboundMode, "DIRECT") {
			proxyPort = settings.MixedPort
		}
		// Leave time for backup, validation and reload within the 90s RPC.
		fetchCtx, cancel := context.WithTimeout(context.Background(), 65*time.Second)
		defer cancel()
		prevCustom := s.store.CustomRuleSets()
		var pending []engine.RuleSetFileBackup
		var updatedCustom []model.RuleSetEntry
		for _, entry := range s.rules.PreviewEntries(prevCustom) {
			if fetchCtx.Err() != nil {
				if !engine.IsBundledRuleSetTag(entry.Tag) {
					failed := entry
					failed.LastError = fetchCtx.Err().Error()
					updatedCustom = append(updatedCustom, failed)
				}
				continue
			}
			entryCtx, entryCancel := context.WithTimeout(fetchCtx, 25*time.Second)
			updated, file, fetchErr := s.rules.FetchEntry(entryCtx, entry, settings.RuleSetSource, proxyPort)
			entryCancel()
			if fetchErr == nil {
				pending = append(pending, file)
			} else {
				updated = entry
				updated.LastError = fetchErr.Error()
			}
			if !engine.IsBundledRuleSetTag(entry.Tag) {
				updatedCustom = append(updatedCustom, updated)
			}
		}
		count := len(pending)
		if count == 0 {
			return nil, errors.New("failed to download any rule-set")
		}
		release, err := s.lockFetchedRuleSets(context.Background(), prevCustom)
		if err != nil {
			return nil, err
		}
		defer release()
		backups := make([]engine.RuleSetFileBackup, 0, len(engine.BundledRuleSetTags)+len(prevCustom))
		for _, tag := range engine.BundledRuleSetTags {
			bk := s.rules.BackupLocalFiles(tag)
			if bkErr := bk.Err(); bkErr != nil {
				return nil, fmt.Errorf("backup existing rule-set %q failed: %w", tag, bkErr)
			}
			backups = append(backups, bk)
		}
		for _, rs := range prevCustom {
			bk := s.rules.BackupLocalFiles(rs.Tag)
			if bkErr := bk.Err(); bkErr != nil {
				return nil, fmt.Errorf("backup existing rule-set %q failed: %w", rs.Tag, bkErr)
			}
			backups = append(backups, bk)
		}
		rollbackAll := func() error {
			var errs []string
			for _, bk := range backups {
				if rbErr := s.rules.RestoreLocalFiles(bk); rbErr != nil {
					errs = append(errs, rbErr.Error())
				}
			}
			for _, rs := range prevCustom {
				if _, sErr := s.store.SaveCustomRuleSet(rs); sErr != nil {
					errs = append(errs, sErr.Error())
				}
			}
			if len(errs) > 0 {
				return errors.New(strings.Join(errs, "; "))
			}
			return nil
		}
		for _, file := range pending {
			if err := s.rules.RestoreLocalFiles(file); err != nil {
				return nil, errors.Join(err, rollbackAll())
			}
		}
		var metaErrs []string
		for _, rs := range updatedCustom {
			if _, sErr := s.store.SaveCustomRuleSet(rs); sErr != nil {
				metaErrs = append(metaErrs, fmt.Sprintf("%s: %v", rs.Tag, sErr))
			}
		}
		if len(metaErrs) > 0 {
			if rbErr := rollbackAll(); rbErr != nil {
				return nil, fmt.Errorf("save rule-set metadata failed (%s); rollback failed: %v", strings.Join(metaErrs, "; "), rbErr)
			}
			return nil, fmt.Errorf("save rule-set metadata failed: %s", strings.Join(metaErrs, "; "))
		}
		var changedTags []string
		for _, bk := range backups {
			after := s.rules.BackupLocalFiles(bk.Tag)
			if after.Err() != nil || ruleSetBackupBytesChanged(bk, after) {
				changedTags = append(changedTags, bk.Tag)
			}
		}
		reloaded := false
		if len(changedTags) > 0 && s.isAnyRuleSetReferencedInActiveCore(changedTags) {
			if reloadErr := s.validateAndReloadAfterRuleSetChange(rollbackAll); reloadErr != nil {
				return nil, reloadErr
			}
			reloaded = true
		}
		return map[string]any{"updated": count, "changed": len(changedTags), "reloaded": reloaded}, nil

	case "urltest/batch":
		var p struct {
			ProfileIDs []int64 `json:"profileIds"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		return s.runUrlTestBatch(p.ProfileIDs)

	case "urltest/cancel":
		s.urlTestMu.Lock()
		if s.urlTestCancel != nil {
			s.urlTestCancel()
			s.urlTestCancel = nil
		}
		s.urlTestMu.Unlock()
		return map[string]any{"ok": true}, nil

	case "connections/list":
		return s.engine.Connections(), nil

	case "connections/close":
		var p struct {
			ID string `json:"id"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		return map[string]any{"closed": s.engine.CloseConnection(p.ID)}, nil

	case "connections/closeAll":
		s.engine.CloseAllConnections()
		return map[string]any{"ok": true}, nil

	case "logs/recent":
		return s.engine.LogHub().Recent(), nil

	case "logs/clear":
		s.engine.LogHub().Clear()
		return map[string]any{"ok": true}, nil

	case "egress/inspect":
		var p struct {
			OutboundTag string `json:"outboundTag"`
		}
		_ = json.Unmarshal(rawParams, &p)
		settings := s.store.Settings()
		proxyPort := 0
		var proxyDialer N.Dialer
		targetTag := strings.TrimSpace(p.OutboundTag)
		isDirectTarget := false
		if s.engine.IsRunning() && !strings.EqualFold(settings.OutboundMode, "DIRECT") {
			proxyPort = settings.MixedPort
			proxyDialer = s.engine.DialerForTag(targetTag)
			isDirectTarget = s.engine.IsOutboundDirect(targetTag)
		}
		ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
		defer cancel()
		info, err := engine.InspectEgressIP(ctx, proxyPort, proxyDialer)
		if err != nil {
			return nil, err
		}
		if isDirectTarget {
			info.IsDirect = true
		}
		if targetTag == "" {
			s.broadcast("event/egressIp", info)
		}
		return info, nil

	case "apps/installed":
		force := true
		if len(rawParams) > 0 && string(rawParams) != "null" {
			var p struct {
				Refresh *bool `json:"refresh"`
			}
			if json.Unmarshal(rawParams, &p) == nil && p.Refresh != nil {
				force = *p.Refresh
			}
		}
		return s.getInstalledAppsCachedWithErr(force)

	case "apps/running":
		return appscan.ListRunningProcesses(s.dataDir)

	case "apps/bundles":
		var p struct {
			Refresh bool   `json:"refresh"`
			Scope   string `json:"scope"`
		}
		_ = json.Unmarshal(rawParams, &p)
		settings := s.store.Settings()
		installed, err := s.getInstalledAppsCachedWithErr(p.Refresh)
		if err != nil && p.Refresh {
			return nil, err
		}
		return appbundle.ListBundles(s.dataDir, s.enabledBundlesForScope(settings, p.Scope), installed), nil

	case "apps/migrateLocalTools":
		if runtime.GOOS != "darwin" || sender == nil || !sender.authed || sender.isAgent || isolatedMacDesktop() {
			return nil, errors.New("tool migration requires a non-isolated macOS desktop")
		}
		var p struct {
			TargetDir string `json:"targetDir"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		s.localToolMu.Lock()
		defer s.localToolMu.Unlock()
		if err := appbundle.MigrateLocalTools(s.dataDir, p.TargetDir); err != nil {
			return nil, err
		}
		return true, nil

	case "apps/syncLocalTool":
		var p struct {
			ID     string `json:"id"`
			Enable bool   `json:"enable"`
			Scope  string `json:"scope"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		s.localToolMu.Lock()
		settings := s.store.Settings()
		err := appbundle.ApplyLocalToolSync(p.ID, s.dataDir, p.Enable, settings.MixedPort)
		s.localToolMu.Unlock()
		if err != nil {
			return nil, err
		}
		return appbundle.ListBundles(s.dataDir, s.enabledBundlesForScope(settings, p.Scope), s.getInstalledAppsCached(false)), nil

	case "privilege/status":
		var p struct {
			Refresh bool `json:"refresh"`
		}
		if runtime.GOOS == "darwin" && json.Unmarshal(rawParams, &p) == nil && p.Refresh {
			elevate.RefreshMacOSStatus(s.execPath)
		}
		return desktopPrivileges(s.execPath), nil

	case "privilege/install", "privilege/uninstall":
		if runtime.GOOS == "darwin" {
			if err := s.beginNetworkServiceChange(); err != nil {
				return nil, err
			}
			defer s.endNetworkServiceChange()
		}
		if method == "privilege/install" {
			if err := elevate.RequestInstallService(s.execPath, s.dataDir, s.rulesetDir); err != nil {
				return nil, err
			}
			return desktopPrivileges(s.execPath), nil
		}
		// Migrate existing root-owned state before relaunching without setuid.
		if os.Getuid() != os.Geteuid() {
			if err := s.store.Flush(); err != nil {
				return nil, err
			}
		}
		if err := elevate.RequestUninstallService(s.execPath); err != nil {
			return nil, err
		}
		return desktopPrivileges(s.execPath), nil

	case "backup/export":
		raw, err := s.store.ExportBackupJSON()
		if err != nil {
			return nil, err
		}
		return map[string]any{"json": raw}, nil

	case "backup/import":
		var p struct {
			JSON string `json:"json"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		s.opMu.Lock()
		err := s.commitStagedLocked("backup import", func(staged *store.Store) (bool, error) {
			if err := staged.ImportBackupJSON(p.JSON); err != nil {
				return false, err
			}
			return true, nil
		}, stagedOptions{
			reconcileTraffic: func(ts *store.TrafficStore, beforeProfiles, afterProfiles []model.ProxyProfile) {
				confirmed := store.BuildProfileIDRemap(beforeProfiles, afterProfiles)
				if confirmed == nil {
					confirmed = map[int64]int64{}
				}
				ts.ReconcileSyncedNodes(beforeProfiles, afterProfiles, confirmed, nil, nil, nil)
			},
		})
		s.opMu.Unlock()
		if err != nil {
			return nil, err
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return snap, nil

	case "policy/list":
		return map[string]any{
			"policyGroups":  s.store.PolicyGroups(),
			"runtimeGroups": s.filteredRuntimeGroups(s.engine.OutboundGroups(), nil),
		}, nil

	case "policy/runtimeGroups":
		return s.filteredRuntimeGroups(s.engine.OutboundGroups(), nil), nil

	case "policy/save", "policy/saveWithRules":
		var p struct {
			Group model.PolicyGroup      `json:"group"`
			Edits []store.PolicyRuleEdit `json:"edits"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		var saved model.PolicyGroup
		if err := s.applyStagedRuntimeMutation("policy group save", func(staged *store.Store) (bool, error) {
			var prevGroup model.PolicyGroup
			hadPrev := false
			if p.Group.ID > 0 {
				for _, g := range staged.PolicyGroups() {
					if g.ID == p.Group.ID {
						prevGroup = g
						hadPrev = true
						break
					}
				}
			}
			var err error
			saved, err = staged.SavePolicyGroupWithRules(p.Group, p.Edits)
			if err != nil {
				return false, err
			}
			// Use the same selection checks as a cold start before publishing an edit.
			if err := s.repairPolicySelections(staged, saved.OriginGroupId, nil); err != nil {
				return false, err
			}
			for _, group := range staged.PolicyGroups() {
				if group.ID == saved.ID {
					saved = group
					break
				}
			}
			if len(p.Edits) == 0 && hadPrev {
				a, b := prevGroup, saved
				a.Hidden, b.Hidden = false, false
				if reflect.DeepEqual(a, b) {
					return false, nil
				}
			}
			st := staged.Settings()
			if strings.EqualFold(st.OutboundMode, "DIRECT") {
				return false, nil
			}
			return len(p.Edits) > 0 || st.PolicyGroupsEnabled, nil
		}); err != nil {
			snap := s.stateSnapshot()
			s.broadcast("event/stateSync", snap)
			return map[string]any{"group": saved, "state": snap}, err
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return map[string]any{"group": saved, "state": snap}, nil

	case "policy/delete":
		var p struct {
			ID int64 `json:"id"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		if err := s.applyStagedRuntimeMutation("policy group delete", func(staged *store.Store) (bool, error) {
			if err := staged.DeletePolicyGroup(p.ID); err != nil {
				return false, err
			}
			return staged.Settings().PolicyGroupsEnabled, s.repairPolicySelections(staged, 0, nil)
		}); err != nil {
			snap := s.stateSnapshot()
			s.broadcast("event/stateSync", snap)
			return snap, err
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return snap, nil

	case "policy/reorder":
		var p struct {
			IDs []int64 `json:"ids"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		if err := s.applyStagedRuntimeMutation("policy group reorder", func(staged *store.Store) (bool, error) {
			stBefore := staged.Settings()
			activeSubBefore := s.activeRoutingGroupIDFromStore(staged, stBefore)
			beforePGs, _ := staged.EffectivePolicyGroupsForSub(activeSubBefore)
			beforePrimary, beforeFinal, beforeSel := policyScopeRoutingSignature(beforePGs)
			if err := staged.ReorderPolicyGroups(p.IDs); err != nil {
				return false, err
			}
			if err := s.repairPolicySelections(staged, 0, nil); err != nil {
				return false, err
			}
			stAfter := staged.Settings()
			if !stAfter.PolicyGroupsEnabled || strings.EqualFold(stAfter.OutboundMode, "DIRECT") {
				return false, nil
			}
			activeSubAfter := s.activeRoutingGroupIDFromStore(staged, stAfter)
			afterPGs, _ := staged.EffectivePolicyGroupsForSub(activeSubAfter)
			afterPrimary, afterFinal, afterSel := policyScopeRoutingSignature(afterPGs)
			if activeSubBefore == activeSubAfter &&
				beforePrimary == afterPrimary &&
				beforeFinal == afterFinal &&
				maps.Equal(beforeSel, afterSel) {
				return false, nil
			}
			return true, nil
		}); err != nil {
			snap := s.stateSnapshot()
			s.broadcast("event/stateSync", snap)
			return snap, err
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return snap, nil

	case "policy/applyTemplate":
		var p struct {
			Language string `json:"language"`
		}
		_ = json.Unmarshal(rawParams, &p)
		err := s.applyPolicyTemplate(strings.TrimSpace(p.Language))
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return snap, err

	case "policy/select":
		var p struct {
			GroupTag   string `json:"groupTag"`
			TargetTag  string `json:"targetTag"`
			SubGroupID int64  `json:"subGroupId"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		p.GroupTag = strings.TrimSpace(p.GroupTag)
		p.TargetTag = strings.TrimSpace(p.TargetTag)
		if p.GroupTag == "" || p.TargetTag == "" {
			return nil, fmt.Errorf("groupTag and targetTag are required")
		}
		persistedRef := p.TargetTag
		if pid, ok := topology.ParseProfileIDFromTag(p.TargetTag); ok {
			persistedRef = fmt.Sprintf("node:%d", pid)
		} else if !strings.EqualFold(p.TargetTag, "direct") && !strings.EqualFold(p.TargetTag, "block") && !strings.HasPrefix(p.TargetTag, "pg:") && !strings.HasPrefix(p.TargetTag, "node:") {
			persistedRef = "pg:" + p.TargetTag
		}

		priv := desktopPrivileges(s.execPath)
		// Evaluate activeSubID and switchingSub under a SINGLE opMu acquisition so overlapping
		// cross-subscription policy/select requests never misclassify as same-group fast switches.
		s.opMu.Lock()
		st := s.store.Settings()
		activeSubID := s.activeRoutingGroupID(st)
		switchingSub := p.SubGroupID > 0 && p.SubGroupID != activeSubID
		if switchingSub {
			switchErr := s.applyStagedRuntimeMutationLocked("policy group switch", func(staged *store.Store) (bool, error) {
				if _, _, found, err := staged.ActivateGroup(p.SubGroupID); err != nil {
					return false, err
				} else if !found {
					return false, fmt.Errorf("selected subscription has no nodes")
				}
				if pid, ok := topology.ParseProfileIDFromTag(p.TargetTag); ok {
					if prof, exists := staged.GetProfile(pid); exists && prof.GroupID == p.SubGroupID {
						if _, err := staged.UpdateSettings(func(cur *model.AppSettings) {
							cur.SelectedProfileId = prof.ID
							cur.SelectedGroupId = prof.GroupID
							if cur.LastProfileByGroup == nil {
								cur.LastProfileByGroup = map[int64]int64{}
							}
							cur.LastProfileByGroup[prof.GroupID] = prof.ID
						}); err != nil {
							return false, err
						}
					}
				}
				effectivePGs, isFull := staged.EffectivePolicyGroupsForSub(p.SubGroupID)
				origin := int64(0)
				if isFull {
					origin = p.SubGroupID
				}
				// Verify the requested targetTag is actually a compiled member of groupTag
				// under the target subscription's policy topology (rejecting excluded/stale targets).
				stagedSettings := staged.Settings()
				if stagedSettings.PolicyGroupsEnabled && len(effectivePGs) > 0 {
					_, _, groupMembers, err := config.CompilePolicyGroupSnapshot(
						stagedSettings.SelectedProfileId,
						p.SubGroupID,
						staged.Profiles(),
						effectivePGs,
						staged.AllEffectivePolicyGroups(),
						stagedSettings,
					)
					if err != nil {
						return false, err
					}
					members, hasGroup := groupMembers[p.GroupTag]
					if !hasGroup || !containsString(members, p.TargetTag) {
						return false, fmt.Errorf("target %q is not a member of policy group %q", p.TargetTag, p.GroupTag)
					}
				}
				if err := staged.UpdatePolicyGroupSelectionForOrigin(p.GroupTag, persistedRef, origin); err != nil {
					return false, err
				}
				return true, nil
			})
			if switchErr != nil {
				s.opMu.Unlock()
				snap := s.stateSnapshot()
				s.broadcast("event/stateSync", snap)
				return snap, switchErr
			}
		} else {
			effective, full := s.store.EffectivePolicyGroupsForSub(activeSubID)
			if s.state == model.StateRunning && s.engine.IsRunning() {
				// An idle member may still be in the live selector after a no-reload delete.
				if id, isNode := parseNodeRefID(p.TargetTag); isNode {
					if _, exists := s.store.GetProfile(id); !exists {
						s.opMu.Unlock()
						return nil, fmt.Errorf("target %q is not a member of policy group %q", p.TargetTag, p.GroupTag)
					}
				}
				if !s.engine.HasGroupMember(p.GroupTag, p.TargetTag) {
					s.opMu.Unlock()
					return nil, fmt.Errorf("target %q is not a member of policy group %q", p.TargetTag, p.GroupTag)
				}
			} else if st.PolicyGroupsEnabled && len(effective) > 0 {
				_, _, groupMembers, err := config.CompilePolicyGroupSnapshot(
					st.SelectedProfileId,
					activeSubID,
					s.store.Profiles(),
					effective,
					s.store.AllEffectivePolicyGroups(),
					st,
				)
				if err != nil {
					s.opMu.Unlock()
					return nil, err
				}
				members, hasGroup := groupMembers[p.GroupTag]
				if !hasGroup || !containsString(members, p.TargetTag) {
					s.opMu.Unlock()
					return nil, fmt.Errorf("target %q is not a member of policy group %q", p.TargetTag, p.GroupTag)
				}
			}
			var prevSelected string
			targetOrigin := int64(0)
			if full {
				targetOrigin = activeSubID
			}
			for _, g := range effective {
				if g.Tag == p.GroupTag {
					prevSelected = g.Selected
					break
				}
			}
			if err := s.store.UpdatePolicyGroupSelectionForOrigin(p.GroupTag, persistedRef, targetOrigin); err != nil {
				s.opMu.Unlock()
				snap := s.stateSnapshot()
				s.broadcast("event/stateSync", snap)
				return snap, err
			}
			if s.state == model.StateRunning && s.engine.IsRunning() {
				if err := s.engine.SelectOutbound(p.GroupTag, p.TargetTag); err != nil {
					_ = s.store.UpdatePolicyGroupSelectionForOrigin(p.GroupTag, prevSelected, targetOrigin)
					s.opMu.Unlock()
					snap := s.stateSnapshot()
					s.broadcast("event/stateSync", snap)
					return snap, err
				}
			}
		}
		snap := s.stateSnapshotLocked(priv)
		s.opMu.Unlock()
		s.broadcastExcept(sender, "event/stateSync", snap)
		return snap, nil

	case "policy/testGroup":
		var p struct {
			GroupTag  string `json:"groupTag"`
			TimeoutMs int    `json:"timeoutMs"`
		}
		if err := json.Unmarshal(rawParams, &p); err != nil {
			return nil, err
		}
		st := s.store.Settings()
		timeoutMs := p.TimeoutMs
		if timeoutMs <= 0 {
			timeoutMs = 5000
		}
		conc := st.UrlTestConcurrency
		if conc <= 0 {
			conc = 24
		}
		if conc > 64 {
			conc = 64
		}
		ctx, cancel := context.WithTimeout(context.Background(), 75*time.Second)
		defer cancel()
		expected := make(map[int64]model.ProxyProfile)
		s.opMu.Lock()
		gen := s.runtimeGen
		for _, prof := range s.store.Profiles() {
			expected[prof.ID] = prof
		}
		var ids []int64
		for _, leaf := range probeGroupLeaves(s.engine.OutboundGroups(), strings.TrimSpace(p.GroupTag)) {
			if id, ok := topology.ParseProfileIDFromTag(leaf); ok {
				ids = append(ids, id)
			}
		}
		release := s.trackURLTests(ids)
		s.opMu.Unlock()
		defer release()
		var dirty int32
		delays, err := s.engine.TestOutboundGroupStream(ctx, strings.TrimSpace(p.GroupTag), st.UrlTestUrl, timeoutMs, conc, func(tag string, ms int) {
			if pid, ok := topology.ParseProfileIDFromTag(tag); ok {
				s.opMu.Lock()
				fresh := s.runtimeGen == gen && s.store.SetProbeLatency(expected[pid], ms)
				s.opMu.Unlock()
				if !fresh {
					return
				}
				atomic.StoreInt32(&dirty, 1)
				s.broadcast("event/urlTestResult", map[string]any{
					"profileId": pid,
					"latencyMs": ms,
				})
			}
		})
		if atomic.LoadInt32(&dirty) != 0 {
			_ = s.store.Flush()
		}
		if err != nil {
			return nil, err
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return map[string]any{
			"delays":        delays,
			"runtimeGroups": snap.RuntimeGroups,
			"state":         snap,
		}, nil

	case "sync/test":
		return s.handleSyncTest(rawParams)

	case "sync/inspect":
		return s.handleSyncInspect()

	case "sync/push", "sync/pull":
		var p struct {
			Modules []string `json:"modules"`
		}
		if len(rawParams) > 0 {
			if err := json.Unmarshal(rawParams, &p); err != nil {
				return nil, fmt.Errorf("invalid sync options: %w", err)
			}
		}
		if p.Modules != nil && len(p.Modules) == 0 {
			return nil, errors.New("select at least one sync module")
		}
		if method == "sync/push" {
			return s.handleSyncPush(p.Modules)
		}
		return s.handleSyncPull(p.Modules)

	default:
		return nil, fmt.Errorf("unknown RPC method: %s", method)
	}
}

func (s *Server) activeProxyDialer() N.Dialer {
	st := s.store.Settings()
	if s.engine.IsRunning() && !strings.EqualFold(st.OutboundMode, "DIRECT") {
		return s.engine.ProxyDialer()
	}
	return nil
}

func (s *Server) handleSyncTest(raw json.RawMessage) (any, error) {
	st := s.store.Settings()
	var p struct {
		Draft *struct {
			URL      string
			Username string
			Password string
		}
	}
	if len(raw) > 0 {
		if err := json.Unmarshal(raw, &p); err != nil {
			return nil, err
		}
	}
	if p.Draft != nil {
		st.WebdavUrl = p.Draft.URL
		st.WebdavUsername = p.Draft.Username
		st.WebdavPassword = p.Draft.Password
	}
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	detail, err := cloudsync.TestProvider(ctx, &st, s.activeProxyDialer())
	if err != nil {
		return nil, err
	}
	snap := s.stateSnapshot()
	return map[string]any{
		"ok":     true,
		"detail": detail,
		"state":  snap,
	}, nil
}

func (s *Server) currentSyncStateFromStore(st *store.Store) cloudsync.SyncState {
	settings, groups, profiles, rules, rps, pgs, ruleSets := st.SyncSnapshot()
	return cloudsync.SyncState{
		Settings:        settings,
		Groups:          groups,
		Profiles:        profiles,
		Rules:           rules,
		RoutingProfiles: rps,
		PolicyGroups:    pgs,
		CustomRuleSets:  ruleSets,
	}
}

func (s *Server) handleSyncInspect() (any, error) {
	local := s.currentSyncStateFromStore(s.store)
	st := local.Settings
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	raw, err := cloudsync.DownloadRaw(ctx, &st, s.activeProxyDialer())
	if err != nil {
		if errors.Is(err, cloudsync.ErrRemoteNotFound) {
			return &cloudsync.RemoteMeta{Exists: false}, nil
		}
		return nil, err
	}
	return cloudsync.DefaultEngine().InspectWithLocal(raw, st.SyncEncryptionPassword, local, runtime.GOOS)
}

var errSyncBusy = errors.New("cloud sync already in progress; please retry")

func (s *Server) handleSyncPush(requestedModules []string) (any, error) {
	if !s.syncMu.TryLock() {
		return nil, errSyncBusy
	}
	defer s.syncMu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()

	// The transport rechecks weak validators before each PUT.
	for attempt := 1; attempt <= 3; attempt++ {
		local := s.currentSyncStateFromStore(s.store)
		st := local.Settings
		modules := requestedModules
		if len(modules) == 0 {
			modules = st.SyncModules
		}

		var prevPayload *cloudsync.SyncPayload
		var remoteETag string
		var baseDigest *[32]byte
		remoteExisted := false
		prevRaw, etag, dlErr := cloudsync.DownloadRawWithMeta(ctx, &st, s.activeProxyDialer())
		if dlErr != nil {
			if errors.Is(dlErr, cloudsync.ErrRemoteConflict) && attempt < 3 {
				continue
			}
			if !errors.Is(dlErr, cloudsync.ErrRemoteNotFound) {
				return nil, fmt.Errorf("read existing remote snapshot before push: %w", dlErr)
			}
		} else {
			dec, decErr := cloudsync.DecodePushBase(prevRaw, st.SyncEncryptionPassword)
			if decErr != nil {
				return nil, fmt.Errorf("decode existing remote snapshot before push: %w", decErr)
			}
			prevPayload = dec
			if cloudsync.StrongETag(etag) {
				remoteETag = etag
			} else {
				digest := sha256.Sum256(prevRaw)
				baseDigest = &digest
			}
			remoteExisted = true
		}

		payload, appliedModules, err := cloudsync.DefaultEngine().ComposePushPayload(local, prevPayload, modules, runtime.GOOS)
		if err != nil {
			return nil, err
		}
		if len(appliedModules) == 0 {
			return nil, errors.New("selected modules have newer versions in cloud backup; update HacBox before pushing")
		}
		encoded, err := cloudsync.EncodeEnvelope(payload, st.SyncEncryptionPassword)
		if err != nil {
			return nil, err
		}
		if err := cloudsync.UploadRawMerged(ctx, &st, s.activeProxyDialer(), encoded, remoteETag, !remoteExisted, baseDigest); err != nil {
			if errors.Is(err, cloudsync.ErrRemoteConflict) && attempt < 3 {
				continue
			}
			return nil, err
		}

		if _, err := s.store.UpdateSettings(func(cur *model.AppSettings) {
			cur.SyncProvider = cloudsync.ProviderWebDAV
			cur.SyncLastAtMs = payload.UpdatedAtMs
			cur.SyncLastDevice = payload.DeviceName
			if slices.Contains(appliedModules, cloudsync.ModuleProxyNetwork) {
				cur.LocalDnsDomainSuffixes = payload.SharedSettings.LocalDnsDomainSuffixes
			}
			if len(requestedModules) > 0 {
				cur.SyncModules = cloudsync.NormalizeModuleSelection(requestedModules)
			}
		}); err != nil {
			return nil, err
		}
		snap := s.stateSnapshot()
		s.broadcast("event/stateSync", snap)
		return map[string]any{
			"ok":           true,
			"updatedAtMs":  payload.UpdatedAtMs,
			"groupCount":   len(payload.Groups),
			"profileCount": len(payload.Profiles),
			"ruleCount":    len(payload.Rules),
			"modules":      appliedModules,
			"encrypted":    strings.TrimSpace(st.SyncEncryptionPassword) != "",
			"state":        snap,
		}, nil
	}
	return nil, cloudsync.ErrRemoteConflict
}

func (s *Server) handleSyncPull(requestedModules []string) (any, error) {
	if !s.syncMu.TryLock() {
		return nil, errSyncBusy
	}
	defer s.syncMu.Unlock()

	st := s.store.Settings()
	modules := requestedModules
	if len(modules) == 0 {
		modules = st.SyncModules
	}
	// P2-05: Unified 75s total budget covering WebDAV download + pre-commit rule-set fetches
	// (comfortably inside Desktop's 90s LONG_RUNNING_RPC_TIMEOUT_MS).
	totalCtx, totalCancel := context.WithTimeout(context.Background(), 75*time.Second)
	defer totalCancel()

	dlRawCtx, dlRawCancel := context.WithTimeout(totalCtx, 30*time.Second)
	raw, err := cloudsync.DownloadRaw(dlRawCtx, &st, s.activeProxyDialer())
	dlRawCancel()
	if err != nil {
		return nil, err
	}
	payload, err := cloudsync.DecodeEnvelope(raw, st.SyncEncryptionPassword)
	if err != nil {
		return nil, err
	}

	// Pre-compute candidate custom rule-set fetch targets OUTSIDE rulesMu / opMu so network I/O
	// never holds core locks, and so new/changed rule-set files are ready on disk BEFORE sing-box
	// config validation & core reload (P1-06).
	prevCustomRuleSets := s.store.CustomRuleSets()
	previewLocal := s.currentSyncStateFromStore(s.store)
	previewMerged, previewApplied, err := cloudsync.DefaultEngine().ApplyPullPayload(previewLocal, payload, modules, runtime.GOOS)
	if err != nil {
		return nil, err
	}

	ruleSetsWillApply := slices.Contains(previewApplied, cloudsync.ModuleCustomRuleSets)
	prevByTag := make(map[string]model.RuleSetEntry, len(prevCustomRuleSets))
	for _, prev := range prevCustomRuleSets {
		prevByTag[strings.ToLower(strings.TrimSpace(prev.Tag))] = prev
	}

	fetchedEntries := make(map[string]model.RuleSetEntry)
	fetchedFiles := make(map[string]engine.RuleSetFileBackup)
	fetchErrors := make(map[string]string)
	newOrChangedTags := make(map[string]bool)
	var failedRuleSets []string

	if ruleSetsWillApply && s.rules != nil {
		proxyPort := 0
		if s.engine.IsRunning() && !strings.EqualFold(previewLocal.Settings.OutboundMode, "DIRECT") {
			proxyPort = previewLocal.Settings.MixedPort
		}
		ruleSetSource := previewMerged.Settings.RuleSetSource
		if strings.TrimSpace(ruleSetSource) == "" {
			ruleSetSource = previewLocal.Settings.RuleSetSource
		}
		for _, entry := range previewMerged.CustomRuleSets {
			if engine.IsBundledRuleSetTag(entry.Tag) {
				continue
			}
			tagKey := strings.ToLower(strings.TrimSpace(entry.Tag))
			prev, existed := prevByTag[tagKey]
			newOrChanged := !existed ||
				strings.TrimSpace(prev.URL) != strings.TrimSpace(entry.URL) ||
				!strings.EqualFold(strings.TrimSpace(prev.SourceType), strings.TrimSpace(entry.SourceType)) ||
				!strings.EqualFold(strings.TrimSpace(prev.Format), strings.TrimSpace(entry.Format))
			if newOrChanged {
				newOrChangedTags[tagKey] = true
			}
			_, ready := s.rules.LocalFileInfo(entry.Tag, entry.Format)
			if !ready || newOrChanged {
				if totalCtx.Err() != nil {
					fetchErrors[tagKey] = totalCtx.Err().Error()
					failedRuleSets = append(failedRuleSets, entry.Tag)
					continue
				}
				entryCtx, entryCancel := context.WithTimeout(totalCtx, 25*time.Second)
				downloaded, file, dlErr := s.rules.FetchEntry(entryCtx, entry, ruleSetSource, proxyPort)
				entryCancel()
				if dlErr == nil {
					fetchedEntries[tagKey] = downloaded
					fetchedFiles[tagKey] = file
				} else {
					fetchErrors[tagKey] = dlErr.Error()
					failedRuleSets = append(failedRuleSets, entry.Tag)
				}
			}
		}
	}

	// P1-06, P1-07, P1-08, P1-09 & P2-04:
	// Run the entire lock-protected publish + commit + rollback phase inside a scoped closure so
	// `rulesMu -> opMu` are held through file publish, validation (even when stopped), commit, and
	// any rollback, and strictly released BEFORE `stateSnapshot()` / `broadcast()`.
	var appliedModules []string
	if err := func() error {
		release, err := s.lockRuleSetWriter()
		if err != nil {
			return err
		}
		defer release()
		s.opMu.Lock()
		defer s.opMu.Unlock()

		txBytes := make([]byte, 16)
		_, _ = rand.Read(txBytes)
		txID := hex.EncodeToString(txBytes)

		var batchHandle *engine.BatchPublishHandle
		var filesChanged bool
		var restoreFiles func() error

		if ruleSetsWillApply && s.rules != nil {
			// P1-07: Reject stale sync downloads if the user modified/added/deleted any custom rule-set
			// while sync/pull was fetching over the network.
			if !reflect.DeepEqual(s.store.CustomRuleSets(), prevCustomRuleSets) {
				return errors.New("custom rule-sets were modified concurrently during cloud sync pull; please retry")
			}

			keptTags := make(map[string]bool, len(previewMerged.CustomRuleSets))
			for _, entry := range previewMerged.CustomRuleSets {
				keptTags[strings.ToLower(strings.TrimSpace(entry.Tag))] = true
			}

			var removeTags []string
			for tagKey, prev := range prevByTag {
				if !keptTags[tagKey] && !engine.IsBundledRuleSetTag(prev.Tag) {
					removeTags = append(removeTags, prev.Tag)
				}
			}
			var staleFailedTags []string
			for tagKey := range fetchErrors {
				if newOrChangedTags[tagKey] {
					for _, entry := range previewMerged.CustomRuleSets {
						if strings.ToLower(strings.TrimSpace(entry.Tag)) == tagKey && !engine.IsBundledRuleSetTag(entry.Tag) {
							staleFailedTags = append(staleFailedTags, entry.Tag)
							break
						}
					}
				}
			}

			// P1-11 (T28): Persist on-disk WAL backups + `.publish-journal.json` linked to `txID`
			// BEFORE mutating any live rule-set file so a daemon kill before Store commit recovers cleanly.
			var pubErr error
			batchHandle, pubErr = s.rules.BeginBatchPublish(txID, fetchedFiles, removeTags, staleFailedTags)
			if pubErr != nil {
				return pubErr
			}
			if batchHandle != nil {
				filesChanged = true
				var filesRestored bool
				restoreFiles = func() error {
					if filesRestored {
						return nil
					}
					filesRestored = true
					return s.rules.RollbackBatchPublish(batchHandle)
				}
			}
		}

		var pullNodeRec cloudsync.PullNodeReconciliation
		var opts stagedOptions
		if filesChanged && restoreFiles != nil {
			opts.restoreFiles = restoreFiles
		}
		opts.reconcileTraffic = func(ts *store.TrafficStore, beforeProfiles, afterProfiles []model.ProxyProfile) {
			if !pullNodeRec.Applied {
				return
			}
			ts.ReconcileSyncedNodes(
				beforeProfiles,
				afterProfiles,
				pullNodeRec.Confirmed,
				pullNodeRec.Remap,
				pullNodeRec.StaleIDs,
				pullNodeRec.ValidNewIDs,
			)
		}
		commitErr := s.commitStagedLocked("cloud sync pull", func(staged *store.Store) (bool, error) {
			localStaged := s.currentSyncStateFromStore(staged)
			merged, applied, nodeRec, applyErr := cloudsync.DefaultEngine().ApplyPullPayloadDetailed(localStaged, payload, modules, runtime.GOOS)
			if applyErr != nil {
				return false, applyErr
			}
			appliedModules = applied
			pullNodeRec = nodeRec
			if ruleSetsWillApply && len(merged.CustomRuleSets) > 0 {
				for i := range merged.CustomRuleSets {
					tagKey := strings.ToLower(strings.TrimSpace(merged.CustomRuleSets[i].Tag))
					if dl, ok := fetchedEntries[tagKey]; ok {
						merged.CustomRuleSets[i] = dl
					} else if errMsg, failed := fetchErrors[tagKey]; failed {
						merged.CustomRuleSets[i].LastError = errMsg
						merged.CustomRuleSets[i].LastUpdatedMs = 0
						merged.CustomRuleSets[i].Ready = false
					}
				}
			}
			if err := staged.ReplaceSyncedStateWithTx(
				merged.Settings,
				merged.Groups,
				merged.Profiles,
				merged.Rules,
				merged.PolicyGroups,
				merged.RoutingProfiles,
				merged.CustomRuleSets,
				txID,
			); err != nil {
				return false, err
			}
			activeGroupID := s.activeRoutingGroupIDFromStore(staged, staged.Settings())
			_ = s.repairDanglingSelectorsForGroup(staged, activeGroupID, nil, false)

			// P1-08 & P1-04: Even when the core is currently stopped, validate required rule-set
			// dependencies (including `policy_groups`-only pulls that activate FULL_CONFIG rules).
			if s.state != model.StateRunning && (ruleSetsWillApply ||
				slices.Contains(applied, cloudsync.ModuleRouting) ||
				slices.Contains(applied, cloudsync.ModulePolicyGroups) ||
				slices.Contains(applied, cloudsync.ModuleSubscriptions) ||
				slices.Contains(applied, cloudsync.ModuleProxyNetwork) ||
				slices.Contains(applied, cloudsync.ModulePerApp)) {
				stagedSettings := staged.Settings()
				isDirect := strings.EqualFold(stagedSettings.OutboundMode, "DIRECT")
				activeID := int64(-1)
				hasStartableNode := isDirect
				if !isDirect {
					if prof, ok := staged.GetProfile(stagedSettings.SelectedProfileId); ok {
						activeID = prof.ID
						hasStartableNode = true
					} else if all := staged.Profiles(); len(all) > 0 {
						activeID = all[0].ID
						hasStartableNode = true
					}
				}
				if trimmedOverride := strings.TrimSpace(stagedSettings.OverrideJson); trimmedOverride != "" {
					var wrapper struct {
						Enabled        bool   `json:"enabled"`
						JSONMergePatch string `json:"jsonMergePatch"`
					}
					if !strings.HasPrefix(trimmedOverride, "{") {
						return false, errors.New("cloud sync pull validation failed: override must be a JSON object")
					}
					if err := json.Unmarshal([]byte(trimmedOverride), &wrapper); err != nil {
						return false, fmt.Errorf("cloud sync pull validation failed: invalid override JSON: %w", err)
					}
					if !hasStartableNode && wrapper.Enabled {
						// No topology is available yet. Check the enabled patch even if
						// the user restored proxy_network before policy_groups.
						stagedSettings.PolicyGroupsEnabled = true
					}
					if patch := strings.TrimSpace(wrapper.JSONMergePatch); patch != "" {
						var patchObj map[string]any
						if err := json.Unmarshal([]byte(patch), &patchObj); err != nil || patchObj == nil {
							return false, fmt.Errorf("cloud sync pull validation failed: override jsonMergePatch must be a JSON object")
						}
					}
				}
				// Validate a disposable direct-mode preview before the first node is
				// imported. The user's mode and selection must remain unchanged.
				if !hasStartableNode {
					stagedSettings.OutboundMode = "DIRECT"
				}
				builder := runtimeBuilder{Server: s, preview: true, allowMissingOverrideNodes: true}
				if len(localStaged.Profiles) == 0 && len(localStaged.CustomRuleSets) == 0 {
					builder.deferredRuleSets = failedRuleSets
				}
				built, err := builder.build(staged, activeID, stagedSettings, stagedSettings.OverrideJson)
				if err != nil {
					return false, err
				}
				if err := s.engine.CheckConfigWithController(built.ConfigJSON, stagedSettings.ExternalController); err != nil {
					return false, fmt.Errorf("cloud sync pull validation failed: %w", err)
				}
			}
			return true, nil
		}, opts)

		if commitErr != nil {
			// P1-09: Rollback runs while STILL holding both opMu and rulesMu!
			if filesChanged && restoreFiles != nil {
				commitErr = errors.Join(commitErr, restoreFiles())
			}
			return commitErr
		}
		if batchHandle != nil && s.rules != nil {
			if err := s.rules.CommitBatchPublish(batchHandle); err != nil {
				return fmt.Errorf("retire committed rule-set journal: %w", err)
			}
		}
		return nil
	}(); err != nil {
		return nil, err
	}

	snap := s.stateSnapshot()
	s.broadcast("event/stateSync", snap)
	return map[string]any{
		"ok":             true,
		"updatedAtMs":    payload.UpdatedAtMs,
		"deviceName":     payload.DeviceName,
		"platform":       payload.Platform,
		"groupCount":     len(payload.Groups),
		"profileCount":   len(payload.Profiles),
		"ruleCount":      len(payload.Rules),
		"modules":        appliedModules,
		"failedRuleSets": failedRuleSets,
		"state":          snap,
	}, nil
}

func (s *Server) importSubscriptionURL(rawURL, customName string) (any, error) {
	return s.importSubscriptionURLWithOptions(rawURL, customName, "NODES_ONLY", "", true, 24)
}

func (s *Server) importSubscriptionURLWithMode(rawURL, customName, importMode string) (any, error) {
	return s.importSubscriptionURLWithOptions(rawURL, customName, importMode, "", true, 24)
}

func normalizeImportMode(raw string) string {
	if strings.EqualFold(strings.TrimSpace(raw), "FULL_CONFIG") {
		return "FULL_CONFIG"
	}
	return "NODES_ONLY"
}

func (s *Server) subscriptionProxy(port int) subscription.ProxyFunc {
	if port > 0 {
		return subscription.MixedProxy(port)
	}
	if strings.EqualFold(s.store.Settings().OutboundMode, "DIRECT") {
		return nil
	}
	// While stopped another client can legitimately own the configured mixed port.
	return sysproxy.ExternalHTTPProxy(s.userSID)
}

func (s *Server) fetchSubscription(
	rawURL string,
	proxyPort int,
	userAgent string,
	allowFullConfig, requirePolicies bool,
) (*parser.SubscriptionFetchResult, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	return parser.FetchSubscriptionForGroupViaProxy(ctx, rawURL, s.subscriptionProxy(proxyPort), userAgent, allowFullConfig, requirePolicies)
}

func (s *Server) subscriptionProxyPort() int {
	settings := s.store.Settings()
	if s.engine.IsRunning() && !strings.EqualFold(settings.OutboundMode, "DIRECT") {
		return settings.MixedPort
	}
	return 0
}

func (s *Server) importSubscriptionURLWithOptions(
	rawURL, customName, importMode, userAgent string,
	autoUpdate bool,
	autoUpdateIntervalHr int,
) (any, error) {
	if unwrapped, ok := parser.ExtractSubscriptionURL(rawURL); ok {
		rawURL = unwrapped
	}
	proxyPort := s.subscriptionProxyPort()
	mode := normalizeImportMode(importMode)
	cleanUA := parser.NormalizeStoredUserAgent(userAgent)
	if autoUpdateIntervalHr < 1 {
		autoUpdateIntervalHr = 24
	} else if autoUpdateIntervalHr > 720 {
		autoUpdateIntervalHr = 720
	}

	res, err := s.fetchSubscription(rawURL, proxyPort, cleanUA, mode == "FULL_CONFIG", false)
	if err != nil {
		return nil, err
	}

	name := strings.TrimSpace(customName)
	if name == "" {
		name = res.Title
	}
	grp, err := s.store.CreateGroup(model.ProxyGroup{
		Name:                 name,
		Type:                 model.GroupSubscription,
		SubscriptionUrl:      strings.TrimSpace(rawURL),
		UserAgent:            cleanUA,
		AutoUpdate:           autoUpdate,
		AutoUpdateIntervalHr: autoUpdateIntervalHr,
		LastUpdatedMs:        model.NowMs(),
		UploadBytes:          res.UserInfo.Upload,
		DownloadBytes:        res.UserInfo.Download,
		TotalBytes:           res.UserInfo.Total,
		ExpireMs:             res.UserInfo.ExpireMs,
		ImportMode:           mode,
	})
	if err != nil {
		return nil, err
	}

	if mode == "FULL_CONFIG" {
		applyCtx, applyCancel := context.WithTimeout(context.Background(), 20*time.Second)
		count, pgCount, ruleCount, warnings, handled, fErr := s.applyFullSubscriptionBody(applyCtx, grp, res.RawBody, proxyPort, false, nil)
		applyCancel()
		if fErr != nil {
			_ = s.store.DeleteGroup(grp.ID)
			return nil, fErr
		}
		if handled && count > 0 {
			_, _ = s.store.UpdateSettings(func(st *model.AppSettings) {
				if st.SmartMode.Active {
					return
				}
				st.SelectedGroupId = grp.ID
				if pgCount > 0 {
					st.PolicyGroupsEnabled = true
				}
			})
			_ = s.store.PruneEmptyDefaultGroup()
			return map[string]any{"group": grp, "count": count, "pgCount": pgCount, "ruleCount": ruleCount, "warnings": warnings, "state": s.stateSnapshot()}, nil
		}
	}

	if len(res.Proxies) == 0 {
		_ = s.store.DeleteGroup(grp.ID)
		return nil, fmt.Errorf("no valid proxy nodes found in subscription")
	}

	profiles, detours := importedNodes(res.Proxies)
	added, err := s.store.AddProfilesWithDetours(grp.ID, profiles, detours)
	if err != nil {
		_ = s.store.DeleteGroup(grp.ID)
		return nil, err
	}
	_, _ = s.store.UpdateSettings(func(st *model.AppSettings) {
		if st.SmartMode.Active {
			return
		}
		st.SelectedGroupId = grp.ID
	})
	_ = s.store.PruneEmptyDefaultGroup()
	return map[string]any{"group": grp, "count": len(added), "state": s.stateSnapshot()}, nil
}

func (s *Server) refreshSubscriptionGroup(grp model.ProxyGroup) (any, error) {
	return s.refreshSubscriptionGroupWithOptions(grp, false)
}

func (s *Server) refreshSubscriptionGroupWithOptions(grp model.ProxyGroup, autoEnablePolicyGroups bool) (any, error) {
	s.refreshMu.Lock()
	if s.refreshingGroups[grp.ID] {
		s.refreshMu.Unlock()
		return nil, fmt.Errorf("subscription is already refreshing")
	}
	s.refreshingGroups[grp.ID] = true
	s.refreshMu.Unlock()
	defer func() {
		s.refreshMu.Lock()
		delete(s.refreshingGroups, grp.ID)
		s.refreshMu.Unlock()
	}()

	latestAtStart, ok := s.store.GetGroup(grp.ID)
	if !ok {
		return nil, fmt.Errorf("subscription group not found")
	}
	grp = latestAtStart
	reqURL := strings.TrimSpace(grp.SubscriptionUrl)
	reqUA := parser.NormalizeStoredUserAgent(grp.UserAgent)
	reqMode := normalizeImportMode(grp.ImportMode)
	if reqURL == "" {
		return nil, fmt.Errorf("subscription URL is empty")
	}

	proxyPort := s.subscriptionProxyPort()
	isFullMode := reqMode == "FULL_CONFIG"

	res, err := s.fetchSubscription(reqURL, proxyPort, reqUA, isFullMode, isFullMode && s.hasSubscriptionPolicies(grp))
	if err != nil {
		return nil, err
	}

	// Re-read latest group row before applying so we never overwrite a group whose URL, UA, or import mode
	// was changed (or deleted) while the network fetch was in flight.
	verifyGroupUnchanged := func() (model.ProxyGroup, error) {
		latest, exists := s.store.GetGroup(grp.ID)
		if !exists {
			return model.ProxyGroup{}, fmt.Errorf("subscription group was deleted during refresh")
		}
		if strings.TrimSpace(latest.SubscriptionUrl) != reqURL ||
			parser.NormalizeStoredUserAgent(latest.UserAgent) != reqUA ||
			normalizeImportMode(latest.ImportMode) != reqMode {
			return model.ProxyGroup{}, fmt.Errorf("subscription settings changed during refresh; stale response discarded")
		}
		return latest, nil
	}

	latest, err := verifyGroupUnchanged()
	if err != nil {
		return nil, err
	}

	applyFreshMeta := func() error {
		metaGrp, mErr := verifyGroupUnchanged()
		if mErr != nil {
			return mErr
		}
		metaGrp.LastUpdatedMs = model.NowMs()
		if res.UserInfo.Total > 0 || res.UserInfo.Upload > 0 || res.UserInfo.Download > 0 || res.UserInfo.ExpireMs > 0 {
			metaGrp.UploadBytes = res.UserInfo.Upload
			metaGrp.DownloadBytes = res.UserInfo.Download
			metaGrp.TotalBytes = res.UserInfo.Total
			metaGrp.ExpireMs = res.UserInfo.ExpireMs
		}
		_, uErr := s.store.UpdateGroup(metaGrp)
		return uErr
	}

	if isFullMode {
		applyCtx, applyCancel := context.WithTimeout(context.Background(), 20*time.Second)
		count, pgCount, ruleCount, warnings, handled, fErr := s.applyFullSubscriptionBody(
			applyCtx,
			latest,
			res.RawBody,
			proxyPort,
			true,
			func() error {
				_, vErr := verifyGroupUnchanged()
				return vErr
			},
		)
		applyCancel()
		if fErr != nil {
			return nil, fErr
		}
		if handled && (count > 0 || pgCount > 0) {
			if err := applyFreshMeta(); err != nil {
				return nil, err
			}
			prevPolicyEnabled := s.store.Settings().PolicyGroupsEnabled
			autoEnabledPolicy := false
			if autoEnablePolicyGroups && pgCount > 0 && !prevPolicyEnabled {
				updatedSettings, _ := s.store.UpdateSettings(func(st *model.AppSettings) {
					if st.SmartMode.Active {
						return
					}
					st.PolicyGroupsEnabled = true
				})
				autoEnabledPolicy = updatedSettings.PolicyGroupsEnabled
			}
			if s.engine.IsRunning() {
				if _, reloadErr := s.reloadCoreIfRunningIfChanged(); reloadErr != nil {
					if autoEnabledPolicy {
						_, _ = s.store.UpdateSettings(func(st *model.AppSettings) {
							st.PolicyGroupsEnabled = prevPolicyEnabled
						})
					}
					return nil, fmt.Errorf("subscription updated (%d nodes), but failed to reload running core: %w", count, reloadErr)
				}
			}
			return map[string]any{"count": count, "pgCount": pgCount, "ruleCount": ruleCount, "warnings": warnings, "state": s.stateSnapshot()}, nil
		}
	}

	if len(res.Proxies) == 0 {
		return nil, fmt.Errorf("no valid proxy nodes found in subscription")
	}

	profiles, detours := importedNodes(res.Proxies)
	existingProfiles := s.groupProfiles(latest.ID)
	count := len(existingProfiles)
	if !importedNodesEqual(existingProfiles, profiles, detours) {
		candidate, commit := s.store.PrepareSubscription()
		if _, err := verifyGroupUnchanged(); err != nil {
			return nil, err
		}
		added, remap, err := candidate.ReplaceGroupProfilesWithDetours(latest.ID, profiles, detours)
		if err != nil {
			return nil, err
		}
		if err := s.repairPolicySelections(candidate, 0, nil); err != nil {
			return nil, err
		}
		if err := s.validateSubscriptionCandidate(candidate, latest.ID, added); err != nil {
			return nil, err
		}
		if err := s.commitSubscription(commit, remap); err != nil {
			return nil, err
		}
		count = len(added)
	}
	if err := applyFreshMeta(); err != nil {
		return nil, err
	}
	if s.engine.IsRunning() {
		if _, reloadErr := s.reloadCoreIfRunningIfChanged(); reloadErr != nil {
			return nil, fmt.Errorf("subscription updated (%d nodes), but failed to reload running core: %w", count, reloadErr)
		}
	}
	return map[string]any{"count": count, "state": s.stateSnapshot()}, nil
}

const autoUpdateFailureBackoffMs = int64(15 * 60 * 1000)

func isGroupDueForAutoUpdate(g model.ProxyGroup, nowMs, lastAttemptMs int64) bool {
	if g.Type != model.GroupSubscription || !g.AutoUpdate || strings.TrimSpace(g.SubscriptionUrl) == "" {
		return false
	}
	if lastAttemptMs > 0 && nowMs-lastAttemptMs < autoUpdateFailureBackoffMs {
		return false
	}
	hours := g.AutoUpdateIntervalHr
	if hours < 1 {
		hours = 1
	} else if hours > 720 {
		hours = 720
	}
	intervalMs := int64(hours) * 3_600_000
	return nowMs-g.LastUpdatedMs >= intervalMs
}

func (s *Server) autoUpdateLoop() {
	initTimer := time.NewTimer(10 * time.Second)
	defer initTimer.Stop()
	select {
	case <-s.stopCh:
		return
	case <-initTimer.C:
	}

	s.checkAndAutoUpdateDueSubscriptions()

	ticker := time.NewTicker(15 * time.Minute)
	defer ticker.Stop()
	for {
		select {
		case <-s.stopCh:
			return
		case <-ticker.C:
			s.checkAndAutoUpdateDueSubscriptions()
		}
	}
}

func (s *Server) checkAndAutoUpdateDueSubscriptions() int {
	nowMs := model.NowMs()
	groups := s.store.Groups()
	var due []model.ProxyGroup
	s.refreshMu.Lock()
	for _, g := range groups {
		if isGroupDueForAutoUpdate(g, nowMs, s.autoUpdateAttemptMs[g.ID]) {
			due = append(due, g)
		}
	}
	s.refreshMu.Unlock()

	updated := 0
	for _, g := range due {
		select {
		case <-s.stopCh:
			return updated
		default:
		}
		s.refreshMu.Lock()
		s.autoUpdateAttemptMs[g.ID] = model.NowMs()
		s.refreshMu.Unlock()
		if _, err := s.refreshSubscriptionGroup(g); err == nil {
			updated++
		} else if s.engine != nil {
			s.engine.LogHub().AppendSystem(3, fmt.Sprintf("auto-update subscription %q failed: %v", g.Name, err))
		}
	}
	if updated > 0 {
		s.broadcast("event/stateSync", s.stateSnapshot())
	}
	return updated
}

// Register under opMu before releasing the candidate snapshot. A graph
// commit takes the same lock, while the network work runs outside it.
func (s *Server) trackURLTests(ids []int64) func() {
	s.urlTestMu.Lock()
	defer s.urlTestMu.Unlock()
	if s.urlTestRefs == nil {
		s.urlTestRefs = make(map[int64]int)
	}
	for _, id := range ids {
		s.urlTestRefs[id]++
	}
	return func() {
		s.urlTestMu.Lock()
		defer s.urlTestMu.Unlock()
		for _, id := range ids {
			s.urlTestRefs[id]--
			if s.urlTestRefs[id] == 0 {
				delete(s.urlTestRefs, id)
			}
		}
	}
}

func (s *Server) retesting(ids map[int64]bool) bool {
	s.urlTestMu.Lock()
	defer s.urlTestMu.Unlock()
	for id := range ids {
		if s.urlTestRefs[id] > 0 {
			return true
		}
	}
	return false
}

func (s *Server) runUrlTestBatch(profileIDs []int64) (any, error) {
	s.opMu.Lock()
	probeGen := s.runtimeGen
	release := s.trackURLTests(profileIDs)
	s.opMu.Unlock()
	defer release()
	publish := func(profile model.ProxyProfile, ms int, live bool) bool {
		s.opMu.Lock()
		defer s.opMu.Unlock()
		if probeGen != s.runtimeGen || !s.store.SetProbeLatency(profile, ms) {
			return false
		}
		if !live && s.engine.IsRunning() {
			s.engine.SetOutboundDelay(topology.NodeTag(profile.ID), ms)
		}
		return true
	}
	targets := make([]model.ProxyProfile, 0, len(profileIDs))
	byTag := make(map[string]*model.ProxyProfile)
	var tags []string
	var shells map[int64]bool
	var profiles []model.ProxyProfile
	if len(profileIDs) > 1 {
		profiles = s.store.Profiles()
		shells = store.ShadowTLSTransports(profiles)
	}
	for _, id := range profileIDs {
		if shells[id] {
			continue
		}
		if prof, ok := s.store.GetProfile(id); ok && prof.Config.Protocol != model.ProtocolCustom {
			targets = append(targets, prof)
			tag := fmt.Sprintf("node-%d", prof.ID)
			byTag[tag] = &targets[len(targets)-1]
			tags = append(tags, tag)
		}
	}
	if len(targets) == 0 {
		return map[string]any{"tested": 0}, nil
	}

	settings := s.store.Settings()
	// Fast path: when testing a single node that is already compiled inside the live running core,
	// probe it directly so HistoryStorage & runtimeGroups refresh immediately with zero temporary box spin-up.
	if len(targets) == 1 && s.engine.IsRunning() {
		pid := targets[0].ID
		liveTag := topology.NodeTag(pid)
		pCtx, pCancel := context.WithTimeout(context.Background(), 6*time.Second)
		ms, found, testErr := s.engine.TestSingleOutbound(pCtx, liveTag, settings.UrlTestUrl, 5000)
		if !found && !settings.PolicyGroupsEnabled && settings.OutboundMode != "DIRECT" && pid == settings.SelectedProfileId && !s.engine.SmartRunning() {
			ms, found, testErr = s.engine.TestSingleOutbound(pCtx, "proxy", settings.UrlTestUrl, 5000)
		}
		pCancel()
		if found {
			if testErr != nil {
				ms = 0
			}
			if !publish(targets[0], ms, true) {
				return nil, store.ErrStagedRevisionConflict
			}
			_ = s.store.Flush()
			errText := ""
			if testErr != nil {
				errText = engine.SanitizeProbeError(testErr)
			}
			s.broadcast("event/urlTestResult", map[string]any{
				"profileId": pid,
				"latencyMs": ms,
				"error":     errText,
			})
			s.broadcast("event/stateSync", s.stateSnapshot())
			return map[string]any{"tested": 1, "results": map[int64]int{pid: ms}}, nil
		}
	}

	if profiles == nil {
		profiles = s.store.Profiles()
	}
	groups := s.store.AllEffectivePolicyGroups()
	cfgJson, compileErrors, err := config.BuildBatchUrlTestConfigWithTopologyDetailed(targets, profiles, groups, settings)

	results := make(map[int64]int)
	var resMu sync.Mutex
	if len(compileErrors) > 0 {
		filteredTags := make([]string, 0, len(tags))
		for _, tag := range tags {
			id := byTag[tag].ID
			if cerr, failed := compileErrors[id]; failed {
				if !publish(*byTag[tag], 0, false) {
					continue
				}
				results[id] = 0
				s.broadcast("event/urlTestResult", map[string]any{
					"profileId": id,
					"latencyMs": 0,
					"error":     engine.SanitizeStageError("configuration", cerr),
				})
				continue
			}
			filteredTags = append(filteredTags, tag)
		}
		tags = filteredTags
	}
	if err != nil {
		if len(results) > 0 {
			_ = s.store.Flush()
			s.broadcast("event/stateSync", s.stateSnapshot())
		}
		return nil, errors.New(engine.SanitizeStageError("configuration", err))
	}

	ctx, cancel := context.WithTimeout(context.Background(), 75*time.Second)
	isMultiBatch := len(targets) > 1
	if isMultiBatch {
		// Only cancel previous multi-node batch runs; rapid single-node tests must never silently abort each other.
		s.urlTestMu.Lock()
		if s.urlTestCancel != nil {
			s.urlTestCancel()
		}
		s.urlTestCancel = cancel
		s.urlTestMu.Unlock()
	}
	defer cancel()

	if len(tags) > 0 {
		report := func(r engine.UrlTestBatchResult) {
			target := byTag[r.Tag]
			if target == nil || target.ID <= 0 {
				return
			}
			id := target.ID
			if !publish(*target, r.LatencyMs, false) {
				return
			}
			resMu.Lock()
			results[id] = r.LatencyMs
			resMu.Unlock()
			s.broadcast("event/urlTestResult", map[string]any{
				"profileId": id,
				"latencyMs": r.LatencyMs,
				"error":     r.Error,
			})
		}
		run := func(part []string) error {
			raw := cfgJson
			if len(part) != len(tags) {
				subset := make([]model.ProxyProfile, 0, len(part))
				for _, tag := range part {
					subset = append(subset, *byTag[tag])
				}
				var buildErr error
				raw, _, buildErr = config.BuildBatchUrlTestConfigWithTopologyDetailed(subset, profiles, groups, settings)
				if buildErr != nil {
					return buildErr
				}
			}
			return s.engine.UrlTestBatch(ctx, raw, part, settings.UrlTestUrl, settings.UrlTestConcurrency, 5000, report)
		}
		err = runProbePartitions(ctx, tags, run, report)
	}
	resMu.Lock()
	hasResults := len(results) > 0
	resMu.Unlock()
	if hasResults {
		_ = s.store.Flush()
	}
	if err != nil {
		return nil, errors.New(engine.SanitizeProbeError(err))
	}
	if s.engine.IsRunning() {
		s.broadcast("event/stateSync", s.stateSnapshot())
	}
	return map[string]any{"tested": len(results), "results": results}, nil
}

// Split only failures raised before the first worker starts. Never repeat
// completed network probes or extend the original cancellation deadline.
func runProbePartitions(
	ctx context.Context,
	tags []string,
	run func([]string) error,
	report func(engine.UrlTestBatchResult),
) error {
	var probe func([]string) error
	probe = func(part []string) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		err := run(part)
		var stage *engine.ProbeStageError
		if err == nil || ctx.Err() != nil || !errors.As(err, &stage) {
			return err
		}
		switch stage.Stage {
		case "configuration", "core setup", "core startup":
		default:
			return err
		}
		if len(part) == 1 {
			if len(tags) == 1 {
				return err
			}
			report(engine.UrlTestBatchResult{Tag: part[0], Error: engine.SanitizeProbeError(err)})
			return nil
		}
		mid := len(part) / 2
		if err := probe(part[:mid]); err != nil {
			return err
		}
		return probe(part[mid:])
	}
	return probe(tags)
}

func maxInt64(a, b int64) int64 {
	if a > b {
		return a
	}
	return b
}

// findPrimarySelector resolves the compiled primary policy group (matching topology.Compile's
// first group in (OrderIndex, ID) order, NEVER skipping hidden groups) and returns it only if
// it is a selector. When runningPrimaryTag is known, it matches that exact tag.
func findPrimarySelector(effectivePGs []model.PolicyGroup, runningPrimaryTag string) *model.PolicyGroup {
	if len(effectivePGs) == 0 {
		return nil
	}
	var primary *model.PolicyGroup
	if runningPrimaryTag != "" {
		for i := range effectivePGs {
			if effectivePGs[i].Tag == runningPrimaryTag {
				primary = &effectivePGs[i]
				break
			}
		}
	} else {
		primary = &effectivePGs[0]
		for i := 1; i < len(effectivePGs); i++ {
			if effectivePGs[i].OrderIndex < primary.OrderIndex ||
				(effectivePGs[i].OrderIndex == primary.OrderIndex && effectivePGs[i].ID < primary.ID) {
				primary = &effectivePGs[i]
			}
		}
	}
	if primary == nil || !strings.EqualFold(primary.Type, "selector") {
		return nil
	}
	return primary
}

func parsePolicyNodeSelectionID(ref string) (int64, bool) {
	trimmed := strings.TrimSpace(ref)
	if strings.HasPrefix(trimmed, "node:") {
		id, err := strconv.ParseInt(strings.TrimPrefix(trimmed, "node:"), 10, 64)
		return id, err == nil && id > 0
	}
	return topology.ParseProfileIDFromTag(trimmed)
}

// repairPolicySelections resolves shared selectors in the active subscription's
// scope only. A background subscription can also own private FULL_CONFIG groups.
func (s *Server) repairPolicySelections(staged *store.Store, ownerID int64, lostSelections map[string]string) error {
	activeID := s.activeRoutingGroupIDFromStore(staged, staged.Settings())
	if ownerID > 0 && ownerID != activeID {
		if _, owned := staged.EffectivePolicyGroupsForSub(ownerID); owned {
			if err := s.repairDanglingSelectorsForGroup(staged, ownerID, lostSelections, true); err != nil {
				return err
			}
		}
		lostSelections = nil
	}
	return s.repairDanglingSelectorsForGroup(staged, activeID, lostSelections, true)
}

// repairDanglingSelectorsForGroup inspects the compiled selector topology for targetGroupID and
// repairs any selector whose explicitly persisted node:<id> (or lostSelections entry from a
// FULL_CONFIG refresh) is no longer a compiled member of that selector. Explicit "direct",
// "block", "pg:*" auto groups, initial empty selections, and still-valid node selections are
// preserved verbatim. When strict is true and a selector on an active routing chain (primary,
// final, or any enabled routing rule target, transitively through selected sub-groups) has no
// remaining selectable proxy node, an error is returned instead of silently falling back to direct.
func (s *Server) repairDanglingSelectorsForGroup(
	staged *store.Store,
	targetGroupID int64,
	lostSelections map[string]string,
	strict bool,
) error {
	st := staged.Settings()
	if len(staged.Profiles()) == 0 || (!st.PolicyGroupsEnabled && len(lostSelections) == 0) {
		return nil
	}
	effectivePGs, _ := staged.EffectivePolicyGroupsForSub(targetGroupID)
	if len(effectivePGs) == 0 {
		return nil
	}
	snap, err := config.CompilePolicyGroupTopology(
		st.SelectedProfileId,
		targetGroupID,
		staged.Profiles(),
		effectivePGs,
		staged.AllEffectivePolicyGroups(),
		st,
	)
	if err != nil {
		return err
	}
	primaryTag := snap.PrimaryTag
	groupTypes := snap.GroupTypes
	groupMembers := snap.GroupMembers

	// Recursively verify a candidate sub-group actually resolves to a proxy node (never direct/block).
	var groupResolvesToProxy func(tag string, visiting map[string]bool) bool
	groupResolvesToProxy = func(tag string, visiting map[string]bool) bool {
		if visiting[tag] {
			return false
		}
		visiting[tag] = true
		defer delete(visiting, tag)

		gType := strings.ToLower(strings.TrimSpace(groupTypes[tag]))
		members := groupMembers[tag]
		if len(members) == 0 {
			return false
		}
		resolves := func(member string) bool {
			if pid, ok := topology.ParseProfileIDFromTag(member); ok {
				_, exists := staged.GetProfile(pid)
				return exists
			}
			return groupTypes[member] != "" && groupResolvesToProxy(member, visiting)
		}
		switch gType {
		case "urltest", "fallback":
			// Automatic groups can switch to any member, including DIRECT.
			for _, member := range members {
				if !resolves(member) {
					return false
				}
			}
			return true
		case "selector":
			selected := snap.Selections[tag]
			if selected == "" {
				selected = members[0]
			}
			return resolves(selected)
		default:
			return false
		}
	}

	activeGroupID := s.activeRoutingGroupIDFromStore(staged, st)
	syncGlobalSelection := targetGroupID == activeGroupID
	rules, defaultFinal := staged.EffectiveRoutingForGroup(targetGroupID, true, st.ActiveRoutingProfileID)
	protected := computeProtectedPolicyGroups(primaryTag, snap.FinalOutbound, defaultFinal, effectivePGs, rules, groupTypes, groupMembers)

	// Process the primary selector first (so any SelectedProfileId sync feeds child selectors),
	// then repair any secondary/nested selectors that also point at a deleted/lost node.
	ordered := make([]*model.PolicyGroup, 0, len(effectivePGs))
	for i := range effectivePGs {
		if effectivePGs[i].Tag == primaryTag {
			ordered = append(ordered, &effectivePGs[i])
			break
		}
	}
	for i := range effectivePGs {
		if effectivePGs[i].Tag != primaryTag {
			ordered = append(ordered, &effectivePGs[i])
		}
	}

	for _, pg := range ordered {
		if !strings.EqualFold(groupTypes[pg.Tag], topology.GroupTypeSelector) ||
			!strings.EqualFold(pg.Type, "selector") {
			continue
		}
		oldNodeID, wasNodeRef := parsePolicyNodeSelectionID(pg.Selected)
		previous, isLost := lostSelections[pg.Tag]
		if !wasNodeRef && !isLost {
			continue
		}
		members := groupMembers[pg.Tag]
		if isLost {
			if id, ok := parsePolicyNodeSelectionID(previous); ok && containsString(members, topology.NodeTag(id)) {
				if _, exists := staged.GetProfile(id); exists {
					if err := staged.UpdatePolicyGroupSelectionForOrigin(pg.Tag, fmt.Sprintf("node:%d", id), pg.OriginGroupId); err != nil {
						return err
					}
					continue
				}
			}
		}
		if wasNodeRef && !isLost && containsString(members, topology.NodeTag(oldNodeID)) {
			continue
		}

		curSt := staged.Settings()
		var replacementID int64
		if curSt.SelectedProfileId > 0 && containsString(members, topology.NodeTag(curSt.SelectedProfileId)) {
			if _, ok := staged.GetProfile(curSt.SelectedProfileId); ok {
				replacementID = curSt.SelectedProfileId
			}
		}
		if replacementID <= 0 {
			for _, m := range members {
				if pid, ok := topology.ParseProfileIDFromTag(m); ok {
					if prof, exists := staged.GetProfile(pid); exists {
						replacementID = prof.ID
						if pg.Tag == primaryTag && syncGlobalSelection {
							if _, err := staged.UpdateSettings(func(cur *model.AppSettings) {
								cur.SelectedProfileId = prof.ID
								cur.SelectedGroupId = prof.GroupID
								if cur.LastProfileByGroup == nil {
									cur.LastProfileByGroup = map[int64]int64{}
								}
								cur.LastProfileByGroup[prof.GroupID] = prof.ID
							}); err != nil {
								return err
							}
						}
						break
					}
				}
			}
		}
		var replacementRef string
		if replacementID > 0 {
			replacementRef = fmt.Sprintf("node:%d", replacementID)
		} else {
			for _, m := range members {
				if m == "direct" || m == "block" {
					continue
				}
				if groupTypes[m] != "" && groupResolvesToProxy(m, make(map[string]bool)) {
					replacementRef = "pg:" + m
					break
				}
			}
		}
		if replacementRef == "" {
			// A non-primary empty scoped group already compiles fail-closed to ["block"] without
			// widening direct traffic; only fail hard if the primary group has no proxy or if
			// an active protected group would fall back to direct instead of block.
			nonPrimaryFailClosed := pg.Tag != primaryTag &&
				len(members) == 1 && members[0] == "block"
			if strict && protected[pg.Tag] && !nonPrimaryFailClosed {
				return fmt.Errorf("no selectable proxy node remains in policy group %q", pg.Tag)
			}
			// Keep the original node intent on idle or fail-closed groups. Clearing it would
			// make a later activation/refresh indistinguishable from a first import.
			if isLost {
				if err := staged.UpdatePolicyGroupSelectionForOrigin(pg.Tag, previous, pg.OriginGroupId); err != nil {
					return err
				}
			}
			continue
		}
		if err := staged.UpdatePolicyGroupSelectionForOrigin(pg.Tag, replacementRef, pg.OriginGroupId); err != nil {
			return err
		}
		pg.Selected = replacementRef
		if replacementID > 0 {
			snap.Selections[pg.Tag] = topology.NodeTag(replacementID)
		} else {
			snap.Selections[pg.Tag] = strings.TrimPrefix(replacementRef, "pg:")
		}
	}
	return nil
}

// computeProtectedPolicyGroups returns the transitive set of policy group tags reachable from
// the compiled primary group, final outbound, default routing final, and enabled routing rules.
func computeProtectedPolicyGroups(
	primaryTag string,
	finalOutbound string,
	defaultFinal string,
	effectivePGs []model.PolicyGroup,
	rules []model.RoutingRule,
	groupTypes map[string]string,
	groupMembers map[string][]string,
) map[string]bool {
	protected := make(map[string]bool)
	pgByTag := make(map[string]model.PolicyGroup, len(effectivePGs))
	for _, pg := range effectivePGs {
		pgByTag[pg.Tag] = pg
	}
	queue := make([]string, 0, 8)
	enqueueRef := func(raw string) {
		trimmed := strings.TrimSpace(raw)
		if trimmed == "" {
			return
		}
		if strings.HasPrefix(trimmed, "pg:") {
			trimmed = strings.TrimSpace(strings.TrimPrefix(trimmed, "pg:"))
		}
		if _, ok := groupTypes[trimmed]; ok && !protected[trimmed] {
			queue = append(queue, trimmed)
		}
	}
	enqueueRef(primaryTag)
	enqueueRef(finalOutbound)
	enqueueRef(defaultFinal)
	for _, r := range rules {
		if r.Enabled {
			enqueueRef(r.Outbound)
		}
	}
	for len(queue) > 0 {
		tag := queue[0]
		queue = queue[1:]
		if protected[tag] {
			continue
		}
		protected[tag] = true
		members := groupMembers[tag]
		if strings.EqualFold(groupTypes[tag], topology.GroupTypeSelector) {
			pg, ok := pgByTag[tag]
			if !ok {
				continue
			}
			sel := strings.TrimSpace(pg.Selected)
			if sel == "" {
				if len(members) > 0 {
					enqueueRef(members[0])
				}
				continue
			}
			target := sel
			if strings.HasPrefix(target, "pg:") {
				target = strings.TrimSpace(strings.TrimPrefix(target, "pg:"))
			}
			if _, isGroup := groupTypes[target]; isGroup && containsString(members, target) {
				enqueueRef(target)
			}
		} else {
			for _, m := range members {
				enqueueRef(m)
			}
		}
	}
	return protected
}

func containsString(list []string, target string) bool {
	for _, s := range list {
		if s == target {
			return true
		}
	}
	return false
}

func (s *Server) stopRunningCoreOnlyLocked() {
	s.runtimeGen++
	s.clearPendingAppScanCatchup()
	if s.winBridge != nil {
		s.winBridge.Stop()
	}
	_ = s.settleTrafficSnapshot(time.Now(), true, true)
	_ = s.stopAgentRuntimeLocked()
	if s.manageSysProxyInCore() {
		if err := s.sysProxyOps().disable(s.userSID); err != nil {
			s.engine.LogHub().AppendSystem(3, "system proxy disable warning: "+err.Error())
		}
	}
	s.state = model.StateStopped
	s.tunActive = false
	s.activeWinBridge = false
	s.activeWinBridgeEntries = nil
	s.sessionProxyVerified = false
	s.activeSysProxy = false
	s.activeSysProxyTarget = ""
	s.activeSysProxyBypass = nil
	s.activeProfileID = -1
	s.activeProfile = ""
	s.activeConfigJSON = ""
	s.activeBuilt = nil
	s.activeProfiles = controller.RuntimeProfiles{}
	s.activeController = controller.Settings{}
	s.activeNativeDashReady = false
	s.broadcastStatus(s.commitStatusLocked())
}

// syncPrimarySelectorToNode uses the shared topology compiler (handling sourceGroupIds=-1,
// explicit source lists, dynamicFilterName regexes, cycle skips, and overrides) to align
// the compiled primary selector with target. When forceSelect is true (explicit profile/select),
// a target excluded from the compiled primary selector is rejected instead of silently falling back.
func syncPrimarySelectorToNode(staged *store.Store, target model.ProxyProfile, forceSelect bool) error {
	st := staged.Settings()
	if !st.PolicyGroupsEnabled || target.ID <= 0 {
		return nil
	}
	effectivePGs, isFullSub := staged.EffectivePolicyGroupsForSub(target.GroupID)
	if len(effectivePGs) == 0 {
		return nil
	}
	primaryTag, groupTypes, groupMembers, err := config.CompilePolicyGroupSnapshot(
		target.ID,
		target.GroupID,
		staged.Profiles(),
		effectivePGs,
		staged.AllEffectivePolicyGroups(),
		st,
	)
	if err != nil {
		return err
	}
	if primaryTag == "" || !strings.EqualFold(groupTypes[primaryTag], topology.GroupTypeSelector) {
		return nil
	}
	nodeTag := topology.NodeTag(target.ID)
	contains := containsString(groupMembers[primaryTag], nodeTag)
	if !contains {
		if forceSelect {
			return fmt.Errorf("node %q is excluded by policy group %q and cannot be selected directly", target.Name, primaryTag)
		}
		return nil
	}
	var primary *model.PolicyGroup
	for i := range effectivePGs {
		if effectivePGs[i].Tag == primaryTag {
			primary = &effectivePGs[i]
			break
		}
	}
	if primary == nil || !strings.EqualFold(primary.Type, "selector") {
		return nil
	}
	if !forceSelect {
		// On group/activate, preserve a FULL_CONFIG subscription's own remembered selection
		// and preserve shared auto-group refs (pg:*) that dynamically track the active subscription.
		if isFullSub {
			return nil
		}
		if strings.HasPrefix(strings.TrimSpace(primary.Selected), "pg:") {
			return nil
		}
	}
	return staged.UpdatePolicyGroupSelectionForOrigin(primary.Tag, fmt.Sprintf("node:%d", target.ID), primary.OriginGroupId)
}

func (s *Server) parseScopedGroupParam(rawParams json.RawMessage) (int64, error) {
	trimmed := strings.TrimSpace(string(rawParams))
	if trimmed == "" || trimmed == "null" {
		return 0, fmt.Errorf("groupId is required")
	}
	var p struct {
		GroupID   *int64 `json:"groupId"`
		AllGroups bool   `json:"allGroups"`
	}
	if err := json.Unmarshal(rawParams, &p); err != nil {
		return 0, fmt.Errorf("invalid groupId parameter: %w", err)
	}
	if p.AllGroups {
		if p.GroupID != nil {
			return 0, fmt.Errorf("groupId and allGroups cannot be combined")
		}
		return 0, nil
	}
	if p.GroupID == nil || *p.GroupID <= 0 {
		return 0, fmt.Errorf("valid positive groupId is required")
	}
	targetID := *p.GroupID
	for _, g := range s.store.Groups() {
		if g.ID == targetID {
			return targetID, nil
		}
	}
	return 0, fmt.Errorf("group %d not found", targetID)
}

func importedNodes(parsed []parser.ParsedProxy) ([]model.ProxyProfile, map[int]int) {
	nodes := make([]model.ProxyProfile, len(parsed))
	detours := make(map[int]int)
	for i, item := range parsed {
		nodes[i] = model.ProxyProfile{Name: item.Name, Protocol: item.Config.Protocol, Config: item.Config}
		if item.DialerProxyIndex != nil {
			detours[i] = *item.DialerProxyIndex
		}
	}
	return nodes, detours
}

func importedNodesEqual(existing, incoming []model.ProxyProfile, detours map[int]int) bool {
	if len(existing) != len(incoming) {
		return false
	}
	if len(detours) > 0 {
		incoming = slices.Clone(incoming)
		for i, target := range detours {
			incoming[i].Config.DetourRef = fmt.Sprintf("node:%d", existing[target].ID)
		}
	}
	return profilesContentEqual(existing, incoming)
}
