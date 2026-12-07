package engine

import (
	"context"
	"fmt"
	"os"
	"runtime"
	"strings"
	"sync"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-shared/outboundgroup"
	coreruntime "github.com/hacrubin/hacbox/core-shared/runtime"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/include"
	"github.com/sagernet/sing-box/option"
	E "github.com/sagernet/sing/common/exceptions"
	singjson "github.com/sagernet/sing/common/json"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/filemanager"
	"github.com/sagernet/sing/service/pause"
)

type Engine struct {
	mu         sync.Mutex
	workingDir string
	tempDir    string
	box        *box.Box
	ctx        context.Context
	cancel     context.CancelFunc
	pauseMgr   pause.Manager
	tracker    *TrafficTracker
	logHub     *LogHub
	primaryTag string
}

func New(workingDir, tempDir string) *Engine {
	_ = os.MkdirAll(workingDir, 0o755)
	_ = os.MkdirAll(tempDir, 0o755)
	return &Engine{
		workingDir: workingDir,
		tempDir:    tempDir,
		logHub:     NewLogHub(),
	}
}

func Version() string {
	return fmt.Sprintf("sing-box %s (%s %s/%s)", C.Version, runtime.Version(), runtime.GOOS, runtime.GOARCH)
}

func SingBoxVersion() string {
	return C.Version
}

func (e *Engine) LogHub() *LogHub {
	return e.logHub
}

func (e *Engine) newBaseContext() context.Context {
	ctx := context.Background()
	wd := e.workingDir
	td := e.tempDir
	if wd == "" {
		wd = "."
	}
	if td == "" {
		td = os.TempDir()
	}
	ctx = filemanager.WithDefault(ctx, wd, td, os.Getuid(), os.Getgid())
	ctx = pause.WithDefaultManager(ctx)
	ctx = service.ContextWithPtr(ctx, urltest.NewHistoryStorage())
	return box.Context(
		ctx,
		include.InboundRegistry(),
		outboundgroup.NewOutboundRegistry(),
		include.EndpointRegistry(),
		include.DNSTransportRegistry(),
		include.ServiceRegistry(),
		include.CertificateProviderRegistry(),
	)
}

func parseSingBoxOptions(ctx context.Context, configJson string) (option.Options, error) {
	opts, err := singjson.UnmarshalExtendedContext[option.Options](ctx, []byte(configJson))
	if err != nil {
		return option.Options{}, E.Cause(err, "invalid sing-box config")
	}
	return opts, nil
}

func (e *Engine) CheckConfig(configJson string) error {
	ctx, cancel := context.WithCancel(e.newBaseContext())
	defer cancel()

	opts, err := parseSingBoxOptions(ctx, configJson)
	if err != nil {
		return err
	}
	instance, err := box.New(box.Options{
		Context: ctx,
		Options: opts,
	})
	if err != nil {
		return err
	}
	_ = instance.Close()
	return nil
}

func (e *Engine) Start(configJson string) error {
	e.mu.Lock()
	defer e.mu.Unlock()

	if e.box != nil {
		_ = e.stopLocked()
	}

	ctx, cancel := context.WithCancel(e.newBaseContext())
	opts, err := parseSingBoxOptions(ctx, configJson)
	if err != nil {
		cancel()
		return err
	}
	if opts.Log == nil {
		opts.Log = &option.LogOptions{}
	}
	opts.Log.DisableColor = true

	// Desktop runs without an Android PlatformInterface override so sing-box uses
	// native Windows/macOS TUN, DefaultInterfaceMonitor, and OS process searcher!
	instance, err := box.New(box.Options{
		Context:           ctx,
		Options:           opts,
		PlatformLogWriter: e.logHub,
	})
	if err != nil {
		cancel()
		return E.Cause(err, "create sing-box instance")
	}

	tracker := NewTrafficTracker()
	instance.Router().AppendTracker(tracker)

	if err := instance.Start(); err != nil {
		_ = instance.Close()
		cancel()
		return E.Cause(err, "start sing-box instance")
	}

	e.box = instance
	e.ctx = ctx
	e.cancel = cancel
	e.pauseMgr = service.FromContext[pause.Manager](ctx)
	e.tracker = tracker
	return nil
}

func (e *Engine) Stop() error {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.stopLocked()
}

func (e *Engine) stopLocked() error {
	var firstErr error
	if e.tracker != nil {
		e.tracker.CloseAll()
	}
	if e.box != nil {
		if err := e.box.Close(); err != nil {
			firstErr = err
		}
		e.box = nil
	}
	if e.cancel != nil {
		e.cancel()
		e.cancel = nil
	}
	e.ctx = nil
	e.pauseMgr = nil
	e.tracker = nil
	e.primaryTag = ""
	runtime.GC()
	return firstErr
}

func (e *Engine) IsRunning() bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.box != nil
}

func (e *Engine) SetPrimaryTag(tag string) {
	e.mu.Lock()
	e.primaryTag = tag
	e.mu.Unlock()
}

func (e *Engine) ApplySelections(selections map[string]string) {
	e.mu.Lock()
	inst := e.box
	e.mu.Unlock()
	coreruntime.ApplySelections(inst, selections)
}

func (e *Engine) SelectOutbound(groupTag, targetTag string) error {
	e.mu.Lock()
	inst := e.box
	e.mu.Unlock()
	return coreruntime.SelectOutbound(inst, groupTag, targetTag)
}

func (e *Engine) OutboundGroups() []model.OutboundGroupSnapshot {
	e.mu.Lock()
	inst := e.box
	ctx := e.ctx
	e.mu.Unlock()
	raw := coreruntime.SnapshotGroups(inst, ctx)
	out := make([]model.OutboundGroupSnapshot, len(raw))
	for i, s := range raw {
		out[i] = model.OutboundGroupSnapshot{
			Tag:        s.Tag,
			Type:       s.Type,
			Selected:   s.Selected,
			Resolved:   s.Resolved,
			Chain:      s.Chain,
			DelayMs:    s.DelayMs,
			Selectable: s.Selectable,
			All:        s.All,
			Delays:     s.Delays,
		}
	}
	return out
}

func (e *Engine) TestOutboundGroup(parentCtx context.Context, groupTag, testURL string, timeoutMs int) (map[string]int, error) {
	return e.TestOutboundGroupStream(parentCtx, groupTag, testURL, timeoutMs, 24, nil)
}

func (e *Engine) TestOutboundGroupStream(
	parentCtx context.Context,
	groupTag, testURL string,
	timeoutMs, concurrency int,
	onResult func(tag string, delayMs int),
) (map[string]int, error) {
	e.mu.Lock()
	inst := e.box
	boxCtx := e.ctx
	e.mu.Unlock()
	return coreruntime.TestGroupWithOptions(parentCtx, boxCtx, inst, groupTag, testURL, timeoutMs, concurrency, onResult)
}

func (e *Engine) TestSingleOutbound(parentCtx context.Context, outboundTag, testURL string, timeoutMs int) (int, bool, error) {
	e.mu.Lock()
	inst := e.box
	boxCtx := e.ctx
	e.mu.Unlock()
	return coreruntime.TestSingleOutbound(parentCtx, boxCtx, inst, outboundTag, testURL, timeoutMs)
}

func (e *Engine) SetOutboundDelay(outboundTag string, delayMs int) {
	e.mu.Lock()
	inst := e.box
	boxCtx := e.ctx
	e.mu.Unlock()
	coreruntime.SetOutboundDelay(boxCtx, inst, outboundTag, delayMs)
}

// ProxyDialer returns the active primary proxy outbound (or WireGuard endpoint) dialer so internal
// diagnostics (such as Egress IP inspection) and WinBridge UDP always traverse the true proxy exit.
func (e *Engine) ProxyDialer() N.Dialer {
	return e.DialerForTag("")
}

// DialerForTag returns the dialer for the requested outbound/policy group tag, falling back to primaryTag.
func (e *Engine) DialerForTag(preferredTag string) N.Dialer {
	e.mu.Lock()
	inst := e.box
	tag := strings.TrimSpace(preferredTag)
	if tag == "" {
		tag = e.primaryTag
	}
	e.mu.Unlock()
	if inst == nil {
		return nil
	}
	if d := coreruntime.ResolveProxyDialer(inst, tag); d != nil {
		return d
	}
	return lookupDialer(inst, "proxy")
}

// IsOutboundDirect reports whether the requested outbound/policy group resolves to direct.
func (e *Engine) IsOutboundDirect(preferredTag string) bool {
	e.mu.Lock()
	inst := e.box
	tag := strings.TrimSpace(preferredTag)
	if tag == "" {
		tag = e.primaryTag
	}
	e.mu.Unlock()
	return coreruntime.IsOutboundDirect(inst, tag)
}

func (e *Engine) DevicePause() {
	e.mu.Lock()
	pm := e.pauseMgr
	e.mu.Unlock()
	if pm != nil {
		pm.DevicePause()
	}
}

func (e *Engine) DeviceWake() {
	e.mu.Lock()
	pm := e.pauseMgr
	e.mu.Unlock()
	if pm != nil {
		pm.DeviceWake()
	}
}

func (e *Engine) ResetNetwork() {
	e.mu.Lock()
	inst := e.box
	e.mu.Unlock()
	if inst != nil {
		inst.Router().ResetNetwork()
		inst.CloseIdleConnections()
	}
}

func (e *Engine) Stats() model.CoreStatsSnapshot {
	e.mu.Lock()
	running := e.box != nil
	tracker := e.tracker
	e.mu.Unlock()

	stats := model.CoreStatsSnapshot{
		Running:     running,
		MemoryBytes: coreruntime.ReadMemoryUsageBytes(),
		Goroutines:  runtime.NumGoroutine(),
	}
	if tracker != nil {
		pu, pd, du, dd := tracker.TotalsSplit()
		stats.ProxyUplinkTotal = pu
		stats.ProxyDownlinkTotal = pd
		stats.DirectUplinkTotal = du
		stats.DirectDownlinkTotal = dd
		stats.UplinkTotal = pu + du
		stats.DownlinkTotal = pd + dd
		stats.ActiveConnections = tracker.Count()
	}
	return stats
}

func (e *Engine) Connections() []model.ActiveConnection {
	e.mu.Lock()
	tracker := e.tracker
	e.mu.Unlock()
	if tracker == nil {
		return []model.ActiveConnection{}
	}
	return tracker.Connections()
}

func (e *Engine) CloseConnection(id string) bool {
	e.mu.Lock()
	tracker := e.tracker
	e.mu.Unlock()
	if tracker == nil {
		return false
	}
	return tracker.CloseByID(id)
}

func (e *Engine) CloseAllConnections() {
	e.mu.Lock()
	tracker := e.tracker
	e.mu.Unlock()
	if tracker != nil {
		tracker.CloseAll()
	}
}
