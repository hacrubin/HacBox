package engine

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
	"github.com/hacrubin/hacbox/core-shared/agentmcp"
	"github.com/hacrubin/hacbox/core-shared/controller"
	"github.com/hacrubin/hacbox/core-shared/outboundgroup"
	coreruntime "github.com/hacrubin/hacbox/core-shared/runtime"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/include"
	"github.com/sagernet/sing-box/log"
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
	releaseDNS func()
	pauseMgr   pause.Manager
	trimTimer  *time.Timer
	tracker    *TrafficTracker
	recent     agentmcp.Ring
	logHub     *LogHub
	primaryTag string
	tsGen      uint64
	tsActive   bool
	tsStatus   *model.TailscaleStatusSnapshot
	tsListener func(model.TailscaleStatusSnapshot)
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

func nullLogOutput() string {
	if runtime.GOOS == "windows" {
		return `\\.\NUL`
	}
	return "/dev/null"
}

func (e *Engine) newBaseContext() context.Context {
	ctx := service.ContextWithDefaultRegistry(context.Background())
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
		platformInbounds(include.InboundRegistry()),
		outboundgroup.NewOutboundRegistry(),
		outboundgroup.NewEndpointRegistry(),
		agentmcp.DNSRegistry{DNSTransportRegistry: coreruntime.WrapDNSTransportRegistry(include.DNSTransportRegistry())},
		coreruntime.WrapServiceRegistry(include.ServiceRegistry()),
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
	return e.CheckConfigWithController(configJson, controller.Settings{})
}

// CheckConfigWithController validates configJson with the managed external controllers
// applied, including effective TCP listener conflict checks, without binding any sockets
// or leaking device-local secrets into preview outputs.
func (e *Engine) CheckConfigWithController(configJson string, external controller.Settings) error {
	if err := external.Validate(0); err != nil {
		return err
	}
	if err := controller.CheckEffectiveConflicts(configJson, external); err != nil {
		return err
	}
	ctx, cancel := context.WithCancel(e.newBaseContext())
	defer cancel()

	opts, err := parseSingBoxOptions(ctx, configJson)
	if err != nil {
		return err
	}
	effective := external
	// Do not require offline dashboard static files to be unpacked just to validate config syntax.
	effective.Native.Dashboard = false
	if err := effective.Apply(&opts); err != nil {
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
	return e.StartWithController(configJson, controller.Settings{})
}

// StartWithController keeps device-local credentials out of previews and probes.
func (e *Engine) StartWithController(configJson string, external controller.Settings) error {
	return e.startWithProfiles(configJson, external, controller.RuntimeProfiles{}, false, nil)
}

// The lease callback belongs to this instance, including during shutdown.
type tunLostHandler func(error)

func (e *Engine) StartWithProfiles(configJson string, external controller.Settings, profiles controller.RuntimeProfiles, onTunLost func(error)) error {
	return e.startWithProfiles(configJson, external, profiles, true, onTunLost)
}

func (e *Engine) startWithProfiles(configJson string, external controller.Settings, profiles controller.RuntimeProfiles, labelsResolved bool, onTunLost tunLostHandler) error {
	e.mu.Lock()
	defer e.mu.Unlock()

	if e.box != nil {
		_ = e.stopLocked()
	}

	ctx, cancel := context.WithCancel(e.newBaseContext())
	if onTunLost != nil {
		ctx = service.ContextWith[tunLostHandler](ctx, onTunLost)
	}
	opts, err := parseSingBoxOptions(ctx, configJson)
	if err != nil {
		cancel()
		return err
	}
	if opts.Log == nil {
		opts.Log = &option.LogOptions{}
	}
	logDisabled := opts.Log.Disabled
	if logDisabled {
		e.logHub.Clear()
	} else {
		opts.Log.DisableColor = true
		opts.Log.Output = nullLogOutput()
		maxLogLevel := log.LevelInfo
		if opts.Log.Level != "" {
			if parsed, parseErr := log.ParseLevel(opts.Log.Level); parseErr == nil {
				maxLogLevel = parsed
			}
		}
		e.logHub.SetMaxLevel(maxLogLevel)
	}

	if err := external.Apply(&opts); err != nil {
		cancel()
		return err
	}
	coreruntime.EnsureImplicitCacheFile(&opts)
	if external.Enabled {
		ctx = controller.WithProfileNames(ctx, opts, profiles.Names)
	}

	// Desktop runs without an Android PlatformInterface override so sing-box uses
	// native Windows/macOS TUN, DefaultInterfaceMonitor, and OS process searcher!
	// Omit PlatformLogWriter from box.Options so sing-box skips spawning an unused duplicate
	// trafficcontrol.Manager (1000 closed connection metadata cache).
	// When opts.Log.Disabled is true, skip AttachPlatformWriter so sing-box runs on NewNOPFactory()
	// with zero hot-path formatting/allocations.
	instance, err := box.New(box.Options{
		Context: ctx,
		Options: opts,
	})
	if err != nil {
		cancel()
		return E.Cause(err, "create sing-box instance")
	}
	lf := service.FromContext[log.Factory](ctx)
	if lf != nil && !logDisabled {
		lf.AttachPlatformWriter(e.logHub)
	}
	if err := coreruntime.AttachClashModeIfNeeded(ctx, opts, lf); err != nil {
		_ = instance.Close()
		cancel()
		return E.Cause(err, "attach clash mode manager")
	}

	tracker := NewTrafficTracker()
	tracker.recent = &e.recent
	tracker.activeProfileID = profiles.ActiveID
	tracker.tagNames = coreruntime.NewConnectionNames(profiles.Names)
	tracker.labelsResolved = labelsResolved
	instance.Router().AppendTracker(tracker)

	err = instance.Start()
	if filepath.Base(e.workingDir) == "runtime" {
		_ = userfile.RestoreRuntimeOwnership(filepath.Dir(e.workingDir))
	}
	if err != nil {
		_ = instance.Close()
		cancel()
		return E.Cause(err, "start sing-box instance")
	}

	// Publish the resolver only once the TUN can answer queries.
	releaseDNS, err := installTunDNS(opts.Inbounds)
	if err != nil {
		_ = instance.Close()
		cancel()
		return E.Cause(err, "install TUN DNS")
	}
	e.releaseDNS = releaseDNS
	e.box = instance
	e.ctx = coreruntime.WithGroupProbeURLs(ctx, opts)
	e.cancel = cancel
	e.pauseMgr = service.FromContext[pause.Manager](ctx)
	e.tracker = tracker
	e.startTailscaleWatcherLocked(ctx)
	e.trimTimer = time.AfterFunc(10*time.Second, func() {
		if ctx.Err() == nil {
			debug.FreeOSMemory()
		}
	})
	return nil
}

func (e *Engine) Stop() error {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.stopLocked()
}

func (e *Engine) stopLocked() error {
	var firstErr error
	if e.releaseDNS != nil {
		e.releaseDNS()
		e.releaseDNS = nil
	}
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
	if e.trimTimer != nil {
		e.trimTimer.Stop()
		e.trimTimer = nil
	}
	e.ctx = nil
	e.pauseMgr = nil
	e.tracker = nil
	e.primaryTag = ""
	e.tsGen++
	hadTailscale := e.tsActive
	e.tsActive = false
	e.tsStatus = nil
	tsCb := e.tsListener
	if hadTailscale && tsCb != nil {
		go tsCb(model.TailscaleStatusSnapshot{
			Running:        false,
			EndpointActive: false,
			Peers:          []model.TailscalePeerStatus{},
		})
	}
	runtime.GC()
	debug.FreeOSMemory()
	return firstErr
}

// AgentRuntime captures one generation without keeping the engine lock over I/O.
// Cancellation of this context also stops work bound to a retired runtime.
func (e *Engine) AgentRuntime() (context.Context, *box.Box) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.box == nil {
		return context.Background(), nil
	}
	return e.ctx, e.box
}

func (e *Engine) RecentConnections(limit int, failures bool) []agentmcp.ClosedConnectionSummary {
	return e.recent.List(limit, failures)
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

func (e *Engine) PrimaryTag() string {
	e.mu.Lock()
	tag := e.primaryTag
	e.mu.Unlock()
	return tag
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

// HasGroupMember checks only the requested selector, without collecting
// latency history for every group before a live selection.
func (e *Engine) HasGroupMember(groupTag, targetTag string) bool {
	e.mu.Lock()
	inst := e.box
	e.mu.Unlock()
	if inst == nil || inst.Outbound() == nil {
		return false
	}
	ob, ok := inst.Outbound().Outbound(groupTag)
	if !ok {
		return false
	}
	group, ok := ob.(adapter.OutboundGroup)
	return ok && slices.Contains(group.All(), targetTag)
}

func (e *Engine) SmartAction(reset bool) error {
	_, instance := e.AgentRuntime()
	return coreruntime.SmartAction(instance, reset)
}

func (e *Engine) SmartRunning() bool {
	_, instance := e.AgentRuntime()
	return coreruntime.SmartRunning(instance)
}

func (e *Engine) RemoveSmartCandidates(tags []string) bool {
	_, instance := e.AgentRuntime()
	return coreruntime.RemoveSmartCandidates(instance, tags)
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

func (e *Engine) ClearOutboundDelays(tags []string) {
	e.mu.Lock()
	inst, ctx := e.box, e.ctx
	e.mu.Unlock()
	coreruntime.ClearOutboundDelays(ctx, inst, tags)
}

// ProxyDialer selects the primary proxy outbound for diagnostics such as
// egress IP inspection. Transparent traffic must use the routing engine.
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
	inst := e.box
	pm := e.pauseMgr
	e.mu.Unlock()
	if inst != nil {
		inst.CloseIdleConnections()
	}
	if pm != nil {
		pm.DevicePause()
	}
	debug.FreeOSMemory()
}

func (e *Engine) DeviceWake() {
	e.mu.Lock()
	pm := e.pauseMgr
	e.mu.Unlock()
	if pm != nil {
		pm.DeviceWake()
	}
}

func (e *Engine) IsNetworkPaused() bool {
	e.mu.Lock()
	pm := e.pauseMgr
	e.mu.Unlock()
	return pm != nil && pm.IsNetworkPaused()
}

func (e *Engine) IsDevicePaused() bool {
	e.mu.Lock()
	pm := e.pauseMgr
	e.mu.Unlock()
	return pm != nil && pm.IsDevicePaused()
}

func (e *Engine) ResetNetwork() {
	e.mu.Lock()
	inst := e.box
	ctx := e.ctx
	e.mu.Unlock()
	if inst == nil {
		return
	}
	if ctx == nil {
		ctx = context.Background()
	}
	if ctx.Err() != nil {
		return
	}
	resetCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	if nm := inst.Network(); nm != nil {
		nm.ResetNetwork(resetCtx)
	} else if r := inst.Router(); r != nil {
		r.ResetNetwork()
	}
	if dnsRouter := service.FromContext[adapter.DNSRouter](ctx); dnsRouter != nil {
		dnsRouter.ClearCache()
	}
	inst.CloseIdleConnections()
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
		LogCount:    e.logHub.Count(),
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

// UpdateProfileNames merges live node_<id> display-name updates into the active
// tracker without restarting sing-box (e.g. after an in-place node rename).
func (e *Engine) UpdateProfileNames(names map[string]string) {
	if len(names) == 0 {
		return
	}
	e.mu.Lock()
	tracker := e.tracker
	e.mu.Unlock()
	if tracker != nil {
		tracker.updateProfileNames(names)
	}
}

func (e *Engine) DrainAppTrafficDeltas() []model.AppTrafficDelta {
	e.mu.Lock()
	tracker := e.tracker
	e.mu.Unlock()
	if tracker == nil {
		return nil
	}
	return tracker.DrainAppTrafficDeltas()
}

func (e *Engine) DrainDomainTrafficDeltas() []model.DomainTrafficDelta {
	e.mu.Lock()
	tracker := e.tracker
	e.mu.Unlock()
	if tracker == nil {
		return nil
	}
	return tracker.DrainDomainTrafficDeltas()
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
