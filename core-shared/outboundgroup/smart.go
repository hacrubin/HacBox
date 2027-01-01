package outboundgroup

import (
	"cmp"
	"container/list"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"net"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/hacrubin/hacbox/core-shared/topology"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/urltest"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
	"golang.org/x/net/publicsuffix"
)

const TypeSmart = "smart"
const smartIdle = 15 * time.Minute
const maxSites = 512
const minRateSampleBytes = 32 << 10
const lossCostMs = 1200
const cooldownCostMs = 100000
const smartProbeTimeout = 5 * time.Second
const smartColdProbeTimeout = 3500 * time.Millisecond
const smartMetricTauSec = 300.0
const maxDialSampleMs = 3000.0
const maxTtfbSampleMs = 3000.0
const maxTtfbAcceptMs = 10000.0
const maxRateBytesPerSec = 200 * 1024 * 1024
const minRateTransferDur = 10 * time.Millisecond
const neutralSpeedCost = 300.0
const unprobedSeedBaseMs = 1500.0
const unprobedMeanMs = 3000.0
const coldStartSettleWindow = 260 * time.Millisecond
const maxHedgeInFlight = 3
const chainHedgeInterval = 350 * time.Millisecond
const smartCacheKeyPrefix = "hacbox:smart:v1:"
const smartCacheMaxAge = 24 * time.Hour
const smartCachePersistMinInterval = 30 * time.Second
const maxPersistedSmartDelays = 16
const udpBlackholeTimeout = 2 * time.Second
const udpRetransmitBlackholeTimeout = 2500 * time.Millisecond
const recentFailureWindow = 30 * time.Second
const smartOutageCanaryCount = 3
const smartDownlinkEpochInterval = int64(time.Second)
const minPriorityBoost = 0.1
const maxPriorityBoost = 10.0

var smartOutageBackoff = []time.Duration{
	15 * time.Second,
	30 * time.Second,
	60 * time.Second,
	120 * time.Second,
	300 * time.Second,
}

// SmartOptions describes a local set of real proxy outbounds and its scoring policy.
type SmartOptions struct {
	Outbounds     []string                    `json:"outbounds"`
	Names         map[string]string           `json:"names"`
	InitialDelays map[string]int              `json:"initialDelays,omitempty"`
	Settings      topology.SmartCompileConfig `json:"settings"`
	URL           string                      `json:"url"`
}

type smartPersistedState struct {
	Primary   string           `json:"p,omitempty"`
	Delays    map[string]int   `json:"d,omitempty"`
	SavedAt   int64            `json:"t,omitempty"` // latest sample, also used by older single-timestamp entries
	SampledAt map[string]int64 `json:"a,omitempty"`
}

type smartNode struct {
	// A ranked dial or queued probe can outlive membership in s.nodes.
	removed atomic.Bool
	adapter.Outbound
	boost                  float64
	seedDelay              float64 // unverified historical hint (cache.db or InitialDelays)
	probeFailed            bool    // last probe failed, until a newer sample arrives
	samples                [6]float64
	next, count            int
	sampled                time.Time
	dial, ttfb, rate, loss float64
	dialAt, ttfbAt, rateAt time.Time
	updated, coolUntil     time.Time
	failures               int
	hasFailures            atomic.Bool
}

type siteEntry struct {
	key, pin string
	until    time.Time
	blocked  map[string]time.Time
}

// Smart chooses a proxy at dial time so it can use the destination site.
type Smart struct {
	outbound.Adapter
	ctx                  context.Context
	cancel               context.CancelFunc
	logger               log.Logger
	opts                 SmartOptions
	weights              [3]float64
	history              *urltest.HistoryStorage
	cache                adapter.CacheFile
	pause                pause.Manager
	nodes                []*smartNode
	mu                   sync.Mutex
	primary              string
	cacheMu              sync.Mutex // serializes snapshots and writes without holding mu during disk I/O
	lastPersistedPrimary string
	lastPersistAt        time.Time
	hasPersistedCache    bool
	activeLeaf           atomic.Pointer[string]
	probeCancel          context.CancelFunc
	probeSeq             uint64
	sites                map[string]*list.Element
	lru                  list.List
	recent               []dialFailure
	okEpoch              atomic.Uint64
	lastOkEpochBumpNs    atomic.Int64
	inTotalOutage        bool
	inOutageAtomic       atomic.Bool
	canaryOffset         int
	outageStreak         int
	outageUntil          time.Time
	outageBackoff        []time.Duration
	lastAllFailedKey     string
	lastAllFailedTags    []string
	lastAllFailedPin     string
	lastAllFailedUntil   time.Time
	lastAllFailedAt      time.Time
	lastAllFailedEpoch   uint64
	netGen               atomic.Uint64
	lastActive           atomic.Int64
	lastProbeAt          atomic.Int64
	wake                 chan struct{}
	manualProbe          atomic.Bool
	powerCh              chan struct{}
	checking             atomic.Bool
	wg                   sync.WaitGroup
}
type dialFailure struct {
	tag, key       string
	at             time.Time
	okEpoch        uint64
	outageEvidence bool
}

var _ adapter.Outbound = (*Smart)(nil)
var _ adapter.InterfaceUpdateListener = (*Smart)(nil)
var _ adapter.Referrer = (*Smart)(nil)

func smartWeights(cfg topology.SmartCompileConfig) [3]float64 {
	switch cfg.Strategy {
	case "low_latency":
		return [3]float64{.75, .2, .05}
	case "stability":
		return [3]float64{.2, .75, .05}
	case "throughput":
		return [3]float64{.15, .2, .65}
	case "custom":
		w := [3]float64{float64(max(0, cfg.LatencyWeight)), float64(max(0, cfg.StabilityWeight)), float64(max(0, cfg.ThroughputWeight))}
		if total := w[0] + w[1] + w[2]; total > 0 {
			for i := range w {
				w[i] /= total
			}
			return w
		}
	}
	return [3]float64{.45, .4, .15}
}

func priorityFactors(rules string, names map[string]string) map[string]float64 {
	result := map[string]float64{}
	for _, raw := range strings.Split(rules, ";") {
		re, mult, ok := topology.ParseSmartPriority(raw)
		if !ok {
			continue
		}
		mult = min(maxPriorityBoost, max(minPriorityBoost, mult))
		for tag, name := range names {
			if _, matched := result[tag]; matched {
				continue
			}
			if re.MatchString(name) {
				result[tag] = mult
			}
		}
	}
	return result
}

// NewSmart creates a destination-aware outbound, deliberately not an OutboundGroup.
func NewSmart(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, opts SmartOptions) (adapter.Outbound, error) {
	if len(opts.Outbounds) == 0 {
		return nil, errors.New("smart: no proxy candidates")
	}
	ctx, cancel := context.WithCancel(ctx)
	return &Smart{Adapter: outbound.NewAdapter(TypeSmart, tag, []string{N.NetworkTCP, N.NetworkUDP}, opts.Outbounds), ctx: ctx, cancel: cancel, opts: opts, weights: smartWeights(opts.Settings), logger: logger, sites: make(map[string]*list.Element), wake: make(chan struct{}, 1), powerCh: make(chan struct{}, 1)}, nil
}

func (s *Smart) cacheKey() string {
	return smartCacheKeyPrefix + s.Tag()
}

func (s *Smart) loadPersistedState(now time.Time) (smartPersistedState, bool) {
	if s.cache == nil {
		return smartPersistedState{}, false
	}
	raw := strings.TrimSpace(s.cache.LoadSelected(s.cacheKey()))
	if raw == "" {
		return smartPersistedState{}, false
	}
	var state smartPersistedState
	if err := json.Unmarshal([]byte(raw), &state); err != nil {
		return smartPersistedState{}, true
	}
	if len(state.SampledAt) == 0 {
		saved := time.Unix(state.SavedAt, 0)
		if state.SavedAt <= 0 || saved.After(now) || now.Sub(saved) > smartCacheMaxAge {
			return smartPersistedState{}, true
		}
	}
	return state, true
}

func (s *Smart) persistState(force bool) {
	if s.cache == nil {
		return
	}
	// Take the snapshot after acquiring cacheMu. A concurrent clear or reset
	// therefore always commits after any write that observed the old samples.
	s.cacheMu.Lock()
	defer s.cacheMu.Unlock()
	now := time.Now()
	s.mu.Lock()
	if !force && s.primary == s.lastPersistedPrimary && now.Sub(s.lastPersistAt) < smartCachePersistMinInterval {
		s.mu.Unlock()
		return
	}
	type entry struct {
		tag     string
		delay   int
		sampled int64
		live    bool
	}
	primary := s.primary
	var entries []entry
	for _, n := range s.nodes {
		if n.probeFailed || now.Before(n.coolUntil) || n.sampled.IsZero() || n.sampled.After(now) || now.Sub(n.sampled) > smartCacheMaxAge {
			continue
		}
		delay := int(math.Round(n.meanDelay()))
		if delay > 0 && delay < 10000 {
			entries = append(entries, entry{n.Tag(), delay, n.sampled.Unix(), n.count > 0})
		}
	}
	s.mu.Unlock()

	raw := ""
	if len(entries) > 0 {
		slices.SortStableFunc(entries, func(a, b entry) int {
			if a.live != b.live {
				if a.live {
					return -1
				}
				return 1
			}
			if a.tag == primary && b.tag != primary {
				return -1
			}
			if b.tag == primary && a.tag != primary {
				return 1
			}
			return cmp.Compare(a.delay, b.delay)
		})
		entries = entries[:min(len(entries), maxPersistedSmartDelays)]
		primary = entries[0].tag
		state := smartPersistedState{
			Primary:   primary,
			Delays:    make(map[string]int, len(entries)),
			SampledAt: make(map[string]int64, len(entries)),
		}
		for _, e := range entries {
			state.Delays[e.tag] = e.delay
			state.SampledAt[e.tag] = e.sampled
			state.SavedAt = max(state.SavedAt, e.sampled)
		}
		payload, err := json.Marshal(state)
		if err != nil {
			return
		}
		raw = string(payload)
	} else {
		if !s.hasPersistedCache {
			return
		}
		primary = ""
	}
	if s.cache.StoreSelected(s.cacheKey(), raw) == nil {
		s.lastPersistedPrimary = primary
		s.lastPersistAt = now
		s.hasPersistedCache = raw != ""
	}
}

func (s *Smart) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	switch stage {
	case adapter.StartStateStart:
		s.history = service.PtrFromContext[urltest.HistoryStorage](s.ctx)
		if s.history == nil {
			return errors.New("smart: missing URL test history")
		}
		s.cache = service.FromContext[adapter.CacheFile](s.ctx)
		s.pause = service.FromContext[pause.Manager](s.ctx)
		manager := service.FromContext[adapter.OutboundManager](s.ctx)
		factors := priorityFactors(s.opts.Settings.PriorityRules, s.opts.Names)
		now := time.Now()
		persisted, hasPersisted := s.loadPersistedState(now)
		s.lastPersistedPrimary = persisted.Primary
		s.hasPersistedCache = hasPersisted
		for _, tag := range s.opts.Outbounds {
			ob, ok := manager.Outbound(tag)
			if !ok || ob.Type() == "direct" || ob.Type() == "block" || ob.Type() == "shadowtls" || ob == s {
				return fmt.Errorf("smart: invalid candidate %s", tag)
			}
			boost := factors[tag]
			if boost == 0 {
				boost = 1
			}
			node := &smartNode{Outbound: ob, boost: boost}
			// Cached measurements retain their age, but are hints on a new network.
			stamp := persisted.SampledAt[tag]
			if stamp == 0 {
				stamp = persisted.SavedAt
			}
			sampled := time.Unix(stamp, 0)
			if d := persisted.Delays[tag]; d > 0 && d < 10000 && stamp > 0 && !sampled.After(now) && now.Sub(sampled) <= smartCacheMaxAge {
				node.seedDelay = float64(d)
				node.sampled = sampled
				if tag == persisted.Primary {
					s.primary = tag
				}
			} else if d := s.opts.InitialDelays[tag]; d > 0 && d < 10000 {
				node.seedDelay = float64(d)
			}
			s.nodes = append(s.nodes, node)
		}
		if len(s.nodes) > 0 {
			s.mu.Lock()
			s.recomputePrimaryLocked(now)
			s.mu.Unlock()
		}
	case adapter.StartStateStarted:
		s.lastActive.Store(time.Now().UnixNano())
		s.wg.Add(1)
		go s.probeLoop()
		scope.Add(s.Close)
	}
	return nil
}

func (s *Smart) Close() error {
	// Serialize cancellation with the initial dial registration. Each dial
	// remains registered while adding its own hedged workers.
	s.mu.Lock()
	if s.probeCancel != nil {
		s.probeCancel()
		s.probeCancel = nil
	}
	s.cancel()
	s.mu.Unlock()
	s.wg.Wait()
	s.persistState(true)
	return nil
}

func (s *Smart) setActiveLeaf(tag string) {
	if prev := s.activeLeaf.Load(); prev != nil && *prev == tag {
		return
	}
	t := tag
	s.activeLeaf.Store(&t)
	BumpGroupsRevision()
}

// ActiveLeaf returns the cached primary leaf tag via a lock-free atomic read.
func (s *Smart) ActiveLeaf() string {
	if p := s.activeLeaf.Load(); p != nil && *p != "" {
		return *p
	}
	return s.NowTag()
}

func (s *Smart) recomputePrimaryLocked(now time.Time) bool {
	revBefore := GroupsRevision()
	nodes, _, _ := s.rankLocked("", N.NetworkTCP, now)
	if len(nodes) > 0 {
		s.setActiveLeaf(nodes[0].Tag())
	} else {
		s.setActiveLeaf("")
	}
	return GroupsRevision() != revBefore
}

func (s *Smart) cancelInFlightProbe() {
	s.mu.Lock()
	cancel := s.probeCancel
	s.probeCancel = nil
	s.mu.Unlock()
	if cancel != nil {
		cancel()
	}
}

// rescheduleProbe wakes the timer after a power change, passive failure, or traffic recovery.
func (s *Smart) rescheduleProbe() {
	select {
	case s.powerCh <- struct{}{}:
	default:
	}
}

func (s *Smart) References() ([]string, []string) { return s.All(), nil }
func (s *Smart) All() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return slices.Clone(s.opts.Outbounds)
}
func (s *Smart) NowTag() string {
	nodes, _, _ := s.rank("", "tcp")
	if len(nodes) > 0 {
		return nodes[0].Tag()
	}
	return ""
}
func (s *Smart) ResolvedTag() string { return s.NowTag() }
func (s *Smart) InterfaceUpdated(context.Context) {
	s.reset(false)
	if IsScreenInteractive() && time.Since(time.Unix(0, s.lastActive.Load())) < smartIdle {
		s.requestProbe()
	}
}

// ResetStats discards learned scores, site pins, cached history delays, and in-flight
// measurements, then immediately schedules a fresh probe.
func (s *Smart) ResetStats() {
	s.reset(true)
	s.ProbeNow()
}

func (s *Smart) reset(all bool) {
	s.mu.Lock()
	s.netGen.Add(1)
	if s.probeCancel != nil {
		s.probeCancel()
		s.probeCancel = nil
	}
	s.primary = ""
	s.lastProbeAt.Store(0)
	clear(s.sites)
	s.lru.Init()
	s.recent = nil
	s.clearOutageLocked()
	var clearedTags []string
	for _, n := range s.nodes {
		n.coolUntil = time.Time{}
		n.failures = 0
		n.hasFailures.Store(false)
		n.probeFailed = false
		if all {
			n.clearDelay()
			n.dial = 0
			n.dialAt = time.Time{}
			n.ttfb = 0
			n.ttfbAt = time.Time{}
			n.rate = 0
			n.rateAt = time.Time{}
			n.loss = 0
			n.updated = time.Time{}
			clearedTags = append(clearedTags, n.Tag())
		} else if n.count > 0 {
			// Keep sampled so history from before the switch stays unverified.
			n.seedDelay = n.meanDelay()
			n.count = 0
			n.next = 0
		}
	}
	if all && s.history != nil && len(clearedTags) > 0 {
		s.history.UpdateURLTestHistory(nil, clearedTags)
	}
	s.recomputePrimaryLocked(time.Now())
	s.mu.Unlock()
	if all {
		s.persistState(true)
	}
	BumpGroupsRevision()
	if all && s.history != nil && len(clearedTags) > 0 {
		s.history.NotifyUpdated()
	}
}

// RemoveCandidates prunes deleted outbound tags from the live Smart pool without
// restarting sing-box. Returns false if removal would leave no candidates.
func (s *Smart) RemoveCandidates(tags []string) bool {
	if len(tags) == 0 {
		return true
	}
	drop := make(map[string]bool, len(tags))
	for _, t := range tags {
		if t != "" {
			drop[t] = true
		}
	}
	if len(drop) == 0 {
		return true
	}
	s.mu.Lock()
	kept := make([]*smartNode, 0, len(s.nodes))
	removed := make([]string, 0, len(drop))
	for _, n := range s.nodes {
		if drop[n.Tag()] {
			removed = append(removed, n.Tag())
			continue
		}
		kept = append(kept, n)
	}
	if len(kept) == 0 {
		s.mu.Unlock()
		return false
	}
	if len(removed) == 0 {
		s.mu.Unlock()
		return true
	}
	for _, n := range s.nodes {
		if drop[n.Tag()] {
			n.removed.Store(true)
		}
	}
	s.nodes = kept
	nextOutbounds := make([]string, 0, len(kept))
	for _, n := range kept {
		nextOutbounds = append(nextOutbounds, n.Tag())
	}
	s.opts.Outbounds = nextOutbounds
	if drop[s.primary] {
		s.primary = ""
	}
	for _, e := range s.sites {
		site := e.Value.(*siteEntry)
		if drop[site.pin] {
			site.pin = ""
		}
		for _, tag := range removed {
			delete(site.blocked, tag)
		}
	}
	if s.history != nil {
		s.history.UpdateURLTestHistory(nil, removed)
	}
	s.recomputePrimaryLocked(time.Now())
	s.mu.Unlock()
	s.persistState(true)
	BumpGroupsRevision()
	if s.history != nil {
		s.history.NotifyUpdated()
	}
	return true
}

// RecordExternalDelay propagates a manual single-node test result (including 0ms failure)
// into Smart's in-memory node metrics immediately.
func (s *Smart) RecordExternalDelay(tag string, delayMs int, h *adapter.URLTestHistory) {
	s.mu.Lock()
	matched := false
	for _, n := range s.nodes {
		if n.Tag() != tag {
			continue
		}
		matched = true
		if delayMs > 0 && h != nil {
			n.sample(h)
			n.recover()
			if s.clearOutageLocked() {
				s.rescheduleProbe()
			}
		} else {
			n.clearDelay()
			n.probeFailed = true
			n.penalize(time.Now())
			if s.primary == tag {
				s.primary = ""
			}
		}
		break
	}
	if matched {
		s.recomputePrimaryLocked(time.Now())
	}
	s.mu.Unlock()
	if matched {
		BumpGroupsRevision()
	}
}

// ClearDelays clears cached probe samples for tags whose latency results were manually cleared.
func (s *Smart) ClearDelays(tags []string) {
	if len(tags) == 0 {
		return
	}
	clearSet := make(map[string]bool, len(tags))
	for _, t := range tags {
		if t != "" {
			clearSet[t] = true
		}
	}
	if len(clearSet) == 0 {
		return
	}
	s.mu.Lock()
	cleared := false
	for _, n := range s.nodes {
		if clearSet[n.Tag()] {
			n.clearDelay()
			cleared = true
		}
	}
	if cleared {
		s.recomputePrimaryLocked(time.Now())
	}
	s.mu.Unlock()
	if cleared {
		s.persistState(true)
		BumpGroupsRevision()
	}
}

func (s *Smart) outageBackoffDelay(streak int) time.Duration {
	schedule := s.outageBackoff
	if len(schedule) == 0 {
		schedule = smartOutageBackoff
	}
	idx := min(max(streak-1, 0), len(schedule)-1)
	return schedule[idx]
}

func (s *Smart) enterTotalOutageLocked(now time.Time, escalate bool) {
	schedule := s.outageBackoff
	if len(schedule) == 0 {
		schedule = smartOutageBackoff
	}
	s.inTotalOutage = true
	s.inOutageAtomic.Store(true)
	if escalate || s.outageStreak == 0 {
		s.outageStreak = min(s.outageStreak+1, len(schedule))
		s.outageUntil = now.Add(s.outageBackoffDelay(s.outageStreak))
		if !escalate {
			// Recheck the deadline without forcing a scan if traffic has already resumed.
			s.rescheduleProbe()
		}
	}
	if s.lastAllFailedKey != "" && len(s.lastAllFailedTags) > 0 {
		if e := s.sites[s.lastAllFailedKey]; e != nil {
			site := e.Value.(*siteEntry)
			for _, tag := range s.lastAllFailedTags {
				delete(site.blocked, tag)
			}
			if site.pin == "" && s.lastAllFailedPin != "" && now.Before(s.lastAllFailedUntil) {
				site.pin = s.lastAllFailedPin
				site.until = s.lastAllFailedUntil
			}
		}
		s.lastAllFailedKey = ""
		s.lastAllFailedTags = nil
		s.lastAllFailedPin = ""
		s.lastAllFailedUntil = time.Time{}
		s.lastAllFailedAt = time.Time{}
		s.lastAllFailedEpoch = 0
	}
}

func (s *Smart) clearOutageLocked() bool {
	s.okEpoch.Add(1)
	s.lastOkEpochBumpNs.Store(time.Now().UnixNano())
	s.lastAllFailedKey = ""
	s.lastAllFailedTags = nil
	s.lastAllFailedPin = ""
	s.lastAllFailedUntil = time.Time{}
	s.lastAllFailedAt = time.Time{}
	s.lastAllFailedEpoch = 0
	wasOutage := s.inTotalOutage
	s.inTotalOutage = false
	s.inOutageAtomic.Store(false)
	s.canaryOffset = 0
	s.outageStreak = 0
	s.outageUntil = time.Time{}
	if wasOutage {
		s.recent = nil
	}
	return wasOutage
}

func (s *Smart) markDownlinkProgress(gen uint64, nowNs int64, firstByte bool) {
	if gen != s.netGen.Load() || s.ctx.Err() != nil {
		return
	}
	if firstByte {
		s.okEpoch.Add(1)
		s.lastOkEpochBumpNs.Store(nowNs)
		return
	}
	prev := s.lastOkEpochBumpNs.Load()
	if nowNs-prev >= smartDownlinkEpochInterval && s.lastOkEpochBumpNs.CompareAndSwap(prev, nowNs) {
		s.okEpoch.Add(1)
	}
}

func (s *Smart) nextProbeWait(interval time.Duration) time.Duration {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.inTotalOutage {
		return interval
	}
	if !s.outageUntil.IsZero() {
		if rem := time.Until(s.outageUntil); rem > 0 {
			return rem
		}
	}
	return s.outageBackoffDelay(max(1, s.outageStreak))
}

func isTimeoutLikeErr(err error) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return true
	}
	var netErr net.Error
	return errors.As(err, &netErr) && netErr.Timeout()
}

// ProbeNow schedules a manual measurement, coalescing simultaneous requests.
func (s *Smart) ProbeNow() {
	s.lastActive.Store(time.Now().UnixNano())
	s.manualProbe.Store(true)
	s.requestProbe()
}

func (s *Smart) requestProbe() {
	select {
	case s.wake <- struct{}{}:
	default:
	}
}
func (s *Smart) touch() {
	now := time.Now()
	if now.Sub(time.Unix(0, s.lastActive.Swap(now.UnixNano()))) >= smartIdle {
		if IsScreenInteractive() {
			s.requestProbe()
		}
	}
}
func (s *Smart) probeLoop() {
	defer s.wg.Done()
	interval := time.Duration(max(60, s.opts.Settings.ProbeIntervalSec)) * time.Second
	if s.opts.Settings.ProbeIntervalSec <= 0 {
		interval = 5 * time.Minute
	}
	timer := time.NewTicker(interval)
	defer timer.Stop()
	var tickerMu sync.Mutex
	stopTicker := func() {
		tickerMu.Lock()
		timer.Stop()
		tickerMu.Unlock()
	}
	resetTicker := func(d time.Duration) {
		if d <= 0 {
			d = interval
		}
		tickerMu.Lock()
		if IsScreenInteractive() && (s.pause == nil || !s.pause.IsPaused()) {
			timer.Reset(d)
		} else {
			timer.Stop()
		}
		tickerMu.Unlock()
	}
	if !IsScreenInteractive() || (s.pause != nil && s.pause.IsPaused()) {
		stopTicker()
	}
	if s.pause != nil {
		pauseReg := s.pause.RegisterCallback(func(event int) {
			switch event {
			case pause.EventDevicePaused, pause.EventNetworkPause:
				stopTicker()
				s.cancelInFlightProbe()
			case pause.EventDeviceWake, pause.EventNetworkWake:
				s.rescheduleProbe()
			}
		})
		defer s.pause.UnregisterCallback(pauseReg)
	}
	screenReg := registerScreenListener(func(active bool) {
		if !active {
			stopTicker()
			s.cancelInFlightProbe()
		} else {
			s.rescheduleProbe()
		}
	})
	defer unregisterScreenListener(screenReg)

	if IsScreenInteractive() {
		s.ProbeNow()
	}
	for {
		manual := false
		reschedule := false
		select {
		case <-s.ctx.Done():
			return
		case <-s.wake:
			manual = s.manualProbe.Swap(false)
		case <-s.powerCh:
			reschedule = true
		case <-timer.C:
		}
		if s.pause != nil {
			s.pause.WaitActiveContext(s.ctx)
		}
		if s.ctx.Err() != nil {
			return
		}
		if !manual && !IsScreenInteractive() {
			stopTicker()
			continue
		}
		if reschedule {
			if time.Since(time.Unix(0, s.lastActive.Load())) >= smartIdle {
				stopTicker()
				continue
			}
			s.mu.Lock()
			outageRemaining := time.Duration(0)
			inOutage := s.inTotalOutage
			if inOutage {
				outageRemaining = time.Until(s.outageUntil)
			}
			s.mu.Unlock()
			if outageRemaining > 0 {
				resetTicker(outageRemaining)
				continue
			}
			lastProbeNs := s.lastProbeAt.Load()
			if !inOutage && lastProbeNs > 0 {
				elapsed := time.Since(time.Unix(0, lastProbeNs))
				if elapsed < interval {
					resetTicker(interval - elapsed)
					continue
				}
			}
		}
		if time.Since(time.Unix(0, s.lastActive.Load())) >= smartIdle {
			stopTicker()
			continue
		}
		s.probeWithMode(s.ctx, manual)
		resetTicker(s.nextProbeWait(interval))
	}
}

func (s *Smart) probe(ctx context.Context) {
	s.probeWithMode(ctx, false)
}

// probeWithMode measures all candidates with a bounded per-node timeout, cancelling
// immediately on InterfaceUpdated/ResetStats/DevicePause/ScreenOff/Close and
// publishing healthy samples progressively while respecting netGen so cold start
// and network switches never wait 15-45s on dead nodes.
func (s *Smart) probeWithMode(ctx context.Context, manual bool) {
	if s.checking.Swap(true) {
		return
	}
	defer s.checking.Store(false)

	s.mu.Lock()
	nowStart := time.Now()
	if ctx.Err() != nil || s.ctx.Err() != nil || (s.pause != nil && s.pause.IsPaused()) || (!manual && !IsScreenInteractive()) {
		s.mu.Unlock()
		return
	}
	if !manual && s.inTotalOutage && nowStart.Before(s.outageUntil) {
		s.mu.Unlock()
		return
	}
	probeCtx, probeCancel := context.WithCancel(ctx)
	s.probeCancel = probeCancel
	s.probeSeq++
	mySeq := s.probeSeq
	gen := s.netGen.Load()
	wasInOutage := s.inTotalOutage
	startEpoch := s.okEpoch.Load()
	// Count the next packet even on a long-lived stream with a recent epoch bump.
	s.lastOkEpochBumpNs.Store(0)
	// Determine whether we are in a cold start (no live-verified incumbent in this session/network)
	// so we can batch-commit fast responses once after a brief settle window instead of flipping
	// the active primary node on every individual goroutine completion.
	coldStart := s.primary == ""
	if !coldStart {
		for _, n := range s.nodes {
			if n.Tag() == s.primary {
				coldStart = n.count == 0
				break
			}
		}
	}
	type probeItem struct {
		node     *smartNode
		tier     int
		priority float64
	}
	ordered := make([]probeItem, len(s.nodes))
	for i, n := range s.nodes {
		tier := 2
		prio := unprobedMeanMs
		switch {
		case n.Tag() == s.primary:
			tier = 0
			prio = n.scoreFor(s.weights, nowStart, wasInOutage)
		case nowStart.Before(n.coolUntil) || n.hasFailures.Load() || (n.probeFailed && !wasInOutage):
			tier = 3
			prio = n.scoreFor(s.weights, nowStart, wasInOutage)
		case n.count > 0 || n.seedDelay > 0:
			tier = 1
			prio = n.scoreFor(s.weights, nowStart, wasInOutage)
		}
		ordered[i] = probeItem{node: n, tier: tier, priority: prio}
	}
	slices.SortStableFunc(ordered, func(a, b probeItem) int {
		if c := cmp.Compare(a.tier, b.tier); c != 0 {
			return c
		}
		return cmp.Compare(a.priority, b.priority)
	})
	nodes := make([]*smartNode, len(ordered))
	for i, item := range ordered {
		nodes[i] = item.node
	}
	canary := wasInOutage && !manual && len(nodes) > smartOutageCanaryCount
	if canary {
		// Keep the two preferred exits and rotate the last slot through the rest.
		const slot = smartOutageCanaryCount - 1
		s.canaryOffset = (s.canaryOffset + 1) % (len(nodes) - slot)
		i := slot + s.canaryOffset
		nodes[slot], nodes[i] = nodes[i], nodes[slot]
	}
	s.mu.Unlock()

	defer func() {
		s.mu.Lock()
		if s.probeSeq == mySeq {
			s.probeCancel = nil
		}
		s.mu.Unlock()
		probeCancel()
	}()

	if len(nodes) == 0 {
		return
	}
	link := strings.TrimSpace(s.opts.URL)
	if link == "" {
		link = defaultGroupProbeURL
	}
	maxConc := 10
	probeTimeout := smartProbeTimeout
	if coldStart {
		maxConc = 16
		probeTimeout = smartColdProbeTimeout
	}

	var (
		// Probe results are updated under s.mu until each wave's wg.Wait returns.
		failedNodes []*smartNode
		allTimedOut = true
		hadSuccess  bool
		settleTimer *time.Timer
		settled     chan struct{}
	)
	runWave := func(wave []*smartNode, conc int, timeout time.Duration) {
		if len(wave) == 0 {
			return
		}
		sem := make(chan struct{}, min(max(1, conc), len(wave)))
		var wg sync.WaitGroup
	waveLoop:
		for _, n := range wave {
			// Acquire semaphore before spawning so wave 1 strictly dispatches nodes in
			// priority order (primary -> warm/seeded -> unprobed -> cooldown/failed)
			// instead of letting the Go scheduler LIFO-scramble goroutines.
			select {
			case sem <- struct{}{}:
			case <-probeCtx.Done():
				break waveLoop
			}
			if n.removed.Load() {
				<-sem
				continue
			}
			n := n
			wg.Add(1)
			go func() {
				defer wg.Done()
				defer func() { <-sem }()
				if n.removed.Load() {
					return
				}
				delay, err := ProbeDialerBounded(probeCtx, s.ctx, link, n.Outbound, timeout)
				if probeCtx.Err() != nil || s.ctx.Err() != nil || s.netGen.Load() != gen {
					return
				}
				if err != nil || delay == 0 {
					if s.logger != nil && err != nil {
						s.logger.Debug("smart outbound ", n.Tag(), " unavailable: ", err)
					}
					s.mu.Lock()
					if !n.removed.Load() && s.netGen.Load() == gen && probeCtx.Err() == nil && s.ctx.Err() == nil {
						failedNodes = append(failedNodes, n)
						allTimedOut = allTimedOut && isTimeoutLikeErr(err)
						n.probeFailed = true
						if hadSuccess && s.primary == n.Tag() {
							s.recomputePrimaryLocked(time.Now())
						}
					}
					s.mu.Unlock()
					return
				}
				if s.logger != nil {
					s.logger.Debug("smart outbound ", n.Tag(), " available: ", delay, "ms")
				}
				h := &adapter.URLTestHistory{Time: time.Now(), Delay: delay}
				s.mu.Lock()
				firstSuccess := false
				if !n.removed.Load() && s.netGen.Load() == gen && probeCtx.Err() == nil && s.ctx.Err() == nil {
					if s.history != nil {
						s.history.UpdateURLTestHistory(map[string]*adapter.URLTestHistory{n.Tag(): h}, nil)
					}
					n.sample(h)
					n.recover()
					firstSuccess = !hadSuccess
					hadSuccess = true
					if firstSuccess || s.inTotalOutage {
						s.clearOutageLocked()
					}
					// When failure won the race, release only the failed primary.
					// An unrelated failure should not shorten the cold-start window.
					if firstSuccess && slices.ContainsFunc(failedNodes, func(f *smartNode) bool { return f.probeFailed && f.Tag() == s.primary }) {
						s.recomputePrimaryLocked(time.Now())
					}
				}
				s.mu.Unlock()
				if firstSuccess && coldStart {
					// Only the first successful worker arms the timer. The round joins
					// the callback before returning so it cannot outlive the cache.
					settled = make(chan struct{})
					settleTimer = time.AfterFunc(coldStartSettleWindow, func() {
						defer close(settled)
						s.mu.Lock()
						if s.netGen.Load() != gen || probeCtx.Err() != nil || s.ctx.Err() != nil {
							s.mu.Unlock()
							return
						}
						bumped := s.recomputePrimaryLocked(time.Now())
						s.mu.Unlock()
						s.persistState(false)
						if !bumped {
							BumpGroupsRevision()
						}
						if s.history != nil && s.netGen.Load() == gen {
							s.history.NotifyUpdated()
						}
					})
				}
			}()
		}
		wg.Wait()
	}

	if canary {
		runWave(nodes[:smartOutageCanaryCount], smartOutageCanaryCount, smartColdProbeTimeout)
		if probeCtx.Err() == nil && s.ctx.Err() == nil && s.netGen.Load() == gen {
			s.mu.Lock()
			recovered := hadSuccess
			s.mu.Unlock()
			if recovered {
				runWave(nodes[smartOutageCanaryCount:], maxConc, probeTimeout)
			}
		}
	} else {
		runWave(nodes, maxConc, probeTimeout)
	}
	if settleTimer != nil && !settleTimer.Stop() {
		<-settled
	}

	if probeCtx.Err() != nil || s.ctx.Err() != nil || s.netGen.Load() != gen {
		return
	}
	now := time.Now()
	s.lastProbeAt.Store(now.UnixNano())
	bumped := false
	s.mu.Lock()
	if s.netGen.Load() == gen && probeCtx.Err() == nil && s.ctx.Err() == nil {
		var failedTags []string
		for _, n := range failedNodes {
			if n.removed.Load() || !n.probeFailed {
				continue
			}
			failedTags = append(failedTags, n.Tag())
			if hadSuccess {
				n.penalize(now)
			}
		}
		// A shared probe URL can fail even when client traffic is healthy.
		// Successful samples already updated the state when they arrived.
		if !hadSuccess && startEpoch == s.okEpoch.Load() {
			if allTimedOut && len(failedTags) >= 2 {
				s.enterTotalOutageLocked(now, true)
			} else if s.inTotalOutage && !allTimedOut {
				s.clearOutageLocked()
			}
		}
		if len(failedTags) > 0 && s.history != nil {
			s.history.UpdateURLTestHistory(nil, failedTags)
		}
		bumped = s.recomputePrimaryLocked(now)
	}
	s.mu.Unlock()
	s.persistState(!hadSuccess)
	if !bumped {
		BumpGroupsRevision()
	}
	if s.history != nil && s.netGen.Load() == gen {
		s.history.NotifyUpdated()
	}
}

func decayFactor(now, at time.Time) float64 {
	if at.IsZero() {
		return 0
	}
	age := now.Sub(at).Seconds()
	if age <= 0 {
		return 1
	}
	return math.Exp(-age / smartMetricTauSec)
}

func (n *smartNode) sample(h *adapter.URLTestHistory) {
	if h == nil || !h.Time.After(n.sampled) {
		return
	}
	n.probeFailed = false
	n.samples[n.next] = float64(h.Delay)
	n.next = (n.next + 1) % len(n.samples)
	n.count = min(n.count+1, len(n.samples))
	n.sampled = h.Time
}

func (n *smartNode) clearDelay() {
	n.seedDelay = 0
	n.count, n.next = 0, 0
	n.sampled = time.Time{}
	n.probeFailed = false
}

func (n *smartNode) meanDelay() float64 {
	if n.count == 0 {
		return n.seedDelay
	}
	var sum float64
	for _, r := range n.samples[:n.count] {
		sum += r
	}
	return sum / float64(n.count)
}

func (n *smartNode) score(w [3]float64, now time.Time) float64 {
	return n.scoreFor(w, now, false)
}

func (n *smartNode) scoreFor(w [3]float64, now time.Time, preserveSeed bool) float64 {
	mean, jitter := n.meanDelay(), 0.
	if n.count == 0 {
		if n.seedDelay > 0 && (!n.probeFailed || preserveSeed) {
			mean = unprobedSeedBaseMs + min(n.seedDelay, 1000.0)
		} else {
			mean = unprobedMeanMs
		}
	}
	for _, r := range n.samples[:n.count] {
		jitter += math.Abs(r - mean)
	}
	jitter /= float64(max(1, n.count))
	// Avoid self-penalizing active nodes against idle peers: normal proxy
	// handshakes and origin HTTPS TTFB stay within baseline headroom, while
	// severe excess latency degrades smoothly and decays back over time.
	if n.dial > 0 {
		if d := decayFactor(now, n.dialAt); d > 0 {
			dialMs := min(n.dial, maxDialSampleMs)
			if n.count == 0 {
				mean += (dialMs - mean) * 0.5 * d
			} else {
				baseline := max(mean*2.5, mean+120)
				if excess := dialMs - baseline; excess > 0 {
					mean += 0.25 * d * excess
				}
			}
		}
	}
	if n.ttfb > 0 {
		if d := decayFactor(now, n.ttfbAt); d > 0 {
			baseline := max(mean*3+250, 600)
			if excess := min(n.ttfb, maxTtfbSampleMs) - baseline; excess > 0 {
				mean += 0.15 * d * excess
			}
		}
	}
	loss := 0.
	if n.loss > 0 {
		loss = n.loss * decayFactor(now, n.updated)
	}
	speedCost := neutralSpeedCost
	if n.rate > 0 {
		effectiveRate := n.rate * decayFactor(now, n.rateAt)
		speedCost = neutralSpeedCost / (1 + effectiveRate/(1024*1024))
	}
	boost := min(maxPriorityBoost, max(minPriorityBoost, n.boost))
	cost := (w[0]*mean + w[1]*(jitter*2+loss*lossCostMs) + w[2]*speedCost) / boost
	if now.Before(n.coolUntil) {
		cost += cooldownCostMs
	}
	return cost
}

var backoff = []time.Duration{15, 30, 60, 120, 300}

func (n *smartNode) penalize(now time.Time) {
	n.failures = min(n.failures+1, len(backoff))
	n.hasFailures.Store(true)
	n.coolUntil = now.Add(backoff[n.failures-1] * time.Second)
}
func (n *smartNode) recover() {
	n.coolUntil = time.Time{}
	if n.failures > 0 {
		n.failures--
	}
	n.hasFailures.Store(n.failures > 0)
}
func ema(old, v float64) float64 {
	if old == 0 {
		return v
	}
	return old*.8 + v*.2
}

func (s *Smart) toleranceCost(n *smartNode) float64 {
	tolMs := float64(max(0, s.opts.Settings.ToleranceMs))
	if tolMs <= 0 {
		return 0
	}
	boost := 1.0
	if n != nil {
		boost = min(maxPriorityBoost, max(minPriorityBoost, n.boost))
	}
	return tolMs * max(s.weights[0], 0.15) / boost
}

func (s *Smart) hedgeDelay(n *smartNode) time.Duration {
	estMs := 160.0
	probed := false
	hasSeed := false
	if n != nil {
		s.mu.Lock()
		if n.count > 0 {
			estMs = n.meanDelay()
			probed = true
		} else if n.dial > 0 {
			estMs = min(n.dial, maxDialSampleMs)
		} else if n.seedDelay > 0 && !n.probeFailed {
			estMs = min(n.seedDelay, 600.0)
			hasSeed = true
		}
		s.mu.Unlock()
	}
	if !probed && !hasSeed && estMs <= 160.0 {
		return 280 * time.Millisecond
	}
	d := time.Duration(estMs*1.8) * time.Millisecond
	floor := 250 * time.Millisecond
	ceil := 600 * time.Millisecond
	if probed {
		floor = 220 * time.Millisecond
		ceil = 900 * time.Millisecond
	}
	if d < floor {
		return floor
	}
	if d > ceil {
		return ceil
	}
	return d
}

func siteKey(ctx context.Context, _ string, dst M.Socksaddr) string {
	name := dst.Fqdn
	if meta := adapter.ContextFrom(ctx); meta != nil && meta.Domain != "" {
		name = meta.Domain
	}
	if name == "" {
		addr := dst.Addr.Unmap()
		bits := 48
		if addr.Is4() {
			bits = 24
		}
		prefix, _ := addr.Prefix(bits)
		name = prefix.String()
	} else {
		name = strings.TrimSuffix(strings.ToLower(name), ".")
		if root, err := publicsuffix.EffectiveTLDPlusOne(name); err == nil {
			name = root
		}
		switch name {
		case "youtube.com", "youtu.be", "googlevideo.com", "gstatic.com", "googleapis.com", "ytimg.com":
			name = "google.com"
		case "chatgpt.com", "oaistatic.com", "oaiusercontent.com":
			name = "openai.com"
		case "icloud.com", "mzstatic.com":
			name = "apple.com"
		case "githubusercontent.com", "githubassets.com":
			name = "github.com"
		}
	}
	return name
}
func (s *Smart) site(key string) *siteEntry {
	if e := s.sites[key]; e != nil {
		s.lru.MoveToFront(e)
		return e.Value.(*siteEntry)
	}
	if len(s.sites) >= maxSites {
		e := s.lru.Back()
		delete(s.sites, s.lru.Remove(e).(*siteEntry).key)
	}
	site := &siteEntry{key: key}
	s.sites[key] = s.lru.PushFront(site)
	return site
}
func (s *Smart) rank(key, network string) ([]*smartNode, bool, uint64) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.rankLocked(key, network, time.Now())
}

func (s *Smart) rankLocked(key, network string, now time.Time) ([]*smartNode, bool, uint64) {
	netName := N.NetworkName(network)
	var site *siteEntry
	if key != "" {
		site = s.site(key)
	}
	type score struct {
		node     *smartNode
		cost     float64
		verified bool
	}
	// Priority and tolerance compare peers, never a historical hint against a healthy measurement.
	better := func(a, b score) bool {
		if a.verified != b.verified {
			return a.verified
		}
		return a.cost < b.cost
	}
	// Keep top 3 in steady state and up to 5 during unverified cold start. Preserve input order on ties.
	var top [5]score
	var size int
	var pinned score
	var incumbent score
	// Blocked proxies are a last resort only when all compatible exits failed here.
	haveHealthy := false
	for _, n := range s.nodes {
		if !slices.Contains(n.Network(), netName) {
			continue
		}
		blocked := site != nil && now.Before(site.blocked[n.Tag()])
		if blocked && haveHealthy {
			continue
		}
		if !blocked && !haveHealthy {
			size = 0
			haveHealthy = true
		}
		if s.history != nil {
			n.sample(s.history.LoadURLTestHistory(n.Tag()))
		}
		v := score{n, n.scoreFor(s.weights, now, s.inTotalOutage), n.count > 0 && !n.probeFailed && !now.Before(n.coolUntil)}
		if !blocked {
			if site != nil && s.opts.Settings.StickySession && site.pin == n.Tag() && now.Before(site.until) {
				pinned = v
			}
			if s.primary != "" && s.primary == n.Tag() {
				incumbent = v
			}
		}
		pos := size
		for pos > 0 && better(v, top[pos-1]) {
			pos--
		}
		if pos < len(top) {
			copy(top[pos+1:], top[pos:])
			top[pos] = v
			size = min(len(top), size+1)
		}
	}
	if size == 0 {
		return nil, false, s.netGen.Load()
	}
	withinTolerance := func(v score) bool {
		return v.node != nil && v.verified == top[0].verified &&
			!v.node.probeFailed && !now.Before(v.node.coolUntil) &&
			v.cost <= top[0].cost+s.toleranceCost(v.node)
	}
	sticky := withinTolerance(pinned)
	var primaryPick *smartNode
	if !sticky {
		incumbentSiteBlocked := site != nil && s.primary != "" && now.Before(site.blocked[s.primary])
		if withinTolerance(incumbent) {
			primaryPick = incumbent.node
		} else if haveHealthy && (netName == N.NetworkTCP || s.primary == "") && !incumbentSiteBlocked {
			s.primary = top[0].node.Tag()
			s.setActiveLeaf(s.primary)
		}
	}
	limit := 3
	if top[0].node.count == 0 {
		limit = 5
	}
	nodes := make([]*smartNode, 0, min(limit, size))
	if sticky {
		nodes = append(nodes, pinned.node)
	} else if primaryPick != nil {
		nodes = append(nodes, primaryPick)
	}
	for _, v := range top[:size] {
		if len(nodes) > 0 && nodes[0] == v.node {
			continue
		}
		nodes = append(nodes, v.node)
		if len(nodes) == limit {
			break
		}
	}
	if key == "" && netName == N.NetworkTCP && len(nodes) > 0 {
		s.setActiveLeaf(nodes[0].Tag())
	}
	return nodes, sticky, s.netGen.Load()
}

func (s *Smart) recoverFromFlow(n *smartNode, gen uint64) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if n.removed.Load() || gen != s.netGen.Load() || s.ctx.Err() != nil {
		return
	}
	n.recover()
	if s.clearOutageLocked() {
		n.probeFailed = false
		s.recomputePrimaryLocked(time.Now())
		s.rescheduleProbe()
	}
}

func (s *Smart) recordSlowDial(n *smartNode, gen uint64, elapsed time.Duration) {
	if n == nil || elapsed <= 0 {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if n.removed.Load() || gen != s.netGen.Load() || s.ctx.Err() != nil {
		return
	}
	now := time.Now()
	n.dial = ema(n.dial, min(elapsed.Seconds()*1000, maxDialSampleMs))
	n.dialAt = now
}

func (s *Smart) record(n *smartNode, key string, gen uint64, ok bool, elapsed time.Duration) {
	s.recordNet(n, key, gen, ok, elapsed, true)
}

func (s *Smart) recordNet(n *smartNode, key string, gen uint64, ok bool, elapsed time.Duration, isTCP bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !n.removed.Load() && gen == s.netGen.Load() && s.ctx.Err() == nil {
		s.recordNetLocked(n, key, time.Now(), ok, elapsed, isTCP, true)
	}
}

func (s *Smart) hasSystemicFailurePatternLocked(epoch uint64) bool {
	var epochCount int
	var firstTag, firstKey string
	multiTag, multiKey := false, false
	for _, f := range s.recent {
		if !f.outageEvidence || f.okEpoch != epoch {
			continue
		}
		epochCount++
		if firstTag == "" {
			firstTag = f.tag
		} else if f.tag != firstTag {
			multiTag = true
		}
		if firstKey == "" {
			firstKey = f.key
		} else if f.key != firstKey {
			multiKey = true
		}
	}
	return epochCount >= 3 && multiTag && multiKey
}

func (s *Smart) recordNetLocked(n *smartNode, key string, now time.Time, ok bool, elapsed time.Duration, isTCP bool, allowOutageDetect bool) {
	if !ok {
		if s.inTotalOutage {
			return
		}
		for len(s.recent) > 0 && now.Sub(s.recent[0].at) > recentFailureWindow {
			s.recent = s.recent[1:]
		}
		epoch := s.okEpoch.Load()
		// Keep site failures for ranking, but exclude them from later outage checks.
		s.recent = append(s.recent, dialFailure{
			tag: n.Tag(), key: key, at: now, okEpoch: epoch, outageEvidence: allowOutageDetect,
		})
		if len(s.recent) > 8 {
			s.recent = s.recent[1:]
		}
		if allowOutageDetect && s.hasSystemicFailurePatternLocked(epoch) {
			s.enterTotalOutageLocked(now, false)
			return
		}
		if len(s.recent) == 8 && slices.ContainsFunc(s.recent, func(f dialFailure) bool { return f.tag != n.Tag() }) {
			return
		}
	}
	site := s.site(key)
	if !n.updated.IsZero() {
		n.loss *= decayFactor(now, n.updated)
	}
	n.updated = now
	if !ok {
		if site.blocked == nil {
			site.blocked = map[string]time.Time{}
		}
		site.blocked[n.Tag()] = now.Add(10 * time.Minute)
		if site.pin == n.Tag() {
			site.pin = ""
		}
		// A single site's failure should not force all other sites off this exit.
		if slices.ContainsFunc(s.recent[:len(s.recent)-1], func(f dialFailure) bool { return f.tag == n.Tag() && f.key != key }) {
			n.loss = min(1.0, n.loss+.2)
			n.penalize(now)
			if s.primary == n.Tag() {
				s.primary = ""
				s.recomputePrimaryLocked(now)
			}
		}
		return
	}
	wasOutage := false
	if isTCP {
		wasOutage = s.clearOutageLocked()
		if wasOutage {
			n.probeFailed = false
			n.recover()
			s.rescheduleProbe()
		}
	}
	n.loss *= .8
	delete(site.blocked, n.Tag())
	if isTCP && elapsed > 0 {
		n.dial = ema(n.dial, min(elapsed.Seconds()*1000, maxDialSampleMs))
		n.dialAt = now
	}
	if s.opts.Settings.StickySession {
		site.pin = n.Tag()
		site.until = now.Add(time.Duration(max(1, s.opts.Settings.StickyTTLSec)) * time.Second)
	}
	if wasOutage {
		s.recomputePrimaryLocked(now)
	}
}

func (s *Smart) recordDialSuccess(failed []*smartNode, winner *smartNode, key string, gen uint64, elapsed time.Duration, isTCP bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if gen != s.netGen.Load() || s.ctx.Err() != nil {
		return
	}
	now := time.Now()
	for _, f := range failed {
		if !f.removed.Load() {
			s.recordNetLocked(f, key, now, false, 0, isTCP, false)
		}
	}
	// Business recovery clears backoff. The timer owns the next probe so an
	// unavailable test endpoint cannot turn every connection into a full scan.
	if !winner.removed.Load() {
		s.recordNetLocked(winner, key, now, true, elapsed, isTCP, false)
	}
}

func (s *Smart) recordDialAllFailed(failed []*smartNode, key string, gen, startEpoch uint64, isTCP, allTimedOut bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if gen != s.netGen.Load() || s.ctx.Err() != nil || s.inTotalOutage {
		return
	}
	valid := make([]*smartNode, 0, len(failed))
	for _, n := range failed {
		if n != nil && !n.removed.Load() {
			valid = append(valid, n)
		}
	}
	if len(valid) == 0 {
		return
	}
	now := time.Now()
	epoch := s.okEpoch.Load()
	if len(valid) == 1 {
		s.recordNetLocked(valid[0], key, now, false, 0, isTCP, allTimedOut && epoch == startEpoch)
		return
	}
	// Every failure affects this site. Only uninterrupted timeouts across
	// different destinations are evidence for slowing automatic probes.
	outageCandidate := allTimedOut && epoch == startEpoch
	if outageCandidate && s.lastAllFailedKey != "" && s.lastAllFailedKey != key &&
		s.lastAllFailedEpoch == epoch && now.Sub(s.lastAllFailedAt) <= recentFailureWindow {
		s.enterTotalOutageLocked(now, false)
		return
	}
	site := s.site(key)
	if site.blocked == nil {
		site.blocked = map[string]time.Time{}
	}
	prevPin, prevUntil := site.pin, site.until
	tags := make([]string, 0, len(valid))
	for _, n := range valid {
		site.blocked[n.Tag()] = now.Add(10 * time.Minute)
		if site.pin == n.Tag() {
			site.pin = ""
		}
		tags = append(tags, n.Tag())
	}
	if !outageCandidate {
		return
	}
	s.lastAllFailedKey = key
	s.lastAllFailedTags = tags
	s.lastAllFailedPin = prevPin
	s.lastAllFailedUntil = prevUntil
	s.lastAllFailedAt = now
	s.lastAllFailedEpoch = epoch
}

type dialResult[T interface{ Close() error }] struct {
	conn    T
	node    *smartNode
	err     error
	elapsed time.Duration
}

func dialSmart[T interface{ Close() error }](ctx context.Context, s *Smart, network string, dst M.Socksaddr, open func(context.Context, adapter.Outbound) (T, error)) (T, *smartFlow, error) {
	var zero T
	if ctx.Err() != nil {
		return zero, nil, ctx.Err()
	}
	s.mu.Lock()
	if s.ctx.Err() != nil {
		s.mu.Unlock()
		return zero, nil, net.ErrClosed
	}
	s.wg.Add(1)
	s.mu.Unlock()
	defer s.wg.Done()
	s.touch()
	isTCP := N.NetworkName(network) == N.NetworkTCP
	key := siteKey(ctx, network, dst)
	nodes, sticky, gen := s.rank(key, network)
	if len(nodes) == 0 {
		return zero, nil, fmt.Errorf("smart: no available proxy for %s", network)
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	stop := context.AfterFunc(s.ctx, cancel)
	defer stop()
	responses := make(chan dialResult[T])
	pending, next := 0, 0
	launch := func() {
		n := nodes[next]
		next++
		pending++
		s.wg.Add(1)
		child := adapter.OverrideContext(ctx)
		go func() {
			defer s.wg.Done()
			started := time.Now()
			var c T
			var err error
			if n.removed.Load() {
				err = net.ErrClosed
			} else {
				c, err = open(child, n.Outbound)
			}
			r := dialResult[T]{c, n, err, time.Since(started)}
			select {
			case responses <- r:
			case <-ctx.Done():
				if err == nil {
					c.Close()
				}
			}
		}()
	}
	startEpoch := s.okEpoch.Load()
	launch()
	var hedge <-chan time.Time
	var hedgeWait time.Duration
	// Probe backoff must never take away a client's bounded failover path.
	canHedge := !sticky && s.opts.Settings.FastFailover
	if canHedge && next < len(nodes) && pending < maxHedgeInFlight {
		hedgeWait = s.hedgeDelay(nodes[0])
		hedge = time.After(hedgeWait)
	}
	primaryFailed := false
	allTimedOut := true
	var failed []*smartNode
	var last error
	for pending > 0 {
		select {
		case <-ctx.Done():
			return zero, nil, ctx.Err()
		case <-hedge:
			hedge = nil
			if next < len(nodes) {
				launch()
			}
			if canHedge && next < len(nodes) && pending < maxHedgeInFlight {
				hedge = time.After(chainHedgeInterval)
			}
		case r := <-responses:
			pending--
			if ctx.Err() != nil || s.ctx.Err() != nil || gen != s.netGen.Load() {
				if r.err == nil {
					r.conn.Close()
				}
				return zero, nil, context.Canceled
			}
			if r.err == nil && r.node.removed.Load() {
				r.conn.Close()
				r.err = net.ErrClosed
			}
			if r.err == nil {
				s.recordDialSuccess(failed, r.node, key, gen, r.elapsed, isTCP)
				if isTCP && !primaryFailed && next > 1 && r.node != nodes[0] {
					s.recordSlowDial(nodes[0], gen, max(r.elapsed+hedgeWait/2, hedgeWait))
				}
				return r.conn, &smartFlow{s: s, node: r.node, key: key, gen: gen, start: time.Now(), tcp: isTCP}, nil
			}
			failed = append(failed, r.node)
			if r.node == nodes[0] {
				primaryFailed = true
			}
			last = r.err
			hedge = nil
			allTimedOut = allTimedOut && isTimeoutLikeErr(r.err)
			if next < len(nodes) {
				launch()
			}
			if canHedge && next < len(nodes) && pending < maxHedgeInFlight {
				if pending == 1 {
					hedge = time.After(s.hedgeDelay(nodes[next-1]))
				} else {
					hedge = time.After(chainHedgeInterval)
				}
			}
		}
	}
	s.recordDialAllFailed(failed, key, gen, startEpoch, isTCP, allTimedOut)
	return zero, nil, last
}

func (s *Smart) DialContext(ctx context.Context, network string, dst M.Socksaddr) (net.Conn, error) {
	c, f, e := dialSmart(ctx, s, network, dst, func(ctx context.Context, ob adapter.Outbound) (net.Conn, error) {
		return ob.DialContext(ctx, network, dst)
	})
	if e != nil {
		return nil, e
	}
	return f.wrapConn(c), nil
}
func (s *Smart) ListenPacket(ctx context.Context, dst M.Socksaddr) (net.PacketConn, error) {
	c, f, e := dialSmart(ctx, s, N.NetworkUDP, dst, func(ctx context.Context, ob adapter.Outbound) (net.PacketConn, error) {
		return ob.ListenPacket(ctx, dst)
	})
	if e != nil {
		return nil, e
	}
	return f.wrapPacketConn(c), nil
}

type smartFlow struct {
	s                        *Smart
	node                     *smartNode
	key                      string
	gen                      uint64
	start                    time.Time
	tcp                      bool
	up, down, upPkts         atomic.Int64
	firstUp, firstRx, lastRx atomic.Int64
	first                    atomic.Int64
	readFailed, blackholed   atomic.Bool
	done                     atomic.Bool
}

func (f *smartFlow) received(n int64) {
	if n <= 0 {
		return
	}
	now := time.Now()
	nowNs := now.UnixNano()
	f.lastRx.Store(nowNs)
	firstByte := f.down.Add(n) == n
	if firstByte {
		f.firstRx.Store(nowNs)
		base := f.start
		if firstUpNs := f.firstUp.Load(); firstUpNs > 0 {
			if upTime := time.Unix(0, firstUpNs); upTime.After(base) {
				base = upTime
			}
		}
		if d := now.Sub(base); d > 0 {
			f.first.Store(int64(d))
		}
	}
	if f.s != nil {
		f.s.markDownlinkProgress(f.gen, nowNs, firstByte)
		if f.node != nil && ((firstByte && f.node.hasFailures.Load()) || f.s.inOutageAtomic.Load()) {
			f.s.recoverFromFlow(f.node, f.gen)
		}
	}
}
func (f *smartFlow) finish() {
	if f.done.Swap(true) {
		return
	}
	now := time.Now()
	duration := now.Sub(f.start)
	received := f.down.Load()
	sent := f.up.Load()
	if sent > 0 && received == 0 {
		if f.blackholed.Load() {
			return
		}
		if f.tcp {
			f.s.recordNet(f.node, f.key, f.gen, false, 0, true)
			return
		}
		if f.readFailed.Load() || duration >= udpBlackholeTimeout {
			f.s.recordNet(f.node, f.key, f.gen, false, 0, false)
		}
		return
	}
	if received == 0 {
		return
	}
	f.s.mu.Lock()
	defer f.s.mu.Unlock()
	if f.node.removed.Load() || f.gen != f.s.netGen.Load() || f.s.ctx.Err() != nil {
		return
	}
	f.node.recover()
	if firstNs := f.first.Load(); firstNs > 0 {
		ttfbMs := float64(firstNs) / 1e6
		if ttfbMs <= maxTtfbAcceptMs {
			f.node.ttfb = ema(f.node.ttfb, min(ttfbMs, maxTtfbSampleMs))
			f.node.ttfbAt = now
		}
	}
	if received >= minRateSampleBytes {
		base := f.start
		if firstUpNs := f.firstUp.Load(); firstUpNs > 0 {
			if upTime := time.Unix(0, firstUpNs); upTime.After(base) {
				base = upTime
			}
		}
		end := now
		if lastRxNs := f.lastRx.Load(); lastRxNs > 0 {
			end = time.Unix(0, lastRxNs)
		}
		if transferDur := end.Sub(base); transferDur > 0 {
			if transferDur < minRateTransferDur {
				transferDur = minRateTransferDur
			}
			rate := min(float64(received)/transferDur.Seconds(), maxRateBytesPerSec)
			f.node.rate = ema(f.node.rate, rate)
			f.node.rateAt = now
		}
	}
}

func (f *smartFlow) sent(n int64) {
	if n <= 0 {
		return
	}
	now := time.Now()
	if f.up.Add(n) == n {
		f.firstUp.Store(now.UnixNano())
	}
	pkts := f.upPkts.Add(1)
	if !f.tcp && pkts >= 2 && f.down.Load() == 0 && !f.blackholed.Load() {
		if firstUpNs := f.firstUp.Load(); firstUpNs > 0 && now.Sub(time.Unix(0, firstUpNs)) >= udpRetransmitBlackholeTimeout {
			if f.blackholed.CompareAndSwap(false, true) {
				f.s.recordNet(f.node, f.key, f.gen, false, 0, false)
			}
		}
	}
}

// sing unwraps its counter types for early handshakes, half-close and fast copy.
// Keep the close hook outside the counters so the flow settles exactly once.
type smartConn struct {
	*bufio.CounterConn
	flow *smartFlow
}

func (f *smartFlow) wrapConn(c net.Conn) *smartConn {
	return &smartConn{bufio.NewCounterConn(c, []N.CountFunc{f.received}, []N.CountFunc{f.sent}), f}
}

func (c *smartConn) Read(p []byte) (int, error) {
	n, err := c.CounterConn.Read(p)
	if err != nil && !errors.Is(err, net.ErrClosed) && c.flow.down.Load() == 0 {
		c.flow.readFailed.Store(true)
	}
	return n, err
}

func (c *smartConn) ReadBuffer(buffer *buf.Buffer) error {
	err := c.CounterConn.ReadBuffer(buffer)
	if err != nil && !errors.Is(err, net.ErrClosed) && c.flow.down.Load() == 0 {
		c.flow.readFailed.Store(true)
	}
	return err
}

func (c *smartConn) Close() error {
	c.flow.finish()
	return c.CounterConn.Close()
}

type smartPacketConn struct {
	*bufio.CounterPacketConn
	flow *smartFlow
	raw  net.PacketConn
}

var _ N.NetPacketConn = (*smartPacketConn)(nil)

func (f *smartFlow) wrapPacketConn(c net.PacketConn) *smartPacketConn {
	return &smartPacketConn{bufio.NewCounterPacketConn(bufio.NewPacketConn(c), []N.CountFunc{f.received}, []N.CountFunc{f.sent}), f, c}
}

func (c *smartPacketConn) ReadPacket(buffer *buf.Buffer) (M.Socksaddr, error) {
	dst, err := c.CounterPacketConn.ReadPacket(buffer)
	if err != nil && !errors.Is(err, net.ErrClosed) && c.flow.down.Load() == 0 {
		c.flow.readFailed.Store(true)
	}
	return dst, err
}

func (c *smartPacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	n, a, err := c.raw.ReadFrom(p)
	if n > 0 {
		c.flow.received(int64(n))
	} else if err != nil && !errors.Is(err, net.ErrClosed) && c.flow.down.Load() == 0 {
		c.flow.readFailed.Store(true)
	}
	return n, a, err
}

func (c *smartPacketConn) WriteTo(p []byte, a net.Addr) (int, error) {
	n, err := c.raw.WriteTo(p, a)
	c.flow.sent(int64(n))
	return n, err
}

func (c *smartPacketConn) Close() error {
	c.flow.finish()
	return c.CounterPacketConn.Close()
}
