//go:build windows

package winbridge

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
	"unsafe"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"golang.org/x/sys/windows"
)

// Exact WinDivert 2.2 ABI constants from official windivert.h
const (
	winDivertLayerNetwork = 0

	winDivertShutdownBoth = 3

	winDivertParamQueueLength = 0
	winDivertParamQueueTime   = 1
	winDivertParamQueueSize   = 2

	addrFlagSniffed     uint32 = 1 << 16
	addrFlagOutbound    uint32 = 1 << 17
	addrFlagLoopback    uint32 = 1 << 18
	addrFlagImpostor    uint32 = 1 << 19
	addrFlagIPv6        uint32 = 1 << 20
	addrFlagIPChecksum  uint32 = 1 << 21
	addrFlagTCPChecksum uint32 = 1 << 22
	addrFlagUDPChecksum uint32 = 1 << 23

	afInet  = 2
	afInet6 = 23

	tcpTableOwnerPIDAll = 5
	udpTableOwnerPID    = 1

	reinjectErrFlushInterval  = 15 * time.Second
	defaultStopWaitTimeout    = 3 * time.Second
	failedShutdownWaitTimeout = 250 * time.Millisecond
	maxUDPQueuedPerKey        = 16
	maxUDPInflightCreates     = 128
)

// winDivertFilter captures outbound non-loopback TCP & UDP (IPv4 + IPv6) while bypassing
// critical OS network-bringup and link-local control traffic directly in the kernel filter:
//   - IPv4 DHCPv4 UDP port pairs (68->67 client, 67->68 server)
//   - IPv6 DHCPv6 UDP port pairs (546->547 client, 547->546 server)
//   - IPv4 multicast (224.0.0.0/4) and limited broadcast (255.255.255.255)
//   - IPv6 multicast (ff00::/8)
const winDivertFilter = "outbound and !loopback and (tcp or udp) and (ip or ipv6)" +
	" and (!ip or !udp or ((udp.SrcPort != 68 or udp.DstPort != 67) and (udp.SrcPort != 67 or udp.DstPort != 68)))" +
	" and (!ipv6 or !udp or ((udp.SrcPort != 546 or udp.DstPort != 547) and (udp.SrcPort != 547 or udp.DstPort != 546)))" +
	" and (!ip or ((ip.DstAddr < 224.0.0.0 or ip.DstAddr > 239.255.255.255) and ip.DstAddr != 255.255.255.255))" +
	" and (!ipv6 or ipv6.DstAddr < ff00::)"

// WinDivertAddress mirrors WINDIVERT_ADDRESS (80 bytes exact on amd64/arm64).
type WinDivertAddress struct {
	Timestamp int64
	Flags     uint32
	Reserved2 uint32
	Data      [64]byte
}

func (a *WinDivertAddress) ifIdx() uint32 {
	return binary.LittleEndian.Uint32(a.Data[0:4])
}

// The reflected socket retains the client's local address. Different
// interfaces may reuse a source port for the same remote peer.
type natKey struct {
	localIP    netip.Addr
	remoteIP   netip.Addr
	clientPort uint16
}

type tcpNatEntry struct {
	origDstPort uint16
	initialSeq  uint32
	pid         uint32
	execPath    string
	accepted    atomic.Bool
	lastSeen    atomic.Int64
	activeConns atomic.Int32
}

// A source port can outlive its owner and serve several remote peers.
// Include the socket identity in both the dial queue and the live session.
type udpKey struct {
	src, dst netip.AddrPort
	pid      uint32
	endpoint uint64
	fallback uint64
}

type udpSession struct {
	key        udpKey
	origIfIdx  uint32
	origSubIdx uint32
	isV6       bool
	conn       net.PacketConn
	cancel     context.CancelFunc
	lastActive atomic.Int64

	closeOnce sync.Once
	writeMu   sync.Mutex
	writeQ    [][]byte
	writing   bool
}

type udpPendingCreate struct {
	queued [][]byte
	cancel context.CancelFunc
}

type pidCacheItem struct {
	execPath string
	expireAt int64
}

type divertOps struct {
	recvBatch     func(syscall.Handle, []byte, []WinDivertAddress) (uint32, uint32, error)
	sendBatch     func(syscall.Handle, []byte, []WinDivertAddress) (uint32, error)
	openEvents    func() (syscall.Handle, error)
	lookupOwner   func(flowKey) uint32
	open          func(filterBytes []byte) (syscall.Handle, error)
	recv          func(h syscall.Handle, pkt []byte, addr *WinDivertAddress) (uint32, error)
	send          func(h syscall.Handle, pkt []byte, addr *WinDivertAddress) (uint32, error)
	shutdown      func(h syscall.Handle, how uint32) error
	close         func(h syscall.Handle) error
	setParam      func(h syscall.Handle, param uint32, val uint64) error
	calcChecksums func(pkt []byte, addr *WinDivertAddress) bool
}

type bridgeSession struct {
	bridge    *Bridge
	gen       uint64
	cfg       Config
	matcher   atomic.Pointer[processMatcher]
	relayPort uint16
	tcpLn     net.Listener
	ctx       context.Context
	cancel    context.CancelFunc
	// Only receive calls borrow the raw network handle. Senders use
	// handleMu, so a stalled outbound dial cannot pin the driver.
	networkWG        sync.WaitGroup
	relayWG          sync.WaitGroup
	done             chan struct{}
	shutdownFailedCh chan struct{}
	standbyOnly      bool
	rawHandle        syscall.Handle // immutable handle value for lock-free WinDivertShutdown

	shuttingDown       atomic.Bool
	shutdownOnce       sync.Once
	shutdownFailedOnce sync.Once
	closeOnce          sync.Once
	fatalOnce          sync.Once

	eventHandle  syscall.Handle
	eventDone    chan struct{}
	owners       ownerCache
	now          atomic.Int64
	handleMu     sync.RWMutex
	handle       syscall.Handle
	handleClosed bool

	closeErrMu  sync.Mutex
	shutdownErr error
	closeErr    error

	natMu            sync.RWMutex
	tcpNat           map[natKey]*tcpNatEntry
	udpMu            sync.Mutex
	udpSesses        map[udpKey]*udpSession
	udpInflight      map[udpKey]*udpPendingCreate
	sendFailStreak   atomic.Int32
	udpQueueDrops    atomic.Int64
	udpInflightDrops atomic.Int64

	errLogMu     sync.Mutex
	errCounts    map[string]int64
	errLastFlush time.Time
}

// Bridge serializes native generations. Lock order is lifecycleMu then stateMu.
type Bridge struct {
	lifecycleMu           sync.Mutex // serializes Start/Stop so prior handle Close completes before new Open
	stateMu               sync.Mutex // guards session, gen, closingDone, unconfirmedReleaseErr
	session               *bridgeSession
	gen                   uint64
	closingDone           <-chan struct{}
	unconfirmedReleaseErr error
	stopWaitTimeout       time.Duration // zero => defaultStopWaitTimeout

	eventsBusy atomic.Bool // At most one active or draining metadata listener.
	selfPID    uint32
	ops        *divertOps

	dll               *syscall.LazyDLL
	procOpen          *syscall.LazyProc
	procRecv          *syscall.LazyProc
	procSend          *syscall.LazyProc
	procShutdown      *syscall.LazyProc
	procClose         *syscall.LazyProc
	procSetParam      *syscall.LazyProc
	procCalcChecksums *syscall.LazyProc

	pidMu    sync.RWMutex
	pidCache map[uint32]pidCacheItem
}

var (
	iphlpapiDLL         = syscall.NewLazyDLL("iphlpapi.dll")
	procGetExtTcpTable  = iphlpapiDLL.NewProc("GetExtendedTcpTable")
	procGetExtUdpTable  = iphlpapiDLL.NewProc("GetExtendedUdpTable")
	firewallRuleEnsured sync.Once
)

// New leaves all driver handles unopened until a rule requires interception.
func New() *Bridge {
	return &Bridge{
		selfPID:  uint32(os.Getpid()),
		pidCache: make(map[uint32]pidCacheItem),
	}
}

// Available reports whether official signed WinDivert.dll + WinDivert64.sys are present beside hacbox-core.exe.
func Available(coreExecPath string) bool {
	dllPath, sysPath := resolveWinDivertPaths(coreExecPath)
	if dllPath == "" || sysPath == "" {
		return false
	}
	if _, err := os.Stat(dllPath); err != nil {
		return false
	}
	if _, err := os.Stat(sysPath); err != nil {
		return false
	}
	return true
}

func resolveWinDivertPaths(coreExecPath string) (string, string) {
	if coreExecPath == "" {
		if exe, err := os.Executable(); err == nil {
			coreExecPath = exe
		}
	}
	dir := filepath.Dir(coreExecPath)
	candidates := []string{
		dir,
		filepath.Join(dir, "..", "windivert"),
	}
	for _, d := range candidates {
		dll := filepath.Join(d, "WinDivert.dll")
		sys := filepath.Join(d, "WinDivert64.sys")
		if _, err1 := os.Stat(dll); err1 == nil {
			if _, err2 := os.Stat(sys); err2 == nil {
				return dll, sys
			}
		}
	}
	return "", ""
}

// IsActive excludes standby and sessions already draining.
func (b *Bridge) IsActive() bool {
	b.stateMu.Lock()
	s := b.session
	b.stateMu.Unlock()
	return s != nil && !s.standbyOnly && !s.shuttingDown.Load()
}

// IsStandby reports an empty allowlist without an open driver handle.
func (b *Bridge) IsStandby() bool {
	b.stateMu.Lock()
	s := b.session
	b.stateMu.Unlock()
	return s != nil && s.standbyOnly && !s.shuttingDown.Load()
}

func (b *Bridge) effectiveStopWaitTimeout() time.Duration {
	if b.stopWaitTimeout > 0 {
		return b.stopWaitTimeout
	}
	return defaultStopWaitTimeout
}

func (b *Bridge) loadDLL(coreExecPath string) error {
	if b.ops != nil {
		return nil
	}
	if b.dll == nil {
		dllPath, _ := resolveWinDivertPaths(coreExecPath)
		if dllPath == "" {
			return errors.New("WinDivert.dll / WinDivert64.sys not found alongside hacbox-core.exe")
		}
		dll := syscall.NewLazyDLL(dllPath)
		if err := dll.Load(); err != nil {
			return fmt.Errorf("load WinDivert.dll: %w", err)
		}
		b.dll = dll
		b.procOpen = dll.NewProc("WinDivertOpen")
		b.procRecv = dll.NewProc("WinDivertRecv")
		b.procSend = dll.NewProc("WinDivertSend")
		b.procShutdown = dll.NewProc("WinDivertShutdown")
		b.procClose = dll.NewProc("WinDivertClose")
		b.procSetParam = dll.NewProc("WinDivertSetParam")
		b.procCalcChecksums = dll.NewProc("WinDivertHelperCalcChecksums")
	}
	b.ops = &divertOps{
		openEvents: b.openEvents,
		open: func(filterBytes []byte) (syscall.Handle, error) {
			h, _, openErr := b.procOpen.Call(
				uintptr(unsafe.Pointer(&filterBytes[0])),
				uintptr(winDivertLayerNetwork),
				uintptr(0),
				uintptr(0),
			)
			runtime.KeepAlive(filterBytes)
			handle := syscall.Handle(h)
			if handle == syscall.InvalidHandle || handle == 0 {
				return 0, openErr
			}
			return handle, nil
		},
		recv: func(h syscall.Handle, pkt []byte, addr *WinDivertAddress) (uint32, error) {
			var recvLen uint32
			ret, _, callErr := b.procRecv.Call(
				uintptr(h),
				uintptr(unsafe.Pointer(unsafe.SliceData(pkt))),
				uintptr(len(pkt)),
				uintptr(unsafe.Pointer(&recvLen)),
				uintptr(unsafe.Pointer(addr)),
			)
			if ret == 0 {
				return 0, callErr
			}
			return recvLen, nil
		},
		send: func(h syscall.Handle, pkt []byte, addr *WinDivertAddress) (uint32, error) {
			var sent uint32
			ret, _, callErr := b.procSend.Call(
				uintptr(h),
				uintptr(unsafe.Pointer(&pkt[0])),
				uintptr(len(pkt)),
				uintptr(unsafe.Pointer(&sent)),
				uintptr(unsafe.Pointer(addr)),
			)
			if ret == 0 {
				return 0, callErr
			}
			return sent, nil
		},
		shutdown: func(h syscall.Handle, how uint32) error {
			ret, _, callErr := b.procShutdown.Call(uintptr(h), uintptr(how))
			if ret == 0 {
				return callErr
			}
			return nil
		},
		close: func(h syscall.Handle) error {
			ret, _, callErr := b.procClose.Call(uintptr(h))
			if ret == 0 {
				return callErr
			}
			return nil
		},
		setParam: func(h syscall.Handle, param uint32, val uint64) error {
			ret, _, callErr := b.procSetParam.Call(uintptr(h), uintptr(param), uintptr(val))
			if ret == 0 {
				return callErr
			}
			return nil
		},
		calcChecksums: func(pkt []byte, addr *WinDivertAddress) bool {
			ok, _, _ := b.procCalcChecksums.Call(
				uintptr(unsafe.Pointer(&pkt[0])),
				uintptr(len(pkt)),
				uintptr(unsafe.Pointer(addr)),
				0,
			)
			return ok != 0
		},
	}
	b.bindBatch()
	return nil
}

// isRecoverableWinDivertSCMError matches transient Windows Service Control Manager errors
// WinDivert 2.2 hits after rapid driver unload / HacBoxCoreService reinstall:
//   - 1058 ERROR_SERVICE_DISABLED (stale delete-pending / unloading driver state)
//   - 1072 ERROR_SERVICE_MARKED_FOR_DELETE (previous driver instance still finalizing teardown)
//   - 1061 ERROR_SERVICE_CANNOT_ACCEPT_CTRL (driver mid-stop transition)
func isRecoverableWinDivertSCMError(err error) bool {
	if err == nil {
		return false
	}
	var errno syscall.Errno
	if errors.As(err, &errno) {
		switch errno {
		case windows.ERROR_SERVICE_DISABLED,
			windows.ERROR_SERVICE_MARKED_FOR_DELETE,
			windows.ERROR_SERVICE_CANNOT_ACCEPT_CTRL:
			return true
		}
	}
	msg := strings.ToLower(err.Error())
	return strings.Contains(msg, "because it is disabled") ||
		strings.Contains(msg, "marked for deletion") ||
		strings.Contains(msg, "cannot accept control messages")
}

// healWinDivertServiceState flushes a stale WinDivert driver SCM entry left behind by
// a prior unload. Querying its status via SCM (and re-enabling if accidentally disabled)
// without leaving any handle open lets Windows finalize delete-pending cleanup immediately.
func healWinDivertServiceState(logFunc func(int, string)) {
	healedViaAPI := false
	scm, err := windows.OpenSCManager(nil, nil, windows.SC_MANAGER_ALL_ACCESS)
	if err != nil {
		scm, err = windows.OpenSCManager(nil, nil, windows.SC_MANAGER_CONNECT)
	}
	if err == nil && scm != 0 {
		svcName, _ := windows.UTF16PtrFromString("WinDivert")
		svc, sErr := windows.OpenService(
			scm,
			svcName,
			windows.SERVICE_QUERY_STATUS|windows.SERVICE_QUERY_CONFIG|windows.SERVICE_CHANGE_CONFIG|windows.SERVICE_STOP,
		)
		if sErr != nil {
			svc, sErr = windows.OpenService(scm, svcName, windows.SERVICE_QUERY_STATUS)
		}
		if sErr == nil && svc != 0 {
			healedViaAPI = true
			var status windows.SERVICE_STATUS
			if qErr := windows.QueryServiceStatus(svc, &status); qErr == nil && status.CurrentState == windows.SERVICE_STOPPED {
				var needed uint32
				_ = windows.QueryServiceConfig(svc, nil, 0, &needed)
				if needed > 0 {
					buf := make([]byte, needed)
					cfg := (*windows.QUERY_SERVICE_CONFIG)(unsafe.Pointer(&buf[0]))
					if cErr := windows.QueryServiceConfig(svc, cfg, needed, &needed); cErr == nil && cfg.StartType == windows.SERVICE_DISABLED {
						if chErr := windows.ChangeServiceConfig(
							svc,
							windows.SERVICE_NO_CHANGE,
							windows.SERVICE_DEMAND_START,
							windows.SERVICE_NO_CHANGE,
							nil, nil, nil, nil, nil, nil, nil,
						); chErr == nil && logFunc != nil {
							logFunc(4, "[winbridge] re-enabled disabled WinDivert driver service to demand-start")
						}
					}
				}
			}
			_ = windows.CloseServiceHandle(svc)
		}
		_ = windows.CloseServiceHandle(scm)
	}

	if !healedViaAPI {
		cmd := exec.Command("sc.exe", "query", "WinDivert")
		cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
		_ = cmd.Run()
	}
}

func (b *Bridge) openWinDivertWithRetry(filterBytes []byte, logFunc func(int, string)) (syscall.Handle, error) {
	backoffs := []time.Duration{300 * time.Millisecond, 500 * time.Millisecond, 800 * time.Millisecond, 1200 * time.Millisecond}
	var lastErr error

	for attempt := 0; attempt <= len(backoffs); attempt++ {
		handle, openErr := b.ops.open(filterBytes)
		if openErr == nil && handle != syscall.InvalidHandle && handle != 0 {
			if attempt > 0 && logFunc != nil {
				logFunc(4, fmt.Sprintf("[winbridge] WinDivertOpen recovered automatically after %d retry attempt(s)", attempt))
			}
			return handle, nil
		}
		lastErr = openErr
		if !isRecoverableWinDivertSCMError(openErr) || attempt == len(backoffs) {
			break
		}
		if logFunc != nil {
			logFunc(3, fmt.Sprintf("[winbridge] WinDivertOpen hit transient Windows SCM state (%v); flushing WinDivert service and retrying (%d/%d)...", openErr, attempt+1, len(backoffs)))
		}
		healWinDivertServiceState(logFunc)
		time.Sleep(backoffs[attempt])
	}

	if isRecoverableWinDivertSCMError(lastErr) {
		return 0, fmt.Errorf("WinDivertOpen failed (WinDivert driver SCM state busy/disabled; retry Connect or restart HacBoxCoreService): %v", lastErr)
	}
	return 0, fmt.Errorf("WinDivertOpen failed (requires Administrator / HacBoxCoreService): %v", lastErr)
}

func isReleaseUnconfirmed(shutdownErr, closeErr error) bool {
	if closeErr == nil {
		return false
	}
	if shutdownErr == nil && errors.Is(closeErr, syscall.Errno(6)) {
		// ERROR_INVALID_HANDLE after a clean WinDivertShutdown indicates the handle is already closed.
		return false
	}
	return true
}

func (b *Bridge) waitForDone(done <-chan struct{}, timeout time.Duration) bool {
	if done == nil {
		return true
	}
	select {
	case <-done:
		return true
	default:
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case <-done:
		return true
	case <-timer.C:
		return false
	}
}

func (b *Bridge) waitForSessionDone(s *bridgeSession, timeout time.Duration) bool {
	if s == nil || s.done == nil {
		return true
	}
	select {
	case <-s.done:
		return true
	default:
	}
	start := time.Now()
	timer := time.NewTimer(timeout)
	defer timer.Stop()

	failCh := s.shutdownFailedCh
	if failCh == nil || timeout <= failedShutdownWaitTimeout {
		select {
		case <-s.done:
			return true
		case <-timer.C:
			return false
		}
	}

	select {
	case <-s.done:
		return true
	case <-timer.C:
		return false
	case <-failCh:
		// Shutdown failed: tighten remaining wait to failedShutdownWaitTimeout so Stop() returns promptly.
		remaining := timeout - time.Since(start)
		if remaining <= 0 {
			select {
			case <-s.done:
				return true
			default:
				return false
			}
		}
		if remaining > failedShutdownWaitTimeout {
			remaining = failedShutdownWaitTimeout
		}
		return b.waitForDone(s.done, remaining)
	}
}

func (b *Bridge) stopActiveLocked() error {
	timeout := b.effectiveStopWaitTimeout()
	for {
		b.stateMu.Lock()
		s := b.session
		b.session = nil
		done := b.closingDone
		if s != nil {
			done = s.done
			b.closingDone = done
		}
		b.stateMu.Unlock()

		if s != nil {
			// Mark stopping without blocking and run WinDivertShutdown + Wait + Close on the
			// single-owner finalizer goroutine so stopWaitTimeout bounds shutdown itself too.
			s.markStopping()
			s.startFinalizer()
			if !b.waitForSessionDone(s, timeout) {
				err := fmt.Errorf("winbridge session #%d stop timed out after %v (shutdownErr=%v); previous handle still pinned until finalizer exits", s.gen, timeout, s.getShutdownErr())
				if s.cfg.LogFunc != nil {
					s.cfg.LogFunc(2, "[winbridge] "+err.Error())
				}
				return err
			}
			b.stateMu.Lock()
			if b.closingDone == done {
				b.closingDone = nil
			}
			b.stateMu.Unlock()
			if closeErr := s.getCloseErr(); closeErr != nil {
				return closeErr
			}
			continue
		}
		if done != nil {
			if !b.waitForDone(done, timeout) {
				return fmt.Errorf("previous WinDivert session has not finished closing after %v", timeout)
			}
			b.stateMu.Lock()
			if b.closingDone == done {
				b.closingDone = nil
			}
			b.stateMu.Unlock()
			continue
		}
		return nil
	}
}

// Start waits for the previous generation before opening any new handle.
func (b *Bridge) Start(cfg Config) error {
	b.lifecycleMu.Lock()
	defer b.lifecycleMu.Unlock()

	if stopErr := b.stopActiveLocked(); stopErr != nil {
		b.stateMu.Lock()
		stillPinned := b.closingDone != nil
		unconfirmed := b.unconfirmedReleaseErr
		b.stateMu.Unlock()
		if stillPinned {
			return fmt.Errorf("cannot start WinDivert bridge while previous handle is still closing: %w", stopErr)
		}
		if unconfirmed != nil {
			return fmt.Errorf("cannot start WinDivert bridge after unconfirmed handle release: %w", unconfirmed)
		}
		if cfg.LogFunc != nil {
			cfg.LogFunc(3, fmt.Sprintf("[winbridge] prior WinDivert session reported close error before restart: %v", stopErr))
		}
	}
	b.stateMu.Lock()
	stillPinned := b.closingDone != nil
	unconfirmed := b.unconfirmedReleaseErr
	b.stateMu.Unlock()
	if stillPinned {
		return errors.New("cannot start WinDivert bridge while previous handle is still closing")
	}
	if unconfirmed != nil {
		return fmt.Errorf("cannot start WinDivert bridge after unconfirmed handle release: %w", unconfirmed)
	}

	matcher := newProcessMatcher(cfg.BypassMode, cfg.Entries)
	b.stateMu.Lock()
	b.gen++
	gen := b.gen
	b.stateMu.Unlock()

	// In allowlist mode with zero apps selected, keep bridge in explicit STANDBY instead of opening driver for nothing
	if !cfg.BypassMode && matcher.isEmpty() {
		ctx, cancel := context.WithCancel(context.Background())
		sess := &bridgeSession{
			bridge:           b,
			gen:              gen,
			cfg:              cfg,
			ctx:              ctx,
			cancel:           cancel,
			done:             make(chan struct{}),
			shutdownFailedCh: make(chan struct{}),
			standbyOnly:      true,
			handleClosed:     true,
			tcpNat:           make(map[natKey]*tcpNatEntry),
			udpSesses:        make(map[udpKey]*udpSession),
			udpInflight:      make(map[udpKey]*udpPendingCreate),
			errCounts:        make(map[string]int64),
		}
		sess.matcher.Store(matcher)
		b.stateMu.Lock()
		b.session = sess
		b.stateMu.Unlock()
		if cfg.LogFunc != nil {
			cfg.LogFunc(4, fmt.Sprintf("[winbridge] session #%d no apps selected yet; transparent bridge standing by", gen))
		}
		return nil
	}

	if err := b.loadDLL(cfg.CoreExecPath); err != nil {
		return err
	}
	if b.dll != nil {
		ensureInboundFirewallRule(cfg.CoreExecPath)
	}

	listen := ":0"
	if b.dll == nil {
		listen = "127.0.0.1:0"
	}
	ln, err := net.Listen("tcp", listen)
	if err != nil {
		return fmt.Errorf("winbridge listen tcp relay: %w", err)
	}
	relayPort := uint16(ln.Addr().(*net.TCPAddr).Port)

	// Open WinDivert at Network layer capturing outbound non-loopback TCP & UDP (IPv4 + IPv6)
	// while excluding family-scoped DHCPv4/v6, IPv4 multicast/limited broadcast, and IPv6 multicast in-kernel.
	filterBytes := append([]byte(winDivertFilter), 0)
	handle, openErr := b.openWinDivertWithRetry(filterBytes, cfg.LogFunc)
	runtime.KeepAlive(filterBytes)
	if openErr != nil {
		_ = ln.Close()
		return openErr
	}

	// At 1 Gbit/s, 16 MiB covers ~130 ms. Raise only the descriptor
	// limit for small packets, keeping the nonpaged byte budget fixed.
	if b.ops.setParam != nil {
		for param, value := range [...]uint64{
			winDivertParamQueueLength: 16384,
			winDivertParamQueueTime:   4000,
			winDivertParamQueueSize:   16 << 20,
		} {
			if err := b.ops.setParam(handle, uint32(param), value); err != nil {
				cfg.warn(fmt.Errorf("queue parameter %d: %w", param, err))
			}
		}
	}

	ctx, cancel := context.WithCancel(context.Background())
	sess := &bridgeSession{
		bridge:           b,
		gen:              gen,
		cfg:              cfg,
		relayPort:        relayPort,
		tcpLn:            ln,
		ctx:              ctx,
		cancel:           cancel,
		done:             make(chan struct{}),
		shutdownFailedCh: make(chan struct{}),
		rawHandle:        handle,
		handle:           handle,
		tcpNat:           make(map[natKey]*tcpNatEntry),
		udpSesses:        make(map[udpKey]*udpSession),
		udpInflight:      make(map[udpKey]*udpPendingCreate),
		errCounts:        make(map[string]int64),
		errLastFlush:     time.Now(),
	}
	sess.matcher.Store(matcher)

	b.stateMu.Lock()
	b.session = sess
	b.stateMu.Unlock()

	sess.now.Store(time.Now().Unix())
	if b.ops.openEvents != nil && b.eventsBusy.CompareAndSwap(false, true) {
		h, err := b.ops.openEvents()
		if err != nil {
			b.eventsBusy.Store(false)
			cfg.warn(fmt.Errorf("socket events unavailable, using IP Helper: %w", err))
		} else {
			sess.eventHandle = h
			sess.eventDone = make(chan struct{})
			go sess.eventLoop()
		}
	}
	sess.networkWG.Add(1)
	sess.relayWG.Go(sess.acceptLoop)
	sess.relayWG.Go(sess.cleanupLoop)
	go sess.packetLoop(handle)

	if cfg.LogFunc != nil {
		mode := "allowlist"
		if cfg.BypassMode {
			mode = "bypass"
		}
		cfg.LogFunc(4, fmt.Sprintf("[winbridge] session #%d WinDivert active (mode=%s, rules=%d, relay=:%d -> socks=:%d)", gen, mode, len(cfg.Entries), relayPort, cfg.MixedPort))
	}
	return nil
}

// UpdateMatcher atomically hot-swaps the active session's process matcher without
// tearing down WinDivert handles or interrupting established connections.
// Returns false when no live non-standby session is running or when allowlist entries become empty
// (signalling the caller to fall back to a full lifecycle transition if needed).
func (b *Bridge) UpdateMatcher(bypassMode bool, entries []model.PerAppEntry) bool {
	b.stateMu.Lock()
	s := b.session
	b.stateMu.Unlock()
	if s == nil || s.shuttingDown.Load() || s.standbyOnly {
		return false
	}
	next := newProcessMatcher(bypassMode, entries)
	if !bypassMode && next.isEmpty() {
		return false
	}
	s.matcher.Store(next)
	return true
}

// Stop bounds the caller wait. A slow finalizer still pins the generation.
func (b *Bridge) Stop() {
	b.lifecycleMu.Lock()
	defer b.lifecycleMu.Unlock()
	_ = b.stopActiveLocked()
}

func (b *Bridge) teardownFatalSession(s *bridgeSession, reason string) {
	b.stateMu.Lock()
	wasCurrent := b.session == s
	if wasCurrent {
		b.session = nil
		b.closingDone = s.done
	}
	b.stateMu.Unlock()

	// Start single-owner background finalizer so handle close runs unconditionally even if
	// this session was already superseded or auto-recovery is throttled/exhausted.
	s.markStopping()
	s.startFinalizer()
	finished := b.waitForSessionDone(s, b.effectiveStopWaitTimeout())
	if finished {
		b.stateMu.Lock()
		if b.closingDone == s.done {
			b.closingDone = nil
		}
		b.stateMu.Unlock()
	} else if s.cfg.LogFunc != nil {
		s.cfg.LogFunc(2, fmt.Sprintf("[winbridge] session #%d fatal teardown timed out waiting for finalizer exit (shutdownErr=%v); keeping handle pinned", s.gen, s.getShutdownErr()))
	}

	if wasCurrent {
		s.cfg.reportFailure(reason)
	}
}

func (s *bridgeSession) getShutdownErr() error {
	s.closeErrMu.Lock()
	defer s.closeErrMu.Unlock()
	return s.shutdownErr
}

func (s *bridgeSession) getCloseErr() error {
	s.closeErrMu.Lock()
	defer s.closeErrMu.Unlock()
	return s.closeErr
}

func (s *bridgeSession) markStopping() {
	s.shuttingDown.Store(true)
	if s.cancel != nil {
		s.cancel()
	}
}

func (s *bridgeSession) beginShutdown() {
	s.shutdownOnce.Do(func() {
		s.markStopping()
		if s.tcpLn != nil {
			_ = s.tcpLn.Close()
		}
		// Use immutable rawHandle without acquiring handleMu so a blocked WinDivertSend
		// cannot prevent WinDivertShutdown from unblocking kernel I/O.
		h := s.rawHandle
		if !s.standbyOnly && h != 0 && h != syscall.InvalidHandle && s.bridge.ops != nil && s.bridge.ops.shutdown != nil {
			var shutErr error
			for attempt := 0; attempt < 2; attempt++ {
				shutErr = s.bridge.ops.shutdown(h, winDivertShutdownBoth)
				if shutErr == nil {
					break
				}
			}
			if shutErr != nil {
				// Do not close a handle underneath a blocked sender or receiver.
				if s.bridge.dll != nil {
					s.cfg.warn(windows.CancelIoEx(windows.Handle(h), nil))
				}
				s.closeErrMu.Lock()
				s.shutdownErr = shutErr
				s.closeErrMu.Unlock()
				if s.shutdownFailedCh != nil {
					s.shutdownFailedOnce.Do(func() { close(s.shutdownFailedCh) })
				}
				if s.cfg.LogFunc != nil {
					s.cfg.LogFunc(3, fmt.Sprintf("[winbridge] session #%d WinDivertShutdown failed: %v", s.gen, shutErr))
				}
			}
		}

		// Socket teardown belongs to this generation even if an outbound
		// implementation takes longer than the driver to finish closing.
		s.relayWG.Go(s.closeDatagrams)
	})
}

func (s *bridgeSession) startFinalizer() {
	s.closeOnce.Do(func() {
		go func() {
			defer close(s.done)
			s.beginShutdown()
			s.networkWG.Wait()
			s.flushReinjectErrs(true)

			var (
				attemptedClose bool
				closeErr       error
			)
			s.handleMu.Lock()
			if !s.handleClosed && s.handle != 0 && s.handle != syscall.InvalidHandle {
				h := s.handle
				s.handle = 0
				s.handleClosed = true
				attemptedClose = true
				if s.bridge.ops != nil && s.bridge.ops.close != nil {
					closeErr = s.bridge.ops.close(h)
				}
			} else {
				s.handle = 0
				s.handleClosed = true
			}
			s.handleMu.Unlock()
			if s.eventHandle != 0 {
				s.stopEvents()
			}
			s.natMu.Lock()
			s.tcpNat = make(map[natKey]*tcpNatEntry)
			s.natMu.Unlock()

			s.closeErrMu.Lock()
			s.closeErr = closeErr
			s.closeErrMu.Unlock()

			if attemptedClose && s.bridge != nil && isReleaseUnconfirmed(s.getShutdownErr(), closeErr) {
				s.bridge.stateMu.Lock()
				s.bridge.unconfirmedReleaseErr = fmt.Errorf("session #%d WinDivert handle release unconfirmed (shutdownErr=%v, closeErr=%w)", s.gen, s.getShutdownErr(), closeErr)
				s.bridge.stateMu.Unlock()
			}

			if s.cfg.LogFunc != nil {
				if attemptedClose {
					if closeErr != nil {
						s.cfg.LogFunc(2, fmt.Sprintf("[winbridge] session #%d WinDivertClose failed: %v", s.gen, closeErr))
					} else {
						s.cfg.LogFunc(4, fmt.Sprintf("[winbridge] session #%d WinDivert handle closed", s.gen))
					}
				} else if s.standbyOnly {
					s.cfg.LogFunc(4, fmt.Sprintf("[winbridge] session #%d standby stopped", s.gen))
				}
			}
		}()
	})
}

func (s *bridgeSession) triggerFatal(reason string) {
	s.fatalOnce.Do(func() {
		// Mark stopping immediately without blocking caller (e.g. packetLoop); the finalizer
		// goroutine owns WinDivertShutdown + Wait + WinDivertClose.
		s.markStopping()
		if s.cfg.LogFunc != nil {
			s.cfg.LogFunc(2, fmt.Sprintf("[winbridge] session #%d fatal driver state detected: %s", s.gen, reason))
		}
		go s.bridge.teardownFatalSession(s, reason)
	})
}

func classifyReinjectErr(err error) string {
	var errno syscall.Errno
	if errors.As(err, &errno) {
		switch errno {
		case syscall.Errno(1231):
			return "errno=1231(NETWORK_UNREACHABLE)"
		case syscall.Errno(1232):
			return "errno=1232(HOST_UNREACHABLE)"
		case syscall.Errno(1256):
			return "errno=1256(HOST_DOWN)"
		default:
			return fmt.Sprintf("errno=%d", uint32(errno))
		}
	}
	if err == nil {
		return "unknown"
	}
	return err.Error()
}

func (s *bridgeSession) recordReinjectErr(err error) {
	key := classifyReinjectErr(err)
	now := time.Now()
	s.errLogMu.Lock()
	if s.errCounts == nil {
		s.errCounts = make(map[string]int64)
	}
	if len(s.errCounts) >= 64 && s.errCounts[key] == 0 {
		key = "other"
	}
	s.errCounts[key]++
	shouldFlush := s.errLastFlush.IsZero() || now.Sub(s.errLastFlush) >= reinjectErrFlushInterval
	s.errLogMu.Unlock()
	if shouldFlush {
		s.flushReinjectErrs(false)
	}
}

func (s *bridgeSession) flushReinjectErrs(force bool) {
	now := time.Now()
	s.errLogMu.Lock()
	hasReinject := len(s.errCounts) > 0
	due := force || s.errLastFlush.IsZero() || now.Sub(s.errLastFlush) >= reinjectErrFlushInterval
	if !due {
		s.errLogMu.Unlock()
		return
	}
	var parts []string
	var total int64
	if hasReinject {
		parts = make([]string, 0, len(s.errCounts))
		for k, v := range s.errCounts {
			total += v
			parts = append(parts, fmt.Sprintf("%s=%d", k, v))
		}
		s.errCounts = make(map[string]int64)
	}
	qDrops := s.udpQueueDrops.Swap(0)
	iDrops := s.udpInflightDrops.Swap(0)
	if !hasReinject && qDrops == 0 && iDrops == 0 {
		s.errLogMu.Unlock()
		return
	}
	s.errLastFlush = now
	s.errLogMu.Unlock()

	if total > 0 && s.cfg.LogFunc != nil {
		// Sort keys for deterministic diagnostic output.
		sortStrings(parts)
		s.cfg.LogFunc(3, fmt.Sprintf("[winbridge] session #%d forwarding failures (total=%d): %s", s.gen, total, strings.Join(parts, ", ")))
	}
	if (qDrops > 0 || iDrops > 0) && s.cfg.LogFunc != nil {
		s.cfg.LogFunc(3, fmt.Sprintf("[winbridge] session #%d UDP burst drops: queueFull=%d inflightCap=%d", s.gen, qDrops, iDrops))
	}
}

func sortStrings(items []string) {
	for i := 1; i < len(items); i++ {
		for j := i; j > 0 && items[j] < items[j-1]; j-- {
			items[j], items[j-1] = items[j-1], items[j]
		}
	}
}

func isFatalWinDivertErr(err error) bool {
	var errno syscall.Errno
	if !errors.As(err, &errno) {
		return false
	}
	switch errno {
	case syscall.Errno(6), // ERROR_INVALID_HANDLE
		syscall.Errno(433),  // ERROR_NO_SUCH_DEVICE
		syscall.Errno(1200), // ERROR_BAD_DEVICE
		syscall.Errno(1617): // ERROR_DEVICE_REMOVED
		return true
	default:
		return false
	}
}

func isTransientRouteErr(err error) bool {
	var errno syscall.Errno
	if !errors.As(err, &errno) {
		return false
	}
	switch errno {
	case syscall.Errno(1231), // ERROR_NETWORK_UNREACHABLE
		syscall.Errno(1232), // ERROR_HOST_UNREACHABLE
		syscall.Errno(1256): // ERROR_HOST_DOWN
		return true
	default:
		return false
	}
}

func (s *bridgeSession) acceptLoop() {
	for {
		conn, err := s.tcpLn.Accept()
		if err != nil {
			if s.ctx.Err() != nil || s.shuttingDown.Load() {
				return
			}
			continue
		}
		s.relayWG.Go(func() { s.handleTCPConn(conn) })
	}
}

func (s *bridgeSession) handleTCPConn(clientConn net.Conn) {
	defer clientConn.Close()
	if s.ctx.Err() != nil || s.shuttingDown.Load() {
		return
	}
	ra, ok := clientConn.RemoteAddr().(*net.TCPAddr)
	if !ok {
		return
	}
	la, ok := clientConn.LocalAddr().(*net.TCPAddr)
	if !ok {
		return
	}
	remoteIP := ra.AddrPort().Addr().Unmap()
	key := natKey{localIP: la.AddrPort().Addr().Unmap(), remoteIP: remoteIP, clientPort: uint16(ra.Port)}

	s.natMu.RLock()
	entry := s.tcpNat[key]
	if entry != nil {
		entry.activeConns.Add(1)
		entry.accepted.Store(true)
	}
	s.natMu.RUnlock()
	if entry == nil {
		return
	}
	defer func() {
		entry.lastSeen.Store(s.now.Load())
		entry.activeConns.Add(-1)
	}()

	dst := netip.AddrPortFrom(remoteIP, entry.origDstPort)
	if s.cfg.RouteTCP != nil {
		tuneRelay(clientConn, false)
		stopClient := context.AfterFunc(s.ctx, func() { _ = clientConn.Close() })
		defer stopClient()
		host, peeked := peekClientDomain(clientConn, 500*time.Millisecond)
		src := netip.AddrPortFrom(la.AddrPort().Addr().Unmap(), uint16(ra.Port))
		if err := s.cfg.RouteTCP(s.ctx, clientConn, src, dst, host, peeked, entry.pid, entry.execPath); err != nil && s.ctx.Err() == nil {
			s.recordReinjectErr(errRelay)
		}
		return
	}

	if err := relayTCP(s.ctx, clientConn, dst, s.cfg.MixedPort); err != nil && s.ctx.Err() == nil {
		s.recordReinjectErr(errRelay)
	}
}

var errRelay = errors.New("TCP mixed relay")

func (s *bridgeSession) cleanupLoop() {
	ticker := time.NewTicker(time.Second)
	lastSweep := s.now.Load()
	defer ticker.Stop()
	for {
		select {
		case <-s.ctx.Done():
			return
		case tick := <-ticker.C:
			now := tick.Unix()
			s.now.Store(now)
			if now >= lastSweep && now-lastSweep < 10 {
				continue
			}
			lastSweep = now
			s.owners.expire(now)
			s.flushReinjectErrs(false)
			s.natMu.Lock()
			for k, e := range s.tcpNat {
				if e.activeConns.Load() <= 0 && now-e.lastSeen.Load() > 120 {
					delete(s.tcpNat, k)
				}
			}
			s.natMu.Unlock()

			var expired []*udpSession
			s.udpMu.Lock()
			for k, u := range s.udpSesses {
				if now-u.lastActive.Load() > udpIdleSeconds {
					expired = append(expired, u)
					delete(s.udpSesses, k)
				}
			}
			s.udpMu.Unlock()
			for _, u := range expired {
				u.close()
			}

			s.bridge.pidMu.Lock()
			for pid, item := range s.bridge.pidCache {
				if now > item.expireAt {
					delete(s.bridge.pidCache, pid)
				}
			}
			s.bridge.pidMu.Unlock()
		}
	}
}

func (b *Bridge) resolvePIDPath(pid uint32, now int64) string {
	b.pidMu.RLock()
	if item, ok := b.pidCache[pid]; ok && now < item.expireAt {
		b.pidMu.RUnlock()
		return item.execPath
	}
	b.pidMu.RUnlock()

	h, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION, false, pid)
	if err != nil {
		return ""
	}
	defer windows.CloseHandle(h)
	buf := make([]uint16, 1024)
	sz := uint32(len(buf))
	if err := windows.QueryFullProcessImageName(h, 0, &buf[0], &sz); err != nil {
		return ""
	}
	p := windows.UTF16ToString(buf[:sz])
	b.pidMu.Lock()
	if len(b.pidCache) >= maxPIDPaths {
		for victim := range b.pidCache {
			delete(b.pidCache, victim)
			break
		}
	}
	b.pidCache[pid] = pidCacheItem{execPath: p, expireAt: now + 5}
	b.pidMu.Unlock()
	return p
}

func ensureInboundFirewallRule(coreExecPath string) {
	firewallRuleEnsured.Do(func() {
		if coreExecPath == "" {
			if exe, err := os.Executable(); err == nil {
				coreExecPath = exe
			}
		}
		if coreExecPath == "" {
			return
		}
		// Ensure Windows Defender Firewall permits reflected inbound TCP packets to our local WinDivert relay socket
		_ = exec.Command("netsh", "advfirewall", "firewall", "delete", "rule", "name=HacBox WinDivert Relay").Run()
		cmd := exec.Command(
			"netsh", "advfirewall", "firewall", "add", "rule",
			"name=HacBox WinDivert Relay",
			"dir=in",
			"action=allow",
			"program="+coreExecPath,
			"enable=yes",
			"profile=any",
		)
		cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
		_ = cmd.Run()
	})
}
