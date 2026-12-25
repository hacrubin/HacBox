package libcore

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"runtime"
	"runtime/debug"
	"runtime/metrics"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/hacrubin/hacbox/core-shared/agentmcp"
	"github.com/hacrubin/hacbox/core-shared/controller"
	"github.com/hacrubin/hacbox/core-shared/outboundgroup"
	"github.com/hacrubin/hacbox/core-shared/override"
	coreruntime "github.com/hacrubin/hacbox/core-shared/runtime"
	"github.com/hacrubin/hacbox/core-shared/subscription"
	"github.com/hacrubin/hacbox/core-shared/topology"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/include"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	E "github.com/sagernet/sing/common/exceptions"
	singjson "github.com/sagernet/sing/common/json"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/filemanager"
	"github.com/sagernet/sing/service/pause"
)

// AndroidPlatform is implemented on the Kotlin/Android side and passed into libcore.
type AndroidPlatform interface {
	ProtectFd(fd int32) bool
	BindPhysicalSocket(fd int32, networkHandle int64) bool
	FindConnectionOwner(ipProtocol int32, sourceAddress string, sourcePort int32, destinationAddress string, destinationPort int32) int32
	PackageNameByUid(uid int32) string
	OnLog(level int32, message string)
}

var (
	coreMu                  sync.Mutex
	instanceMu              sync.RWMutex
	platformMu              sync.RWMutex
	mainBox                 *box.Box
	mainCtx                 context.Context
	mainCancel              context.CancelFunc
	mainTracker             *trafficTracker
	mainDirectIPv6Pool      *directIPv6SocketPool
	mainPause               pause.Manager
	mainPlatform            AndroidPlatform
	coreRunning             atomic.Bool
	coreInstanceGen         atomic.Uint64
	eagerConnOwnerLookup    atomic.Bool
	memoryLimitMu           sync.Mutex
	lastMemoryCheckNs       atomic.Int64
	lastHandledLimiterCycle atomic.Uint64
	baseDir                 string
	workingDir              string
	tempDir                 string
)

func setCurrentPlatform(platform AndroidPlatform) {
	platformMu.Lock()
	mainPlatform = platform
	platformMu.Unlock()
}

func getCurrentPlatform() AndroidPlatform {
	platformMu.RLock()
	p := mainPlatform
	platformMu.RUnlock()
	return p
}

// Version returns the embedded sing-box and Go runtime version string.
func Version() string {
	return fmt.Sprintf("sing-box %s (%s %s/%s)", C.Version, runtime.Version(), runtime.GOOS, runtime.GOARCH)
}

// SingBoxVersion returns only the upstream sing-box version tag.
func SingBoxVersion() string {
	return C.Version
}

const (
	// Keep GOMEMLIMIT above Go's total non-released runtime footprint (mappedReady =
	// heap objects + unused spans + goroutine stacks + mspan/mcache/GC metadata) plus ample
	// allocation runway. In Go's mgcpacer, once mappedReady exceeds GOMEMLIMIT, memoryLimitHeapGoal
	// can collapse to heapMarked and trigger frequent full-heap GC on tiny allocations.
	minSoftMemoryLimitBytes  int64 = 64 * 1024 * 1024
	maxSoftMemoryLimitBytes  int64 = 256 * 1024 * 1024
	minHeapRunwayBytes       int64 = 24 * 1024 * 1024
	memoryLimitSafetyMargin  int64 = 16 * 1024 * 1024
	mappedReadyHeadroomBytes int64 = 24 * 1024 * 1024
	limiterBumpStepBytes     int64 = 32 * 1024 * 1024
	mobileGCPercent                = 80
	memoryCheckIntervalNs    int64 = int64(15 * time.Second)
	limiterRecentCycleWindow       = uint64(8)
)

type goRuntimeMemorySnapshot struct {
	totalBytes       int64
	releasedBytes    int64
	heapFreeBytes    int64
	liveHeapBytes    int64
	mappedReadyBytes int64
	nonHeapBytes     int64
	currentLimit     int64
	totalCycles      uint64
	limiterLastCycle uint64
}

func readGoRuntimeMemorySnapshot() goRuntimeMemorySnapshot {
	samples := [7]metrics.Sample{
		{Name: "/memory/classes/total:bytes"},
		{Name: "/memory/classes/heap/released:bytes"},
		{Name: "/memory/classes/heap/free:bytes"},
		{Name: "/memory/classes/heap/objects:bytes"},
		{Name: "/gc/gomemlimit:bytes"},
		{Name: "/gc/cycles/total:gc-cycles"},
		{Name: "/gc/limiter/last-enabled:gc-cycle"},
	}
	metrics.Read(samples[:])
	readUint := func(idx int) uint64 {
		if samples[idx].Value.Kind() == metrics.KindUint64 {
			return samples[idx].Value.Uint64()
		}
		return 0
	}
	total := readUint(0)
	released := readUint(1)
	heapFree := readUint(2)
	liveHeap := readUint(3)
	currentLimit := readUint(4)
	totalCycles := readUint(5)
	limiterLastCycle := readUint(6)

	var mappedReady uint64
	if total > released {
		mappedReady = total - released
	}
	var nonHeap uint64
	if mappedReady > heapFree && mappedReady-heapFree > liveHeap {
		nonHeap = mappedReady - heapFree - liveHeap
	}
	snap := goRuntimeMemorySnapshot{
		totalBytes:       int64(total),
		releasedBytes:    int64(released),
		heapFreeBytes:    int64(heapFree),
		liveHeapBytes:    int64(liveHeap),
		mappedReadyBytes: int64(mappedReady),
		nonHeapBytes:     int64(nonHeap),
		totalCycles:      totalCycles,
		limiterLastCycle: limiterLastCycle,
	}
	if currentLimit <= uint64(maxSoftMemoryLimitBytes*4) {
		snap.currentLimit = int64(currentLimit)
	}
	return snap
}

func (s goRuntimeMemorySnapshot) gcLimiterRecentlyActive(handledCycle uint64) bool {
	return s.limiterLastCycle > 0 &&
		s.limiterLastCycle > handledCycle &&
		s.totalCycles >= s.limiterLastCycle &&
		(s.totalCycles-s.limiterLastCycle) <= limiterRecentCycleWindow
}

// computeAdaptiveMemoryLimit sizes GOMEMLIMIT from Go's full runtime memory footprint
// (non-heap runtime/metadata + live heap + allocation runway) so memoryLimitHeapGoal stays
// above gcPercentHeapGoal during steady-state background operation and avoids GC thrashing.
// It returns the next limit together with the updated handled GC CPU limiter cycle so any
// single limiter event can only trigger one extra bump.
func computeAdaptiveMemoryLimit(snap goRuntimeMemorySnapshot, handledLimiterCycle uint64) (int64, uint64) {
	liveHeap := snap.liveHeapBytes
	if liveHeap < 0 {
		liveHeap = 0
	}
	nonHeap := snap.nonHeapBytes
	if nonHeap < 0 {
		nonHeap = 0
	}
	mappedReady := snap.mappedReadyBytes
	if mappedReady < 0 {
		mappedReady = 0
	}

	runway := liveHeap
	if runway < minHeapRunwayBytes {
		runway = minHeapRunwayBytes
	}
	byStructure := nonHeap + liveHeap + runway + memoryLimitSafetyMargin
	byMapped := mappedReady + mappedReadyHeadroomBytes

	target := minSoftMemoryLimitBytes
	if byStructure > target {
		target = byStructure
	}
	if byMapped > target {
		target = byMapped
	}
	nextHandled := handledLimiterCycle
	if snap.gcLimiterRecentlyActive(handledLimiterCycle) {
		if snap.currentLimit > 0 {
			bumped := snap.currentLimit + limiterBumpStepBytes
			if bumped > target {
				target = bumped
			}
		}
		nextHandled = snap.limiterLastCycle
	}
	if target > maxSoftMemoryLimitBytes {
		return maxSoftMemoryLimitBytes, nextHandled
	}
	return target, nextHandled
}

func markObservedLimiterCycleLocked(cycle uint64) {
	if cycle > lastHandledLimiterCycle.Load() {
		lastHandledLimiterCycle.Store(cycle)
	}
}

func rebalanceGoMemoryLimit() {
	memoryLimitMu.Lock()
	defer memoryLimitMu.Unlock()
	if !coreRunning.Load() {
		debug.SetMemoryLimit(minSoftMemoryLimitBytes)
		return
	}
	snap := readGoRuntimeMemorySnapshot()
	target, nextHandled := computeAdaptiveMemoryLimit(snap, lastHandledLimiterCycle.Load())
	debug.SetMemoryLimit(target)
	markObservedLimiterCycleLocked(nextHandled)
	lastMemoryCheckNs.Store(time.Now().UnixNano())
}

// maybeExpandGoMemoryLimit is a throttled guard invoked during routine stats polling and
// screen-off heartbeats. If post-startup rule-sets, policy groups, or traffic grow Go's
// footprint near GOMEMLIMIT or trip Go's GC CPU limiter, it raises GOMEMLIMIT automatically
// without waiting for onTrimMemory or triggering forced GC.
func maybeExpandGoMemoryLimit() {
	if !coreRunning.Load() {
		return
	}
	now := time.Now().UnixNano()
	prev := lastMemoryCheckNs.Load()
	if now-prev < memoryCheckIntervalNs {
		return
	}
	if !lastMemoryCheckNs.CompareAndSwap(prev, now) {
		return
	}
	snap := readGoRuntimeMemorySnapshot()
	handled := lastHandledLimiterCycle.Load()
	nearLimit := snap.currentLimit > 0 && snap.mappedReadyBytes >= (snap.currentLimit*3)/4
	if !nearLimit && !snap.gcLimiterRecentlyActive(handled) {
		return
	}
	memoryLimitMu.Lock()
	defer memoryLimitMu.Unlock()
	if !coreRunning.Load() {
		return
	}
	fresh := readGoRuntimeMemorySnapshot()
	handled = lastHandledLimiterCycle.Load()
	freshNear := fresh.currentLimit > 0 && fresh.mappedReadyBytes >= (fresh.currentLimit*3)/4
	freshLimiter := fresh.gcLimiterRecentlyActive(handled)
	if !freshNear && !freshLimiter {
		return
	}
	target, nextHandled := computeAdaptiveMemoryLimit(fresh, handled)
	if fresh.currentLimit <= 0 || target > fresh.currentLimit {
		debug.SetMemoryLimit(target)
	}
	markObservedLimiterCycleLocked(nextHandled)
}

// CheckMemoryPressure runs the throttled, allocation-free GOMEMLIMIT expansion guard
// without polling full traffic stats or triggering GC. Intended for screen-off heartbeats.
func CheckMemoryPressure() {
	maybeExpandGoMemoryLimit()
}

func scheduleStartupMemoryTrim(ctx context.Context) {
	go func() {
		for _, wait := range []time.Duration{3 * time.Second, 12 * time.Second} {
			timer := time.NewTimer(wait)
			select {
			case <-ctx.Done():
				timer.Stop()
				return
			case <-timer.C:
			}
			if ctx.Err() != nil {
				return
			}
			debug.FreeOSMemory()
			rebalanceGoMemoryLimit()
			purgeNativeHeap(false)
		}
	}()
}

// Setup configures directories and mobile-friendly GC tuning before starting the core.
func Setup(basePath, workingPath, tempPath string) error {
	coreMu.Lock()
	defer coreMu.Unlock()

	baseDir = basePath
	workingDir = workingPath
	tempDir = tempPath

	for _, dir := range []string{basePath, workingPath, tempPath} {
		if dir != "" {
			if err := os.MkdirAll(dir, 0o755); err != nil {
				return err
			}
		}
	}

	// Start with a 64 MiB soft ceiling and GOGC=80; rebalanceGoMemoryLimit adapts up to 256 MiB
	// based on Go's full non-released memory footprint (mappedReady + non-heap runtime overhead)
	// so large rule-sets or policy groups avoid GC thrashing on Android.
	memoryLimitMu.Lock()
	debug.SetMemoryLimit(minSoftMemoryLimitBytes)
	debug.SetGCPercent(mobileGCPercent)
	lastMemoryCheckNs.Store(0)
	markObservedLimiterCycleLocked(readGoRuntimeMemorySnapshot().limiterLastCycle)
	memoryLimitMu.Unlock()
	return nil
}

// SetPlatform registers the Android platform callback (also used for socket protection during URL tests).
func SetPlatform(platform AndroidPlatform) {
	setCurrentPlatform(platform)
	globalLogHub.SetPlatform(platform)
}

func newBaseContext() context.Context {
	ctx, _ := newContextWithDirectIPv6Gate(false)
	return ctx
}

func newRuntimeContext() context.Context {
	ctx, _ := newContextWithDirectIPv6Gate(true)
	return ctx
}

func newContextWithDirectIPv6Gate(enableAdaptiveDirectIPv6 bool) (context.Context, *directIPv6SocketPool) {
	ctx := service.ContextWithDefaultRegistry(context.Background())
	wd := workingDir
	td := tempDir
	if wd == "" {
		wd = "."
	}
	if td == "" {
		td = os.TempDir()
	}
	ctx = filemanager.WithDefault(ctx, wd, td, os.Getuid(), os.Getgid())
	ctx = pause.WithDefaultManager(ctx)
	ctx = service.ContextWithPtr(ctx, urltest.NewHistoryStorage())
	var dnsRegistry adapter.DNSTransportRegistry = registerPhysicalDNS(coreruntime.WrapDNSTransportRegistry(include.DNSTransportRegistry()))
	var outboundRegistry adapter.OutboundRegistry = outboundgroup.NewOutboundRegistry()
	var directV6Pool *directIPv6SocketPool
	if enableAdaptiveDirectIPv6 {
		dnsRegistry = newAdaptiveDirectIPv6Registry(dnsRegistry)
		directV6Pool = newDirectIPv6SocketPool()
		outboundRegistry = &trackingDirectOutboundRegistry{
			OutboundRegistry: outboundRegistry,
			pool:             directV6Pool,
		}
	}
	return box.Context(
		ctx,
		tunInboundRegistry{include.InboundRegistry()},
		outboundRegistry,
		outboundgroup.NewEndpointRegistry(),
		agentmcp.DNSRegistry{DNSTransportRegistry: dnsRegistry},
		coreruntime.WrapServiceRegistry(include.ServiceRegistry()),
		include.CertificateProviderRegistry(),
	), directV6Pool
}

func parseSingBoxOptions(ctx context.Context, configJson string) (option.Options, error) {
	opts, err := singjson.UnmarshalExtendedContext[option.Options](ctx, []byte(configJson))
	if err != nil {
		return option.Options{}, E.Cause(err, "invalid sing-box config")
	}
	return opts, nil
}

// CheckConfig validates a sing-box v1.14+ JSON configuration without starting any listeners.
func CheckConfig(configJson string) error {
	ctx, cancel := context.WithCancel(newRuntimeContext())
	defer cancel()

	opts, err := parseSingBoxOptions(ctx, configJson)
	if err != nil {
		return err
	}

	ctx = service.ContextWith[adapter.PlatformInterface](ctx, newPlatformBridge(nil, -1))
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

// Start launches a sing-box instance. Pass tunFd < 0 for proxy-only mode (no TUN inbound).
func Start(configJson string, tunFd int32, platform AndroidPlatform) error {
	return startWithController(configJson, tunFd, platform, controller.Settings{}, controller.RuntimeProfiles{})
}

// StartWithController passes local listener settings separately from the
// shareable configuration. Only the long-lived box owns a control port.
func StartWithController(configJson string, tunFd int32, platform AndroidPlatform, controllerJson string) error {
	var external controller.Settings
	if err := json.Unmarshal([]byte(controllerJson), &external); err != nil {
		return E.New("invalid external controller settings")
	}
	return startWithController(configJson, tunFd, platform, external, controller.RuntimeProfiles{})
}

// StartWithProfiles keeps the runtime tag map out of the shared configuration.
func StartWithProfiles(configJson string, tunFd int32, platform AndroidPlatform, controllerJson string, activeID int64, namesJson string) error {
	var external controller.Settings
	if err := json.Unmarshal([]byte(controllerJson), &external); err != nil {
		return E.New("invalid external controller settings")
	}
	profiles := controller.RuntimeProfiles{ActiveID: activeID}
	if external.Enabled && namesJson != "" {
		if err := json.Unmarshal([]byte(namesJson), &profiles.Names); err != nil {
			return E.New("invalid outbound names")
		}
	}
	return startWithController(configJson, tunFd, platform, external, profiles)
}

func startWithController(configJson string, tunFd int32, platform AndroidPlatform, external controller.Settings, profiles controller.RuntimeProfiles) error {
	coreMu.Lock()
	defer coreMu.Unlock()

	if mainBox != nil {
		// Preserve caller-configured directIPv6Enabled across in-place Start() reloads.
		stopLocked(false)
	} else {
		// Ignore any historical GC limiter event observed before this new core instance starts.
		memoryLimitMu.Lock()
		markObservedLimiterCycleLocked(readGoRuntimeMemorySnapshot().limiterLastCycle)
		memoryLimitMu.Unlock()
	}
	droppedTunSubnetUDP.Store(0)

	if platform != nil {
		setCurrentPlatform(platform)
		globalLogHub.SetPlatform(platform)
	}
	activePlatform := getCurrentPlatform()

	baseCtx, directV6Pool := newContextWithDirectIPv6Gate(true)
	ctx, cancel := context.WithCancel(baseCtx)
	opts, err := parseSingBoxOptions(ctx, configJson)
	if err != nil {
		cancel()
		return err
	}
	if opts.Log == nil {
		opts.Log = &option.LogOptions{}
	}
	opts.Log.DisableColor = true
	maxLogLevel := log.LevelInfo
	if opts.Log.Level != "" {
		if parsed, parseErr := log.ParseLevel(opts.Log.Level); parseErr == nil {
			maxLogLevel = parsed
		}
	}
	globalLogHub.SetMaxLevel(maxLogLevel)

	bridge := newPrimaryPlatformBridge(activePlatform, tunFd)
	ctx = service.ContextWith[adapter.PlatformInterface](ctx, bridge)

	if err := external.Apply(&opts); err != nil {
		cancel()
		return err
	}
	coreruntime.EnsureImplicitCacheFile(&opts)
	if external.Enabled {
		ctx = controller.WithProfileNames(ctx, opts, profiles.Names)
	}

	// Omit PlatformLogWriter from box.Options so sing-box does NOT spawn an unused duplicate
	// trafficcontrol.Manager (1000 closed connection metadata cache).
	// Attach globalLogHub directly to the registered log.Factory before Start() instead.
	instance, err := box.New(box.Options{
		Context: ctx,
		Options: opts,
	})
	if err != nil {
		cancel()
		return E.Cause(err, "create sing-box instance")
	}
	lf := service.FromContext[log.Factory](ctx)
	if lf != nil {
		lf.AttachPlatformWriter(globalLogHub)
	}
	if err := coreruntime.AttachClashModeIfNeeded(ctx, opts, lf); err != nil {
		clearActiveInterfaceFinder(instance.Network())
		_ = instance.Close()
		cancel()
		return E.Cause(err, "attach clash mode manager")
	}

	tracker := newTrafficTracker(activePlatform)
	tracker.activeProfileID = profiles.ActiveID
	instance.Router().AppendTracker(tracker)

	if err := instance.Start(); err != nil {
		clearActiveInterfaceFinder(instance.Network())
		_ = instance.Close()
		cancel()
		return E.Cause(err, "start sing-box instance")
	}

	instanceMu.Lock()
	mainBox = instance
	mainCtx = coreruntime.WithGroupProbeURLs(ctx, opts)
	mainCancel = cancel
	mainTracker = tracker
	mainDirectIPv6Pool = directV6Pool
	mainPause = service.FromContext[pause.Manager](ctx)
	coreInstanceGen.Add(1)
	coreRunning.Store(true)
	instanceMu.Unlock()
	rebalanceGoMemoryLimit()
	startTailscaleWatcher(instance, ctx)
	scheduleStartupMemoryTrim(ctx)
	return nil
}

// Stop gracefully tears down the active sing-box instance.
func Stop() error {
	coreMu.Lock()
	defer coreMu.Unlock()
	return stopLocked(true)
}

func stopLocked(resetDirectIPv6 bool) error {
	var firstErr error
	coreRunning.Store(false)
	CloseRemoteMcp()
	// Cancel context before acquiring instanceMu.Lock so any concurrent ResetNetwork exits promptly.
	if mainCancel != nil {
		mainCancel()
	}
	instanceMu.Lock()
	if mainTracker != nil {
		mainTracker.CloseAll()
	}
	if mainDirectIPv6Pool != nil {
		mainDirectIPv6Pool.CloseAll()
	}
	if mainBox != nil {
		clearActiveInterfaceFinder(mainBox.Network())
		if err := mainBox.Close(); err != nil {
			firstErr = err
		}
		mainBox = nil
	}
	mainCancel = nil
	mainCtx = nil
	mainTracker = nil
	mainDirectIPv6Pool = nil
	mainPause = nil
	if resetDirectIPv6 {
		directIPv6Enabled.Store(true)
	}
	instanceMu.Unlock()
	resetTailscaleWatcher()
	memoryLimitMu.Lock()
	debug.SetMemoryLimit(minSoftMemoryLimitBytes)
	lastMemoryCheckNs.Store(0)
	markObservedLimiterCycleLocked(readGoRuntimeMemorySnapshot().limiterLastCycle)
	memoryLimitMu.Unlock()
	runtime.GC()
	debug.FreeOSMemory()
	memoryLimitMu.Lock()
	markObservedLimiterCycleLocked(readGoRuntimeMemorySnapshot().limiterLastCycle)
	memoryLimitMu.Unlock()
	purgeNativeHeap(true)
	return firstErr
}

// IsRunning returns whether a sing-box instance is currently active without blocking on coreMu
// during slow Start()/Stop() operations (e.g. remote rule-set downloads).
func IsRunning() bool {
	return coreRunning.Load()
}

// ResetNetwork notifies sing-box that the underlying Android network changed, closing stale
// connections bound to the dead network, notifying endpoints/inbounds/outbounds/DNS transports,
// and clearing the RAM DNS cache (preserving FakeIP mappings) so optimistic DNS entries from the
// previous network (e.g. ISP-locked CDNs or IPv6 AAAA records) are never reused on the new network.
func ResetNetwork() {
	instanceMu.RLock()
	defer instanceMu.RUnlock()
	instance := mainBox
	ctx := mainCtx
	if instance == nil {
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
	if nm := instance.Network(); nm != nil {
		nm.ResetNetwork(resetCtx)
	} else if r := instance.Router(); r != nil {
		r.ResetNetwork()
	}
	if dnsRouter := service.FromContext[adapter.DNSRouter](ctx); dnsRouter != nil {
		dnsRouter.ClearCache()
	}
	instance.CloseIdleConnections()
}

// DevicePause notifies sing-box that Android entered Doze / deep idle so idle pools close,
// periodic background timers pause, and spare Go heap pages are returned to the OS.
func DevicePause() {
	instanceMu.RLock()
	instance := mainBox
	pm := mainPause
	if instance != nil {
		instance.CloseIdleConnections()
	}
	if pm != nil {
		pm.DevicePause()
	}
	instanceMu.RUnlock()
	debug.FreeOSMemory()
	rebalanceGoMemoryLimit()
	purgeNativeHeap(false)
}

// DeviceWake discards pools left idle during Doze without interrupting live streams.
func DeviceWake() {
	instanceMu.RLock()
	defer instanceMu.RUnlock()
	if mainBox != nil {
		mainBox.CloseIdleConnections()
	}
	if mainPause != nil {
		mainPause.DeviceWake()
	}
}

// CloseIdleConnections drops stale pooled sockets after a cellular data suspension.
func CloseIdleConnections() {
	instanceMu.RLock()
	defer instanceMu.RUnlock()
	if mainBox != nil {
		mainBox.CloseIdleConnections()
	}
}

// NetworkPause notifies sing-box that the underlying Android network was lost (e.g. pauses WireGuard retries).
func NetworkPause() {
	instanceMu.RLock()
	pm := mainPause
	if pm != nil {
		pm.NetworkPause()
	}
	instanceMu.RUnlock()
}

// NetworkWake notifies sing-box that an underlying Android network is available again.
func NetworkWake() {
	instanceMu.RLock()
	pm := mainPause
	if pm != nil {
		pm.NetworkWake()
	}
	instanceMu.RUnlock()
}

// SetDefaultInterface records Android's active underlying physical network interface so
// sing-box NetworkManager does not log "missing default interface" or pause network timers.
// Socket routing continues to rely exclusively on VpnService.protect() via AutoDetectInterfaceControl.
func SetDefaultInterface(name string, index int32) {
	setAndroidDefaultInterface(name, index)
}

// SetDefaultInterfaceDetails records Android's active underlying physical interface together
// with MTU and comma-separated CIDR prefixes so sing-box's InterfaceFinder and embedded
// endpoints (e.g. Tailscale netmon) observe an active IPv4/IPv6 interface on Android 11+
// where netlink interface enumeration is blocked by SELinux.
func SetDefaultInterfaceDetails(name string, index int32, mtu int32, prefixesCsv string) {
	setAndroidDefaultInterfaceDetails(name, index, mtu, prefixesCsv)
}

// TrimMemory closes idle pooled connections and asks the Go runtime and Android bionic
// allocator to release unused heap pages back to the OS.
func TrimMemory() {
	instanceMu.RLock()
	if mainBox != nil {
		mainBox.CloseIdleConnections()
	}
	instanceMu.RUnlock()
	debug.FreeOSMemory()
	rebalanceGoMemoryLimit()
	purgeNativeHeap(true)
}

// SetLogStreamEnabled controls whether sing-box log lines are pushed immediately over JNI to Kotlin.
// Go's ring buffer always retains the latest 1000 logs regardless of this flag.
func SetLogStreamEnabled(enabled bool) {
	globalLogHub.SetStreamEnabled(enabled)
}

// SetEagerConnectionOwnerLookup enables per-connection Android UID lookup during routing
// (required only when an enabled routing rule filters by package_name; otherwise Connections UI resolves lazily).
func SetEagerConnectionOwnerLookup(enabled bool) {
	eagerConnOwnerLookup.Store(enabled)
}

// AppendLog writes a Kotlin/service-originated log entry into the unified Go ring buffer.
func AppendLog(level int32, message string) {
	globalLogHub.WriteMessage(log.Level(level), message)
}

type CoreStats struct {
	Running             bool  `json:"running"`
	UplinkTotal         int64 `json:"uplinkTotal"`
	DownlinkTotal       int64 `json:"downlinkTotal"`
	ProxyUplinkTotal    int64 `json:"proxyUplinkTotal"`
	ProxyDownlinkTotal  int64 `json:"proxyDownlinkTotal"`
	DirectUplinkTotal   int64 `json:"directUplinkTotal"`
	DirectDownlinkTotal int64 `json:"directDownlinkTotal"`
	ActiveConnections   int   `json:"activeConnections"`
	MemoryBytes         int64 `json:"memoryBytes"`
	Goroutines          int   `json:"goroutines"`
	LogCount            int   `json:"logCount"`
}

// readMemoryUsageBytes delegates to core-shared's zero-STW runtime/metrics readout.
func readMemoryUsageBytes() int64 {
	return coreruntime.ReadMemoryUsageBytes()
}

// IsCompatibleProxyJson uses the same node-local checks as desktop imports,
// policy selection and URL tests. Do not return the supplied credentials.
func IsCompatibleProxyJson(configJson string) bool {
	var cfg topology.ProxyConfig
	return json.Unmarshal([]byte(configJson), &cfg) == nil && topology.CompatibilityError(cfg) == nil
}

// HasSubscriptionPolicies only inspects the document. Provider downloads
// belong to the accepted response, not every User-Agent probe.
func HasSubscriptionPolicies(rawContent string) bool {
	return subscription.HasPolicies(rawContent)
}

// SubscriptionValidationReason exposes only the safe category of a failed preflight.
func SubscriptionValidationReason(message string) string {
	return subscription.ValidationReason(message)
}

// CompileTopologyJson compiles single-node, multi-hop CHAIN, per-node detourRef, and
// multi-selector PolicyGroup topologies using the shared Go engine.
func CompileTopologyJson(requestJson string) (string, error) {
	var req topology.CompileRequest
	if err := json.Unmarshal([]byte(requestJson), &req); err != nil {
		return "", E.Cause(err, "invalid topology request")
	}
	res, err := topology.Compile(req)
	if err != nil {
		return "", err
	}
	raw, err := json.Marshal(res)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

// CompileUrlTestTopologyJson compiles a single profile (including full CHAIN / detour hops)
// under targetTag for end-to-end standalone URLTest probing.
func CompileUrlTestTopologyJson(requestJson string, profileId int64, targetTag string) (string, error) {
	var req topology.CompileRequest
	if err := json.Unmarshal([]byte(requestJson), &req); err != nil {
		return "", E.Cause(err, "invalid topology request")
	}
	res, err := topology.CompileForUrlTest(req, profileId, targetTag)
	if err != nil {
		return "", err
	}
	raw, err := json.Marshal(res)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

// DefaultPolicyGroupsJson returns HacBox's localized zero-Emoji starter policy groups JSON.
func DefaultPolicyGroupsJson(language string) string {
	groups := topology.DefaultPolicyGroups(language)
	raw, _ := json.Marshal(groups)
	return string(raw)
}

// ApplyOutboundSelectionsJson aligns live selector outbounds with persisted app selections
// immediately after Start so choices made while disconnected override stale cache.db entries.
func ApplyOutboundSelectionsJson(selectionsJson string) {
	if selectionsJson == "" {
		return
	}
	var selections map[string]string
	if err := json.Unmarshal([]byte(selectionsJson), &selections); err != nil || len(selections) == 0 {
		return
	}
	coreMu.Lock()
	instance := mainBox
	coreMu.Unlock()
	coreruntime.ApplySelections(instance, selections)
}

// SelectOutbound switches a live selector policy group to targetTag with 0ms core restart.
func SelectOutbound(groupTag string, targetTag string) error {
	coreMu.Lock()
	instance := mainBox
	coreMu.Unlock()
	return coreruntime.SelectOutbound(instance, groupTag, targetTag)
}

// GetOutboundGroupsJson returns live metadata and latency history for all outbound groups.
func GetOutboundGroupsJson() string {
	coreMu.Lock()
	instance := mainBox
	ctx := mainCtx
	coreMu.Unlock()
	snaps := coreruntime.SnapshotGroups(instance, ctx)
	raw, _ := json.Marshal(snaps)
	return string(raw)
}

// TestOutboundGroupJson probes all candidate outbounds in groupTag through the live running core,
// updates URLTest history & urltest/fallback group selections, and returns a JSON map of tag -> delayMs.
func TestOutboundGroupJson(groupTag string, testUrl string, timeoutMs int32) (string, error) {
	return TestOutboundGroupStreamJson(groupTag, testUrl, 24, timeoutMs, nil)
}

// TestOutboundGroupStreamJson probes all unique leaf outbounds reachable from groupTag with
// configurable concurrency & strict per-node timeout, streaming each completion to cb in real time.
func TestOutboundGroupStreamJson(groupTag string, testUrl string, concurrency int32, timeoutMs int32, cb UrlTestBatchCallback) (string, error) {
	return TestOutboundGroupStreamForGenJson(GetCoreInstanceGen(), groupTag, testUrl, concurrency, timeoutMs, cb)
}

// Resolve the instance and generation together. Never hold the lock across a callback.
func probeInstance(gen int64) (*box.Box, context.Context) {
	instanceMu.RLock()
	defer instanceMu.RUnlock()
	if gen <= 0 || !coreRunning.Load() || coreInstanceGen.Load() != uint64(gen) {
		return nil, nil
	}
	return mainBox, mainCtx
}

func TestOutboundGroupStreamForGenJson(gen int64, groupTag string, testUrl string, concurrency int32, timeoutMs int32, cb UrlTestBatchCallback) (string, error) {
	instance, ctx := probeInstance(gen)
	if instance == nil || ctx == nil {
		return "", errors.New("core is not running")
	}
	defer debug.FreeOSMemory()
	var onResult func(tag string, delayMs int)
	if cb != nil {
		onResult = func(tag string, delayMs int) {
			errMsg := ""
			if delayMs <= 0 {
				errMsg = "timeout"
			}
			cb.OnResult(tag, int32(delayMs), errMsg)
		}
	}
	results, err := coreruntime.TestGroupWithOptions(ctx, ctx, instance, groupTag, testUrl, int(timeoutMs), int(concurrency), onResult)
	if err != nil {
		return "", err
	}
	raw, err := json.Marshal(results)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

// TestSingleOutbound probes a single live compiled outbound tag directly inside the running core
// without spawning a temporary sing-box instance, updating HistoryStorage immediately.
// Returns -2 if the tag is not present in the live box (caller should fall back to standalone UrlTest).
func TestSingleOutbound(outboundTag string, testUrl string, timeoutMs int32) (int32, error) {
	return TestSingleOutboundForGen(GetCoreInstanceGen(), outboundTag, testUrl, timeoutMs)
}

func TestSingleOutboundForGen(gen int64, outboundTag string, testUrl string, timeoutMs int32) (int32, error) {
	instance, ctx := probeInstance(gen)
	if instance == nil || ctx == nil {
		return -2, nil
	}
	ms, found, err := coreruntime.TestSingleOutbound(ctx, ctx, instance, outboundTag, testUrl, int(timeoutMs))
	if !found {
		return -2, nil
	}
	if err != nil {
		// Outbound exists in the live core and timed out/failed (already recorded as 0).
		// Return (0, nil) instead of an error so Android does not mistake it for -2 and re-probe standalone.
		return 0, nil
	}
	return int32(ms), nil
}

// GetCoreInstanceGen returns the monotonically increasing generation ID of the currently
// running sing-box instance, or 0 when the core is stopped.
func GetCoreInstanceGen() int64 {
	instanceMu.RLock()
	defer instanceMu.RUnlock()
	if !coreRunning.Load() || mainBox == nil || mainCtx == nil {
		return 0
	}
	return int64(coreInstanceGen.Load())
}

// SetOutboundDelay synchronizes an externally measured latency into the live sing-box HistoryStorage.
func SetOutboundDelay(outboundTag string, delayMs int32) {
	instanceMu.RLock()
	defer instanceMu.RUnlock()
	if !coreRunning.Load() || mainBox == nil || mainCtx == nil {
		return
	}
	coreruntime.SetOutboundDelay(mainCtx, mainBox, outboundTag, int(delayMs))
}

// SetOutboundDelayForGen synchronizes an externally measured latency into the live sing-box
// HistoryStorage ONLY when the currently running core instance matches expectedGen.
func SetOutboundDelayForGen(expectedGen int64, outboundTag string, delayMs int32) bool {
	if expectedGen <= 0 {
		return false
	}
	instanceMu.RLock()
	defer instanceMu.RUnlock()
	if !coreRunning.Load() || mainBox == nil || mainCtx == nil || coreInstanceGen.Load() != uint64(expectedGen) {
		return false
	}
	coreruntime.SetOutboundDelay(mainCtx, mainBox, outboundTag, int(delayMs))
	return true
}

// ExportGroupYamlJson serializes only the caller's selected group.
func ExportGroupYamlJson(reqJson string) (string, error) {
	var req subscription.ExportRequest
	if err := json.Unmarshal([]byte(reqJson), &req); err != nil || req.Profiles == nil {
		return "", errors.New("invalid group export request")
	}
	result, err := subscription.ExportClashYAML(req)
	if err != nil {
		return "", err
	}
	raw, err := json.Marshal(result)
	return string(raw), err
}

// ParseGroupNodesJson reads structured local documents without fetching providers.
// An empty list lets Android fall back to its link and VPN file parsers.
func ParseGroupNodesJson(rawContent string) (string, error) {
	if len(rawContent) > 16<<20 {
		return "", errors.New("group file exceeds 16 MiB")
	}
	bundle, err := subscription.ParseFullConfig(rawContent)
	if err != nil || len(bundle.Proxies) == 0 {
		return "[]", nil
	}
	if err := subscription.ResolveNodeDetours(bundle); err != nil {
		return "", err
	}
	raw, err := json.Marshal(bundle.Proxies)
	return string(raw), err
}

// ParseFullSubscriptionJson parses a complete Clash/Mihomo YAML or native sing-box JSON document
// (proxies, dialer-proxy, proxy-providers, proxy-groups, rule-providers, rules, hosts) into JSON.
func ParseFullSubscriptionJson(rawContent string) (string, error) {
	return ParseFullSubscriptionWithProvidersJson(rawContent, 0, "")
}

// ParseFullSubscriptionWithProvidersJson parses a complete Clash/Mihomo YAML or native sing-box JSON
// document and best-effort fetches/merges any HTTP proxy-providers before returning the bundle JSON.
func ParseFullSubscriptionWithProvidersJson(rawContent string, proxyPort int32, userAgent string) (string, error) {
	return ParseFullSubscriptionWithCacheJson(rawContent, proxyPort, userAgent, "")
}

// ParseFullSubscriptionWithCacheJson uses the same provider and detour resolution as desktop.
func ParseFullSubscriptionWithCacheJson(rawContent string, proxyPort int32, userAgent, cacheJson string) (string, error) {
	var cached []topology.ProfileInput
	if cacheJson != "" {
		if err := json.Unmarshal([]byte(cacheJson), &cached); err != nil {
			return "", err
		}
	}
	bundle, err := subscription.ParseFullConfig(rawContent)
	if err != nil {
		return "", err
	}
	if len(bundle.ProxyProviders) > 0 {
		subscription.FetchAndMergeProxyProviders(context.Background(), bundle, int(proxyPort), userAgent)
	}
	if err := subscription.FinalizeFullBundle(bundle, cached); err != nil {
		return "", fmt.Errorf("validation failed: %w", err)
	}
	// Ensure JSON arrays serialize as [] rather than null for strict Kotlin non-null DTO lists.
	if bundle.Proxies == nil {
		bundle.Proxies = []subscription.ParsedProxy{}
	}
	if bundle.ProxyProviders == nil {
		bundle.ProxyProviders = []subscription.ProxyProviderSpec{}
	}
	if bundle.PolicyGroups == nil {
		bundle.PolicyGroups = []subscription.ParsedPolicyGroup{}
	}
	if bundle.RuleProviders == nil {
		bundle.RuleProviders = []subscription.RuleProviderSpec{}
	}
	if bundle.Rules == nil {
		bundle.Rules = []subscription.ParsedRule{}
	}
	if bundle.Warnings == nil {
		bundle.Warnings = []string{}
	}
	if bundle.ProviderFetchFailures == nil {
		bundle.ProviderFetchFailures = []string{}
	}
	raw, err := json.Marshal(bundle)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

// ApplyPolicyGroupOverridesJson applies appendNodeGroups from overrideJson onto policyGroupsJson.
func ApplyPolicyGroupOverridesJson(policyGroupsJson string, overrideJson string) (string, error) {
	if policyGroupsJson == "" || overrideJson == "" {
		return policyGroupsJson, nil
	}
	var groups []topology.PolicyGroupInput
	if err := json.Unmarshal([]byte(policyGroupsJson), &groups); err != nil {
		return "", err
	}
	var cfg override.Config
	if err := json.Unmarshal([]byte(overrideJson), &cfg); err != nil {
		return "", err
	}
	merged := override.ApplyToPolicyGroups(groups, cfg)
	raw, err := json.Marshal(merged)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

// EvaluateDynamicFilterSignaturesJson evaluates regex-based dynamic policy group signatures
// using the exact Go RE2 engine shared with the topology compiler.
func EvaluateDynamicFilterSignaturesJson(profilesJson string, policyGroupsJson string, overrideJson string) (string, error) {
	var profiles []topology.DynamicFilterProfileInput
	if strings.TrimSpace(profilesJson) != "" {
		if err := json.Unmarshal([]byte(profilesJson), &profiles); err != nil {
			return "", err
		}
	}
	var groups []topology.PolicyGroupInput
	if strings.TrimSpace(policyGroupsJson) != "" {
		if err := json.Unmarshal([]byte(policyGroupsJson), &groups); err != nil {
			return "", err
		}
	}
	if strings.TrimSpace(overrideJson) != "" {
		var cfg override.Config
		if err := json.Unmarshal([]byte(overrideJson), &cfg); err == nil && cfg.Enabled {
			groups = override.ApplyToPolicyGroups(groups, cfg)
		}
	}
	res := topology.EvaluateDynamicFilterSignatures(topology.DynamicFilterSignatureRequest{
		Profiles:     profiles,
		PolicyGroups: groups,
	})
	raw, err := json.Marshal(res)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

// OverrideRuleSetsJson keeps Android resolution, pinning and compilation in
// sync with desktop for rules present only in the override.
func OverrideRuleSetsJson(raw string) string {
	tags := override.ExtractReferencedRuleSetTags(raw)
	if len(tags) == 0 {
		return "[]"
	}
	out, _ := json.Marshal(tags)
	return string(out)
}

// ApplyConfigOverrideJson applies prepend/append rules, merged static hosts, DNS overrides,
// and RFC 7396 JSON Merge Patch onto a compiled sing-box v1.14.6 JSON document.
func ApplyConfigOverrideJson(configJson string, overrideJson string, subHostsJson string, primaryTag string) (string, error) {
	return ApplyConfigOverrideModeJson(configJson, overrideJson, subHostsJson, primaryTag, "RULE")
}

// ApplyConfigOverrideModeJson applies the same mode restrictions as desktop.
func ApplyConfigOverrideModeJson(configJson, overrideJson, subHostsJson, primaryTag, mode string) (string, error) {
	return applyConfigOverrideMode(configJson, overrideJson, subHostsJson, primaryTag, mode, false, nil)
}

// ApplyConfigOverrideModeRuntimeJson applies overrides for runtime startup and external subscription
// refreshes, degrading rules/MATCH targeting deleted node:<id> profiles fail-closed to reject/block.
func ApplyConfigOverrideModeRuntimeJson(configJson, overrideJson, subHostsJson, primaryTag, mode string) (string, error) {
	return applyConfigOverrideMode(configJson, overrideJson, subHostsJson, primaryTag, mode, true, nil)
}

func applyConfigOverrideMode(configJson, overrideJson, subHostsJson, primaryTag, mode string, allowMissingNodes bool, warnings *[]string) (string, error) {
	var cfg override.Config
	if overrideJson != "" {
		if err := json.Unmarshal([]byte(overrideJson), &cfg); err != nil {
			return "", E.Cause(err, "invalid override JSON")
		}
	}
	var subHosts map[string][]string
	if subHostsJson != "" {
		_ = json.Unmarshal([]byte(subHostsJson), &subHosts)
	}
	// A missing rule-set would otherwise be reduced to a warning and its rule
	// omitted. Keep unrelated compatibility warnings non-fatal.
	if !strings.EqualFold(mode, "GLOBAL") && !strings.EqualFold(mode, "DIRECT") {
		if tags := override.ExtractReferencedRuleSetTags(overrideJson); len(tags) > 0 {
			var base struct {
				Route struct {
					RuleSets []struct{ Tag string } `json:"rule_set"`
				} `json:"route"`
			}
			if err := json.Unmarshal([]byte(configJson), &base); err != nil {
				return "", err
			}
			loaded := make(map[string]bool, len(base.Route.RuleSets))
			for _, rs := range base.Route.RuleSets {
				loaded[strings.ToLower(strings.TrimSpace(rs.Tag))] = true
			}
			for _, tag := range tags {
				if !loaded[tag] {
					return "", fmt.Errorf("missing required override rule-set %q", tag)
				}
			}
		}
	}
	out, notes, err := override.ApplyForModeWithOptions(configJson, cfg, subHosts, primaryTag, mode, override.ApplyOptions{
		AllowMissingNodeTargets: allowMissingNodes,
	})
	if warnings != nil {
		*warnings = notes
	}
	if err != nil {
		return "", err
	}
	return out, nil
}

// CheckGroupInjections validates the editor draft against compiled membership.
// Runtime startup keeps unrelated subscription-scoped drafts dormant.
func CheckGroupInjections(configJson, overrideJson string) error {
	if strings.TrimSpace(overrideJson) == "" {
		return nil
	}
	var cfg override.Config
	if err := json.Unmarshal([]byte(overrideJson), &cfg); err != nil {
		return err
	}
	if !cfg.Enabled || len(cfg.AppendNodeGroups) == 0 {
		return nil
	}
	var root map[string]any
	if err := json.Unmarshal([]byte(configJson), &root); err != nil {
		return err
	}
	if warnings := override.InjectionWarnings(root, cfg.AppendNodeGroups); len(warnings) > 0 {
		return fmt.Errorf("%s", warnings[0])
	}
	return nil
}

// GetStatsJson returns live traffic totals (split into proxy & direct), active connection count,
// log count, and STW-free Go runtime memory stats.
func GetStatsJson() string {
	maybeExpandGoMemoryLimit()
	instanceMu.RLock()
	running := mainBox != nil
	tracker := mainTracker
	instanceMu.RUnlock()

	stats := CoreStats{
		Running:     running,
		MemoryBytes: readMemoryUsageBytes(),
		Goroutines:  runtime.NumGoroutine(),
		LogCount:    globalLogHub.Count(),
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
	data, _ := json.Marshal(stats)
	return string(data)
}

// GetConnectionsJson returns a JSON array of active tracked connections.
func GetConnectionsJson() string {
	instanceMu.RLock()
	tracker := mainTracker
	instanceMu.RUnlock()
	if tracker == nil {
		return "[]"
	}
	return tracker.ConnectionsJson()
}

// DrainAppTrafficJson atomically drains incremental per-app traffic deltas since the previous drain.
func DrainAppTrafficJson() string {
	instanceMu.RLock()
	tracker := mainTracker
	instanceMu.RUnlock()
	if tracker == nil {
		return "[]"
	}
	return tracker.DrainAppTrafficJson()
}

// DrainDomainTrafficJson atomically drains incremental root-domain traffic deltas since the previous drain.
func DrainDomainTrafficJson() string {
	instanceMu.RLock()
	tracker := mainTracker
	instanceMu.RUnlock()
	if tracker == nil {
		return "[]"
	}
	return tracker.DrainDomainTrafficJson()
}

// CloseConnection closes a specific tracked connection by its UUID string.
func CloseConnection(id string) bool {
	instanceMu.RLock()
	tracker := mainTracker
	instanceMu.RUnlock()
	if tracker == nil {
		return false
	}
	return tracker.CloseByID(id)
}

// CloseAllConnections forcefully closes every tracked active connection.
func CloseAllConnections() {
	instanceMu.RLock()
	tracker := mainTracker
	instanceMu.RUnlock()
	if tracker != nil {
		tracker.CloseAll()
	}
}

// CloseDirectIpv6Connections closes only active direct-outbound connections targeting IPv6
// addresses (leaving healthy IPv4 and proxied connections untouched when IPv6 disappears
// in-place on the same physical network).
func CloseDirectIpv6Connections() int32 {
	instanceMu.RLock()
	tracker := mainTracker
	pool := mainDirectIPv6Pool
	instanceMu.RUnlock()
	closed := 0
	if tracker != nil {
		closed += tracker.CloseDirectIPv6()
	}
	if pool != nil {
		closed += pool.CloseAll()
	}
	return int32(closed)
}

// GetRecentLogsJson returns buffered log entries as a JSON array.
func GetRecentLogsJson() string {
	return globalLogHub.RecentJson()
}

// ClearLogs clears the in-memory log ring buffer.
func ClearLogs() {
	globalLogHub.Clear()
}

// IsOutboundDirect reports whether the specified outbound/policy group currently resolves to direct.
func IsOutboundDirect(outboundTag string) bool {
	coreMu.Lock()
	inst := mainBox
	coreMu.Unlock()
	return coreruntime.IsOutboundDirect(inst, outboundTag)
}

// HttpGetViaOutbound performs an HTTP GET directly through the given outbound/policy group tag.
func HttpGetViaOutbound(outboundTag string, rawURL string, timeoutMs int32) (string, error) {
	coreMu.Lock()
	inst := mainBox
	coreMu.Unlock()
	if inst == nil {
		return "", errors.New("core is not running")
	}
	return coreruntime.HttpGetViaOutbound(context.Background(), inst, outboundTag, rawURL, int(timeoutMs))
}

var errNoOutbound = errors.New("outbound not found")
