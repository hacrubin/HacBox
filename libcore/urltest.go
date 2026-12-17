package libcore

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"runtime/debug"
	"strings"
	"sync"
	"time"

	coreruntime "github.com/hacrubin/hacbox/core-shared/runtime"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/common/ntp"
	"github.com/sagernet/sing/service"
)

var (
	batchMu     sync.Mutex
	batchSeq    uint64
	batchCancel context.CancelFunc
)

// UrlTestBatchCallback receives per-node latency results in real time during UrlTestBatch.
// latencyMs > 0 indicates success in milliseconds; latencyMs <= 0 indicates failure/timeout.
type UrlTestBatchCallback interface {
	OnResult(tag string, latencyMs int32, errMsg string)
}

// CancelUrlTestBatch cancels any in-flight UrlTestBatch run.
func CancelUrlTestBatch() {
	batchMu.Lock()
	cancel := batchCancel
	batchCancel = nil
	batchMu.Unlock()
	if cancel != nil {
		cancel()
	}
}

// UrlTest performs a real end-to-end latency test through a standalone lightweight sing-box
// instance without interrupting any active VPN tunnel.
//
// Matches NekoBox's UrlTestStandard_RTT methodology:
//  1. Request 1 warms up the proxy tunnel & Keep-Alive connection (verifying end-to-end reachability).
//  2. Request 2 reuses the warm connection and measures GotFirstResponseByte - WroteHeaders (pure 1-RTT),
//     producing accurate, NekoBox-consistent latencies instead of inflated 3-4 RTT cold-handshake numbers.
func UrlTest(configJson string, outboundTag string, testUrl string, timeoutMs int32) (int32, error) {
	if timeoutMs <= 0 {
		timeoutMs = 8000
	}
	if testUrl == "" {
		testUrl = "https://www.google.com/generate_204"
	}

	platform := getCurrentPlatform()

	baseCtx, baseCancel := context.WithCancel(newProbeContext())
	defer baseCancel()

	opts, err := parseSingBoxOptions(baseCtx, configJson)
	if err != nil {
		return -1, probeFailure("configuration", err)
	}
	opts.Log = &option.LogOptions{Disabled: true}
	if platform == nil && opts.Route != nil {
		opts.Route.AutoDetectInterface = false
	}

	// Protect test sockets when VPN is active; no-op when VPN is stopped (avoids ErrNoRoute).
	baseCtx = service.ContextWith[adapter.PlatformInterface](baseCtx, newPlatformBridge(platform, -1))

	instance, err := box.New(box.Options{
		Context: baseCtx,
		Options: opts,
	})
	if err != nil {
		return -1, probeFailure("core setup", err)
	}
	defer instance.Close()

	if err := instance.Start(); err != nil {
		return -1, probeFailure("core startup", err)
	}

	dialer := lookupDialer(instance, outboundTag)
	if dialer == nil {
		dialer = instance.Outbound().Default()
	}
	if dialer == nil {
		return -1, probeFailure("outbound selection", errNoOutbound)
	}

	reqCtx, reqCancel := context.WithTimeout(baseCtx, time.Duration(timeoutMs)*time.Millisecond)
	defer reqCancel()

	ms, err := measureHttpRttBounded(reqCtx, testUrl, dialer)
	if err != nil {
		return -1, err
	}
	if ms < 1 {
		ms = 1
	}
	return ms, nil
}

// UrlTestBatch tests multiple proxy outbounds/endpoints inside a SINGLE shared sing-box instance.
// Benefits over spawning N independent sing-box instances:
//   - Shared DNS router & DNS cache eliminates upstream UDP DNS rate-limiting bursts.
//   - Avoids repeated box.New()/Close() heap churn and Go GC pauses.
//   - Staggers worker starts slightly to prevent mobile carrier NAT / relay handshake throttling.
//   - Automatically retries timed-out nodes once at low concurrency before reporting timeout.
func UrlTestBatch(
	configJson string,
	tagsCsv string,
	testUrl string,
	concurrency int32,
	timeoutMs int32,
	callback UrlTestBatchCallback,
) error {
	if timeoutMs <= 0 {
		timeoutMs = 8000
	}
	if testUrl == "" {
		testUrl = "https://www.google.com/generate_204"
	}
	if concurrency <= 0 {
		concurrency = 20
	}
	if concurrency > 64 {
		concurrency = 64
	}

	rawParts := strings.Split(tagsCsv, ",")
	tags := make([]string, 0, len(rawParts))
	for _, p := range rawParts {
		t := strings.TrimSpace(p)
		if t != "" {
			tags = append(tags, t)
		}
	}
	if len(tags) == 0 {
		return nil
	}

	platform := getCurrentPlatform()

	batchCtx, cancel := context.WithCancel(newProbeContext())
	batchMu.Lock()
	if batchCancel != nil {
		batchCancel()
	}
	batchSeq++
	mySeq := batchSeq
	batchCancel = cancel
	batchMu.Unlock()

	shouldReclaim := false
	defer func() {
		cancel()
		batchMu.Lock()
		if batchSeq == mySeq {
			batchCancel = nil
		}
		batchMu.Unlock()
		if shouldReclaim {
			debug.FreeOSMemory()
		}
	}()

	opts, err := parseSingBoxOptions(batchCtx, configJson)
	if err != nil {
		return probeFailure("configuration", err)
	}
	opts.Log = &option.LogOptions{Disabled: true}
	if platform == nil && opts.Route != nil {
		opts.Route.AutoDetectInterface = false
	}

	batchCtx = service.ContextWith[adapter.PlatformInterface](batchCtx, newPlatformBridge(platform, -1))

	instance, err := box.New(box.Options{
		Context: batchCtx,
		Options: opts,
	})
	if err != nil {
		return probeFailure("core setup", err)
	}
	shouldReclaim = true
	defer instance.Close()

	if err := instance.Start(); err != nil {
		return probeFailure("core startup", err)
	}

	type failedEntry struct {
		tag    string
		dialer N.Dialer
		errMsg string
	}

	var (
		cbMu        sync.Mutex
		failedMu    sync.Mutex
		failedItems []failedEntry
	)
	emit := func(tag string, latencyMs int32, errMsg string) {
		if callback == nil {
			return
		}
		cbMu.Lock()
		callback.OnResult(tag, latencyMs, errMsg)
		cbMu.Unlock()
	}

	workerCount := int(concurrency)
	if workerCount > len(tags) {
		workerCount = len(tags)
	}

	jobs := make(chan string, len(tags))
	for _, t := range tags {
		jobs <- t
	}
	close(jobs)

	var wg sync.WaitGroup
	wg.Add(workerCount)
	for i := 0; i < workerCount; i++ {
		workerIdx := i
		go func() {
			defer wg.Done()
			// Gentle stagger prevents all workers from hammering DNS / TLS handshakes in the exact same ms.
			if workerIdx > 0 {
				stagger := time.Duration(workerIdx) * 20 * time.Millisecond
				if stagger > 400*time.Millisecond {
					stagger = 400 * time.Millisecond
				}
				timer := time.NewTimer(stagger)
				select {
				case <-batchCtx.Done():
					timer.Stop()
					return
				case <-timer.C:
				}
			}

			for tag := range jobs {
				if batchCtx.Err() != nil {
					return
				}
				dialer := lookupDialer(instance, tag)
				if dialer == nil {
					emit(tag, 0, "outbound selection: failed")
					continue
				}

				reqCtx, reqCancel := context.WithTimeout(batchCtx, time.Duration(timeoutMs)*time.Millisecond)
				ms, testErr := measureHttpRttBounded(reqCtx, testUrl, dialer)
				reqCancel()

				if testErr == nil {
					if ms < 1 {
						ms = 1
					}
					emit(tag, ms, "")
				} else if len(tags) <= 1 {
					if batchCtx.Err() == nil {
						emit(tag, 0, testErr.Error())
					}
				} else if batchCtx.Err() == nil {
					failedMu.Lock()
					failedItems = append(failedItems, failedEntry{
						tag:    tag,
						dialer: dialer,
						errMsg: testErr.Error(),
					})
					failedMu.Unlock()
				}
			}
		}()
	}
	wg.Wait()

	// Wave 2: Only retry a small handful (<= 8) of transient timeouts concurrently (~3.5s cap).
	// When many nodes time out together, emit immediately instead of dragging 30-90s.
	if len(failedItems) > 0 && batchCtx.Err() == nil {
		if len(failedItems) > 8 {
			for _, item := range failedItems {
				emit(item.tag, 0, item.errMsg)
			}
			return nil
		}
		cooldown := time.NewTimer(150 * time.Millisecond)
		select {
		case <-batchCtx.Done():
			cooldown.Stop()
			return nil
		case <-cooldown.C:
		}

		retryConc := len(failedItems)
		retryTimeout := timeoutMs
		if retryTimeout > 3500 {
			retryTimeout = 3500
		}

		retryJobs := make(chan failedEntry, len(failedItems))
		for _, item := range failedItems {
			retryJobs <- item
		}
		close(retryJobs)

		var retryWg sync.WaitGroup
		retryWg.Add(retryConc)
		for i := 0; i < retryConc; i++ {
			go func() {
				defer retryWg.Done()
				for item := range retryJobs {
					if batchCtx.Err() != nil {
						return
					}
					reqCtx, reqCancel := context.WithTimeout(batchCtx, time.Duration(retryTimeout)*time.Millisecond)
					ms, retryErr := measureHttpRttBounded(reqCtx, testUrl, item.dialer)
					reqCancel()
					if retryErr == nil {
						if ms < 1 {
							ms = 1
						}
						emit(item.tag, ms, "")
					} else if batchCtx.Err() == nil {
						emit(item.tag, 0, retryErr.Error())
					}
				}
			}()
		}
		retryWg.Wait()
	}

	return nil
}

func measureHttpRttBounded(ctx context.Context, link string, detour N.Dialer) (int32, error) {
	var progress probeTrace
	progress.stage.Store("test URL")
	ctx = context.WithValue(ctx, probeTraceKey{}, &progress)
	type res struct {
		ms  int32
		err error
	}
	ch := make(chan res, 1)
	go func() {
		ms, err := measureHttpRtt(ctx, link, detour, &progress)
		ch <- res{ms: ms, err: err}
	}()
	select {
	case r := <-ch:
		return r.ms, r.err
	case <-ctx.Done():
		if ms := progress.firstRTT.Load(); ms > 0 {
			return ms, nil
		}
		return -1, progress.failure(ctx.Err())
	}
}

func lookupDialer(instance *box.Box, outboundTag string) N.Dialer {
	if outboundTag == "" {
		return nil
	}
	if ob, loaded := instance.Outbound().Outbound(outboundTag); loaded {
		return ob
	}
	if ep, loaded := instance.Endpoint().Get(outboundTag); loaded {
		if d, ok := ep.(N.Dialer); ok {
			return d
		}
	}
	return nil
}

func measureHttpRtt(ctx context.Context, link string, detour N.Dialer, progress *probeTrace) (int32, error) {
	parsedURL, err := url.Parse(link)
	if err != nil {
		return -1, probeFailure("test URL", err)
	}
	if parsedURL.Scheme == "" {
		parsedURL.Scheme = "http"
		link = parsedURL.String()
	}

	setupStage := "proxy setup"
	if outbound, ok := detour.(adapter.Outbound); ok {
		switch outbound.Type() {
		case C.TypeHysteria, C.TypeHysteria2, C.TypeTUIC:
			// QUIC clients can establish a shared session outside the HTTP request context.
			setupStage = "QUIC setup"
		}
	}
	transport := &http.Transport{
		DialContext: func(dialCtx context.Context, network, addr string) (net.Conn, error) {
			progress.stage.Store(setupStage)
			// Keep the probe deadline on the outbound dial, and trace the target HTTP exchange separately.
			ctx, cancel := context.WithCancel(ctx)
			stop := context.AfterFunc(dialCtx, cancel)
			defer stop()
			defer cancel()
			if err := coreruntime.WaitForEndpoint(ctx, detour); err != nil {
				return nil, err
			}
			return detour.DialContext(httptrace.WithClientTrace(ctx, progress.connectTrace()), network, M.ParseSocksaddr(addr))
		},
		TLSClientConfig: &tls.Config{
			Time:             ntp.TimeFuncFromContext(ctx),
			RootCAs:          adapter.RootPoolFromContext(ctx),
			CurvePreferences: []tls.CurveID{tls.X25519, tls.CurveP256, tls.CurveP384},
		},
		TLSHandshakeTimeout:   5 * time.Second,
		DisableKeepAlives:     false,
		DisableCompression:    true,
		MaxIdleConns:          2,
		MaxIdleConnsPerHost:   2,
		IdleConnTimeout:       15 * time.Second,
		ForceAttemptHTTP2:     false,
		ResponseHeaderTimeout: 6 * time.Second,
	}
	defer transport.CloseIdleConnections()

	client := &http.Client{
		Transport: transport,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}

	var (
		lastRtt    time.Duration
		haveResult bool
	)

	// Run 2 requests over the same Keep-Alive connection (NekoBox UrlTestStandard_RTT):
	// Pass 1 establishes TCP/proxy/TLS; Pass 2 measures clean 1-RTT HTTP round-trip.
	for attempt := 0; attempt < 2; attempt++ {
		attemptCtx := ctx
		var attemptCancel context.CancelFunc
		if attempt == 1 {
			// Bound Pass 2 cleanly so a server closing Keep-Alive can never stall past Pass 1's valid RTT.
			attemptCtx, attemptCancel = context.WithTimeout(ctx, 3500*time.Millisecond)
		}

		var (
			wroteHeaders time.Time
			firstByte    time.Time
			reqStart     = time.Now()
		)
		trace := &httptrace.ClientTrace{
			TLSHandshakeStart: func() { progress.stage.Store("target TLS") },
			GotConn:           func(httptrace.GotConnInfo) { progress.stage.Store("HTTP request") },
			WroteRequest: func(info httptrace.WroteRequestInfo) {
				if info.Err == nil {
					progress.stage.Store("HTTP response")
				}
			},
			WroteHeaders: func() {
				wroteHeaders = time.Now()
			},
			GotFirstResponseByte: func() {
				firstByte = time.Now()
			},
		}

		req, reqErr := http.NewRequestWithContext(
			httptrace.WithClientTrace(attemptCtx, trace),
			http.MethodGet,
			link,
			nil,
		)
		if reqErr != nil {
			if attemptCancel != nil {
				attemptCancel()
			}
			return -1, probeFailure("test URL", reqErr)
		}
		req.Header.Set("User-Agent", "curl/8.0")
		req.Header.Set("Connection", "keep-alive")

		resp, doErr := client.Do(req)
		if attemptCancel != nil {
			attemptCancel()
		}
		if doErr != nil {
			if haveResult {
				// Pass 1 succeeded cleanly; return Pass 1 RTT if Pass 2 was aborted/closed by server
				break
			}
			return -1, progress.failure(doErr)
		}
		if !coreruntime.ProbeStatusOK(req.URL.Path, resp.StatusCode) {
			_ = resp.Body.Close()
			return -1, fmt.Errorf("HTTP response: unexpected status %d", resp.StatusCode)
		}
		end := firstByte
		if end.IsZero() {
			end = time.Now()
		}
		start := wroteHeaders
		if start.IsZero() {
			start = reqStart
		}
		rtt := end.Sub(start)
		if rtt < 0 {
			rtt = time.Since(reqStart)
		}
		lastRtt = rtt
		if !haveResult {
			progress.firstRTT.Store(max(1, int32(rtt/time.Millisecond)))
		}
		haveResult = true
		if resp != nil && resp.Body != nil {
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
			_ = resp.Body.Close()
		}
	}

	if !haveResult {
		return -1, errors.New("HTTP response: failed")
	}
	return int32(lastRtt / time.Millisecond), nil
}
